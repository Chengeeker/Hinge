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
    var mac by mutableStateOf("")
    fun enableDirect(enabled: Boolean) {
        direct = enabled
        if (!enabled) enableAlliance(false)
        store.edit().putBoolean("direct", enabled).apply()
    }
    fun enableAlliance(enabled: Boolean) {
        alliance = direct && enabled
        if (!alliance) mac = ""
        store.edit().putBoolean("alliance", alliance).apply()
    }
    fun firstRequest(receive: Boolean): Boolean {
        val key = if (receive) "askedReceive" else "askedSend"
        if (store.getBoolean(key, false)) return false
        store.edit().putBoolean(key, true).apply()
        return true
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
    var showAddress by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(model.phone.stage) {
        trusted = withContext(Dispatchers.IO) { trust.list() }
        shortcuts = withContext(Dispatchers.IO) { model.phone.shortcuts.list() }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)) {
        AppearanceSection("附近的手机") {
            AppearanceToggle("蓝牙发现与 Wi-Fi 直连", "bluetooth", capable && preferences.direct,
                if (capable) "在发送或接收页自动查找附近手机。无需连接同一 Wi-Fi。"
                else "需要 Android 10 及以上、低功耗蓝牙和 Wi-Fi 直连。仍可使用同一 Wi-Fi 传输。",
                enabled = capable, change = preferences::enableDirect)
            AppearanceToggle("允许陌生设备发现", "visibility", capable && preferences.alliance,
                "额外开启互传联盟实验通道。仅在接收页可见，陌生设备发送的每一批都要确认。",
                enabled = capable && preferences.direct) {
                if (it) prompt = true else preferences.enableAlliance(false)
            }
        }
        if (preferences.alliance && capable) AppearanceSection("互传联盟 · 实验功能") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("对方使用系统互传时，请找名称以 Hinge 开头的设备。部分机型仅支持接收，或需要同一 Wi-Fi。")
                TextButton(onClick = { showAddress = !showAddress }) {
                    Text(if (showAddress) "收起" else "旧版互传发送设置")
                }
                if (showAddress) {
                    Text("仅当系统隐藏本机 Wi-Fi 直连地址时，才需要填写本机当前 P2P 地址。退出应用进程后清除。",
                        style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(preferences.mac, { preferences.mac = it.trim().take(17) },
                        label = { Text("本机 P2P MAC 地址") }, singleLine = true,
                        isError = preferences.mac.isNotEmpty() && !PhoneRadioFrame.realAddress(preferences.mac),
                        modifier = Modifier.fillMaxWidth())
                }
            }
        }
        if (shortcuts.isNotEmpty()) AppearanceSection("系统分享面板") {
            Text("最近互传过的手机可直接出现在分享面板。系统决定展示顺序，移除快捷目标不会影响信任设置。",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            shortcuts.forEach { device ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    PhoneIcon()
                    Text(device.name, Modifier.weight(1f).padding(horizontal = 12.dp))
                    TextButton(onClick = {
                        scope.launch {
                            shortcuts = withContext(Dispatchers.IO) {
                                model.phone.shortcuts.forget(device.id)
                                model.phone.shortcuts.list()
                            }
                        }
                    }) { Text("移除目标") }
                }
            }
        }
        AppearanceSection("免确认接收") {
            Text("仅在接收页打开时生效。首次收件时核对两边数字，勾选信任即可。移除后下次会重新询问。",
                modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            if (trusted.isEmpty()) Text("暂无可信手机", Modifier.padding(start = 16.dp, bottom = 16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            trusted.forEach { item ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.name, style = MaterialTheme.typography.titleMedium)
                        Text("密钥 " + item.id.take(12), style = MaterialTheme.typography.bodyMedium)
                    }
                    TextButton(onClick = {
                        scope.launch {
                            failed = !withContext(Dispatchers.IO) { trust.forget(item.id) }
                            trusted = withContext(Dispatchers.IO) { trust.list() }
                        }
                    }) { Text("移除") }
                }
            }
            if (failed) Text("未能移除，请重试", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        }
    }
    if (prompt) AlertDialog(onDismissRequest = { prompt = false },
        title = { Text("开启互传联盟兼容？") },
        text = { Text("接收页会向附近设备广播 Hinge 和设备简称，并尝试加入对方的临时直连组。系统互传没有 Hinge 核对码，请当面确认来源。仅部分机型和协议版本可用。") },
        confirmButton = { TextButton(onClick = { preferences.enableAlliance(true); prompt = false }) { Text("开启") } },
        dismissButton = { TextButton(onClick = { prompt = false }) { Text("取消") } })
}

@Composable internal fun PhoneRadioPanel(model: HingeModel, receiving: Boolean, picked: ((RadioPeer?) -> Unit)? = null): Boolean {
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
    LaunchedEffect(foreground, pin, allowed, revision, options.alliance) {
        rows = emptyList()
        error = ""
        if (!foreground) return@LaunchedEffect
        if (!allowed) {
            if (options.firstRequest(receiving)) request.launch(permissions)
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
    val nearby = rows.filterNot { peer ->
        when (peer.kind) {
            RadioKind.Hinge -> share.targets.any { it.pin.startsWith(peer.token) }
            RadioKind.Alliance -> rows.any {
                it.kind == RadioKind.Hinge && PhoneRadioFrame.sameAdvertisement(peer.token, peer.label, it.token, it.label)
            }
            RadioKind.Wlan -> false
        }
    }
    if (!allowed) {
        Text("允许附近设备权限后，两台手机无需连接同一 Wi-Fi。", style = MaterialTheme.typography.bodyMedium)
        Row {
            TextButton(onClick = { request.launch(permissions) }) { Text("允许直连") }
            TextButton(onClick = { runCatching {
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
        Text(if (options.alliance) "蓝牙直连已开启 · 互传联盟可见" else "蓝牙直连已开启，无需连接同一 Wi-Fi。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val direct = share.shortcut
    if (direct != null) {
        val match = if (allowed && foreground) rows.singleOrNull {
            it.kind == RadioKind.Hinge && direct.matches(it.token, it.hint)
        } else null
        LaunchedEffect(match) { picked?.invoke(match) }
    } else if (allowed && nearby.isNotEmpty()) OriginalCard {
        nearby.forEach { row ->
            val hint = when (row.kind) {
                RadioKind.Hinge -> "Wi-Fi 直连 · 设备码 " + row.token
                RadioKind.Alliance -> "互传联盟 · 直连"
                RadioKind.Wlan -> "互传联盟 · 同一 Wi-Fi"
            }
            OriginalRow(row.label, hint, leading = { PhoneIcon() },
                singleLineTitle = true, action = { if (row in rows) share.sendRadio(row) })
        }
    }
    return direct == null && allowed && nearby.isNotEmpty()
}
