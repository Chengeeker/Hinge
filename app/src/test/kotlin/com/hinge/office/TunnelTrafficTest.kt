package com.hinge.office

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.security.GeneralSecurityException
import java.time.YearMonth
import javax.crypto.spec.SecretKeySpec
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TunnelTrafficTest {
    @Test fun relayCredentialsAreBoundToOnePinnedDesktopAndOneWorker() {
        val host = "hinge-desktop-0123456789abcdef.my-account.workers.dev"
        val key = "ab".repeat(32)
        fun parse(address: String, token: String) =
            DesktopRelayConfig.parse(JSONObject().put("host", address).put("key", token))
        val config = checkNotNull(parse(host, key))
        assertFalse(config.toString().contains(key))
        for (invalid in listOf("$host.evil.test", "$host/", "$host:443", "https://$host",
            host.replace("my-account", "a.b"), host.replace("my-account", "-x"),
            host.replace("abcdef", "abcdeF"), "127.0.0.1")) assertNull(parse(invalid, key))
        for (invalid in listOf(key.uppercase(), key.dropLast(1), "$key\n", "")) assertNull(parse(host, invalid))
        val aes = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val sealed = DesktopRelayStore.seal(config, aes, "PC", "pin")
        val decoded = DesktopRelayStore.open(sealed, aes, "PC", "pin")
        assertEquals(host, decoded.host)
        assertEquals(key, decoded.key)
        assertThrows(GeneralSecurityException::class.java) { DesktopRelayStore.open(sealed, aes, "Other", "pin") }
        assertThrows(GeneralSecurityException::class.java) { DesktopRelayStore.open(sealed, aes, "PC", "changed") }
    }

    @Test fun relayPipeTransportsBothDirectionsAndStopsOnClose() {
        Socket().use { client ->
            desktopRelayPipe(client).use { pipe ->
                client.soTimeout = 1500
                pipe.soTimeout = 1500
                assertTrue(pipe.inetAddress.isLoopbackAddress)
                assertEquals(client.localPort, pipe.port)
                client.getOutputStream().write(52)
                assertEquals(52, pipe.getInputStream().read())
                pipe.getOutputStream().write(99)
                assertEquals(99, client.getInputStream().read())
            }
            assertEquals(-1, client.getInputStream().read())
        }
    }

    private class FakeWebSocket : WebSocket {
        var cancelled = false
        val sent = mutableListOf<String>()
        override fun request(): Request = error("unexpected request")
        override fun queueSize() = 0L
        override fun send(text: String) = sent.add(text)
        override fun send(bytes: ByteString): Boolean = error("unexpected binary message")
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
    }

    @Test fun relayAcknowledgesOnlyBytesWrittenAfterReady() {
        val output = ByteArrayOutputStream()
        val socket = object : Socket() { override fun getOutputStream() = output }
        val listener = DesktopRelayListener(socket)
        val upstream = FakeWebSocket()
        val chunk = ByteArray(65536) { 21 }.toByteString()
        listener.onMessage(upstream, "ready")
        listener.onMessage(upstream, chunk)
        assertTrue(upstream.sent.isEmpty())
        listener.onMessage(upstream, chunk)
        assertEquals(131072, output.size())
        assertEquals(listOf("ack:131072"), upstream.sent)
        listener.onMessage(upstream, byteArrayOf(1).toByteString())
        repeat(2) { listener.onMessage(upstream, chunk) }
        assertEquals(listOf("ack:131072", "ack:262145"), upstream.sent)
        listener.onMessage(upstream, ByteArray(65537).toByteString())
        assertTrue(upstream.cancelled)
        assertTrue(socket.isClosed)
        assertEquals(262145, output.size())
        val early = DesktopRelayListener(Socket())
        val rejected = FakeWebSocket()
        early.onMessage(rejected, chunk)
        assertTrue(rejected.cancelled)
        assertEquals(0, early.status.getNow(-1))
    }

    @Test fun bothDirectionsAndPartialFramesAreCountedOnce() {
        val meter = DesktopByteCounter()
        val output = DataOutputStream(meter.output(ByteArrayOutputStream()))
        output.writeInt(12)
        output.write(ByteArray(12))
        output.flush()
        val input = DataInputStream(meter.input(ByteArrayInputStream(ByteArray(100))))
        input.read()
        input.readFully(ByteArray(80))
        assertEquals(97L, meter.drain())
        assertEquals(19, input.read(ByteArray(64)))
        assertEquals(-1, input.read())
        assertEquals(19L, meter.drain())
        assertEquals(0L, meter.drain())
    }

    @Test fun onlyPersonalBudgetsHaveARemainingBalanceAndRollover() {
        val dec = YearMonth.of(2026, 12)
        val noLimit = TunnelUsage(dec, 2 * GB, 0)
        assertFalse(noLimit.overBudget)
        assertEquals(0f, noLimit.fraction, 0f)
        val start = noLimit.copy(budget = 4 * GB)
        assertEquals(0.5f, start.fraction, 0f)
        val full = start.add(2 * GB, dec)
        assertTrue(full.overBudget)
        assertEquals(0L, full.add(1, dec).remaining)
        assertEquals(1f, full.add(GB, dec).fraction, 0f)
        assertEquals(TunnelUsage(dec.plusMonths(1), 1200, 4 * GB), full.add(1200, dec.plusMonths(1)))
        assertEquals("2.00 GB", trafficSize(2 * GB))
        assertEquals("900.0 MB", trafficSize(2_000_000L * 3600 / 8))
    }
}
