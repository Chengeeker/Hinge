package com.hinge.office

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneWireTest {
    @get:Rule val folder = TemporaryFolder()
    private val ignoreProgress: (Int, Long, File?) -> Unit = { _, _, _ -> }

    /** Both endpoints are real loopback sockets. Fail the test on either thread's errors. */
    private fun exchange(remote: (Socket) -> Unit, local: (Socket) -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                Socket(server.inetAddress, server.localPort).use { client ->
                    server.accept().use { accepted ->
                        val other = executor.submit { accepted.use(remote) }
                        client.use(local)
                        other.get(5, TimeUnit.SECONDS)
                    }
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun source(name: String, bytes: ByteArray) = mapOf(
        "name" to name, "sizeBytes" to bytes.size.toLong(), "mimeType" to "application/octet-stream",
        "path" to folder.newFile().apply { writeBytes(bytes) }.path,
    )

    private fun content(size: Long) = listOf(mapOf(
        "name" to "视频.mp4", "sizeBytes" to size, "mimeType" to "video/mp4", "uri" to "content://media/42",
    ))

    @Test(timeout = 15_000) fun transfersBothWaysAndPreservesExistingAndDuplicateNames() {
        val data = ByteArray(512 * 1024 + 13) { (it * 37).toByte() }
        val files = listOf(source("相片.jpg", data), source("相片.jpg", byteArrayOf()), source("清单", byteArrayOf(7)))
        for (reverse in listOf(false, true)) {
            val directory = folder.newFolder()
            File(directory, "相片.jpg").writeText("保留")
            val sent = mutableListOf<File>()
            val received = mutableListOf<File>()
            val starts = mutableListOf<Int>()
            val sender: (Socket) -> Unit = { socket ->
                PhoneWire.send(socket, "发送手机", files) { index, count, saved ->
                    if (count == 0L && saved == null) starts += index
                    if (saved != null) {
                        assertEquals(files[index]["path"], saved.path)
                        assertEquals(saved.length(), count)
                        sent += saved
                    }
                }
                assertFalse(socket.isClosed)
            }
            val receiver: (Socket) -> Unit = { socket ->
                PhoneWire.receive(socket, { offer ->
                    assertEquals("发送手机", offer.sender)
                    assertEquals(listOf("相片.jpg", "相片.jpg", "清单"), offer.items.map { it.name })
                    assertEquals(listOf(data.size.toLong(), 0L, 1L), offer.items.map { it.size })
                    assertEquals(1, directory.listFiles()!!.size)
                    true
                }, { directory }) { index, count, saved ->
                    if (saved != null) {
                        assertEquals(index, received.size)
                        assertEquals(saved.length(), count)
                        received += saved
                    }
                }
                assertFalse(socket.isClosed)
            }
            if (reverse) exchange(sender, receiver) else exchange(receiver, sender)
            assertEquals(listOf(0, 1, 2), starts)
            assertEquals(3, sent.size)
            assertEquals(listOf("相片 (1).jpg", "相片 (2).jpg", "清单"), received.map { it.name })
            sent.zip(received).forEach { (src, dst) -> assertArrayEquals(src.readBytes(), dst.readBytes()) }
            assertEquals("保留", File(directory, "相片.jpg").readText())
            assertEquals(4, directory.listFiles()!!.size)
        }
    }

    @Test(timeout = 10_000) fun rejectionSendsNoBodyAndNeverConsultsDestination() {
        val files = content(1)
        exchange({ socket ->
            PhoneWire.receive(socket, {
                socket.soTimeout = 150
                assertThrows(SocketTimeoutException::class.java) { socket.getInputStream().read() }
                socket.soTimeout = 3_000
                false
            }, { error("No files before approval") }) { _, _, _ -> error("Unexpected receive") }
            assertEquals(-1, socket.getInputStream().read())
        }) { socket ->
            assertThrows(IOException::class.java) {
                PhoneWire.send(socket, "A", files, openStream = { error("Opened before consent") }) {
                    _, _, _ -> error("Unexpected send")
                }
            }
        }
    }

    @Test(timeout = 10_000) fun contentStreamReadsOnceWithoutAFilePathAndClosesAfterSending() {
        val directory = folder.newFolder()
        val bytes = ByteArray(350_000) { it.toByte() }
        val files = content(bytes.size.toLong())
        var opens = 0
        var closes = 0
        var receipt: File? = null
        exchange({ socket ->
            PhoneWire.receive(socket, {
                assertEquals(PhoneItem("视频.mp4", bytes.size.toLong(), "video/mp4"), it.items.single())
                true
            }, { directory }, progress = ignoreProgress)
        }) { socket ->
            PhoneWire.send(socket, "A", files, openStream = { row ->
                assertEquals("content://media/42", row["uri"])
                opens++
                object : ByteArrayInputStream(bytes) {
                    override fun close() {
                        closes++
                        super.close()
                    }
                }
            }) { _, _, saved -> receipt = saved }
        }
        assertEquals(1, opens)
        assertEquals(1, closes)
        assertEquals(File("视频.mp4"), receipt)
        assertArrayEquals(bytes, File(directory, "视频.mp4").readBytes())
    }

    @Test(timeout = 10_000) fun shortOrOverlongContentStreamCannotCompleteOrPublish() {
        for (actual in listOf(2, 4)) {
            val directory = folder.newFolder()
            exchange({ socket ->
                assertThrows(IOException::class.java) {
                    PhoneWire.receive(socket, { true }, { directory }) { _, _, saved -> assertTrue(saved == null) }
                }
            }) { socket ->
                assertThrows(IOException::class.java) {
                    PhoneWire.send(socket, "A", content(3), openStream = { ByteArrayInputStream(ByteArray(actual)) }) {
                        _, _, saved -> assertTrue(saved == null)
                    }
                }
            }
            assertTrue(directory.listFiles()!!.isEmpty())
        }
    }

    @Test(timeout = 10_000) fun lostSaveReceiptStillReportsTheDurableFileOnlyToTheReceiver() {
        val data = byteArrayOf(1, 2, 3)
        val files = listOf(source("a", data))
        val directory = folder.newFolder()
        val received = mutableListOf<File>()
        exchange({ socket ->
            assertThrows(IOException::class.java) {
                PhoneWire.receive(socket, { true }, { directory }) { _, _, saved ->
                    if (saved == null) socket.shutdownOutput() else received += saved
                }
            }
        }) { socket ->
            assertThrows(IOException::class.java) {
                PhoneWire.send(socket, "A", files) { _, _, saved -> assertTrue(saved == null) }
            }
        }
        assertArrayEquals(data, received.single().readBytes())
    }

    @Test(timeout = 15_000) fun eighthReplyLostResendsOnlyNinthAndTenthEvenWithTheSameName() {
        val files = (1..10).map { source("photo.jpg", byteArrayOf(it.toByte())) }
        val directory = folder.newFolder()
        var savedCount = 0
        var committing: Int? = null
        exchange({ socket ->
            assertThrows(IOException::class.java) {
                PhoneWire.receive(socket, { true }, { directory }) { i, n, saved ->
                    if (i == 7 && n == 0L && saved == null) socket.shutdownOutput()
                }
            }
        }) { socket ->
            assertThrows(IOException::class.java) {
                PhoneWire.send(socket, "A", files, committing = { i, _ -> committing = i }) { _, _, saved ->
                    if (saved != null) {
                        savedCount++
                        committing = null
                    }
                }
            }
        }
        val result = phoneRemainder(files.size, savedCount, committing)
        assertEquals(PhoneRemainder(7, 1, 2), result)
        assertEquals(8, directory.listFiles()!!.size)
        exchange({ socket ->
            PhoneWire.receive(socket, { it.items.size == 2 }, { directory }, progress = ignoreProgress)
        }) { socket ->
            PhoneWire.send(socket, "A", files.drop(result.skip), progress = ignoreProgress)
        }
        assertEquals((1..10).toList(), directory.listFiles()!!.map { it.readBytes().single().toInt() }.sorted())
        assertEquals(PhoneRemainder(7, 0, 3), phoneRemainder(10, 7, null))
        assertEquals(PhoneRemainder(9, 1, 0), phoneRemainder(10, 9, 9))
    }

    private fun manifest(name: String = "a", size: Long = 3L, count: Int = 1): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(0x48504631)
            it.writeShort(count)
            it.writeUTF("A") // ASCII here uses the same bytes as length-prefixed UTF-8.
            it.writeUTF(name)
            it.writeLong(size)
            it.writeUTF("application/octet-stream")
        }
        return bytes.toByteArray()
    }

    @Test(timeout = 10_000) fun rejectsUnsafeOrUnboundedOffersBeforePrompting() {
        for (header in listOf(
            manifest("../a"), manifest("..\\a"), manifest("/a"), manifest(".nomedia"),
            manifest("a".repeat(241)), manifest("a\u202Egpj.exe"), manifest(size = -1),
            manifest(size = Long.MAX_VALUE), manifest(count = 0), manifest(count = 257),
        )) {
            exchange({ socket ->
                assertThrows(IOException::class.java) {
                    PhoneWire.receive(socket, { error("Invalid offer was shown") }, { error("Invalid path") }, progress = ignoreProgress)
                }
            }) { it.getOutputStream().write(header) }
        }
    }

    @Test(timeout = 10_000) fun corruptAndTruncatedBodiesLeaveNoFilesOrSuccessEvents() {
        for (payload in listOf(ByteArray(2), ByteArray(3 + 31), ByteArray(3 + 32))) {
            val directory = folder.newFolder()
            exchange({ socket ->
                assertThrows(IOException::class.java) {
                    PhoneWire.receive(socket, { true }, { directory }) { _, _, saved ->
                        assertTrue(saved == null)
                    }
                }
            }) { socket ->
                val output = socket.getOutputStream()
                output.write(manifest())
                assertEquals(1, socket.getInputStream().read())
                output.write(payload)
                socket.shutdownOutput()
                assertEquals(3, socket.getInputStream().read())
            }
            assertTrue(directory.listFiles()!!.isEmpty())
        }
    }

    @Test(timeout = 10_000) fun senderNeedsMatchingSaveReceiptEvenAfterWritingAllBytes() {
        val bytes = byteArrayOf(4, 5, 6)
        val files = listOf(source("a", bytes))
        for (reply in listOf(byteArrayOf(), byteArrayOf(3), byteArrayOf(2, 0, 0) + ByteArray(32),
            byteArrayOf(2, 0, 1) + MessageDigest.getInstance("SHA-256").digest(bytes))) {
            exchange({ socket ->
                val input = DataInputStream(socket.getInputStream())
                val expected = manifest()
                assertArrayEquals(expected, ByteArray(expected.size).also { input.readFully(it) })
                socket.getOutputStream().write(1)
                assertArrayEquals(bytes, ByteArray(3).also { input.readFully(it) })
                assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes),
                    ByteArray(32).also { input.readFully(it) })
                socket.getOutputStream().write(reply)
            }) { socket ->
                assertThrows(IOException::class.java) {
                    PhoneWire.send(socket, "A", files) { _, _, saved -> assertTrue(saved == null) }
                }
            }
        }
    }

    @Test(timeout = 10_000) fun idleReceiverTimesOutWithoutPublishingPartialFile() {
        val directory = folder.newFolder()
        exchange({ socket ->
            assertThrows(SocketTimeoutException::class.java) {
                PhoneWire.receive(socket, {
                    socket.soTimeout = 150
                    true
                }, { directory }) { _, _, saved -> assertTrue(saved == null) }
            }
        }) { socket ->
            socket.getOutputStream().write(manifest())
            assertEquals(1, socket.getInputStream().read())
            assertEquals(3, socket.getInputStream().read())
        }
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test(timeout = 10_000) fun changedSourceIsRejectedBeforeSendingManifest() {
        val files = listOf(source("a", byteArrayOf(1)) + ("sizeBytes" to 2L))
        exchange({ socket -> assertEquals(-1, socket.getInputStream().read()) }) { socket ->
            assertThrows(IOException::class.java) { PhoneWire.send(socket, "A", files, progress = ignoreProgress) }
        }
    }

    @Test(timeout = 15_000) fun noPromptOrDestinationOnReplayedOrModifiedSignedOffers() {
        val key = okhttp3.tls.HeldCertificate.Builder().commonName("Phone").ecdsa256().build().keyPair
        val legacy = manifest()
        val manifest = legacy.copyOfRange(4, legacy.size)
        val session = PhoneSession("123 456", ByteArray(32) { 42 }, true)
        val another = PhoneSession(session.code, ByteArray(32) { 35 }, true)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(0x48504632)
            out.write(manifest)
            PhoneProof.write(out, key, session, manifest)
        }
        val good = bytes.toByteArray()
        for ((binding, data) in listOf(
            null to good,
            session to legacy,
            another to good,
            session to good.clone().apply { this[8] = 'B'.code.toByte() }, // Same files, different sender.
            session to good.clone().apply { this[11] = 'b'.code.toByte() }, // Different filename.
            session to good.clone().apply { this[4 + manifest.size] = 0 }, // Invalid public key.
            session to good.clone().apply { this[4 + manifest.size + 91] = -1 }, // Oversized signature.
            session to good.clone().apply { this[lastIndex] = (last().toInt() xor 1).toByte() },
        )) {
            exchange({ socket ->
                assertThrows(IOException::class.java) {
                    PhoneWire.receive(socket, { error("Unexpected decision") }, { error("Unexpected file") },
                        binding, ignoreProgress)
                }
            }) { socket ->
                socket.getOutputStream().write(data)
                socket.shutdownOutput()
            }
        }
    }
}
