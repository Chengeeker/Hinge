package com.hinge.office

import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneDirectTest {
    @Test fun authorizedLookupIsLimitedToTheP2pDeviceBehindThisGroup() {
        for (iface in listOf("p2p0", "p2p-p2p0-1", "p2p-wlan0-2")) assertTrue(directDeviceAvailable(iface))
        for (iface in listOf(null, "wlan0", "p2p1", "p2p0 ", "tun0", "eth0", "p2p-fake-0", "p2p0\nwlan0")) {
            assertFalse(directDeviceAvailable(iface))
        }
    }

    @Test fun parseOnlyOneValidDeviceAddressFromTheBoundedLinkReply() {
        val row = "38: p2p0: <BROADCAST,MULTICAST,UP> mtu 1500 state UP\\    " +
            "link/ether 02:AB:CD:EF:00:11 brd ff:ff:ff:ff:ff:ff\n"
        assertEquals("02:ab:cd:ef:00:11", directAddressFromLink(row))
        for (device in listOf("wlan0", "p2p-p2p0-0", "tun0")) {
            assertNull(directAddressFromLink(row.replace("p2p0", device)))
        }
        for (value in listOf("02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "01:00:00:00:00:01", "00:00:00:00:00:00",
            "02:ab:cd:ef:00", "02:ab:cd:ef:00:11:22")) {
            assertNull(directAddressFromLink(row.replace("02:AB:CD:EF:00:11", value)))
        }
        assertNull(directAddressFromLink(row + row))
        assertNull(directAddressFromLink(row.replace("link/ether", "link/none")))
        assertNull(directAddressFromLink(row + " ".repeat(2048)))
    }

    @Test fun acceptCommonKeyboardFormatsWithoutTruncatingInvalidAddresses() {
        val expected = "02:ab:cd:ef:00:11"
        assertEquals(expected, directAddressInput(" 02：ab:cd：ef:00：11 "))
        assertEquals(expected, directAddressInput("02abcdef0011"))
        assertEquals(expected, directAddressInput("02-ab-cd-ef-00-11"))
        assertFalse(PhoneRadioFrame.realAddress(directAddressInput("02abcdef001122")))
        assertFalse(PhoneRadioFrame.realAddress(directAddressInput("020000000000")))
    }

    @Test fun usePublicGroupAddressOnlyWhenTheDeviceAddressIsUnavailable() {
        val session = "02:ab:cd:ef:00:11"
        assertEquals(session, directHostMac(null, session))
        assertEquals(session, directHostMac("02:00:00:00:00:00", session))
        assertEquals("02:ab:cd:ef:00:22", directHostMac("02:ab:cd:ef:00:22", session))
        assertNull(directHostMac("02:00:00:00:00:00", "00:00:00:00:00:00"))
        assertNull(directHostMac(null, null))
    }

    private val group = DirectGroup("DIRECT-N3-测试设备", "valid test only")

    @Test fun compatibleGroupIsLimitedToSupportedVendorSenders() {
        val native = DirectAttempt(group, hosting = true, vendor = true)
        assertTrue(native.canUseCompatibleGroup { true })
        assertFalse(native.canUseCompatibleGroup { false })
        assertFalse(DirectAttempt(group, true).canUseCompatibleGroup { error("Hinge host") })
        assertFalse(DirectAttempt(group, false, true).canUseCompatibleGroup { error("receiver") })
    }

    @Test fun temporaryGroupsAreIndependentAndDoNotLogCredentials() {
        val first = DirectGroup.fresh()
        val second = DirectGroup.fresh()
        assertNotEquals(first.name, second.name)
        assertNotEquals(first.password, second.password)
        assertTrue(first.name.matches(Regex("DIRECT-[a-f0-9]{16}")))
        assertTrue(first.password.matches(Regex("[a-f0-9]{32}")))
        assertFalse(first.toString().contains(first.name))
        assertFalse(first.toString().contains(first.password))
    }

    @Test fun acceptPeerSsidIncludingUnicodeButBoundEncodedLengthAndPassphrase() {
        val exact = "DIRECT-xy" + "字".repeat(7) + "ab"
        assertEquals(32, exact.toByteArray().size)
        assertEquals(exact, DirectGroup(exact, "a".repeat(63)).name)
        assertEquals("DIRECT-xy", DirectGroup("DIRECT-xy", "a".repeat(8)).name)
        for (bad in listOf("xy", "DIRECT-x", "DIRECT-x!", "DIRECT-xy\u0000", "DIRECT-xy\n",
            "DIRECT-xy\uD800", exact + "a")) {
            assertThrows(IllegalArgumentException::class.java) { group.copy(name = bad) }
        }
        for (bad in listOf("x".repeat(7), "x".repeat(64), "pass\nword", "password\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { group.copy(password = bad) }
        }
    }

    @Test fun placeholderAndGroupMacsAreNeverGivenToALegacyPeer() {
        assertEquals("02:ab:cd:ef:00:11", directOwnerMac("02:AB:cd:EF:00:11"))
        for (placeholder in listOf(null, "", "02:00:00:00:00:00", "00:00:00:00:00:00",
            "FF:FF:FF:FF:FF:FF", "01:00:5e:01:02:03", "0:00:00:00:aa:00")) {
            assertNull(directOwnerMac(placeholder))
        }
    }

    @Test fun onlyAcceptedAttemptCanReleaseMatchingRoleAndGroupInterface() {
        val request = DirectAttempt(group, true)
        val live = DirectIdentity(group.name, true, "p2p-wlan0-0")
        assertFalse(request.matches(live))
        request.accepted = true
        assertTrue(request.matches(live))
        assertFalse(request.canCancel(null))
        request.established = live
        assertTrue(request.matches(live))
        assertFalse(request.matches(null))
        assertFalse(request.matches(live.copy(name = "DIRECT-xy-other")))
        assertFalse(request.matches(live.copy(hosting = false)))
        assertFalse(request.matches(live.copy(iface = "p2p-wlan0-1")))
    }

    @Test fun cancelPendingClientOnlyBeforeItEstablishedAndWhenNoGroupExists() {
        val request = DirectAttempt(group, false)
        val live = DirectIdentity(group.name, false, "p2p0")
        assertFalse(request.canCancel(null))
        request.accepted = true
        assertTrue(request.canCancel(null))
        assertFalse(request.canCancel(live.copy(name = "DIRECT-xy-other")))
        assertFalse(request.canCancel(live))
        request.established = live
        assertFalse(request.canCancel(null))
        assertTrue(request.matches(live))
    }

    @Test fun clientBindsOnlyTheChosenGroupSourceForBothConnections() {
        fun ip(value: String) = InetAddress.getByName(value) as Inet4Address
        val first = PhoneLink(ip("192.168.1.20"), 24)
        val second = PhoneLink(ip("192.168.49.20"), 24)
        val path = DirectPath(listOf(first, second), null)
        assertEquals(second, path.sourceFor(ip("192.168.49.1")))
        assertNull(path.sourceFor(ip("192.168.49.255")))
        assertNull(path.sourceFor(first.local))
        assertNull(path.sourceFor(ip("192.168.2.1")))
        val local = PhoneLink(ip("127.0.0.1"), 24)
        repeat(2) {
            local.directSocket().use { socket ->
                assertTrue(socket.isBound)
                assertFalse(socket.isConnected)
                assertEquals(local.local, socket.localAddress)
            }
        }
    }

    @Test fun hostAcceptsOnlyThisInterfacesClientsAndChecksTheLocalSocketAddress() {
        fun ip(value: String) = InetAddress.getByName(value) as Inet4Address
        val host = ip("192.168.49.1")
        val peer = ip("192.168.49.2")
        val other = ip("192.168.1.2")
        val path = DirectPath(listOf(PhoneLink(host, 24)), null)
        assertTrue(path.accepts(peer))
        assertTrue(path.accepts(peer, host))
        assertFalse(path.accepts(peer, other))
        assertFalse(path.accepts(other))
        assertFalse(path.accepts(host))
        assertFalse(path.accepts(ip("192.168.49.255")))
        assertFalse(path.accepts(ip("192.168.49.0")))
        assertFalse(path.accepts(InetAddress.getByName("::1")))
        assertFalse(DirectPath(emptyList(), null).accepts(peer))
    }
}
