@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.hinge.office

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable internal fun PhoneIcon() {
    Image(painterResource(R.drawable.icon9), null, Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)))
}

@Composable private fun PhoneTitle(title: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PhoneIcon()
        Text(title, maxLines = 2, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable private fun DirectShareContent(model: HingeModel, target: PhoneShortcut) {
    val share = model.phone
    val lan = share.targets.singleOrNull { target.matches(it.pin, it.hint) }
    var radio by remember(target) { mutableStateOf<RadioPeer?>(null) }
    PhoneTitle(target.name)
    ShareFiles(share.files.map { PhoneItem(it.text("name"), it.number("sizeBytes"), it.text("mimeType")) }, share)
    PhoneRadioPanel(model, false, showHelp = lan == null) { radio = it }
    if (lan == null && radio == null) {
        HingeLinearProgressIndicator(Modifier.fillMaxWidth())
        Text("正在查找这台手机，请让对方打开「接收附近文件」。", color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Text(if (lan != null) "已找到 · 同一网络" else "已找到 · Wi-Fi 直连", color = MaterialTheme.colorScheme.primary)
    }
    // ACTION_SEND is exported. A forged intent must not silently transmit user data.
    HingeFilledButton(onClick = {
        if (lan != null) share.send(lan)
        else if (Build.VERSION.SDK_INT >= 29) radio?.let { share.sendRadio(it) }
    }, enabled = lan != null || radio != null, modifier = Modifier.fillMaxWidth()) { Text("发送") }
    TextButton(onClick = share::chooseAnother) { Text("改选其他设备") }
}

@Composable internal fun PhoneActions(model: HingeModel, history: () -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) model.phone.prepare(it, external = false)
    }
    val receiveLabel = "接收附近文件"
    val labelStyle = MaterialTheme.typography.labelLarge
    val inset = 8.dp
    val gap = 12.dp
    @Composable fun Actions(modifier: Modifier) {
        HingeFilledButton(onClick = {
            runCatching { picker.launch(arrayOf("*/*")) }.onFailure { model.message = "找不到系统文件选择器" }
        }, modifier = modifier, contentPadding = PaddingValues(inset)) {
            Text("发送文件", Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = labelStyle)
        }
        HingeTonalButton(onClick = { model.phone.receive() }, modifier = modifier,
            contentPadding = PaddingValues(inset)) {
            Text(receiveLabel, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = labelStyle)
        }
    }
    // Measure the longer label with the active font and the actual pane width.
    val label = rememberTextMeasurer(cacheSize = 1).measure(receiveLabel,
        style = labelStyle, softWrap = false)
    val minActionWidth = with(LocalDensity.current) { label.size.width.toDp() } + inset * 2
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= minActionWidth * 2 + gap) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                Actions(Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Actions(Modifier.fillMaxWidth()) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("接收时附近手机可发现我，最多 10 分钟。", modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        PhoneSendTextButton(model)
    }
    val active = model.history.filter { it.transferActive() }
    OriginalCard { OriginalRow("传输记录", if (active.isEmpty()) null else batchStatus(active),
        "Symbols.history_rounded", action = history) }
}

@Composable private fun ShareFiles(items: List<PhoneItem>, edit: PhoneShare? = null) {
    val first = items.firstOrNull() ?: return
    var expanded by remember { mutableStateOf(false) }
    var pickerFailed by remember { mutableStateOf(false) }
    val picker = if (edit != null) rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        edit.add(it)
    } else null
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainerHigh, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("${items.size} 个文件 · ${formatBytes(items.sumOf { it.size })}", style = MaterialTheme.typography.titleMedium)
            if (!expanded || items.size == 1) {
                Text(first.name, maxLines = 2, overflow = TextOverflow.MiddleEllipsis, color = colors.onSurfaceVariant)
            } else items.forEachIndexed { i, file ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(file.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                    if (edit != null) IconButton(onClick = { edit.remove(i) }) {
                        HIcon("Icons.delete_outline_rounded", "移除${file.name}")
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (items.size > 1) TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
                    Text(if (expanded) "收起" else "展开清单")
                }
                if (picker != null && items.size < 256) TextButton(onClick = {
                    pickerFailed = runCatching { picker.launch(arrayOf("*/*")) }.isFailure
                }, contentPadding = PaddingValues(0.dp)) { Text("继续添加") }
            }
            if (pickerFailed) Text("找不到系统文件选择器", color = colors.error)
        }
    }
}

