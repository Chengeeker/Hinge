@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)
package com.hinge.office

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberPcWallpaper(model: HingeModel, deviceId: String, connectionId: String): Bitmap? {
    var bitmap by remember(deviceId) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(deviceId, model.pcWallpaperRevision) {
        if (deviceId.isNotBlank()) {
            bitmap = withContext(Dispatchers.IO) { model.loadCachedPcWallpaper(deviceId) }
        }
    }
    LaunchedEffect(deviceId, connectionId) {
        if (deviceId.isNotBlank() && connectionId.isNotBlank()) {
            model.syncPcWallpaper(deviceId, connectionId)
        }
    }
    return bitmap
}

@Composable
internal fun ComputerHeroBanner(
    wallpaper: Bitmap? = null,
    showBottomScrim: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier.background(Color(0xFF0A0314))) {
        if (wallpaper != null) {
            Image(
                bitmap = wallpaper.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (showBottomScrim) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Transparent, Color(0xBB000000)),
                            ),
                        ),
                )
            }
        } else {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color(0xFF0B0218), Color(0xFF28053B), Color(0xFF140212)),
                    ),
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xAAFF4E8C),
                            Color(0x889C1FA6),
                            Color(0x3335138C),
                            Color.Transparent,
                        ),
                        center = Offset(w * 0.50f, h * 0.92f),
                        radius = maxOf(w, h) * 0.85f,
                    ),
                    center = Offset(w * 0.50f, h * 0.92f),
                    radius = maxOf(w, h) * 0.85f,
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x552962FF), Color.Transparent),
                        center = Offset(w * 0.24f, h * 0.42f),
                        radius = minOf(w, h) * 0.68f,
                    ),
                    center = Offset(w * 0.24f, h * 0.42f),
                    radius = minOf(w, h) * 0.68f,
                )
                val rimRadius = minOf(w, h) * 0.68f
                drawCircle(
                    brush = Brush.sweepGradient(
                        colors = listOf(
                            Color(0xFFFFA3C7),
                            Color(0xFFFFD6A5),
                            Color(0xFF7B2FF7),
                            Color(0xFF2563EB),
                            Color(0xFFFFA3C7),
                        ),
                        center = Offset(w * 0.5f, h * 0.28f),
                    ),
                    center = Offset(w * 0.5f, h * 0.28f),
                    radius = rimRadius,
                    style = Stroke(width = maxOf(2f, minOf(w, h) * 0.018f)),
                    alpha = 0.55f,
                )
            }
        }
        content()
    }
}

@Composable
private fun PcAppIcon(
    name: String,
    bitmap: Bitmap?,
    size: Dp = 38.dp,
) {
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = name,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(size).clip(RoundedCornerShape(8.dp)),
        )
    } else {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(size),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    name.take(1).uppercase(),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
    }
}

