package com.hinge.office

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.LineBreak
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

@Composable
internal fun PhoneSettingsRow(title: String, icon: String, summary: String, modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null) {
    val row = if (onClick == null) modifier
        else modifier.clickable(role = Role.Button, onClick = appearanceAction(onClick))
    AppearanceRow(title, row.padding(vertical = 3.dp), summary,
        leading = { AppearanceGlyph(icon, MaterialTheme.colorScheme.primary) },
        trailing = if (onClick == null) null else {
            { AppearanceGlyph("chevron_right", MaterialTheme.colorScheme.onSurfaceVariant, 20) }
        })
}

@Composable internal fun PhoneSharingSettings(model: HingeModel) {
    // Keep wrapped labels balanced on narrow screens without reducing the user's font size.
    val type = MaterialTheme.typography
    MaterialTheme(typography = type.copy(
        titleMedium = type.titleMedium.copy(lineBreak = LineBreak.Heading),
        bodyLarge = type.bodyLarge.copy(lineBreak = LineBreak.Heading)
    )) { PhoneSharingOptions(model) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun PhoneSharingOptions(model: HingeModel) {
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
            AppearanceToggle("附近直连", "bluetooth", capable && preferences.direct,
                if (capable) "无需连接同一 Wi-Fi" else "此设备仅支持同一 Wi-Fi 互传",
                enabled = capable, muted = !capable, change = preferences::enableDirect)
        }
        if (capable) AppearanceSection("厂商互传（实验）") {
            AppearanceToggle("兼容系统互传", "visibility", preferences.alliance,
                if (preferences.direct) "每批文件都需确认" else "请先开启附近直连",
                enabled = preferences.direct, muted = !preferences.direct) {
                if (it) prompt = true else preferences.enableAlliance(false)
            }
            if (preferences.alliance) AppearanceToggle("仅接收增强互传", "lock", preferences.enhancedOnly,
                "拒绝无会话校验的邀请", change = preferences::enableEnhancedOnly)
        }
        val phones = sharedPhones(shortcuts, trusted)
        if (phones.isNotEmpty() || failed) AppearanceSection("互传过的手机") {
            phones.forEach { device ->
                key(device.id) {
                    val duplicate = phones.count { it.name == device.name } > 1
                    val identity = if (duplicate) "标识 ${device.id.take(12)} · " else ""
                    val reception = if (device.autoReceive) "解锁且等待收件时自动接收" else "接收前每次询问"
                    PhoneSettingsRow(device.name, "phone_android", identity + reception)
                    FlowRow(Modifier.fillMaxWidth().padding(start = 44.dp, end = 4.dp, bottom = 4.dp)) {
                        if (device.shortcut) TextButton(onClick = appearanceAction {
                            scope.launch {
                                shortcuts = withContext(Dispatchers.IO) {
                                    model.phone.shortcuts.forget(device.id)
                                    model.phone.shortcuts.list()
                                }
                                failed = shortcuts.any { it.id == device.id }
                            }
                        }) { Text("从分享面板移除") }
                        if (device.autoReceive) TextButton(onClick = appearanceAction {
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
        title = { Text("兼容系统互传？") },
        text = {
            Text("仅支持部分机型。打开接收页或启用磁贴后，附近设备可看到以 Hinge 开头的设备简称。\n\n" +
                "旧版设备的临时网络信息可能被附近的人看到，连接前会单独询问。系统互传没有 Hinge 核对码，每批文件都要当面确认来源。",
                Modifier.verticalScroll(rememberScrollState()))
        },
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
        SegmentedSettingsSurface(color = MaterialTheme.colorScheme.surfaceContainer, outerRadius = 20.dp) {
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
