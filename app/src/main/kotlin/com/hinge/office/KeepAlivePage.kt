package com.hinge.office

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

internal enum class StandbySwitch { Module, Notification, Overlay }

@Composable
fun OriginalKeepAlive(model: HingeModel) {
    val context = LocalContext.current
    var status by remember { mutableStateOf<Map<String, Any?>>(emptyMap()) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(model.foreground, revision) {
        if (model.foreground || status.isEmpty()) model.run {
            status = model.api.call("keepAliveStatus").asMap()
        }
    }
    fun update(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        model.run {
            try { action() } finally {
                busy = false
                revision++
            }
        }
    }
    val overlayPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!HingeStandby.active) {
            if (Settings.canDrawOverlays(context)) update { model.saveSetting("overlayKeepAliveEnabled", true) }
            else model.message = "未授予悬浮窗权限，透明悬浮窗保持关闭"
        }
    }
    KeepAliveContent(status, busy, onToggle = { option, enabled ->
        update {
            when (option) {
                StandbySwitch.Module -> {
                    if (model.api.call("setStandbyModuleEnabled", mapOf("enabled" to enabled)) != true) {
                        model.message = "请检查模块作用域并重新启动 Hinge 进程"
                    }
                }
                StandbySwitch.Notification -> if (!HingeStandby.active) {
                    if (enabled && status["notificationPermission"] != true &&
                        model.api.call("requestNotificationPermission") != true) {
                        model.message = "请先允许通知，常驻通知才能显示"
                    } else if (!HingeStandby.active) {
                        model.api.call("setPersistentNotificationEnabled", mapOf("enabled" to enabled))
                    }
                }
                StandbySwitch.Overlay -> if (!HingeStandby.active) {
                    if (!enabled || Settings.canDrawOverlays(context)) {
                        model.saveSetting("overlayKeepAliveEnabled", enabled)
                    } else {
                        runCatching {
                            overlayPermission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + context.packageName)))
                        }.onFailure { model.message = "无法打开系统悬浮窗权限页面" }
                    }
                }
            }
        }
    }, onAction = { method ->
        update {
            val reply = model.api.call(method)
            when {
                method == "readConnectionDiagnostics" -> copyText(model, reply?.toString().orEmpty())
                reply == false -> model.message = when (method) {
                    "requestCompanionScan" -> "尚未允许附近设备权限"
                    "associateCompanion" -> "未完成绑定"
                    "removeCompanion" -> "未能解除绑定"
                    else -> "当前设备没有可用的设置页面"
                }
            }
        }
    })
}

