package com.hinge.office

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w390dp-h844dp-mdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListMenuGlassTest {
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java)
    @get:Rule val compose = AndroidComposeTestRule(TestRule { test, _ -> test }) { activity.get() }
    @After fun cleanup() { activity.pause().stop().destroy() }

    private fun checkWindow(label: String) {
        val row = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        val bounds = row.boundsInRoot
        val window = (row.root as ViewRootForTest).view
        assertNotSame(compose.activity.window.decorView, window.rootView)
        val node = android.graphics.RenderNode("list-menu").apply { setPosition(0, 0, window.width, window.height) }
        compose.runOnUiThread { window.draw(node.beginRecording()); node.endRecording() }
        val hardware = android.graphics.HardwareRenderer::class.java.getDeclaredMethod(
            "createHardwareBitmap", android.graphics.RenderNode::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        ).invoke(null, node, window.width, window.height) as Bitmap
        val image = hardware.copy(Bitmap.Config.ARGB_8888, false)
        hardware.recycle()
        node.discardDisplayList()
        try {
            var count = 0
            for (y in bounds.top.toInt() until bounds.bottom.toInt()) {
                for (x in bounds.left.toInt() until bounds.right.toInt()) {
                    val pixel = image.getPixel(x, y)
                    if (Color.alpha(pixel) > 200 && Color.green(pixel) > 145) count++
                }
            }
            assertTrue("Menu text clipped in its own window: $count", count > 25)
        } finally { image.recycle() }
    }

    @Test fun popupKeepsVisibleRowsAndReleasesCaptureWithTheFloatingBarOff() {
        activity.setup()
        var visible by mutableStateOf(false)
        var style by mutableIntStateOf(1)
        var taps = 0
        lateinit var host: ListMenuHost
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                host = rememberListMenuHost(
                    mapOf(
                        "useLiquidGlass" to (style != 0),
                        "translucentNavigationGlass" to (style == 1),
                        "floatingCapsuleNavigation" to false,
                    )
                )
                Box(Modifier.fillMaxSize().then(host.capture).background(androidx.compose.ui.graphics.Color(0xFF18365C))) {
                    Box(Modifier.align(androidx.compose.ui.Alignment.TopEnd).size(48.dp)) {
                        ListMenu(host, visible, { visible = false }) {
                            DropdownMenuItem(text = { Text("Rename") }, onClick = { visible = false })
                            DropdownMenuItem(text = { Text("Copy preset") }, onClick = { taps++; visible = false })
                            DropdownMenuItem(text = { Text("Delete") }, onClick = { visible = false })
                        }
                    }
                }
            }
        }
        compose.runOnIdle { assertNull(host.layer) }
        for (mode in listOf(1, 2, 0)) {
            compose.runOnIdle { style = mode; visible = true }
            checkWindow("Copy preset")
            compose.runOnIdle {
                assertEquals(mode != 0, host.layer != null)
                if (mode != 0) assertTrue(host.coordinates?.isAttached == true)
            }
            compose.onNodeWithText("Copy preset").performTouchInput { click() }
            compose.onNodeWithText("Copy preset").assertDoesNotExist()
            compose.runOnIdle {
                assertNull(host.layer)
                assertNull(host.coordinates)
            }
        }
        assertEquals(3, taps)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun presetPopupSamplesItsOwnSheetAndLeavesItOpen() {
        activity.setup()
        var visible by mutableStateOf(false)
        val host = ListMenuHost(true)
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                ModalBottomSheet(
                    onDismissRequest = {}, dragHandle = null,
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                ) {
                    Box(Modifier.fillMaxWidth().fillMaxHeight(.82f).then(host.capture)) {
                        Text("Preset list", Modifier.padding(16.dp))
                        Box(Modifier.align(androidx.compose.ui.Alignment.TopEnd).size(48.dp)) {
                            ListMenu(host, visible, { visible = false }) {
                                DropdownMenuItem(text = { Text("Export preset") }, onClick = { visible = false })
                                DropdownMenuItem(text = { Text("Rename") }, onClick = { visible = false })
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Preset list").assertIsDisplayed()
        compose.runOnIdle { visible = true }
        checkWindow("Preset list")
        checkWindow("Export preset")
        compose.runOnIdle { assertTrue(host.coordinates?.isAttached == true) }
        compose.onNodeWithText("Export preset").performTouchInput { click() }
        compose.onNodeWithText("Export preset").assertDoesNotExist()
        compose.onNodeWithText("Preset list").assertIsDisplayed()
        compose.runOnIdle { assertNull(host.layer) }
    }
}
