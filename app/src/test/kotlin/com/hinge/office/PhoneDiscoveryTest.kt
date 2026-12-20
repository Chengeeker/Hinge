package com.hinge.office

import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

class PhoneDiscoveryTest {
    private fun ipv4(text: String) = InetAddress.getByName(text) as Inet4Address
    private val local = ipv4("192.168.43.117")
    private val hotspot = ipv4("192.168.43.1")
    private val lan = PhoneLink(local, 24)
    private val nonce = UUID.randomUUID().toString()
    private val pin = "1234567890ABCDEF".repeat(4)
    private val target = PhoneTarget("手机", pin, hotspot, 56321, local = local)

    @Test fun shortcutHintsRotateAndOnlyMatchTheSelectedKey() {
        val key = "A".repeat(64)
        val shortcut = PhoneShortcut(key, "同名手机")
        val other = PhoneShortcut("B".repeat(64), "同名手机")
        val challenge = "d2-" + nonce.drop(3)
        assertEquals(challenge, PhoneProbe.token(PhoneProbe.request(challenge).decodeToString()))
        val hint = receiverHint(key, pin)
        val response = PhoneProbe.response(challenge, "汉".repeat(100), pin, 56321, hint)
        assertTrue(response.size <= PhoneProbe.SIZE)
        val found = checkNotNull(PhoneProbe.target(response.decodeToString(), challenge, hotspot, lan))
        assertTrue(shortcut.matches(found.pin, found.hint))
        assertTrue(shortcut.matches(found.pin.take(8), found.hint))
        assertFalse(other.matches(found.pin, found.hint))
        assertFalse(shortcut.matches("F".repeat(64), found.hint))
        assertFalse(shortcut.matches(pin, ""))
        assertFalse(response.decodeToString().contains(key))
        assertNull(PhoneProbe.target(response.decodeToString() + "0", challenge, hotspot, lan))
        assertEquals(PhoneProbe.response(nonce, "手机", pin, 56321).decodeToString(),
            PhoneProbe.response(nonce, "手机", pin, 56321, hint).decodeToString())
    }

    @Test fun probeDoesNotIdentifySenderAndResponseFitsQuery() {
        val request = PhoneProbe.request(nonce).decodeToString()
        assertEquals(nonce, PhoneProbe.token(request))
        assertFalse(request.contains(pin))
        assertNull(PhoneProbe.token(request.dropLast(1)))
        assertNull(PhoneProbe.token(request + "x"))
        assertNull(PhoneProbe.token(request.replace("HPD1", "HPD2")))
        val reply = PhoneProbe.response(nonce, "汉".repeat(500), pin, 65535)
        assertTrue(reply.size <= request.length)
        assertEquals("汉".repeat(64), PhoneProbe.target(reply.decodeToString(), nonce, hotspot, lan)?.name)
    }

    @Test fun replyUsesOnlyObservedAddressAndCurrentChallenge() {
        val reply = PhoneProbe.response(nonce, " 手\n机\u202e ", pin, target.port).decodeToString()
        assertEquals(target, PhoneProbe.target(reply, nonce, hotspot, lan))
        assertNull(PhoneProbe.target(reply, UUID.randomUUID().toString(), hotspot, lan))
        assertNull(PhoneProbe.target(reply, nonce, local, lan))
        assertNull(PhoneProbe.target(reply, nonce, ipv4("192.168.42.1"), lan))
        assertNull(PhoneProbe.target(reply + "\n10.0.0.1", nonce, hotspot, lan))
        assertNull(PhoneProbe.target(reply.replace(pin, pin.lowercase()), nonce, hotspot, lan))
        assertNull(PhoneProbe.target(reply.replace(pin, "AB"), nonce, hotspot, lan))
        for (port in listOf("443", "0", "65536", "bad")) {
            assertNull(PhoneProbe.target(reply.replace("56321", port), nonce, hotspot, lan))
        }
    }

    @Test fun localHotspotAndItsClientCanSeeEachOtherWithoutInternet() {
        val client = PhoneLink(local, 24, gateways = listOf(hotspot, hotspot, ipv4("10.1.2.3")))
        val host = PhoneLink(hotspot, 24)
        val broadcast = ipv4("192.168.43.255")
        assertEquals(listOf(broadcast, hotspot), client.destinations)
        assertEquals(listOf(broadcast), host.destinations)
        assertTrue(host.accepts(local))
        assertTrue(client.accepts(hotspot))
        assertFalse(host.accepts(broadcast))
        assertFalse(client.accepts(ipv4("192.168.43.0")))
    }