@Composable
internal fun KeepAliveContent(
    status: Map<String, Any?>,
    busy: Boolean,
    onToggle: (StandbySwitch, Boolean) -> Unit,
    onAction: (String) -> Unit,
) {
    val loaded = status["standbyLoaded"] == true
    val active = loaded && status["standbyModule"] == true
    val ready = status.isNotEmpty() && !busy
    val bound = status["companionAssociated"] == true
    val supported = status["companionSupported"] == true
    var confirmRemoval by remember { mutableStateOf(false) }

    OriginalPage(topPadding = 12.dp) {
        AppearanceSection("待命方式") {
            AppearanceToggle("Xposed 模块", "extension", active, enabled = loaded && ready, summary = when {
                status.isEmpty() -> "正在检查当前进程…"
                status["systemWakeSupported"] == false -> "系统增强仅支持 Android 16、17。蓝牙待命独立运行。"
                !loaded -> "蓝牙待命无需模块。系统增强需在 LSPosed 加载 Hinge 和系统框架。"
                !active -> "应用端已加载。开启后允许短时系统唤醒，暂停下两项。"
                (status["lastSystemWake"] as? Long ?: 0L) > 0L -> "本次运行已收到系统唤醒，下方两项暂停。"
                else -> "已允许，等待系统事件。请核对系统框架作用域。"
            }) { onToggle(StandbySwitch.Module, it) }
            AppearanceToggle("常驻通知", "notifications_active", !active && status["persistentNotification"] == true,
                enabled = ready && !active, muted = active, summary = if (active) "" else "在通知栏保留连接状态") {
                onToggle(StandbySwitch.Notification, it)
            }
            AppearanceToggle("透明悬浮窗", "picture_in_picture_alt", !active && status["overlayKeepAliveEnabled"] == true,
                enabled = ready && !active, muted = active, summary = if (active) "" else "实验功能，待命时使用 1 × 1 悬浮窗，需单独授权") {
                onToggle(StandbySwitch.Overlay, it)
            }
        }
        Spacer(Modifier.height(20.dp))
        AppearanceSection("电脑唤醒") {
            val detail = when {
                status.isEmpty() -> "正在检查绑定…"
                !supported -> "当前系统不支持设备关联"
                !bound -> "点此绑定。请先在电脑端开启「60 秒 BLE 配对广播」。"
                status["companionScanNeedsBindingPayload"] == true -> "已绑定。重新绑定可识别电脑变更后的蓝牙地址。"
                status["companionScanNeedsPermission"] == true -> "已绑定，等待附近设备权限"
                status["standbyArmed"] == true -> "已绑定，蓝牙唤醒已登记"
                else -> "已绑定，尚未确认蓝牙监听。请检查蓝牙。"
            }
            KeepAliveAction("Windows 自动唤醒", "bluetooth", detail, ready && supported,
                if (bound) "管理绑定" else "开始绑定") {
                if (bound) confirmRemoval = true else onAction("associateCompanion")
            }
            if (status["companionScanNeedsPermission"] == true) {
                KeepAliveAction("允许附近设备", "devices", "电脑蓝牙地址变化后仍能识别", ready) {
                    onAction("requestCompanionScan")
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        AppearanceSection("系统设置与诊断") {
            KeepAliveAction("通知设置", "notifications", when (status["notificationPermission"]) {
                true -> "已允许接收文件提醒"
                false -> "未允许，收件时无法显示提醒"
                else -> ""
            }, ready) { onAction("openNotificationSettings") }
            KeepAliveAction("电池优化豁免", "battery_saver", when (status["batteryOptimizationIgnored"]) {
                true -> "已豁免系统电池优化"
                false -> if (active) "未豁免，模块可正常开启" else "未豁免，系统可能限制后台活动"
                else -> ""
            }, ready) { onAction("openBatteryOptimizationSettings") }
            KeepAliveAction("锁定后台与自启动", "lock_clock", "查看厂商提供的后台管理选项", ready) {
                onAction("openBackgroundProtectionSettings")
            }
            KeepAliveAction("应用详情", "settings_applications", "查看权限和后台数据用量", ready) {
                onAction("openAppSettings")
            }
            KeepAliveAction("复制连接诊断", "content_copy", "包含待命、唤醒和重连记录", ready,
                actionLabel = "复制", showArrow = false) { onAction("readConnectionDiagnostics") }
        }
        Text("系统仍可能显示连接服务通知。锁屏收件失败时，请打开 Hinge 恢复连接。",
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (confirmRemoval && bound) {
        HingeAlertDialog(onDismissRequest = { confirmRemoval = false },
            title = { Text("Windows 自动唤醒") },
            text = { Text("电脑发送文件时，会尝试通过蓝牙唤醒手机并恢复局域网连接。解除唤醒绑定会停用此功能，保留原有的文件传输配对。") },
            confirmButton = {
                TextButton(enabled = ready, onClick = { confirmRemoval = false; onAction("removeCompanion") }) {
                    Text("解除绑定", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmRemoval = false }) { Text("取消") } })
    }
}

@Composable
private fun KeepAliveAction(title: String, icon: String, summary: String, enabled: Boolean,
    actionLabel: String? = null, showArrow: Boolean = true, onClick: () -> Unit) {
    AppearanceRow(title, Modifier.clickable(enabled = enabled, onClickLabel = actionLabel,
        interactionSource = null, indication = null, onClick = appearanceAction(onClick)), summary,
        leading = { AppearanceGlyph(icon, MaterialTheme.colorScheme.primary) },
        trailing = if (showArrow && enabled) {
            { AppearanceGlyph("chevron_right", MaterialTheme.colorScheme.onSurfaceVariant, 20) }
        } else null)
}
