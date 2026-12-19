package com.hinge.office

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.KeyPair
import java.security.MessageDigest

internal data class PhoneItem(val name: String, val size: Long, val mime: String)
internal data class PhoneOffer(val sender: String, val items: List<PhoneItem>, val verifiedId: String? = null)

/**
 * One batch per TLS connection. Only HPF2 can prove both phones' identities.
 * Both versions wait for consent, then transfer each file with a save receipt.
 * No peer-supplied paths, resume offsets, workspace commands or automatic retries.
 */
internal object PhoneWire {
    private const val MAGIC = 0x48504631 // HPF1
    private const val SIGNED = 0x48504632 // HPF2
    private const val DECLINED = 0
    private const val ACCEPTED = 1
    private const val SAVED = 2
    private const val FAILED = 3
    private const val MAX_ITEMS = 256
    private const val MAX_BYTES = 1L shl 40
    private const val NAME_BYTES = 240 // Leave space for the collision suffix.
    private const val MIME_BYTES = 128
    private const val SENDER_BYTES = 256
    private const val BUFFER_BYTES = 128 * 1024
    private const val IO_TIMEOUT_MS = 60_000
    private const val DECISION_TIMEOUT_MS = 75_000
    private const val UPDATE_NANOS = 100_000_000L

    fun send(
        socket: Socket,
        sender: String,
        files: List<Map<String, Any?>>,
        openStream: ((Map<String, Any?>) -> InputStream)? = null,
        session: PhoneSession? = null,
        expectedReceiverId: String? = null,
        signingKey: () -> KeyPair = PhoneProof::signingKey,
        committing: (Int, String?) -> Unit = { _, _ -> },
        progress: (index: Int, bytes: Long, saved: File?) -> Unit,
    ): String? {
        // A shortcut is an exact key selection. Never fall back to a similar-looking
        // device or HPF1, even to send the sender name or the list of files.
        val receiverId = session?.receiverOn(socket)
        if ((session?.signedOffers == true && receiverId == null) ||
            (expectedReceiverId != null && receiverId != expectedReceiverId)) {
            runCatching { socket.close() }
            throw IOException("无法确认接收手机的身份，请重新选择并核对设备")
        }
        validateCount(files.size)
        val sources = if (openStream == null) files.map {
            File(it["path"] as? String ?: throw IOException("文件路径缺失"))
        } else null
        val items = files.mapIndexed { index, row ->
            val source = sources?.get(index)
            if (source != null && (!source.isFile || !source.canRead())) throw IOException("无法读取分享文件")
            val expected = (row["sizeBytes"] as? Number)?.toLong()
            val size = source?.length() ?: expected ?: throw IOException("无法确定分享文件大小")
            if (expected != null && expected != size) throw IOException("分享文件大小已变化")
            PhoneItem(
                (row["name"] as? String).orEmpty().ifBlank { source?.name.orEmpty() },
                size,
                (row["mimeType"] as? String).orEmpty().ifBlank { "application/octet-stream" },
            )
        }
        val offer = PhoneOffer(sender, items)
        validate(offer)
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val input = DataInputStream(socket.getInputStream())
        socket.soTimeout = DECISION_TIMEOUT_MS
        val header = manifest(offer)
        if (session?.signedOffers == true) {
            output.writeInt(SIGNED)
            output.write(header)
            PhoneProof.write(output, signingKey(), session, header)
        } else {
            output.writeInt(MAGIC)
            output.write(header)
        }
        output.flush()
        when (input.readUnsignedByte()) {
            ACCEPTED -> Unit
            DECLINED -> throw IOException("对方未接收本次分享")
            else -> throw IOException("对方未确认接收")
        }

        socket.soTimeout = IO_TIMEOUT_MS
        val buffer = ByteArray(BUFFER_BYTES)
        for ((index, item) in items.withIndex()) {
            val source = sources?.get(index)
            // Content providers may be slow or one-shot. Open only the approved
            // item, exactly once, and hash as it is written to the socket.
            val content = openStream?.invoke(files[index]) ?: checkNotNull(source).inputStream()
            val digest = content.use { stream ->
                val hash = copy(stream, output, item.size, buffer) { progress(index, it, null) }
                if (stream.read() != -1) throw IOException("分享文件大小已变化")
                hash
            }
            // Once the digest may have reached the receiver a lost reply must
            // not cause the same file to be offered again automatically.
            committing(index, receiverId)
            output.write(digest)
            output.flush()
            val result = input.readUnsignedByte()
            if (result == FAILED) throw PhoneSaveRejected()
            if (result != SAVED || input.readUnsignedShort() != index ||
                !MessageDigest.isEqual(digest, input.readDigest())
            ) throw IOException("对方未能确认保存文件")
            progress(index, item.size, source ?: File(item.name))
        }
        return receiverId
    }

