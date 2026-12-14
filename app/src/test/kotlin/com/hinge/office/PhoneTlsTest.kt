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
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Uses production TLS, verification and transfer code. Only AndroidKeyStore is replaced. */
class PhoneTlsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun identity(name: String): PhoneTls {
        val held = HeldCertificate.Builder().commonName(name).ecdsa256().build()
        return PhoneTls(held.keyPair.private, held.certificate)
    }

    private fun loopback(server: (Socket) -> Unit, client: (Socket) -> Unit) {
        val pool = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                Socket(listener.inetAddress, listener.localPort).use { outgoing ->
                    listener.accept().use { incoming ->
                        val peer = pool.submit { incoming.use(server) }
                        outgoing.use(client)
                        peer.get(10, TimeUnit.SECONDS)
                    }
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test(timeout = 30_000) fun bothPhonesSendWithMatchingCodesAndVerifiedSaveReceipts() {
        identity("Phone A").use { a ->
            identity("Phone B").use { b ->
                transfer("Phone A", b, ByteArray(384 * 1024 + 7) { (it * 13).toByte() })
                transfer("Phone B", a, ByteArray(1024 * 1024 - 5) { (it * 23).toByte() })
            }
        }
    }

    private fun transfer(sender: String, receiver: PhoneTls, bytes: ByteArray) {
        val name = "样本-$sender.bin"
        val target = folder.newFolder()
        val senderCode = CompletableFuture<String>()
        val received = mutableListOf<File>()
        val confirmed = mutableListOf<Long>()
        loopback({ raw ->
            receiver.accept(raw).use { tls ->
                val code = PhoneTls.checkCode(tls, receiver.pin)
                assertTrue(code.matches(Regex("[0-9]{3} [0-9]{3}")))
                PhoneWire.receive(tls, { offer ->
                    assertEquals(senderCode.get(5, TimeUnit.SECONDS), code)
                    assertEquals(sender, offer.sender)
                    assertEquals(PhoneItem(name, bytes.size.toLong(), "application/octet-stream"), offer.items.single())
                    true
                }, { target }) { _, _, saved -> if (saved != null) received += saved }
            }
        }) { raw ->
            PhoneTls.connect(raw, receiver.pin).use { tls ->
                senderCode.complete(PhoneTls.checkCode(tls, receiver.pin))
                val files = listOf(mapOf("name" to name, "sizeBytes" to bytes.size.toLong()))
                PhoneWire.send(tls, sender, files, openStream = { ByteArrayInputStream(bytes) }) { _, count, saved ->
                    if (saved != null) confirmed += count
                }
            }
        }
        assertEquals(listOf(bytes.size.toLong()), confirmed)
        assertEquals(File(target, name), received.single())
        val sha = MessageDigest.getInstance("SHA-256")
        assertArrayEquals(sha.digest(bytes), sha.digest(received.single().readBytes()))
    }

    @Test(timeout = 20_000) fun certificateChangeAbortsHandshakeBeforeSharing() {
        identity("Phone").use { receiver ->
            val stalePin = identity("Phone").use { it.pin }
            loopback({ raw ->
                assertThrows(IOException::class.java) { receiver.accept(raw).close() }
            }) { raw ->
                val rejection = assertThrows(SSLHandshakeException::class.java) {
                    PhoneTls.connect(raw, stalePin).close()
                }
                assertTrue(generateSequence<Throwable>(rejection) { it.cause }.any { it is CertificateException })
            }
        }
    }

    @Test(timeout = 20_000) fun changedNonceFailsVerificationBeforeFileOffer() {
        identity("Receiver").use { receiver ->
            loopback({ raw ->
                receiver.accept(raw).use { tls ->
                    assertThrows(IllegalStateException::class.java) { PhoneTls.checkCode(tls, receiver.pin) }
                }
            }) { raw ->
                PhoneTls.connect(raw, receiver.pin).use { tls ->
                    val out = tls.outputStream
                    out.write(MessageDigest.getInstance("SHA-256").digest(ByteArray(32)))
                    out.flush()
                    DataInputStream(tls.inputStream).readFully(ByteArray(32))
                    out.write(ByteArray(32) { 1 })
                    out.flush()
                }
            }
        }
    }

    @Test(timeout = 30_000) fun onlyUpgradedPeersSendAndVerifyTheApplicationKey() {
        val sender = HeldCertificate.Builder().commonName("Sender").ecdsa256().build().keyPair
        val device = HeldCertificate.Builder().commonName("Receiver key").ecdsa256().build().keyPair
        val receiverId = DesktopClientIdentity.fingerprint(device.public.encoded)
        val files = listOf(mapOf("name" to "notes.txt", "sizeBytes" to 1L))
        for ((oldSender, oldReceiver, shortcut) in listOf(Triple(false, false, false), Triple(false, false, true),
            Triple(true, false, false), Triple(false, true, false))) {
            val signed = !oldSender && !oldReceiver
            val code = CompletableFuture<String>()
            val received = folder.newFolder()
            identity("Receiver").use { receiver ->
                loopback({ raw ->
                    receiver.accept(raw).use { tls ->
                        val session = if (oldReceiver) null else PhoneTls.negotiate(tls, receiver.pin) {
                            check(signed)
                            device
                        }
                        val current = session?.code ?: PhoneTls.checkCode(tls, receiver.pin)
                        PhoneWire.receive(tls, { request ->
                            assertEquals(code.get(5, TimeUnit.SECONDS), current)
                            val expected = if (signed) DesktopClientIdentity.fingerprint(sender.public.encoded) else null
                            assertEquals(expected, request.verifiedId)
                            true
                        }, { received }, session) { _, _, _ -> }
                    }
                }) { raw ->
                    PhoneTls.connect(raw, receiver.pin).use { tls ->
                        val session = if (oldSender) null else PhoneTls.negotiate(tls, receiver.pin)
                        code.complete(session?.code ?: PhoneTls.checkCode(tls, receiver.pin))
                        assertEquals(signed, session?.signedOffers == true)
                        val actual = PhoneWire.send(tls, "Sender", files, { ByteArrayInputStream(byteArrayOf(8)) }, session,
                            expectedReceiverId = if (shortcut) receiverId else null,
                            signingKey = { check(signed); sender }) { _, _, _ -> }
                        assertEquals(if (signed) receiverId else null, actual)
                    }
                }
            }
            assertArrayEquals(byteArrayOf(8), File(received, "notes.txt").readBytes())
        }
    }

    @Test(timeout = 20_000) fun shortcutRejectsDifferentOrLegacyPhoneBeforeAnyMetadata() {
        val selected = HeldCertificate.Builder().commonName("Same model").ecdsa256().build().keyPair
        val other = HeldCertificate.Builder().commonName("Same model").ecdsa256().build().keyPair
        val id = DesktopClientIdentity.fingerprint(selected.public.encoded)
        for (legacy in listOf(false, true)) {
            identity("Same model").use { receiver ->
                loopback({ raw ->
                    receiver.accept(raw).use { tls ->
                        if (legacy) PhoneTls.checkCode(tls, receiver.pin)
                        else PhoneTls.negotiate(tls, receiver.pin) { other }
                        // No wire magic, device name, file name, public key or content.
                        assertEquals(-1, tls.inputStream.read())
                    }
                }) { raw ->
                    PhoneTls.connect(raw, receiver.pin).use { tls ->
                        val session = PhoneTls.negotiate(tls, receiver.pin)
                        val rows = listOf(mapOf("name" to "private.txt", "sizeBytes" to 1L))
                        assertThrows(IOException::class.java) {
                            PhoneWire.send(tls, "Sender", rows, { error("Opened before identity check") }, session,
                                expectedReceiverId = id, signingKey = { error("Signed before identity check") }) {
                                _, _, _ -> error("Unexpected transfer")
                            }
                        }
                        assertTrue(tls.isClosed)
                    }
                }
            }
        }
    }

    @Test fun receiverProofCannotBeReplayedOrReversedIntoASenderGrant() {
        val key = HeldCertificate.Builder().commonName("Phone").ecdsa256().build().keyPair
        val session = PhoneSession("012 345", ByteArray(32) { 1 }, true)
        val other = PhoneSession(session.code, ByteArray(32) { 2 }, true)
        val output = ByteArrayOutputStream()
        fun input() = DataInputStream(ByteArrayInputStream(output.toByteArray()))
        assertThrows(IOException::class.java) { PhoneProof.verifyReceiver(input(), session) }
        PhoneProof.writeReceiver(DataOutputStream(output), key, session)
        assertEquals(DesktopClientIdentity.fingerprint(key.public.encoded), PhoneProof.verifyReceiver(input(), session))
        assertThrows(IOException::class.java) { PhoneProof.verifyReceiver(input(), other) }
        assertThrows(IOException::class.java) { PhoneProof.verify(input(), session, byteArrayOf()) }
        output.reset()
        PhoneProof.write(DataOutputStream(output), key, session, byteArrayOf())
        assertThrows(IOException::class.java) { PhoneProof.verifyReceiver(input(), session) }
    }
}
