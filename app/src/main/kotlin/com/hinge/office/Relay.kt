package com.hinge.office

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object RelayCrypto {
    const val PART = 8 * 1024 * 1024
    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun decode(text: String): ByteArray = Base64.getUrlDecoder().decode(text.trim())
    fun key(text: String) = decode(text).also { require(it.size == 32) { "加密密钥必须是32字节Base64URL" } }
    fun sha(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    fun hmac(key: ByteArray, bytes: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(bytes) }
    fun id(key: String, device: String): String = encode(hmac(key(key), "Hinge-Relay-Device-v1|${device.trim()}".toByteArray()))
    fun derive(secret: String, transfer: String, sender: String, receiver: String): ByteArray {
        val prk = hmac(sha(transfer.toByteArray()), key(secret))
        return hmac(prk, "Hinge-Cloud-Relay-v1|$sender|$receiver".toByteArray() + byteArrayOf(1))
    }
    fun nonce(transfer: String, part: Int): ByteArray = ByteBuffer.allocate(12).put(sha(transfer.toByteArray()), 0, 8).putInt(part).array()
    fun metadataNonce(transfer: String) = sha("Hinge-Cloud-Relay-v1|metadata|$transfer".toByteArray()).copyOf(12)
    fun aad(transfer: String, sender: String, receiver: String, part: Int, size: Int) = "Hinge-Cloud-Relay-v1|$transfer|$sender|$receiver|$part|$size".toByteArray()
    fun metadataAad(transfer: String, sender: String, receiver: String) = "Hinge-Cloud-Relay-v1|metadata|$transfer|$sender|$receiver".toByteArray()
    fun crypt(encrypt: Boolean, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); updateAAD(aad); doFinal(data)
    }
    fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer = ByteArray(65536); while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    fun partCount(size: Long): Int { require(size in 0..(PART.toLong() * 10000)); return maxOf(1, ((size + PART - 1) / PART).toInt()) }
}

internal class RelayRequest(
    val url: java.net.URL,
    val method: String,
    val body: ByteArray?,
    val token: String,
    val relayId: String?,
    val binary: Boolean,
    val limit: Int,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 60_000,
) {
    fun execute(): ByteArray {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            if (token.isNotBlank()) connection.setRequestProperty("Authorization", "Bearer ${token.trim()}")
            if (relayId != null) connection.setRequestProperty("X-Hinge-Relay-Device", relayId)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", if (binary) "application/octet-stream" else "application/json")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                // Never render raw error pages or a potentially reflected token.
                throw RelayHttpError(code, connection.getHeaderField("Retry-After")?.toLongOrNull()?.takeIf { it > 0 })
            }
            val size = connection.contentLength
            require(size <= limit) { "Relay 响应超过容量限制" }
            val output = ByteArrayOutputStream(size.coerceAtLeast(1024))
            connection.inputStream.use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(output.size() + n <= limit) { "Relay 响应超过容量限制" }
                    output.write(buffer, 0, n)
                }
            }
            if (size >= 0 && output.size() != size) throw IOException("Relay 响应不完整")
            return output.toByteArray()
        } finally {
            connection.disconnect()
        }
    }
}

