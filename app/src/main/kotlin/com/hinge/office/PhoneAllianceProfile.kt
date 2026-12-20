package com.hinge.office

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// MTA display hints only. Neither a name nor a brand identifies a trusted phone.
// Public IDs and senderBrand spelling follow HotKids/EasyShare v1.0.7 DeviceUtils.
internal class AllianceBrand(val name: String, val id: Int, val ids: IntRange = id..id, vararg aliases: String) {
    private val names = listOf(name, *aliases)

    fun matches(value: String) = names.any { key ->
        value.startsWith(key, ignoreCase = true) && value.getOrNull(key.length)?.isLetter() != true
    }
}

// Specific models precede their parent ranges. Only canonical IDs are selectable.
internal val allianceBrands = listOf(
    AllianceBrand("realme", 11),
    AllianceBrand("OnePlus", 42, 41..45),
    AllianceBrand("OPPO", 10, 10..19),
    AllianceBrand("vivo", 20, 20..29, "iQOO"),
    AllianceBrand("Black Shark", 32, 32..32, "BlackShark"),
    AllianceBrand("Xiaomi", 30, 30..39, "Redmi", "POCO"),
    AllianceBrand("Meizu", 50, 50..59),
    AllianceBrand("RedMagic", 66, 66..66, "Red Magic"),
    AllianceBrand("Nubia", 60, 60..69),
    AllianceBrand("Samsung", 70, 70..75),
    AllianceBrand("ZTE", 80, 80..89),
    AllianceBrand("Smartisan", 90, 90..95, "Jianguo"),
    AllianceBrand("Lenovo", 100, 100..109),
    AllianceBrand("Motorola", 110, 110..119, "Moto"),
    AllianceBrand("NIO", 120, 120..129),
    AllianceBrand("Pixel", 130, 130..139, "Google"),
    AllianceBrand("Honor", 140, 140..149),
    AllianceBrand("ROG", 160),
    AllianceBrand("ASUS", 161, 161..169, "ASUSTeK"),
    AllianceBrand("Hisense", 170, 170..179),
)

internal fun allianceBrandName(id: Int?): String? =
    if (id == null) null else allianceBrands.firstOrNull { id in it.ids }?.name

internal fun detectAllianceBrand(brand: String, manufacturer: String, model: String): Int {
    for (value in listOf(brand, model, manufacturer)) {
        val text = value.trim()
        allianceBrands.firstOrNull { it.matches(text) }?.let { return it.id }
    }
    return 0
}

private fun shortPhoneName(value: String, limit: Int): String =
    PhoneRadioFrame.label(value, limit).decodeToString().trimEnd()

// Keep the same nine UTF-8 bytes as the Hinge beacon so the two rows can be merged.
internal fun allianceAdvertisementName(name: String): ByteArray =
    "Hinge ${shortPhoneName(name, 9)}".trimEnd().toByteArray()

internal fun defaultPhoneName(name: String): String = shortPhoneName(name, 64).ifBlank { "Android" }

internal fun phoneAliasError(value: String): String? {
    val name = value.trim()
    return when {
        name.toByteArray().size > 64 -> "名称过长，请缩短到 64 字节以内"
        name != shortPhoneName(name, 64) -> "请移除换行或隐藏字符"
        else -> null
    }
}

internal class PhoneAllianceProfile(context: Context) {
    private val store = context.getSharedPreferences("phone_direct", Context.MODE_PRIVATE)
    val detectedBrand = detectAllianceBrand(Build.BRAND, Build.MANUFACTURER, Build.MODEL)
    var alias by mutableStateOf(store.getString("share_name", null).orEmpty().takeIf { phoneAliasError(it) == null }.orEmpty())
        private set
    var selectedBrand by mutableStateOf(store.getInt("share_brand", 0).takeIf { id -> allianceBrands.any { it.id == id } })
        private set

    fun displayName(defaultName: String): String = alias.ifBlank { defaultPhoneName(defaultName) }
    val brandId: Int get() = selectedBrand ?: detectedBrand
    val brandName: String get() = allianceBrandName(brandId) ?: "Unknown"

    fun save(name: String, selection: Int?) {
        require(phoneAliasError(name) == null && (selection == null || allianceBrands.any { it.id == selection }))
        val next = name.trim()
        if (next == alias && selection == selectedBrand) return
        // A currently advertised name must never outlive a change in visibility preferences.
        PhoneTileSession.stopWaiting()
        alias = next
        selectedBrand = selection
        store.edit().apply {
            if (next.isEmpty()) remove("share_name") else putString("share_name", next)
            if (selection == null) remove("share_brand") else putInt("share_brand", selection)
        }.apply()
    }
}
