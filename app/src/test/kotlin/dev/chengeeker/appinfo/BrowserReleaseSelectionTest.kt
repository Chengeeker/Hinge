package dev.chengeeker.appinfo

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
class BrowserReleaseSelectionTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val register = TestRule { base, _ -> object : Statement() {
        override fun evaluate() {
            val app = ApplicationProvider.getApplicationContext<Context>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
            base.evaluate()
        }
    } }
    @get:Rule val rules: TestRule = RuleChain.outerRule(register).around(compose)

    @Test fun downloadUsesHostActivityForTheAndroidPackage() {
        val apk = "Hinge-3.14.1-Android-arm64.apk"
        checkLaunch(apk, "下载更新", "download/v3.14.1/$apk")
    }

    @Test fun missingApkOpensTheReleasePageFromTheSameActivity() {
        checkLaunch(null, "查看发行页", "tag/v3.14.1")
    }

    private fun checkLaunch(apk: String?, button: String, path: String) {
        val host = compose.activity
        val config = Configuration(host.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val localized = object : ContextWrapper(host.createConfigurationContext(config)) {
            override fun startActivity(intent: Intent) {
                error("The resource context cannot open the browser")
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides localized) {
                MaterialTheme {
                    UpdateDialog(releaseFeed, "3.14.0", 273L, {}, host,
                        load = { Candidate("v3.14.1", "3.14.1", true, 274L, apk) },
                        close = {})
                }
            }
        }
        compose.onNodeWithText(button).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("无法打开浏览器").assertDoesNotExist()
        val intent = checkNotNull(shadowOf(host).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals("https://github.com/Chengeeker/Hinge/releases/$path", intent.dataString)
        assertEquals("https:", intent.selector?.dataString)
    }
}
