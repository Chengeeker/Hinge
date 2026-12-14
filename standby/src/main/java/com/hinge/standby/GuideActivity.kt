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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
        // Android can finish a live activity when its alias is disabled, even with
        // DONT_KILL_APP. Open the guide under its own component before showing controls.
        if (intent.component == launcherAlias(this)) {
            startActivity(Intent(this, GuideActivity::class.java))
            finish()
            return
        }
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
        if (!isFinishing) refresh()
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

@Composable
internal fun StandbyGuide(
    host: HostStatus,
    glass: GlassStore,
    onSettings: () -> Unit,
    onLaunch: () -> Unit,
    onRefresh: () -> Unit = {},
) {
    val scroll = rememberScrollState()
    var editing by rememberSaveable { mutableStateOf(false) }
    if (editing && glass.masterEnabled && glass.customEnabled) {
        BackHandler { editing = false }
        CustomGlassPage(glass) { editing = false }
        return
    }
    val compatible = host.state == Compatibility.READY
    val colors = MaterialTheme.colorScheme
    BackdropHost(overlay = { LucentHeader("Hinge 待命助手") }) {
        val safe = WindowInsets.safeDrawing.asPaddingValues()
        val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
        Column(
            Modifier.align(Alignment.TopCenter)
                .padding(start = safe.calculateStartPadding(direction), end = safe.calculateEndPadding(direction))
                .widthIn(max = 640.dp).fillMaxSize()
                .verticalScroll(scroll)
                .padding(horizontal = LucentTokens.pageInset)
                .padding(top = safe.calculateTopPadding() + LucentTokens.headerHeight + 12.dp,
                    bottom = safe.calculateBottomPadding() + 24.dp)
        ) {
            if (host.hasStatusPanel) {
                StandbyPanel(host, onRefresh)
            } else LucentCard {
                when (host.state) {
                    Compatibility.READY -> LucentRow("Hinge ${host.version} · 版本兼容",
                        "此版本只支持恢复蓝牙监听和释放空闲多播锁。请按第 3 步确认是否加载。", Icons.Outlined.Info)
                    Compatibility.MISSING -> LucentRow("未找到 Hinge",
                        "请先在同一用户空间安装原签名 Hinge。建议使用 3.4.0+238。", Icons.Outlined.Info)
                    Compatibility.UNTRUSTED -> LucentRow("无法确认 Hinge 签名",
                        "助手不会查询状态或打开该应用。请核对安装来源。", Icons.Outlined.Warning)
                    Compatibility.UNSUPPORTED -> LucentRow("暂不支持 Hinge ${host.version}",
                        "仅支持内部版本号 225 至 238。请保持模块关闭，等待适配。", Icons.Outlined.Info)
                }
            }
            Spacer(Modifier.height(if (host.snapshot != null) 4.dp else 20.dp))
            Text("只需重启 Hinge 进程", Modifier.padding(horizontal = 16.dp).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            Text("在 LSPosed 启用、更新或停用模块后，通常无需软重启或重启手机。重启手机可能使临时 root 失效。",
                Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 20.dp),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

            LucentSection("启用步骤") {
                LucentRow("1　只勾选 Hinge",
                    "在 LSPosed 中启用「Hinge 待命助手」，作用域只选 com.hinge.office。不要勾选系统框架、系统界面或蓝牙。")
                LucentRow("2　打开 Hinge 应用信息",
                    "等传输结束后，点「强行停止」，再打开 Hinge。只划掉最近任务可能仍留有后台服务。",
                    onClick = if (compatible) onSettings else null)
                if (host.hasModuleSwitch) {
                    LucentRow("3　在 Hinge 开启「Xposed 模块」",
                        "进入「保活设置」，等模块加载成功后打开「Xposed 模块」。如果开关不可用，请先检查 LSPosed 作用域并重启 Hinge 进程。")
                } else {
                    LucentRow("3　确认模块已加载",
                        if (host.hasStatusPanel)
                            "回到这里查看「模块已生效」。也可在 Hinge 的「保活设置」复制连接诊断，查看首行是否有 hinge_standby v2。请勿公开完整诊断。"
                        else if (compatible)
                            "在 Hinge 的「保活设置」点「复制连接诊断」，粘贴到本机便签。首行出现 hinge_standby v1 就表示已加载。请勿公开完整诊断。"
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
                        "开启「Xposed 模块」后，Hinge 会关闭并锁定这两项。关闭模块开关或模块未加载时，原偏好恢复，两项都能手动调整。无需额外添加电池白名单，工作时系统仍可能显示前台服务通知。",
                        Icons.Outlined.BatterySaver)
                } else if (host.hasStatusPanel) {
                    LucentRow("两个保活开关都可以关",
                        "模块生效后，可在 Hinge 的「保活设置」关闭「常驻通知」和「透明悬浮窗（实验性）」。助手不会改动你的设置，无需额外添加电池白名单。工作时系统仍可能显示前台服务通知。",
                        Icons.Outlined.BatterySaver)
                } else if (compatible) {
                    LucentRow("旧版的待命范围",
                        "重新打开蓝牙时尝试恢复监听，空闲时释放多播锁。重连间隔沿用 Hinge 原设置。升级到 3.4.0+238 后可在此查看状态。",
                        Icons.Outlined.BatterySaver)
                }
                LucentRow("没有收到文件",
                    "ColorOS 锁屏唤醒尚未实测，系统冻结进程时可能收不到请求。可在快捷设置中添加「打开 Hinge」磁贴，解锁后点按恢复前台。文件仍通过 Hinge 传输。",
                    Icons.Outlined.FileDownload)
            }
            LucentSection("排查与停用") {
                LucentRow(if (host.hasModuleSwitch) "模块开关不可用" else "诊断首行没有标记",
                    "确认框架支持现代 libxposed API 101 或 102。只有临时 root 无法加载模块。检查作用域后重启 Hinge 进程。框架自身若提示未生效，请先核对框架说明。")
                LucentRow("如何恢复原状",
                    if (host.hasModuleSwitch)
                        "在 Hinge 的「保活设置」关闭「Xposed 模块」即可恢复原偏好。要完全停用，等传输结束，在 LSPosed 停用助手，再强行停止并重新打开 Hinge。无需清除数据。"
                    else "等传输结束，在管理器停用模块，再强行停止并重新打开 Hinge。确认诊断标记消失后可卸载助手，不用清除 Hinge 数据。")
            }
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
                            editing = true
                        },
                        presets = glass.glassPresets().associate { it.name to it.summary },
                        selectedPreset = glass.activeGlassPreset()?.name,
                        onSelectPreset = glass::applyGlassPreset,
                        onSelect = glass::selectBuiltIn,
                    )
                }
            }
            Text("待命助手 ${BuildConfig.VERSION_NAME}  ·  Lucent UI", Modifier.align(Alignment.CenterHorizontally),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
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
        !host.hasModuleSwitch || host.reading || state == null -> ""
        state.active -> "「Xposed 模块」已开启，常驻通知和透明悬浮窗已关闭。"
        state.loaded -> "请在 Hinge 的「保活设置」开启「Xposed 模块」。"
        else -> "当前进程未加载模块。请检查 LSPosed 作用域并重启 Hinge 进程。"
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
