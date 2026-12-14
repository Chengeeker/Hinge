@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.hinge.office

import android.content.Intent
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable internal fun PhoneActions(model: HingeModel, history: () -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) model.phone.prepare(it, external = false)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        HingeFilledButton(onClick = {
            runCatching { picker.launch(arrayOf("*/*")) }.onFailure { model.message = "找不到系统文件选择器" }
        }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(8.dp)) { Text("发送文件") }
        HingeTonalButton(onClick = { model.phone.receive() }, modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(8.dp)) { Text("接收文件") }
    }
    Spacer(Modifier.height(8.dp))
    OriginalCard { OriginalRow("文件传输记录", null, "Symbols.history_rounded", action = history) }
}

@Composable private fun ShareFiles(items: List<PhoneItem>) {
    var expanded by remember(items) { mutableStateOf(false) }
    val first = items.firstOrNull() ?: return
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainerHighest, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(first.name, maxLines = 2, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleMedium)
            if (items.size > 1) {
                if (expanded) items.drop(1).forEach {
                    Text(it.name, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyLarge)
                }
                TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
                    Text(if (expanded) "收起清单" else "共 ${items.size} 个文件 · ${formatBytes(items.sumOf { it.size })} · 展开")
                }
            } else Text(formatBytes(first.size), color = colors.onSurfaceVariant)
        }
    }
}

