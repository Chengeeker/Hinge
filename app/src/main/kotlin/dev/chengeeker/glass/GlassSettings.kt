package dev.chengeeker.glass

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

/** Optics shared by the lens preview and the app. Blur is measured in logical pixels. */
@Immutable
data class LucentGlass(
    val refraction: Int = 100,
    val dispersion: Int = 63,
    val blur: Float = 1f,
    val highlight: Int = 80,
) {
    init {
        require(refraction in 0..145 && dispersion in 0..250 && highlight in 0..200)
        require(blur in 0f..24f && (blur * 2f) % 1f == 0f)
    }
}

internal data class GlassPreset(val name: String, val glass: LucentGlass) {
    init { require(name == name.trim() && isValidName(name)) }

    val summary: String get() = with(glass) {
        val radius = blur.toString().removeSuffix(".0")
        "折射 $refraction% · 色散 $dispersion%\n模糊 $radius px · 高光 $highlight%"
    }

    companion object {
        const val MAX_COUNT = 20
        const val MAX_NAME_LENGTH = 20
        fun isValidName(raw: String): Boolean =
            raw.trim().length in 1..MAX_NAME_LENGTH &&
                raw.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
    }
}

private val defaultGlass = LucentGlass()

internal fun LucentGlass.fields() = mapOf<String, Number>(
    "glassRefraction" to refraction,
    "glassDispersion" to dispersion,
    "glassBlur" to blur.toDouble(),
    "glassHighlight" to highlight,
)

internal fun JSONObject.glassSettings() = LucentGlass(
    refraction = optInt("glassRefraction", defaultGlass.refraction),
    dispersion = optInt("glassDispersion", defaultGlass.dispersion),
    blur = optDouble("glassBlur", defaultGlass.blur.toDouble()).toFloat(),
    highlight = optInt("glassHighlight", defaultGlass.highlight),
)

// LucentGlass checks ranges and steps. Reject missing fields, strings and lossy conversions too.
internal fun JSONObject.validatedGlassSettings(): LucentGlass = glassSettings().also { value ->
    for ((key, number) in value.fields()) {
        require(opt(key) is Number && getDouble(key) == number.toDouble()) { "液态玻璃参数不正确" }
    }
}

internal fun JSONObject.glassPresets(): List<GlassPreset> {
    val items = optJSONArray("glassPresets") ?: return emptyList()
    require(items.length() <= GlassPreset.MAX_COUNT)
    val names = mutableSetOf<String>()
    return List(items.length()) { index ->
        val entry = items.getJSONObject(index)
        val name = entry.opt("name")
        require(name is String && names.add(name) && entry.length() == 5)
        GlassPreset(name, entry.validatedGlassSettings())
    }
}

internal fun List<GlassPreset>.toGlassArray() = JSONArray().also { items ->
    for (preset in this) items.put(JSONObject(preset.glass.fields()).put("name", preset.name))
}