internal class Relay(
    private val settings: Map<String, Any?>,
    private val device: Map<String, Any?>,
    private val exchange: (RelayRequest) -> ByteArray = RelayRequest::execute,
) {
    val secret get() = settings.text("relayEncryptionKey")
    val local get() = RelayCrypto.id(secret, device.text("deviceId"))
    val endpoint get() = relayEndpoint(settings.text("endpoint"))

    suspend fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        token: String = settings.text("deviceToken"),
        identify: Boolean = true,
        binary: Boolean = false,
        limit: Int = 1024 * 1024,
        retry: Boolean = true,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 60_000,
    ): ByteArray = withContext(Dispatchers.IO) {
        val request = RelayRequest(
            URI(endpoint + path).toURL(), method, body, token, if (identify) local else null,
            binary, limit, connectTimeoutMs, readTimeoutMs,
        )
        if (!retry || path == "/v1/register" || path == "/v1/register/invite" || path == "/v1/invites") exchange(request)
        else relayRetry { exchange(request) }
    }

    suspend fun json(method: String, path: String, body: Map<String, Any?>? = null): Map<String, Any?> {
        val payload = body?.let { JSONObject(it).toString().toByteArray() }
        return JSONObject(String(request(method, path, payload, limit = 4 * 1024 * 1024))).toMap()
    }

    suspend fun health(fast: Boolean = false) = parseRelayHealth(
        request(
            "GET", "/v1/health", token = "", identify = false, limit = 16 * 1024,
            retry = !fast,
            connectTimeoutMs = if (fast) 8_000 else 15_000,
            readTimeoutMs = if (fast) 12_000 else 60_000,
        )
    )

    suspend fun register(admin: String): String {
        require(admin.isNotBlank()) { "请输入管理员 Token" }
        health(fast = true)
        val data = mapOf("relayDeviceId" to local, "name" to device.text("name"), "platform" to "android", "clientVersion" to BuildConfig.VERSION_NAME)
        val result = JSONObject(String(request("POST", "/v1/register", JSONObject(data).toString().toByteArray(), admin, false, retry = false, connectTimeoutMs = 8_000, readTimeoutMs = 15_000)))
        require(result.getString("relayDeviceId") == local && result.getInt("apiVersion") == 1)
        return result.getString("deviceToken").also { require(it.isNotBlank()) }
    }

    suspend fun createInvite(ttlSeconds: Int = 600): Pair<String, Long> {
        val payload = JSONObject(mapOf("ttlSeconds" to ttlSeconds)).toString().toByteArray()
        val result = JSONObject(String(request("POST", "/v1/invites", payload, retry = false, connectTimeoutMs = 8_000, readTimeoutMs = 15_000)))
        val code = result.getString("inviteCode").also { require(it.isNotBlank()) }
        val expiresAt = result.optLong("expiresAt", System.currentTimeMillis() / 1000 + ttlSeconds)
        return code to expiresAt
    }

    suspend fun createAdminWebTicket(): String {
        val result = JSONObject(String(request("POST", "/v1/admin/web-ticket", "{}".toByteArray(), retry = false, connectTimeoutMs = 8_000, readTimeoutMs = 15_000)))
        return result.getString("ticket").also { require(it.isNotBlank()) }
    }

    suspend fun registerWithInvite(inviteCode: String): String {
        require(inviteCode.isNotBlank()) { "授权码无效" }
        val data = mapOf("relayDeviceId" to local, "name" to device.text("name"), "platform" to "android", "clientVersion" to BuildConfig.VERSION_NAME)
        val result = JSONObject(String(request("POST", "/v1/register/invite", JSONObject(data).toString().toByteArray(), inviteCode.trim(), false, retry = false, connectTimeoutMs = 8_000, readTimeoutMs = 15_000)))
        require(result.getString("relayDeviceId") == local && result.getInt("apiVersion") == 1)
        return result.getString("deviceToken").also { require(it.isNotBlank()) }
    }

    private suspend fun pages(path: String, start: String?, saveCursor: (String?) -> Unit): List<Map<String, Any?>> {
        val items = mutableListOf<Map<String, Any?>>()
        var cursor = start
        // Read before acknowledging/deleting. Continue long queues next round,
        // including when all items in the first pages were expired or untrusted.
        repeat(5) {
            val query = cursor?.let { "?cursor=" + java.net.URLEncoder.encode(it, "UTF-8") }.orEmpty()
            val page = try { json("GET", path + query) } catch (error: RelayHttpError) {
                if (error.status in setOf(400, 422)) saveCursor(null)
                throw error
            }
            require(page["items"] is List<*>) { "Relay 列表无效" }
            items += page["items"].asRows()
            val next = page.text("cursor").takeIf { it.isNotBlank() && it != cursor }
            saveCursor(next)
            cursor = next ?: return items
        }
        return items
    }

    suspend fun receipts(schedule: RelayPollSchedule) =
        pages("/v1/receipts", schedule.receiptsCursor) { schedule.receiptsCursor = it }
            .filter { it.text("status") == "delivered" && it.text("senderRelayDeviceId") == local && validId.matches(it.text("transferId")) }

    suspend fun deleteReceipt(id: String) {
        require(validId.matches(id))
        request("DELETE", "/v1/receipts/$id")
    }

    private val validId = Regex("[A-Za-z0-9-]{1,128}")

    suspend fun receive(
        directory: File,
        trustedIds: Set<String>,
        completed: Map<String, String>,
        schedule: RelayPollSchedule,
        fileReady: suspend (String, File) -> Unit,
        destinationFor: ((String, String) -> File)? = null,
        onSender: suspend (String, String) -> Unit = { _, _ -> },
        progress: suspend (String, String, Long, Long, String) -> Unit,
    ): List<File> = withContext(Dispatchers.IO) {
        val allowed = trustedIds.associateBy { RelayCrypto.id(secret, it) }
        val received = mutableListOf<File>()
        var firstFailure: Exception? = null
        val inbox = pages("/v1/inbox", schedule.inboxCursor) { schedule.inboxCursor = it }
        for (manifest in inbox) {
            val id = manifest.text("transferId")
            val sender = manifest.text("senderRelayDeviceId")
            if (sender !in allowed || manifest.text("receiverRelayDeviceId") != local) continue
            try {
                require(validId.matches(id))
                if (id !in completed) {
                    onSender(id, allowed.getValue(sender))
                    val file = download(manifest, directory, destinationFor, progress)
                    fileReady(id, file)
                    received += file
                }
                request("POST", "/v1/transfers/$id/ack", "{}".toByteArray())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is RelayHttpError && e.status in setOf(401, 403, 429)) throw e
                if (e is IOException && e !is RelayHttpError) throw e
                if (firstFailure == null) firstFailure = e
            }
        }
        firstFailure?.let { throw it }
        received
    }

    private suspend fun download(
        manifest: Map<String, Any?>,
        fallback: File,
        destinationFor: ((String, String) -> File)?,
        progress: suspend (String, String, Long, Long, String) -> Unit,
    ): File {
        val id = manifest.text("transferId")
        val sender = manifest.text("senderRelayDeviceId")
        val receiver = local
        require(manifest.number("version") == 1L && manifest.number("partSize") == RelayCrypto.PART.toLong())
        require(manifest.text("encryption") == "AES-256-GCM" && manifest.number("partCount") in 1..10000)
        require(manifest.text("metadataNonce").length == 16 && manifest.text("metadataTag").length == 22 &&
            manifest.text("metadataCiphertext").length <= 65536)
        val key = RelayCrypto.derive(secret, id, sender, receiver)
        val metadataBytes = RelayCrypto.crypt(
            false, key, RelayCrypto.decode(manifest.text("metadataNonce")), RelayCrypto.metadataAad(id, sender, receiver),
            RelayCrypto.decode(manifest.text("metadataCiphertext")) + RelayCrypto.decode(manifest.text("metadataTag")),
        )
        val metadata = JSONObject(String(metadataBytes)).toMap()
        val size = metadata.number("fileSize", -1)
        val count = RelayCrypto.partCount(size)
        require(manifest.number("partCount") == count.toLong() && manifest.number("ciphertextSize") == size + 16L * count)
        require(metadata.text("sha256").matches(Regex("[0-9a-fA-F]{64}")))
        val name = metadata.text("fileName").replace('\\', '/').substringAfterLast('/').filter { it >= ' ' && it != '\u007f' }
            .take(160).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Hinge-file"
        val directory = destinationFor?.invoke(metadata.text("mimeType"), name) ?: fallback
        check(directory.isDirectory || directory.mkdirs()) { "无法创建接收目录" }
        val tag = RelayCrypto.encode(RelayCrypto.sha("$endpoint|$id|$sender|$receiver|${manifest.text("metadataTag")}".toByteArray()))
        val temporary = File(directory, ".hinge-relay-$tag.part")
        require(temporary.canonicalFile == File(directory.canonicalFile, temporary.name))
        var written = 0L
        try {
            // Each GCM-authenticated part is written as a unit. Truncate a torn
            // trailing part after interruption. Verify the entire file before ACK.
            RandomAccessFile(temporary, "rw").use { output ->
                val already = output.length()
                val wholeParts = when {
                    size > 0 && already == size -> count
                    already > size -> 0
                    else -> (already / RelayCrypto.PART).toInt()
                }
                written = minOf(size, wholeParts.toLong() * RelayCrypto.PART)
                check(directory.usableSpace >= size - written) { "存储空间不足" }
                output.setLength(written)
                output.seek(written)
                for (part in (wholeParts + 1)..count) {
                    val length = minOf(RelayCrypto.PART.toLong(), size - written).toInt()
                    val encrypted = request("GET", "/v1/transfers/$id/parts/$part", limit = length + 16)
                    require(encrypted.size == length + 16)
                    val bytes = RelayCrypto.crypt(false, key, RelayCrypto.nonce(id, part), RelayCrypto.aad(id, sender, receiver, part, length), encrypted)
                    output.write(bytes)
                    written += bytes.size
                    progress(id, name, written, size, "downloading")
                }
                output.fd.sync()
            }
            progress(id, name, written, size, "verifying")
            if (written != size || !RelayCrypto.hash(temporary).equals(metadata.text("sha256"), true)) {
                temporary.delete()
                error("文件完整性校验失败")
            }
            val destination = PhoneWire.publish(temporary, directory, name)
            destination.setLastModified(metadata.number("modifiedTime") * 1000)
            return destination
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is RelayHttpError && e.status == 410) temporary.delete()
            progress(id, name, written, size, "failed")
            throw e
        }
    }
}
