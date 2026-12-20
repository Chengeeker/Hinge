package com.hinge.office

import android.Manifest
import java.security.GeneralSecurityException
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
import org.junit.Assert.*
import org.junit.Test

/** JVM checks exercise the actual BLE wire encoding. No Bluetooth stack is emulated. */
class PhoneRadioTest {
    private val frame = PhoneRadioFrame
    private val pin = "A7B2C3D4".repeat(8)
    private val group = DirectGroup("DIRECT-xy-文件", "only for unit tests")
    private val mac = "02:11:22:33:aa:bb"
    private val port = 55439

    private fun json(bytes: ByteArray) = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))

    @Test fun mergeOnlyMatchingHingeAndAllianceAdvertisementsFromTheSameWindow() {
        val name = "小米 15 Ultra"
        val own = frame.beacon(pin, name)
        val legacy = frame.allianceName(frame.allianceId(pin), name)
        val id = frame.hex(legacy.copyOfRange(8, 10))
        val token = frame.hex(own.copyOf(4))
        val label = frame.clean(legacy.copyOfRange(10, 26).decodeToString())
        val model = frame.clean(own.copyOfRange(4, own.size).decodeToString())
        assertTrue(frame.sameAdvertisement(id, label, token, model))
        assertFalse(frame.sameAdvertisement("FF11", label, token, model))
        assertFalse(frame.sameAdvertisement(id, "Hinge 另一台", token, model))
        assertFalse(frame.sameAdvertisement(id, model, token, model))
    }

    @Test fun hingeInvitationUsesFreshKeysAndNoncesAndProtectsTheGroupParameters() {
        val receiver = PhoneRadioKey()
        val sender = PhoneRadioKey()
        val status = json(receiver.status(pin, false))
        assertEquals(pin, status.getString("pin"))
        assertFalse(status.has("mac"))
        val original = sender.write(status, pin, group, port)
        val packet = json(original)
        val second = json(sender.write(status, pin, group, port))
        assertNotEquals(packet.getString("iv"), second.getString("iv"))
        assertNotEquals(packet.getString("data"), second.getString("data"))
        assertNotEquals(packet.getString("key"), status.getString("key"))
        assertEquals(12, Base64.getDecoder().decode(packet.getString("iv")).size)
        assertTrue(original.size <= 512)
        for (field in listOf("ssid", "psk", "mac", "port", "id")) assertFalse(packet.has(field))
        assertFalse(original.decodeToString().contains(group.password))
        val received = receiver.read(original, pin, false)
        assertEquals(group, received.group)
        assertEquals(port, received.port)
        assertFalse(received.alliance)
    }

    @Test fun tamperingChangingThePinOrReopeningTheReceiverInvalidatesTheGcmInvitation() {
        val receiver = PhoneRadioKey()
        val sender = PhoneRadioKey()
        val status = json(receiver.status(pin, false))
        val bytes = sender.write(status, pin, group, port)
        val wrongPin = pin.take(8) + "F".repeat(56)
        assertThrows(IllegalArgumentException::class.java) { sender.write(status, wrongPin, group, port) }
        assertThrows(GeneralSecurityException::class.java) { receiver.read(bytes, wrongPin, false) }
        assertThrows(GeneralSecurityException::class.java) { PhoneRadioKey().read(bytes, pin, false) }
        for (field in listOf("iv", "data")) {
            val packet = json(bytes)
            val raw = Base64.getDecoder().decode(packet.getString(field))
            raw[0] = (raw[0].toInt() xor 1).toByte()
            packet.put(field, Base64.getEncoder().encodeToString(raw))
            assertThrows(GeneralSecurityException::class.java) {
                receiver.read(packet.toString().toByteArray(), pin, false)
            }
        }
    }

    @Test fun rejectInvalidSizePortKeyAndBusyReceiverBeforeJoining() {
        val receiver = PhoneRadioKey()
        val sender = PhoneRadioKey()
        val status = json(receiver.status(pin, false))
        for (size in listOf(0, 513)) {
            assertThrows(IllegalArgumentException::class.java) { receiver.read(ByteArray(size), pin, false) }
        }
        for (invalid in listOf(-1, 0, 1023, 65536)) {
            assertThrows(IllegalArgumentException::class.java) { sender.write(status, pin, group, invalid) }
            assertThrows(IllegalArgumentException::class.java) { PhoneInvitation(group, invalid, true) }
        }
        status.put("state", 1)
        assertThrows(IllegalArgumentException::class.java) { sender.write(status, pin, group, port) }
        status.put("state", 0).put("key", "invalid")
        assertThrows(IllegalArgumentException::class.java) { sender.write(status, pin, group, port) }
    }

    @Test fun independentlyConstructedAllianceV1InvitationUsesSeparateFieldsAndNoHingePin() {
        val receiver = PhoneRadioKey()
        val status = json(receiver.status("", true))
        assertFalse(status.has("pin"))
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val remote = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(status.getString("key"))))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(remote, true)
            generateSecret()
        }
        fun field(text: String): String = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(secret, "AES"),
                IvParameterSpec("0102030405060708".toByteArray()))
            Base64.getEncoder().encodeToString(doFinal(text.toByteArray()))
        }
        val packet = JSONObject()
            .put("key", Base64.getEncoder().encodeToString(pair.public.encoded))
            .put("id", "1a2b").put("ssid", field(group.name)).put("psk", field(group.password))
            .put("mac", field(mac)).put("port", port)
        val bytes = packet.toString().toByteArray()
        val invitation = receiver.read(bytes, "", true)
        assertTrue(invitation.alliance)
        assertEquals(group, invitation.group)
        assertEquals(port, invitation.port)
        assertThrows(Exception::class.java) { receiver.read(bytes, pin, false) }
        packet.put("mac", field("02:00:00:00:00:00"))
        assertThrows(IllegalArgumentException::class.java) {
            receiver.read(packet.toString().toByteArray(), "", true)
        }
    }

    private fun originalInvite() = JSONObject().put("id", "1a2b").put("ssid", group.name)
        .put("psk", group.password).put("mac", mac).put("port", port)

    @Test fun originalInvitationIsOnlyAPendingRequestOnTheVendorCharacteristic() {
        val receiver = PhoneRadioKey()
        val data = originalInvite().toString().toByteArray()
        val pending = receiver.readVendorOffer(data)
        assertTrue(pending.alliance)
        assertTrue(pending.needsLinkConsent)
        assertEquals(group, pending.group)
        assertEquals(port, pending.port)
        assertThrows(Exception::class.java) { receiver.read(data, pin, false) }
        assertThrows(Exception::class.java) { receiver.read(data, "", true) }
        assertThrows(IllegalArgumentException::class.java) { PhoneInvitation(group, port, false, true) }
        val keyed = PhoneRadioKey().write(json(receiver.status("", true)), "", group, port, mac, "ab01")
        assertFalse(receiver.readVendorOffer(keyed).needsLinkConsent)
    }

    @Test fun invalidOrMixedFormatsCannotBecomeOriginalInvitations() {
        val receiver = PhoneRadioKey()
        for ((name, value) in listOf("key" to "", "key" to JSONObject.NULL, "key" to "invalid",
            "iv" to "x", "pin" to pin, "data" to "x", "wlan" to true, "port" to 80, "port" to 65536,
            "ssid" to "home-wifi", "psk" to "tooShort\n", "mac" to "02:00:00:00:00:00")) {
            val bytes = originalInvite().put(name, value).toString().toByteArray()
            assertThrows(Exception::class.java) { receiver.readVendorOffer(bytes) }
        }
        for (field in listOf("ssid", "mac", "port", "psk")) {
            val bytes = originalInvite().apply { remove(field) }.toString().toByteArray()
            assertThrows(Exception::class.java) { receiver.readVendorOffer(bytes) }
        }
    }

    @Test fun legacySenderCannotUseRedactedMacOrPutHingeDataOnTheLegacyTransport() {
        val receiver = PhoneRadioKey()
        val sender = PhoneRadioKey()
        val status = json(receiver.status("", true))
        val data = sender.write(status, "", group, port, mac, "ab01")
        val packet = json(data)
        assertEquals("ab01", packet.getString("id"))
        assertFalse(packet.has("data"))
        assertFalse(packet.has("iv"))
        assertNotEquals(mac, packet.getString("mac"))
        assertNotEquals(group.name, packet.getString("ssid"))
        assertNotEquals(group.password, packet.getString("psk"))
        assertEquals(group, receiver.read(data, "", true).group)
        assertTrue(frame.realAddress(mac))
        assertTrue(frame.realAddress("a0:Ab:Cd:EF:09:10"))
        for (bad in listOf("02:00:00:00:00:00", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF",
            "01:00:5e:00:00:00", "a:00:00:00:00:00", "aa:BB:cc:dd:ee:zz")) {
            assertFalse(frame.realAddress(bad))
            assertThrows(IllegalArgumentException::class.java) { sender.write(status, "", group, port, bad) }
        }
        val hinge = sender.write(json(receiver.status(pin, false)), pin, group, port)
        assertThrows(Exception::class.java) { receiver.read(hinge, "", true) }
    }

    @Test fun networkNameSelectorCannotOverrideAPublicAddressOrHingePin() {
        val receiver = PhoneRadioKey()
        val sender = PhoneRadioKey()
        val status = json(receiver.status("", true)).apply {
            remove("catShare")
            remove("catShareCrypto")
        }
        val id = frame.senderId(true)
        val packet = sender.write(status, "", group, port, null, id, VivoOffer("OPPO", 1, 2412),
            byNetworkName = true)
        val data = json(packet)
        assertEquals(id, data.getString("id"))
        assertEquals(2412, data.getInt("freq"))
        assertFalse(data.has("pin"))
        assertFalse(packet.decodeToString().contains("02:00:00:00:00:00"))
        assertFalse(packet.decodeToString().contains(group.name))
        assertFalse(packet.decodeToString().contains(group.password))
        assertThrows(IllegalArgumentException::class.java) {
            sender.write(status, "", group, port, mac, id, byNetworkName = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            sender.write(json(receiver.status(pin, false)), pin, group, port, null, id, byNetworkName = true)
        }
    }

    @Test fun networkNameSelectorStillRequiresAnAvailableKeyedVendorAndSenderId() {
        val receiver = PhoneRadioKey()
        val sender = PhoneRadioKey()
        fun legacy() = json(receiver.status("", true)).apply {
            remove("catShare")
            remove("catShareCrypto")
        }
        fun invite(status: JSONObject, senderId: String = "bc11", expectedPin: String = "") =
            sender.write(status, expectedPin, group, port, null, senderId, byNetworkName = true)
        assertThrows(IllegalArgumentException::class.java) { invite(legacy().put("state", 1)) }
        assertThrows(IllegalArgumentException::class.java) { invite(legacy(), " ") }
        assertThrows(IllegalArgumentException::class.java) { invite(legacy(), expectedPin = pin) }
        assertThrows(IllegalArgumentException::class.java) { invite(legacy().put("pin", pin)) }
        assertThrows(Exception::class.java) { invite(legacy().apply { remove("key") }) }
        assertThrows(IllegalArgumentException::class.java) { invite(legacy().put("key", "")) }
    }

    @Test fun scanRepliesFitLegacyBleWithoutSplittingUtf8OrCarryingControls() {
        assertEquals("甲乙丙", frame.clean(" \u0000甲\n乙\u202e丙\u2028\u2029 "))
        assertEquals(64, frame.clean("a".repeat(200)).length)
        val id = byteArrayOf(0x53, 0xef.toByte())
        for (name in listOf("手机互传", "ab😀😀", "\u0000\r\n", "12345678😀", "A".repeat(500))) {
            val beacon = frame.beacon(pin, name)
            assertEquals(pin.take(8), frame.hex(beacon.copyOf(4)))
            assertTrue(2 + 16 + beacon.size <= 31)
            val title = beacon.decodeToString(4, beacon.size, throwOnInvalidSequence = true)
            assertTrue(frame.clean(name).startsWith(title))
            val legacy = frame.allianceName(id, name)
            assertEquals(31, 2 + 2 + legacy.size)
            assertArrayEquals(id, legacy.copyOfRange(8, 10))
            assertEquals(1, legacy[26].toInt())
            val advertised = legacy.decodeToString(10, 26, throwOnInvalidSequence = true).trimEnd('\u0000')
            assertTrue(advertised.startsWith("Hinge"))
            assertTrue(advertised.none { it.isISOControl() })
        }
        assertEquals("手机互", frame.beacon(pin, "手机互传").decodeToString(4))
        assertEquals("12345678", frame.beacon(pin, "12345678😀").decodeToString(4))
    }

    @Test fun vendorNameFieldsAreRecognizedOnlyWithAnAllianceAdvertisement() {
        val parser = PhoneAllianceBeacon
        val name = frame.allianceName(byteArrayOf(0x12, 0x34), "test")
        "vivo X".toByteArray().copyInto(name, 10)
        name[16] = 0
        val fields = mapOf(frame.shortUuid("0102") to ByteArray(6), frame.shortUuid("ff01") to name)
        val result = requireNotNull(parser.parse(listOf(frame.alliance), fields, null))
        assertEquals(RadioKind.Alliance, result.kind)
        assertEquals("vivo X", result.label)
        assertEquals("1234", result.token)
        assertNull(parser.parse(emptyList(), fields, null))
        assertNull(parser.parse(emptyList(), mapOf(frame.name to name), null))
        assertNull(parser.parse(listOf(frame.alliance), mapOf(frame.name to name.copyOf(25)), null))
        assertNull(parser.parse(listOf(frame.alliance), fields + (frame.shortUuid("ff02") to name), null))
        val legacy = mapOf(frame.name to name, frame.marker to ByteArray(6))
        assertEquals("vivo X", parser.parse(listOf(parser.shortService), legacy, null)?.label)
        assertEquals("vivo X", parser.parse(listOf(frame.alliance), legacy, null)?.label)
    }

    @Test fun vivoUsesTheMtaVendorFieldAndDoesNotOverrideAnExplicitDifferentBrand() {
        fun classify(code: String?, label: String): Boolean {
            val payload = ByteArray(27)
            label.toByteArray().copyInto(payload, 10)
            val fields = mutableMapOf(frame.name to payload)
            if (code != null) fields[frame.shortUuid(code)] = ByteArray(6)
            return requireNotNull(PhoneAllianceBeacon.parse(listOf(frame.alliance), fields, null)).vivo
        }
        assertTrue(classify("0014", "Phone"))
        assertTrue(classify("011d", "Phone"))
        assertTrue(classify(null, "iQOO 12"))
        assertTrue(classify("01ff", "vivo X"))
        assertFalse(classify("000a", "vivo X"))
        assertFalse(classify(null, "Hinge vivo X"))
        assertFalse(frame.nativeVivo(false, JSONObject()))
        assertTrue(frame.nativeVivo(true, JSONObject()))
        for (field in listOf("catShare", "catShareCrypto", "easyShare", "cryptoVersion"))
            assertFalse(frame.nativeVivo(true, JSONObject().put(field, 1)))
    }

    @Test fun nativeVivoMetadataKeepsItsSessionIdAndProtectedGroupDetails() {
        val id = frame.senderId(true)
        assertTrue(id.matches(Regex("[0-9a-f]{16}")))
        assertEquals(4, frame.senderId(false).length)
        val direct = DirectGroup.fresh(vivo = true)
        assertEquals(16, direct.name.length)
        assertEquals(32, direct.password.length)
        val receiver = PhoneRadioKey()
        val sender = PhoneRadioKey()
        val status = json(receiver.status("", true))
        fun encode(frequency: Int, count: Int = 3, session: String = id) =
            sender.write(status, "", direct, port, mac, session, VivoOffer("OPPO Find", count, frequency))
        val bytes = encode(5180)
        val data = json(bytes)
        assertEquals(id, data.getString("id"))
        assertEquals("OPPO Find", data.getString("name"))
        assertEquals(5180, data.getInt("freq"))
        assertEquals(3, data.getInt("count"))
        assertFalse(json(encode(0)).has("freq"))
        assertNotEquals(mac, data.getString("mac"))
        assertNotEquals(direct.password, data.getString("psk"))
        assertEquals(direct, receiver.readVendorOffer(bytes).group)
        assertFalse(json(sender.write(status, "", group, port, mac, "ab01")).has("name"))
        assertThrows(IllegalArgumentException::class.java) { encode(2412, count = 0) }
        assertThrows(IllegalArgumentException::class.java) { encode(2412, session = "ab01") }
        assertThrows(IllegalArgumentException::class.java) {
            sender.write(json(receiver.status(pin, false)), pin, direct, port, vivo = VivoOffer("OPPO", 1, 2412))
        }
    }

    @Test fun modernReceiveRoleAndNameAreCheckedSeparatelyFromLegacyFrames() {
        val parser = PhoneAllianceBeacon
        for (role in listOf("r", "sr", "s", "x")) {
            val fields = mapOf(parser.identity to "abcd-$role-000000000".toByteArray(), parser.title to "\u0000".toByteArray())
            val match = parser.parse(emptyList(), fields, "设备")
            if (role == "s" || role == "x") assertNull(match) else {
                assertEquals(RadioKind.Wlan, match?.kind)
                assertEquals("设备", match?.label)
            }
        }
    }

    @Test fun lineWrappedVendorFieldsStillRequireAValidEncryptedInvitation() {
        val receiver = PhoneRadioKey()
        val sender = PhoneRadioKey()
        fun wrap(value: String) = value.chunked(76).joinToString("\r\n") + "\n"
        val status = json(receiver.status("", true))
        status.put("key", wrap(status.getString("key")))
        val data = json(sender.write(status, "", group, port, mac, "ab01"))
        listOf("key", "ssid", "psk", "mac").forEach { data.put(it, wrap(data.getString(it))) }
        assertEquals(group, receiver.read(data.toString().toByteArray(), "", true).group)
        val stages = mutableListOf<String>()
        data.put("key", "*" + data.getString("key"))
        assertThrows(IllegalArgumentException::class.java) {
            receiver.read(data.toString().toByteArray(), "", true) { stages += it }
        }
        data.remove("key")
        assertThrows(Exception::class.java) {
            receiver.read(data.toString().toByteArray(), "", true) { stages += it }
        }
        assertEquals(listOf("invite_key", "invite_missing_key"), stages)
    }

    @Test fun preparedWritesAreContiguousBoundedAndCopiedBeforeReturning() {
        val buffer = PhoneGattFragments()
        val first = ByteArray(180) { it.toByte() }
        val second = ByteArray(332) { (it + 10).toByte() }
        val expected = first + second
        assertFalse(buffer.append(-1, first))
        assertFalse(buffer.append(1, first))
        assertFalse(buffer.append(0, byteArrayOf()))
        assertTrue(buffer.append(0, first))
        first.fill(0)
        assertFalse(buffer.append(0, second))
        assertFalse(buffer.append(181, second))
        assertFalse(buffer.append(180, ByteArray(333)))
        assertTrue(buffer.append(180, second))
        assertFalse(buffer.append(512, byteArrayOf(1)))
        buffer.result().fill(0)
        assertArrayEquals(expected, buffer.result())
    }

    @Test fun eachRoleRequestsOnlyItsOwnBluetoothPermissionAndLegacyLocation() {
        val location = setOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        for (receiving in listOf(true, false)) {
            assertTrue(radioPermissions(28, receiving).isEmpty())
            for (api in 29..30) assertEquals(location, radioPermissions(api, receiving).toSet())
            val bluetooth = setOf(Manifest.permission.BLUETOOTH_CONNECT,
                if (receiving) Manifest.permission.BLUETOOTH_ADVERTISE else Manifest.permission.BLUETOOTH_SCAN)
            for (api in 31..32) assertEquals(location + bluetooth, radioPermissions(api, receiving).toSet())
            for (api in listOf(33, 35, 37)) {
                assertEquals(bluetooth + Manifest.permission.NEARBY_WIFI_DEVICES,
                    radioPermissions(api, receiving).toSet())
            }
        }
    }
}
