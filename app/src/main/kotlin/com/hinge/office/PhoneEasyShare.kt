package com.hinge.office

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

private const val EASY_HEADER = 12
private const val EASY_MAGIC = 0x45535001 // ESP, framing version 1
private const val EASY_FRAME = 480
private const val EASY_LIMIT = 4096
private val easyRandom = SecureRandom()

/** Credentials for one transfer only. Neither field belongs in logs or transfer history. */
internal class EasyShareSession(val token: String, val pin: String) {
    init {
        require(token.matches(Regex("[A-Za-z0-9_-]{32,128}")))
        require(pin.matches(Regex("[a-f0-9]{64}")))
    }

    override fun toString() = "EasyShareSession(redacted)"

    companion object {
        fun fresh(pin: String) = EasyShareSession(
            RelayCrypto.encode(ByteArray(32).also(easyRandom::nextBytes)), pin.lowercase(),
        )
    }
}

/** Easy Share 1.0.7 uses the catShare wire names on the alliance characteristics. */
internal object EasyShareFrame {
    private const val UNSPECIFIED = "02:00:00:00:00:00"
    private val sender = Regex("(?:[0-9a-fA-F]{4}|[0-9a-fA-F]{16})")
    private val aliases = listOf("cryptoVersion", "authToken", "certificateSha256",
        "easyShareCrypto", "easyShareToken", "easyShareCert")

    // A version marker is a commitment. A partial or unknown secure offer must not
    // reach either of the older invitation parsers.
    fun enhanced(status: JSONObject): Boolean {
        require(aliases.none(status::has))
        if (!status.has("catShareCrypto")) {
            require(!status.has("catShareToken") && !status.has("catShareCert"))
            return false
        }
        require(status.opt("catShareCrypto") == 2 && !status.has("easyShare"))
        if (status.has("catShare")) require((status.opt("catShare") as? Int ?: 0) > 0)
        return true
    }

    fun advertise(status: JSONObject) {
        status.put("catShare", BuildConfig.VERSION_CODE).put("catShareCrypto", 2)
    }

    // RFC 5869, one SHA-256 output block. The caller handles P-256 validation and ECDH.
    private fun metadataKey(secret: ByteArray): SecretKeySpec {
        require(secret.size == 32)
        val prk = RelayCrypto.hmac("Easy Share BLE v2".toByteArray(), secret)
        val bytes = try {
            RelayCrypto.hmac(prk, "P2P metadata AES-GCM".toByteArray() + byteArrayOf(1))
        } finally {
            prk.fill(0)
        }
        return SecretKeySpec(bytes, "AES").also { bytes.fill(0) }
    }

    private fun cipher(key: SecretKeySpec, mode: Int, nonce: ByteArray, field: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(field.toByteArray())
        }

    fun encode(secret: ByteArray, publicKey: String, group: DirectGroup, port: Int,
               senderId: String, session: EasyShareSession): ByteArray {
        require(port in 1024..65535 && sender.matches(senderId) && publicKey.isNotBlank())
        val key = metadataKey(secret)
        val data = JSONObject().put("id", senderId).put("key", publicKey).put("port", port)
        advertise(data)
        data.put("catShareToken", session.token).put("catShareCert", session.pin)
        fun seal(field: String, value: String) {
            val nonce = ByteArray(12).also(easyRandom::nextBytes)
            val encrypted = cipher(key, Cipher.ENCRYPT_MODE, nonce, field).doFinal(value.toByteArray())
            data.put(field, Base64.getEncoder().encodeToString(nonce + encrypted))
        }
        seal("ssid", group.name)
        seal("psk", group.password)
        // This peer joins by network name and passphrase. Never invent a hardware address.
        seal("mac", UNSPECIFIED)
        return data.toString().toByteArray().also { require(it.size <= EASY_LIMIT) }
    }

    fun decode(secret: ByteArray, data: JSONObject): PhoneInvitation {
        require(enhanced(data) && listOf("iv", "data", "wlan", "pin").none(data::has))
        fun text(name: String) = data.opt(name) as? String ?: throw IllegalArgumentException()
        require(sender.matches(text("id")) && text("key").isNotBlank())
        val port = data.opt("port") as? Int ?: throw IllegalArgumentException()
        val session = EasyShareSession(text("catShareToken"), text("catShareCert"))
        val key = metadataKey(secret)
        fun open(field: String): String {
            val bytes = Base64.getDecoder().decode(text(field))
            require(bytes.size in 29..91) // nonce + 1..63 plaintext bytes + tag
            return cipher(key, Cipher.DECRYPT_MODE, bytes.copyOf(12), field)
                .doFinal(bytes, 12, bytes.size - 12).decodeToString(throwOnInvalidSequence = true)
        }
        val address = open("mac")
        require(address == UNSPECIFIED || PhoneRadioFrame.realAddress(address))
        return PhoneInvitation(DirectGroup(open("ssid"), open("psk")), port, alliance = true, easy = session)
    }

    fun split(data: ByteArray): List<ByteArray> {
        require(data.size in 1..EASY_LIMIT)
        if (data.size <= EASY_FRAME) return listOf(data)
        val capacity = EASY_FRAME - EASY_HEADER
        return (data.indices step capacity).map { start ->
            val length = minOf(capacity, data.size - start)
            ByteBuffer.allocate(EASY_HEADER + length).putInt(EASY_MAGIC).putInt(data.size).putInt(start)
                .put(data, start, length).array()
        }
    }
}

/** One assembler per GATT peer. The owner limits peer count and connection lifetime. */
internal class EasyShareFragments {
    private var pending: ByteBuffer? = null

    fun append(packet: ByteArray): ByteArray? {
        val previous = pending
        pending = null // Invalid input drops the entire partial offer.
        require(packet.size in 1..512)
        if (packet[0] != 'E'.code.toByte()) {
            require(previous == null)
            return packet
        }
        require(packet.size in (EASY_HEADER + 1)..EASY_FRAME)
        val frame = ByteBuffer.wrap(packet)
        require(frame.int == EASY_MAGIC)
        val total = frame.int
        val offset = frame.int
        require(total in 1..EASY_LIMIT && offset in 0 until total)
        val buffer = previous ?: ByteBuffer.allocate(total)
        require(buffer.capacity() == total && buffer.position() == offset && frame.remaining() <= buffer.remaining())
        buffer.put(frame)
        if (!buffer.hasRemaining()) return buffer.array()
        pending = buffer
        return null
    }
}
