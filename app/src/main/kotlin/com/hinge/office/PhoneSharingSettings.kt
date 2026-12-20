package com.hinge.office

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal class PhonePreferences(context: Context) {
    private val store = context.getSharedPreferences("phone_direct", Context.MODE_PRIVATE)
    var direct by mutableStateOf(store.getBoolean("direct", true))
        private set
    var alliance by mutableStateOf(direct && store.getBoolean("alliance", false))
        private set
    var enhancedOnly by mutableStateOf(alliance && store.getBoolean("enhanced_only", false))
        private set

    init {
        if (store.contains("auto_address")) store.edit().remove("auto_address").apply()
    }

    fun enableEnhancedOnly(enabled: Boolean) {
        val next = alliance && enabled
        if (next != enhancedOnly) PhoneTileSession.stopWaiting()
        enhancedOnly = next
        store.edit().putBoolean("enhanced_only", next).apply()
    }

    fun enableDirect(enabled: Boolean) {
        if (enabled != direct) PhoneTileSession.stopWaiting()
        direct = enabled
        if (!enabled) enableAlliance(false)
        store.edit().putBoolean("direct", enabled).apply()
    }
    fun enableAlliance(enabled: Boolean) {
        if (enabled != alliance) PhoneTileSession.stopWaiting()
        alliance = direct && enabled
        if (!alliance) enableEnhancedOnly(false)
        store.edit().putBoolean("alliance", alliance).apply()
    }
}

internal data class SharedPhone(val id: String, val name: String, val shortcut: Boolean, val autoReceive: Boolean)

// Both lists store the full fingerprint of a verified Hinge peer. A matching name
// or the eight characters displayed during discovery are never sufficient.
internal fun sharedPhones(shortcuts: List<PhoneShortcut>, trusted: List<TrustedPhone>): List<SharedPhone> {
    val grants = trusted.associateBy { it.id }
    val recent = shortcuts.associateBy { it.id }
    return (recent.keys + grants.keys).map { id ->
        SharedPhone(id, recent[id]?.name ?: grants.getValue(id).name, id in recent, id in grants)
    }
}

