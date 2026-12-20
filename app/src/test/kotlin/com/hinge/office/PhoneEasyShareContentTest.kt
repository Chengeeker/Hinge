package com.hinge.office

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLException

class PhoneEasyShareContentTest {
    @get:Rule val folder = TemporaryFolder()
    private val local = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val message = "  来自手机 🔗\n" + "{ [ \" \\ \n".repeat(30)

    private fun identity(): PhoneTls {
        val cert = HeldCertificate.Builder().commonName("Easy Share test").ecdsa256().build()
        return PhoneTls(cert.keyPair.private, cert.certificate)
    }

    @Test fun textIsExplicitBoundedAndNeverInferredFromFilename() {
        val session = EasyShareSession.fresh("A".repeat(64))
        val row = PhoneSources.cacheText(folder.newFile(), message)
        assertEquals(message, EasyShareContent.outgoing(listOf(row), session))
        assertNull(EasyShareContent.outgoing(listOf(row.toMap()), session))
        assertNull(EasyShareContent.outgoing(listOf(row, row), session))
        assertNull(EasyShareContent.outgoing(listOf(row), null))
        val big = PhoneSources.cacheText(folder.newFile(), "\n".repeat(16000) + "end")
        assertNull(EasyShareContent.outgoing(listOf(big), session))
        assertFalse(row.toString().contains(message))
    }

    @Test fun textAliasesAreUnambiguousAndSizesAreValidated() {
        val session = EasyShareSession.fresh("B".repeat(64))
        val size = message.toByteArray().size.toLong()
        for (key in listOf("catShareText", "easyShareText")) {
            val data = JSONObject().put(key, message)
            for (total in listOf(0L, size)) assertArrayEquals(message.toByteArray(),
                EasyShareContent.incoming(data, session, 1, total))
            assertThrows(IOException::class.java) { EasyShareContent.incoming(data, null, 1, size) }
            assertThrows(IOException::class.java) { EasyShareContent.incoming(data, session, 2, size) }
            assertThrows(IOException::class.java) { EasyShareContent.incoming(data, session, 1, size + 1) }
            for (bad in listOf(1, " ", JSONObject.NULL, "字".repeat(11000)))
                assertThrows(IOException::class.java) { EasyShareContent.incoming(data.put(key, bad), session, 1, 0) }
        }
        val both = JSONObject().put("catShareText", message).put("easyShareText", message)
        assertThrows(IOException::class.java) { EasyShareContent.incoming(both, session, 1, size) }
    }

    @Test(timeout = 25_000) fun acceptedTextUsesOneConnectionAndIsPublishedAfterConsent() = exchange(true)
    @Test(timeout = 25_000) fun refusedTextDoesNotWriteFilesOrReportSuccess() = exchange(false)
    @Test(timeout = 25_000) fun wrongControlCertificateNeverReachesTheOffer() = exchange(false, true)

    private fun exchange(accept: Boolean, wrongPin: Boolean = false) = runBlocking<Unit> {
        val files = listOf(PhoneSources.cacheText(folder.newFile(), message))
        val target = folder.newFolder()
        val sent = mutableListOf<File>()
        var asked = false
        var connections = 0
        identity().use { server ->
            val session = EasyShareSession.fresh(server.pin)
            val remote = if (!wrongPin) session else EasyShareSession(session.token, "1".repeat(64))
            ServerSocket(0, 2, local).use { listener ->
                val sender = async(Dispatchers.IO) {
                    runCatching {
                        PhoneAllianceWire.send(listener, server, "设备 A", "abcd", files,
                            { error("Must not send ZIP") }, { it == local }, easy = session) { _, _, file ->
                            if (file != null) sent += file
                        }
                    }
                }
                val result = runCatching {
                    PhoneAllianceWire.receiveOnRoute(local, listener.localPort,
                        { check(++connections == 1); Socket() },
                        { _, item, count, total ->
                            asked = true
                            assertEquals("分享文本.txt", item.name)
                            assertEquals("text/plain", item.mime)
                            assertEquals(1, count)
                            assertEquals(message.toByteArray().size.toLong(), total)
                            assertTrue(target.listFiles()!!.isEmpty())
                            accept
                        }, { target }, easy = remote) { _, _, _, _ -> }
                }
                val tx = withTimeout(6000) { sender.await() }
                if (wrongPin) assertTrue(result.exceptionOrNull() is SSLException)
                else assertEquals(accept, result.getOrThrow())
                assertEquals(!wrongPin, asked)
                assertEquals(1, connections)
                if (accept) {
                    tx.getOrThrow()
                    assertEquals(1, sent.size)
                    assertEquals(message, target.listFiles()!!.single().readText())
                } else {
                    assertTrue(tx.isFailure)
                    assertTrue(sent.isEmpty())
                    assertTrue(target.listFiles()!!.isEmpty())
                }
            }
        }
    }

    @Test(timeout = 25_000) fun partialStatusIsNeverPresentedAsFullSuccess() = runBlocking<Unit> {
        val files = listOf(PhoneSources.cacheText(folder.newFile(), message))
        val confirmed = mutableListOf<File>()
        identity().use { server ->
            val session = EasyShareSession.fresh(server.pin)
            ServerSocket(0, 2, local).use { listener ->
                val sent = async(Dispatchers.IO) {
                    runCatching {
                        PhoneAllianceWire.send(listener, server, "设备 A", "ab45", files,
                            { error("Must not send ZIP") }, { it == local }, easy = session) { _, _, file ->
                            if (file != null) confirmed += file
                        }
                    }
                }
                PhoneTls.connect(Socket(local, listener.localPort), server.pin).use { tls ->
                    val peer = AllianceHttp(tls, true, session)
                    peer.upgrade()
                    val version = peer.receive()
                    peer.send("ack", version.index, version.action, JSONObject().put("version", 1))
                    val offer = peer.receive()
                    val id = offer.body.getString("taskId")
                    assertEquals(message, offer.body.getString("catShareText"))
                    peer.send("action", 99, "status", JSONObject().put("type", 1)
                        .put("reason", "Partial").put("taskId", id))
                    peer.receive()
                }
                val failure = withTimeout(6000) { sent.await() }.exceptionOrNull()
                assertTrue(failure is IOException && failure.message.orEmpty().contains("部分"))
                assertTrue(confirmed.isEmpty())
            }
        }
    }
}
