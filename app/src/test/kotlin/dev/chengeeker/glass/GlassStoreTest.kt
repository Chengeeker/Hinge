package dev.chengeeker.glass

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GlassStoreTest {
    @Test fun typedValuesMustMatchTheSliderStepsAndBoundsExactly() {
        assertEquals(0f, parseOpticValue("0", 24, true))
        assertEquals(1f, parseOpticValue("1", 24, true))
        assertEquals(2.5f, parseOpticValue("2,5", 24, true))
        assertEquals(24f, parseOpticValue("24.0", 24, true))
        for (invalid in listOf("2.25", "24.5", "0.500001", "-1", "", "NaN")) {
            assertNull(parseOpticValue(invalid, 24, true))
        }
        assertEquals(80f, parseOpticValue("80", 200, false))
        assertNull(parseOpticValue("80.5", 200, false))
        assertNull(parseOpticValue("201", 200, false))
    }

    @Test fun manualEditsDoNotOverwritePresetsAndDisablePreservesThem() {
        val app = RuntimeEnvironment.getApplication()
        val store = GlassStore(app)
        assertFalse(store.enabled)
        assertEquals(LucentGlass(100, 63, 1f, 80), store.glassSettings())
        val clear = LucentGlass(101, 63, 0f, 100)
        val soft = LucentGlass(145, 250, 8.5f, 200)
        store.storeGlassPreset("通透", clear) {}
        store.saveCustomGlass(soft)
        assertNull(store.activeGlassPreset())
        assertEquals(clear, store.editingGlassPreset()?.glass)
        store.storeGlassPreset("柔和", soft) {}
        val reopened = GlassStore(app)
        assertEquals(soft, reopened.activeGlassPreset()?.glass)
        reopened.applyGlassPreset("通透") {}
        assertEquals(clear, GlassStore(app).glassSettings())
        reopened.disableGlassPreset {}
        val off = GlassStore(app)
        assertFalse(off.enabled)
        assertEquals(2, off.glassPresets().size)
        off.applyGlassPreset("柔和") {}
        off.removeGlassPreset("柔和") {}
        assertNull(off.activeGlassPreset())
        assertTrue(off.enabled)
        assertEquals(soft, off.glassSettings())
    }

    @Test fun invalidStoredValuesCannotCrashTheHost() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lucent_glass", Context.MODE_PRIVATE)
        for (item in listOf("{", """{"glassRefraction":999,"glassPresets":[{}]}""")) {
            prefs.edit().putString("settings", item).apply()
            val store = GlassStore(app)
            assertFalse(store.enabled)
            assertEquals(LucentGlass(), store.glassSettings())
            assertTrue(store.glassPresets().isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { LucentGlass(blur = 2.25f) }
        assertThrows(IllegalArgumentException::class.java) { LucentGlass(highlight = 201) }
    }
}
