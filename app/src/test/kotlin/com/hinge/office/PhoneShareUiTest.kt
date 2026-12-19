package com.hinge.office

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.*
import java.net.InetAddress
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "zh-rCN-w320dp-h840dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneShareUiTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val register = org.junit.rules.TestRule { base, _ -> object : org.junit.runners.model.Statement() {
        override fun evaluate() {
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            org.robolectric.Shadows.shadowOf(context.packageManager).addActivityIfNotPresent(android.content.ComponentName(context, ComponentActivity::class.java))
            base.evaluate()
        }
    } }
    @get:Rule val rules: org.junit.rules.TestRule = org.junit.rules.RuleChain.outerRule(register).around(compose)

    @Test fun nearbyAndOnlineDesktopRequireAnExplicitChoice() {
        val phones = listOf("A","B").map { PhoneTarget("同名手机", it.repeat(64), InetAddress.getLoopbackAddress(), 12345) }
        val computer = mapOf("name" to "工作电脑", "platform" to "windows", "deviceId" to "pc")
        val files = listOf(PhoneItem("山间日落.jpg", 5100000L, "image/jpeg"), PhoneItem("行程.pdf", 128L, "application/pdf"))
        var incoming by mutableStateOf(false)
        val selected = mutableListOf<String>()
        compose.setContent {
            val colors = originalPalette(0xff6750a4L, dark = incoming)
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.2f)) {
                MaterialTheme(colorScheme = colors, typography = hingeTypography(0, colors, 0)) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(if (incoming) "收到分享请求" else "发送到", style = MaterialTheme.typography.headlineSmall)
                            if (!incoming) PhoneTargetsContent(files, phones, listOf(computer), listOf(computer),
                                "", false, { selected.add(it.pin) }, { selected.add(it) }, {}, {})
                            else PhoneConfirmation(PhoneOffer("旅行手机", files), "023 456")
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("工作电脑").assertExists()
        compose.onNodeWithText("设备码 AAAAAAAA").assertIsDisplayed()
        assertTrue(selected.isEmpty())
        capture("choose")
        compose.onNodeWithText("设备码 BBBBBBBB").performClick()
        compose.runOnIdle {
            assertEquals(listOf("B".repeat(64)), selected)
            incoming = true
        }
        compose.onNodeWithText("023 456").assertIsDisplayed()
        compose.onNodeWithText("展开", substring = true).performClick()
        compose.onNodeWithText("行程.pdf").assertIsDisplayed()
        capture("receive")
    }

    @Test fun missingComputerOffersPairingWithoutSendingAnything() {
        var connect = 0
        val item = PhoneItem("项目资料.pdf", 2048L, "application/pdf")
        compose.setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("发送到", style = MaterialTheme.typography.headlineSmall)
                        PhoneTargetsContent(listOf(item), emptyList(), emptyList(), emptyList(),
                            "", false, { error("unexpected phone") }, { error("unexpected computer") },
                            {}, {}, connect = { connect++ })
                    }
                }
            }
        }
        compose.onNodeWithText("项目资料.pdf").assertIsDisplayed()
        compose.onNodeWithText("连接电脑").assertExists()
        capture("empty")
        compose.onNodeWithText("连接电脑").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, connect) }
    }

    @Test fun historyGroupsRemainExpandableAndPendingReceiptsStayProtected() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get()
        val model = HingeModel(activity, NativeApi())
        try {
            compose.runOnIdle {
                listOf("transfer_queued", "transfer_completed", "transfer_unconfirmed").forEachIndexed { i, kind ->
                    model.recordTransfer(mapOf("event" to kind, "name" to "文件$i.jpg", "taskId" to "$i",
                        "deviceName" to "书房电脑", "batchId" to "photos", "saveConfirmed" to (i == 1), "totalBytes" to 2048L))
                }
            }
            compose.setContent { MaterialTheme { OriginalHistory(model) {} } }
            compose.onNodeWithText("发给 书房电脑").assertIsDisplayed()
            compose.onNodeWithText("展开").performClick()
            compose.onNodeWithText("文件2.jpg").assertIsDisplayed()
            compose.onNodeWithText("取消排队").assertExists()
            capture("history")
            compose.onNodeWithContentDescription("清理已结束的记录").performClick()
            compose.onNodeWithText("清理 1 条本机记录", substring = true).assertIsDisplayed()
            compose.onNodeWithText("清理记录").performClick()
            compose.runOnIdle {
                assertEquals(listOf("unconfirmed", "queued"), model.history.map { it.text("status") })
            }
        } finally { model.close() }
    }

    @Test fun noEmptyTargetsOrStalePhoneTrustAndNoUnsafeFileNames() {
        val pc = mapOf("deviceId" to "PC")
        assertEquals(listOf(pc), desktopShareTargets(listOf(pc), listOf(mapOf("deviceId" to "pc"),
            emptyMap(), mapOf("platform" to "Android", "deviceId" to "phone"))))
        assertEquals("分享文件_1", PhoneSources.safeName("..", 0))
        val long = PhoneSources.safeName("测".repeat(300) + ".mp4", 0)
        assertTrue(long.endsWith(".mp4") && long.toByteArray().size <= 240)
    }

    private fun capture(name: String) = compose.runOnUiThread {
        val root = WindowInspector.getGlobalWindowViews().last { it.width > 0 && it.height > 0 }
        val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(image))
            val file = java.io.File("build/parity/phone-$name.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
    }
}