@Composable internal fun PhoneSharingSettings(model: HingeModel) {
    val preferences = model.phone.preferences
    val trust = model.phone.trust
    val scope = rememberCoroutineScope()
    val capable = remember { model.activity.canDirect() }
    var trusted by remember { mutableStateOf(emptyList<TrustedPhone>()) }
    var shortcuts by remember { mutableStateOf(emptyList<PhoneShortcut>()) }
    var prompt by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(model.phone.stage) {
        trusted = withContext(Dispatchers.IO) { trust.list() }
        shortcuts = withContext(Dispatchers.IO) { model.phone.shortcuts.list() }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)) {
        PhoneTileSettings(model)
        AppearanceSection("附近的手机") {
            PhoneAllianceProfileSettings(model.phone.profile, model.phone.defaultName)
            AppearanceToggle("蓝牙发现与 Wi-Fi 直连", "bluetooth", capable && preferences.direct,
                if (capable) "在发送、接收或开启互传磁贴时查找附近手机。无需连接同一 Wi-Fi。"
                else "需要 Android 10 及以上、低功耗蓝牙和 Wi-Fi 直连。仍可使用同一 Wi-Fi 传输。",
                enabled = capable, change = preferences::enableDirect)
            AppearanceToggle("兼容厂商互传（实验）", "visibility", capable && preferences.alliance,
                "支持部分手机自带的互传，每批文件都需手动确认。关闭后仍可与 Hinge 互传。",
                enabled = capable && preferences.direct) {
                if (it) prompt = true else preferences.enableAlliance(false)
            }
        }
        if (preferences.alliance && capable) AppearanceSection("互传联盟 · 实验功能") {
            AppearanceToggle("仅接收增强互传", "lock", preferences.enhancedOnly,
                "只接受支持会话校验的 Easy Share 等设备。部分手机自带互传将无法发来文件，Hinge 间收发不受影响。",
                change = preferences::enableEnhancedOnly)
            Text("接收时，请对方选择以 Hinge 开头的设备。发送失败时可改用系统分享。",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val phones = sharedPhones(shortcuts, trusted)
        AppearanceSection("互传过的手机") {
            Text(if (phones.isEmpty()) "互传后可在这里管理系统分享快捷方式和自动接收。" else
                "快捷方式和自动接收可分别关闭。只有打开接收页或开启互传磁贴时，才会自动接收。",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            phones.forEach { device ->
                key(device.id) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PhoneIcon()
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(device.name, style = MaterialTheme.typography.titleMedium)
                                val duplicate = phones.count { it.name == device.name } > 1
                                Text((if (duplicate) "标识 ${device.id.take(12)} · " else "") +
                                    (if (device.autoReceive) "已开启自动接收" else "接收前每次询问"),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (device.shortcut) TextButton(onClick = {
                            scope.launch {
                                shortcuts = withContext(Dispatchers.IO) {
                                    model.phone.shortcuts.forget(device.id)
                                    model.phone.shortcuts.list()
                                }
                                failed = shortcuts.any { it.id == device.id }
                            }
                        }) { Text("从分享面板移除") }
                        if (device.autoReceive) TextButton(onClick = {
                            scope.launch {
                                failed = !withContext(Dispatchers.IO) { trust.forget(device.id) }
                                trusted = withContext(Dispatchers.IO) { trust.list() }
                            }
                        }) { Text("改为每次询问") }
                    }
                }
            }
            if (failed) Text("未能移除，请重试", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        }
    }
    if (prompt) AlertDialog(onDismissRequest = { prompt = false },
        title = { Text("开启互传联盟兼容？") },
        text = { Text("接收页和互传磁贴会向附近设备广播 Hinge 和设备简称。旧版设备的临时网络信息可能被附近的人看到，连接前会单独询问。系统互传没有 Hinge 核对码，每批文件都要当面确认来源。仅部分机型和协议版本可用。") },
        confirmButton = { TextButton(onClick = { preferences.enableAlliance(true); prompt = false }) { Text("开启") } },
        dismissButton = { TextButton(onClick = { prompt = false }) { Text("取消") } })
}

@Composable internal fun PhoneRadioPanel(
    model: HingeModel, receiving: Boolean, showHelp: Boolean, picked: ((RadioPeer?) -> Unit)? = null,
): Boolean {
    val context = model.activity
    val share = model.phone
    val options = share.preferences
    if (Build.VERSION.SDK_INT < 29 || !options.direct || !remember { context.canDirect() }) return false
    val permissions = remember(receiving) { radioPermissions(Build.VERSION.SDK_INT, receiving) }
    var revision by remember { mutableIntStateOf(0) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { revision++ }
    val allowed = remember(model.foreground, revision, receiving) { context.radioGranted(receiving) }
    var rows by remember { mutableStateOf(emptyList<RadioPeer>()) }
    var error by remember { mutableStateOf("") }
    val foreground = model.foreground
    val pin = share.pin
    LaunchedEffect(foreground, pin, allowed, revision, options.alliance, options.enhancedOnly) {
        rows = emptyList()
        error = ""
        if (!foreground) return@LaunchedEffect
        if (!allowed) {
            // Same-network discovery works without granting direct-connect permissions.
            return@LaunchedEffect
        }
        val owner = this
        try {
            if (receiving) {
                if (pin.isNotEmpty()) share.advertiseRadio(pin) { reason -> owner.launch { error = reason } }
            } else PhoneRadio(context).scan(options.alliance && share.shortcut == null) { list -> owner.launch { rows = list } }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            error = (e as? java.io.IOException)?.message ?: "蓝牙或 Wi-Fi 直连不可用，可使用同一 Wi-Fi"
        }
    }
    // An already-authorized scan remains active while troubleshooting controls are collapsed.
    if (!showHelp && !allowed) return false
    if (!showHelp && error.isNotEmpty()) {
        if (options.alliance) Text(error, color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium)
        return false
    }
    val nearby = rows.withoutDuplicates(share.targets)
    if (!allowed) {
        if (revision > 0) Text("未开启直连，仍可通过同一 Wi-Fi 互传。", style = MaterialTheme.typography.bodyMedium)
        Row {
            TextButton(onClick = { request.launch(permissions) }) {
                Text(if (revision == 0) "尝试附近直连" else "允许直连")
            }
            if (revision > 0) TextButton(onClick = { runCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + context.packageName)))
            } }) { Text("应用设置") }
        }
    } else if (error.isNotEmpty()) {
        Text(error, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row {
            TextButton(onClick = { revision++ }) { Text("重试蓝牙") }
            TextButton(onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }) {
                Text("蓝牙设置")
            }
        }
    } else if (receiving) {
        Text(if (options.alliance) "附近直连已开启 · 厂商互传（实验）" else "附近直连已开启，无需连接同一 Wi-Fi。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val direct = share.shortcut
    if (direct != null) {
        val match = if (allowed && foreground) rows.singleOrNull {
            it.kind == RadioKind.Hinge && direct.matches(it.token, it.hint)
        } else null
        LaunchedEffect(match) { picked?.invoke(match) }
    } else if (allowed && nearby.isNotEmpty()) {
        if (nearby.any { it.kind == RadioKind.Alliance } &&
            share.files.singleOrNull()?.let { PhoneSources.originalText(it) } != null) {
            Text("发给 Easy Share 时，短文字会随邀请交给对方应用，请先核对设备。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OriginalCard {
            nearby.forEach { row ->
                val hint = when (row.kind) {
                    RadioKind.Hinge -> "Wi-Fi 直连 · 设备码 " + row.token
                    RadioKind.Alliance -> "互传联盟 · 直连"
                    RadioKind.Wlan -> "互传联盟 · 同一 Wi-Fi"
                }
                val brand = allianceBrandName(row.brandId)?.takeUnless { row.label.contains(it, ignoreCase = true) }
                OriginalRow(row.label, if (brand == null) hint else "$hint · $brand", leading = { PhoneIcon() },
                    singleLineTitle = true, action = { if (row in rows) share.sendRadio(row) })
            }
        }
    }
    return direct == null && allowed && nearby.isNotEmpty()
}
