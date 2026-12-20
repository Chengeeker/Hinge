package com.hinge.office

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneAllianceWireTest {
    @get:Rule val folder = TemporaryFolder()
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test(timeout = 25_000) fun legacyP2pTransportConfirmsOneBatchAndPreservesDuplicates() = batch(false, true)
    @Test(timeout = 25_000) fun wlanBandwidthNegotiationAndGatedOfferUseTheSameFileTransport() = batch(true, true)
    @Test(timeout = 25_000) fun declinedOfferNeverOpensTheSourceOrWritesAFile() = batch(false, false)
    @Test(timeout = 25_000) fun downloadTimeoutDoesNotSuggestVpnChanges() =
        batch(false, true, timeoutDownload = true)

    @Test(timeout = 25_000) fun easySharePinsBothConnectionsAndRequiresApprovalBeforeOpeningFiles() =
        batch(false, true, enhanced = true)

    @Test(timeout = 25_000) fun enhancedRefusalDoesNotOpenDownload() =
        batch(false, false, enhanced = true)

    @Test fun controlTimeoutMentionsVpnOnlyWhenActive() {
        for (active in listOf(false, true)) {
            val failure = assertThrows(IOException::class.java) {
                runBlocking {
                    PhoneAllianceWire.receiveOnRoute(loopback, 12345, { throw SocketTimeoutException() },
                        { _, _, _, _ -> error("Unexpected offer") }, { error("Unexpected download") },
                        vpnActive = active) { _, _, _, _ -> }
                }
            }
            assertFalse(failure is SocketTimeoutException)
            assertTrue(failure.message.orEmpty().contains("已加入直连"))
            assertEquals(active, failure.message.orEmpty().contains("VPN"))
        }
    }

    private fun batch(wlan: Boolean, accept: Boolean, timeoutDownload: Boolean = false,
                      enhanced: Boolean = false) = runBlocking<Unit> {
        val destination = folder.newFolder()
        val bytes = ByteArray(450_513) { (it * 57).toByte() }
        val files = listOf(
            mapOf("name" to "文档.bin", "sizeBytes" to bytes.size.toLong()),
            mapOf("name" to "文档.bin", "sizeBytes" to 0L),
        )
        val before = AtomicBoolean()
        val approved = AtomicBoolean()
        val opened = AtomicBoolean()
        val saved = mutableListOf<File>()
        val confirmed = mutableListOf<Int>()
        val cert = HeldCertificate.Builder().commonName("MTA test").ecdsa256().build()
        val identity = PhoneTls(cert.keyPair.private, cert.certificate)
        val session = if (enhanced) EasyShareSession.fresh(identity.pin) else null
        var brand: String? = null
        ServerSocket(0, 2, loopback).use { listener ->
            val sender = async(Dispatchers.IO) {
                runCatching {
                    PhoneAllianceWire.send(listener, identity, "设备 A", "ABC1", files, { row ->
                        check(approved.get())
                        opened.set(true)
                        if (row == files.first()) bytes.inputStream() else byteArrayOf().inputStream()
                    }, { it == loopback }, wlan, { before.set(true) },
                        easy = session, byNetworkName = enhanced, brandId = 10) { i, _, file ->
                        if (file != null) confirmed += i
                    }
                }
            }
            suspend fun receive() = PhoneAllianceWire.receiveOnRoute(loopback, listener.localPort,
                {
                    if (timeoutDownload && approved.get()) throw SocketTimeoutException("download")
                    Socket()
                },
                { senderName, first, count, size ->
                    assertTrue(before.get())
                    assertEquals("设备 A", senderName)
                    assertEquals(if (enhanced) "OPPO" else null, brand)
                    assertEquals(2, count)
                    assertEquals(bytes.size.toLong(), size)
                    assertEquals("文档.bin", first.name)
                    assertFalse(opened.get())
                    approved.set(accept)
                    accept
                }, { destination }, vpnActive = timeoutDownload, easy = session,
                onBrand = { brand = it }) { _, _, _, file -> if (file != null) saved += file }
            if (timeoutDownload) {
                val failure = runCatching { receive() }.exceptionOrNull()
                assertTrue(failure is SocketTimeoutException)
                assertEquals("download", failure?.message)
            } else assertEquals(accept, receive())
            val sent = withTimeout(6000) { sender.await() }
            if (accept && !timeoutDownload) {
                sent.getOrThrow()
                assertEquals(listOf(0, 1), confirmed)
                assertEquals(listOf("文档.bin", "文档 (1).bin"), saved.map { it.name })
                assertArrayEquals(bytes, saved.first().readBytes())
                assertEquals(0L, saved.last().length())
                assertEquals(2, destination.listFiles()!!.size)
            } else {
                assertTrue(sent.isFailure)
                assertFalse(opened.get())
                assertTrue(destination.listFiles()!!.isEmpty())
                assertTrue(confirmed.isEmpty())
            }
        }
    }

    private fun archive(vararg entries: String): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for (path in entries) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun reject(bytes: ByteArray, count: Int = 2, size: Long = 6L) {
        val target = folder.newFolder()
        val first = PhoneItem("a.bin", size, "application/octet-stream")
        val request = AllianceOffer("Guest", first, count, size)
        assertThrows(IOException::class.java) {
            AllianceArchive.receive(bytes.inputStream(), request, { target }, {}) { _, _, _, saved ->
                check(saved == null) { "A member was published before validating the entire batch" }
            }
        }
        assertTrue(target.listFiles()!!.isEmpty())
    }

    @Test fun untrustedArchivePathsNeverChooseDestinations() {
        listOf("../other.bin", "1/../other.bin", "/other.bin", "1/.hidden", "1/x\\y", "1/x\u202Etxt")
            .forEach { reject(archive("0/a.bin", it)) }
    }

    @Test fun wrongNameSizeCountAndTruncatedZipAreRejectedBeforePublication() {
        val valid = archive("0/a.bin", "1/b.bin")
        reject(archive("0/different.bin", "1/b.bin"))
        reject(valid, count = 1)
        reject(valid, size = 5)
        reject(valid, size = 7)
        reject(valid.copyOf(valid.size - 4))
    }

    @Test fun changedCentralChecksumAndHugeMetadataAreRejected() {
        val bytes = archive("0/a.bin", "1/b.bin")
        val directory = (0 until bytes.size - 4).last { i ->
            bytes[i].toInt() == 80 && bytes[i + 1].toInt() == 75 &&
                bytes[i + 2].toInt() == 1 && bytes[i + 3].toInt() == 2
        }
        bytes[directory + 16] = (bytes[directory + 16].toInt() xor 1).toByte()
        reject(bytes)
        val first = PhoneItem("a.bin", 3L, "application/octet-stream")
        assertThrows(IOException::class.java) { AllianceOffer("Guest", first, 257, 3L) }
        assertThrows(IOException::class.java) { AllianceOffer("Guest", first, 1, 4_000_000_001L) }
    }

    @Test fun localAndPublicHostsCannotBeSuppliedInAnExchange() {
        val source = PhoneLink(InetAddress.getByName("192.168.49.2") as java.net.Inet4Address, 24)
        for (host in listOf(loopback, InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)), source.local,
            InetAddress.getByName("192.168.1.1"), InetAddress.getByName("192.168.49.255"))) {
            assertThrows(IOException::class.java) {
                runBlocking {
                    PhoneAllianceWire.receive(host, 12345, source, { _, _, _, _ -> error("Unexpected offer") },
                        { error("Unexpected download") }) { _, _, _, _ -> }
                }
            }
        }
    }
}
