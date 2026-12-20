package com.hinge.office

import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Android 10+. No device addresses, credentials or persistent identities in Hinge advertising. */
internal object PhoneRadioFrame {
    val hinge = UUID.fromString("b09ebc0a-7f03-4d0e-a083-91847c332def")
    val status = UUID.fromString("f8587747-e76b-43a4-8cdc-3baaf60495aa")
    val invite = UUID.fromString("00bca1ea-e4bf-4d43-aafa-35db57523e16")
    // Public MTA v1 interoperability fields documented by CatShare.
    val alliance = UUID.fromString("00003331-0000-1000-8000-008123456789")
    fun shortUuid(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
    val legacy = shortUuid("9955")
    val state = shortUuid("9954")
    val offer = shortUuid("9953")
    val marker = shortUuid("01ff")
    val name = shortUuid("ffff")
    fun clean(input: String) = input.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT ||
        it == '\u2028' || it == '\u2029' }.trim().take(64)
    internal fun label(value: String, max: Int): ByteArray {
        var trimmed = clean(value)
        while (trimmed.toByteArray().size > max || trimmed.lastOrNull()?.isHighSurrogate() == true)
            trimmed = trimmed.dropLast(1)
        return trimmed.toByteArray()
    }
    fun beacon(pin: String, title: String): ByteArray =
        ByteArray(4) { pin.substring(2 * it, 2 * it + 2).toInt(16).toByte() } + label(title, 9)
    // Correlate only the two advertisements in this receiving window. Never used for trust.
    fun allianceId(pin: String) = beacon(pin, "").copyOf(2)
    fun sameAdvertisement(id: String, title: String, token: String, model: String) =
        id.length == 4 && token.startsWith(id) && title == "Hinge $model"
    fun allianceName(id: ByteArray, title: String) = ByteArray(27).apply {
        id.copyInto(this, 8, 0, 2)
        allianceAdvertisementName(title).copyInto(this, 10)
        this[26] = 1
    }
    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02X".format(it.toInt() and 255) }
    fun realAddress(mac: String): Boolean = directOwnerMac(mac) != null
    fun nativeVivo(candidate: Boolean, status: JSONObject): Boolean = candidate &&
        listOf("catShare", "catShareCrypto", "easyShare", "cryptoVersion").none { !status.isNull(it) }

    fun senderId(vivo: Boolean) = hex(ByteArray(if (vivo) 8 else 2).also { SecureRandom().nextBytes(it) }).lowercase()
}

/** Metadata required by native vivo. No address, secret or persistent device ID. */
internal class VivoOffer(val sender: String, val count: Int, val frequency: Int) {
    fun appendTo(output: JSONObject, senderId: String) {
        require(count in 1..256 && senderId.matches(Regex("[0-9a-f]{16}")))
        output.put("name", PhoneRadioFrame.clean(sender).ifBlank { "Hinge" })
            .put("count", count)
        if (frequency > 0) output.put("freq", frequency)
    }
}

internal class PhoneInvitation(
    val group: DirectGroup, val port: Int, val alliance: Boolean, val needsLinkConsent: Boolean = false,
    val easy: EasyShareSession? = null,
) {
    init {
        require(port in 1024..65535)
        require(!needsLinkConsent || alliance)
        require(easy == null || (alliance && !needsLinkConsent))
    }
}

/** Each receiving window and each outbound invitation uses a fresh P-256 key pair. */
@androidx.annotation.RequiresApi(29)
internal class PhoneRadioKey {
    private val pair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private fun encode(data: ByteArray) = Base64.getEncoder().encodeToString(data)
    private fun decode(data: String) = Base64.getDecoder().decode(data)
    // Android encoders may wrap a long Base64 field at column 76. Keep the
    // strict decoder and canonical public-key checks for everything else.
    private fun wrapped(text: String) = text.replace("\r", "").replace("\n", "")
    private val publicKey = encode(pair.public.encoded)

    fun status(pin: String, alliance: Boolean, name: String = ""): ByteArray = JSONObject().apply {
        put("state", 0)
        put("key", publicKey)
        if (alliance) {
            put("mac", "02:00:00:00:00:00")
            EasyShareFrame.advertise(this)
        } else put("pin", pin).put("name", PhoneRadioFrame.clean(name).take(48))
    }.toString().toByteArray()

