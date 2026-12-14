package com.hinge.standby

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.chengeeker.lucent.LucentGlass
import dev.chengeeker.lucent.LucentStyle
import dev.chengeeker.lucent.LucentTheme
import org.junit.Assert.assertEquals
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

    @Test fun compatibleVersionShowsProcessRestartAndScopeWithoutClaimingActivation() {
        val glass = GlassStore(RuntimeEnvironment.getApplication())
        var settings = 0
        var launch = 0
        compose.setContent {
            LucentTheme(LucentStyle(mode = "dark", font = 1.5f)) {
                StandbyGuide(HostStatus(Compatibility.READY, "3.1.6+234"), glass, { settings++ }, { launch++ })
            }
        }
        compose.onNodeWithText("只需重启 Hinge 进程").assertIsDisplayed()
        compose.onNodeWithText("无需软重启", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("com.hinge.office", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("打开 Hinge 应用信息", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("hinge_standby v1", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("打开 Hinge").performScrollTo().performClick()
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
                StandbyGuide(HostStatus(Compatibility.UNSUPPORTED, "3.2.0+235"), glass,
                    { error("unexpected settings") }, { error("unexpected launch") })
            }
        }
        compose.onNodeWithText("暂不支持 Hinge 3.2.0+235").assertIsDisplayed()
        compose.onNodeWithText("打开 Hinge").assertDoesNotExist()
        compose.onNodeWithText("打开 Hinge 应用信息", substring = true).assertHasNoClickAction()
        compose.onNodeWithText("诊断首行没有标记").performScrollTo().assertIsDisplayed()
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
        val input = compose.onNodeWithTag("glass-input")
        input.performTextReplacement("2.25")
        compose.onNodeWithText("确定").assertIsNotEnabled()
        input.performTextReplacement("2.5")
        compose.onNodeWithText("确定").performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        entry().assertTextContains("自定义")
        assertEquals(LucentGlass(blur = 2.5f), GlassStore(app).style().activeGlass)
    }
}
