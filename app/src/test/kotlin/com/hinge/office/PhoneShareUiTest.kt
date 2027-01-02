package com.hinge.office

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.*
import java.net.InetAddress
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
                        val scope = rememberCoroutineScope()
                        val edit = remember { PhoneShare(compose.activity.applicationContext, scope) }
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(if (incoming) "收到分享请求" else "发送到", style = MaterialTheme.typography.headlineSmall)
                            if (!incoming) PhoneTargetsContent(files, phones, listOf(computer), listOf(computer),
                                "", false, { selected.add(it.pin) }, { selected.add(it) }, {}, {},
                                edit = edit, connect = { error("unexpected pairing") })
                            else PhoneConfirmation(PhoneOffer("旅行手机", files), "023 456")
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("工作电脑").assertExists()
        compose.onNodeWithText("继续添加").assertIsDisplayed()
        compose.onNodeWithText("连接电脑").assertIsDisplayed()
        compose.onNodeWithText("设备码 AAAAAAAA").assertIsDisplayed()
        assertTrue(selected.isEmpty())
        capture("choose")
        compose.onNodeWithText("设备码 BBBBBBBB").performClick()
        compose.runOnIdle {
            assertEquals(listOf("B".repeat(64)), selected)
            incoming = true
        }
        compose.onNodeWithText("023 456").assertDoesNotExist()
        compose.onNodeWithText("核对数字（可选）").performClick()
        compose.onNodeWithText("023 456").assertIsDisplayed()
        compose.onNodeWithText("展开", substring = true).performClick()
        compose.onNodeWithText("行程.pdf").assertIsDisplayed()
        capture("receive")
    }

    @Test fun enablingAutoReceiveAlwaysShowsTheNumbersWithoutMakingAnyoneTypeThem() {
        compose.setContent {
            MaterialTheme {
                Column {
                    PhoneConfirmation(PhoneOffer("家里的手机", listOf(PhoneItem("清单.pdf", 120L, "application/pdf"))),
                        "103 458", listOf("Download/Hinge"), trusting = true)
                }
            }
        }
        compose.onNodeWithText("103 458").assertIsDisplayed()
        compose.onNodeWithText("保存到 Download/Hinge").assertIsDisplayed()
        compose.onNodeWithText("核对数字（可选）").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test fun localPairingIsOffByDefaultAndTurningItOffIsExplicit() {
        var current by mutableStateOf("")
        val changes = mutableListOf<String>()
        compose.setContent {
            MaterialTheme { LocalPairingDialog(current, {}) { changes.add(it); current = it } }
        }
        compose.onNodeWithText("开启").assertIsNotEnabled()
        compose.onNodeWithText("关闭配对码").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("12345")
        compose.onNodeWithText("开启").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("6")
        compose.onNodeWithText("开启").performClick()
        compose.onNodeWithText("更改").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNodeWithText("更改").assertIsNotEnabled()
        compose.onNodeWithText("关闭配对码").performClick()
        compose.runOnIdle { assertEquals(listOf("123456", ""), changes) }
    }

    @Test fun phonePreferencesAndConnectionChoicesUseStableIdsAndPreserveIndependentPermissions() {
        val recent = listOf(PhoneShortcut("a", "同名"), PhoneShortcut("b", "同名"))
        val grants = listOf(TrustedPhone("b", "旧名"), TrustedPhone("c", "同名"))
        assertEquals(listOf(SharedPhone("a", "同名", true, false), SharedPhone("b", "同名", true, true),
            SharedPhone("c", "同名", false, true)), sharedPhones(recent, grants))
        assertTrue(sharedPhones(emptyList(), grants).first().autoReceive)
        assertTrue(sharedPhones(recent, emptyList()).last().shortcut)
        fun row(id: String) = mapOf("deviceId" to id, "name" to "同名电脑")
        val choices = connectionChoices(listOf(row("a")), listOf(row("C"), row("A"), row("b")),
            listOf(row("d"), row("B")))
        assertEquals(listOf("a", "b", "C", "d"), choices.map { it.text("deviceId") })
    }

    @Test fun discoveredComputersReuseTheTrustedTargetAndKeepQueuingSeparate() {
        val saved = mapOf("name" to "电脑", "deviceId" to "Desk-A", "platform" to "windows")
        val stranger = saved + mapOf("name" to "陌生电脑", "deviceId" to "desk-b")
        val live = saved + mapOf("deviceId" to "desk-a", "pairingRequired" to true)
        val actions = mutableListOf<String>()
        var nearby by mutableStateOf(listOf(live, stranger))
        var ready by mutableStateOf<List<ShareRow>>(emptyList())
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    PhoneTargetsContent(listOf(PhoneItem("报告.pdf", 2048L, "application/pdf")),
                        emptyList(), ready, listOf(saved), "", false, {}, { actions += "send:$it" }, {}, {},
                        nearby = nearby, sendNearby = { actions += "connect:" + it.text("deviceId") })
                }
            }
        }
        compose.onNodeWithText("陌生电脑").assertDoesNotExist()
        compose.onNodeWithText("输入配对码并发送").assertIsDisplayed()
        compose.onNodeWithText("电脑").performClick()
        compose.onNodeWithText("排队").performClick()
        compose.runOnIdle {
            assertEquals(listOf("connect:desk-a", "send:Desk-A"), actions)
            nearby = listOf(saved, stranger)
        }
        compose.onNodeWithText("已发现 · 连接并发送").assertIsDisplayed()
        compose.runOnIdle { ready = listOf(saved) }
        compose.onNodeWithText("已连接 · 直接发送").assertIsDisplayed()
        compose.onNodeWithText("排队").assertDoesNotExist()
        compose.runOnIdle { ready = emptyList(); nearby = listOf(stranger) }
        compose.onNodeWithText("离线 · 等上线后发送").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, actions.size) }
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
                        val scope = rememberCoroutineScope()
                        val edit = remember { PhoneShare(compose.activity.applicationContext, scope) }
                        PhoneTargetsContent(listOf(item), emptyList(), emptyList(), emptyList(),
                            "", false, { error("unexpected phone") }, { error("unexpected computer") },
                            {}, {}, edit = edit, connect = { connect++ })
                    }
                }
            }
        }
        compose.onNodeWithText("项目资料.pdf").assertIsDisplayed()
        compose.onNodeWithText("连接电脑").assertExists()
        compose.onNodeWithText("连接 Wi-Fi 或热点").assertDoesNotExist()
        capture("empty")
        compose.onNodeWithText("找不到目标手机？").performClick()
        compose.onNodeWithText("连接 Wi-Fi 或热点").assertExists()
        compose.runOnIdle { assertEquals(0, connect) }
        compose.onNodeWithText("连接电脑").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, connect) }
    }

    @Test fun singleReceivedFileUsesEqualPillsAndAppendsNewArrivalInPlace() {
        val model = HingeModel(org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        try {
            compose.runOnIdle {
                model.foreground = true
                model.recordTransfer(mapOf("event" to "file_received", "transferId" to "single-1",
                    "deviceId" to "pc", "deviceName" to "书房电脑",
                    "name" to "报告.pdf", "totalBytes" to 2048L,
                    "localFilePath" to "/storage/emulated/0/Download/Hinge/文档/报告.pdf"))
            }
            compose.setContent {
                MaterialTheme {
                    if (model.receivedFiles.isNotEmpty()) ReceivedFileDialog(model, model.receivedFiles) {}
                }
            }
            compose.onNodeWithText("文件接收完成").assertIsDisplayed()
            compose.onNodeWithText("查看位置").assertDoesNotExist()
            compose.onNodeWithText("Download/Hinge/文档").assertIsDisplayed()
            val closeBounds = compose.onNodeWithText("关闭").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val openBounds = compose.onNodeWithText("打开").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("关闭 and 打开 should share the same row", closeBounds.top, openBounds.top, 2f)
            assertEquals("关闭 and 打开 should have equal width", closeBounds.width, openBounds.width, 4f)
            compose.runOnIdle {
                model.recordTransfer(mapOf("event" to "file_received", "transferId" to "single-2",
                    "deviceId" to "pc", "deviceName" to "书房电脑",
                    "name" to "图片.png", "totalBytes" to 4096L,
                    "localFilePath" to "/storage/emulated/0/Download/Hinge/图片/图片.png"))
            }
            compose.onNodeWithText("已保存 2 个文件").assertIsDisplayed()
            compose.onNodeWithText("报告.pdf").assertIsDisplayed()
            compose.onNodeWithText("图片.png").assertIsDisplayed()
            compose.onNodeWithText("传输记录").assertIsDisplayed()
            compose.onNodeWithText("完成").performClick()
            compose.runOnIdle { assertTrue(model.receivedFiles.isEmpty()) }
        } finally { model.close() }
    }

    @Test fun foregroundReceiptsUseOneScrollableListWithOneDismissAction() {
        val model = HingeModel(org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        try {
            compose.runOnIdle {
                model.foreground = true
                repeat(12) { index ->
                    model.recordTransfer(mapOf("event" to "file_received", "transferId" to "$index",
                        "batchId" to "reports", "deviceId" to "pc", "deviceName" to "书房电脑",
                        "name" to "文件$index.txt", "totalBytes" to 1024L,
                        "localFilePath" to "/Download/Hinge/文件$index.txt"))
                }
            }
            compose.setContent {
                MaterialTheme {
                    if (model.receivedFiles.isNotEmpty()) ReceivedFileDialog(model, model.receivedFiles) {
                        error("Dismiss must not navigate")
                    }
                }
            }
            compose.onNodeWithText("已保存 12 个文件").assertIsDisplayed()
            compose.onNodeWithText("文件0.txt").assertIsDisplayed()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(11)
            compose.onNodeWithText("文件11.txt").assertIsDisplayed()
            compose.onNodeWithText("完成").performClick()
            compose.runOnIdle {
                assertTrue(model.receivedFiles.isEmpty())
                assertEquals(12, model.history.size)
            }
        } finally { model.close() }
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
            compose.onNodeWithText("文件0.jpg 等 3 个文件").assertIsDisplayed()
            compose.onNodeWithText("${formatBytes(6144L)} · ", substring = true).assertIsDisplayed()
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

    @Test fun vendorConfirmationExplainsTheFirstNameOnlyForABatch() {
        val offer = PhoneOffer("附近手机", listOf(PhoneItem("行程.pdf", 300L, "application/pdf")))
        var count by mutableIntStateOf(2)
        compose.setContent { MaterialTheme { Column { AllianceConfirmation(offer, count) } } }
        compose.onNodeWithText("行程.pdf").assertIsDisplayed()
        compose.onNodeWithText("共 2 个文件 · 300 B").assertIsDisplayed()
        compose.onNodeWithText("仅显示第一个文件名，点「接收」将收下全部 2 个文件。").assertIsDisplayed()
        compose.runOnIdle { count = 1 }
        compose.onNodeWithText("共 1 个文件 · 300 B").assertIsDisplayed()
        compose.onNodeWithText("第一个文件名", substring = true).assertDoesNotExist()
    }

    @Test fun vendorProgressSeparatesDownloadFromEntryChecksAndSaving() {
        val first = PhoneItem("行程.pdf", 300L, "application/pdf")
        val second = PhoneItem("照片.jpg", 100L, "image/jpeg")
        var step by mutableIntStateOf(0)
        compose.setContent {
            MaterialTheme {
                Column {
                    when (step) {
                        0 -> AllianceReceiveProgress(first, 2, null, 0, 0L, 0)
                        1 -> AllianceReceiveProgress(first, 2, second, 1, 50L, 0)
                        2 -> AllianceReceiveProgress(first, 2, first.copy(size = 200L), 0, 200L, 1)
                        else -> AllianceReceiveProgress(first, 1, first, 0, 150L, 0)
                    }
                }
            }
        }
        compose.onNodeWithText("正在接收压缩包").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo.Indeterminate)).assertExists()
        compose.onNodeWithText("%", substring = true).assertDoesNotExist()
        compose.runOnIdle { step = 1 }
        compose.onNodeWithText("正在校验第 2 / 2 项 · 本项 50%").assertIsDisplayed()
        compose.runOnIdle { step = 2 }
        compose.onNodeWithText("已保存 1 / 2 个文件").assertIsDisplayed()
        compose.onNodeWithText("本项", substring = true).assertDoesNotExist()
        compose.runOnIdle { step = 3 }
        compose.onNodeWithText("第 1 / 1 项 · 共 50%").assertIsDisplayed()
    }

    @Test fun originalVendorLinksAlwaysNeedTheirOwnUnlockedForegroundChoice() {
        val model = HingeModel(org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        val phone = model.phone
        val context = model.activity.applicationContext
        val lock = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.KeyguardManager::class.java)!!)
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        fun awaitState(check: () -> Boolean) {
            val end = System.nanoTime() + 5_000_000_000L
            while (!check() && System.nanoTime() < end) {
                main.idle()
                Thread.sleep(5)
            }
            assertTrue("stage=${phone.stage}", check())
        }
        // Exercise the real suspend boundary without a radio or a physical group.
        fun invite(): java.util.concurrent.CompletableFuture<Boolean> {
            compose.runOnIdle {
                phone.close()
                phone.receive()
            }
            return java.util.concurrent.CompletableFuture.supplyAsync {
                kotlinx.coroutines.runBlocking {
                    phone.requestLinkConsent(coroutineContext[kotlinx.coroutines.Job]!!)
                }
            }
        }
        try {
            compose.runOnIdle {
                model.foreground = true
                model.initialized = true
                phone.preferences.enableDirect(true)
                phone.preferences.enableAlliance(false)
            }
            val disabled = invite()
            awaitState { disabled.isDone }
            assertFalse(disabled.get())
            compose.runOnIdle { phone.preferences.enableAlliance(true) }
            val denied = invite()
            awaitState { phone.stage == PhoneStage.ConfirmLink }
            assertFalse(denied.isDone)
            compose.setContent {
                MaterialTheme {
                    if (phone.stage == PhoneStage.ConfirmLink) PhoneShareSheet(model) {}
                }
            }
            compose.onNodeWithText("允许本次直连？").assertIsDisplayed()
            compose.onNodeWithText("附近的人可能看到", substring = true).assertExists()
            compose.onNodeWithText("接收").assertDoesNotExist()
            compose.onNodeWithText("仅本次连接").assertIsDisplayed()
            compose.onNodeWithText("拒绝").assertIsDisplayed()
            capture("vendor-link")
            compose.runOnIdle {
                phone.decide(true, remember = true)
                model.foreground = false
                phone.decideLink(true)
                model.foreground = true
                lock.setIsDeviceLocked(true)
                phone.decideLink(true)
                lock.setIsDeviceLocked(false)
            }
            assertFalse(denied.isDone)
            compose.onNodeWithText("拒绝").performClick()
            awaitState { denied.isDone }
            assertFalse(denied.get())

            val late = invite()
            awaitState { phone.stage == PhoneStage.ConfirmLink }
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(31))
            compose.runOnIdle { phone.decideLink(true); phone.decideLink(false) }
            awaitState { late.isDone }
            assertFalse(late.get())

            val accepted = invite()
            awaitState { phone.stage == PhoneStage.ConfirmLink }
            compose.onNodeWithText("仅本次连接").performClick()
            awaitState { accepted.isDone }
            assertTrue(accepted.get())
            assertTrue(phone.received.isEmpty())

            val fresh = invite()
            awaitState { phone.stage == PhoneStage.ConfirmLink }
            assertFalse(fresh.isDone)
            compose.runOnIdle { phone.close() }
            awaitState { fresh.isDone }
            assertFalse(fresh.get())
        } finally {
            lock.setIsDeviceLocked(false)
            compose.runOnIdle { phone.close(); phone.preferences.enableAlliance(false); model.close() }
        }
    }

    @Test fun stoppedVendorConnectionOffersSystemSharingOrReselectionWithoutLosingTheSelection() {
        val model = HingeModel(org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        val phone = model.phone
        try {
            compose.runOnIdle {
                model.initialized = true
                model.foreground = true
                phone.preferences.enableDirect(true)
                phone.preferences.enableAlliance(true)
                phone.prepare(emptyList(), "分享测试内容", external = false)
            }
            val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            val end = System.nanoTime() + 5_000_000_000L
            while (phone.stage == PhoneStage.Preparing && System.nanoTime() < end) {
                main.idle()
                Thread.sleep(5)
            }
            val selected = compose.runOnIdle {
                assertEquals(PhoneStage.Choose, phone.stage)
                assertTrue(phone.canSystemShare)
                phone.prepareRadioTransfer(RadioKind.Alliance, "测试手机")
                assertFalse(phone.canSystemShare)
                phone.files.single()
            }
            compose.setContent {
                MaterialTheme {
                    // Only compose the two stages under test. Reselection must not start a discovery scan here.
                    if (phone.stage == PhoneStage.Connecting || phone.stage == PhoneStage.Failed)
                        PhoneShareSheet(model) {}
                }
            }
            compose.onNodeWithText("正在连接").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("用系统分享").assertDoesNotExist()
            compose.onNodeWithText("停止传输").performClick()
            compose.onNodeWithText("分享未完成").assertIsDisplayed()
            compose.onNodeWithText("用系统分享").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("重选设备").assertIsDisplayed().assertIsEnabled()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.runOnIdle {
                assertTrue(phone.canReselect)
                assertTrue(phone.canSystemShare)
                assertFalse(phone.partial)
                assertSame(selected, phone.files.single())
            }
            capture("vendor-options")
            compose.onNodeWithText("重选设备").performClick()
            compose.runOnIdle {
                assertEquals(PhoneStage.Choose, phone.stage)
                assertTrue(phone.canSystemShare)
                assertSame(selected, phone.files.single())
                assertEquals("分享测试内容", PhoneSources.originalText(phone.files.single()))
                assertTrue(phone.received.isEmpty())
            }
        } finally {
            compose.runOnIdle { phone.close(); phone.preferences.enableAlliance(false); model.close() }
        }
    }

    @Test fun sendsOnlyToTheExplicitDesktopEvenIfItsConnectionDropsAndPreservesStoppedSelection() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get()
        val api = NativeApi()
        val model = HingeModel(activity, api)
        val calls = mutableListOf<NativeCall>()
        api.register("hinge/platform") { call, result ->
            calls += call
            result.success(mapOf("accepted" to true, "taskId" to "1"))
        }
        val first = mapOf("name" to "同名电脑", "deviceId" to "11111111-pc", "state" to "connected")
        val second = first + ("deviceId" to "22222222-pc")
        val phone = model.phone
        fun awaitStage(expected: PhoneStage) {
            val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            val deadline = System.nanoTime() + 5_000_000_000L
            // This job runs on HingeModel's real IO dispatcher and posts to the paused Android
            // main looper. Advancing Compose frames alone does not run that continuation.
            while (System.nanoTime() < deadline) {
                looper.idle()
                if (phone.stage == expected || phone.stage == PhoneStage.Failed) break
                Thread.sleep(5)
            }
            assertEquals("stage=${phone.stage}, notice=${phone.notice}, message=${model.message}", expected, phone.stage)
        }
        try {
            compose.runOnIdle {
                model.initialized = true
                model.recentDevices = listOf(first, second)
                model.connections = mapOf("a" to first, "b" to second)
                phone.prepare(emptyList(), "测试内容", external = false)
            }
            awaitStage(PhoneStage.Choose)
            compose.runOnIdle {
                assertTrue(calls.isEmpty())
                phone.desktop("unknown")
                assertEquals(PhoneStage.Choose, phone.stage)
                phone.desktop("22222222-pc")
                phone.stopDesktop()
            }
            awaitStage(PhoneStage.Failed)
            compose.runOnIdle {
                assertTrue(calls.isEmpty())
                assertTrue(phone.canReselect)
                assertEquals(1, phone.files.size)
                phone.reselect()
                phone.desktop("22222222-pc")
                model.connections = mapOf("a" to first)
            }
            awaitStage(PhoneStage.Done)
            compose.runOnIdle {
                val request = calls.single()
                assertEquals("nativeEnqueueFile", request.method)
                assertEquals("22222222-pc", request.argument<String>("targetDeviceId"))
                assertEquals("同名电脑 · 22222222", request.argument<String>("deviceName"))
                val queued = java.io.File(requireNotNull(request.argument<String>("path")))
                phone.close()
                assertEquals("测试内容", queued.readText())
                queued.delete()
            }
        } finally { model.close() }
    }

    @Test fun batchCancellationUsesTheVisibleWaitingItemsAndRechecksTheirState() {
        val model = HingeModel(org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        val cancelled = mutableListOf<String>()
        model.api.register("hinge/platform") { call, result ->
            assertEquals("cancelQueuedTransfers", call.method)
            cancelled.addAll(call.argument<List<String>>("taskIds").orEmpty())
            result.success(cancelled.size)
        }
        try {
            compose.runOnIdle {
                model.history = listOf("queued", "queued", "awaitingPickup", "transferring", "completed").mapIndexed { i, state ->
                    mapOf("id" to "native-$i", "status" to state, "direction" to "send",
                        "batchId" to "my-group", "deviceId" to "desktop", "deviceName" to "电脑")
                }
            }
            compose.setContent { MaterialTheme { OriginalHistory(model) {} } }
            compose.onNodeWithText("取消本批 2 项排队").performClick()
            compose.onNodeWithText("继续排队").performClick()
            compose.runOnIdle { assertTrue(cancelled.isEmpty()) }
            compose.onNodeWithText("取消本批 2 项排队").performClick()
            compose.runOnIdle { model.history = model.history.map {
                if (it.text("id") == "native-0") it + ("status" to "transferring") else it
            } }
            compose.onNodeWithText("确认取消").performClick()
            compose.runOnIdle { assertEquals(listOf("1"), cancelled) }
        } finally { model.close() }
    }

    @Test fun narrowHomeKeepsBothActionsReadableWithoutShrinkingSystemText() {
        val model = HingeModel(org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        var scale by mutableFloatStateOf(1f)
        try {
            compose.setContent {
                val colors = originalPalette(0xff6750a4L, dark = false)
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    MaterialTheme(colorScheme = colors, typography = hingeTypography(0, colors, 0)) {
                        Surface(Modifier.fillMaxSize()) {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) { PhoneActions(model) {} }
                        }
                    }
                }
            }
            for (size in listOf(1f, 1.5f, 2f)) {
                compose.runOnIdle { scale = size }
                val positions = listOf("发送文件", "接收附近文件").map { label ->
                    val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                    val layouts = mutableListOf<TextLayoutResult>()
                    node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                    val text = layouts.single()
                    val detail = "$label at $size, ${text.size} within ${text.layoutInput.constraints}, " +
                        "paragraph ${text.multiParagraph.width} × ${text.multiParagraph.height}"
                    assertEquals(detail, 1, text.lineCount)
                    assertFalse(detail, text.hasVisualOverflow)
                    assertEquals(detail, size, text.layoutInput.density.fontScale, .01f)
                    node.fetchSemanticsNode().boundsInRoot
                }
                if (size == 1f) assertEquals(positions[0].top, positions[1].top, 1f)
                if (size == 1.5f) capture("large")
                if (size == 2f) assertTrue(positions[1].top >= positions[0].bottom)
            }
        } finally { model.close() }
    }

    @Test fun homeShowsBothComputersWithoutAssigningADefaultRecipient() {
        val model = HingeModel(org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        model.api.register("hinge/platform") { _, result ->
            result.success(mapOf("totalBytes" to 137438953472L, "usedBytes" to 51539607552L, "freeBytes" to 85899345920L))
        }
        try {
            compose.runOnIdle {
                model.identity = mapOf("deviceId" to "test-phone", "name" to "旅行手机")
                model.connections = listOf("11111111", "22222222").associateWith {
                    mapOf("name" to "同名电脑", "deviceId" to it, "platform" to "windows",
                        "state" to "connected", "address" to if (it.startsWith("1")) "192.168.1.10" else "192.168.1.11")
                }
            }
            compose.setContent {
                val colors = originalPalette(0xff6750a4L, dark = false)
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.2f)) {
                    MaterialTheme(colorScheme = colors, typography = hingeTypography(0, colors, 0)) {
                        Surface(Modifier.fillMaxSize()) { OriginalHome(model) {} }
                    }
                }
            }
            compose.onNodeWithText("发送文件").assertIsDisplayed()
            compose.onNodeWithText("接收附近文件").assertIsDisplayed()
            compose.onNodeWithText("ID 11111111", substring = true).assertIsDisplayed()
            compose.onNodeWithText("ID 22222222", substring = true).assertIsDisplayed()
            compose.onAllNodesWithText("同名电脑").assertCountEquals(2)
            compose.onNodeWithText("当前设备").assertDoesNotExist()
            capture("home")
        } finally { model.close() }
    }

    @Test fun longComputerListsCollapseWithoutHidingPhonesOrChangingTargetIds() {
        val recent = (1..8).map { mapOf("name" to "电脑$it", "deviceId" to "pc$it") }
        val chosen = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PhoneTargetsContent(listOf(PhoneItem("项目资料.pdf", 2048L, "application/pdf")),
                        listOf(PhoneTarget("手机", "A".repeat(64), InetAddress.getLoopbackAddress(), 12345)),
                        emptyList(), recent, "", true, {}, { chosen.add(it) }, {}, {})
                }
            }
        }
        compose.onNodeWithText("设备码 AAAAAAAA").assertIsDisplayed()
        compose.onNodeWithText("电脑8").assertDoesNotExist()
        compose.onNodeWithText("另有 5 台电脑").performClick()
        compose.onNodeWithText("电脑8").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("pc8"), chosen) }
    }

    @Test fun noEmptyTargetsOrStalePhoneTrustAndNoUnsafeFileNames() {
        val pc = mapOf("deviceId" to "PC")
        assertEquals(listOf(pc), desktopShareTargets(listOf(pc), listOf(mapOf("deviceId" to "pc"),
            emptyMap(), mapOf("platform" to "Android", "deviceId" to "phone"))))
        assertEquals("分享文件_1", PhoneSources.safeName("..", 0))
        val long = PhoneSources.safeName("测".repeat(300) + ".mp4", 0)
        assertTrue(long.endsWith(".mp4") && long.toByteArray().size <= 240)
    }

    private fun settingsModel(granted: Boolean = true): HingeModel {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get()
        shadowOf(activity.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
            setSystemFeature(PackageManager.FEATURE_WIFI_DIRECT, true)
        }
        if (granted) shadowOf(activity.application).grantPermissions(
            Manifest.permission.POST_NOTIFICATIONS, *tileRadioPermissions(35))
        return HingeModel(activity, NativeApi()).apply {
            identity = mapOf("name" to "OPPO Find X9s Pro")
            phone.preferences.enableAlliance(true)
        }
    }

    @Composable private fun SettingsPage(model: HingeModel, dark: Boolean, scale: Float = 1f) {
        val colors = originalPalette(0xff416293L, dark)
        CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
            MaterialTheme(colorScheme = colors, typography = hingeTypography(0, colors, 0)) {
                HingePushedPage(model, "手机互传", true, {}, {})
            }
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w348dp-h840dp-mdpi")
    fun settingsRowsAlignTheWholeTextBlockAndKeepVendorConsent() {
        val model = settingsModel()
        try {
            compose.setContent { SettingsPage(model, dark = true) }
            val rows = listOf("添加互传磁贴" to "开启后最多可见 10 分钟", "互传名称与品牌" to "OPPO Find X9s Pro",
                "附近直连" to "无需连接同一 Wi-Fi", "兼容系统互传" to "每批文件都需确认",
                "仅接收增强互传" to "拒绝无会话校验的邀请")
            for ((title, summary) in rows) {
                val row = compose.onNodeWithText(title).assertHasClickAction().assertIsDisplayed()
                    .fetchSemanticsNode().boundsInRoot
                val first = compose.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val last = compose.onNodeWithText(summary, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertTrue(title, row.height >= 48f)
                assertEquals(title, row.center.y, (first.top + last.bottom) / 2f, 1f)
                assertEquals(title, row.left + 56f, first.left, 1f)
                assertEquals(title, first.left, last.left, 1f)
                assertTrue(title, last.height < 30f)
            }
            compose.onNodeWithText("互传过的手机").assertDoesNotExist()
            capture("settings-dark")
            compose.onNodeWithText("仅接收增强互传").performClick().assertIsOn()
            compose.onNodeWithText("兼容系统互传").performClick().assertIsOff()
            compose.onNodeWithText("仅接收增强互传").assertDoesNotExist()
            compose.onNodeWithText("兼容系统互传").performClick()
            compose.onNodeWithText("旧版设备的临时网络信息", substring = true).assertExists()
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithText("兼容系统互传").assertIsOff().performClick()
            compose.onNodeWithText("开启").performClick()
            compose.onNodeWithText("仅接收增强互传").assertIsOff()
            compose.onNodeWithText("附近直连").performClick()
            compose.onNodeWithText("兼容系统互传").assertIsNotEnabled()
            compose.onNodeWithText("请先开启附近直连").assertIsDisplayed()
            compose.onNodeWithText("仅接收增强互传").assertDoesNotExist()
        } finally { model.close() }
    }

    @Test fun settingsFitLargeTextAndKeepPermissionActionsSeparate() {
        val model = settingsModel(granted = false)
        var scale by mutableFloatStateOf(1.5f)
        try {
            shadowOf(model.activity.application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            compose.setContent { SettingsPage(model, dark = false, scale = scale) }
            compose.onNodeWithText("添加互传磁贴").assertHasClickAction()
            compose.onNodeWithText("允许通知").assertHasClickAction()
            for (size in listOf(1.5f, 2f)) {
                compose.runOnIdle { scale = size }
                compose.onNodeWithText("添加互传磁贴").performScrollTo().assertIsDisplayed()
                capture(if (size == 1.5f) "settings-large" else "settings-extra-large")
                for (title in listOf("添加互传磁贴", "允许通知", "互传名称与品牌", "附近直连", "兼容系统互传", "仅接收增强互传")) {
                    compose.onNodeWithText(title).performScrollTo().assertIsDisplayed()
                    val layouts = mutableListOf<TextLayoutResult>()
                    compose.onNodeWithText(title, useUnmergedTree = true)
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                    val layout = layouts.single()
                    val detail = "$title at $size, ${layout.size} within ${layout.layoutInput.constraints}, " +
                        "paragraph ${layout.multiParagraph.width} × ${layout.multiParagraph.height}, " +
                        "width overflow=${layout.didOverflowWidth}, height overflow=${layout.didOverflowHeight}"
                    assertFalse(detail, layout.hasVisualOverflow)
                    assertEquals(detail, size, layout.layoutInput.density.fontScale, .01f)
                }
            }
            compose.runOnIdle {
                shadowOf(model.activity.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                shadowOf(model.activity.application).denyPermissions(*tileRadioPermissions(35))
                model.foreground = !model.foreground
            }
            compose.onNodeWithText("允许通知").assertDoesNotExist()
            compose.onNodeWithText("允许附近设备").performScrollTo().assertHasClickAction()
            compose.onNodeWithText("附近直连").performScrollTo().performClick()
            compose.onNodeWithText("允许附近设备").assertDoesNotExist()
            compose.onNodeWithText("添加互传磁贴").performScrollTo().assertHasClickAction()
        } finally { model.close() }
    }

    @Test fun tileFeedbackOffersOneActionOnlyForReadyOrRetry() {
        var state by mutableStateOf(TileAddition.Ready)
        var taps = 0
        compose.setContent { MaterialTheme { PhoneTileRow(state) { taps++ } } }
        for (next in TileAddition.entries) {
            compose.runOnIdle { state = next }
            val row = compose.onNodeWithText(next.title)
            if (next == TileAddition.Ready || next == TileAddition.Declined) row.performClick()
            else row.assertHasNoClickAction()
            compose.onNodeWithText(next.summary).assertIsDisplayed()
        }
        compose.runOnIdle { assertEquals(2, taps) }
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h880dp-mdpi")
    fun previousPhoneActionsOnlyRemoveTheRequestedPermission() {
        val model = settingsModel()
        val id = "A".repeat(64)
        try {
            model.phone.shortcuts.remember(id, "旅行手机")
            assertTrue(model.phone.trust.remember(PhoneOffer("旅行手机", emptyList(), id)))
            compose.setContent { SettingsPage(model, dark = false) }
            fun waitFor(label: String, count: Int) = compose.waitUntil(5000) {
                compose.onAllNodesWithText(label).fetchSemanticsNodes().size == count
            }
            waitFor("从分享面板移除", 1)
            compose.onNodeWithText("改为每次询问").performScrollTo().assertIsDisplayed()
            capture("settings-light")
            compose.onNodeWithText("改为每次询问").performClick()
            waitFor("接收前每次询问", 1)
            assertTrue(model.phone.trust.list().isEmpty())
            assertEquals(id, model.phone.shortcuts.list().single().id)
            compose.onNodeWithText("从分享面板移除").performScrollTo().performClick()
            waitFor("互传过的手机", 0)
            assertTrue(model.phone.shortcuts.list().isEmpty())
        } finally { model.close() }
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