@Composable
internal fun StatusPill(label: String, color: Color, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = Color(0xCC111118),
    ) {
        Row(
            Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(color))
            Text(label, color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

private fun peerStatusVisual(
    connected: Boolean,
    connecting: Boolean,
    checking: Boolean,
    nearby: Boolean,
    relayOnline: Boolean = false,
): Pair<String, Color> =
    when {
        connected -> "在线" to Color(0xFF34D343)
        connecting -> "连接中" to Color(0xFFFBBF24)
        checking -> "确认中" to Color(0xFFFBBF24)
        nearby -> "可连接" to Color(0xFF60A5FA)
        relayOnline -> "公网在线" to Color(0xFF38BDF8)
        else -> "离线" to Color(0xFF9CA3AF)
    }

@Composable
internal fun ComputerHomeCard(
    model: HingeModel,
    deviceId: String,
    connectionId: String,
    name: String,
    connected: Boolean,
    connecting: Boolean,
    checking: Boolean,
    nearby: Boolean,
    relayOnline: Boolean = false,
    deviceIdHint: String? = null,
    onPreviewClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val (statusText, statusColor) = peerStatusVisual(connected, connecting, checking, nearby, relayOnline)
    val wallpaper = rememberPcWallpaper(model, deviceId, connectionId)
    Surface(
        modifier = Modifier.fillMaxWidth().height(104.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            ComputerHeroBanner(
                wallpaper = wallpaper,
                modifier = Modifier.weight(0.42f).fillMaxHeight().clickable(onClick = onPreviewClick ?: onClick),
            ) {
                StatusPill(statusText, statusColor, Modifier.align(Alignment.TopStart).padding(8.dp))
            }
            Row(
                Modifier.weight(0.58f).fillMaxHeight().clickable(onClick = onClick).padding(start = 16.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        name.ifBlank { "电脑" },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Color(0xFF2563EB),
                            modifier = Modifier.size(22.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                HIcon("Symbols.window_rounded", size = 14.dp, color = Color.White)
                            }
                        }
                        if (!deviceIdHint.isNullOrBlank()) {
                            Text(
                                deviceIdHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                HIcon("Symbols.chevron_right_rounded", size = 20.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun resolveDetailPeer(model: HingeModel): Pair<ShareRow, ShareRow?> {
    val selectedId = model.selectedPeer.text("deviceId")
    val session = if (selectedId.isNotBlank()) {
        model.ready.firstOrNull { sameDeviceId(it.text("deviceId"), selectedId) }
    } else model.ready.firstOrNull()
    val peer = session
        ?: model.devices.firstOrNull { sameDeviceId(it.text("deviceId"), selectedId) }
        ?: model.recentDevices.firstOrNull { sameDeviceId(it.text("deviceId"), selectedId) }
        ?: model.selectedPeer.takeIf { selectedId.isNotBlank() }
        ?: model.recentDevices.firstOrNull()
        ?: emptyMap()
    return peer to session
}

@Composable
internal fun ComputerDetailPage(model: HingeModel, open: (String) -> Unit, back: () -> Unit) {
    val (peer, session) = resolveDetailPeer(model)
    val deviceId = peer.text("deviceId")
    val displayName = peer.text("name").ifBlank { "电脑" }
    val connected = session != null
    val connectionId = session?.text("connectionId").orEmpty()
    val nearby = model.devices.any { sameDeviceId(it.text("deviceId"), deviceId) }
    val connecting = sameDeviceId(model.connectingDevice, deviceId)
    val checking = !connected && model.isCheckingConnection(deviceId)
    val relayOnline = !connected && !nearby && model.deviceReachability(deviceId) == DeviceReachability.RELAY_ONLINE
    val relayDesktopReady = relayOnline && DesktopRelayStore.configured(model.activity, deviceId)
    val (statusText, statusColor) = peerStatusVisual(connected, connecting, checking, nearby, relayOnline)
    val canWake = deviceId.isNotBlank() && WakeOnLan.trustedComputer(model.recentDevices, deviceId) != null
    val wallpaper = rememberPcWallpaper(model, deviceId, connectionId)

    var pinnedApps by remember(deviceId) { mutableStateOf(model.loadPinnedPcApps(deviceId)) }
    val appIcons = remember(deviceId) { mutableStateMapOf<String, Bitmap?>() }
    var showAddApp by remember { mutableStateOf(false) }
    var showMoreSheet by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showWakeForm by remember { mutableStateOf(false) }
    var showForgetDialog by remember { mutableStateOf(false) }
    var editingPinned by remember { mutableStateOf(false) }
    var pendingOpenDesktop by remember(deviceId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(deviceId, nearby, connected, connecting, checking) {
        if (deviceId.isNotBlank() && nearby && !connected && !connecting && !checking) {
            model.connectPeer(peer, automatic = true)
        }
    }

    LaunchedEffect(connected, pendingOpenDesktop, connecting) {
        if (!pendingOpenDesktop) return@LaunchedEffect
        if (connected && session != null) {
            pendingOpenDesktop = false
            model.selectedPeer = session
            open("电脑桌面")
        } else if (!connecting && !nearby) {
            pendingOpenDesktop = false
        }
    }

    // Load cached icons for pinned apps immediately, then fetch missing ones when connected.
    LaunchedEffect(pinnedApps, connectionId) {
        val missing = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            pinnedApps.forEach { app ->
                val path = app.text("path")
                if (path.isNotBlank() && appIcons[path] == null) {
                    val cached = model.loadCachedPcAppIcon(path)
                    if (cached != null) appIcons[path] = cached
                    else missing.add(path)
                }
            }
        }
        if (connected && connectionId.isNotBlank() && missing.isNotEmpty()) {
            missing.chunked(25).forEach { batch ->
                runCatching {
                    model.requestDesktopControl(connectionId, "pcAppIcons", mapOf("paths" to batch), timeoutMs = 15_000L)
                }.onSuccess { reply ->
                    val map = reply["icons"].asMap()
                    map.forEach { (path, raw) ->
                        val b64 = raw?.toString().orEmpty()
                        if (b64.isNotBlank()) {
                            model.savePcAppIcon(path, b64)?.let { appIcons[path] = it }
                        }
                    }
                }
            }
        }
    }

    fun enterDesktop() {
        when {
            connected -> {
                model.selectedPeer = session
                open("电脑桌面")
            }
            checking -> {
                model.run { model.api.call("wakeConnection") }
                model.message = "正在重新确认电脑连接，请稍候"
            }
            nearby -> {
                pendingOpenDesktop = true
                model.connectPeer(peer)
                model.message = "正在连接电脑，连上后将自动进入桌面"
            }
            relayDesktopReady -> {
                val route = runCatching { TunnelRoute.relay(model.activity, deviceId) }.getOrNull()
                if (route != null) {
                    model.selectedPeer = peer + mapOf("remoteAddress" to route.host, "tunnel" to route,
                        "connectionId" to "tunnel-${java.util.UUID.randomUUID()}")
                    model.desktop = emptyMap()
                    open("电脑桌面")
                } else {
                    open("外网远控")
                }
            }
            relayOnline -> {
                model.message = "电脑当前公网在线（未连局域网），文件可经中继发送，远程控制需先同步公网远控配置或连入同一局域网。"
            }
            canWake -> showWakeForm = true
            else -> open("连接设备")
        }
    }

    fun launchPcApp(app: Map<String, Any?>) {
        if (!connected || connectionId.isBlank()) {
            model.message = if (relayOnline) "电脑公网在线但未连局域网，启动应用需直连局域网" else "电脑未在线，请先连接"
            return
        }
        val path = app.text("path")
        val name = app.text("name")
        scope.launch {
            runCatching {
                model.requestDesktopControl(connectionId, "pcLaunchApp", mapOf("path" to path), timeoutMs = 8_000L)
            }.onSuccess { reply ->
                if (reply["ok"] == true) model.message = "已在电脑打开 $name"
                else model.message = reply.text("error").ifBlank { "无法打开 $name" }
            }.onFailure {
                model.message = it.message ?: "启动失败"
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                expandedHeight = 56.dp,
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusPill(statusText, statusColor)
                        Text(
                            displayName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    }
                },
                navigationIcon = { HingeBackButton(back) },
                actions = {
                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            HIcon("Symbols.more_vert_rounded", "更多操作")
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                            modifier = Modifier.hingeWindowTapFeedback(),
                        ) {
                            if (connected) {
                                DropdownMenuItem(
                                    text = { Text("断开连接") },
                                    onClick = { showMenu = false; model.disconnect(session) },
                                )
                            } else if (nearby) {
                                DropdownMenuItem(
                                    text = { Text("连接电脑") },
                                    onClick = { showMenu = false; model.connectPeer(peer) },
                                )
                            }
                            if (canWake && !connected) {
                                DropdownMenuItem(
                                    text = { Text("远程开机") },
                                    onClick = { showMenu = false; showWakeForm = true },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("已连接的电脑") },
                                onClick = { showMenu = false; open("已连接的机型") },
                            )
                            if (deviceId.isNotBlank() && model.recentDevices.any { sameDeviceId(it.text("deviceId"), deviceId) }) {
                                DropdownMenuItem(
                                    text = { Text("移除历史记录") },
                                    onClick = { showMenu = false; showForgetDialog = true },
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(Modifier.fillMaxWidth()) {
                    ComputerHeroBanner(
                        wallpaper = wallpaper,
                        showBottomScrim = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(196.dp)
                            .clickable(onClick = ::enterDesktop),
                    ) {
                        Row(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                when {
                                    connected -> "进入桌面"
                                    nearby -> "连接电脑"
                                    relayDesktopReady -> "公网桌面"
                                    relayOnline -> "公网在线 · 未连局域网"
                                    canWake -> "远程开机"
                                    else -> "进入桌面"
                                },
                                color = Color.White,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.width(2.dp))
                            HIcon("Symbols.chevron_right_rounded", size = 20.dp, color = Color.White)
                        }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 14.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DetailQuickAction("文件传输", "Symbols.drive_file_move_rounded", Modifier.weight(1f)) {
                            model.selectedPeer = session ?: peer
                            open("电脑文件传输")
                        }
                        DetailQuickAction("触控板", "Symbols.touch_app_rounded", Modifier.weight(1f)) {
                            if (connected) {
                                model.selectedPeer = session
                                open("触控板")
                            } else model.message = "请先连接电脑"
                        }
                        if (connected) {
                            DetailQuickAction("游戏模式", "Symbols.sports_esports_rounded", Modifier.weight(1f)) {
                                model.selectedPeer = session
                                open("游戏模式")
                            }
                        } else {
                            DetailQuickAction("远程开机", "Symbols.power_settings_new_rounded", Modifier.weight(1f)) {
                                if (canWake) showWakeForm = true else model.message = "请先在局域网配对并开启桌面控制"
                            }
                        }
                        DetailQuickAction("更多", "Symbols.grid_view_rounded", Modifier.weight(1f)) {
                            showMoreSheet = true
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OriginalSectionHeading("快速启动", Modifier.weight(1f))
                    if (pinnedApps.isNotEmpty()) {
                        TextButton(onClick = { editingPinned = !editingPinned }) {
                            Text(if (editingPinned) "完成" else "管理")
                        }
                    }
                }

                if (pinnedApps.isEmpty()) {
                    val outlineColor = MaterialTheme.colorScheme.outlineVariant
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(220.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .drawBehind {
                                drawRoundRect(
                                    color = outlineColor,
                                    style = Stroke(
                                        width = 1.5.dp.toPx(),
                                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f)),
                                    ),
                                    cornerRadius = CornerRadius(20.dp.toPx(), 20.dp.toPx()),
                                )
                            }
                            .clickable {
                                if (!connected) model.message = "请先连接电脑以读取 Windows 应用"
                                else showAddApp = true
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier.size(48.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    HIcon("Symbols.add_rounded", size = 24.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Text(
                                "添加应用",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    val rows = (pinnedApps + mapOf("__add__" to true)).chunked(3)
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        rows.forEach { rowItems ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                rowItems.forEach { item ->
                                    if (item["__add__"] == true) {
                                        Surface(
                                            onClick = {
                                                if (!connected) model.message = "请先连接电脑以读取 Windows 应用"
                                                else showAddApp = true
                                            },
                                            modifier = Modifier.weight(1f).height(96.dp),
                                            shape = RoundedCornerShape(16.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainer,
                                        ) {
                                            Column(
                                                Modifier.fillMaxSize().padding(8.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.Center,
                                            ) {
                                                HIcon("Symbols.add_rounded", size = 26.dp, color = MaterialTheme.colorScheme.primary)
                                                Spacer(Modifier.height(6.dp))
                                                Text("添加应用", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                            }
                                        }
                                    } else {
                                        val appName = item.text("name")
                                        val appPath = item.text("path")
                                        Surface(
                                            onClick = {
                                                if (editingPinned) {
                                                    val next = pinnedApps.filterNot { it.text("path") == appPath }
                                                    pinnedApps = next
                                                    model.savePinnedPcApps(deviceId, next)
                                                } else launchPcApp(item)
                                            },
                                            modifier = Modifier.weight(1f).height(96.dp),
                                            shape = RoundedCornerShape(16.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainer,
                                        ) {
                                            Box(Modifier.fillMaxSize()) {
                                                if (editingPinned) {
                                                    Box(
                                                        Modifier
                                                            .align(Alignment.TopEnd)
                                                            .padding(6.dp)
                                                            .size(18.dp)
                                                            .clip(CircleShape)
                                                            .background(MaterialTheme.colorScheme.error),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        HIcon("Symbols.close_rounded", "移除", size = 12.dp, color = MaterialTheme.colorScheme.onError)
                                                    }
                                                }
                                                Column(
                                                    Modifier.fillMaxSize().padding(10.dp),
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.Center,
                                                ) {
                                                    PcAppIcon(appName, appIcons[appPath], size = 38.dp)
                                                    Spacer(Modifier.height(6.dp))
                                                    Text(
                                                        appName,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        textAlign = TextAlign.Center,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                repeat(3 - rowItems.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showAddApp && connected && connectionId.isNotBlank()) {
        AddWindowsAppSheet(
            model = model,
            connectionId = connectionId,
            pinnedPaths = pinnedApps.map { it.text("path") }.toSet(),
            appIcons = appIcons,
            dismiss = { showAddApp = false },
            toggleApp = { app ->
                val path = app.text("path")
                val exists = pinnedApps.any { it.text("path") == path }
                val next = if (exists) {
                    pinnedApps.filterNot { it.text("path") == path }
                } else {
                    pinnedApps + mapOf("id" to app.text("id"), "name" to app.text("name"), "path" to path)
                }
                pinnedApps = next
                model.savePinnedPcApps(deviceId, next)
            },
        )
    }

    if (showMoreSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showMoreSheet = false }, sheetState = sheetState) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .hingeWindowTapFeedback()
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            ) {
                Text("更多功能", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
                OriginalRow("公网远控", icon = "Symbols.cloud_rounded", action = {
                    showMoreSheet = false; open("公网远控")
                })
                if (canWake) {
                    OriginalRow("远程开机", icon = "Symbols.power_settings_new_rounded", action = {
                        showMoreSheet = false; showWakeForm = true
                    })
                }
                OriginalRow("已连接的电脑", icon = "Symbols.devices_rounded", action = {
                    showMoreSheet = false; open("已连接的机型")
                })
                OriginalRow("连接电脑", icon = "Symbols.add_link_rounded", action = {
                    showMoreSheet = false; open("连接设备")
                })
                if (connected) {
                    OriginalRow("断开连接", icon = "Symbols.link_off_rounded", iconColor = MaterialTheme.colorScheme.error, action = {
                        showMoreSheet = false; model.disconnect(session)
                    })
                }
            }
        }
    }

    if (showWakeForm && deviceId.isNotBlank()) {
        BasicAlertDialog(onDismissRequest = { showWakeForm = false }) {
            WakeComputerForm(
                name = displayName,
                savedMac = model.wakeMac(deviceId),
                savedIp = model.wakeAddress(deviceId),
                dismiss = { showWakeForm = false },
                send = { mac, address ->
                    showWakeForm = false
                    model.wakeComputer(deviceId, mac, address)
                },
            )
        }
    }

    if (showForgetDialog && deviceId.isNotBlank()) {
        ForgetComputerDialog(
            name = displayName,
            dismiss = { showForgetDialog = false },
            confirm = {
                showForgetDialog = false
                model.run {
                    model.forgetComputer(deviceId)
                    back()
                }
            },
        )
    }
}

@Composable
private fun DetailQuickAction(title: String, icon: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HIcon(icon, size = 22.dp, color = MaterialTheme.colorScheme.onSurface)
        Text(
            title,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AddWindowsAppSheet(
    model: HingeModel,
    connectionId: String,
    pinnedPaths: Set<String>,
    appIcons: MutableMap<String, Bitmap?>,
    dismiss: () -> Unit,
    toggleApp: (Map<String, Any?>) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var apps by remember { mutableStateOf<List<Map<String, Any?>>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }

    LaunchedEffect(connectionId, revision) {
        loading = true
        error = ""
        runCatching {
            model.requestDesktopControl(connectionId, "pcApps", timeoutMs = 12_000L)
        }.onSuccess { reply ->
            if (reply["ok"] == true) {
                apps = reply["apps"].asRows()
            } else {
                error = reply.text("error").ifBlank { "无法读取电脑应用列表" }
            }
        }.onFailure {
            error = it.message ?: "读取电脑应用超时，请确认电脑端已更新"
        }
        loading = false
    }

    // Load cached icons first, then request missing icons from Windows in batches.
    LaunchedEffect(apps, connectionId) {
        if (apps.isEmpty()) return@LaunchedEffect
        val missing = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            apps.forEach { app ->
                val path = app.text("path")
                if (path.isNotBlank() && appIcons[path] == null) {
                    val cached = model.loadCachedPcAppIcon(path)
                    if (cached != null) appIcons[path] = cached
                    else missing.add(path)
                }
            }
        }
        missing.chunked(25).forEach { batch ->
            runCatching {
                model.requestDesktopControl(connectionId, "pcAppIcons", mapOf("paths" to batch), timeoutMs = 15_000L)
            }.onSuccess { reply ->
                val map = reply["icons"].asMap()
                map.forEach { (path, raw) ->
                    val b64 = raw?.toString().orEmpty()
                    if (b64.isNotBlank()) {
                        model.savePcAppIcon(path, b64)?.let { appIcons[path] = it }
                    }
                }
            }
        }
    }

    val filtered = remember(apps, query) {
        val q = query.trim()
        if (q.isEmpty()) apps
        else apps.filter {
            it.text("name").contains(q, ignoreCase = true) ||
                it.text("folder").contains(q, ignoreCase = true)
        }
    }

    ModalBottomSheet(onDismissRequest = dismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .hingeWindowTapFeedback()
                .navigationBarsPadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("添加 Windows 应用", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                IconButton(onClick = { revision++ }, enabled = !loading) {
                    HIcon("Symbols.refresh_rounded", "刷新")
                }
            }
            HingeTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                placeholder = { Text("搜索电脑应用") },
                maxLines = 1,
            )
            when {
                loading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    HingeCircularProgressIndicator()
                }
                error.isNotEmpty() -> Box(Modifier.fillMaxWidth().weight(1f).padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(error, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                        HingeTonalButton(onClick = { revision++ }) { Text("重试") }
                    }
                }
                filtered.isEmpty() -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text("没有找到匹配的应用", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    items(filtered, key = { it.text("path") }) { app ->
                        val path = app.text("path")
                        val added = path in pinnedPaths
                        val name = app.text("name")
                        val folder = app.text("folder")
                        OriginalRow(
                            title = name,
                            subtitle = folder.ifBlank { null },
                            leading = { PcAppIcon(name, appIcons[path], size = 36.dp) },
                            trailing = {
                                Text(
                                    if (added) "已添加" else "添加",
                                    color = if (added) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            },
                            action = { toggleApp(app) },
                            showActionChevron = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ComputerFileTransferPage(model: HingeModel, back: () -> Unit) {
    val (peer, session) = resolveDetailPeer(model)
    val deviceId = peer.text("deviceId")
    val displayName = peer.text("name").ifBlank { "电脑" }
    val connected = session != null
    val connectionId = session?.text("connectionId").orEmpty()

    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty() && deviceId.isNotBlank()) model.sendUrisToComputer(uris, deviceId)
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && deviceId.isNotBlank()) model.sendUrisToComputer(uris, deviceId)
    }

    var showPcBrowser by remember { mutableStateOf(false) }
    var receivedExpanded by remember { mutableStateOf(true) }
    var sentExpanded by remember { mutableStateOf(true) }
    var receiveDir by remember { mutableStateOf("") }
    var clearTargets by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(connectionId) {
        if (connected && connectionId.isNotBlank()) {
            runCatching {
                model.requestDesktopControl(connectionId, "pcReceiveInfo", timeoutMs = 6_000L)
            }.onSuccess { reply ->
                if (reply["ok"] == true) receiveDir = reply.text("receiveDir")
            }
        }
    }

    val peerHistory = remember(model.history, deviceId, displayName) {
        val matched = model.history.filter { row ->
            (deviceId.isNotBlank() && sameDeviceId(row.text("deviceId"), deviceId)) ||
                (displayName.isNotBlank() && row.text("deviceName").equals(displayName, ignoreCase = true))
        }
        matched.ifEmpty { if (deviceId.isBlank()) model.history else emptyList() }
    }
    val activeRows = peerHistory.filter { it.transferActive() }
    val receivedRows = peerHistory.filter { !it.transferActive() && it.text("direction") != "send" }
    val sentRows = peerHistory.filter { !it.transferActive() && it.text("direction") == "send" }

    fun openFile(path: String) {
        if (path.isBlank()) return
        model.run {
            when (model.api.call("openTransferHistoryFile", mapOf("path" to path))) {
                "opened" -> Unit
                "missing" -> model.message = "文件已移动或删除。"
                else -> model.message = "无法打开文件，请检查默认应用或文件访问权限。"
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                expandedHeight = 56.dp,
                title = {
                    Text(
                        displayName,
                        Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = back) { HIcon("Symbols.close_rounded", "关闭") }
                },
                actions = { Spacer(Modifier.width(48.dp)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                item("actions") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 20.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.Top,
                    ) {
                        TransferCircleAction(
                            title = "发送照片 & 视频",
                            icon = "Symbols.perm_media_rounded",
                            tint = Color(0xFF2563EB),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (deviceId.isBlank()) {
                                model.message = "请先选择电脑"
                            } else {
                                runCatching {
                                    mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                                }.onFailure { model.message = "无法打开系统相册选择器" }
                            }
                        }
                        TransferCircleAction(
                            title = "发送文件",
                            icon = "Symbols.folder_rounded",
                            tint = Color(0xFFF59E0B),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (deviceId.isBlank()) {
                                model.message = "请先选择电脑"
                            } else {
                                runCatching { filePicker.launch(arrayOf("*/*")) }
                                    .onFailure { model.message = "找不到系统文件选择器" }
                            }
                        }
                        TransferCircleAction(
                            title = "从电脑下载文件\n到手机",
                            icon = "Symbols.install_mobile_rounded",
                            tint = Color(0xFF3B82F6),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (!connected || connectionId.isBlank()) {
                                model.message = "电脑未在线，请先连接"
                            } else showPcBrowser = true
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }

                item("active-header") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "传输中 (${activeRows.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(activeRows, key = { "act-${it.text("id")}" }) { row ->
                    CompactTransferRow(row) {}
                }

                item("received-header") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { receivedExpanded = !receivedExpanded }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "已接收 (${receivedRows.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                        HIcon(
                            if (receivedExpanded) "Symbols.expand_less_rounded" else "Symbols.expand_more_rounded",
                            size = 18.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        if (receivedRows.isNotEmpty()) {
                            TextButton(
                                onClick = { clearTargets = receivedRows.filter { it.canClearTransfer() }.map { it.text("id") }.toSet() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                HIcon("Symbols.cleaning_services_rounded", size = 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(4.dp))
                                Text("清空记录", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
                if (receivedExpanded) {
                    items(receivedRows, key = { "rx-${it.text("id")}" }) { row ->
                        CompactTransferRow(row) { openFile(row.text("localFilePath")) }
                    }
                }

                item("sent-header") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { sentExpanded = !sentExpanded }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "已发送 (${sentRows.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                        HIcon(
                            if (sentExpanded) "Symbols.expand_less_rounded" else "Symbols.expand_more_rounded",
                            size = 18.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        if (sentRows.isNotEmpty()) {
                            TextButton(
                                onClick = { clearTargets = sentRows.filter { it.canClearTransfer() }.map { it.text("id") }.toSet() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                HIcon("Symbols.cleaning_services_rounded", size = 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(4.dp))
                                Text("清空记录", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
                if (sentExpanded) {
                    items(sentRows, key = { "tx-${it.text("id")}" }) { row ->
                        CompactTransferRow(row) { openFile(row.text("localFilePath")) }
                    }
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    if (receiveDir.isNotBlank()) "PC 端文件将保存至：\n$receiveDir"
                    else "PC 端文件将保存至默认下载目录（Downloads\\Hinge）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Text(
                    "可在 PC 端的设置中修改接收路径。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }

    if (showPcBrowser && connected && connectionId.isNotBlank()) {
        PcFileBrowserSheet(
            model = model,
            connectionId = connectionId,
            computerName = displayName,
            dismiss = { showPcBrowser = false },
        )
    }

    if (clearTargets.isNotEmpty()) {
        HingeAlertDialog(
            onDismissRequest = { clearTargets = emptySet() },
            title = { Text("清空这 ${clearTargets.size} 条记录？") },
            text = { Text("仅清理本机显示记录，不会删除已保存的文件。") },
            dismissButton = { TextButton(onClick = { clearTargets = emptySet() }) { Text("取消") } },
            confirmButton = {
                HingeFilledButton(onClick = { model.clearHistory(clearTargets); clearTargets = emptySet() }) {
                    Text("清空")
                }
            },
        )
    }
}

@Composable
private fun TransferCircleAction(
    title: String,
    icon: String,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.size(62.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                HIcon(icon, size = 28.dp, color = tint)
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            lineHeight = 16.sp,
            maxLines = 2,
        )
    }
}

@Composable
private fun CompactTransferRow(row: ShareRow, onClick: () -> Unit) {
    val fileName = row.text("fileName").ifBlank { "未命名文件" }
    val totalBytes = row.number("totalBytes")
    val transferred = row.number("bytesTransferred")
    val status = row.text("status")
    val active = row.transferActive()
    val dateText = row.text("updatedAt").take(10).split('-').let { parts ->
        if (parts.size == 3) "${parts[2]}/${parts[1]}/${parts[0]}" else ""
    }
    val sub = listOf(dateText, if (totalBytes > 0) formatBytes(totalBytes) else "")
        .filter { it.isNotBlank() }
        .joinToString(" - ")
    val icon = when (fileName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg", "png", "gif", "webp", "heic" -> "Symbols.image_rounded"
        "mp4", "mkv", "mov", "avi", "webm" -> "Symbols.movie_rounded"
        "apk", "apks", "apkm", "xapk", "exe", "msi", "deb" -> "Symbols.inventory_2_rounded"
        else -> "Symbols.description_rounded"
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = !active, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            HIcon(icon, size = 26.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(fileName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Text(
                    if (active) historyStatus(row) else sub.ifBlank { historyStatus(row) },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        if (status == "transferring" && totalBytes > 0) {
            Spacer(Modifier.height(6.dp))
            HingeLinearProgressIndicator(
                progress = { (transferred.toFloat() / totalBytes).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PcFileBrowserSheet(
    model: HingeModel,
    connectionId: String,
    computerName: String,
    dismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var currentPath by remember { mutableStateOf("") }
    var parentPath by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<Map<String, Any?>>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var downloadingPath by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(connectionId, currentPath, revision) {
        loading = true
        error = ""
        runCatching {
            model.requestDesktopControl(connectionId, "pcBrowse", mapOf("path" to currentPath), timeoutMs = 12_000L)
        }.onSuccess { reply ->
            if (reply["ok"] == true) {
                parentPath = reply.text("parent")
                items = reply["items"].asRows()
            } else {
                error = reply.text("error").ifBlank { "无法读取电脑目录" }
            }
        }.onFailure {
            error = it.message ?: "读取电脑目录超时，请确认电脑端已更新"
        }
        loading = false
    }

    fun requestDownload(item: Map<String, Any?>) {
        val path = item.text("path")
        val name = item.text("name")
        downloadingPath = path
        scope.launch {
            runCatching {
                model.requestDesktopControl(connectionId, "pcDownload", mapOf("path" to path), timeoutMs = 10_000L)
            }.onSuccess { reply ->
                if (reply["ok"] == true) {
                    model.message = "正在从电脑下载：$name"
                } else {
                    model.message = reply.text("error").ifBlank { "无法下载 $name" }
                }
            }.onFailure {
                model.message = it.message ?: "下载请求失败"
            }
            downloadingPath = ""
        }
    }

    ModalBottomSheet(onDismissRequest = dismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .hingeWindowTapFeedback()
                .navigationBarsPadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (currentPath.isNotBlank()) {
                    IconButton(onClick = { currentPath = parentPath }) {
                        HIcon("Symbols.arrow_back_rounded", "返回上级目录")
                    }
                } else {
                    Spacer(Modifier.width(8.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text("从 $computerName 下载", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    if (currentPath.isNotBlank()) {
                        Text(
                            currentPath,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    }
                }
                IconButton(onClick = { revision++ }, enabled = !loading) {
                    HIcon("Symbols.refresh_rounded", "刷新")
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            when {
                loading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    HingeCircularProgressIndicator()
                }
                error.isNotEmpty() -> Box(Modifier.fillMaxWidth().weight(1f).padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(error, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                        HingeTonalButton(onClick = { revision++ }) { Text("重试") }
                    }
                }
                items.isEmpty() -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text("这个文件夹是空的", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(bottom = 12.dp),
                ) {
                    items(items, key = { it.text("path") }) { item ->
                        val isDir = item["isDirectory"] == true
                        val isDrive = item["isDrive"] == true
                        val size = item.number("sizeBytes")
                        val itemPath = item.text("path")
                        OriginalRow(
                            title = item.text("name"),
                            subtitle = when {
                                isDrive && size > 0 -> "容量 ${formatBytes(size)}"
                                isDir -> null
                                else -> formatBytes(size)
                            },
                            icon = when {
                                isDrive -> "Symbols.storage_rounded"
                                isDir -> "Symbols.folder_rounded"
                                else -> "Symbols.description_rounded"
                            },
                            iconColor = if (isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            trailing = if (!isDir) {
                                {
                                    if (downloadingPath == itemPath) {
                                        HingeCircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else {
                                        HIcon("Symbols.download_rounded", "下载到手机", size = 20.dp, color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                            } else null,
                            action = {
                                if (isDir) currentPath = itemPath
                                else if (downloadingPath.isEmpty()) requestDownload(item)
                            },
                            singleLineTitle = true,
                        )
                    }
                }
            }
        }
    }
}