@Composable internal fun PhoneTargetsContent(
    items: List<PhoneItem>, phones: List<PhoneTarget>, ready: List<ShareRow>, recent: List<ShareRow>,
    error: String, relay: Boolean, onPhone: (PhoneTarget) -> Unit, onDesktop: (String) -> Unit,
    retry: () -> Unit, wifi: () -> Unit, edit: PhoneShare? = null,
    connect: (() -> Unit)? = null, radio: (@Composable (Boolean) -> Boolean)? = null,
    nearby: List<ShareRow> = emptyList(), connecting: String = "", sendNearby: ((ShareRow) -> Unit)? = null,
) {
    ShareFiles(items, edit)
    // Discovery can update a known computer. It cannot add an unknown recipient to My Computers.
    val found = if (sendNearby == null) emptyMap() else nearby.associateBy { it.text("deviceId").lowercase() }
    val desktops = desktopShareTargets(ready, recent.sortedByDescending { it.text("deviceId").lowercase() in found })
    val ordered = remember { mutableListOf<String>() }
    val current = desktops.associateBy { it.text("deviceId").lowercase() }
    val ids = ordered.filter { it in current } + current.keys.filterNot { it in ordered }
    SideEffect { ordered.clear(); ordered.addAll(ids) }
    var all by remember { mutableStateOf(false) }
    @Composable fun Computers() {
        val canPair = connect != null && ids.isNotEmpty()
        if (canPair) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OriginalSectionHeading("我的电脑", Modifier.weight(1f))
            TextButton(onClick = checkNotNull(connect), contentPadding = PaddingValues(0.dp)) { Text("连接电脑") }
        } else OriginalSectionHeading("我的电脑")
        OriginalCard {
            val shown = if (all) ids else ids.take(3)
            shown.forEach { device ->
                val row = current.getValue(device)
                val id = row.text("deviceId")
                val online = ready.any { sameDeviceId(id, it.text("deviceId")) }
                val name = row.text("name").ifBlank { "电脑" }
                val detail = if (connectedDeviceLabel(row, desktops) != row.text("name")) "ID ${id.take(8)} · " else ""
                val peer = found[device]?.takeUnless { online }
                val busy = !online && sameDeviceId(connecting, id)
                val status = when {
                    online -> "已连接 · 直接发送"
                    busy -> "正在连接…"
                    peer?.get("pairingRequired") == true -> "输入配对码并发送"
                    peer != null -> "已发现 · 连接并发送"
                    relay -> "离线 · 等上线或用云中转"
                    else -> "离线 · 等上线后发送"
                }
                val choose: () -> Unit = {
                    if (peer == null) onDesktop(id) else sendNearby?.invoke(peer)
                }
                key(device) {
                    OriginalRow(name, detail + status,
                        leading = { OriginalDeviceIcon("windows") }, singleLineTitle = true,
                        action = choose.takeUnless { busy || (peer != null && connecting.isNotEmpty()) },
                        trailing = if (peer == null || busy) null else {
                            { TextButton(onClick = { onDesktop(id) }) { Text(if (relay) "更多" else "排队") } }
                        })
                }
            }
            if (ids.size > 3) TextButton(onClick = { all = !all }, modifier = Modifier.padding(horizontal = 12.dp)) {
                Text(if (all) "收起电脑列表" else "另有 ${ids.size - 3} 台电脑")
            }
            if (connect != null && ids.isEmpty()) OriginalRow("连接电脑", "在同一网络找到电脑，保留已选文件",
                "Symbols.add_link_rounded", action = connect)
        }
    }
    // Do not move a target under the user's finger while discovery updates.
    val computersFirst = remember { ready.isNotEmpty() || current.keys.any { it in found } }
    if (computersFirst) Computers()
    OriginalSectionHeading("附近的手机")
    if (phones.isNotEmpty()) {
        if (phones.size > 1) Text("同名时，可用设备码区分。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        OriginalCard {
            phones.forEach { target ->
                key(target.pin) {
                    OriginalRow(target.name, "设备码 ${target.pin.take(8)}", leading = { PhoneIcon() },
                        singleLineTitle = true, action = { onPhone(target) })
                }
            }
        }
    }
    var connectionHelp by remember { mutableStateOf(false) }
    val showHelp = connectionHelp || error.isNotBlank()
    val hasRadioTargets = radio?.invoke(showHelp) ?: false
    if (phones.isEmpty() && !hasRadioTargets) {
        val hint = if (edit?.preferences?.alliance == true)
            "让对方打开 Hinge「接收附近文件」或开启系统互传，并保持手机解锁。"
        else "让对方在 Hinge 首页点「接收附近文件」，并保持页面打开。"
        Text(error.ifBlank { hint },
            color = if (error.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
        if (error.isBlank()) HingeLinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotEmpty()) TextButton(onClick = retry) { Text("重试") }
    }
    if (showHelp) {
        Text("两台手机可连接同一 Wi-Fi，或让接收方在「对方找不到我？」里开启临时热点。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = wifi) { Text("连接 Wi-Fi 或热点") }
    } else TextButton(onClick = { connectionHelp = true }) { Text("找不到目标手机？") }
    if (!computersFirst && (desktops.isNotEmpty() || connect != null)) Computers()
}

@Composable private fun TimeRemaining(deadline: Long, label: String) {
    var left by remember(deadline) { mutableLongStateOf(0L) }
    LaunchedEffect(deadline) {
        do {
            left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (left > 0L) delay(500L)
        } while (left > 0L)
    }
    val seconds = (left + 999) / 1000
    Text("$label ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}",
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@Composable internal fun PhoneConfirmation(
    offer: PhoneOffer, code: String, paths: List<String> = emptyList(), trusting: Boolean = false,
) {
    PhoneTitle(offer.sender)
    ShareFiles(offer.items)
    paths.forEach { path -> Text("保存到 $path", style = MaterialTheme.typography.bodySmall) }
    Verification(code, trusting)
}

@Composable internal fun AllianceConfirmation(
    request: PhoneOffer, count: Int, enhanced: Boolean = false, brand: String? = null,
    paths: List<String> = emptyList(),
) {
    val first = request.items.first()
    PhoneTitle(request.sender)
    val protocol = if (enhanced) "增强互传 · 已校验本次连接" else "厂商互传 · 实验兼容"
    Text(if (brand == null || request.sender.contains(brand, ignoreCase = true)) protocol else "$brand · $protocol",
        style = MaterialTheme.typography.labelLarge)
    Text("请当面确认来源，陌生设备无法验证身份。")
    if (count > 1) Text("仅显示第一个文件名，点「接收」将收下全部 $count 个文件。")
    Text(first.name, style = MaterialTheme.typography.titleMedium)
    Text("共 $count 个文件 · ${formatBytes(first.size)}")
    if (enhanced && first.mime == "text/plain") Text("接收后保存为 TXT 文件，可点「复制文字」。")
    if (count == 1 && paths.size == 1) Text("保存到 ${paths.first()}")
    else Text("保存到手机设置的分类接收目录")
}

@Composable internal fun AllianceReceiveProgress(
    first: PhoneItem, count: Int, item: PhoneItem?, index: Int, bytes: Long, saved: Int,
) {
    // The offer contains the first name and the batch size. Byte callbacks start only during extraction.
    if (item == null) {
        Text(if (count == 1) first.name else "首个文件 · ${first.name}", maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
        HingeLinearProgressIndicator(Modifier.fillMaxWidth())
        Text("正在接收压缩包")
        Text("共 $count 个文件 · ${formatBytes(first.size)}", style = MaterialTheme.typography.bodyMedium)
    } else if (count > 1 && saved > 0) {
        HingeLinearProgressIndicator(progress = { saved.toFloat() / count }, modifier = Modifier.fillMaxWidth())
        Text("已保存 $saved / $count 个文件")
    } else {
        Text(item.name, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
        val progress = (bytes.toFloat() / item.size.coerceAtLeast(1)).coerceIn(0f, 1f)
        HingeLinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        val percent = (progress * 100).toInt()
        Text(if (count == 1) "第 1 / 1 项 · 共 $percent%" else "正在校验第 ${index + 1} / $count 项 · 本项 $percent%")
        Text("${formatBytes(bytes)} / ${formatBytes(item.size)}", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable private fun Verification(code: String, trusting: Boolean = false) {
    if (code.isBlank()) return
    var expanded by remember(code) { mutableStateOf(false) }
    if (!trusting) TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
        Text(if (expanded) "收起核对数字" else "核对数字（可选）")
    }
    if (trusting || expanded) {
        Text(code, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
        Text(if (trusting) "开启自动接收前，请当面确认两台手机的数字一致。" else "两台手机显示的数字应相同，无需输入。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun PhoneShareSheet(
    model: HingeModel, share: PhoneShare = model.phone, connect: (() -> Unit)? = null,
    sendNearby: ((ShareRow) -> Unit)? = null, sendError: String = "", history: () -> Unit,
) {
    val stage = share.stage
    var restart by remember { mutableIntStateOf(0) }
    val needsAddress = share.needsAddress
    var address by remember(share, needsAddress) { mutableStateOf("") }
    val manager = share.addressManager
    var manual by remember(share, needsAddress) { mutableStateOf(false) }
    var resolving by remember(share, needsAddress) { mutableStateOf(false) }
    var addressError by remember(share, needsAddress) { mutableStateOf<String?>(null) }
    var openError by remember(stage) { mutableStateOf("") }
    var trust by remember(share.offer) { mutableStateOf(false) }
    var receiveHelp by remember(share) { mutableStateOf(false) }
    val initialized = model.initialized
    var offline by remember(stage, share.files) { mutableStateOf<String?>(null) }
    val dispatches = if (share.desktopResults.isEmpty()) emptyList() else share.desktopRows(model.history)
    val inProgress by rememberUpdatedState(stage in setOf(PhoneStage.ConfirmLink, PhoneStage.Confirm, PhoneStage.Waiting, PhoneStage.Connecting,
        PhoneStage.Sending, PhoneStage.Receiving, PhoneStage.Desktop))
    LaunchedEffect(stage, model.foreground, initialized, restart, share.shortcut) {
        if (!share.fromTile && initialized && model.foreground) {
            if (stage == PhoneStage.Visible) share.visibility(true)
            if (stage == PhoneStage.Choose) share.scan()
        }
    }
    val heading = when (stage) {
        PhoneStage.Preparing -> "正在准备文件"
        PhoneStage.Choose -> "发送到"
        PhoneStage.Visible -> "接收附近文件"
        PhoneStage.ConfirmLink -> "允许本次直连？"
        PhoneStage.Connecting -> when {
            !needsAddress -> "正在连接"
            manager != null && !manual -> "自动获取直连地址"
            else -> "需要本机直连地址"
        }
        PhoneStage.Confirm -> "收到分享请求"
        PhoneStage.Waiting -> "等待对方接收"
        PhoneStage.Sending -> "正在发送"
        PhoneStage.Receiving -> "正在接收"
        PhoneStage.Desktop -> "发给 ${share.peer}"
        PhoneStage.Done -> if (dispatches.isEmpty()) share.resultTitle.ifEmpty { "传输结束" } else share.desktopTitle(dispatches)
        PhoneStage.Failed -> "分享未完成"
        PhoneStage.Idle -> return
    }
    fun dismiss() {
        if (!inProgress) share.close()
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !inProgress })
    ModalBottomSheet(onDismissRequest = ::dismiss, sheetState = sheet, dragHandle = null) {
        Column(Modifier.fillMaxWidth().hingeWindowTapFeedback().navigationBarsPadding().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(heading, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.MiddleEllipsis,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (stage == PhoneStage.Confirm || stage == PhoneStage.ConfirmLink) TimeRemaining(share.confirmDeadline, "剩余确认时间")
            if (needsAddress) TimeRemaining(share.confirmDeadline, "本次直连剩余时间")
            val scroll = rememberScrollState()
            LaunchedEffect(stage, needsAddress) { scroll.scrollTo(0) }
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!initialized && stage != PhoneStage.Failed) {
                    HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(model.message.ifBlank { "正在准备设备…" })
                } else when (stage) {
                    PhoneStage.Choose -> if (share.shortcut != null) DirectShareContent(model, checkNotNull(share.shortcut))
                    else PhoneTargetsContent(
                        remember(share.files) { share.files.map { PhoneItem(it.text("name"), it.number("sizeBytes"), it.text("mimeType")) } },
                        share.targets, model.ready, model.recentDevices, share.notice,
                        model.relayReady, share::send, { id ->
                            if (model.relayReady && model.ready.none { sameDeviceId(it.text("deviceId"), id) }) offline = id
                            else share.desktop(id)
                        }, { restart++ },
                        { runCatching { model.activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } },
                        edit = share, connect = connect, radio = { help -> PhoneRadioPanel(model, false, showHelp = help) },
                        nearby = model.devices, connecting = model.connectingDevice, sendNearby = sendNearby)
                    PhoneStage.Visible -> {
                        PhoneTitle(share.localName)
                        if (share.pin.isNotEmpty()) Text("设备码 ${share.pin.take(8)}", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium)
                        TimeRemaining(share.deadline, "剩余可见时间")
                        if (share.fromTile) {
                            Text("控制中心已开启附近发现。可以切到其他应用，收到请求后点通知查看。")
                            Text(PhoneTileSession.state().detail, color = MaterialTheme.colorScheme.primary)
                        } else {
                            Text("让对方选择这台手机，同名时可对照设备码。请保持此页打开。")
                        }
                        HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                        if (!share.fromTile) {
                            if (!receiveHelp) TextButton(onClick = { receiveHelp = true }) { Text("对方找不到我？") }
                            PhoneRadioPanel(model, true, showHelp = receiveHelp)
                        }
                    }
                    PhoneStage.ConfirmLink -> {
                        Text("附近设备正通过旧版系统互传请求连接。请当面确认对方刚刚点了你的设备。")
                        Text("临时网络信息未经加密，附近的人可能看到。连接后仍需确认文件才会接收。",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    PhoneStage.Connecting -> if (needsAddress) {
                        PhoneTitle(share.peer)
                        if (manager != null && !manual) {
                            Text(if (share.preferences.autoAddress) "未能自动获取地址。请确认 $manager 已启动，且已允许 Hinge 使用。"
                                else "系统隐藏了直连地址。允许 $manager 获取后，授权有效时会自动完成这一步。")
                            Text("这项授权可执行调试命令。Hinge 只读取本次直连地址，不会保存。",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            addressError?.let { Text(it, color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                        } else {
                            Text("系统隐藏了直连地址。可以让对方打开 Hinge 接收，再点「重选设备」，已选文件会保留。")
                            Text("知道本机当前的直连地址，也可以在下面填写，仅这次有效。", style = MaterialTheme.typography.bodyMedium)
                            DirectAddressField(address) { address = it }
                        }
                        if (manager != null) TextButton(onClick = { manual = !manual }, enabled = !resolving) {
                            Text(if (manual) "改用 $manager" else "手动填写")
                        }
                    } else {
                        Text(share.connection)
                        HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    PhoneStage.Confirm -> share.offer?.let { request ->
                        if (share.allianceCount > 0) {
                            AllianceConfirmation(request, share.allianceCount, share.enhancedReceive,
                                share.senderBrand, share.receivePaths)
                        } else {
                            PhoneConfirmation(request, share.code, share.receivePaths, trust)
                            if (request.verifiedId != null) Row(Modifier.fillMaxWidth()
                                .toggleable(trust, role = Role.Checkbox, onValueChange = { trust = it })
                                .heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(trust, null, Modifier.padding(end = 12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("以后自动接收这台手机的文件")
                                    Text("仅在接收页或互传磁贴开启时生效，可在设置中关闭。",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    PhoneStage.Desktop -> {
                        val current = share.files.firstOrNull()
                        Text("第 ${share.desktopResults.size + 1} 项，共 ${share.files.size + share.desktopResults.size} 项")
                        if (current != null) Text(current.text("name"), maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                        val progress = share.desktopProgress
                        if (progress.step == "uploading" && progress.total > 0) {
                            HingeLinearProgressIndicator(progress = { (progress.bytes.toFloat() / progress.total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth())
                        } else HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(when {
                            share.stopAfterCurrent -> if (progress.committed) "当前文件处理后将停止。" else "正在停止发送…"
                            progress.step == "uploading" -> "正在上传 · ${formatBytes(progress.bytes)} / ${formatBytes(progress.total)}"
                            progress.step == "publishing" -> "正在确认中转结果，当前文件已无法撤回。"
                            progress.step == "checking" -> "正在检查中转服务和文件…"
                            progress.step == "queue" -> "正在加入队列，稍后可在传输记录中管理。"
                            else -> "正在准备文件…"
                        })
                        if (dispatches.isNotEmpty()) Text(batchStatus(dispatches))
                    }
                    PhoneStage.Waiting -> {
                        PhoneTitle(share.peer)
                        HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                        if (share.waitingForAlliance) {
                            Text("请对方点「接收」。如果没有弹窗，请下拉通知栏查看系统互传请求。")
                        } else if (share.code.isNotBlank()) {
                            Text("请对方在手机上点「接收」。")
                            Verification(share.code)
                        }
                    }
                    PhoneStage.Receiving, PhoneStage.Sending -> {
                        PhoneTitle(share.peer)
                        val offer = share.offer
                        if (stage == PhoneStage.Receiving && share.allianceCount > 0 && offer != null) {
                            AllianceReceiveProgress(offer.items.first(), share.allianceCount, share.allianceItem,
                                share.index, share.bytes, share.received.size)
                        } else {
                            val item = offer?.items?.getOrNull(share.index)
                            val row = share.files.getOrNull(share.index).orEmpty()
                            val total = item?.size ?: row.number("sizeBytes")
                            Text(item?.name ?: row.text("name"), maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                            val sizes = offer?.items?.map { it.size } ?: share.files.map { it.number("sizeBytes") }
                            val batchSize = sizes.sum()
                            val sent = sizes.take(share.index).sum() + share.bytes
                            val progress = if (batchSize == 0L) share.bytes.toFloat() / total.coerceAtLeast(1)
                                else sent.toFloat() / batchSize
                            HingeLinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                            Text("第 ${share.index + 1} / ${sizes.size} 项 · 共 ${(progress * 100).toInt().coerceIn(0, 100)}%")
                            Text("${formatBytes(share.bytes)} / ${formatBytes(total)}", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    PhoneStage.Done, PhoneStage.Failed -> {
                        val description = if (stage == PhoneStage.Done && dispatches.isNotEmpty()) {
                            "发给 ${share.peer} · " + batchStatus(dispatches) +
                                share.desktopResults.firstOrNull { it.reason.isNotBlank() && dispatches.any { row -> row.text("status") == "queued" } }
                                    ?.let { "\n${it.reason}" }.orEmpty()
                        } else share.notice
                        Text(description, color = if (stage == PhoneStage.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        if (share.canSystemShare) {
                            HingeTonalButton(onClick = share::systemShare, modifier = Modifier.fillMaxWidth()) {
                                Text("用系统分享")
                            }
                            if (Build.VERSION.SDK_INT >= 29 && share.canRetryAddress) {
                                TextButton(onClick = share::retryWithAddress) { Text("改用直连地址重试") }
                            }
                        }
                        if (openError.isNotEmpty()) Text(openError, color = MaterialTheme.colorScheme.error)
                        if (share.received.isNotEmpty()) {
                            share.received.distinctBy { it.parent }.forEach { file ->
                                OriginalRow("查看位置", file.parent, "Symbols.folder_special_rounded", action = {
                                    share.close()
                                    model.receivedLocation = file.path
                                })
                            }
                        }
                        if (share.received.isNotEmpty()) OriginalCard {
                            share.received.forEach { file ->
                                OriginalRow(file.name, "打开文件", "Symbols.open_in_new_rounded", singleLineTitle = true, action = {
                                    val result = model.activity.openReceivedWithSystem(file.path)
                                    if (result != ReceivedOpenResult.Opened) openError = result.message
                                })
                                PhoneCopyTextButton(file)
                            }
                        }
                    }
                    else -> HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (share.receiving && !share.fromTile && receiveHelp) PhoneHotspot(stage == PhoneStage.Visible)
            }
            if (stage == PhoneStage.Choose && share.systemShareNotice.isNotEmpty()) {
                Text(share.systemShareNotice, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (stage == PhoneStage.Choose && sendError.isNotEmpty()) {
                Text(sendError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (stage == PhoneStage.Choose && share.canSystemShare)
                    TextButton(onClick = share::systemShare) { Text("用系统分享") }
                if (needsAddress) {
                    TextButton(onClick = share::close) { Text("取消") }
                    TextButton(onClick = share::reselect) { Text("重选设备") }
                    if (manager != null && !manual) {
                        val scope = rememberCoroutineScope()
                        HingeFilledButton(onClick = {
                            resolving = true
                            addressError = null
                            scope.launch {
                                try { addressError = share.useAddressManager() }
                                finally { resolving = false }
                            }
                        }, enabled = !resolving) {
                            Text(when {
                                resolving -> "正在获取…"
                                share.preferences.autoAddress -> "重试"
                                else -> "用 $manager 继续"
                            })
                        }
                    } else HingeFilledButton(onClick = { share.continueWithAddress(address) },
                        enabled = directOwnerMac(address) != null) { Text("继续发送") }
                } else if (stage == PhoneStage.ConfirmLink) {
                    TextButton(onClick = { share.decideLink(false) }) { Text("拒绝") }
                    HingeFilledButton(onClick = { share.decideLink(true) }) { Text("仅本次连接") }
                } else if (stage == PhoneStage.Confirm) {
                    TextButton(onClick = { share.decide(false) }) { Text("拒绝") }
                    HingeFilledButton(onClick = { share.decide(true, trust) }) { Text("接收") }
                } else if (stage == PhoneStage.Done || stage == PhoneStage.Failed) {
                    if (share.canReselect) TextButton(onClick = share::reselect) {
                        Text(if (share.partial) "补发未发送的 ${share.files.size} 项" else "重选设备")
                    }
                    else if (share.canReceiveAgain) TextButton(onClick = {
                        share.close()
                        share.receive()
                    }) { Text(if (stage == PhoneStage.Failed && share.received.isEmpty()) "重新接收" else "继续接收") }
                    else TextButton(onClick = { share.close(); history() }) { Text("传输记录") }
                    HingeFilledButton(onClick = share::close) { Text("关闭") }
                } else if (stage == PhoneStage.Visible && share.fromTile) {
                    TextButton(onClick = share::close) { Text("停止发现") }
                    HingeFilledButton(onClick = { model.tilePanel = null }) { Text("后台等待") }
                } else if (stage == PhoneStage.Desktop) {
                    val locked = share.desktopProgress.committed
                    if (!locked || share.files.size > 1) TextButton(onClick = share::stopDesktop, enabled = !share.stopAfterCurrent) {
                        Text(if (locked) "停止添加剩余 ${share.files.size - 1} 项" else "停止发送")
                    }
                } else if (inProgress) {
                    TextButton(onClick = share::stopTransfer) { Text("停止传输") }
                } else TextButton(onClick = ::dismiss) { Text(if (stage == PhoneStage.Visible) "停止接收" else "取消") }
            }
        }
    }
    offline?.let { id ->
        HingeAlertDialog(onDismissRequest = { offline = null }, title = { Text("发给 ${model.computerName(id)}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("文件保留在手机上，与这台电脑连接后自动发送。")
                    Text("也可尝试云中转。上传后无法撤回，电脑未注册时仍会等待上线。",
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { offline = null; share.desktop(id, allowRelay = true) }) { Text("尝试云中转") }
                }
            },
            confirmButton = { HingeFilledButton(onClick = { offline = null; share.desktop(id) }) { Text("等上线发送") } },
            dismissButton = { TextButton(onClick = { offline = null }) { Text("取消") } })
    }
}