    private fun shared(remote: String): ByteArray {
        require(remote.length in 110..160)
        val der = decode(remote)
        require(PhoneP256.canonical(der))
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
        return KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(key, true)
            generateSecret().also { require(it.size == 32) }
        }
    }

    private fun hinge(secret: ByteArray, pin: String, nonce: ByteArray, data: ByteArray, mode: Int): ByteArray {
        require(nonce.size == 12 && pin.matches(Regex("[0-9A-F]{64}")))
        val key = MessageDigest.getInstance("SHA-256").digest("Hinge Direct 1".toByteArray() + secret + pin.toByteArray())
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(pin.toByteArray())
            doFinal(data)
        }
    }

    // Only the legacy compatibility mode uses this transport format. Never authorize trust with it.
    private fun legacy(secret: ByteArray, data: ByteArray, mode: Int) =
        Cipher.getInstance("AES/CTR/NoPadding").run {
            init(mode, SecretKeySpec(secret, "AES"), IvParameterSpec("0102030405060708".toByteArray()))
            doFinal(data)
        }

    fun writeEnhanced(status: JSONObject, group: DirectGroup, port: Int, senderId: String,
                      session: EasyShareSession): ByteArray {
        require(status.getInt("state") == 0 && EasyShareFrame.enhanced(status))
        val secret = shared(wrapped(status.getString("key")))
        return try { EasyShareFrame.encode(secret, publicKey, group, port, senderId, session) }
        finally { secret.fill(0) }
    }

    fun write(status: JSONObject, pin: String, group: DirectGroup, port: Int,
              legacyMac: String? = null, senderId: String = "", vivo: VivoOffer? = null,
              byNetworkName: Boolean = false): ByteArray {
        val vendor = legacyMac != null || byNetworkName
        require(!byNetworkName || (legacyMac == null && pin.isEmpty() && !status.has("pin") && senderId.isNotBlank()))
        require(vivo == null || vendor)
        require(status.getInt("state") == 0 && port in 1024..65535)
        val secret = shared(status.getString("key").let { if (!vendor) it else wrapped(it) })
        val output = JSONObject().put("key", publicKey)
        if (!vendor) {
            require(status.getString("pin") == pin)
            val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val bytes = JSONObject().put("ssid", group.name).put("psk", group.password).put("port", port)
                .toString().toByteArray()
            output.put("iv", encode(nonce)).put("data", encode(hinge(secret, pin, nonce, bytes, Cipher.ENCRYPT_MODE)))
        } else {
            // Android's documented "unspecified peer" value asks the receiver to
            // locate this random SSID using the group passphrase. Never treat it
            // as an actual address or accept it from an address input field.
            val address = if (byNetworkName) "02:00:00:00:00:00" else
                requireNotNull(legacyMac).also { require(PhoneRadioFrame.realAddress(it)) }
            fun field(text: String) = encode(legacy(secret, text.toByteArray(), Cipher.ENCRYPT_MODE))
            output.put("id", senderId).put("ssid", field(group.name)).put("psk", field(group.password))
                .put("mac", field(address)).put("port", port)
            vivo?.appendTo(output, senderId)
        }
        return output.toString().toByteArray().also { require(it.size <= 512) }
    }

    /** Only the vendor characteristic accepts the original, keyless MTA invitation.
     * A keyed message must always pass the keyed parser. Never retry it as plain data.
     * This returns a pending request, not permission to join a network or receive files.
     */
    fun readVendorOffer(bytes: ByteArray, rejected: (String) -> Unit = {}): PhoneInvitation {
        require(bytes.size in 1..4096)
        val fields = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        if (EasyShareFrame.enhanced(fields)) {
            val secret = shared(wrapped(fields.getString("key")))
            return try { EasyShareFrame.decode(secret, fields) }
            finally { secret.fill(0) }
        }
        require(bytes.size <= 512 && listOf("catShareToken", "catShareCert").none(fields::has))
        if (fields.has("key")) return read(bytes, "", true, rejected)
        var step = "original_format"
        try {
            require(listOf("iv", "data", "wlan", "pin").none(fields::has))
            fun text(key: String) = fields.opt(key) as? String ?: throw IllegalArgumentException()
            step = "original_address"
            require(PhoneRadioFrame.realAddress(text("mac")))
            step = "original_group"
            val group = DirectGroup(text("ssid"), text("psk"))
            step = "original_port"
            val port = fields.opt("port")?.toString()?.toIntOrNull() ?: throw IllegalArgumentException()
            return PhoneInvitation(group, port, alliance = true, needsLinkConsent = true)
        } catch (e: Exception) {
            rejected(step)
            throw e
        }
    }

    fun read(bytes: ByteArray, pin: String, alliance: Boolean, rejected: (String) -> Unit = {}): PhoneInvitation {
        require(bytes.size in 1..512)
        val data = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        if (alliance) {
            var step = if (data.has("key")) "invite_key" else "invite_missing_key"
            try {
                val secret = shared(wrapped(data.getString("key")))
                fun field(key: String) = legacy(secret, decode(wrapped(data.getString(key))), Cipher.DECRYPT_MODE)
                    .decodeToString(throwOnInvalidSequence = true)
                step = "invite_address"
                require(PhoneRadioFrame.realAddress(field("mac")))
                step = "invite_group"
                val group = DirectGroup(field("ssid"), field("psk"))
                step = "invite_port"
                return PhoneInvitation(group, data.getInt("port"), true)
            } catch (e: Exception) {
                rejected(step)
                throw e
            }
        }
        val secret = shared(data.getString("key"))
        val plain = hinge(secret, pin, decode(data.getString("iv")), decode(data.getString("data")), Cipher.DECRYPT_MODE)
        val body = JSONObject(String(plain, Charsets.UTF_8))
        return PhoneInvitation(DirectGroup(body.getString("ssid"), body.getString("psk")), body.getInt("port"), false)
    }
}
