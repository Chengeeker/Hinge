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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.chengeeker.lucent.*
import dev.chengeeker.lucent.review.NavigationGlassChoice

internal enum class Compatibility { MISSING, UNTRUSTED, UNSUPPORTED, READY }

internal data class HostStatus(val state: Compatibility, val version: String = "")

/** Runs only in the module app. Never requests root or accepts launch parameters. */
class GuideActivity : ComponentActivity() {
    private var status by mutableStateOf(HostStatus(Compatibility.MISSING))
    private var error by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val glass = GlassStore(application)
        setContent {
            LucentTheme(glass.style()) {
                StandbyGuide(status, glass, onSettings = { openHost(settings = true) },
                    onLaunch = { openHost(settings = false) })
                error?.let { LucentResult("无法打开", it) { error = null } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        status = inspectHost()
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
        return HostStatus(if (supported) Compatibility.READY else Compatibility.UNSUPPORTED, version)
    }

    private fun openHost(settings: Boolean) {
        status = inspectHost()
        if (status.state != Compatibility.READY) return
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
internal fun StandbyGuide(host: HostStatus, glass: GlassStore, onSettings: () -> Unit, onLaunch: () -> Unit) {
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
            LucentCard {
                when (host.state) {
                    Compatibility.READY -> LucentRow("Hinge ${host.version} · 版本兼容",
                        "减少空闲重试，尝试恢复蓝牙唤醒。是否已加载，请按第 3 步确认。", Icons.Outlined.CheckCircle)
                    Compatibility.MISSING -> LucentRow("未找到 Hinge",
                        "请先在同一用户空间安装原签名 Hinge，支持内部版本号 225 至 234。", Icons.Outlined.Info)
                    Compatibility.UNTRUSTED -> LucentRow("无法确认 Hinge 签名",
                        "为保护你的设备，助手已停止跳转。请核对安装来源。", Icons.Outlined.Warning)
                    Compatibility.UNSUPPORTED -> LucentRow("暂不支持 Hinge ${host.version}",
                        "仅支持内部版本号 225 至 234。请保持模块关闭，等待适配。", Icons.Outlined.Info)
                }
            }
            Spacer(Modifier.height(20.dp))
            Text("只需重启 Hinge 进程", Modifier.padding(horizontal = 16.dp).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            Text("启用、更新或停用模块后，通常无需软重启或重启手机。重启手机可能使临时 root 失效。",
                Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 20.dp),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

            LucentSection("启用步骤") {
                LucentRow("1　只勾选 Hinge",
                    "在 LSPosed 中启用「Hinge 待命助手」，作用域只选 com.hinge.office。不要勾选系统框架、系统界面或蓝牙。")
                LucentRow("2　打开 Hinge 应用信息",
                    "等传输结束后，点「强行停止」，再打开 Hinge。只划掉最近任务可能仍留有后台服务。",
                    onClick = if (compatible) onSettings else null)
                LucentRow("3　确认模块已加载",
                    "在 Hinge 的「保活设置」点「复制连接诊断」，粘贴到本机便签。首行出现 hinge_standby v1 就表示已加载。请勿公开完整诊断。")
                if (compatible) {
                    LucentAction("打开 Hinge", onLaunch, Modifier.padding(horizontal = 16.dp)
                        .padding(top = 4.dp, bottom = 12.dp).fillMaxWidth().heightIn(min = LucentTokens.controlTarget))
                }
            }
            LucentSection("低功耗唤醒") {
                LucentRow("绑定 Windows 电脑",
                    "在电脑端 Hinge 开启「60 秒 BLE 配对广播」。手机进入「保活设置 → Windows 自动唤醒」，绑定电脑并允许附近设备。已绑定可跳过。",
                    Icons.Outlined.Bluetooth)
                LucentRow("待命时减少重试",
                    "空闲时减少对已绑定电脑的连接重试。蓝牙重新打开时尝试恢复监听。如果系统冻结 Hinge 或错过唤醒，连接可能变慢。",
                    Icons.Outlined.BatterySaver)
                LucentRow("没有收到文件",
                    "可在快捷设置中添加「打开 Hinge」磁贴，解锁后点按恢复前台。文件仍走 Hinge 原有传输流程，不接管系统互传。",
                    Icons.Outlined.FileDownload)
            }
            LucentSection("排查与停用") {
                LucentRow("诊断首行没有标记",
                    "确认框架支持现代 libxposed API 101 或 102。只有临时 root 无法加载模块。检查作用域后重启 Hinge 进程。框架自身若提示未生效，请先核对框架说明。")
                LucentRow("如何恢复原状",
                    "等传输结束，在管理器停用模块，再强行停止并重新打开 Hinge。确认诊断标记消失后可卸载助手，不用清除 Hinge 数据。")
            }
            LucentSection("助手外观") {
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
