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

    @Test
    fun parseRelaySetupBundleValidatesPayload() {
        val key = randomKey()
        val rawJson = """{"endpoint":"https://hinge-relay-demo.example.workers.dev","key":"$key","adminToken":"abcdefghijklmnop"}"""
        val valid = "hinge-relay-setup://v1/" + RelayCrypto.encode(rawJson.toByteArray(Charsets.UTF_8))
        val parsed = parseRelaySetupBundle(valid) as? RelaySetupBundle.Legacy
        assertEquals("https://hinge-relay-demo.example.workers.dev", parsed?.endpoint)
        assertEquals(key, parsed?.key)
        assertEquals("abcdefghijklmnop", parsed?.adminToken)

        val inviteCode = "a".repeat(43)
        val v2Json = """{"endpoint":"https://hinge-relay-demo.example.workers.dev","key":"$key","inviteCode":"$inviteCode","expiresAt":1800000000}"""
        val parsedV2 = parseRelaySetupBundle("hinge-relay-setup://v2/" + RelayCrypto.encode(v2Json.toByteArray(Charsets.UTF_8))) as? RelaySetupBundle.Invite
        assertEquals("https://hinge-relay-demo.example.workers.dev", parsedV2?.endpoint)
        assertEquals(key, parsedV2?.key)
        assertEquals(inviteCode, parsedV2?.inviteCode)

        assertNull(parseRelaySetupBundle("not-a-bundle"))
        val badToken = """{"endpoint":"https://hinge-relay-demo.example.workers.dev","key":"$key","adminToken":"123"}"""
        assertNull(parseRelaySetupBundle("hinge-relay-setup://v1/" + RelayCrypto.encode(badToken.toByteArray(Charsets.UTF_8))))
        val badInvite = """{"endpoint":"https://hinge-relay-demo.example.workers.dev","key":"$key","inviteCode":"short"}"""
        assertNull(parseRelaySetupBundle("hinge-relay-setup://v2/" + RelayCrypto.encode(badInvite.toByteArray(Charsets.UTF_8))))
    }

    @Test
    fun desktopRelayConfigParsesUnifiedAndLegacyEntries() {
        val unified = DesktopRelayConfig.parse(org.json.JSONObject()
            .put("host", "hinge-relay-demo.example.workers.dev")
            .put("key", "opaque_relay_device_id_123")
            .put("unified", true))
        assertTrue(unified?.unified == true)
        assertEquals("hinge-relay-demo.example.workers.dev", unified?.host)

        val legacy = DesktopRelayConfig.parse(org.json.JSONObject()
            .put("host", "hinge-desktop-0123456789abcdef.example.workers.dev")
            .put("key", "a".repeat(64)))
        assertFalse(legacy?.unified ?: true)

        assertNull(DesktopRelayConfig.parse(org.json.JSONObject()
            .put("host", "hinge-relay-demo.example.workers.dev")
            .put("key", "short")
            .put("unified", true)))
    }

    @Test
    fun relayDeploymentHelpersValidateAccountsAndManagedWorkers() {
        assertEquals("0123456789abcdef0123456789abcdef",
            RelayDeploymentHelpers.normalizeAccountId("https://dash.cloudflare.com/0123456789ABCDEF0123456789abcdef/workers-and-pages"))
        assertEquals("hinge-relay-0123456789abcdef",
            RelayDeploymentHelpers.extractManagedWorkerName("https://hinge-relay-0123456789abcdef.example.workers.dev"))
        assertNull(RelayDeploymentHelpers.extractManagedWorkerName("https://custom.example.com"))
        assertTrue(RelayDeploymentHelpers.isValidSubdomain("alice-123"))
        assertFalse(RelayDeploymentHelpers.isValidSubdomain("-bad"))
    }
}
