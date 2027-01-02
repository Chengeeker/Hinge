package com.hinge.office

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Deliberately not a data class. Its contents must not appear in UI state or logs. */
internal class DesktopRelayConfig private constructor(val host: String, val key: String, val unified: Boolean = false) {
    companion object {
        private val domain = Regex("hinge-desktop-[0-9a-f]{16}[.][a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?[.]workers[.]dev")
        private val unifiedHost = Regex("[A-Za-z0-9.-]+(?::[0-9]{1,5})?")
        private val token = Regex("[0-9a-f]{64}")
        private val relayId = Regex("[A-Za-z0-9_-]{8,160}")

        fun parse(data: JSONObject?): DesktopRelayConfig? {
            if (data == null) return null
            val host = data.opt("host") as? String ?: return null
            val key = data.opt("key") as? String ?: return null
            val unified = data.optBoolean("unified", false)
            return when {
                unified && unifiedHost.matches(host) && relayId.matches(key) -> DesktopRelayConfig(host, key, unified = true)
                !unified && domain.matches(host) && token.matches(key) -> DesktopRelayConfig(host, key, unified = false)
                else -> null
            }
        }
    }
}

/** Only LAN desktop pairing may publish a relay. The pin and peer ID authenticate the encrypted entry. */
internal object DesktopRelayStore {
    private const val ALIAS = "hinge_desktop_relay_v1"
    private fun prefs(context: Context) = context.getSharedPreferences("desktop_peer_pins", Context.MODE_PRIVATE)
    fun entry(id: String) = "desktopRelay.$id"

    private fun deriveUnified(context: Context, peer: String): DesktopRelayConfig? {
        val (endpoint, _, _) = readUnifiedCredentials(context) ?: return null
        val encryptionKey = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getString("cloud_relay_encryption_key", "").orEmpty().trim()
        if (encryptionKey.isBlank()) return null
        val id = DesktopClientIdentity.pinKey(peer)
        if (!prefs(context).contains(id)) return null
        val host = runCatching {
            val uri = java.net.URI(endpoint)
            val h = uri.host ?: return null
            if (uri.port > 0) "$h:${uri.port}" else h
        }.getOrNull() ?: return null
        val targetRelayId = runCatching { RelayCrypto.id(encryptionKey, peer) }.getOrNull() ?: return null
        return DesktopRelayConfig.parse(
            JSONObject()
                .put("host", host)
                .put("key", targetRelayId)
                .put("unified", true)
        )
    }

    fun configured(context: Context, peer: String): Boolean {
        if (peer.isBlank() || peer.length > 256) return false
        val id = DesktopClientIdentity.pinKey(peer)
        val data = prefs(context)
        return data.contains(id) && (data.contains(entry(id)) || deriveUnified(context, peer) != null)
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    internal fun seal(config: DesktopRelayConfig, secret: SecretKey, id: String, pin: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        check(cipher.iv.size == 12)
        cipher.updateAAD("$id/$pin".toByteArray())
        val bytes = JSONObject()
            .put("host", config.host)
            .put("key", config.key)
            .put("unified", config.unified)
            .toString().toByteArray()
        return cipher.iv + cipher.doFinal(bytes)
    }

    internal fun open(bytes: ByteArray, secret: SecretKey, id: String, pin: String): DesktopRelayConfig {
        require(bytes.size in 29..1024)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD("$id/$pin".toByteArray())
        val json = JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        return checkNotNull(DesktopRelayConfig.parse(json))
    }

    @Synchronized
    fun sync(context: Context, peer: String, pin: String, reply: JSONObject): Boolean {
        if (!reply.has("desktopRelay")) return true // Legacy desktop, no update.
        val id = DesktopClientIdentity.pinKey(peer)
        val data = prefs(context)
        if (data.getString(id, null) != pin) return false
        val config = DesktopRelayConfig.parse(reply.optJSONObject("desktopRelay"))
        val encrypted = try {
            config?.let { Base64.encodeToString(seal(it, key(true), id, pin), Base64.NO_WRAP) }
        } catch (_: Exception) { null }
        return data.edit().putString(entry(id), encrypted).commit() &&
            (encrypted != null || reply.isNull("desktopRelay"))
    }

    fun saveLocalRelayDeviceId(context: Context, localRelayDeviceId: String) {
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .edit().putString("cloud_relay_local_device_id", localRelayDeviceId).apply()
    }

    fun readUnifiedCredentials(context: Context): Triple<String, String, String>? {
        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("cloud_relay_enabled", false)) return null
        val endpoint = prefs.getString("cloud_relay_endpoint", "").orEmpty().trim().trimEnd('/')
        val token = prefs.getString("cloud_relay_device_token", "").orEmpty().trim()
        val localId = prefs.getString("cloud_relay_local_device_id", "").orEmpty().trim()
        if (endpoint.isBlank() || token.isBlank() || localId.isBlank()) return null
        return Triple(endpoint, token, localId)
    }

    @Synchronized
    fun read(context: Context, peer: String): DesktopRelayConfig {
        deriveUnified(context, peer)?.let { return it }
        val id = DesktopClientIdentity.pinKey(peer)
        val data = prefs(context)
        try {
            val pin = checkNotNull(data.getString(id, null))
            val encoded = checkNotNull(data.getString(entry(id), null))
            return open(Base64.decode(encoded, Base64.NO_WRAP), key(false), id, pin)
        } catch (_: Exception) {
            throw IllegalStateException("无法读取公网配置，请解锁手机或在局域网重新打开电脑桌面")
        }
    }
}
