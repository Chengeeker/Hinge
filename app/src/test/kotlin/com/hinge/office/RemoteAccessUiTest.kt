package com.hinge.office

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.time.YearMonth
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RemoteAccessUiTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val register = org.junit.rules.TestRule { base, _ -> object : org.junit.runners.model.Statement() {
        override fun evaluate() {
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            org.robolectric.Shadows.shadowOf(context.packageManager).addActivityIfNotPresent(android.content.ComponentName(context, ComponentActivity::class.java))
            base.evaluate()
        }
    } }
    @get:Rule val rules: org.junit.rules.TestRule = org.junit.rules.RuleChain.outerRule(register).around(compose)
    private val usage = TunnelUsage(YearMonth.of(2026, 12), 3 * GB, 10 * GB)

    @Test fun automaticRelayNeedsNoAddressAndStillRequiresAnExplicitTrafficConfirmation() {
        var choice by mutableStateOf("")
        var calls = 0
        val computers = listOf(mapOf("deviceId" to "a", "name" to "客厅电脑"),
            mapOf("deviceId" to "b", "name" to "书房电脑"))
        compose.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    if (choice.isEmpty()) {
                        RelayComputers(true, computers, setOf("b")) { choice = it }
                    } else {
                        TunnelConfirmForm("书房电脑", null, usage, { choice = "" }) { calls++ }
                    }
                }
            }
        }
        compose.onNodeWithText("等待同步公网配置").assertExists()
        compose.onNodeWithText("已同步公网配置 · 点击连接").assertExists()
        capture("relay-devices")
        compose.onNodeWithText("书房电脑").performClick()
        compose.runOnIdle { assertEquals("b", choice); assertEquals(0, calls) }
        compose.onNodeWithText("公网远控会消耗流量").assertIsDisplayed()
        compose.onNodeWithText("本月预算剩余 7.00 GB").assertExists()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        capture("relay-confirm")
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertEquals(0, calls) }
        compose.onNodeWithText("书房电脑").performClick()
        compose.onNodeWithText("继续连接").performClick()
        compose.runOnIdle { assertEquals(1, calls) }
    }

    @Test fun onlyExplicitRemovalFromThePinnedPeerClearsTheStoredRelay() {
        val context = compose.activity
        val peer = "paired"
        val id = DesktopClientIdentity.pinKey(peer)
        val prefs = context.getSharedPreferences("desktop_peer_pins", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString(id, "pin").putString(DesktopRelayStore.entry(id), "test").apply()
        val removed = org.json.JSONObject().put("desktopRelay", org.json.JSONObject.NULL)
        assertTrue(DesktopRelayStore.configured(context, peer))
        assertFalse(DesktopRelayStore.sync(context, peer, "different", removed))
        assertTrue(DesktopRelayStore.sync(context, peer, "pin", org.json.JSONObject()))
        assertTrue(DesktopRelayStore.configured(context, peer))
        assertTrue(DesktopRelayStore.sync(context, peer, "pin", removed))
        assertFalse(DesktopRelayStore.configured(context, peer))
        assertTrue(prefs.contains(id))
    }

    @Test fun budgetAndExplicitConfirmationBeforeConnecting() {
        var open by mutableStateOf(false)
        var calls = 0
        compose.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    if (open) TunnelConfirmForm("书房电脑", "192.168.1.21", usage, { open = false }) { calls++ }
                    else TrafficSummary(usage) { open = true }
                }
            }
        }
        compose.onNodeWithText("月预算 10.00 GB · 剩余 7.00 GB").assertIsDisplayed()
        capture("usage")
        compose.onNodeWithText("调整月预算").performClick()
        compose.onNodeWithText("公网远控会消耗流量").assertIsDisplayed()
        capture("confirm")
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertEquals(0, calls); open = true }
        compose.onNodeWithText("继续连接").performClick()
        compose.runOnIdle { assertEquals(1, calls) }
    }

    @Test fun wakeRequiresValidMacAndAddress() {
        var calls = 0
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    WakeComputerForm("书房电脑", "", "192.168.1.21", {}) { _, _ -> calls++ }
                }
            }
        }
        compose.onNodeWithText("发送开机请求").performClick()
        compose.onNodeWithText("请填写有效的 12 位网卡地址").assertExists()
        compose.runOnIdle { assertEquals(0, calls) }
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("00:11:22:33:44:55")
        capture("wake")
        compose.onNodeWithText("发送开机请求").performClick()
        compose.runOnIdle { assertEquals(1, calls) }
    }

    @Test fun noPublicAddressOrFallbackWithoutVpn() {
        assertThrows(IllegalArgumentException::class.java) { TunnelRoute.select(compose.activity, "8.8.8.8") }
        assertThrows(IllegalStateException::class.java) { TunnelRoute.select(compose.activity, "192.168.1.21") }
    }

    private fun capture(mode: String) {
        compose.waitForIdle()
        compose.runOnUiThread {
            val root = WindowInspector.getGlobalWindowViews().last { it.width > 0 && it.height > 0 }
            val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            try {
                root.draw(Canvas(image))
                val file = java.io.File("build/parity/remote-access-$mode.png")
                file.parentFile?.mkdirs()
                file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
    }
}
