package com.hinge.office

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeepAlivePageTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val register = org.junit.rules.TestRule { base, _ -> object : org.junit.runners.model.Statement() {
        override fun evaluate() {
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            org.robolectric.Shadows.shadowOf(context.packageManager).addActivityIfNotPresent(android.content.ComponentName(context, ComponentActivity::class.java))
            base.evaluate()
        }
    } }
    @get:Rule val rules: org.junit.rules.TestRule = org.junit.rules.RuleChain.outerRule(register).around(compose)

    private val state = mapOf(
        "standbyLoaded" to false, "standbyModule" to false,
        "persistentNotification" to true, "overlayKeepAliveEnabled" to true,
        "companionSupported" to true, "companionAssociated" to true,
        "batteryOptimizationIgnored" to false,
    )

    @Test fun moduleGatesNotificationButIgnoresLegacyOverlayAndKeepsDiagnostics() {
        var status by mutableStateOf(state)
        val actions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                KeepAliveContent(status, false, { option, checked ->
                    assertEquals(StandbySwitch.Module, option)
                    status = status + ("standbyModule" to checked)
                }, { actions.add(it) })
            }
        }
        val module = compose.onNodeWithText("Xposed 模块")
        val notification = compose.onNodeWithText("常驻通知")
        val retired = compose.onNodeWithText("透明悬浮窗")
        module.assertIsNotEnabled().assertIsOff()
        notification.assertIsEnabled().assertIsOn()
        retired.assertDoesNotExist()
        compose.runOnIdle { status = status + ("standbyLoaded" to true) }
        module.assertIsEnabled().performClick().assertIsOn()
        notification.assertIsNotEnabled().assertIsOff()
        retired.assertDoesNotExist()
        compose.onNodeWithText("Windows 自动唤醒").performScrollTo().performClick()
        compose.onNodeWithText("解除绑定").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("复制连接诊断").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("readConnectionDiagnostics"), actions) }
        module.performScrollTo().performClick().assertIsOff()
        notification.assertIsEnabled().assertIsOn()
        retired.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h1220dp-mdpi")
    fun renderStandbySettingsForReview() {
        // Synthetic, local test data only. Never copy a user's device screenshot into CI.
        var loaded by mutableStateOf(true)
        var active by mutableStateOf(true)
        compose.setContent {
            val colors = originalPalette(0xff6750a4L, dark = loaded)
            MaterialTheme(colorScheme = colors, typography = hingeTypography(0, colors, 0)) {
                Surface {
                    KeepAliveContent(state + mapOf("standbyLoaded" to loaded, "standbyModule" to active,
                        "standbyArmed" to active, "notificationPermission" to true,
                        "companionAssociated" to loaded), false, { _, _ -> }, {})
                }
            }
        }
        for (mode in listOf("active", "manual", "unloaded")) {
            compose.runOnIdle {
                loaded = mode != "unloaded"
                active = mode == "active"
            }
            compose.onNodeWithText("Xposed 模块").assertIsDisplayed()
            compose.onNodeWithText("复制连接诊断").assertIsDisplayed()
            compose.onNodeWithText("悬浮窗", substring = true).assertDoesNotExist()
            compose.onNodeWithText("两项", substring = true).assertDoesNotExist()
            compose.runOnUiThread {
                val root = WindowInspector.getGlobalWindowViews().last { it.width > 0 && it.height > 0 }
                val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                try {
                    root.draw(Canvas(image))
                    val file = java.io.File("build/parity/keep-alive-" + mode + ".png")
                    file.parentFile?.mkdirs()
                    file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally {
                    image.recycle()
                }
            }
        }
    }

    @Test fun titlesShareOneColumnOnNarrowScreenAtMaximumFontScale() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                MaterialTheme {
                    KeepAliveContent(state + mapOf("standbyLoaded" to true, "standbyModule" to true,
                        "companionAssociated" to false), false, { _, _ -> }, {})
                }
            }
        }
        val titles = listOf("Xposed 模块", "常驻通知", "Windows 自动唤醒",
            "通知设置", "电池优化豁免", "锁定后台与自启动", "应用详情", "复制连接诊断")
        val leftEdges = titles.map { title ->
            val node = compose.onNodeWithText(title, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            val bounds = node.fetchSemanticsNode().boundsInRoot
            assertTrue(title, bounds.left >= 0f && bounds.width > 0f && bounds.right <= 320f)
            bounds.left
        }
        assertEquals(1, leftEdges.distinct().size)
    }
}
