package dev.chengeeker.glass

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.json.JSONArray
import org.json.JSONObject

// The host owns the master switch and its existing two-way style preference.
// Customizing never rewrites that preference. Disabling the preset restores it.
internal class GlassStore(context: Context) {
    private val prefs = context.getSharedPreferences("lucent_glass", Context.MODE_PRIVATE)
    private val restored = runCatching { JSONObject(prefs.getString("settings", null) ?: "{}") }
        .getOrDefault(JSONObject())
    private var value by mutableStateOf(
        runCatching { restored.validatedGlassSettings() }.getOrDefault(LucentGlass())
    )
    private var items by mutableStateOf(
        runCatching { restored.glassPresets() }.getOrDefault(emptyList())
    )
    private var name by mutableStateOf(restored.optString("glassPresetName").takeIf { n -> items.any { it.name == n } })
    var enabled by mutableStateOf(restored.optBoolean("customGlass", false))
        private set

    fun glassSettings() = value
    fun glassPresets() = items
    fun editingGlassPreset() = items.firstOrNull { it.name == name }
    fun activeGlassPreset() = editingGlassPreset()?.takeIf { enabled && it.glass == value }

    private fun persist() {
        val json = JSONObject(value.fields()).put("glassPresets", items.toGlassArray())
            .put("glassPresetName", name.orEmpty()).put("customGlass", enabled)
        prefs.edit().putString("settings", json.toString()).apply()
    }

    fun saveCustomGlass(glass: LucentGlass) {
        value = glass
        enabled = true
        persist()
    }

    fun storeGlassPreset(label: String, glass: LucentGlass, done: () -> Unit) {
        val preset = GlassPreset(label, glass)
        val previous = items.indexOfFirst { it.name == label }
        if (previous < 0 && items.size >= GlassPreset.MAX_COUNT) return
        items = items.toMutableList().apply {
            if (previous < 0) add(preset) else set(previous, preset)
        }
        applyGlassPreset(label, done)
    }

    fun applyGlassPreset(label: String, done: () -> Unit) {
        val preset = items.firstOrNull { it.name == label } ?: return
        name = label
        saveCustomGlass(preset.glass)
        done()
    }

    fun disableGlassPreset(done: () -> Unit) {
        enabled = false
        name = null
        persist()
        done()
    }

    fun removeGlassPreset(label: String, done: () -> Unit) {
        items = items.filterNot { it.name == label }
        if (name == label) name = null
        persist()
        done()
    }
}

private val stores = java.util.WeakHashMap<Context, GlassStore>()

@Composable
internal fun rememberGlassStore(): GlassStore {
    val app = LocalContext.current.applicationContext
    return remember(app) { synchronized(stores) { stores.getOrPut(app) { GlassStore(app) } } }
}

/** Custom selection only. Callers keep their host's master switch and surface-specific policy. */
@Composable
fun currentGlass(): LucentGlass? {
    val store = rememberGlassStore()
    return if (store.enabled) store.glassSettings() else null
}
