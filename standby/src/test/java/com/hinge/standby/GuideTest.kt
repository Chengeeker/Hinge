package com.hinge.standby

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.chengeeker.lucent.LucentGlass
import dev.chengeeker.lucent.LucentStyle
import dev.chengeeker.lucent.LucentTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h640dp")
class GuideTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun launcherUsesHingePaletteAndThemedMask() {
        val app = RuntimeEnvironment.getApplication()
        val icon = app.getDrawable(R.mipmap.ic_launcher) as android.graphics.drawable.AdaptiveIconDrawable
        org.junit.Assert.assertNotNull(icon.monochrome)
        val image = android.graphics.Bitmap.createBitmap(216, 216, android.graphics.Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, 216, 216)
        icon.draw(android.graphics.Canvas(image))
        val colors = IntArray(216 * 216)
        image.getPixels(colors, 0, 216, 0, 0, 216, 216)
        for (color in listOf(0xFF056C57, 0xFFFCDC8F, 0xFFFD5F3E, 0xFFFBC75C)) {
            org.junit.Assert.assertTrue("Missing Hinge color " + color.toString(16),
                colors.count { it == color.toInt() } > 12)
        }
    }

    @Test fun launcherHandsOffToTheGuideWithoutForwardingExternalData() {
        val app = RuntimeEnvironment.getApplication()
        val entry = Intent.makeMainActivity(android.content.ComponentName(app, LauncherActivity::class.java)).putExtra("unexpected", true)
        val controller = org.robolectric.Robolectric.buildActivity(LauncherActivity::class.java, entry).create()
        try {
            val activity = controller.get()
            val target = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(true, activity.isFinishing)
            assertEquals(android.content.ComponentName(app, GuideActivity::class.java), target.component)
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, target.flags)
            assertNull(target.extras)
            assertNull(target.data)
        } finally {
            controller.destroy()
        }
    }

    @Test fun desktopSwitchWorksWithoutHostAndKeepsModuleSettingsReachable() {
        val app = RuntimeEnvironment.getApplication()
        val glass = GlassStore(app)
        val launcher = LauncherIcon(app)
        val pm = app.packageManager
        val entry = android.content.ComponentName(app, LauncherActivity::class.java)
        fun resolved(intent: Intent) = pm.queryIntentActivities(
            intent.setPackage(app.packageName), android.content.pm.PackageManager.ResolveInfoFlags.of(0L)
        ).map { it.activityInfo }
        fun activities(intent: Intent) = resolved(intent).map { it.name }
        fun desktop() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        fun icons() = activities(desktop())
        org.junit.Assert.assertTrue(resolved(desktop()).single().taskAffinity.isNullOrEmpty())
        val guide = listOf(GuideActivity::class.java.name)
        assertEquals(listOf(entry.className), icons())
        compose.setContent {
            LucentTheme {
                StandbyGuide(HostStatus(Compatibility.MISSING), glass, {}, {})
            }
        }
        compose.onNodeWithText("设置").performClick()
        val toggle = compose.onNodeWithText("在桌面显示图标")
        try {
            toggle.performScrollTo().assertIsOn().performClick()
            toggle.assertIsOff()
            assertEquals(false, LauncherIcon(app).isVisible())
            assertEquals(emptyList<String>(), icons())
            assertEquals(guide, activities(Intent(Intent.ACTION_MAIN)
                .addCategory("de.robv.android.xposed.category.MODULE_SETTINGS")))
            assertEquals(guide, activities(Intent(android.service.quicksettings.TileService.ACTION_QS_TILE_PREFERENCES)))
            assertEquals(guide, activities(Intent(Intent.ACTION_APPLICATION_PREFERENCES)))
            compose.onNodeWithText("液态玻璃效果").performScrollTo().performClick()
            toggle.performScrollTo().assertIsOff().performClick()
            toggle.assertIsOn()
            assertEquals(true, LauncherIcon(app).isVisible())
            assertEquals(listOf(entry.className), icons())
            assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                pm.getComponentEnabledSetting(entry))
        } finally {
            launcher.setVisible(true)
        }
    }

    @Test fun compatibleVersionShowsProcessRestartAndScopeWithoutClaimingActivation() {
        val glass = GlassStore(RuntimeEnvironment.getApplication())
        var settings = 0
        var launch = 0
        compose.setContent {
            LucentTheme(LucentStyle(mode = "dark", font = 1.5f)) {
                StandbyGuide(HostStatus(Compatibility.READY, "3.1.6+234", 234), glass, { settings++ }, { launch++ })
            }
        }
        compose.onNodeWithText("指南").performClick()
        compose.onNodeWithText("只需重启 Hinge 进程").assertIsDisplayed()
        compose.onNodeWithText("无需软重启", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("com.hinge.office", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("打开 Hinge 应用信息", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("hinge_standby v1", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("刷新状态").assertDoesNotExist()
        compose.onNodeWithText("两个保活开关都可以关").assertDoesNotExist()
        compose.onNodeWithText("打开 Hinge").performScrollTo().performClick()
        compose.onNodeWithText("设置").performClick()
        compose.onNodeWithText("如何恢复原状").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, settings)
            assertEquals(1, launch)
        }
    }

    @Test fun incompatibleVersionHasNoLaunchOrSettingsActions() {
        val glass = GlassStore(RuntimeEnvironment.getApplication())
        compose.setContent {
            LucentTheme {
                StandbyGuide(HostStatus(Compatibility.UNSUPPORTED, "3.7.1+243", 243), glass,
                    { error("unexpected settings") }, { error("unexpected launch") })
            }
        }
        compose.onNodeWithText("暂不支持 Hinge 3.7.1+243").assertIsDisplayed()
        compose.onNodeWithText("打开 Hinge").assertDoesNotExist()
        compose.onNodeWithText("指南").performClick()
        compose.onNodeWithText("打开 Hinge 应用信息", substring = true).assertHasNoClickAction()
        compose.onNodeWithText("打开 Hinge").assertDoesNotExist()
    }

    @Test fun pagesKeepHelpAndSettingsSeparateFromLiveStatus() {
        val glass = GlassStore(RuntimeEnvironment.getApplication())
        val active = StandbyStatus(true, true, true, false, false, true, 0, 0, 0, loaded = true)
        val host = HostStatus(Compatibility.READY, "3.2.1+236", 236, snapshot = active)
        compose.setContent {
            LucentTheme(LucentStyle(glass = false, font = 1.5f)) {
                StandbyGuide(host, glass, {}, {})
            }
        }
        compose.onNodeWithText("模块已生效").assertIsDisplayed()
        compose.onNodeWithText("查看启用步骤").assertDoesNotExist()
        compose.onNodeWithText("启用步骤").assertDoesNotExist()
        compose.onNodeWithText("在桌面显示图标").assertDoesNotExist()
        compose.onNodeWithText("指南").performClick()
        compose.onNodeWithText("刷新状态").assertDoesNotExist()
        compose.onNodeWithText("模块开关不可用").assertDoesNotExist()
        val question = compose.onNodeWithText("临时 root 可以用吗？").performScrollTo()
        val barTop = compose.onNodeWithText("指南").fetchSemanticsNode().boundsInRoot.top
        org.junit.Assert.assertTrue(question.fetchSemanticsNode().boundsInRoot.bottom <= barTop)
        question.performClick()
        compose.onNodeWithText("临时 root 下也能", substring = true).assertExists()
        compose.onNodeWithText("为什么作用域只选 Hinge？").performScrollTo().performClick()
        compose.onNodeWithText("只在 Hinge 主进程工作", substring = true).assertExists()
        compose.onNodeWithText("设置").performClick()
        compose.onNodeWithText("在桌面显示图标").assertIsDisplayed()
        compose.onNodeWithText("常见问题").assertDoesNotExist()
        compose.onNodeWithText("指南").performClick()
        compose.onNodeWithText("只在 Hinge 主进程工作", substring = true).assertExists()
        compose.onNodeWithText("状态").performClick()
        compose.onNodeWithText("模块已生效").assertIsDisplayed()
    }

    @Test fun statusRequestCanOnlyReachLiveHostAndRequiresCompleteReply() {
        val request = standbyRequest()
        assertEquals("com.hinge.office", request.`package`)
        assertEquals("com.hinge.office.STANDBY_STATUS_V2", request.action)
        assertEquals(Intent.FLAG_RECEIVER_REGISTERED_ONLY, request.flags)
        assertNull(request.component)
        assertNull(request.extras)
        val extras = Bundle().apply {
            putBoolean("active", true)
            putBoolean("bound", true)
            putBoolean("scan", false)
            putBoolean("persistent", false)
            putBoolean("overlay", true)
            putLong("lastWake", 100L)
            putLong("lastReady", 200L)
            putLong("lastFile", 300L)
        }
        assertNull(standbyResult(Activity.RESULT_OK, extras, 235))
        extras.putBoolean("idle", false)
        assertNull(standbyResult(Activity.RESULT_CANCELED, extras, 235))
        val active = StandbyStatus(true, true, false, false, true, false, 100L, 200L, 300L, loaded = true)
        assertEquals(active, standbyResult(Activity.RESULT_OK, extras, 235))
        assertNull(standbyResult(Activity.RESULT_OK, extras, 236))
        assertNull(standbyResult(Activity.RESULT_OK, extras, 239))
        extras.putBoolean("loaded", false)
        assertNull(standbyResult(Activity.RESULT_OK, extras, 236))
        extras.putBoolean("loaded", true)
        assertEquals(active, standbyResult(Activity.RESULT_OK, extras, 236))
        extras.putBoolean("active", false)
        assertEquals(active.copy(active = false), standbyResult(Activity.RESULT_OK, extras, 236))
        extras.putBoolean("loaded", false)
        assertEquals(active.copy(active = false, loaded = false), standbyResult(Activity.RESULT_OK, extras, 236))
        assertEquals(active.copy(active = false, loaded = false), standbyResult(Activity.RESULT_OK, extras, 237))
        assertEquals(active.copy(active = false, loaded = false), standbyResult(Activity.RESULT_OK, extras, 238))
        assertEquals(active.copy(active = false, loaded = false), standbyResult(Activity.RESULT_OK, extras, 239))
        assertEquals(active.copy(active = false, loaded = false), standbyResult(Activity.RESULT_OK, extras, 240))
        assertEquals(active.copy(active = false, loaded = false), standbyResult(Activity.RESULT_OK, extras, 241))
        assertEquals(active.copy(active = false, loaded = false), standbyResult(Activity.RESULT_OK, extras, 242))
        assertNull(standbyResult(Activity.RESULT_OK, extras, 243))
    }

    @Test fun refreshWithoutAReplyDoesNotInferActivationOrLaunchTheHost() {
        val glass = GlassStore(RuntimeEnvironment.getApplication())
        val host = HostStatus(Compatibility.READY, "3.2.0+235", 235)
        val status = mutableStateOf(host)
        val snapshot = StandbyStatus(true, true, true, false, false, true, 0, 0, 0, loaded = true)
        compose.setContent {
            LucentTheme {
                StandbyGuide(status.value, glass, { error("unexpected settings") },
                    { error("unexpected launch") }, { status.value = host.copy(snapshot = snapshot) })
            }
        }
        compose.onNodeWithText("未收到状态").assertIsDisplayed()
        compose.onNodeWithText("模块已生效").assertDoesNotExist()
        compose.onNodeWithText("刷新状态").performClick()
        compose.onNodeWithText("模块已生效").assertIsDisplayed()
        compose.onNodeWithText("电脑已绑定").assertExists()
        compose.onNodeWithText("蓝牙监听已登记").assertExists()
        compose.onNodeWithText("低功耗待命中").assertExists()
        compose.onNodeWithText("常驻通知 关 · 透明悬浮窗 关", substring = true).assertExists()
        compose.onNodeWithText("最近记录").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("指南").performClick()
        compose.onNodeWithText("hinge_standby v2", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("两个保活开关都可以关").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Xposed 模块", substring = true).assertDoesNotExist()
        compose.onNodeWithText("状态").performClick()
        compose.runOnIdle { status.value = host.copy(snapshot = snapshot.copy(active = false, loaded = false)) }
        compose.onNodeWithText("模块未生效").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { status.value = host.copy(reading = true) }
        compose.onNodeWithText("刷新状态").assertIsNotEnabled()
        compose.onNodeWithText("最近记录").assertDoesNotExist()
    }

    @Test fun moduleSwitchShowsLoadedAndActiveSeparatelyFromSavedPreferences() {
        val glass = GlassStore(RuntimeEnvironment.getApplication())
        val host = HostStatus(Compatibility.READY, "3.7.0+242", 242)
        val inactive = StandbyStatus(false, true, false, true, true, false, 0, 0, 0, loaded = false)
        val status = mutableStateOf(host)
        compose.setContent {
            LucentTheme(LucentStyle(mode = "dark", font = 1.5f)) {
                StandbyGuide(status.value, glass, { error("unexpected settings") },
                    { error("unexpected launch") })
            }
        }
        compose.onNodeWithText("未收到状态").assertIsDisplayed()
        compose.onNodeWithText("模块未生效").assertDoesNotExist()
        compose.runOnIdle { status.value = host.copy(snapshot = inactive) }
        compose.onNodeWithText("模块未生效").assertIsDisplayed()
        compose.onNodeWithText("当前进程未加载模块", substring = true).assertExists()
        compose.onNodeWithText("常驻通知 开 · 透明悬浮窗 开", substring = true).assertExists()
        val loaded = inactive.copy(loaded = true)
        compose.runOnIdle { status.value = host.copy(snapshot = loaded) }
        compose.onNodeWithText("模块已加载，尚未开启").assertIsDisplayed()
        compose.onNodeWithText("请在 Hinge 的「保活设置」开启「Xposed 模块」", substring = true).assertExists()
        compose.onNodeWithText("模块已生效").assertDoesNotExist()
        compose.runOnIdle { status.value = host.copy(snapshot = loaded.copy(active = true)) }
        compose.onNodeWithText("模块已生效").assertIsDisplayed()
        compose.onNodeWithText("常驻通知和透明悬浮窗已关闭", substring = true).assertExists()
        compose.onNodeWithText("常驻通知 开 · 透明悬浮窗 开", substring = true).assertDoesNotExist()
        compose.onNodeWithText("两个保活开关都可以关").assertDoesNotExist()
        compose.onNodeWithText("当前进程未加载模块", substring = true).assertDoesNotExist()
        compose.onNodeWithText("查看启用步骤").performScrollTo().performClick()
        compose.onNodeWithText("模块开关不可用").assertDoesNotExist()
        compose.onNodeWithText("3　在 Hinge 开启「Xposed 模块」").performScrollTo().assertHasNoClickAction()
        compose.onNodeWithText("退到后台后由谁收件？").performScrollTo().performClick()
        compose.onNodeWithText("收件核心负责监听唤醒", substring = true).assertExists()
        compose.runOnIdle { status.value = host.copy(snapshot = loaded) }
        compose.onNodeWithText("状态").performClick()
        compose.onNodeWithText("常驻通知 开 · 透明悬浮窗 开", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun guideSwitchGatesCustomEditorAndHeaderKeepsExactInput() {
        val app = RuntimeEnvironment.getApplication()
        val glass = GlassStore(app)
        compose.setContent {
            LucentTheme(glass.style()) {
                StandbyGuide(HostStatus(Compatibility.MISSING), glass, {}, {})
            }
        }
        compose.onNodeWithText("设置").performClick()
        fun entry() = compose.onNodeWithTag("glass-choice-entry")
        val toggle = compose.onNodeWithText("液态玻璃效果")
        toggle.performScrollTo().assertIsOn().performClick()
        entry().assertDoesNotExist()
        toggle.performScrollTo().assertIsOff().performClick()
        entry().performScrollTo().performClick()
        compose.onNodeWithTag("glass-choice-row-false").assertIsSelected()
        compose.onNodeWithTag("glass-choice-row-custom").performScrollTo().performClick()
        compose.onNodeWithText("自定义液态玻璃效果").assertIsDisplayed()
        compose.onNodeWithTag("glass-value-模糊").performScrollTo().performClick()
        compose.onNodeWithText("指南").assertDoesNotExist()
        val input = compose.onNodeWithTag("glass-input")
        input.performTextReplacement("2.25")
        compose.onNodeWithText("确定").assertIsNotEnabled()
        input.performTextReplacement("2.5")
        compose.onNodeWithText("确定").performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("助手设置").assertIsDisplayed()
        entry().assertTextContains("自定义")
        assertEquals(LucentGlass(blur = 2.5f), GlassStore(app).style().activeGlass)
    }
}
