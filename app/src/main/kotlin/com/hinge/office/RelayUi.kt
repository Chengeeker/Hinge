@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.hinge.office

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import java.security.SecureRandom

@Composable fun RelaySettingsPage(model: HingeModel) {
    val settings = model.settings["cloudRelay"].asMap()
    var endpoint by remember(settings) { mutableStateOf(settings.text("endpoint")) }
    var key by remember(settings) { mutableStateOf(settings.text("relayEncryptionKey")) }
    var enabled by remember(settings) { mutableStateOf(settings["enabled"] == true) }
    var admin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var lastInviteBundle by remember { mutableStateOf("") }
    var showDeployDialog by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    val token = relayDeviceToken(settings, endpoint, key)
    val managedWorker = RelayDeploymentHelpers.extractManagedWorkerName(endpoint)
    val changed = token.isBlank() && settings.text("deviceToken").isNotBlank()
    fun values() = mapOf("endpoint" to endpoint.trim(), "deviceToken" to relayDeviceToken(settings, endpoint, key), "relayEncryptionKey" to key.trim(), "enabled" to enabled)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("统一自托管中转", style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(6.dp))
        Text(
            "优先使用局域网。统一 Hinge Relay 3.3 同时提供实时在线状态、公网桌面远控、加密文件中转与轻量网页管理面板。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(14.dp))
        HingeSettingsCard {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (token.isNotEmpty()) {
                    Text("已接入 Cloud Relay", style = MaterialTheme.typography.titleSmall)
                    val hostText = runCatching { java.net.URI(endpoint.trim()).host ?: endpoint.trim() }.getOrDefault(endpoint.trim())
                    if (hostText.isNotBlank()) {
                        Text(hostText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HingeFilledButton(enabled = !busy, onClick = {
                            model.run {
                                busy = true
                                status = "正在生成一次性授权码（10 分钟有效）…"
                                try {
                                    val (code, expiresAt) = Relay(values(), model.identity).createInvite()
                                    val json = org.json.JSONObject()
                                        .put("endpoint", endpoint.trim())
                                        .put("key", key.trim())
                                        .put("inviteCode", code)
                                        .put("expiresAt", expiresAt)
                                        .toString()
                                    val bundle = "hinge-relay-setup://v2/" + RelayCrypto.encode(json.toByteArray(Charsets.UTF_8))
                                    lastInviteBundle = bundle
                                    copyText(model, bundle)
                                    status = "已生成并复制一次性授权包（10 分钟有效、用完即废）。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    status = "生成授权包失败：${e.message}"
                                } finally { busy = false }
                            }
                        }) { Text("授权新设备") }
                        HingeOutlinedButton(enabled = !busy, onClick = {
                            model.run {
                                busy = true
                                status = "正在签发一次性网页登录票据…"
                                try {
                                    val ticket = Relay(values(), model.identity).createAdminWebTicket()
                                    val url = "${endpoint.trim().trimEnd('/')}/#ticket=${java.net.URLEncoder.encode(ticket, "UTF-8")}"
                                    model.activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                                    status = "已在浏览器免密打开 Relay 管理面板（无需输入部署 Token）。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    status = "打开管理面板失败：${e.message}"
                                } finally { busy = false }
                            }
                        }) { Text("打开管理面板") }
                        HingeOutlinedButton(enabled = !busy, onClick = {
                            model.run {
                                busy = true
                                status = "正在测试连接…"
                                try {
                                    val health = Relay(values(), model.identity).health(fast = true)
                                    val caps = if (health.capabilities.isNotEmpty()) " · ${health.capabilities.joinToString(", ")}" else ""
                                    status = "Hinge Relay ${health.version} · API v1 可用$caps。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    status = "测试失败：${e.message}"
                                } finally { busy = false }
                            }
                        }) { Text("测试连接") }
                        HingeOutlinedButton(enabled = !busy, onClick = { showDeployDialog = true }) {
                            Text(if (managedWorker != null) "原地升级" else "部署 Worker")
                        }
                    }
                } else {
                    Text("Cloudflare 一键部署或授权接入", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (managedWorker != null) "检测到现有 Worker：$managedWorker，可直接原地升级到 3.3（保留原地址、密钥、数据与已注册设备）。"
                        else "可一键部署到 Cloudflare，或在已接入设备上点击「授权新设备」后粘贴授权包直接接入。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HingeFilledButton(enabled = !busy, onClick = { showDeployDialog = true }) {
                            Text(if (managedWorker != null) "原地升级 / 部署 Worker" else "一键部署到 Cloudflare")
                        }
                        HingeOutlinedButton(enabled = !busy, onClick = {
                            val clip = model.activity.getSystemService(android.content.ClipboardManager::class.java)
                                ?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                            val imported = parseRelaySetupBundle(clip)
                            when (imported) {
                                is RelaySetupBundle.Invite -> {
                                    endpoint = imported.endpoint
                                    key = imported.key
                                    model.run {
                                        busy = true
                                        status = "已导入一次性授权包，正在接入中转服务…"
                                        try {
                                            val config = values()
                                            val issued = Relay(config, model.identity).registerWithInvite(imported.inviteCode)
                                            admin = ""
                                            model.saveSetting("cloudRelay", config + mapOf("deviceToken" to issued, "enabled" to true))
                                            status = "授权接入成功并已启用！"
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            status = "授权接入失败：${e.message}"
                                        } finally { busy = false }
                                    }
                                }
                                is RelaySetupBundle.Legacy -> {
                                    endpoint = imported.endpoint
                                    key = imported.key
                                    admin = imported.adminToken
                                    showAdvanced = true
                                    status = "已从剪贴板导入配置，请在下方高级配置中点击「注册此设备」。"
                                }
                                null -> {
                                    status = "剪贴板中没有有效的 Hinge Relay 授权包或导入包。"
                                }
                            }
                        }) { Text("粘贴授权包接入") }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        HingeSettingsCard { OriginalRow("启用 Cloud Relay", if (changed) "地址或密钥已更改，请重新注册此设备" else if (token.isNotEmpty()) "当前设备已注册，可在局域网不可用时使用" else "完成设备注册后才能发送或接收", trailing = { Switch(enabled, { enabled = it; model.run { model.saveSetting("cloudRelay", values()) } }, enabled = !busy) }) }
        Spacer(Modifier.height(8.dp))
        val presenceSubtitle = when {
            token.isEmpty() -> "注册后自动连接"
            !model.relayPresenceSupported -> "当前服务端未启用实时状态（升级到 Hinge Relay 3.3 即可开启）"
            model.relayPresenceConnected -> {
                val onlineCount = model.peerPresence.values.count { it.online }
                if (onlineCount > 0) "已连接 · $onlineCount 台受信任设备公网在线" else "已连接 · 等待对端上线"
            }
            else -> "正在连接实时状态通道…"
        }
        HingeSettingsCard { OriginalRow("实时状态通道", presenceSubtitle) }
        val trustedComputers = model.recentDevices.filter { WakeOnLan.trustedComputer(model.recentDevices, it.text("deviceId")) != null }
        if (trustedComputers.isNotEmpty() && token.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            HingeSettingsCard {
                trustedComputers.forEach { peer ->
                    val id = peer.text("deviceId")
                    val stateLabel = when (model.deviceReachability(id)) {
                        DeviceReachability.LAN_CONNECTED -> "局域网已连接"
                        DeviceReachability.RELAY_ONLINE -> "公网在线 · 未连局域网（开机运行中）"
                        DeviceReachability.OFFLINE -> "离线或休眠"
                    }
                    OriginalRow(connectedDeviceLabel(peer, trustedComputers), stateLabel)
                }
            }
        }
        if (lastInviteBundle.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            HingeSettingsCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("当前一次性授权包（10 分钟有效）", style = MaterialTheme.typography.titleSmall)
                    Text(lastInviteBundle, style = MaterialTheme.typography.bodySmall, maxLines = 4)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HingeFilledButton(onClick = { copyText(model, lastInviteBundle); status = "已再次复制授权包。" }) { Text("再次复制") }
                        TextButton(onClick = { lastInviteBundle = "" }) { Text("隐藏") }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        HingeSettingsCard {
            OriginalRow(
                "高级：手动配置（Docker / Node.js / 密钥管理）",
                if (showAdvanced) "点击收起" else "展开查看地址、密钥与部署 Token",
                onClick = { showAdvanced = !showAdvanced },
            )
            if (showAdvanced) {
                Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HingeTextField(endpoint, { endpoint = it; admin = ""; status = "" }, enabled = !busy, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri), label = { Text("Relay 地址") }, placeholder = { Text("https://relay.example.com") }, modifier = Modifier.fillMaxWidth())
                    HingeTextField(key, { key = it; status = "" }, enabled = !busy, label = { Text("Relay 加密密钥") }, supportingText = { Text("两台已信任设备必须使用同一密钥；密钥不会上传到中转服务。") }, modifier = Modifier.fillMaxWidth())
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HingeOutlinedButton(onClick = { key = RelayCrypto.encode(ByteArray(32).also { SecureRandom().nextBytes(it) }); status = "已生成新密钥。请在两台已信任设备上使用同一密钥后再注册。" }, enabled = !busy) { HIcon("Icons.refresh"); Spacer(Modifier.width(8.dp)); Text("生成密钥") }
                        HingeOutlinedButton(onClick = { if (key.isNotBlank()) { copyText(model, key); status = "Relay 密钥已复制到系统剪贴板。" } }) { HIcon("Icons.copy"); Spacer(Modifier.width(8.dp)); Text("复制密钥") }
                    }
                    HingeTextField(admin, { admin = it }, enabled = !busy, label = { Text("部署 Token（仅注册时使用）") }, supportingText = { Text("仅用于注册，注册后使用设备令牌。") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HingeFilledButton(enabled = !busy, onClick = {
                            model.run {
                                busy = true
                                status = "正在连接中转服务并注册…"
                                try {
                                    require(endpoint.isNotBlank() && admin.isNotBlank() && key.isNotBlank()) {
                                        "注册前请填写 Relay 地址、部署 Token 和 Relay 密钥。"
                                    }
                                    val config = values()
                                    val issued = Relay(config, model.identity).register(admin)
                                    admin = ""
                                    model.saveSetting("cloudRelay", config + mapOf("deviceToken" to issued, "enabled" to true))
                                    status = "设备已注册，部署 Token 已从输入框清除。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    status = "注册失败：${e.message}"
                                } finally { busy = false }
                            }
                        }) {
                            HIcon("Icons.app_registration")
                            Spacer(Modifier.width(8.dp))
                            Text(if (token.isEmpty()) "注册此设备" else "重新注册此设备")
                        }
                        HingeOutlinedButton(enabled = !busy, onClick = {
                            model.run {
                                val needsRegistration = changed
                                model.saveSetting("cloudRelay", values())
                                status = if (needsRegistration) "配置已保存。请重新注册此设备。" else "Cloud Relay 配置已保存。"
                            }
                        }) { Text("保存配置") }
                    }
                }
            }
        }
        if (busy) {
            Spacer(Modifier.height(16.dp))
            HingeLinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (status.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text(status)
        }
        if (model.relayStatus.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(model.relayStatus, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(20.dp))
        Text("中断后重新发送相同文件可继续上传。实时通道连通后新文件会立即唤醒拉取；离线时最长每 5 分钟轮询一次。")
    }
    if (showDeployDialog) {
        val saved = remember { CloudflareDeployCredentialStore.load(model.activity) }
        var cfAccount by remember { mutableStateOf(saved.first) }
        var cfToken by remember { mutableStateOf(saved.second) }
        var showCfToken by remember { mutableStateOf(false) }
        var rememberCreds by remember { mutableStateOf(true) }
        val ready = cfAccount.isNotBlank() && cfToken.isNotBlank()
        AlertDialog(
            onDismissRequest = { if (!busy) showDeployDialog = false },
            title = { Text(if (managedWorker != null) "升级或部署统一 Relay" else "一键部署统一 Relay") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        if (managedWorker != null) "原地升级 $managedWorker 会保留原地址、R2 数据、加密密钥和已注册设备。"
                        else "将在你的 Cloudflare 账户自动创建私有 R2 存储桶和统一 Worker（需授权 Workers Scripts 与 R2 Storage 编辑权限）。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    HingeTextField(cfAccount, { cfAccount = it }, label = { Text("账户 ID 或控制台地址") }, maxLines = 2, modifier = Modifier.fillMaxWidth())
                    HingeTextField(
                        cfToken,
                        { cfToken = it },
                        label = { Text("Cloudflare API 令牌") },
                        visualTransformation = if (showCfToken) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showCfToken = !showCfToken }) {
                                Text(if (showCfToken) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium)
                            }
                        },
                        maxLines = if (showCfToken) 3 else 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (cfToken.isNotBlank()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                copyText(model, cfToken)
                                status = "已复制 Cloudflare API 令牌（请妥善保管）。"
                            }) { Text("复制 API 令牌") }
                            if (cfAccount.isNotBlank()) {
                                TextButton(onClick = {
                                    copyText(model, cfAccount)
                                    status = "已复制 Cloudflare 账户 ID。"
                                }) { Text("复制账户 ID") }
                            }
                        }
                    }
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked = rememberCreds, onCheckedChange = { rememberCreds = it })
                        Text("记住凭据（AndroidKeyStore 加密）", style = MaterialTheme.typography.bodySmall)
                    }
                    if (saved.first.isNotBlank() || saved.second.isNotBlank()) {
                        TextButton(onClick = {
                            CloudflareDeployCredentialStore.clear(model.activity)
                            cfAccount = ""
                            cfToken = ""
                        }) { Text("清除已保存凭据") }
                    }
                }
            },
            confirmButton = {
                HingeFilledButton(enabled = ready && !busy, onClick = {
                    showDeployDialog = false
                    model.run {
                        busy = true
                        try {
                            if (rememberCreds) CloudflareDeployCredentialStore.save(model.activity, cfAccount, cfToken)
                            else CloudflareDeployCredentialStore.clear(model.activity)
                            val deployer = CloudflareRelayDeployer()
                            val report: (String) -> Unit = { msg -> model.activity.runOnUiThread { status = msg } }
                            if (managedWorker != null) {
                                deployer.upgrade(model.activity, cfAccount, cfToken, managedWorker, report)
                                status = "已原地升级 $managedWorker 到最新版（含轻量网页管理页）。"
                            } else {
                                val res = deployer.deploy(model.activity, cfAccount, cfToken, report)
                                status = "正在自动注册本机…"
                                val cfg = mapOf("endpoint" to res.endpoint, "deviceToken" to "", "relayEncryptionKey" to res.encryptionKey, "enabled" to true)
                                val issued = Relay(cfg, model.identity).register(res.adminToken)
                                endpoint = res.endpoint
                                key = res.encryptionKey
                                model.saveSetting("cloudRelay", cfg + ("deviceToken" to issued))
                                status = "部署并注册成功！可点「授权新设备」接入电脑。"
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            status = "操作失败：${e.message}"
                        } finally { busy = false }
                    }
                }) { Text(if (managedWorker != null) "原地升级" else "部署并注册") }
            },
            dismissButton = { TextButton(onClick = { showDeployDialog = false }) { Text("取消") } },
        )
    }
}

