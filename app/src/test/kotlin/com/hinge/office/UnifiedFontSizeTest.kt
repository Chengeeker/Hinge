package com.hinge.office

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnifiedFontSizeTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val register = org.junit.rules.TestRule { base, _ -> object : org.junit.runners.model.Statement() {
        override fun evaluate() {
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            org.robolectric.Shadows.shadowOf(context.packageManager).addActivityIfNotPresent(android.content.ComponentName(context, ComponentActivity::class.java))
            base.evaluate()
        }
    } }
    @get:Rule val rules: org.junit.rules.TestRule = org.junit.rules.RuleChain.outerRule(register).around(compose)

    @Test fun dragChangesOnlyLocalPercentageUntilReleaseAndAllReferenceStepsAreAvailable() {
        var stored by mutableFloatStateOf(1f)
        var writes = 0
        compose.setContent { MaterialTheme { FontSizeSetting(stored) { stored = it; writes++ } } }
        val slider = compose.onNodeWithContentDescription("字体大小")
        slider.performTouchInput { down(center); moveTo(androidx.compose.ui.geometry.Offset(width - 1f, center.y), 100) }
        assertEquals(1f, stored); assertEquals(0, writes)
        compose.onNodeWithTag("font-size-label").assertTextEquals("150%")
        slider.performTouchInput { up() }
        compose.runOnIdle { assertEquals(1.5f, stored); assertEquals(1, writes) }
        for (percent in 85..150 step 5) {
            slider.performSemanticsAction(SemanticsActions.SetProgress) { it(percent / 100f) }
            compose.onNodeWithTag("font-size-label").assertTextEquals("$percent%")
            assertEquals(percent / 100f, stored, .001f)
        }
        compose.onNodeWithText("应用字体大小").assertDoesNotExist()
    }
    @Test fun referenceLayout() = render(1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi") fun narrowLargeFontLayout() = render(1.5f)

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
    fun longDeviceNamesFitNarrowRowsAndPairingContent() {
        val name = "办公室-Windows-Workstation-".repeat(5) + " · 86ab42dc"
        val pairingName = "研发测试电脑-".repeat(12)
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 1.5f)) {
                MaterialTheme {
                    Column(Modifier.width(280.dp)) {
                        OriginalRow(name, "已建立 TCP 会话", trailing = { Text("断开连接") }, singleLineTitle = true)
                        PairingTargetText(mapOf("name" to pairingName, "address" to "192.168.1.105"))
                    }
                }
            }
        }
        for (label in listOf(name, pairingName)) {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            assertEquals(1, layouts.single().lineCount)
            assertTrue(layouts.single().isLineEllipsized(0))
        }
        compose.onNodeWithText("断开连接").assertIsDisplayed()
        compose.onNodeWithText("已建立 TCP 会话").assertIsDisplayed()
        compose.onNodeWithText("192.168.1.105").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun desktopToolsFitNarrowPortrait() = checkDesktopActionLayout(fullscreen = false, fontScales = listOf(1f, 1.5f))

    @Test
    @Config(qualifiers = "zh-rCN-w640dp-h320dp-mdpi")
    fun desktopToolsFitCompactLandscape() = checkDesktopActionLayout(fullscreen = true, fontScales = listOf(1.5f))

    @Test fun backButtonShowsArrowAndNavigates() {
        var pressed = false
        compose.setContent { MaterialTheme { HingeBackButton { pressed = true } } }
        compose.onNodeWithContentDescription("返回", useUnmergedTree = true).assertTextEquals("\uE5C4")
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle { assertTrue(pressed) }
    }

    @Test fun bidirectionalTransfersKeepTheirRowsWhileProgressAlternates() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get()
        val model = HingeModel(activity, NativeApi())
        val incoming = mapOf("transferId" to "a", "name" to "incoming.zip", "totalBytes" to 1000L)
        val outgoing = mapOf("taskId" to "b", "name" to "outgoing.zip", "totalBytes" to 1000L)
        fun positions() = listOf("outgoing.zip", "incoming.zip").map { name ->
            compose.onNodeWithText(name, useUnmergedTree = true).assertIsDisplayed()
                .getUnclippedBoundsInRoot().top
        }
        try {
            compose.runOnIdle {
                model.recordTransfer(incoming + ("event" to "file_transfer_started"))
                model.recordTransfer(outgoing + mapOf("event" to "transfer_progress", "bytesTransferred" to 10L))
            }
            compose.setContent { MaterialTheme { OriginalHistory(model) {} } }
            val initial = positions()
            assertTrue(initial.first() < initial.last())
            for (step in 1L..5L) {
                compose.runOnIdle {
                    model.recordTransfer(incoming + mapOf("event" to "file_transfer_progress", "bytesTransferred" to step * 100))
                }
                assertEquals(initial, positions())
                compose.runOnIdle {
                    model.recordTransfer(outgoing + mapOf("event" to "transfer_progress", "bytesTransferred" to step * 150))
                }
                assertEquals(initial, positions())
            }
            compose.onNodeWithText("正在接收 · 50%", substring = true).assertIsDisplayed()
            compose.onNodeWithText("正在发送 · 75%", substring = true).assertIsDisplayed()
            compose.runOnIdle {
                model.recordTransfer(incoming + ("event" to "file_received"))
                model.recordTransfer(incoming + ("event" to "file_transfer_progress"))
                assertEquals(listOf("native-b", "lan-a"), model.history.map { it.text("id") })
            }
            compose.onNodeWithText("接收完成", substring = true).assertIsDisplayed()
            compose.onNodeWithText("正在发送 · 75%", substring = true).assertIsDisplayed()
        } finally {
            model.close()
        }
    }

    private fun checkDesktopActionLayout(fullscreen: Boolean, fontScales: List<Float>) {
        var fontScale by mutableFloatStateOf(fontScales.first())
        var selected by mutableStateOf(false)
        var sent: List<Int>? = null
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                MaterialTheme {
                    DesktopToolsPanel(visible = true, active = true, reducedMotion = true, dismiss = {}) { compact ->
                        Column(Modifier.padding(horizontal = if (compact) 12.dp else 16.dp)) {
                            DesktopSessionActions(compact, fullscreen, selected, true, {}, {}, { selected = !selected })
                            Spacer(Modifier.height(8.dp))
                            DesktopSystemShortcuts(compact, !selected) { sent = it }
                        }
                    }
                }
            }
        }
        val actionRows = listOf(
            listOf("退出远控", if (fullscreen) "退出全屏" else "全屏显示", "仅观看"),
            listOf("显示桌面", "所有窗口", "切换窗口"),
            listOf("资源管理器", "任务管理器", "开始菜单"),
        )
        for (scale in fontScales) {
            compose.runOnIdle { fontScale = scale }
            val rows = actionRows.map { labels ->
                labels.map { label ->
                    val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                    val layout = layouts.single()
                    assertFalse("$label at $scale: ${layout.size}, ${layout.layoutInput.constraints}, " +
                        "paragraph ${layout.multiParagraph.width} × ${layout.multiParagraph.height}", layout.hasVisualOverflow)
                    if (scale == 1f) assertEquals("$label wraps at standard size", 1, layout.lineCount)
                    compose.onNodeWithText(label).assertHasClickAction().getUnclippedBoundsInRoot()
                }
            }
            for (row in rows) {
                val first = row.first()
                for (cell in row) {
                    assertEquals(first.top.value, cell.top.value, 1f)
                    assertEquals(first.bottom.value, cell.bottom.value, 1f)
                    assertEquals(first.width.value, cell.width.value, 1f)
                    assertTrue(cell.height >= 48.dp)
                }
                for ((left, right) in row.zipWithNext()) assertTrue(left.right < right.left)
            }
            for ((upper, lower) in rows.zipWithNext()) {
                assertTrue(upper.first().bottom < lower.first().top)
                for ((top, bottom) in upper.zip(lower)) assertEquals(top.left.value, bottom.left.value, 1f)
            }
        }
        compose.onNodeWithText("任务管理器").performClick()
        compose.runOnIdle { assertEquals(listOf(17, 16, 27), sent) }
        compose.onNodeWithText("仅观看").performClick()
        compose.onNodeWithText("任务管理器").assertIsNotEnabled()
    }

    private fun render(scale: Float) {
        var dark by mutableStateOf(false)
        compose.setContent { MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
            Box(Modifier.fillMaxSize().padding(16.dp)) { FontSizeSetting(1f, fontScale = scale) {} }
        } }
        for (night in listOf(false,true)) {
            compose.runOnIdle { dark = night }
            compose.onNodeWithTag("font-size-label").assertTextEquals("100%").assertIsDisplayed()
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithTag("font-size-label").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            assertEquals(16f * scale, results.single().layoutInput.style.fontSize.value, .01f)
            compose.runOnUiThread {
                val root = WindowInspector.getGlobalWindowViews().last { it.width > 0 && it.height > 0 }
                val bitmap = Bitmap.createBitmap(root.width,root.height,Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                java.io.File("build/parity/font-size-$scale-$night.png").apply { parentFile.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
                bitmap.recycle()
            }
        }
    }
}
