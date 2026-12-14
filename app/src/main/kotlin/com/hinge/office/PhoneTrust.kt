package com.hinge.office

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import org.json.JSONObject

internal object PhoneP256 {
    // DER SubjectPublicKeyInfo for id-ecPublicKey + prime256v1 and a 65-byte
    // uncompressed point. Reject explicit curves, alternative encodings and trailing data.
    private val p256 = byteArrayOf(
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01,
        0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00, 0x04,
    )
    fun canonical(key: ByteArray) = key.size == 91 && p256.indices.all { key[it] == p256[it] }
}

/** The installation key is exchanged only inside TLS. The proof domains are directional. */
internal object PhoneProof {
    private const val ALIAS = "hinge_phone_sender_v1"
    private const val ALGORITHM = "SHA256withECDSA"
    private val senderDomain = "Hinge HPF2 sender proof\u0000".toByteArray()
    private val receiverDomain = "Hinge HPF2 receiver proof\u0000".toByteArray()

    fun keyId(): String = DesktopClientIdentity.fingerprint(signingKey().public.encoded)

    @Synchronized fun signingKey(): KeyPair {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val entry = store.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
        if (entry != null) return KeyPair(entry.certificate.publicKey, entry.privateKey)
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256).build())
        return generator.generateKeyPair()
    }

    // A receiver proves the connection before an offer exists. Even an empty offer
    // from a sender is signed in a different domain and cannot serve as a reply.
    private fun Signature.bind(session: PhoneSession, key: ByteArray, header: ByteArray?) {
        require(session.signedOffers && session.binding.size == 32)
        update(if (header == null) receiverDomain else senderDomain)
        update(session.binding) // Full digest of the receiver pin and both nonces.
        update(key)
        if (header != null) update(header)
    }

    fun writeReceiver(out: DataOutputStream, pair: KeyPair, session: PhoneSession) =
        sign(out, pair, session, null)

    fun write(out: DataOutputStream, pair: KeyPair, session: PhoneSession, header: ByteArray) =
        sign(out, pair, session, header)

    private fun sign(out: DataOutputStream, pair: KeyPair, session: PhoneSession, header: ByteArray?) {
        val key = pair.public.encoded
        check(PhoneP256.canonical(key)) { "当前设备无法完成手机签名" }
        val proof = Signature.getInstance(ALGORITHM).run {
            initSign(pair.private)
            bind(session, key, header)
            sign()
        }
        out.write(key)
        out.writeByte(proof.size)
        out.write(proof)
    }

    fun verifyReceiver(input: DataInputStream, session: PhoneSession): String =
        verifyProof(input, session, null)

    fun verify(input: DataInputStream, session: PhoneSession, header: ByteArray): String =
        verifyProof(input, session, header)

    private fun verifyProof(input: DataInputStream, session: PhoneSession, header: ByteArray?): String {
        val key = ByteArray(91).also { input.readFully(it) }
        val length = input.readUnsignedByte()
        if (!PhoneP256.canonical(key) || length !in 8..72) throw IOException("手机签名格式无效")
        val proof = ByteArray(length).also { input.readFully(it) }
        val valid = try {
            val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(key))
            Signature.getInstance(ALGORITHM).run {
                initVerify(publicKey)
                bind(session, key, header)
                verify(proof)
            }
        } catch (_: Exception) {
            false
        }
        if (!valid) throw IOException("手机签名验证失败")
        return DesktopClientIdentity.fingerprint(key)
    }
}

internal data class TrustedPhone(val id: String, val name: String)

/** Directional, local-only auto-receive grants. Never import the desktop trust list. */
internal class PhoneTrust(context: Context) {
    private val file = File(context.noBackupFilesDir, "phone-auto-receive.json")

    fun list(): List<TrustedPhone> = synchronized(lock) {
        runCatching { read().map { TrustedPhone(it.key, it.value) }.sortedBy { it.name } }
            .getOrDefault(emptyList())
    }

    fun isTrusted(offer: PhoneOffer): Boolean {
        val id = offer.verifiedId ?: return false
        return list().any { it.id == id }
    }

    /** Called only on an explicit, checked acceptance of the current offer. */
    fun remember(offer: PhoneOffer): Boolean {
        val id = offer.verifiedId ?: return false
        if (!keyId.matches(id) || offer.sender.isBlank()) return false
        return update { it[id] = offer.sender }
    }

    fun forget(id: String): Boolean = update { it.remove(id) }

    private fun read(): MutableMap<String, String> {
        if (!atomicExists(file)) return mutableMapOf()
        val records = JSONObject(atomicRead(file))
        return records.keys().asSequence().associateWith { id ->
            require(keyId.matches(id))
            records.getString(id).also { require(it.isNotBlank()) }
        }.toMutableMap()
    }

    private fun update(change: (MutableMap<String, String>) -> Unit): Boolean = synchronized(lock) {
        runCatching {
            val grants = read().apply { change(this) }
            atomicWrite(file, JSONObject(grants).toString())
            read() == grants
        }.getOrDefault(false)
    }

    private companion object {
        val lock = Any()
        val keyId = Regex("[0-9A-F]{64}")
    }
}
