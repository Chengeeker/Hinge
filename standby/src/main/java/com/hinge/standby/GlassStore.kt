package com.hinge.standby

import android.content.Context
import androidx.compose.runtime.*
import dev.chengeeker.lucent.LucentGlass
import dev.chengeeker.lucent.LucentStyle
import org.json.JSONObject

/** The guide stores only its own appearance. The master switch preserves the last selection. */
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
    var masterEnabled by mutableStateOf(restored.optBoolean("glass", true))
        private set
    var translucent by mutableStateOf(restored.optBoolean("translucent", false))
        private set
    var customEnabled by mutableStateOf(restored.optBoolean("customGlass", false))
        private set

    fun style() = LucentStyle(
        dynamic = true, glass = masterEnabled, translucent = translucent,
        customGlass = if (masterEnabled && customEnabled) value else null,
    )

    fun changeMaster(on: Boolean) {
        masterEnabled = on
        persist()
    }

    fun selectBuiltIn(classic: Boolean, done: () -> Unit) {
        translucent = classic
        disableGlassPreset(done)
    }

    fun glassSettings() = value
    fun glassPresets() = items
    fun editingGlassPreset() = items.firstOrNull { it.name == name }
    fun activeGlassPreset() = editingGlassPreset()?.takeIf { customEnabled && it.glass == value }

    private fun persist() {
        val json = JSONObject(value.fields()).put("glassPresets", items.toGlassArray())
            .put("glass", masterEnabled).put("translucent", translucent)
            .put("glassPresetName", name.orEmpty()).put("customGlass", customEnabled)
        prefs.edit().putString("settings", json.toString()).apply()
    }

    fun saveCustomGlass(glass: LucentGlass) {
        value = glass
        customEnabled = true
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
        customEnabled = false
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
