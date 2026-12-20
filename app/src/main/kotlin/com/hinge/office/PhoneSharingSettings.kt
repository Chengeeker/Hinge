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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal fun directAddressInput(raw: String): String {
    val text = raw.trim().replace('：', ':').replace('-', ':')
    if (text.matches(Regex("[0-9a-fA-F]{12}"))) return text.chunked(2).joinToString(":")
    return text
}

internal class PhonePreferences(context: Context) {
    private val store = context.getSharedPreferences("phone_direct", Context.MODE_PRIVATE)
    var direct by mutableStateOf(store.getBoolean("direct", true))
        private set
    var alliance by mutableStateOf(direct && store.getBoolean("alliance", false))
        private set
    var enhancedOnly by mutableStateOf(alliance && store.getBoolean("enhanced_only", false))
        private set
    var autoAddress by mutableStateOf(alliance && store.getBoolean("auto_address", false))
        private set
    var mac by mutableStateOf("")

    fun enableEnhancedOnly(enabled: Boolean) {
        val next = alliance && enabled
        if (next != enhancedOnly) PhoneTileSession.stopWaiting()
        enhancedOnly = next
        store.edit().putBoolean("enhanced_only", next).apply()
    }

    fun enableAutoAddress(enabled: Boolean) {
        autoAddress = alliance && enabled
        if (autoAddress) mac = ""
        store.edit().putBoolean("auto_address", autoAddress).apply()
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
        if (!alliance) {
            mac = ""
            enableAutoAddress(false)
            enableEnhancedOnly(false)
        }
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

@Composable internal fun DirectAddressField(address: String, change: (String) -> Unit) {
    // This temporary identifier is not a login. Some OEMs otherwise put a
    // password-save dialog over the system Bluetooth consent sheet.
    // AndroidComposeView re-enables autofill on itself when text semantics
    // change. Exclude its Compose host while the temporary editor is mounted.
    val editor = LocalView.current
    val view = editor.parent as? androidx.compose.ui.platform.AbstractComposeView ?: editor
    val autofill = LocalAutofillManager.current
    if (Build.VERSION.SDK_INT >= 26) {
        DisposableEffect(view, autofill) {
            val previous = view.importantForAutofill
            view.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            onDispose {
                runCatching { autofill?.cancel() }
                view.importantForAutofill = previous
            }
        }
    }
    val complete = address.count { it != ':' } >= 12
    val invalid = complete && directOwnerMac(address) == null
    OutlinedTextField(address, { value ->
        directAddressInput(value).takeIf { it.length <= 17 && it.all { c -> c in "0123456789abcdefABCDEF:" } }
            ?.let(change)
    }, label = { Text("本机 P2P MAC 地址") }, singleLine = true,
        // Some OPPO IMEs compose or drop hex digits in URI mode. Disable predictions
        // while leaving the displayed value visible for a final check.
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        supportingText = {
            Text(if (invalid) "请核对本机当前的直连地址" else "输入 12 位数字或字母 A–F，可省略冒号")
        },
        trailingIcon = {
            if (address.isNotEmpty()) TextButton(onClick = { change("") }) { Text("清空") }
        },
        isError = invalid,
        modifier = Modifier.fillMaxWidth())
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
        PhoneTileSettings(model)
        AppearanceSection("附近的手机") {
            PhoneAllianceProfileSettings(model.phone.profile, model.phone.defaultName)
            AppearanceToggle("蓝牙发现与 Wi-Fi 直连", "bluetooth", capable && preferences.direct,
                if (capable) "在发送、接收或开启互传磁贴时查找附近手机。无需连接同一 Wi-Fi。"
                else "需要 Android 10 及以上、低功耗蓝牙和 Wi-Fi 直连。仍可使用同一 Wi-Fi 传输。",
                enabled = capable, change = preferences::enableDirect)
            AppearanceToggle("兼容厂商互传（实验）", "visibility", capable && preferences.alliance,
                "开启后也能尝试与部分厂商的系统互传，每批需手动确认。关闭后，开启附近接收时其他 Hinge 用户仍可发现你。",
                enabled = capable && preferences.direct) {
                if (it) prompt = true else preferences.enableAlliance(false)
            }
        }
        if (preferences.alliance && capable) AppearanceSection("互传联盟 · 实验功能") {
            AppearanceToggle("仅接收增强互传", "lock", preferences.enhancedOnly,
                "只接受支持会话校验的 Easy Share 等设备。部分手机自带互传将无法发来文件，Hinge 间收发不受影响。",
                change = preferences::enableEnhancedOnly)
            val manager = remember(model.foreground) { DirectAddressAccess.manager(model.activity) }
            var busy by remember { mutableStateOf(false) }
            var problem by remember { mutableStateOf<String?>(null) }
            if (manager != null || preferences.autoAddress) {
                val owner = manager ?: "Stellar 或 Shizuku"
                AppearanceToggle("自动获取直连地址", "wifi", preferences.autoAddress,
                    if (busy) "正在等待 $owner 授权…"
                    else if (preferences.autoAddress) "发送给需要地址的系统互传设备时，优先使用系统提供的地址。授权可在 $owner 中撤销。"
                    else "可选。部分系统互传需要真实直连地址。$owner 授权可执行调试命令，Hinge 只读取本次地址，不保存。",
                    enabled = !busy) { enable ->
                    problem = null
                    if (!enable) preferences.enableAutoAddress(false)
                    else if (manager != null) {
                        busy = true
                        scope.launch {
                            try {
                                problem = DirectAddressAccess.authorize(manager)
                                if (problem == null) preferences.enableAutoAddress(true)
                            } finally { busy = false }
                        }
                    }
                }
                problem?.let { Text(it, Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("在对方的系统互传里找 Hinge 开头的设备。发送时会尝试按网络名连接，不支持时可用系统分享。")
                TextButton(onClick = { showAddress = !showAddress }) {
                    Text(if (showAddress) "收起" else "手动填写直连地址")
                }
                if (showAddress) {
                    Text("仅在自动获取不可用时填写本机当前的 P2P 地址。手动填写优先，退出应用进程后清除。",
                        style = MaterialTheme.typography.bodyMedium)
                    DirectAddressField(preferences.mac) { preferences.mac = it }
                }
            }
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
