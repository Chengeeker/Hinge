@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class,androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.hinge.office

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable fun FloatingNavigation(model:HingeModel, selected:Int, tabBacking:State<Float>, select:(Int)->Unit, visible:Boolean, modifier:Modifier=Modifier) {
    val density=androidx.compose.ui.platform.LocalDensity.current
    if(WindowInsets.ime.getBottom(density)>0)return
    val margin=if(WindowInsets.navigationBars.getBottom(density)>0)6.dp else 14.dp
    BoxWithConstraints(modifier.fillMaxWidth().padding(bottom=margin),contentAlignment=Alignment.Center) {
        val width=minOf(440f,maxWidth.value-40)*2/3
        if(model.settings["useLiquidGlass"]==true){GlassNavigation(model, width.dp, selected, tabBacking, select, visible);return@BoxWithConstraints}
        if(!visible)return@BoxWithConstraints
        val dark=MaterialTheme.colorScheme.surface.luminance()<.5f
        Surface(Modifier.width(width.dp).height(56.dp).capsuleShadow(dark),shape=RoundedCornerShape(32.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
            Box(Modifier.padding(4.dp).clip(RoundedCornerShape(28.dp))) {
                val offset by animateDpAsState(((width-8)/3*selected).dp,tween(240,easing=androidx.compose.animation.core.CubicBezierEasing(.215f,.61f,.355f,1f)),label="navigation")
                Box(Modifier.offset(x=offset).width(((width-8)/3).dp).fillMaxHeight().background(MaterialTheme.colorScheme.primaryContainer,RoundedCornerShape(28.dp)))
                Row { listOf("首页" to "home","工作区" to "workspaces","设置" to "settings").forEachIndexed{index,(label,icon)->
                    val color=if(selected==index)MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                    Column(Modifier.weight(1f).fillMaxHeight().clickable{select(index)},horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                        HIcon("Symbols.${icon}_rounded",size=22.dp,color=color,filled=selected==index);Spacer(Modifier.height(2.dp));Text(label,color=color,fontSize=11.5.sp,lineHeight=(11.5f*1.43f).sp,fontWeight=if(selected==index)FontWeight.W600 else FontWeight.W500)
                    }
                } }
            }
        }
    }
    forgetTarget?.let { target ->
        ForgetComputerDialog(target.text("name").ifBlank { "此电脑" },
            dismiss = { forgetTarget = null },
            confirm = {
                val id = target.text("deviceId")
                forgetTarget = null
                model.run { model.forgetComputer(id) }
            })
    }
}
private fun Modifier.capsuleShadow(dark:Boolean)=drawWithCache {
    val sigma=16.dp.toPx()*.57735f+.5f
    val inset=kotlin.math.ceil(sigma*3+4.dp.toPx()).toInt()
    val bitmap=android.graphics.Bitmap.createBitmap(size.width.toInt()+2*inset,size.height.toInt()+2*inset,android.graphics.Bitmap.Config.ARGB_8888)
    val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{color=android.graphics.Color.BLACK;alpha=(255*if(dark).35f else .12f).toInt();maskFilter=android.graphics.BlurMaskFilter(sigma,android.graphics.BlurMaskFilter.Blur.NORMAL)}
    android.graphics.Canvas(bitmap).drawRoundRect(inset.toFloat(),inset+4.dp.toPx(),inset+size.width,inset+4.dp.toPx()+size.height,32.dp.toPx(),32.dp.toPx(),paint)
    val shadow=bitmap.asImageBitmap()
    onDrawBehind{drawImage(shadow,Offset(-inset.toFloat(),-inset.toFloat()))}
}
@Composable internal fun DevicesPage(
    model: HingeModel, page: String, open: (String) -> Unit, send: ((ShareRow) -> Unit)? = null,
) {
    var manual by remember { mutableStateOf(false) }
    var forgetTarget by remember { mutableStateOf<ShareRow?>(null) }
    val connected=page=="已连接的机型"
    var diagnostics by remember { mutableStateOf(false) }
    var listener by remember{mutableStateOf<Map<String,Any?>>(emptyMap())}
    LaunchedEffect(model.initialized, model.foreground, model.listenerRevision) {
        try {
            listener = model.api.call("nativeListenerStatus").asMap()
        } catch (error: NativeFailure) {
            listener = mapOf("error" to error.message)
        }
    }
    OriginalPage(model.settings["floatingCapsuleNavigation"]==true) {
        if (!connected) {
            Text(if (send != null) "已保留 ${model.phone.files.size} 项，选择电脑后发送。" else
                "在电脑上打开 Hinge，两端连到同一 Wi-Fi 或热点。",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
        }
        val recovering = listener["retrying"] == true
        if (!connected && listener.text("error").isNotEmpty()) {
            if (recovering) {
                Text("正在恢复电脑连接…", style = MaterialTheme.typography.bodyMedium)
            } else {
                OriginalCard {
                    OriginalRow("手机暂时无法接收电脑连接", "检查是否有其他应用占用了连接端口。",
                        "Symbols.link_off_rounded", trailing = {
                            TextButton(onClick = { model.run { model.api.call("wakeConnection") } }) { Text("重试") }
                        })
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (!connected && (diagnostics || model.discoveryError.isNotEmpty())) {
            if (model.discoveryError.isNotEmpty()) OriginalError("发现服务异常", model.discoveryError)
            if (diagnostics && listener.text("error").isNotEmpty()) {
                OriginalError("TCP 52831 监听异常", listener.text("error"))
            }
            OriginalCard {
                OriginalRow(if (model.discoveryListening) "正在监听局域网发现" else "发现服务未监听标准端口",
                    if (model.discoveryListening) "每 3 秒发送广播，并每 10 秒补充探测当前 Wi-Fi 子网。" else "请检查 UDP 52830 是否被占用。",
                    if (model.discoveryListening) "Symbols.wifi_rounded" else "Symbols.wifi_off_rounded", iconColor = MaterialTheme.colorScheme.primary)
            }
            val listening = listener["listening"] == true
            OriginalCard {
                OriginalRow(if (listening) "正在监听设备会话" else "设备会话未监听",
                    if (listening) "手机可通过 TCP 52831 接收电脑连接。" else if (recovering) "正在重新监听 TCP 52831。" else "请检查手机上的 TCP 52831 端口。",
                    if (listening) "Symbols.link_rounded" else "Symbols.link_off_rounded", iconColor = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(16.dp))
        }
        val ready = model.ready
        val devices = if (connected) ready else connectionChoices(ready, model.devices, model.recentDevices)
        if (devices.isEmpty()) {
            if (connected) OriginalEmpty("Symbols.devices_other_rounded", "还没有已连接的电脑", "连接后即可收发文件。") {
                HingeFilledButton(onClick = { open("连接设备") }) { Text("连接电脑") }
            } else OriginalEmpty("Symbols.search_rounded", "正在查找电脑", "找不到时，可以用电脑的 IP 地址查找。")
        } else if (connected) {
            OriginalCard {
                OriginalRow("连接电脑", "发现同一局域网中的电脑", "Symbols.add_link_rounded", action = { open("连接设备") })
            }
            Spacer(Modifier.height(12.dp))
        }
        devices.forEach { peer ->
            val id = peer.text("deviceId")
            val session = ready.firstOrNull { sameDeviceId(it.text("deviceId"), id) }
            val online = session != null || model.devices.any { sameDeviceId(it.text("deviceId"), id) }
            val saved = model.recentDevices.any { sameDeviceId(it.text("deviceId"), id) }
            val relayOnline = !online && model.deviceReachability(id) == DeviceReachability.RELAY_ONLINE
            val working = sameDeviceId(model.connectingDevice, id)
            val state = when {
                session != null -> "已连接"
                working -> "连接中…"
                relayOnline -> "公网在线 · 未连局域网"
                !online -> "离线"
                peer["pairingRequired"] == true -> "需要配对码"
                else -> "已发现"
            }
            val addresses = if (diagnostics || connected) (peer["networkAddresses"] as? List<*>)?.joinToString(", ")
                ?: peer.text("address").ifBlank { peer.text("remoteAddress") } else ""
            OriginalCard {
                ComputerSummaryRow(peer, devices, state, addresses) {
                    when {
                        working -> HingeCircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        !online && WakeOnLan.trustedComputer(model.recentDevices, id) != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                            WakeComputerButton(model, peer)
                            if (!connected && saved) {
                                IconButton(onClick = { forgetTarget = peer }) {
                                    HIcon("Icons.delete_outline_rounded", "移除历史记录")
                                }
                            }
                        }
                        !online -> if (!connected && saved) {
                            TextButton(onClick = { forgetTarget = peer }) { Text("移除") }
                        }
                        send != null -> HingeFilledButton(enabled = model.connectingDevice.isEmpty(),
                            onClick = { send(peer) }, contentPadding = PaddingValues(horizontal = 12.dp)) {
                            Text(if (session != null) "发送" else "连接并发送")
                        }
                        session != null -> TextButton(onClick = { model.disconnect(session) }) { Text("断开") }
                        else -> HingeFilledButton(enabled = model.connectingDevice.isEmpty(),
                            onClick = { model.connectPeer(peer) }) { Text("连接") }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (!connected) TextButton(onClick = { manual = true }) { Text("按 IP 查找") }
        if (!connected) TextButton(onClick = { diagnostics = !diagnostics }) {
            Text(if (diagnostics) "收起诊断" else "连接诊断")
        }
    }
    if (manual) {
        var host by remember { mutableStateOf("") }
        HingeAlertDialog(onDismissRequest = { manual = false }, title = { Text("按 IP 查找") }, text = {
            HingeTextField(host, { host = it }, autofocus = true, maxLines = 1,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Ascii),
                label = { Text("电脑 IP 地址") }, placeholder = { Text("例如 192.168.1.105") })
        }, confirmButton = {
            HingeFilledButton(enabled = host.isNotBlank(), onClick = { model.probeManualIp(host); manual = false }) { Text("查找") }
        }, dismissButton = { TextButton(onClick = { manual = false }) { Text("取消") } })
    }
    forgetTarget?.let { target ->
        ForgetComputerDialog(target.text("name").ifBlank { "此电脑" },
            dismiss = { forgetTarget = null },
            confirm = {
                val id = target.text("deviceId")
                forgetTarget = null
                model.run { model.forgetComputer(id) }
            })
    }
}

@Composable internal fun ForgetComputerDialog(name: String, dismiss: () -> Unit, confirm: () -> Unit) {
    HingeAlertDialog(
        onDismissRequest = dismiss,
        title = { Text("移除历史电脑？") },
        text = { Text("将从已保存列表移除 ${name}，同时清除该电脑的桌面身份、远控密钥和远程开机信息；之后可随时重新连接。") },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
        confirmButton = { HingeFilledButton(onClick = confirm) { Text("移除") } },
    )
}

internal fun connectionChoices(ready: List<ShareRow>, nearby: List<ShareRow>, history: List<ShareRow>): List<ShareRow> {
    val known = history.map { it.text("deviceId").lowercase() }.toSet()
    val choices = nearby.sortedWith(compareBy<ShareRow> { it.text("deviceId").lowercase() !in known }.thenBy { it.text("name") })
    return (ready + choices + history).filter { it.text("deviceId").isNotBlank() }.distinctBy { it.text("deviceId").lowercase() }
}

@Composable internal fun PairingTargetText(peer: Map<String, Any?>) {
    Text(peer.text("name"), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    val address = peer.text("address").ifBlank { peer.text("remoteAddress") }
    if (address.isNotBlank()) {
        Text(address, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
    Spacer(Modifier.height(8.dp))
}
@Composable private fun PairingCodeField(code: String, label: String, focus: Boolean = true, change: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    HingeTextField(code, { change(it.filter { c -> c in '0'..'9' }.take(6)) },
        modifier = Modifier.fillMaxWidth(), autofocus = focus, maxLines = 1,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
        visualTransformation = if (visible) androidx.compose.ui.text.input.VisualTransformation.None
            else androidx.compose.ui.text.input.PasswordVisualTransformation(),
        label = { Text(label) }, supportingText = { Text("${code.length}/6") },
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                HIcon(if (visible) "Symbols.visibility_off_rounded" else "Symbols.visibility_rounded",
                    if (visible) "隐藏配对码" else "显示配对码")
            }
        })
}

@Composable internal fun ComputerPairingDialog(
    peer: ShareRow, sending: Boolean, close: () -> Unit, connect: (String) -> Unit,
) {
    var code by remember { mutableStateOf("") }
    HingeAlertDialog(onDismissRequest = close, title = { Text("输入电脑的配对码") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PairingTargetText(peer)
            PairingCodeField(code, "电脑上设置的 6 位数字") { code = it }
        }
    }, confirmButton = {
        HingeFilledButton(enabled = code.length == 6, onClick = { connect(code) }) {
            Text(if (sending) "连接并发送" else "连接")
        }
    }, dismissButton = { TextButton(onClick = close) { Text("取消") } })
}

@Composable fun PairingSettings(model: HingeModel, close: () -> Unit) {
    LocalPairingDialog(model.settings.text("localPairingCode"), close) { code ->
        model.run { model.saveSetting("localPairingCode", code); close() }
    }
}

@Composable internal fun LocalPairingDialog(current: String, close: () -> Unit, save: (String) -> Unit) {
    val enabled = current.isNotEmpty()
    var code by remember(current) { mutableStateOf(current) }
    HingeAlertDialog(onDismissRequest = close, title = { Text("本机配对码（可选）") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (enabled) "已开启。电脑连接这台手机时需要输入配对码。" else
                "默认关闭。开启后，电脑连接这台手机时才需要输入配对码。")
            PairingCodeField(code, "6 位数字", focus = !enabled) { code = it }
            Text("更改设置会断开当前的电脑连接。", style = MaterialTheme.typography.bodySmall)
            if (enabled) TextButton(onClick = { save("") }) { Text("关闭配对码") }
        }
    }, confirmButton = {
        HingeFilledButton(enabled = code.length == 6 && code != current, onClick = { save(code) }) { Text(if (enabled) "更改" else "开启") }
    }, dismissButton = { TextButton(onClick = close) { Text("取消") } })
}

internal fun isNaturalScroll(settings: Map<String, Any?>): Boolean =
    settings.text("remoteScrollMode") == "mac"

@Composable fun PhoneRemoteSettings(model:HingeModel,open:(String)->Unit) {
    val menuHost = rememberListMenuHost(model.settings)
    var forgetTarget by remember { mutableStateOf<ShareRow?>(null) }
    Box(menuHost.capture) {
        OriginalPage(topPadding=12.dp,bottomPadding=24.dp) {
            val enabled=model.settings["phoneRemoteControlEnabled"]==true
            val naturalScroll = isNaturalScroll(model.settings)
            val computers=model.ready.filter{it.text("platform").contains("windows",true)}
            HingeSettingsCard { OriginalRow("启用手机远控电脑","开启后，可用此手机控制已连接的 Windows 电脑。","Icons.touch_app_outlined",trailing={Switch(enabled,{model.run{model.saveSetting("phoneRemoteControlEnabled",it)}})}) }
            Spacer(Modifier.height(12.dp))
            HingeSettingsCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("双指滚动方向", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (naturalScroll) "当前为 Mac 逻辑：双指上滑时内容随手指上移" else "当前为 Windows 逻辑：双指下滑时页面向下浏览",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val onWindows = { model.run { model.saveSetting("remoteScrollMode", "windows") } }
                        val onMac = { model.run { model.saveSetting("remoteScrollMode", "mac") } }
                        if (!naturalScroll) {
                            HingeFilledButton(onClick = onWindows, modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                                Text("Windows 逻辑", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                            HingeTonalButton(onClick = onMac, modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                                Text("Mac 自然滚动", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        } else {
                            HingeTonalButton(onClick = onWindows, modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                                Text("Windows 逻辑", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                            HingeFilledButton(onClick = onMac, modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                                Text("Mac 自然滚动", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            HingeSettingsCard {
                OriginalRow("公网远控", "连接已配对电脑，查看流量和预算", "Icons.cloud_outlined", action={ open("公网远控") })
            }
            Spacer(Modifier.height(12.dp));HingeSettingsCard {Column(Modifier.padding(16.dp)){Text("当前状态",style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(8.dp));Text(if(!enabled)"已关闭" else if(computers.isEmpty())"已开启 · 等待 Windows 电脑连接" else "已开启 · ${computers.size} 台电脑在线",style=MaterialTheme.typography.bodyLarge);Spacer(Modifier.height(8.dp));Text("单指滑动移鼠标，轻点左键，双指右键/滚动。电脑桌面长按后移动可拖拽，抬手即松开。")}}
            Spacer(Modifier.height(20.dp));Text("已连接的 Windows 电脑",Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(8.dp))
            if(computers.isEmpty())HingeSettingsCard {OriginalRow("没有已连接的 Windows 电脑","请先在 Hinge 首页连接电脑，再返回此处打开触控板。","Icons.computer_outlined")}
            computers.forEachIndexed{ index, peer ->
                HingeSettingsCard {
                    var menu by remember{mutableStateOf(false)}
                    Column(Modifier.fillMaxWidth()) {
                        OriginalRow(connectedDeviceLabel(peer, computers),"已连接 · 等待开始控制","Icons.computer_outlined",trailing={Box{IconButton(onClick={menu=true}){HIcon("Icons.more_vert","电脑设置")};ListMenu(menuHost,menu,{menu=false}){
                            DropdownMenuItem(text={Text("清除此电脑的桌面身份")},onClick={menu=false;model.run{model.forgetDesktopIdentity(peer.text("deviceId"))}})
                            DropdownMenuItem(text={Text("清除此电脑的已保存密钥")},onClick={menu=false;model.run{model.api.call("deleteRemoteControlKey",mapOf("peerId" to peer.text("deviceId")),"hinge/game_controls")}})
                        }}}, singleLineTitle = true)
                        Row(
                            Modifier.fillMaxWidth().padding(start=16.dp,end=16.dp,top=4.dp,bottom=14.dp),
                            horizontalArrangement=Arrangement.spacedBy(10.dp),
                        ){
                            HingeFilledButton(
                                enabled=enabled,
                                onClick={model.selectedPeer=peer;open("电脑桌面")},
                                modifier=Modifier.weight(1f),
                                contentPadding=PaddingValues(horizontal=12.dp,vertical=10.dp),
                            ){
                                HIcon("Icons.desktop_windows",size=18.dp)
                                Spacer(Modifier.width(6.dp))
                                Text("电脑桌面",maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                            }
                            HingeTonalButton(
                                enabled=enabled,
                                onClick={model.selectedPeer=peer;open("触控板")},
                                modifier=Modifier.weight(1f),
                                contentPadding=PaddingValues(horizontal=12.dp,vertical=10.dp),
                            ){
                                Text("打开触控板",maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (index < computers.lastIndex) Spacer(Modifier.height(12.dp))
            }
            Spacer(Modifier.height(12.dp));Text("电脑端需开启桌面共享与远控。首次连接核对身份码；独立触控板仅在电脑开启可选加密时需要密钥。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            val offline = model.recentDevices.filter { peer ->
                val id = peer.text("deviceId")
                WakeOnLan.trustedComputer(model.recentDevices, id) != null &&
                    computers.none { sameDeviceId(it.text("deviceId"), id) }
            }
            if (offline.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                Text("局域网开机", Modifier.padding(horizontal=16.dp), style=MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                HingeSettingsCard {
                    offline.forEach { peer -> key(peer.text("deviceId")) {
                        OriginalRow(connectedDeviceLabel(peer, offline), model.wakeAddress(peer.text("deviceId")).ifBlank { "需填写有线网卡地址" },
                            "Icons.computer_outlined", trailing={
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    WakeComputerButton(model, peer)
                                    IconButton(onClick = { forgetTarget = peer }) {
                                        HIcon("Icons.delete_outline_rounded", "移除历史记录")
                                    }
                                }
                            }, singleLineTitle=true)
                    } }
                }
            }
            Spacer(Modifier.height(20.dp))
            var wakeTileState by remember { mutableStateOf(if (android.os.Build.VERSION.SDK_INT >= 33) TileAddition.Ready else TileAddition.Manual) }
            HingeSettingsCard {
                OriginalRow(
                    when (wakeTileState) {
                        TileAddition.Ready -> "添加远程开机磁贴"
                        TileAddition.Pending -> "等待系统确认"
                        TileAddition.Added -> "已添加远程开机磁贴"
                        TileAddition.Exists -> "远程开机磁贴已在控制中心"
                        TileAddition.Declined -> "重新添加远程开机磁贴"
                        TileAddition.Manual -> "下拉控制中心添加「远程开机」磁贴"
                    },
                    icon = "Symbols.power_settings_new_rounded",
                    iconColor = MaterialTheme.colorScheme.primary,
                    action = if (wakeTileState.canAdd) ({
                        wakeTileState = TileAddition.Pending
                        model.activity.requestWakeTile { wakeTileState = it }
                    }) else null,
                )
            }
        }
    }
    forgetTarget?.let { target ->
        ForgetComputerDialog(target.text("name").ifBlank { "此电脑" },
            dismiss = { forgetTarget = null },
            confirm = {
                val id = target.text("deviceId")
                forgetTarget = null
                model.run { model.forgetComputer(id) }
            })
    }
}
