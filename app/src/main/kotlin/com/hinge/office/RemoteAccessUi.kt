@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.hinge.office

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.util.UUID

@Composable
internal fun WakeComputerButton(model: HingeModel, peer: Map<String, Any?>) {
    val id = peer.text("deviceId")
    var editing by remember(id) { mutableStateOf(false) }
    HingeTonalButton(onClick = { editing = true }) { Text("远程开机") }
    if (editing) {
        BasicAlertDialog(onDismissRequest = { editing = false }) {
            WakeComputerForm(peer.text("name"), model.wakeMac(id), model.wakeAddress(id),
                dismiss = { editing = false }, send = { mac, address ->
                    editing = false
                    model.wakeComputer(id, mac, address)
                })
        }
    }
}

@Composable
private fun AccessForm(title: String, action: String, dismiss: () -> Unit,
                       confirm: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.widthIn(max = 560.dp).fillMaxWidth().hingeWindowTapFeedback(), shape = AlertDialogDefaults.shape,
        color = AlertDialogDefaults.containerColor) {
        Column(Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, style = MaterialTheme.typography.headlineSmall)
                ProvideTextStyle(MaterialTheme.typography.bodyMedium) { content() }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = dismiss) { Text("取消") }
                HingeFilledButton(onClick = confirm) { Text(action) }
            }
        }
    }
}