    fun receive(
        socket: Socket,
        decide: (PhoneOffer) -> Boolean,
        directory: (PhoneItem) -> File,
        session: PhoneSession? = null,
        progress: (index: Int, bytes: Long, saved: File?) -> Unit,
    ) {
        socket.soTimeout = IO_TIMEOUT_MS
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val version = input.readInt()
        val expected = if (session?.signedOffers == true) SIGNED else MAGIC
        if (version != expected)
            throw IOException("不支持的手机互传协议")
        val count = input.readUnsignedShort()
        validateCount(count)
        val sender = input.readText(SENDER_BYTES)
        val offer = PhoneOffer(sender, List(count) {
            PhoneItem(input.readText(NAME_BYTES), input.readLong(), input.readText(MIME_BYTES))
        })
        validate(offer)
        // No ID is accepted from a name, LAN/BLE discovery, or a previous connection.
        val request = if (version == SIGNED) {
            offer.copy(verifiedId = PhoneProof.verify(input, checkNotNull(session), manifest(offer)))
        } else offer
        val accepted = decide(request)
        output.writeByte(if (accepted) ACCEPTED else DECLINED)
        output.flush()
        if (!accepted) return

        val buffer = ByteArray(BUFFER_BYTES)
        for ((index, item) in offer.items.withIndex()) {
            val saved = try {
                save(input, directory(item), item, buffer) { progress(index, it, null) }
            } catch (failure: IOException) {
                runCatching { output.writeByte(FAILED); output.flush() }
                throw failure
            }
            try {
                output.writeByte(SAVED)
                output.writeShort(index)
                output.write(saved.second)
                output.flush()
            } finally {
                // The local file remains valid even if the sender went offline.
                progress(index, item.size, saved.first)
            }
        }
    }

    private fun save(
        input: DataInputStream,
        directory: File,
        item: PhoneItem,
        buffer: ByteArray,
        progress: (Long) -> Unit,
    ): Pair<File, ByteArray> {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("无法创建保存目录")
        }
        val space = directory.usableSpace
        if (space > 0 && item.size > space) throw IOException("保存空间不足")
        val temp = File.createTempFile(".hinge-", ".part", directory)
        try {
            val digest = FileOutputStream(temp).use { stream ->
                val hash = copy(input, stream, item.size, buffer, progress)
                if (!MessageDigest.isEqual(hash, input.readDigest())) throw IOException("文件校验失败")
                stream.fd.sync()
                hash
            }
            if (temp.length() != item.size) throw IOException("文件保存不完整")
            return publish(temp, directory, item.name) to digest
        } finally {
            temp.delete()
        }
    }

    internal fun publish(temp: File, directory: File, name: String): File {
        val split = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val stem = name.substring(0, split)
        val extension = name.substring(split)
        for (number in 0..9999) {
            val candidate = File(directory, if (number == 0) name else "$stem ($number)$extension")
            // Reserve exclusively, even when two senders finish at the same time.
            if (!candidate.createNewFile()) continue
            if (temp.renameTo(candidate)) return candidate
            candidate.delete()
            throw IOException("无法保存接收文件")
        }
        throw IOException("同名文件过多")
    }

    private fun copy(
        input: InputStream,
        output: OutputStream,
        size: Long,
        buffer: ByteArray,
        progress: (Long) -> Unit,
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        progress(0L)
        var last = System.nanoTime()
        while (bytes < size) {
            val count = input.read(buffer, 0, minOf(size - bytes, buffer.size.toLong()).toInt())
            if (count < 0) throw EOFException("文件传输中断")
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            bytes += count
            val now = System.nanoTime()
            if (bytes < size && now - last >= UPDATE_NANOS) {
                progress(bytes)
                last = now
            }
        }
        return digest.digest()
    }

    private fun validateCount(count: Int) {
        if (count !in 1..MAX_ITEMS) throw IOException("每次可分享 1 至 $MAX_ITEMS 个文件")
    }

    internal fun validate(offer: PhoneOffer) {
        validateCount(offer.items.size)
        fun valid(text: String, limit: Int) = text.isNotBlank() && text.length <= limit &&
            text.toByteArray().size <= limit && text.none {
                it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
            }
        if (!valid(offer.sender, SENDER_BYTES)) throw IOException("无效的设备名称")
        var remaining = MAX_BYTES
        for (item in offer.items) {
            if (item.size !in 0L..remaining) throw IOException("无效的分享大小")
            remaining -= item.size
            if (!valid(item.name, NAME_BYTES) || item.name.startsWith('.') || item.name.endsWith('.') ||
                item.name != item.name.trim() || item.name.any { it in "\\/:*?\"<>|" }
            ) throw IOException("文件名过长或包含不支持的字符")
            if (!valid(item.mime, MIME_BYTES)) throw IOException("无效的文件类型")
        }
    }

    private fun manifest(offer: PhoneOffer): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeShort(offer.items.size)
            out.writeText(offer.sender)
            for (item in offer.items) {
                out.writeText(item.name)
                out.writeLong(item.size)
                out.writeText(item.mime)
            }
        }
        return bytes.toByteArray()
    }

    private fun DataOutputStream.writeText(value: String) {
        val bytes = value.toByteArray()
        writeShort(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readText(limit: Int): String {
        val length = readUnsignedShort()
        if (length !in 1..limit) throw IOException("无效的分享信息长度")
        return ByteArray(length).also { readFully(it) }.decodeToString(throwOnInvalidSequence = true)
    }

    private fun DataInputStream.readDigest() = ByteArray(32).also { readFully(it) }
}

internal class PhoneSaveRejected : IOException("对方未能保存文件，请检查接收目录和可用空间")