    @Test fun hotspotKeepsTheProbeSourceEvenWithoutAnAndroidNetwork() {
        val host = PhoneLink(hotspot, 24)
        val other = PhoneLink(ipv4("192.168.43.2"), 24)
        val reply = PhoneProbe.response(nonce, "手机", pin, target.port).decodeToString()
        val found = checkNotNull(PhoneProbe.target(reply, nonce, local, host))
        assertNull(found.network)
        assertEquals(host, found.currentLink(listOf(other, host)))
        assertNull(found.currentLink(listOf(other)))
        assertNull(found.currentLink(listOf(host, lan)))
        assertNull(found.currentLink(listOf(PhoneLink(hotspot, 26))))
        assertNull(found.copy(local = null).currentLink(listOf(host)))
    }

    @Test fun subnetMaskConstrainsNeighboursAndBroadcasts() {
        val link = PhoneLink(ipv4("10.0.1.65"), 26)
        assertEquals(listOf(ipv4("10.0.1.127")), link.destinations)
        assertTrue(link.accepts(ipv4("10.0.1.126")))
        assertFalse(link.accepts(ipv4("10.0.1.128")))
        assertFalse(link.accepts(ipv4("10.0.1.64")))
        assertFalse(PhoneLink.eligible(ipv4("172.16.2.3"), 8))
        assertFalse(PhoneLink.eligible(ipv4("172.32.0.1"), 16))
        assertFalse(PhoneLink.eligible(ipv4("127.0.0.1"), 24))
        assertFalse(PhoneLink.eligible(ipv4("192.168.1.1"), 32))
        assertFalse(PhoneLink.eligible(InetAddress.getByName("::1"), 24))
        assertTrue(PhoneLink.eligible(ipv4("169.254.12.3"), 16))
    }

    @Test fun duplicateRepliesDoNotMoveRowsAndStaleReceiversExpire() {
        val targets = PhoneTargets()
        val other = target.copy(pin = "A".repeat(64), address = ipv4("192.168.43.88"))
        assertEquals(listOf(target), targets.update(0, target))
        assertEquals(listOf(target, other), targets.update(0, other))
        val refreshed = target.copy(local = ipv4("192.168.43.118"))
        assertEquals(listOf(refreshed, other), targets.update(1400, refreshed))
        assertEquals(listOf(refreshed), targets.update(5000))
        assertTrue(targets.update(6400).isEmpty())
        repeat(60) { targets.update(6500, target.copy(pin = it.toString().padStart(64, '0'))) }
        assertEquals(32, targets.update(6500).size)
    }

    @Test fun multipleBroadcastsAndGatewayProbeReceiveOnlyOneReply() {
        val limiter = PhoneReplyLimit()
        assertTrue(limiter.allow(hotspot, 0))
        assertFalse(limiter.allow(hotspot, 800))
        for (host in 2..16) assertTrue(limiter.allow(ipv4("192.168.43.$host"), 900))
        assertFalse(limiter.allow(local, 950))
        assertTrue(limiter.allow(hotspot, 1400))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhoneDiscoveryNetworkTest {
    @Test fun sameAddressesOnANewNetworkRequireFreshDiscovery() {
        val local = InetAddress.getByName("192.168.1.20") as Inet4Address
        val peer = InetAddress.getByName("192.168.1.21")
        val nonce = UUID.randomUUID().toString()
        val reply = PhoneProbe.response(nonce, "手机", "A".repeat(64), 56321).decodeToString()
        val first = PhoneLink(local, 24, ShadowNetwork.newInstance(100))
        val found = checkNotNull(PhoneProbe.target(reply, nonce, peer, first))
        val current = PhoneLink(local, 24, ShadowNetwork.newInstance(100))
        assertEquals(current, found.currentLink(listOf(current)))
        assertNull(found.currentLink(listOf(PhoneLink(local, 24, ShadowNetwork.newInstance(101)))))
        assertNull(found.currentLink(listOf(PhoneLink(local, 24))))
    }
}
