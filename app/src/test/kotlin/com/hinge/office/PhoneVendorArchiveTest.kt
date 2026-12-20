package com.hinge.office

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneVendorArchiveTest {
    @get:Rule val folder = TemporaryFolder()
    private val content = byteArrayOf(1, 2, 3)
    private val first = PhoneItem("a.bin", 3L, "application/octet-stream")

    private fun archive(vararg paths: String) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for (path in paths) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun receive(bytes: ByteArray, count: Int, target: File): List<File> {
        val saved = mutableListOf<File>()
        val offer = AllianceOffer("Guest", first.copy(size = count * 3L), count, count * 3L)
        AllianceArchive.receive(bytes.inputStream(), offer, { target }, {}) { _, _, _, file ->
            if (file != null) saved += file
        }
        return saved
    }

    private fun reject(bytes: ByteArray, count: Int = 1) {
        val target = folder.newFolder()
        assertThrows(IOException::class.java) { receive(bytes, count, target) }
        assertTrue(target.listFiles()!!.isEmpty())
    }

    @Test fun vendorRootIsOnlyAMarkerAndIndexedNamesKeepBothFiles() {
        val target = folder.newFolder()
        val flat = receive(archive("/a.bin", "/图片.jpg"), 2, target)
        assertEquals(listOf("a.bin", "图片.jpg"), flat.map { it.name })
        val indexed = receive(archive("/0/a.bin", "/1/a.bin"), 2, target)
        assertEquals(listOf("a (1).bin", "a (2).bin"), indexed.map { it.name })
        for (file in flat + indexed) assertArrayEquals(content, file.readBytes())
        assertEquals(4, target.listFiles()!!.size)
    }

    @Test fun rejectsMixedRootsAndUnsafeOrMismatchedVendorNames() {
        reject(archive("/0/b.bin"))
        reject(archive("//a.bin"))
        listOf("b.bin", "1/b.bin", "//b.bin", "/../b.bin", "/1/../b.bin", "/1//b.bin",
            "/dir/b.bin", "/1/sub/b.bin", "/C:/b.bin", "/1/C:b.bin", "/1/\\b.bin", "/1/.hidden",
            "/1/\u202Etxt", "/123456789/b.bin", "/1/", "/").forEach {
            reject(archive("/0/a.bin", it), 2)
        }
    }

    @Test fun rejectsConflictingHeadersDuplicatePathsAndInvalidCrc() {
        val mismatch = archive("/a.bin")
        mismatch[31] = 'b'.code.toByte() // Local name disagrees with central directory.
        reject(mismatch)
        val duplicate = archive("/a.bin", "/b.bin")
        val names = duplicate.toString(Charsets.ISO_8859_1)
        for (i in listOf(names.indexOf("/b.bin"), names.lastIndexOf("/b.bin"))) {
            duplicate[i + 1] = 'a'.code.toByte()
        }
        reject(duplicate, 2)
        val corrupt = archive("/a.bin")
        val index = corrupt.toString(Charsets.ISO_8859_1).lastIndexOf("PK\u0001\u0002")
        corrupt[index + 16] = (corrupt[index + 16].toInt() xor 1).toByte()
        reject(corrupt)
    }

    @Test fun firstOpenFailureDoesNotReportAnAttemptOrStartAnArchive() {
        val out = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            AllianceArchive.write(out, listOf(first), { throw IOException("missing source") }) { _, _ ->
                error("Reported an unopened item")
            }
        }
        assertEquals(0, out.size())
    }

    @Test fun shortenedSecondSourceClosesInputsButNeverCompletesTheArchive() {
        val out = ByteArrayOutputStream()
        val closed = mutableListOf<Int>()
        assertThrows(EOFException::class.java) {
            AllianceArchive.write(out, listOf(first, first.copy(name = "b.bin")), { index ->
                object : ByteArrayInputStream(content.copyOf(3 - index)) {
                    override fun close() { closed += index }
                }
            }) { _, _ -> }
        }
        assertEquals(listOf(0, 1), closed)
        assertTrue(out.size() > 0)
        val file = folder.newFile()
        file.writeBytes(out.toByteArray())
        assertThrows(IOException::class.java) { ZipFile(file).use { } }
    }

    @Test fun onlySuccessfulUploadsWriteTheLastHttpChunk() {
        fun response(cancel: Boolean, extra: Boolean): String {
            val sent = ByteArrayOutputStream()
            val socket = object : Socket() {
                override fun getInputStream() = "GET /download?taskId=1 HTTP/1.1\r\n\r\n".byteInputStream()
                override fun getOutputStream() = sent
                override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
            }
            socket.use {
                val body = AllianceHttp(it, false).upload("1")
                fun send() = AllianceArchive.write(body, listOf(first), {
                    (if (extra) content.copyOf(4) else content).inputStream()
                }) { _, bytes -> if (cancel && bytes > 0) throw CancellationException() }
                when {
                    cancel -> assertThrows(CancellationException::class.java) { send() }
                    extra -> assertThrows(IOException::class.java) { send() }
                    else -> send()
                }
            }
            return sent.toString("ISO-8859-1")
        }
        assertTrue(response(false, false).endsWith("\r\n0\r\n\r\n"))
        assertFalse(response(true, false).endsWith("\r\n0\r\n\r\n"))
        assertFalse(response(false, true).endsWith("\r\n0\r\n\r\n"))
    }
}
