package com.hinge.office

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UiDiscoveryTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    private class Ui : UiDiscovery.Observer {
        var starts = 0
        var stops = 0
        val packets = Channel<String>(Channel.UNLIMITED)
        override fun ready() { starts++ }
        override fun stopped() { stops++ }
        override fun failed(error: Exception) { throw AssertionError(error) }
        override fun packet(peer: Map<String, Any?>, source: InetAddress) {
            packets.trySend(peer.text("deviceId"))
        }
    }

    @Test fun serviceAndVisibleUiShareOneSocketWithoutPollingOrBackgroundUiCallbacks() = runBlocking {
        val binds = AtomicInteger()
        val discovery = UiDiscovery(this) { binds.incrementAndGet(); DatagramSocket(0, loopback) }
        val requests = Channel<String>(Channel.UNLIMITED)
        val ui = Ui()
        try {
            discovery.setReverseReceiver { local, peer, source -> requests.trySend("$local/$peer/$source") }
            withTimeout(5_000) {
                while (discovery.socket == null) delay(1)
                val socket = checkNotNull(discovery.socket)
                assertEquals(0, socket.soTimeout)
                DatagramSocket(0, loopback).use { sender ->
                    fun send(id: String, target: String = "phone", requested: Boolean = true,
                             platform: String = "windows", pairing: Boolean = false) {
                        val data = """{"deviceId":"$id","platform":"$platform","targetDeviceId":"$target",
                            "connectionRequested":$requested,"pairingRequired":$pairing}""".toByteArray()
                        sender.send(DatagramPacket(data, data.size, loopback, socket.localPort))
                    }
                    send("presence", requested = false)
                    send("not-directed", target = "")
                    send("mobile", platform = "android")
                    send("pairing", pairing = true)
                    send("trusted")
                    assertEquals("phone/trusted/127.0.0.1", requests.receive())
                    discovery.attach(ui)
                    discovery.attach(ui)
                    assertEquals(1, ui.starts)
                    send("visible")
                    assertEquals("visible", ui.packets.receive())
                    discovery.detach(ui)
                    discovery.detach(ui)
                    send("background")
                    assertEquals("phone/background/127.0.0.1", requests.receive())
                    assertTrue(ui.packets.tryReceive().isFailure)
                    assertEquals(1, ui.stops)
                    discovery.attach(ui)
                    assertEquals(2, ui.starts)
                    discovery.setReverseReceiver(null)
                    assertSame(socket, discovery.socket)
                    assertEquals(1, binds.get())
                    discovery.detach(ui)
                    assertTrue(socket.isClosed)
                    assertNull(discovery.socket)
                }
            }
        } finally {
            discovery.detach(ui)
            discovery.setReverseReceiver(null)
        }
    }

    @Test fun stopDuringBindClosesTheOldSocketBeforeTheReplacementCanStart() = runBlocking {
        val first = CompletableDeferred<DatagramSocket>()
        val release = CountDownLatch(1)
        val binds = AtomicInteger()
        val discovery = UiDiscovery(this) {
            DatagramSocket(0, loopback).also { socket ->
                if (binds.incrementAndGet() == 1) {
                    first.complete(socket)
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
        }
        val old = Ui()
        val next = Ui()
        try {
            withTimeout(5_000) {
                discovery.attach(old)
                val stale = first.await()
                discovery.detach(old)
                discovery.attach(next)
                discovery.detach(old)
                release.countDown()
                while (next.starts == 0) delay(1)
                assertTrue(stale.isClosed)
                assertEquals(0, old.starts)
                assertEquals(1, next.starts)
                assertEquals(2, binds.get())
            }
        } finally {
            release.countDown()
            discovery.detach(old)
            discovery.detach(next)
        }
    }

    @Test fun timersAreAbsentWhenDisabledAndResumeOnlyOnce() = runBlocking {
        val parent = coroutineContext.job
        var refreshes = 0
        val ui = PollingLoop(this, 60_000L, immediate = true) { refreshes++ }
        val relay = PollingLoop(this, 60_000L, immediate = false) { fail("No early relay check") }
        try {
            relay.enable(relayPollingEnabled(mapOf("enabled" to false, "deviceToken" to "registered")))
            relay.enable(relayPollingEnabled(mapOf("enabled" to true, "deviceToken" to "")))
            assertFalse(parent.children.any())
            ui.enable(true)
            ui.enable(true)
            yield()
            assertEquals(1, refreshes)
            relay.enable(relayPollingEnabled(mapOf("enabled" to true, "deviceToken" to "registered")))
            ui.enable(false)
            yield()
            assertEquals(1, parent.children.count { it.isActive })
            ui.enable(true)
            yield()
            assertEquals(2, refreshes)
        } finally {
            ui.enable(false)
            relay.enable(false)
        }
        assertFalse(parent.children.any { it.isActive })
    }
}