@Composable
internal fun WakeComputerForm(name: String, savedMac: String, savedIp: String, dismiss: () -> Unit,
                               send: (String, String) -> Unit) {
    var mac by remember { mutableStateOf(savedMac) }
    var address by remember { mutableStateOf(savedIp) }
    var validate by remember { mutableStateOf(false) }
    val validMac = WakeOnLan.normalizeMac(mac) != null
    val validIp = WakeOnLan.isLanAddress(address)
    AccessForm("局域网开机", "发送开机请求", dismiss, confirm = {
        validate = true
        if (validMac && validIp) send(mac.trim(), address.trim())
    }) {
        Text(name, style = MaterialTheme.typography.titleMedium)
        Text("手机需连接同一局域网。电脑要接网线、保持供电，并在 BIOS 和网卡设置中启用网络唤醒。完全关机后能否唤醒取决于硬件和快速启动设置。")
        HingeTextField(mac, { mac = it.take(24) }, Modifier.fillMaxWidth(), label = { Text("有线网卡 MAC 地址") },
            placeholder = { Text("00:11:22:33:44:55") }, maxLines = 1, isError = validate && !validMac)
        if (validate && !validMac) Text("请填写有效的 12 位网卡地址", color = MaterialTheme.colorScheme.error)
        PrivateAddressField(address, { address = it }, validate && !validIp)
        Text("可在电脑运行 ipconfig /all 查看以太网的物理地址和 IPv4。新版两端在局域网完成桌面控制后会自动填写可用地址。", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PrivateAddressField(address: String, update: (String) -> Unit, invalid: Boolean) {
    HingeTextField(address, { update(it.take(32)) }, Modifier.fillMaxWidth(), label = { Text("电脑私网 IPv4") },
        placeholder = { Text("192.168.1.100") }, maxLines = 1, isError = invalid,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii))
    if (invalid) Text("请输入私有 IPv4 地址，不含端口或 /32", color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun TunnelSettings(model: HingeModel, active: Boolean, open: (String) -> Unit) {
    val context = model.activity
    var usage by remember { mutableStateOf(TunnelTraffic.read(context)) }
    var editing by remember { mutableStateOf(false) }
    var choice by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var useWarp by remember { mutableStateOf(false) }
    val computers = model.recentDevices.filter { WakeOnLan.trustedComputer(model.recentDevices, it.text("deviceId")) != null }
    val configured = remember(active, model.foreground, computers) {
        computers.map { it.text("deviceId") }.filter { DesktopRelayStore.configured(context, it) }.toSet()
    }
    val enabled = model.settings["phoneRemoteControlEnabled"] == true
    LaunchedEffect(active, model.foreground) {
        if (active && model.foreground) {
            usage = TunnelTraffic.read(context)
            // A closing desktop session finishes its last byte count off the UI thread.
            delay(1200)
            usage = TunnelTraffic.read(context)
        }
    }
    OriginalPage(topPadding = 12.dp) {
        val devices: @Composable () -> Unit = {
            RelayComputers(enabled, computers, configured) { useWarp = false; choice = it }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 720.dp) Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(Modifier.weight(1f)) { devices() }
                Column(Modifier.weight(1f)) { TrafficSummary(usage) { editing = true } }
            } else Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                devices()
                TrafficSummary(usage) { editing = true }
            }
        }
        Spacer(Modifier.height(16.dp))
        HingeSettingsCard {
            OriginalRow("高级连接", if (advanced) "收起私网设置" else "使用已有的私网路由",
                "Icons.vpn_lock", action = { advanced = !advanced }, trailing = {
                    HIcon(if (advanced) "Symbols.expand_less_rounded" else "Symbols.expand_more_rounded")
                })
            if (advanced) {
                if (enabled) computers.forEach { peer ->
                    val id = peer.text("deviceId")
                    OriginalRow(connectedDeviceLabel(peer, computers), TunnelTraffic.address(context, id)
                        .ifBlank { model.wakeAddress(id) }.ifBlank { "填写 Tunnel 私网地址" },
                        "Icons.computer_outlined", action = { useWarp = true; choice = id }, singleLineTitle = true)
                }
                TunnelSetupGuide()
            }
        }
    }
    if (editing) BudgetDialog(usage.budget, { editing = false }) {
        TunnelTraffic.configure(context, it)
        usage = TunnelTraffic.read(context)
        editing = false
    }
    val peer = computers.firstOrNull { it.text("deviceId") == choice }
    if (peer != null && enabled && active) {
        BasicAlertDialog(onDismissRequest = { choice = "" }) {
            TunnelConfirmForm(connectedDeviceLabel(peer, computers),
                if (useWarp) TunnelTraffic.address(context, choice).ifBlank { model.wakeAddress(choice) } else null,
                usage, dismiss = { choice = "" }) { host ->
                val route = if (useWarp) TunnelRoute.select(context, host) else TunnelRoute.relay(context, choice)
                model.selectedPeer = peer + mapOf("remoteAddress" to route.host, "tunnel" to route,
                    "connectionId" to "tunnel-${UUID.randomUUID()}")
                model.desktop = emptyMap()
                choice = ""
                open("电脑桌面")
            }
        }
    }
}

@Composable
internal fun RelayComputers(enabled: Boolean, computers: List<Map<String, Any?>>, configured: Set<String>,
                            select: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("选择电脑", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
        HingeSettingsCard {
            when {
                !enabled -> OriginalRow("未启用手机远控", "请返回上一页开启「启用手机远控电脑」。")
                computers.isEmpty() -> OriginalRow("还没有已配对的电脑", "请先在局域网打开电脑桌面，在两端核对身份码。")
                else -> computers.sortedByDescending { it.text("deviceId") in configured }.forEach { peer ->
                    val id = peer.text("deviceId")
                    val ready = id in configured
                    OriginalRow(connectedDeviceLabel(peer, computers),
                        if (ready) "已同步公网配置 · 点击连接" else "等待同步公网配置",
                        "Icons.computer_outlined", singleLineTitle = true,
                        iconColor = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        action = if (ready) ({ select(id) }) else null)
                }
            }
        }
        Text(if (configured.isEmpty() || configured.size < computers.size)
            "首次使用时，两端配置同一个 Cloud Relay 并在 Windows 端开启「公网远控」，然后在同一局域网打开一次电脑桌面自动同步配置。"
        else "连接时，电脑需保持开机并运行 Hinge。更换中继后，请在局域网重新打开一次电脑桌面。",
            Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun TrafficSummary(usage: TunnelUsage, edit: () -> Unit) {
    HingeSettingsCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${usage.month.monthValue} 月 · 本机公网远控", style = MaterialTheme.typography.titleMedium)
            Text(trafficSize(usage.used), style = MaterialTheme.typography.headlineMedium)
            if (usage.budget > 0) {
                LinearProgressIndicator(progress = { usage.fraction }, modifier = Modifier.fillMaxWidth())
                Text("月预算 ${trafficSize(usage.budget)} · 剩余 ${trafficSize(usage.remaining)}")
                if (usage.overBudget) Text("已达月预算，继续使用会消耗流量", color = MaterialTheme.colorScheme.error)
            }
            Text("按本机自然月估算双向数据，不含网络封装开销。个人预算仅作提醒，与云服务的免费额度分开计算。", style = MaterialTheme.typography.bodySmall)
            HingeOutlinedButton(onClick = edit) { Text(if (usage.budget > 0) "调整月预算" else "设置月预算") }
        }
    }
}

@Composable
private fun BudgetDialog(budget: Long, dismiss: () -> Unit, save: (Long) -> Unit) {
    var value by remember { mutableStateOf(if (budget == 0L) "" else (budget / GB).toString()) }
    val limit = if (value.isBlank()) 0L else value.toLongOrNull()?.takeIf { it in 1..99999 }
    AlertDialog(onDismissRequest = dismiss, title = { Text("每月流量预算") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            HingeTextField(value, { value = it.take(6) }, label = { Text("预算（GB）") }, maxLines = 1,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = limit == null,
                supportingText = { Text("填写 1 至 99999 的整数，留空取消。达到预算后仅提醒，不自动断开。") })
        }
    }, confirmButton = { HingeFilledButton(enabled = limit != null, onClick = { limit?.let { save(it * GB) } }) { Text("保存") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
internal fun TunnelConfirmForm(name: String, initialAddress: String?, usage: TunnelUsage,
                           dismiss: () -> Unit, connect: (String) -> Unit) {
    val relay = initialAddress == null
    var address by remember { mutableStateOf(initialAddress.orEmpty()) }
    var error by remember { mutableStateOf("") }
    var validate by remember { mutableStateOf(false) }
    val valid = relay || WakeOnLan.isLanAddress(address)
    AccessForm("公网远控会消耗流量", "继续连接", dismiss, confirm = {
        validate = true
        if (valid) try { connect(address.trim()) }
        catch (failure: Exception) { error = failure.message ?: "请检查公网配置后重试" }
    }) {
        Text(name, style = MaterialTheme.typography.titleMedium)
        Text("默认省流档 2 Mbps，纯视频约 0.9 GB/小时。开启声音或提高画质会增加用量，运营商可能收费。")
        if (usage.budget > 0) Text(if (usage.overBudget) "已达本月预算，继续连接将超出预算" else "本月预算剩余 ${trafficSize(usage.remaining)}",
            color = if (usage.overBudget) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        if (relay) {
            Text("将通过电脑端配置的中继连接，画面和操作全程加密。云服务免费计划有使用限制，达到上限后可能断开。", style = MaterialTheme.typography.bodySmall)
        } else {
            Text("请确认已连接自己的 Cloudflare One（WARP）。Hinge 使用系统 VPN 路由，无法核实服务商。", style = MaterialTheme.typography.bodySmall)
            PrivateAddressField(address, { address = it; error = "" }, validate && !valid)
        }
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun TunnelSetupGuide() {
    val uri = LocalUriHandler.current
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Cloudflare Tunnel 与 WARP", style = MaterialTheme.typography.titleMedium)
        Text("1. 在同一局域网打开电脑桌面，核对两端身份码。电脑端开启桌面共享和「允许通过私网隧道远控」。")
        Text("2. 在自己的 Cloudflare Zero Trust 免费计划中创建 Tunnel，在电脑运行 cloudflared，添加这台电脑的私网 IPv4 /32 路由。")
        Text("3. 在 Gateway 开启 TCP 代理，只允许本人访问该地址的 TCP 52839，阻止其他访问。无需公网域名或路由器端口映射。")
        Text("4. 手机用 Cloudflare One Client 加入同一组织，分流包含目标 IP，连接 WARP 后选电脑。公网远控需要电脑已开机并运行 Hinge。")
        TextButton(onClick = { uri.openUri("https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/private-net/cloudflared/connect-cidr/") }) { Text("查看 Cloudflare 配置指南") }
    }
}
