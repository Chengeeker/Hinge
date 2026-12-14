package com.hinge.standby

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.chengeeker.lucent.LucentStyle
import dev.chengeeker.lucent.LucentTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h640dp")
class GuideTest {
    @get:Rule val compose = createComposeRule()

    @Test fun compatibleVersionShowsProcessRestartAndScopeWithoutClaimingActivation() {
        var settings = 0
        var launch = 0
        compose.setContent {
            LucentTheme(LucentStyle(mode = "dark", font = 1.5f)) {
                StandbyGuide(HostStatus(Compatibility.READY, "3.1.5+233"), { settings++ }, { launch++ })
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
        compose.setContent {
            LucentTheme {
                StandbyGuide(HostStatus(Compatibility.UNSUPPORTED, "3.2.0+234"),
                    { error("unexpected settings") }, { error("unexpected launch") })
            }
        }
        compose.onNodeWithText("暂不支持 Hinge 3.2.0+234").assertIsDisplayed()
        compose.onNodeWithText("打开 Hinge").assertDoesNotExist()
        compose.onNodeWithText("打开 Hinge 应用信息", substring = true).assertHasNoClickAction()
        compose.onNodeWithText("诊断首行没有标记").performScrollTo().assertIsDisplayed()
    }
}
