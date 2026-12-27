package com.hinge.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class RelayPresenceTest {
    private fun randomKey(): String = RelayCrypto.encode(ByteArray(32).also { SecureRandom().nextBytes(it) })

    @Test
    fun presenceCryptoRoundTripsAndRejectsMismatch() {
        val key = randomKey()
        val otherKey = randomKey()
        val sender = RelayCrypto.id(key, "win-1")
        val payload = """{"v":1,"online":true,"platform":"windows"}"""

        val envelope = RelayPresenceCrypto.seal(key, sender, "presence", payload)
        assertTrue(envelope.startsWith("v1."))
        assertFalse(envelope.contains("windows"))
        assertEquals(payload, RelayPresenceCrypto.tryOpen(key, sender, "presence", envelope))
        assertNull(RelayPresenceCrypto.tryOpen(otherKey, sender, "presence", envelope))
        assertNull(RelayPresenceCrypto.tryOpen(key, "other-sender", "presence", envelope))
        assertNull(RelayPresenceCrypto.tryOpen(key, sender, "signal", envelope))
        assertNull(RelayPresenceCrypto.tryOpen(key, sender, "presence", envelope.dropLast(2) + "AA"))
    }

    @Test
    fun parseRelayHealthReadsCapabilitiesAndStaysCompatibleWithLegacy() {
        val v3 = """{"service":"hinge-relay","relayVersion":"3.0.0","apiVersion":1,"configSchemaVersion":1,"serverTime":1735290000,"maxTtlHours":168,"capabilities":["files-v1","presence-v1","signal-v1","desktop-v1"]}"""
        val parsed = parseRelayHealth(v3.toByteArray(Charsets.UTF_8))
        assertEquals("3.0.0", parsed.version)
        assertTrue("presence-v1" in parsed.capabilities)
        assertTrue("desktop-v1" in parsed.capabilities)

        val v2 = """{"service":"hinge-relay","relayVersion":"2.0.0","apiVersion":1,"configSchemaVersion":1,"serverTime":1735290000,"maxTtlHours":168}"""
        val legacy = parseRelayHealth(v2.toByteArray(Charsets.UTF_8))
        assertEquals("2.0.0", legacy.version)
        assertTrue(legacy.capabilities.isEmpty())
    }
}
