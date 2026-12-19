package com.hinge.office

import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class RelayPeerUnavailable : IllegalStateException("对方尚未注册此中转服务")

internal data class RelaySendResult(val id: String, val delivered: Boolean)

private const val SOURCE_CHANGED = "发送期间文件被修改，请重新发送"
private val uploadLocks = Array(16) { Mutex() }

private data class SourceHash(val sha256: String, val parts: List<ByteArray>)

// Fingerprint a single snapshot, including the digest for every part. A check
// after encrypting is too late if a file changed under an existing GCM nonce.
private suspend fun fingerprint(file: File, size: Long): SourceHash {
    val count = RelayCrypto.partCount(size)
    val digest = MessageDigest.getInstance("SHA-256")
    val partHashes = mutableListOf<ByteArray>()
    val buffer = ByteArray(64 * 1024)
    file.inputStream().use { input ->
        var left = size
        repeat(count) {
            currentCoroutineContext().ensureActive()
            val part = MessageDigest.getInstance("SHA-256")
            var remaining = minOf(left, RelayCrypto.PART.toLong()).toInt()
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(remaining, buffer.size))
                check(n > 0) { SOURCE_CHANGED }
                digest.update(buffer, 0, n)
                part.update(buffer, 0, n)
                remaining -= n
                left -= n
            }
            partHashes += part.digest()
        }
        check(input.read() == -1) { SOURCE_CHANGED }
    }
    return SourceHash(digest.digest().joinToString("") { "%02x".format(it) }, partHashes)
}

private fun InputStream.verifiedPart(length: Int, expected: ByteArray): ByteArray {
    val bytes = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val count = read(bytes, offset, length - offset)
        check(count > 0) { SOURCE_CHANGED }
        offset += count
    }
    check(RelayCrypto.sha(bytes).contentEquals(expected)) { SOURCE_CHANGED }
    return bytes
}

private fun Relay.newManifest(
    file: File, name: String, mime: String, size: Long, source: SourceHash,
    receiver: String, health: RelayHealth,
): JSONObject {
    val id = UUID.randomUUID().toString()
    val sender = local
    val key = RelayCrypto.derive(secret, id, sender, receiver)
    val metadata = JSONObject(mapOf(
        "fileName" to name, "mimeType" to mime, "fileSize" to size,
        "modifiedTime" to file.lastModified() / 1000, "sha256" to source.sha256,
    )).toString().toByteArray()
    val nonce = RelayCrypto.metadataNonce(id)
    val ciphertext = RelayCrypto.crypt(true, key, nonce, RelayCrypto.metadataAad(id, sender, receiver), metadata)
    return JSONObject(mapOf(
        "version" to 1, "transferId" to id, "senderRelayDeviceId" to sender, "receiverRelayDeviceId" to receiver,
        "createdAt" to health.serverTime, "expiresAt" to health.expiresAt, "partSize" to RelayCrypto.PART,
        "partCount" to source.parts.size, "ciphertextSize" to size + source.parts.size * 16L,
        "encryption" to "AES-256-GCM",
        "metadataCiphertext" to RelayCrypto.encode(ciphertext.copyOfRange(0, ciphertext.size - 16)),
        "metadataNonce" to RelayCrypto.encode(nonce),
        "metadataTag" to RelayCrypto.encode(ciphertext.copyOfRange(ciphertext.size - 16, ciphertext.size)),
    ))
}