internal sealed interface RelaySetupBundle {
    data class Invite(val endpoint: String, val key: String, val inviteCode: String, val expiresAt: Long) : RelaySetupBundle
    data class Legacy(val endpoint: String, val key: String, val adminToken: String) : RelaySetupBundle
}

internal fun parseRelaySetupBundle(raw: String): RelaySetupBundle? {
    val v2Prefix = "hinge-relay-setup://v2/"
    if (raw.startsWith(v2Prefix)) {
        return runCatching {
            val json = org.json.JSONObject(String(RelayCrypto.decode(raw.removePrefix(v2Prefix)), Charsets.UTF_8))
            val ep = relayEndpoint(json.getString("endpoint"))
            val k = json.getString("key").trim().also { RelayCrypto.key(it) }
            val code = json.getString("inviteCode").trim().also { require(it.length >= 32) }
            val exp = json.optLong("expiresAt", 0L)
            RelaySetupBundle.Invite(ep, k, code, exp)
        }.getOrNull()
    }
    val v1Prefix = "hinge-relay-setup://v1/"
    if (raw.startsWith(v1Prefix)) {
        return runCatching {
            val json = org.json.JSONObject(String(RelayCrypto.decode(raw.removePrefix(v1Prefix)), Charsets.UTF_8))
            val ep = relayEndpoint(json.getString("endpoint"))
            val k = json.getString("key").trim().also { RelayCrypto.key(it) }
            val adm = json.getString("adminToken").trim().also { require(it.length >= 8) }
            RelaySetupBundle.Legacy(ep, k, adm)
        }.getOrNull()
    }
    return null
}
