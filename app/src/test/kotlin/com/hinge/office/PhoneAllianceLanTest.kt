package com.hinge.office

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhoneAllianceLanTest {
    private fun ip(value: String) = InetAddress.getByName(value) as Inet4Address
    private val receiver = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private fun status() = JSONObject().put("state", 0)
        .put("key", Base64.getEncoder().encodeToString(receiver.public.encoded))

    @Test fun v2MetadataUsesEphemeralEcdhAndTheExpectedVendorFields() {
        val handshake = AllianceLanHandshake(status())
        val bytes = handshake.offer("Hinge 手机", 7, "image/*")
        assertTrue(bytes.size <= 512)
        val offer = JSONObject(bytes.decodeToString())
        assertEquals(4, offer.getInt("pv"))
        assertEquals(0, offer.getInt("isFast"))
        val peer = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(offer.getString("key"))))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(receiver.private)
            doPhase(peer, true)
            Base64.getEncoder().encodeToString(generateSecret()).take(16).toByteArray()
        }
        fun clear(value: String): String {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(secret, "AES"),
                IvParameterSpec("0102030405060708".toByteArray()))
            return cipher.doFinal(Base64.getDecoder().decode(value)).decodeToString()
        }
        assertEquals("10014", clear(offer.getString("version")))
        assertEquals("Hinge 手机", clear(offer.getString("device_name")))
        assertEquals("image/*", clear(offer.getString("type")))
        assertEquals("7", clear(offer.getString("number")))
        assertEquals("", clear(offer.getString("random_code")))
        val endpoint = JSONObject(handshake.endpoint(ip("192.168.6.5"), 30002).decodeToString())
        assertEquals("wlan", endpoint.getString("wlan"))
        assertEquals("192.168.6.5", clear(endpoint.getString("ip")))
        assertEquals("30002", clear(endpoint.getString("port")))
    }

    @Test fun refusedChangedOrOutOfOrderRepliesCannotConfirmAPeer() {
        val handshake = AllianceLanHandshake(status())
        val peer = ip("192.168.6.5")
        val request = handshake.endpoint(peer, 30002)
        fun reply(ip: Inet4Address, accept: Any) = JSONObject(handshake.endpoint(ip, 30002).decodeToString())
            .put("wlan_accept", accept).toString().toByteArray()
        assertEquals(peer, handshake.peer(request))
        assertEquals(peer, handshake.peer(reply(peer, true), peer))
        assertThrows(IOException::class.java) { handshake.peer("3".toByteArray()) }
        assertThrows(IOException::class.java) { handshake.peer("cancel".toByteArray(), peer) }
        assertThrows(IllegalStateException::class.java) { handshake.peer(reply(peer, true)) }
        assertThrows(IllegalStateException::class.java) { handshake.peer(reply(peer, false), peer) }
        assertThrows(IllegalStateException::class.java) { handshake.peer(reply(peer, "true"), peer) }
        assertThrows(IllegalArgumentException::class.java) { handshake.peer(reply(ip("192.168.6.6"), true), peer) }
        assertThrows(IllegalArgumentException::class.java) { handshake.peer(ByteArray(513)) }
    }

    @Test fun onlyASameSubnetWifiNeighbourCanBeUsed() {
        val gateway = ip("192.168.9.1")
        val self = ip("192.168.9.16")
        val link = PhoneLink(self, 24)
        val gateways: Set<InetAddress> = setOf(gateway)
        val routes = listOf(link)
        assertEquals(link, PhoneAllianceLan.select(routes, gateways, ip("192.168.9.23")))
        for (candidate in listOf(gateway, self, ip("192.168.10.1"), ip("192.168.9.0"),
            ip("192.168.9.255"), ip("127.0.0.1"), ip("8.8.8.8"))) {
            assertThrows(IOException::class.java) { PhoneAllianceLan.select(routes, gateways, candidate) }
        }
    }

    @Test fun rejectsBusyDevicesInvalidKeysAndOversizedBatches() {
        assertThrows(IllegalStateException::class.java) { AllianceLanHandshake(status().put("state", 1)) }
        assertThrows(IllegalArgumentException::class.java) { AllianceLanHandshake(status().put("key", "AQID")) }
        assertThrows(IllegalArgumentException::class.java) { AllianceLanHandshake(status()).offer("手机", 257, "file/*") }
    }
}