internal suspend fun Relay.send(
    file: File,
    name: String,
    mime: String,
    peer: String,
    journalDirectory: File,
    onPublishing: suspend (String, Long) -> Unit = { _, _ -> },
    progress: suspend (String, Long, Long, String) -> Unit,
): RelaySendResult = withContext(Dispatchers.IO) {
    require(file.isFile)
    val receiver = RelayCrypto.id(secret, peer)
    if (json("GET", "/v1/devices/$receiver")["registered"] != true) throw RelayPeerUnavailable()
    val size = file.length()
    val source = fingerprint(file, size)
    // The same picked URI can have a different cache filename and mtime on
    // every send. Bind the journal to the content and the user-visible name.
    val identity = JSONArray(listOf(endpoint, local, receiver, name, mime, size, source.sha256))
    val key = RelayCrypto.encode(RelayCrypto.sha(identity.toString().toByteArray()))
    val journal = File(journalDirectory, "$key.json")
    val lock = uploadLocks[key.hashCode() and (uploadLocks.size - 1)]
    lock.withLock {
        val health = health()
        val previous = if (atomicExists(journal)) {
            val saved = JSONObject(atomicRead(journal))
            val old = saved.getJSONObject("manifest")
            saved.takeIf {
                it.getString("source") == key && old.getLong("expiresAt") > health.serverTime &&
                    old.getString("senderRelayDeviceId") == local && old.getString("receiverRelayDeviceId") == receiver
            }
        } else null
        // Keep the original encrypted metadata verbatim, even if copy timestamps
        // changed. Never re-encrypt metadata under the same transfer ID.
        val state = previous ?: JSONObject().put("source", key)
            .put("manifest", newManifest(file, name, mime, size, source, receiver, health))
            .also { atomicWrite(journal, it.toString()) }
        val manifest = state.getJSONObject("manifest")
        val id = manifest.getString("transferId")
        var sent = 0L
        try {
            progress(id, 0, size, "preparing")
            if (!state.has("parts")) {
                val count = source.parts.size
                val session = json("POST", "/v1/transfers", mapOf(
                    "transferId" to id, "receiverRelayDeviceId" to receiver, "partSize" to RelayCrypto.PART,
                    "partCount" to count, "expiresAt" to manifest.getLong("expiresAt"),
                ))
                val uploadId = session.text("uploadId")
                require(uploadId.isNotBlank() && session.text("transferId") == id &&
                    session.number("partCount") == count.toLong() && session.number("partSize") == RelayCrypto.PART.toLong())
                val uploaded = session["uploadedParts"].asRows().associate { it.number("partNumber") to it.text("etag") }
                val transferKey = RelayCrypto.derive(secret, id, local, receiver)
                val parts = JSONArray()
                file.inputStream().use { input ->
                    for (part in 1..count) {
                        currentCoroutineContext().ensureActive()
                        val length = minOf(RelayCrypto.PART.toLong(), size - sent).toInt()
                        val plain = input.verifiedPart(length, source.parts[part - 1])
                        val etag = uploaded[part.toLong()]?.takeIf { it.isNotBlank() } ?: run {
                            val encrypted = RelayCrypto.crypt(
                                true, transferKey, RelayCrypto.nonce(id, part),
                                RelayCrypto.aad(id, local, receiver, part, length), plain,
                            )
                            val path = "/v1/transfers/$id/parts/$part?uploadId=${URLEncoder.encode(uploadId, "UTF-8")}"
                            JSONObject(String(request("PUT", path, encrypted, binary = true))).getString("etag")
                        }
                        require(etag.isNotBlank())
                        parts.put(JSONObject().put("partNumber", part).put("etag", etag))
                        sent += length
                        progress(id, sent, size, "uploading")
                    }
                    check(input.read() == -1 && file.length() == size) { SOURCE_CHANGED }
                }
                // A lost 'complete' response must resume directly at complete,
                // even if the Worker has already retired the upload session.
                state.put("uploadId", uploadId).put("parts", parts)
                atomicWrite(journal, state.toString())
            }
            onPublishing(id, manifest.getLong("expiresAt"))
            progress(id, size, size, "publishing")
            val data = JSONObject().put("manifest", manifest).put("uploadId", state.getString("uploadId"))
                .put("parts", state.getJSONArray("parts"))
            val reply = JSONObject(String(request("POST", "/v1/transfers/$id/complete", data.toString().toByteArray())))
            val status = reply.getString("status")
            require(reply.getString("transferId") == id && status in setOf("stored", "delivered"))
            journal.delete()
            RelaySendResult(id, status == "delivered")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Legacy v1 retires the multipart task on complete. A lost response
            // followed by 404 is ambiguous. Never start another delivery silently.
            val unconfirmed = state.has("parts") && e is RelayHttpError && e.status == 404
            if (unconfirmed || (e is RelayHttpError && e.status == 410)) journal.delete()
            progress(id, sent, size, "failed")
            if (unconfirmed) throw IllegalStateException(
                "中转服务找不到原任务，文件可能已经送达。请先核对接收设备，再决定是否重新发送。", e
            )
            throw e
        }
    }
}
