package com.hinge.office

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class PhoneShortcut(val id: String, val name: String)

/** Recent, signed Hinge peers only. A Sharesheet selection is a routing hint, never consent
 * to send files or proof of the identity of a newly discovered peer. */
internal class PhoneShortcuts(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    private val app = context.applicationContext
    private val file = File(app.noBackupFilesDir, "phone-shortcuts.json")
    private data class Entry(val id: String, val name: String, val token: String, val seen: Long)

    /** Call only after a completed transfer and successful signature verification. */
    fun remember(id: String, name: String) {
        val label = clean(name)
        if (!fingerprint.matches(id) || label.isBlank()) return
        change(id) { entries, now ->
            val token = entries.firstOrNull { it.id == id }?.token
                ?: PREFIX + UUID.randomUUID().toString().replace("-", "")
            (listOf(Entry(id, label, token, now)) + entries.filterNot { it.id == id }).take(LIMIT)
        }
    }

    fun forget(id: String) = change { entries, _ -> entries.filterNot { it.id == id } }

    fun refresh() = change { entries, _ -> entries }

    fun list(): List<PhoneShortcut> = recent().values.toList()

    fun target(intent: Intent): PhoneShortcut? {
        if (Build.VERSION.SDK_INT < 29 ||
            (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE)) return null
        val token = runCatching { intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID) }.getOrNull() ?: return null
        if (!opaqueId.matches(token)) return null
        return recent()[token]
    }

    private fun recent() = synchronized(storage) { read().fresh(clock()).labels() }

    private fun List<Entry>.fresh(now: Long) = filter { it.seen in 1..now && now - it.seen < LIFETIME }

    private fun List<Entry>.labels(): Map<String, PhoneShortcut> {
        val names = groupBy { it.name.take(18).lowercase() }
        return associate { item ->
            val same = names.getValue(item.name.take(18).lowercase())
            // Use the stable relative order of opaque tokens, never part of a phone's fingerprint.
            val ordinal = same.count { it.token < item.token } + 1
            val label = if (same.size == 1) item.name else "$ordinal · " + item.name
            item.token to PhoneShortcut(item.id, label)
        }
    }

    private fun clean(name: String) =
        PhoneRadioFrame.clean(name.take(256)).dropLastWhile { it.isHighSurrogate() }.trimEnd()

    private fun read(): List<Entry> {
        if (!atomicExists(file)) return emptyList()
        return runCatching {
            val data = JSONArray(atomicRead(file))
            require(data.length() <= LIMIT)
            List(data.length()) { index ->
                val row = data.getJSONObject(index)
                val item = Entry(row.getString("id"), row.getString("name"), row.getString("token"), row.getLong("seen"))
                require(fingerprint.matches(item.id) && opaqueId.matches(item.token))
                require(item.name.isNotBlank() && item.name == clean(item.name))
                item
            }.also { rows ->
                require(rows.distinctBy { it.token }.size == rows.size && rows.distinctBy { it.id }.size == rows.size)
            }
        }.getOrDefault(emptyList())
    }

    // Serialize changes across Activity instances. Resolving a target never waits for Launcher IPC.
    private fun change(used: String? = null, update: (List<Entry>, Long) -> List<Entry>) {
        if (Build.VERSION.SDK_INT < 29) return
        synchronized(publishing) {
            val entries = synchronized(storage) {
                val now = clock()
                val before = read()
                val after = update(before.fresh(now), now)
                if (before != after) {
                    val json = JSONArray()
                    after.forEach {
                        json.put(JSONObject().put("id", it.id).put("name", it.name)
                            .put("token", it.token).put("seen", it.seen))
                    }
                    try { atomicWrite(file, json.toString()) } catch (_: Exception) { return }
                }
                after
            }
            // Work profiles, locked users and OEM rate limits may temporarily block publication.
            runCatching { publish(entries.labels(), used) }
        }
    }

    @RequiresApi(29)
    private fun publish(targets: Map<String, PhoneShortcut>, used: String?) {
        val manager = app.getSystemService(ShortcutManager::class.java) ?: return
        val main = ComponentName(app, MainActivity::class.java)
        val current = manager.dynamicShortcuts
        val other = (current + manager.manifestShortcuts).count { it.activity == main && !opaqueId.matches(it.id) }
        val room = (manager.maxShortcutCountPerActivity - other).coerceAtLeast(0)
        val wanted = targets.entries.take(room)
        val keys = wanted.map { it.key }.toSet()
        val stale = (current + manager.pinnedShortcuts).filter { it.isEnabled && opaqueId.matches(it.id) && it.id !in keys }
            .map { it.id }.distinct()
        if (stale.isNotEmpty()) {
            manager.removeDynamicShortcuts(stale)
            manager.disableShortcuts(stale)
        }
        if (wanted.isEmpty()) return
        val previous = current.associateBy { it.id }
        val changed = wanted.mapIndexedNotNull { rank, (token, target) ->
            val old = previous[token]
            if (old?.rank == rank && old.shortLabel?.toString() == target.name &&
                old.categories?.contains(CATEGORY) == true) return@mapIndexedNotNull null
            // SURFACE_LAUNCHER exclusion currently prevents platform ShortcutManager publication
            // on all surfaces. Never request a pin and keep launcher taps separate from SEND.
            ShortcutInfo.Builder(app, token)
                .setActivity(main)
                .setIntent(Intent(Intent.ACTION_MAIN).setComponent(main))
                .setIcon(Icon.createWithResource(app, R.drawable.app_icon))
                .setShortLabel(target.name)
                .setLongLabel(target.name)
                .setCategories(setOf(CATEGORY))
                .setRank(rank)
                .build()
        }
        if (changed.isNotEmpty() && !manager.addDynamicShortcuts(changed)) return
        wanted.firstOrNull { it.value.id == used }?.let { manager.reportShortcutUsed(it.key) }
    }

    private companion object {
        const val LIMIT = 4
        const val LIFETIME = 7L * 24 * 60 * 60 * 1000
        const val PREFIX = "hinge-phone-"
        const val CATEGORY = "com.hinge.office.category.PHONE_SHARE"
        val fingerprint = Regex("[0-9A-F]{64}")
        val opaqueId = Regex(PREFIX + "[0-9a-f]{32}")
        val storage = Any()
        val publishing = Any()
    }
}
