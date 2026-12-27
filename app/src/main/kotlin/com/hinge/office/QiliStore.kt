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

internal data class QiliSettingsState(
    val enabled: Boolean = false,
    val server: String = "",
    val username: String = "",
    val includePersonal: Boolean = true,
    val includeGoogle: Boolean = true,
    val hiddenSourceIds: Set<String> = emptySet(),
    val lastSyncMs: Long = 0L,
) {
    val isConfigured get() = enabled && server.isNotBlank() && username.isNotBlank()
}

/**
 * Stores Qili account metadata and Keystore-encrypted revocable device secret.
 * Never persists the user's web password or web session cookie.
 */
internal object QiliStore {
    private const val PREFS = "qili_calendar"
    private const val ALIAS = "hinge_qili_device_v1"
    private const val MODE = "AES/GCM/NoPadding"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private fun seal(account: QiliAccount): String {
        val cipher = Cipher.getInstance(MODE)
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(account.key.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(account.secret.toByteArray()), Base64.NO_WRAP)
    }

    private fun open(account: QiliAccount, encoded: String): QiliAccount = try {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(MODE)
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(account.key.toByteArray())
        account.copy(secret = String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
    } catch (_: Exception) {
        throw QiliSyncFailure("无法解密栖历设备凭据，请重新登录")
    }

    fun load(context: Context): QiliSettingsState {
        val p = prefs(context)
        val hasSecret = !p.getString("device", null).isNullOrEmpty()
        return QiliSettingsState(
            enabled = p.getBoolean("enabled", false) && hasSecret,
            server = p.getString("server", "").orEmpty(),
            username = p.getString("user", "").orEmpty(),
            includePersonal = p.getBoolean("includePersonal", true),
            includeGoogle = p.getBoolean("includeGoogle", true),
            hiddenSourceIds = p.getStringSet("hiddenSources", emptySet()).orEmpty().toSet(),
            lastSyncMs = p.getLong("lastSync", 0L),
        )
    }

    fun saveAccount(
        context: Context,
        account: QiliAccount,
        includePersonal: Boolean = true,
        includeGoogle: Boolean = true,
    ) {
        val sealed = seal(account)
        prefs(context).edit()
            .putBoolean("enabled", true)
            .putString("server", account.server)
            .putString("user", account.username)
            .putString("device", sealed)
            .putBoolean("includePersonal", includePersonal)
            .putBoolean("includeGoogle", includeGoogle)
            .apply()
    }

    fun updateOptions(
        context: Context,
        includePersonal: Boolean,
        includeGoogle: Boolean,
        resetHidden: Boolean = false,
    ) {
        val editor = prefs(context).edit()
            .putBoolean("includePersonal", includePersonal)
            .putBoolean("includeGoogle", includeGoogle)
        if (resetHidden) editor.remove("hiddenSources")
        editor.apply()
    }

    fun setSourceHidden(context: Context, sourceId: String, hidden: Boolean) {
        val current = prefs(context).getStringSet("hiddenSources", emptySet()).orEmpty().toMutableSet()
        if (hidden) current.add(sourceId) else current.remove(sourceId)
        prefs(context).edit().putStringSet("hiddenSources", current).apply()
    }

    fun resetHiddenSources(context: Context) {
        prefs(context).edit().remove("hiddenSources").apply()
    }

    fun updateSyncTime(context: Context, timeMs: Long) {
        prefs(context).edit().putLong("lastSync", timeMs).apply()
    }

    fun disconnect(context: Context) {
        val server = prefs(context).getString("server", "").orEmpty()
        prefs(context).edit().clear().putString("server", server).apply()
    }

    fun tryLoadAccount(context: Context): QiliAccount? {
        val p = prefs(context)
        if (!p.getBoolean("enabled", false)) return null
        val server = p.getString("server", "").orEmpty()
        val user = p.getString("user", "").orEmpty()
        val sealed = p.getString("device", "").orEmpty()
        if (server.isBlank() || user.isBlank() || sealed.isBlank()) return null
        return open(QiliAccount(server, user, ""), sealed)
    }

    private fun QiliAccount.copy(secret: String) = QiliAccount(server, username, secret)
}
