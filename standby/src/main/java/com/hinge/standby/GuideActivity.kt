package com.hinge.standby

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.chengeeker.lucent.*
import dev.chengeeker.lucent.review.NavigationGlassChoice
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class Compatibility { MISSING, UNTRUSTED, UNSUPPORTED, READY }

internal data class HostStatus(
    val state: Compatibility,
    val version: String = "",
    val versionCode: Long = 0,
    val reading: Boolean = false,
    val snapshot: StandbyStatus? = null,
) {
    val hasStatusPanel get() = state == Compatibility.READY && StandbyPolicy.usesHostBridge(versionCode)
    val hasModuleSwitch get() = hasStatusPanel && StandbyPolicy.hasModuleSwitch(versionCode)
}

/** Runs only in the module app. Never requests root or accepts launch parameters. */
class GuideActivity : ComponentActivity() {
    private var status by mutableStateOf(HostStatus(Compatibility.MISSING))
    private var error by mutableStateOf<String?>(null)
    private var request: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val glass = GlassStore(application)
        setContent {
            LucentTheme(glass.style()) {
                StandbyGuide(status, glass, onSettings = { openHost(settings = true) },
                    onLaunch = { openHost(settings = false) }, onRefresh = ::refresh)
                error?.let { LucentResult("无法打开", it) { error = null } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onPause() {
        request?.cancel()
        super.onPause()
    }

    private fun refresh() {
        request?.cancel()
        val host = inspectHost()
        status = host.copy(reading = host.hasStatusPanel)
        if (!host.hasStatusPanel) return
        request = lifecycleScope.launch {
            status = host.copy(snapshot = queryStandbyStatus(host.versionCode))
        }
    }

    private fun inspectHost(): HostStatus {
        val info = try {
            packageManager.getPackageInfo(HostIdentity.PACKAGE, PackageManager.PackageInfoFlags.of(0L))
        } catch (_: PackageManager.NameNotFoundException) {
            return HostStatus(Compatibility.MISSING)
        } catch (_: SecurityException) {
            return HostStatus(Compatibility.UNTRUSTED)
        }
        if (!HostIdentity.isTrusted(this)) return HostStatus(Compatibility.UNTRUSTED)
        val version = "${info.versionName}+${info.longVersionCode}"
        val supported = info.longVersionCode in 1L..Int.MAX_VALUE.toLong() &&
            StandbyPolicy.supports(info.longVersionCode.toInt())
        return HostStatus(if (supported) Compatibility.READY else Compatibility.UNSUPPORTED,
            version, info.longVersionCode)
    }

    private fun openHost(settings: Boolean) {
        val host = inspectHost()
        if (host.state != Compatibility.READY) {
            request?.cancel()
            status = host
            return
        }
        val target = if (settings) {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", HostIdentity.PACKAGE, null))
        } else {
            HostIdentity.trustedLauncher(this)?.let { Intent.makeMainActivity(it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        }
        if (target == null || runCatching { startActivity(target) }.isFailure) {
            error = if (settings) "请在系统设置的应用管理中找到 Hinge，打开应用信息。"
                else "请检查 Hinge 是否已被停用，再从桌面打开。"
        }
    }
}

private enum class AssistantPage(val title: String, val destination: LucentDestination) {
    STATUS("Hinge 待命助手", LucentDestination("状态", Icons.Outlined.Home, Icons.Rounded.Home)),
    GUIDE("使用指南", LucentDestination("指南", Icons.Outlined.MenuBook, Icons.Rounded.MenuBook)),
    SETTINGS("助手设置", LucentDestination("设置", Icons.Outlined.Settings, Icons.Rounded.Settings)),
}

@Composable
internal fun StandbyGuide(
    host: HostStatus,
    glass: GlassStore,
    onSettings: () -> Unit,
    onLaunch: () -> Unit,
    onRefresh: () -> Unit = {},
) {
    var page by rememberSaveable { mutableStateOf(AssistantPage.STATUS) }
    var editing by rememberSaveable { mutableStateOf(false) }
    val statusScroll = rememberScrollState()
    val guideScroll = rememberScrollState()
    val guideState = rememberSaveableStateHolder()
    val settingsScroll = rememberScrollState()
    if (editing && glass.masterEnabled && glass.customEnabled) {
        BackHandler { editing = false }
        CustomGlassPage(glass) { editing = false }
        return
    }
    BackHandler(enabled = page != AssistantPage.STATUS) { page = AssistantPage.STATUS }
    val scroll = when (page) {
        AssistantPage.STATUS -> statusScroll
        AssistantPage.GUIDE -> guideScroll
        AssistantPage.SETTINGS -> settingsScroll
    }

    val destinations = remember { AssistantPage.entries.map { it.destination } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val shortWindow = maxHeight < 480.dp
    val density = androidx.compose.ui.platform.LocalDensity.current
    val keyboard = WindowInsets.ime.getBottom(density) > 0
    val extraBottom = if (keyboard) 8.dp else 76.dp
    BackdropHost(overlay = {
        LucentHeader(page.title)
        if (!keyboard) LucentNavigation(destinations, page.ordinal, { index -> page = AssistantPage.entries[index] },
            Modifier.align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)))
    }) {
        val safe = WindowInsets.safeDrawing.asPaddingValues()
        val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
        Column(
            Modifier.align(Alignment.TopCenter)
                .padding(start = safe.calculateStartPadding(direction), end = safe.calculateEndPadding(direction))
                .widthIn(max = if (shortWindow) 720.dp else 640.dp).fillMaxSize()
                // Keep scroll-to-focus targets above the navigation touch area.
                .padding(top = safe.calculateTopPadding() + LucentTokens.headerHeight,
                    bottom = safe.calculateBottomPadding() + extraBottom)
                .verticalScroll(scroll)
                .padding(horizontal = LucentTokens.pageInset)
                .padding(top = if (shortWindow) 4.dp else 12.dp, bottom = if (shortWindow) 8.dp else 20.dp)
        ) {
            when (page) {
                AssistantPage.STATUS -> StatusPage(host, onRefresh, onLaunch) { page = AssistantPage.GUIDE }
                AssistantPage.GUIDE -> guideState.SaveableStateProvider("guide") {
                    SetupGuide(host, onSettings, onLaunch)
                }
                AssistantPage.SETTINGS -> AssistantSettings(host, glass) { editing = true }
            }
        }
    }
    }
}

@Composable
private fun StatusPage(host: HostStatus, onRefresh: () -> Unit, onLaunch: () -> Unit, onGuide: () -> Unit) {
    if (host.hasStatusPanel) {
        StandbyPanel(host, onRefresh)
    } else LucentCard {
        when (host.state) {
            Compatibility.READY -> LucentRow("Hinge ${host.version} · 版本兼容",
                "此版本只支持恢复蓝牙监听和释放空闲多播锁。请按指南第 3 步确认是否加载。", Icons.Outlined.Info)
            Compatibility.MISSING -> LucentRow("未找到 Hinge",
                "请先在同一用户空间安装原签名 Hinge。建议使用 3.7.0+242。", Icons.Outlined.Info)
            Compatibility.UNTRUSTED -> LucentRow("无法确认 Hinge 签名",
                "助手不会查询状态或打开该应用。请核对安装来源。", Icons.Outlined.Warning)
            Compatibility.UNSUPPORTED -> LucentRow("暂不支持 Hinge ${host.version}",
                "仅支持内部版本号 225 至 ${StandbyPolicy.MAX_HOST_VERSION}。请保持模块关闭，等待适配。", Icons.Outlined.Info)
        }
    }
    if (host.snapshot == null) Spacer(Modifier.height(16.dp))
    LucentCard {
        if (host.state == Compatibility.READY) {
            LucentRow("打开 Hinge", icon = Icons.Outlined.OpenInNew, onClick = onLaunch)
        }
        if (host.snapshot?.let { it.active && it.bound && it.scan } != true) {
            LucentRow("查看启用步骤", "设置作用域、确认加载状态和绑定电脑", Icons.Outlined.MenuBook, onClick = onGuide)
        }
    }
}

@Composable
private fun SetupGuide(host: HostStatus, onSettings: () -> Unit, onLaunch: () -> Unit) {
    val compatible = host.state == Compatibility.READY
    val colors = MaterialTheme.colorScheme
    Text("只需重启 Hinge 进程", Modifier.padding(horizontal = 16.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
    Text("首次启用或更改作用域后，通常无需软重启或重启手机。已显示「模块已生效」时可跳过启用步骤。",
        Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 20.dp),
        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    LucentSection("启用步骤") {
        LucentRow("1　只勾选 Hinge",
            "在 LSPosed 中启用「Hinge 待命助手」，作用域只选 Hinge（com.hinge.office）。")
        LucentRow("2　打开 Hinge 应用信息",
            "等传输结束后，点「强行停止」，再打开 Hinge。只划掉最近任务可能仍留有后台服务。",
            onClick = if (compatible) onSettings else null)
        if (host.hasModuleSwitch) {
            LucentRow("3　在 Hinge 开启「Xposed 模块」",
                "进入「保活设置」，等模块加载后打开开关。回到助手，在「状态」页确认模块已生效。")
        } else {
            LucentRow("3　确认模块已加载",
                if (host.hasStatusPanel)
                    "在「状态」页查看是否已生效，或在 Hinge 的「保活设置」复制连接诊断，查看首行是否有 hinge_standby v2。请勿公开完整诊断。"
                else if (compatible)
                    "在 Hinge 的「保活设置」复制连接诊断。首行出现 hinge_standby v1 表示已加载。请勿公开完整诊断。"
                else "安装兼容的原签名 Hinge 后，重新打开助手查看启用状态。")
        }
        if (compatible) {
            LucentAction("打开 Hinge", onLaunch, Modifier.padding(horizontal = 16.dp)
                .padding(top = 4.dp, bottom = 12.dp).fillMaxWidth().heightIn(min = LucentTokens.controlTarget))
        }
    }
    LucentSection("低功耗唤醒") {
        LucentRow("绑定 Windows 电脑",
            "在电脑端 Hinge 开启「60 秒 BLE 配对广播」。手机进入「保活设置 → Windows 自动唤醒」，绑定电脑并允许附近设备。已绑定可跳过。",
            Icons.Outlined.Bluetooth)
        if (host.hasModuleSwitch) {
            LucentRow("常驻通知和透明悬浮窗",
                "开启「Xposed 模块」后，Hinge 会关闭并锁定这两项。关闭开关或模块未加载时恢复原偏好。传输时系统仍可能显示前台服务通知。",
                Icons.Outlined.BatterySaver)
        } else if (host.hasStatusPanel) {
            LucentRow("两个保活开关都可以关",
                "模块生效后，可在 Hinge 的「保活设置」关闭常驻通知和透明悬浮窗。助手不会改动你的设置。",
                Icons.Outlined.BatterySaver)
        } else if (compatible) {
            LucentRow("旧版的待命范围",
                "重新打开蓝牙时尝试恢复监听，空闲时释放多播锁。重连间隔沿用 Hinge 原设置。升级到 3.7.0+242 后可在助手查看状态。",
                Icons.Outlined.BatterySaver)
        }
    }
    LucentSection("常见问题") {
        if (compatible && host.versionCode >= 240L) {
            GuideQuestion("退到后台后由谁收件？",
                "界面停止主动搜索，收件核心负责监听唤醒、验证电脑和保存文件。无需一直打开界面，也无需 root。模块可进一步缩短空闲时持锁的时间。")
        }
        GuideQuestion("临时 root 可以用吗？",
            "可以。临时 root 下也能用已运行的 LSPosed 加载模块。框架需支持 libxposed API 101 或 102。重启手机后，临时 root 和框架可能需要重新启用。")
        GuideQuestion("为什么作用域只选 Hinge？",
            "模块只在 Hinge 主进程工作。Android 负责投递蓝牙事件，Hinge 收到后尝试重连电脑并验证身份。勾选系统框架不会赋予 Hinge 系统应用的后台权限。")
        GuideQuestion("锁屏后没收到文件怎么办？",
            "确认电脑已绑定、蓝牙监听已登记，且两端局域网互通。系统冻结、强行停止或蓝牙事件未送达都可能中断唤醒。解锁后打开 Hinge，或点快捷设置中的「打开 Hinge」磁贴，再查看电脑发送队列。")
    }
}

@Composable
private fun GuideQuestion(question: String, answer: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val requester = remember { BringIntoViewRequester() }
    var reveal by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().bringIntoViewRequester(requester)) {
        LucentRow(question, if (expanded) answer else null, onClick = {
            expanded = !expanded
            reveal = expanded
        }, trailing = {
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                if (expanded) "收起" else "展开")
        })
    }
    if (reveal) LaunchedEffect(Unit) {
        withFrameNanos { }
        requester.bringIntoView()
        reveal = false
    }
}

@Composable
private fun ColumnScope.AssistantSettings(host: HostStatus, glass: GlassStore, onEdit: () -> Unit) {
    LucentSection("助手外观") {
        LauncherIconToggle()
        LucentToggle("液态玻璃效果", glass.masterEnabled, glass::changeMaster,
            subtitle = "仅影响待命助手的界面", icon = Icons.Outlined.WaterDrop)
        if (glass.masterEnabled) {
            NavigationGlassChoice(
                translucent = glass.translucent,
                customSelected = glass.customEnabled,
                onCustomize = { close ->
                    glass.saveCustomGlass(glass.glassSettings())
                    close()
                    onEdit()
                },
                presets = glass.glassPresets().associate { it.name to it.summary },
                selectedPreset = glass.activeGlassPreset()?.name,
                onSelectPreset = glass::applyGlassPreset,
                onSelect = glass::selectBuiltIn,
            )
        }
    }
    LucentSection("停用助手") {
        if (host.hasModuleSwitch) {
            LucentRow("恢复保活偏好",
                "在 Hinge 的「保活设置」关闭「Xposed 模块」，即可恢复常驻通知和透明悬浮窗的原有设置。")
        }
        LucentRow("如何恢复原状",
            "等传输结束，在 LSPosed 停用助手，再强行停止并重新打开 Hinge。无需清除数据或解除电脑绑定。")
    }
    Text("待命助手 ${BuildConfig.VERSION_NAME}  ·  Lucent UI", Modifier.align(Alignment.CenterHorizontally),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun StandbyPanel(host: HostStatus, onRefresh: () -> Unit) {
    val state = host.snapshot
    val title = when {
        host.reading -> "正在读取状态"
        state == null -> "未收到状态"
        state.active -> "模块已生效"
        host.hasModuleSwitch && state.loaded -> "模块已加载，尚未开启"
        else -> "模块未生效"
    }
    val guidance = when {
        host.reading || state == null -> ""
        !state.loaded -> "当前进程未加载模块。请检查 LSPosed 是否运行，确认已勾选 Hinge，再重启 Hinge 进程。"
        !host.hasModuleSwitch -> ""
        state.active -> "「Xposed 模块」已开启，常驻通知和透明悬浮窗已关闭。"
        else -> "请在 Hinge 的「保活设置」开启「Xposed 模块」。"
    }
    LucentCard {
        Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
            val description = if (guidance.isEmpty()) "Hinge ${host.version}" else "Hinge ${host.version}\n$guidance"
            LucentRow(title, description, if (state?.active == true)
                Icons.Outlined.CheckCircle else Icons.Outlined.Info)
        }
        if (state != null) {
            val binding = if (state.bound) "电脑已绑定" else "电脑未绑定"
            val listening = if (state.scan) "蓝牙监听已登记" else "蓝牙监听未登记"
            LucentRow(binding, listening, Icons.Outlined.Bluetooth)
            val detail = if (host.hasModuleSwitch && state.active) {
                "在 Hinge 关闭「Xposed 模块」可恢复原偏好。"
            } else {
                val persistent = if (state.persistent) "开" else "关"
                val overlay = if (state.overlay) "开" else "关"
                "已保存的设置　常驻通知 $persistent · 透明悬浮窗 $overlay"
            }
            LucentRow(if (state.idle) "低功耗待命中" else "当前未进入待命",
                detail, Icons.Outlined.BatterySaver)
        } else if (!host.reading) {
            LucentRow("请先打开 Hinge，再回到这里",
                "刷新只查询已运行的 Hinge。应用未启动或被冻结时可能无法回应。")
        }
        LucentAction("刷新状态", onRefresh, Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            .padding(bottom = 8.dp).heightIn(min = LucentTokens.controlTarget),
            enabled = !host.reading, primary = false, icon = Icons.Outlined.Refresh)
    }
    if (state != null) {
        val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
        fun time(epoch: Long) = if (epoch > 0) format.format(Instant.ofEpochMilli(epoch)) else "暂无记录"
        Spacer(Modifier.height(20.dp))
        LucentSection("最近记录") {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("蓝牙唤醒请求　${time(state.lastWake)}", style = MaterialTheme.typography.bodyMedium)
                Text("认证会话恢复　${time(state.lastReady)}", style = MaterialTheme.typography.bodyMedium)
                Text("收到文件并保存　${time(state.lastFile)}", style = MaterialTheme.typography.bodyMedium)
                Text("仅记录模块接入后的本机事件。三项时间各自独立，无法据此判断当前是否在线。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