@Composable internal fun PhoneTargetsContent(
    items: List<PhoneItem>, phones: List<PhoneTarget>, ready: List<ShareRow>, recent: List<ShareRow>,
    error: String, relay: Boolean, onPhone: (PhoneTarget) -> Unit, onDesktop: (String) -> Unit,
    retry: () -> Unit, wifi: () -> Unit,
) {
    ShareFiles(items)
    OriginalSectionHeading("附近的手机")
    if (phones.isEmpty()) {
        Text(error.ifBlank { "让对方在 Hinge 点「接收文件」，两部手机连接同一 Wi-Fi 或热点。" },
            color = if (error.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
        if (error.isBlank()) HingeLinearProgressIndicator(Modifier.fillMaxWidth())
        Row {
            if (error.isNotEmpty()) TextButton(onClick = retry) { Text("重试") }
            TextButton(onClick = wifi) { Text("连接 Wi-Fi 或热点") }
        }
    } else {
        Text("核对对方屏幕上的设备码，点选手机发送。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        OriginalCard {
            phones.forEach { target ->
                OriginalRow(target.name, "设备码 ${target.pin.take(8)}", leading = { OriginalDeviceIcon("android") },
                    singleLineTitle = true, action = { onPhone(target) })
            }
        }
    }
    val desktops = desktopShareTargets(ready, recent)
    if (desktops.isNotEmpty()) {
        OriginalSectionHeading("电脑")
        OriginalCard {
            desktops.forEach { row ->
                val id = row.text("deviceId")
                val online = ready.any { sameDeviceId(id, it.text("deviceId")) }
                val status = if (online) "已连接" else if (relay) "离线 · 使用云中继" else "离线 · 连接后发送"
                OriginalRow(connectedDeviceLabel(row, desktops).ifBlank { id.take(8) }, status,
                    leading = { OriginalDeviceIcon("windows") }, singleLineTitle = true, action = { onDesktop(id) })
            }
        }
    }
}

@Composable internal fun PhoneConfirmation(offer: PhoneOffer, code: String) {
    Text("${offer.sender} 想发给你", maxLines = 2, overflow = TextOverflow.MiddleEllipsis,
        style = MaterialTheme.typography.titleMedium)
    Verification(code)
    ShareFiles(offer.items)
}

@Composable private fun Verification(code: String) {
    Text(code, style = MaterialTheme.typography.headlineLarge, color = MaterialTheme.colorScheme.primary)
    Text("请核对两部手机的数字，一致再接收。", color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable internal fun PhoneShareSheet(model: HingeModel, history: () -> Unit) {
    val share = model.phone
    val stage = share.stage
    var restart by remember { mutableIntStateOf(0) }
    var openError by remember(stage) { mutableStateOf("") }
    val initialized = model.initialized
    LaunchedEffect(stage, model.foreground, initialized, restart) {
        if (initialized && model.foreground) {
            if (stage == PhoneStage.Visible) share.visibility(true)
            if (stage == PhoneStage.Choose) share.scan()
        }
    }
    val heading = when (stage) {
        PhoneStage.Preparing -> "正在准备文件"
        PhoneStage.Choose -> "发送到"
        PhoneStage.Visible -> "接收文件"
        PhoneStage.Confirm -> "收到分享请求"
        PhoneStage.Waiting -> "等待对方接收"
        PhoneStage.Sending -> "正在发送"
        PhoneStage.Receiving -> "正在接收"
        PhoneStage.Desktop -> "正在准备发送"
        PhoneStage.Done -> "已完成"
        PhoneStage.Failed -> "分享未完成"
        PhoneStage.Idle -> return
    }
    fun dismiss() {
        if (stage == PhoneStage.Confirm) share.decide(false) else share.close()
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = ::dismiss, sheetState = sheet, dragHandle = null) {
        Column(Modifier.fillMaxWidth().hingeWindowTapFeedback().navigationBarsPadding().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(heading, style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!initialized && stage != PhoneStage.Failed) {
                    HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(model.message.ifBlank { "正在准备设备…" })
                } else when (stage) {
                    PhoneStage.Choose -> PhoneTargetsContent(
                        remember(share.files) { share.files.map { PhoneItem(it.text("name"), it.number("sizeBytes"), it.text("mimeType")) } },
                        share.targets, model.ready, model.recentDevices, share.notice,
                        model.settings["cloudRelay"].asMap()["enabled"] == true, share::send, share::desktop, { restart++ },
                        { runCatching { model.activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } })
                    PhoneStage.Visible -> {
                        Text(model.identity.text("name"), style = MaterialTheme.typography.titleLarge)
                        if (share.pin.isNotEmpty()) Text("设备码 ${share.pin.take(8)}", color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.titleMedium)
                        Text("请在另一部手机上分享给 Hinge，再选择这台手机。保持此页打开，最多可见 10 分钟。")
                        HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    PhoneStage.Confirm -> share.offer?.let { PhoneConfirmation(it, share.code) }
                    PhoneStage.Waiting -> {
                        Text(share.peer, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                        if (share.code.isNotBlank()) Verification(share.code)
                        HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    PhoneStage.Receiving, PhoneStage.Sending -> {
                        val item = share.offer?.items?.getOrNull(share.index)
                        val row = share.files.getOrNull(share.index).orEmpty()
                        val total = item?.size ?: row.number("sizeBytes")
                        Text(share.peer, style = MaterialTheme.typography.titleMedium)
                        Text(item?.name ?: row.text("name"), maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                        HingeLinearProgressIndicator(progress = { (share.bytes.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth())
                        Text("${share.index + 1} / ${share.offer?.items?.size ?: share.files.size}　${formatBytes(share.bytes)} / ${formatBytes(total)}")
                    }
                    PhoneStage.Done, PhoneStage.Failed -> {
                        Text(share.notice, color = if (stage == PhoneStage.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        if (openError.isNotEmpty()) Text(openError, color = MaterialTheme.colorScheme.error)
                        if (share.received.isNotEmpty()) OriginalCard {
                            share.received.forEach { file ->
                                OriginalRow(file.name, "打开文件", "Symbols.open_in_new_rounded", singleLineTitle = true, action = {
                                    val result = model.activity.openReceivedWithSystem(file.path)
                                    if (result != ReceivedOpenResult.Opened) openError = result.message
                                })
                            }
                        }
                    }
                    else -> HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (share.receiving) PhoneHotspot(stage == PhoneStage.Visible)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically) {
                if (stage == PhoneStage.Confirm) {
                    TextButton(onClick = { share.decide(false) }) { Text("拒绝") }
                    HingeFilledButton(onClick = { share.decide(true) }) { Text("接收") }
                } else if (stage == PhoneStage.Done || stage == PhoneStage.Failed) {
                    if (share.canReselect) TextButton(onClick = share::reselect) { Text("重选设备") }
                    else TextButton(onClick = { share.close(); history() }) { Text("传输记录") }
                    HingeFilledButton(onClick = share::close) { Text("关闭") }
                } else TextButton(onClick = ::dismiss) { Text(if (stage == PhoneStage.Visible) "停止接收" else "取消") }
            }
        }
    }
}
