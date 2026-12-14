package com.hinge.office

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/** The UI displays only the short code. Signing uses the entire per-connection digest. */
internal class PhoneSession(
    val code: String,
    val binding: ByteArray,
    val signedOffers: Boolean,
    private val channel: Socket? = null,
    private val receiverId: String? = null,
) {
    fun receiverOn(socket: Socket): String? = receiverId.takeIf { signedOffers && channel === socket }
}

/** The receiver's identity is valid for one receive window, independent of desktop pairing. */
internal class PhoneTls(private val key: PrivateKey, private val cert: X509Certificate,
                        private val dispose: () -> Unit = {}) : Closeable {
    val pin = DesktopClientIdentity.fingerprint(cert.encoded)
    private val serverContext = SSLContext.getInstance("TLS").apply {
        val manager = object : X509KeyManager {
            override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = null
            override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
            override fun getServerAliases(type: String?, issuers: Array<out Principal>?) =
                if (type == "EC") arrayOf("nearby") else null
            override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
                getServerAliases(type, issuers)?.firstOrNull()
            override fun getPrivateKey(alias: String?) = key.takeIf { alias == "nearby" }
            override fun getCertificateChain(alias: String?) = arrayOf(cert).takeIf { alias == "nearby" }
        }
        init(arrayOf(manager), null, SecureRandom())
    }

    fun accept(raw: Socket) = secure(serverContext, raw, false)
    override fun close() = dispose()

    companion object {
        private const val PREFIX = "hinge_nearby_session_"
        private val active = mutableSetOf<String>()

        @Synchronized fun create(): PhoneTls {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            // A killed process may leave a key behind. Never reuse it or touch desktop keys.
            for (old in store.aliases().toList()) {
                if (old.startsWith(PREFIX) && old !in active) store.deleteEntry(old)
            }
            val alias = PREFIX + UUID.randomUUID()
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512).build())
            val pair = generator.generateKeyPair()
            val identity = PhoneTls(pair.private, store.getCertificate(alias) as X509Certificate) {
                synchronized(this) {
                    active.remove(alias)
                    runCatching { store.deleteEntry(alias) }
                }
            }
            active.add(alias)
            return identity
        }

        fun connect(raw: Socket, pin: String): SSLSocket {
            require(pin.matches(Regex("[A-F0-9]{64}")))
            val trust = object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, auth: String?) =
                    throw CertificateException("Unexpected client certificate")
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, auth: String?) {
                    val leaf = chain?.firstOrNull() ?: throw CertificateException("缺少接收端证书")
                    if (DesktopClientIdentity.fingerprint(leaf.encoded) != pin)
                        throw CertificateException("接收设备已变化，请重新选择")
                }
            }
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
            return secure(context, raw, true)
        }

        private fun secure(context: SSLContext, raw: Socket, client: Boolean): SSLSocket {
            val tls = context.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
            tls.useClientMode = client
            tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            tls.soTimeout = 8_000
            tls.startHandshake()
            return tls
        }

        // HPF2 reserves 8 bytes of BOTH nonces for capability signalling, leaving
        // 192 random bits each. HPF1 peers still hash the full transcript.
        private val marker = "HNG-HPF2".toByteArray()

        fun checkCode(socket: SSLSocket, pin: String): String = handshake(socket, pin, false).code
        fun negotiate(socket: SSLSocket, pin: String, signingKey: () -> KeyPair = PhoneProof::signingKey): PhoneSession {
            val session = handshake(socket, pin, true)
            if (!session.signedOffers) return session
            if (socket.useClientMode) {
                val verified = PhoneProof.verifyReceiver(DataInputStream(socket.inputStream), session)
                return PhoneSession(session.code, session.binding, true, socket, verified)
            }
            val output = DataOutputStream(socket.outputStream)
            PhoneProof.writeReceiver(output, signingKey(), session)
            output.flush()
            return session
        }

        // Commit before seeing the other side's nonce so neither endpoint can
        // choose a matching code afterwards.
        private fun handshake(socket: SSLSocket, pin: String, upgrade: Boolean): PhoneSession {
            val input = DataInputStream(socket.inputStream)
            val out = socket.outputStream
            val random = ByteArray(32).also { SecureRandom().nextBytes(it) }
            if (upgrade) marker.copyInto(random)
            fun read() = ByteArray(32).also { input.readFully(it) }
            fun write(value: ByteArray) { out.write(value); out.flush() }
            fun hash(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
            val transcript = if (socket.useClientMode) {
                write(hash(random))
                val response = read()
                write(random)
                random + response
            } else {
                val commitment = read()
                write(random)
                val revealed = read()
                check(MessageDigest.isEqual(commitment, hash(revealed))) { "无法核对本次请求" }
                revealed + random
            }
            val digest = hash("Hinge phone share v1".toByteArray() + pin.toByteArray() + transcript)
            val number = digest.take(4).fold(0L) { n, b -> (n shl 8) or (b.toLong() and 255) }
            val code = (number % 1_000_000).toString().padStart(6, '0').chunked(3).joinToString(" ")
            val signed = upgrade && marker.indices.all { transcript[it] == marker[it] && transcript[32 + it] == marker[it] }
            return PhoneSession(code, digest, signed)
        }
    }
}
