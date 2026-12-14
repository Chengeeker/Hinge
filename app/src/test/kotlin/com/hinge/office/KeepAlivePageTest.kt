package com.hinge.office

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

    @Test fun moduleGatesBothRowsWithoutHidingDiagnosticsOrChangingSavedValues() {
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
        val overlay = compose.onNodeWithText("透明悬浮窗")
        module.assertIsNotEnabled().assertIsOff()
        notification.assertIsEnabled().assertIsOn()
        overlay.assertIsEnabled().assertIsOn()
        compose.runOnIdle { status = status + ("standbyLoaded" to true) }
        module.assertIsEnabled().performClick().assertIsOn()
        notification.assertIsNotEnabled().assertIsOff()
        overlay.assertIsNotEnabled().assertIsOff()
        compose.onNodeWithText("Windows 自动唤醒").performScrollTo().performClick()
        compose.onNodeWithText("解除绑定").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("复制连接诊断").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("readConnectionDiagnostics"), actions) }
        module.performScrollTo().performClick().assertIsOff()
        notification.assertIsEnabled().assertIsOn()
        overlay.assertIsEnabled().assertIsOn()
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
        val titles = listOf("Xposed 模块", "常驻通知", "透明悬浮窗", "Windows 自动唤醒",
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
