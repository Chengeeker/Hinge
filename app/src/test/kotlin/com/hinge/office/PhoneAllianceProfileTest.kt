package com.hinge.office

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class PhoneAllianceProfileTest {
    @Test fun brandIdsCoverSubbrandsAndUnrecognizedModelsKeepTheDefault() {
        assertEquals(11, detectAllianceBrand("realme", "OPPO", "RMX"))
        assertEquals(42, detectAllianceBrand("OnePlus", "OPPO", "OnePlus 13"))
        assertEquals(20, detectAllianceBrand("iQOO", "vivo", "Neo"))
        assertEquals(30, detectAllianceBrand("Redmi", "Xiaomi", "Note"))
        assertEquals(66, detectAllianceBrand("", "Nubia", "Red Magic 10"))
        assertEquals(130, detectAllianceBrand("google", "Google", "Pixel 9"))
        assertEquals(0, detectAllianceBrand("generic", "unknown", "rogue phone"))
        for (brand in allianceBrands) assertEquals(brand.name, allianceBrandName(brand.id))
        assertEquals("OPPO", allianceBrandName(19))
        assertEquals("Black Shark", allianceBrandName(32))
        assertEquals("OnePlus", allianceBrandName(45))
        assertEquals("Samsung", allianceBrandName(75))
        assertEquals("ASUS", allianceBrandName(169))
        for (id in listOf(null, -1, 0, 40, 255)) assertNull(allianceBrandName(id))
    }

    @Test fun theLabelNeverOverridesAnExplicitOrAmbiguousBrand() {
        val frame = PhoneRadioFrame
        val data = ByteArray(27)
        "vivo X".toByteArray().copyInto(data, 10)
        fun read(vararg fields: String): PhoneAllianceBeacon.Match {
            val values = fields.associate { frame.shortUuid(it) to ByteArray(6) } + (frame.name to data)
            return requireNotNull(PhoneAllianceBeacon.parse(listOf(frame.alliance), values, null))
        }
        assertEquals(10, read("010a").brandId)
        assertFalse(read("010a").vivo)
        assertEquals(29, read("001d").brandId)
        assertTrue(read("0114").vivo)
        assertEquals(140, read("018c").brandId)
        assertNull(read("010a", "0114").brandId)
        assertNull(read("0172").brandId)
        assertNull(read("01ff").brandId)
        assertNull(read().brandId)
        assertTrue(read().vivo)
    }

    @Test fun shortNameMatchesHingeBeaconWithoutSplittingChineseOrEmoji() {
        val frame = PhoneRadioFrame
        assertEquals("Hinge 客厅的", allianceAdvertisementName("客厅的手机").decodeToString())
        for (name in listOf("客厅的手机", "12345678😀", "ab😀😀", "vivo X", "A".repeat(64), "旅途 🏕")) {
            val short = allianceAdvertisementName(name)
            assertTrue(short.size <= 16)
            val label = short.decodeToString(throwOnInvalidSequence = true)
            val model = frame.beacon("12345678", name).decodeToString(4, throwOnInvalidSequence = true).trim()
            assertTrue(frame.sameAdvertisement("1234", label, "12345678", model))
        }
        assertNull(phoneAliasError("  " + "汉".repeat(20) + "😀  "))
        assertNotNull(phoneAliasError("汉".repeat(22)))
        assertNotNull(phoneAliasError("abc\u202Edef"))
        assertNotNull(phoneAliasError("abc\nxyz"))
        assertEquals("汉".repeat(21), defaultPhoneName("汉".repeat(25)))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhoneAllianceProfileStorageTest {
    @Test fun settingsSurviveReopeningAndResetToTheCurrentDeviceWithoutChangingSharingPermissions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val profile = PhoneAllianceProfile(context)
        assertEquals("旧名称", profile.displayName("旧名称"))
        assertNull(profile.selectedBrand)
        profile.save("  游戏手机  ", 42)
        val saved = PhoneAllianceProfile(context)
        assertEquals("游戏手机", saved.displayName("新名称"))
        assertEquals(42, saved.brandId)
        assertEquals("OnePlus", saved.brandName)
        assertThrows(IllegalArgumentException::class.java) { saved.save("测试", 255) }
        assertThrows(IllegalArgumentException::class.java) { saved.save("名".repeat(22), 10) }
        assertEquals("游戏手机", saved.alias)
        saved.save("", null)
        val reset = PhoneAllianceProfile(context)
        assertEquals("新名称", reset.displayName("新名称"))
        assertEquals(reset.detectedBrand, reset.brandId)
        assertFalse(PhonePreferences(context).alliance)
        assertFalse(PhonePreferences(context).enhancedOnly)
    }

    @Test fun upgradeRemovesOnlyTheRetiredPreferenceAndPreservesVendorSettings() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = context.getSharedPreferences("phone_direct", Context.MODE_PRIVATE)
        for (oldValue in listOf(true, false)) {
            store.edit().putBoolean("auto_address", oldValue).putBoolean("direct", true)
                .putBoolean("alliance", true).putBoolean("enhanced_only", true)
                .putString("share_name", "旅行手机").putInt("share_brand", 42)
                .putString("unrelated", "keep").apply()
            val expected = store.all - "auto_address"
            repeat(2) {
                val preferences = PhonePreferences(context)
                assertTrue(preferences.direct)
                assertTrue(preferences.alliance)
                assertTrue(preferences.enhancedOnly)
                assertEquals(expected, store.all)
            }
            val profile = PhoneAllianceProfile(context)
            assertEquals("旅行手机", profile.alias)
            assertEquals(42, profile.brandId)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "zh-rCN-w320dp-h840dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneAllianceProfileDialogTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val register = org.junit.rules.TestRule { base, _ -> object : org.junit.runners.model.Statement() {
        override fun evaluate() {
            val context = ApplicationProvider.getApplicationContext<Context>()
            org.robolectric.Shadows.shadowOf(context.packageManager).addActivityIfNotPresent(
                android.content.ComponentName(context, ComponentActivity::class.java))
            base.evaluate()
        }
    } }
    @get:Rule val rules: org.junit.rules.TestRule = org.junit.rules.RuleChain.outerRule(register).around(compose)

    @Test fun previewAndResetAreOnlyCommittedWhenSaved() {
        val profile = PhoneAllianceProfile(compose.activity)
        profile.save("客厅的手机", 42)
        compose.setContent { MaterialTheme { PhoneAllianceProfileSettings(profile, "系统名称") } }
        compose.onNodeWithText("互传显示名和品牌").performClick()
        compose.onNodeWithText("厂商互传简称为「Hinge 客厅的」").assertExists()
        compose.onNodeWithText("恢复默认").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle {
            assertEquals("客厅的手机", profile.alias)
            assertEquals(42, profile.selectedBrand)
        }
        compose.onNodeWithText("互传显示名和品牌").performClick()
        compose.onNodeWithText("恢复默认").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("汉".repeat(22))
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNodeWithText("保存").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals("系统名称", profile.displayName("系统名称"))
            assertNull(profile.selectedBrand)
        }
    }
}
