package com.hinge.office

import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneVivoVersionTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val version = "versionNegotiation"

    @Test(timeout = 12_000) fun silentVivoStillRequiresAnExplicitDownloadAndReceipt() =
        exchange(after = { _, _ -> }, accepted = true)

    @Test(timeout = 12_000) fun lateSupportedReplyIsConsumedBeforeTheReceipt() =
        exchange(after = { control, _ ->
            control.send("ack", 0, version, JSONObject().put("version", 1))
        }, replyPhase = "send_version_ack", accepted = true)

    @Test(timeout = 12_000) fun silentOtherPeersStillWaitForTheirReply() =
        exchange(nativeVivo = false, before = { control ->
            assertNull(control.receiveBefore(System.nanoTime() + 2_100_000_000L))
            control.send("ack", 0, version, JSONObject().put("version", 1))
        }, after = { _, _ -> }, accepted = true)

    @Test(timeout = 12_000) fun explicitDisagreementOrRefusalNeverReachesTheManifest() {
        exchange(before = { it.send("ack", 0, version, JSONObject().put("version", 2)) })
        exchange(before = { it.send("ack", 0, version, JSONObject().put("version", "unknown")) })
        exchange(before = { it.send("action", 99, "status", JSONObject().put("type", 3)) })
    }

    @Test(timeout = 15_000) fun lateDisagreementAndRefusalStopThePendingDownload() {
        exchange(after = { control, _ ->
            control.send("ack", 0, version, JSONObject().put("versions", JSONArray().put(2)))
        })
        exchange(after = { control, id ->
            control.send("action", 99, "status", JSONObject().put("taskId", id).put("type", 3))
        }, replyPhase = "send_status_other")
        exchange(before = { it.send("ack", 0, version, JSONObject().put("version", 1)) },
            after = { control, _ -> control.send("ack", 0, version, JSONObject().put("version", 2)) })
    }

    @Test(timeout = 12_000) fun statusWithoutDownloadCannotMarkFilesSavedOrAcknowledgeTheWrongRequest() {
        exchange(before = { it.send("ack", 0, version, JSONObject().put("version", 1)) },
            after = { control, id ->
                control.send("ack", 2, "sendRequest")
                control.send("action", 99, "status", JSONObject().put("taskId", id).put("type", 1))
            }, replyPhase = "send_status_1")
        exchange(before = { it.send("ack", 0, version, JSONObject().put("version", 1)) },
            after = { control, _ ->
                control.send("action", 99, "status", JSONObject().put("taskId", "wrong").put("type", 1))
            })
    }

    @Test(timeout = 5_000) fun onlySilenceAtAFrameBoundaryIsOptional() {
        ServerSocket(0, 1, loopback).use { listener ->
            Socket(loopback, listener.localPort).use { peer ->
                listener.accept().use { socket ->
                    socket.soTimeout = 250
                    val control = AllianceHttp(socket, false)
                    assertNull(control.receiveBefore(System.nanoTime() + 40_000_000L))
                    assertEquals(250, socket.soTimeout)
                    // A complete ping can precede silence. A truncated text frame cannot.
                    peer.getOutputStream().write(byteArrayOf(0x89.toByte(), 0x80.toByte(), 0, 0, 0, 0))
                    assertNull(control.receiveBefore(System.nanoTime() + 100_000_000L))
                    peer.getOutputStream().write(byteArrayOf(0x81.toByte(), 0)) // unmasked client
                    assertThrows(IOException::class.java) {
                        control.receiveBefore(System.nanoTime() + 1_000_000_000L)
                    }
                    peer.getOutputStream().write(0x81)
                    assertThrows(SocketTimeoutException::class.java) {
                        control.receiveBefore(System.nanoTime() + 1_000_000_000L)
                    }
                    assertEquals(250, socket.soTimeout)
                    peer.shutdownOutput()
                    assertThrows(EOFException::class.java) {
                        control.receiveBefore(System.nanoTime() + 100_000_000L)
                    }
                }
            }
        }
    }

    private fun exchange(
        nativeVivo: Boolean = true,
        before: ((AllianceHttp) -> Unit)? = null,
        after: ((AllianceHttp, String) -> Unit)? = null,
        replyPhase: String? = null,
        accepted: Boolean = false,
    ) = runBlocking<Unit> {
        val cert = HeldCertificate.Builder().commonName("MTA test").ecdsa256().build()
        val identity = PhoneTls(cert.keyPair.private, cert.certificate)
        val phases = mutableListOf<String>()
        val acknowledged = CompletableDeferred<Unit>()
        val bytes = byteArrayOf(1, 2, 3)
        val files = listOf(mapOf("name" to "a.bin", "sizeBytes" to bytes.size.toLong()))
        val opened = AtomicBoolean()
        val saved = AtomicBoolean()
        ServerSocket(0, 2, loopback).use { listener ->
            val sender = async(Dispatchers.IO) {
                runCatching {
                    PhoneAllianceWire.send(listener, identity, "Guest", "abcdef0123456789", files, {
                        opened.set(true)
                        bytes.inputStream()
                    }, { it == loopback }, nativeVivo = nativeVivo, phase = {
                        phases += it
                        if (it == "send_manifest_ack") acknowledged.complete(Unit)
                    }) { _, _, file ->
                        if (file != null) saved.set(true)
                    }
                }
            }
            fun connect() = PhoneTls.connect(Socket(loopback, listener.localPort), identity.pin)
            connect().use { tls ->
                tls.soTimeout = 5_000
                val control = AllianceHttp(tls, true)
                control.upgrade()
                val negotiation = control.receive()
                assertTrue(negotiation.isAction(version))
                assertEquals(1, negotiation.body.getJSONArray("versions").getInt(0))
                before?.invoke(control)
                if (after != null) {
                    val offer = control.receive()
                    assertTrue(offer.isAction("sendRequest"))
                    assertEquals(1, offer.index)
                    assertFalse(opened.get())
                    val id = offer.body.getString("taskId")
                    assertTrue(id.matches(Regex("[0-9a-f]{32}")))
                    assertEquals(id, offer.body.getString("id"))
                    after(control, id)
                    if (accepted) {
                        control.send("ack", offer.index, offer.action)
                        withTimeout(2_000) { acknowledged.await() }
                        connect().use { data ->
                            val archive = AllianceHttp(data, true).download(id).readBytes()
                            ZipInputStream(archive.inputStream()).use { zip ->
                                assertEquals("0/a.bin", checkNotNull(zip.nextEntry).name)
                                assertArrayEquals(bytes, zip.readBytes())
                            }
                        }
                        control.send("action", 99, "status", JSONObject().put("taskId", id).put("type", 1))
                        assertEquals("ack", control.receive().kind)
                    }
                }
                // Keep the socket open until failure so EOF cannot mask an ignored rejection.
                val result = withTimeout(4_000) { sender.await() }
                if (accepted) result.getOrThrow() else assertTrue(result.isFailure)
                assertEquals(accepted, opened.get())
                assertEquals(accepted, saved.get())
                val expected = mutableListOf("send_control", "send_secure", "send_version")
                if (after != null) {
                    if (nativeVivo) expected += if (before == null) "send_version_silent" else "send_version_ack"
                    expected += listOf("send_manifest", "send_manifest_sent")
                }
                if (replyPhase != null) expected += replyPhase
                if (accepted) expected += listOf("send_manifest_ack", "send_download", "send_archive", "send_status_1")
                assertEquals(expected, phases)
            }
        }
    }
}
