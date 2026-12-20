package com.hinge.office

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import java.nio.charset.CharacterCodingException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class PhoneShareTextFileTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlySmallTxtFilesCanBeCopiedAndTheBoundIsCheckedAgainAtClick() {
        assertEquals(0, phoneTextSize(folder.newFile("empty.txt")))
        assertEquals(0, phoneTextSize(folder.newFile("file.pdf").apply { writeText("text") }))
        val file = folder.newFile("notes.TXT")
        val text = "汉".repeat(10922) + "\r\n"
        file.writeText(text)
        val size = phoneTextSize(file)
        assertEquals(32 * 1024, size)
        assertEquals(text, readPhoneText(file, size))
        file.appendText("x")
        assertEquals(0, phoneTextSize(file))
        assertThrows(IllegalArgumentException::class.java) { readPhoneText(file, size) }
        assertThrows(IllegalArgumentException::class.java) { readPhoneText(file, size + 1) }
        file.writeText("x")
        assertThrows(IllegalArgumentException::class.java) { readPhoneText(file, size) }
    }

    @Test fun malformedUtf8AndBinaryFilesAreNotSilentlyConvertedToText() {
        val file = folder.newFile("notes.txt")
        file.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
        assertThrows(CharacterCodingException::class.java) { readPhoneText(file, 2) }
        file.writeBytes(byteArrayOf(0, 42))
        assertThrows(IllegalArgumentException::class.java) { readPhoneText(file, 2) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "zh-rCN-w320dp-h840dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneShareTextUiTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val register = org.junit.rules.TestRule { base, _ -> object : org.junit.runners.model.Statement() {
        override fun evaluate() {
            val context = ApplicationProvider.getApplicationContext<Context>()
            org.robolectric.Shadows.shadowOf(context.packageManager).addActivityIfNotPresent(
                android.content.ComponentName(context, ComponentActivity::class.java))
            base.evaluate()
        }
    } }
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val rules: org.junit.rules.TestRule = org.junit.rules.RuleChain.outerRule(register).around(compose)

    @Test fun composeClearCancelAndSendPreserveTheOriginalTextOnlyOnConfirmation() {
        val busy = mutableStateOf(false)
        val sent = mutableListOf<String>()
        val text = "  保留原来的格式\n下一行  "
        compose.setContent { MaterialTheme { PhoneTextComposer(busy.value) { sent += it } } }
        compose.onNodeWithText("发送文字").performClick()
        compose.onNodeWithText("发送").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement(" \n ")
        compose.onNodeWithText("发送").assertIsNotEnabled()
        compose.onNodeWithContentDescription("清空文字").performClick()
        compose.onNodeWithContentDescription("清空文字").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextReplacement(text)
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("发送文字").performClick()
        compose.onNodeWithText("发送").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement(text)
        compose.runOnIdle { busy.value = true }
        compose.onNodeWithText("发送").assertIsNotEnabled()
        compose.runOnIdle { busy.value = false }
        compose.onNodeWithText("发送").assertIsEnabled().performClick()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(text), sent) }
    }

    @Test fun showingAReceivedFileDoesNotWriteToTheClipboardUntilClicked() {
        val file = folder.newFile("分享文本 (1).txt")
        val text = "中文 🐱\n  下一行 "
        file.writeText(text)
        val clipboard = checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        compose.runOnUiThread { clipboard.setPrimaryClip(ClipData.newPlainText("Test", "old")) }
        compose.setContent { MaterialTheme { PhoneCopyTextButton(file) } }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("复制文字").fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { assertEquals("old", clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
        compose.onNodeWithText("复制文字").performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("复制文字").fetchSemanticsNodes().isNotEmpty() &&
                compose.runOnUiThread { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == text }
        }
    }
}
