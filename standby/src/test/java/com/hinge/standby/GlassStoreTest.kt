package com.hinge.standby

import android.app.Application
import android.content.Context
import dev.chengeeker.lucent.LucentGlass
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GlassStoreTest {
    @Test fun manualEditsDoNotOverwritePresetsAndDisablePreservesThem() {
        val app = RuntimeEnvironment.getApplication()
        val store = GlassStore(app)
        assertTrue(store.style().glass)
        assertFalse(store.style().translucent)
        assertFalse(store.customEnabled)
        store.selectBuiltIn(true) {}
        assertEquals(LucentGlass(100, 63, 1f, 80), store.glassSettings())
        val clear = LucentGlass(101, 63, 0f, 100)
        val soft = LucentGlass(145, 250, 8.5f, 200)
        store.storeGlassPreset("通透", clear) {}
        store.saveCustomGlass(soft)
        assertNull(store.activeGlassPreset())
        assertEquals(clear, store.editingGlassPreset()?.glass)
        store.storeGlassPreset("柔和", soft) {}
        store.changeMaster(false)
        val reopened = GlassStore(app)
        assertFalse(reopened.style().glass)
        assertNull(reopened.style().activeGlass)
        reopened.changeMaster(true)
        assertEquals(soft, reopened.style().activeGlass)
        assertEquals(soft, reopened.activeGlassPreset()?.glass)
        reopened.applyGlassPreset("通透") {}
        assertEquals(clear, GlassStore(app).glassSettings())
        reopened.disableGlassPreset {}
        val off = GlassStore(app)
        assertFalse(off.customEnabled)
        assertTrue(off.style().translucent)
        assertNull(off.style().activeGlass)
        assertEquals(2, off.glassPresets().size)
        off.applyGlassPreset("柔和") {}
        off.removeGlassPreset("柔和") {}
        assertNull(off.activeGlassPreset())
        assertTrue(off.customEnabled)
        assertEquals(soft, off.glassSettings())
    }

    @Test fun invalidStoredValuesCannotCrashTheHost() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("lucent_glass", Context.MODE_PRIVATE)
        for (item in listOf("{", """{"glassRefraction":999,"glassPresets":[{}]}""")) {
            prefs.edit().putString("settings", item).apply()
            val store = GlassStore(app)
            assertFalse(store.customEnabled)
            assertEquals(LucentGlass(), store.glassSettings())
            assertTrue(store.glassPresets().isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { LucentGlass(blur = 2.25f) }
        assertThrows(IllegalArgumentException::class.java) { LucentGlass(highlight = 201) }
    }
}
