package com.hinge.office

import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** The compatibility channel offers only a first name, count and total, not an authenticated manifest. */
internal data class AllianceOffer(val sender: String, val first: PhoneItem, val count: Int, val total: Long,
                                  val allowRootPrefix: Boolean = true) {
    init {
        if (count !in 1..256 || total !in 0L..4_000_000_000L) throw IOException("互传联盟每批最多 256 项、4 GB")
        PhoneWire.validate(PhoneOffer(sender, listOf(first)))
    }
}

internal object AllianceArchive {
    private const val BUFFER = 128 * 1024
    private const val RESERVE = 8L * 1024 * 1024

    private fun transfer(input: InputStream, out: OutputStream, limit: Long, buffer: ByteArray,
                         pulse: (Long) -> Unit, crc: CRC32? = null): Long {
        var size = 0L
        var tick = System.nanoTime()
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return size
            if (read == 0 || size + read > limit) throw IOException("互传文件超过申报大小")
            out.write(buffer, 0, read)
            crc?.update(buffer, 0, read)
            size += read
            val now = System.nanoTime()
            if (now - tick >= 100_000_000) {
                pulse(size)
                tick = now
            }
        }
    }

    fun write(out: OutputStream, items: List<PhoneItem>, open: (Int) -> InputStream, progress: (Int, Long) -> Unit) {
        val buffer = ByteArray(BUFFER)
        // ZipOutputStream.close() finishes even on failure. Discard that cleanup output and
        // leave the HTTP body unfinished on error. The caller owns the enclosing TLS socket.
        val sink = object : OutputStream() {
            var active = true
            override fun write(b: Int) { if (active) out.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { if (active) out.write(b, off, len) }
        }
        ZipOutputStream(sink).use { zip ->
            try {
                zip.setLevel(Deflater.NO_COMPRESSION)
                items.forEachIndexed { i, item ->
                    open(i).use { input ->
                        progress(i, 0)
                        zip.putNextEntry(ZipEntry("$i/${item.name}"))
                        val size = transfer(input, zip, item.size, buffer, { n -> progress(i, n) })
                        if (size != item.size) throw EOFException("分享文件大小已变化")
                    }
                    zip.closeEntry()
                    progress(i, item.size)
                }
                zip.finish()
            } finally {
                sink.active = false
            }
        }
        out.close() // Only a complete ZIP may send the final HTTP chunk.
    }

    private fun invalid(): Nothing = throw IOException("互传文件内容与请求不符")

    private fun leaf(path: String): String {
        val prefix = path.substringBeforeLast('/', "")
        if (path.startsWith('/') || (prefix.isNotEmpty() && !prefix.matches(Regex("[0-9]{1,8}")))) invalid()
        return path.substringAfterLast('/')
    }

    // Bound the non-Zip64 directory before ZipFile can allocate its index for an untrusted archive.
    private fun checkDirectory(file: File, offer: AllianceOffer): Boolean {
        val count = offer.count
        RandomAccessFile(file, "rw").use { input ->
            val end = input.length() - 22
            if (end < 0) throw IOException("互传文件不完整")
            input.seek(end)
            fun uint() = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
            fun ushort() = java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xffff
            if (uint() != 0x06054b50L || uint() != 0L || ushort() != count || ushort() != count) {
                throw IOException("互传文件清单与请求不符")
            }
            val directorySize = uint()
            val start = uint()
            if (directorySize !in (46L * count)..(4096L * count) || start + directorySize != end || ushort() != 0) {
                throw IOException("不支持的互传文件目录")
            }
            // Android 14+ rejects leading slashes before ZipFile exposes the entries.
            // Some vivo archives mark every entry this way. Validate both headers, then
            // replace only that byte in this temporary copy, keeping all offsets intact.
            input.seek(start + 46)
            if (input.read() != '/'.code) return false
            if (!offer.allowRootPrefix) invalid()
            var pos = start
            repeat(count) { i ->
                if (pos + 46 > end) invalid()
                input.seek(pos)
                if (uint() != 0x02014b50L) invalid()
                input.seek(pos + 28)
                val length = ushort()
                val next = pos + 46 + length + ushort() + ushort()
                if (length !in 2..4096 || next > end) invalid()
                input.seek(pos + 42)
                val local = uint()
                val bytes = ByteArray(length).also { input.readFully(it) }
                if (bytes[0] != '/'.code.toByte()) invalid()
                val name = leaf(bytes.decodeToString(1, length, throwOnInvalidSequence = true))
                if (i == 0 && name != offer.first.name) invalid()
                PhoneWire.validate(PhoneOffer(offer.sender, listOf(offer.first.copy(name = name))))
                if (local + 30 + length > start) invalid()
                input.seek(local)
                if (uint() != 0x04034b50L) invalid()
                input.seek(local + 26)
                if (ushort() != length || local + 30 + length + ushort() > start) invalid()
                if (!bytes.contentEquals(ByteArray(length).also { input.readFully(it) })) invalid()
                input.seek(local + 30)
                input.write('_'.code)
                input.seek(pos + 46)
                input.write('_'.code)
                pos = next
            }
            if (pos != end) invalid()
            return true
        }
    }

    /** No extraction by entry path, no subdirectories or links. Validate all sizes and CRCs before publication. */
    fun receive(input: InputStream, offer: AllianceOffer, directory: (PhoneItem) -> File, pulse: () -> Unit,
                progress: (Int, PhoneItem, Long, File?) -> Unit) {
        val buffer = ByteArray(BUFFER)
        fun target(item: PhoneItem): File {
            val dir = directory(item)
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("无法创建保存目录")
            return dir
        }
        val root = target(offer.first)
        val free = root.usableSpace
        if (free > 0 && free < 2 * offer.total + RESERVE) throw IOException("空间不足，互传联盟接收需要临时保存压缩包")
        val archive = File.createTempFile(".hinge-alliance-", ".part", root)
        val staged = mutableListOf<Pair<PhoneItem, File>>()
        try {
            val overhead = offer.total / 100 + offer.count * 2048L + 65536
            FileOutputStream(archive).use { transfer(input, it, offer.total + overhead, buffer, { pulse() }) }
            val rootMarker = checkDirectory(archive, offer)
            ZipFile(archive).use { zip ->
                val entries = zip.entries()
                var left = offer.total
                val paths = hashSetOf<String>()
                repeat(offer.count) { i ->
                    if (!entries.hasMoreElements()) throw IOException("互传文件数量不符")
                    val entry = entries.nextElement()
                    val path = if (rootMarker) entry.name.drop(1) else entry.name
                    val name = leaf(path)
                    if (entry.isDirectory || !paths.add(path) ||
                        entry.size !in 0L..left || entry.crc < 0 || (i == 0 && name != offer.first.name)
                    ) invalid()
                    // Do not let a remote MIME claim choose the destination for unrelated entries.
                    val item = PhoneItem(name, entry.size, "application/octet-stream")
                    PhoneWire.validate(PhoneOffer(offer.sender, listOf(item)))
                    left -= item.size
                    val file = File.createTempFile(".hinge-alliance-", ".part", target(item))
                    staged += item to file
                    progress(i, item, 0, null)
                    val crc = CRC32()
                    FileOutputStream(file).use { output ->
                        val actual = zip.getInputStream(entry).use {
                            transfer(it, output, item.size, buffer, { n -> pulse(); progress(i, item, n, null) }, crc)
                        }
                        if (actual != item.size || crc.value != entry.crc) throw IOException("互传文件校验失败")
                        output.fd.sync()
                    }
                }
                if (entries.hasMoreElements() || left != 0L) throw IOException("互传文件总大小不符")
            }
            staged.forEachIndexed { i, (item, file) ->
                pulse()
                val saved = PhoneWire.publish(file, checkNotNull(file.parentFile), item.name)
                progress(i, item, item.size, saved)
            }
        } finally {
            staged.forEach { it.second.delete() }
            archive.delete()
        }
    }
}
