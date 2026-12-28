package com.hinge.office

import java.net.Inet4Address
import java.net.InetAddress
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeOnLanTest {
    private val mac = "00:12:34:AB:CD:EF"
    private val target = WakeTarget(mac, "192.168.10.15")
    private fun ipv4(value: String) = InetAddress.getByName(value) as Inet4Address
    private val phone = ipv4("192.168.10.49")
    private val computer = ipv4(target.address)

    @Test fun packetContainsSyncAndSixteenNetworkOrderCopies() {
        val data = WakeOnLan.magicPacket("00-12-34-ab-cd-ef")
        assertEquals(102, data.size)
        assertArrayEquals(ByteArray(6) { -1 }, data.copyOfRange(0, 6))
        val bytes = byteArrayOf(0, 0x12, 0x34, 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        repeat(16) { assertArrayEquals(bytes, data.copyOfRange(6 + it * 6, 12 + it * 6)) }
        assertEquals(mac, WakeOnLan.normalizeMac(" 001234abcdef "))
        assertEquals(mac, WakeOnLan.normalizeMac(mac))
    }

    @Test fun rejectMulticastBroadcastZeroOrAmbiguousMacs() {
        for (value in listOf("01:12:34:56:78:90", "FF-FF-FF-FF-FF-FF", "000000000000", "",
            "0:12:34:56:78:90", "00:12:34-56:78:90", "00:12:34:56:78:zz", "00:12:34:56:78:90:aa")) {
            assertNull(WakeOnLan.normalizeMac(value))
            assertThrows(IllegalArgumentException::class.java) { WakeOnLan.magicPacket(value) }
        }
    }

    @Test fun desktopNeedsSystemPrivilegesMatchingAddressAndSubnetAndNoTunnel() {
        val info = JSONObject().put("mac", mac).put("address", target.address).put("prefixLength", 24)
        val reply = JSONObject().put("state", "ready").put("canControl", true)
            .put("systemActions", true).put("wakeOnLan", info)
        fun read() = WakeOnLan.fromDesktop(reply, phone, computer, false)
        assertEquals(target, read())
        assertNull(WakeOnLan.fromDesktop(reply, phone, computer, true))
        assertNull(WakeOnLan.fromDesktop(reply, phone, ipv4("192.168.10.17"), false))
        assertNull(WakeOnLan.fromDesktop(reply, ipv4("192.168.11.2"), computer, false))
        assertNull(WakeOnLan.fromDesktop(reply, phone, phone, false))
        for (key in listOf("canControl", "systemActions")) {
            reply.put(key, false)
            assertNull(read())
            reply.put(key, true)
        }
        reply.put("state", "verify")
        assertNull(read())
        reply.put("state", "ready")
        for (prefix in listOf(8, 31, 32, -1, 512)) {
            info.put("prefixLength", prefix)
            assertNull(read())
        }
        info.put("prefixLength", 24).put("mac", "bad")
        assertNull(read())
        reply.remove("wakeOnLan")
        assertNull(read())
    }

    @Test fun onlyUnambiguousPrivateSubnetBroadcastIsSelected() {
        val local = PhoneLink(phone, 26)
        val unrelated = PhoneLink(ipv4("10.1.1.2"), 24)
        val links = listOf(unrelated, local)
        assertEquals(ipv4("192.168.10.63"), WakeOnLan.selectLink(links, target.address).destinations.first())
        for (invalid in listOf("0.0.0.0", "127.0.0.1", "localhost", "192.168.1.999", "192.168.1.02",
            "172.32.0.1", "169.254.1.3", "8.8.8.8", "::1", "192.168.1.1:9", "255.255.255.255")) {
            assertFalse(WakeOnLan.isLanAddress(invalid))
        }
        for (valid in listOf("192.168.10.15", "10.255.10.1", "172.16.1.1", "172.31.255.254"))
            assertTrue(WakeOnLan.isLanAddress(valid))
        for (invalid in listOf("192.168.10.0", "192.168.10.63", "192.168.10.49", "192.168.10.64", "10.1.2.3")) {
            assertThrows(IllegalArgumentException::class.java) { WakeOnLan.selectLink(links, invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WakeOnLan.selectLink(links + PhoneLink(ipv4("192.168.10.22"), 24), target.address)
        }
        assertThrows(IllegalArgumentException::class.java) { WakeOnLan.selectLink(emptyList(), target.address) }
    }

    @Test fun dualWifiSameBroadcastSubnetDoesNotFailAsAmbiguous() {
        val first = PhoneLink(ipv4("192.168.10.49"), 24)
        val second = PhoneLink(ipv4("192.168.10.88"), 24)
        val selected = WakeOnLan.selectLink(listOf(first, second), target.address)
        assertEquals(ipv4("192.168.10.255"), selected.destinations.first())
    }

    @Test fun deviceBindingAndForgetDoNotAffectAnotherComputerOrCreateTrust() {
        val first = mapOf("deviceId" to "Alpha", "name" to "PC", "trustState" to "trusted")
        val second = first + mapOf("deviceId" to "Beta", "platform" to "windows")
        val updated = WakeOnLan.withTarget(listOf(first, second), "alpha", target)
        assertEquals(mac, updated.first()["wakeOnLan"].asMap()["mac"])
        assertEquals(second, updated.last())
        assertEquals(listOf(first, second), WakeOnLan.withTarget(updated, "ALPHA", null))
        for (rows in listOf(listOf(second), listOf(first, first), listOf(first + ("trustState" to "revoked")),
            listOf(first + ("platform" to "android")))) {
            assertThrows(IllegalStateException::class.java) { WakeOnLan.withTarget(rows, "Alpha", target) }
        }
    }

    @Test fun parseWakeTargetsFiltersUntrustedAndSortsByLastSeen() {
        val older = mapOf(
            "deviceId" to "pc-1", "name" to "Office", "trustState" to "trusted", "platform" to "windows",
            "lastSeen" to 100L, "wakeOnLan" to mapOf("mac" to mac, "address" to target.address),
        )
        val newer = mapOf(
            "deviceId" to "pc-2", "name" to "Home", "trustState" to "trusted", "platform" to "windows",
            "lastSeen" to 200L, "wakeOnLan" to mapOf("mac" to "00-11-22-33-44-55", "address" to "192.168.10.20"),
        )
        val revoked = older + mapOf("deviceId" to "pc-3", "trustState" to "revoked", "lastSeen" to 300L)
        val missingMac = older + mapOf("deviceId" to "pc-4", "wakeOnLan" to mapOf("address" to "192.168.10.30"))
        val parsed = parseWakeTargets(listOf(older, newer, revoked, missingMac))
        assertEquals(listOf("pc-2", "pc-1"), parsed.map { it.deviceId })
        assertEquals("00:11:22:33:44:55", parsed.first().target.mac)
    }
}
