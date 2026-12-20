package com.hinge.office

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PhoneEasyShareTest {
    private val pin = "A7B2C3D4".repeat(8)
    private val group = DirectGroup("DIRECT-Q7-测试", "share on wifi")
    private val frame = EasyShareFrame
    private fun json(data: ByteArray) = JSONObject(data.decodeToString(throwOnInvalidSequence = true))

    @Test fun explicitVersionSelectsTheProtocolAndIncompleteSecurityTagsNeverSelectLegacy() {
        val receiver = PhoneRadioKey()
        val status = json(receiver.status(pin, true))
        assertTrue(frame.enhanced(status))
        assertEquals(2, status.getInt("catShareCrypto"))
        assertEquals(BuildConfig.VERSION_CODE, status.getInt("catShare"))
        for (name in listOf("easyShare", "cryptoVersion", "catShareCert", "catShareToken", "pin"))
            assertFalse(status.has(name))
        assertFalse(frame.enhanced(json(receiver.status(pin, false))))
        assertFalse(frame.enhanced(JSONObject().put("catShare", 1)))
        assertFalse(frame.enhanced(JSONObject().put("easyShare", 1)))
        assertTrue(frame.enhanced(JSONObject().put("catShareCrypto", 2)))
        for (version in listOf(0, 1, 3, "2", true, JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) {
                frame.enhanced(JSONObject().put("catShareCrypto", version))
            }
        }
        for (name in listOf("catShareCert", "catShareToken", "cryptoVersion", "authToken", "certificateSha256"))
            assertThrows(IllegalArgumentException::class.java) { frame.enhanced(JSONObject().put(name, 2)) }
        assertThrows(IllegalArgumentException::class.java) { frame.enhanced(status.put("easyShare", 12)) }
    }

    @Test fun credentialsAreShortLivedUrlSafeAndRedacted() {
        val session = EasyShareSession.fresh(pin)
        assertEquals(pin.lowercase(), session.pin)
        assertTrue(session.token.matches(Regex("[a-zA-Z0-9_-]{43}")))
        assertNotEquals(session.token, EasyShareSession.fresh(pin).token)
        assertFalse(session.toString().contains(session.pin))
        assertFalse(session.toString().contains(session.token))
        assertThrows(IllegalArgumentException::class.java) { EasyShareSession.fresh("x".repeat(64)) }
    }

    @Test fun acceptsIndependentV2MetadataFixture() {
        // Fixed test input generated with .NET HKDF and AesGcm, not the Hinge encoder.
        // The radio caller has already validated the P-256 key and produced the secret.
        val secret = ByteArray(32) { it.toByte() }
        val fixture = JSONObject().put("catShare", 12).put("catShareCrypto", 2)
            .put("key", json(PhoneRadioKey().status(pin, true)).getString("key"))
            .put("id", "abcd").put("port", 9876)
            .put("catShareToken", "B".repeat(43)).put("catShareCert", pin.lowercase())
            .put("ssid", "AAECAwQFBgcICQoLGU0k2Z0GoC9ido0VqF8DVchVplv9R9/Cm5aGByhGvGE=")
            .put("psk", "DA0ODxAREhMUFRYXDW8b2M+g+tLiV5vGnk+3gMcKQINo8coZew1d4vo=")
            .put("mac", "GBkaGxwdHh8gISIjNJYP5aJabHWYFGYut45KsbKvG2+FEPRZktszWMsVOqrF")
        val offer = frame.decode(secret, fixture)
        assertEquals(group, offer.group)
        assertEquals(9876, offer.port)
        assertEquals(pin.lowercase(), offer.easy?.pin)
        assertEquals("B".repeat(43), offer.easy?.token)
        fixture.put("ssid", fixture.getString("psk"))
        assertThrows(GeneralSecurityException::class.java) { frame.decode(secret, fixture) }
    }

    @Test fun roundTripThroughAllianceGattKeepsGroupPrivateAndSessionBoundToReceiver() {
        val sender = PhoneRadioKey()
        val receiver = PhoneRadioKey()
        val status = json(receiver.status(pin, true))
        for (id in listOf("1a2b", "0011223344556677")) {
            val session = EasyShareSession.fresh(pin)
            val payload = sender.writeEnhanced(status, group, 55432, id, session)
            val fields = json(payload)
            assertTrue(frame.enhanced(fields))
            assertEquals(id, fields.getString("id"))
            for (plain in listOf(group.name, group.password, "02:00:00:00:00:00"))
                assertFalse(payload.decodeToString().contains(plain))
            val packets = frame.split(payload)
            assertTrue(packets.size > 1)
            val parts = EasyShareFragments()
            for (packet in packets.dropLast(1)) assertNull(parts.append(packet))
            val received = requireNotNull(parts.append(packets.last()))
            assertArrayEquals(payload, received)
            val offer = receiver.readVendorOffer(received)
            assertTrue(offer.alliance)
            assertFalse(offer.needsLinkConsent)
            assertEquals(group, offer.group)
            assertEquals(55432, offer.port)
            assertEquals(session.pin, offer.easy?.pin)
            assertEquals(session.token, offer.easy?.token)
            assertThrows(GeneralSecurityException::class.java) { PhoneRadioKey().readVendorOffer(received) }
        }
    }

    @Test fun rejectsIncompleteCredentialsAndAmbiguousOrMalformedInvitations() {
        val receiver = PhoneRadioKey()
        val data = PhoneRadioKey().writeEnhanced(json(receiver.status(pin, true)), group, 55432, "abcd",
            EasyShareSession.fresh(pin))
        fun reject(change: JSONObject.() -> Unit) {
            val bytes = json(data).apply(change).toString().toByteArray()
            assertThrows(Exception::class.java) { receiver.readVendorOffer(bytes) }
        }
        for (field in listOf("key", "catShareCrypto", "catShareToken", "catShareCert", "mac"))
            reject { remove(field) }
        for (token in listOf("x".repeat(31), "y".repeat(129), "a".repeat(32) + "&arg=1"))
            reject { put("catShareToken", token) }
        reject { put("catShareCert", pin) }
        reject { put("catShareCert", "a".repeat(63)) }
        reject { put("port", "55432") }
        reject { put("port", 65536) }
        reject { put("data", "unexpected") }
        reject { put("id", "bad-id") }
        reject { put("mac", "AA==") }
    }

    @Test fun singleWritesAndEspFramesHonorWireSizesAndBigEndianOffsets() {
        val parts = EasyShareFragments()
        val single = ByteArray(480) { 1 }
        assertArrayEquals(single, parts.append(frame.split(single).single()))
        assertArrayEquals(ByteArray(512), parts.append(ByteArray(512)))
        val data = ByteArray(481) { it.toByte() }
        val packets = frame.split(data)
        assertEquals(listOf(480, 25), packets.map { it.size })
        assertArrayEquals(byteArrayOf(69, 83, 80, 1, 0, 0, 1, -31, 0, 0, 1, -44), packets.last().copyOf(12))
        assertNull(parts.append(packets.first()))
        assertArrayEquals(data, parts.append(packets.last()))
        val limit = ByteArray(4096)
        val all = frame.split(limit)
        for (packet in all.dropLast(1)) assertNull(parts.append(packet))
        assertArrayEquals(limit, parts.append(all.last()))
        for (size in listOf(0, 4097))
            assertThrows(IllegalArgumentException::class.java) { frame.split(ByteArray(size)) }
    }

    @Test fun fragmentsRejectGapsDuplicatesSizeChangesAndInterruptedOffers() {
        val (first, last) = frame.split(ByteArray(600))
        val parts = EasyShareFragments()
        fun invalid(packet: ByteArray) {
            assertThrows(IllegalArgumentException::class.java) { parts.append(packet) }
        }
        fun changed(packet: ByteArray, position: Int, value: Int) =
            ByteBuffer.wrap(packet.copyOf()).putInt(position, value).array()
        invalid(ByteArray(0))
        invalid(ByteArray(513))
        invalid(last)
        invalid(first.copyOf(12))
        invalid(first.copyOf(481))
        invalid(changed(first, 0, 0x45535002))
        invalid(changed(first, 4, 4097))
        invalid(changed(first, 4, 467))
        invalid(changed(first, 8, -1))
        for (next in listOf(first, "{}".toByteArray(), changed(last, 4, 601),
                changed(last, 8, 467), changed(last, 8, 469), last + byteArrayOf(1))) {
            assertNull(parts.append(first))
            invalid(next)
            invalid(last)
        }
        assertNull(parts.append(first))
        assertArrayEquals(ByteArray(600), parts.append(last))
    }
}
