package com.hinge.office

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

internal object OriginalIcons {
    private var codes:JSONObject?=null
    @Synchronized fun load(context:android.content.Context):JSONObject=codes?:JSONObject(context.assets.open("icon-codepoints.json").bufferedReader().use{it.readText()}).also{codes=it}
}

internal fun TextStyle.flutterFontSize(size:Float)=copy(fontSize=size.sp,lineHeight=(lineHeight.value*size/fontSize.value).sp)
internal val LocalHingeCompact = staticCompositionLocalOf { false }
internal val OriginalRowStartInset = 16.dp

@Composable fun HIcon(name: String, description: String? = null, size: Dp = if(LocalHingeCompact.current)20.dp else 24.dp, color: Color = LocalContentColor.current, filled: Boolean = false) {
    val context = LocalContext.current
    val icons = remember { OriginalIcons.load(context) }
    val code = icons.optInt(name, icons.optInt("Symbols.info_rounded", 0xe88e))
    val symbol = name.startsWith("Symbols") || !icons.has(name)
    val font = if (name in listOf("Symbols.home_rounded", "Symbols.workspaces_rounded", "Symbols.settings_rounded")) {
        Font(if (filled) R.font.glass_symbols_filled else R.font.glass_symbols_outline)
    } else if (symbol && filled && android.os.Build.VERSION.SDK_INT >= 26) {
        Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 1f)))
    } else Font(if (symbol) R.font.material_symbols_rounded else R.font.material_icons)
    val density = androidx.compose.ui.platform.LocalDensity.current
    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, fontScale = 1f)) {
    Text(String(Character.toChars(code)), modifier = Modifier.size(size).then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
        color = color, fontFamily = FontFamily(font),
        fontWeight=FontWeight.Normal, fontSize = size.value.sp, lineHeight = size.value.sp, textAlign = TextAlign.Center, maxLines = 1)
    }
}

@Composable fun originalPalette(seed: Long, dark: Boolean): ColorScheme {
    val context = LocalContext.current
    val palettes = remember { JSONObject(context.assets.open("palettes.json").bufferedReader().use { it.readText() }) }
    val colors = palettes.optJSONObject("${seed and 0xffffffffL}-$dark") ?: palettes.getJSONObject("4284960932-$dark")
    fun c(name: String) = Color(colors.getLong(name).toInt())
    return (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary=c("primary"), onPrimary=c("onPrimary"), primaryContainer=c("primaryContainer"), onPrimaryContainer=c("onPrimaryContainer"),
        secondary=c("secondary"), onSecondary=c("onSecondary"), secondaryContainer=c("secondaryContainer"), onSecondaryContainer=c("onSecondaryContainer"),
        tertiary=c("tertiary"), onTertiary=c("onTertiary"), tertiaryContainer=c("tertiaryContainer"), onTertiaryContainer=c("onTertiaryContainer"),
        background=c("surface"), surface=c("surface"), onBackground=c("onSurface"), onSurface=c("onSurface"), onSurfaceVariant=c("onSurfaceVariant"),
        surfaceDim=c("surfaceDim"), surfaceBright=c("surfaceBright"), surfaceContainerLowest=c("surfaceContainerLowest"), surfaceContainerLow=c("surfaceContainerLow"),
        surfaceContainer=c("surfaceContainer"), surfaceContainerHigh=c("surfaceContainerHigh"), surfaceContainerHighest=c("surfaceContainerHighest"),
        outline=c("outline"), outlineVariant=c("outlineVariant"), inverseSurface=c("inverseSurface"), inverseOnSurface=c("inverseOnSurface"), inversePrimary=c("inversePrimary"),
        error=c("error"), onError=c("onError"), errorContainer=c("errorContainer"), onErrorContainer=c("onErrorContainer"), scrim=c("scrim"))
}
fun hingeLegacyWeightDelta(level: Int) = listOf(0, -100, 50, 100, 200).getOrElse(level) { 0 }

fun hingeTypography(level: Int, scheme: ColorScheme? = null, adjustment: Int? = null): Typography {
    val delta = adjustment ?: hingeLegacyWeightDelta(level)
    fun role(size: Int, line: Float, weight: Int, spacing: Float = 0f, secondary: Boolean = false) =
        TextStyle(
            fontSize = size.sp,
            lineHeight = line.sp,
            fontWeight = FontWeight(((weight + delta + 50) / 100 * 100).coerceIn(100, 900)),
            letterSpacing = spacing.sp,
            color = if (secondary) scheme?.onSurfaceVariant ?: Color.Unspecified else Color.Unspecified,
        )
    return Typography(
        displayLarge = role(57, 63.84f, 450, -.25f),
        displayMedium = role(45, 52.2f, 450),
        displaySmall = role(36, 43.92f, 450),
        headlineLarge = role(32, 40f, 450),
        headlineMedium = role(28, 36.12f, 450),
        headlineSmall = role(24, 32f, 700),
        titleLarge = role(22, 28f, 700),
        titleMedium = role(18, 24f, 600),
        titleSmall = role(14, 20f, 600, secondary = true),
        bodyLarge = role(16, 24f, 500),
        bodyMedium = role(14, 20f, 400),
        bodySmall = role(12, 17f, 400, secondary = true),
        labelLarge = role(14, 20f, 600),
        labelMedium = role(12, 16f, 500),
        labelSmall = role(11, 16f, 550, .5f),
    )
}
@Composable
internal fun HingeSettingsCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    SegmentedSettingsSurface(color = MaterialTheme.colorScheme.settingsCardColor(MaterialTheme.colorScheme.surface), outerRadius = 20.dp, modifier = modifier, content = content)

@Composable fun OriginalCard(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.surfaceContainer, content: @Composable ColumnScope.() -> Unit) = Surface(modifier.fillMaxWidth(), shape=RoundedCornerShape(20.dp),color=color) { Column(content=content) }
@Composable fun OriginalRow(title: String, subtitle: String? = null, icon: String? = null, iconSlot: Dp = if(LocalHingeCompact.current)20.dp else 24.dp, action: (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null, titleStyle: TextStyle = MaterialTheme.typography.bodyLarge, subtitleStyle: TextStyle = MaterialTheme.typography.bodySmall, iconColor: Color = MaterialTheme.colorScheme.onSurfaceVariant, verticalInset: Dp = 0.dp, startPadding: Dp = if(LocalHingeCompact.current)12.dp else OriginalRowStartInset, endPadding: Dp = if(LocalHingeCompact.current)12.dp else 24.dp, leading: @Composable (() -> Unit)? = null, minHeight:Dp?=null, modifier: Modifier = Modifier, showActionChevron: Boolean = true, singleLineTitle: Boolean = false) {
    val rowGap=if(LocalHingeCompact.current)10.dp else 16.dp
    val verticalPadding=if(LocalHingeCompact.current)4.dp else 8.dp
    val isCurrent = action != null && LocalSelectedPane.current == title
    val rowModifier = if (isCurrent) modifier.background(MaterialTheme.colorScheme.secondaryContainer)
        .semantics { selected = true } else modifier
    Row(rowModifier.fillMaxWidth().then(if(action!=null) Modifier.clickable(onClick=action) else Modifier).heightIn(min=(minHeight?:if(LocalHingeCompact.current)48.dp else if(subtitle==null) 56.dp else 72.dp)+verticalInset*2).padding(start=startPadding,end=endPadding,top=verticalPadding+verticalInset,bottom=verticalPadding+verticalInset),verticalAlignment=Alignment.CenterVertically) {
        if(leading!=null){leading();Spacer(Modifier.width(rowGap))}
        else if(icon!=null) { Box(Modifier.width(iconSlot), contentAlignment=Alignment.Center) { HIcon(icon,color=iconColor) }; Spacer(Modifier.width(rowGap)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = titleStyle, maxLines = if (singleLineTitle) 1 else Int.MAX_VALUE,
                overflow = if (singleLineTitle) TextOverflow.MiddleEllipsis else TextOverflow.Clip)
            if (subtitle != null) Text(subtitle, style = subtitleStyle,
                color = if (subtitleStyle.color == Color.Unspecified) MaterialTheme.colorScheme.onSurfaceVariant else subtitleStyle.color)
        }
        if(trailing!=null || (action!=null && showActionChevron))Spacer(Modifier.width(rowGap))
        if(trailing!=null) trailing() else if(action!=null && showActionChevron) HIcon("Symbols.chevron_right_rounded",size=20.dp,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
internal fun sectionHeadingStyle(typography: androidx.compose.material3.Typography) =
    typography.bodyLarge.copy(fontWeight = typography.titleMedium.fontWeight)

@Composable fun OriginalSectionHeading(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, style = sectionHeadingStyle(MaterialTheme.typography))
}

@Composable fun OriginalSection(title: String, subtitle: String) {
    OriginalSectionHeading(title)
    Spacer(Modifier.height(4.dp))
    Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
@Composable fun OriginalError(title:String,message:String)=OriginalCard(color=MaterialTheme.colorScheme.errorContainer){OriginalRow(title,message,"Symbols.warning_rounded",iconColor=MaterialTheme.colorScheme.error)}
@Composable fun OriginalEmpty(icon:String,title:String,message:String,action:(@Composable ()->Unit)?=null)=OriginalCard{
    Column(Modifier.fillMaxWidth().padding(16.dp),horizontalAlignment=Alignment.CenterHorizontally){
        HIcon(icon,size=42.dp,color=MaterialTheme.colorScheme.primary);Spacer(Modifier.height(12.dp))
        Text(title,style=MaterialTheme.typography.titleMedium,textAlign=TextAlign.Center);Spacer(Modifier.height(6.dp));Text(message,style=MaterialTheme.typography.bodyMedium,textAlign=TextAlign.Center)
        if(action!=null){Spacer(Modifier.height(18.dp));action()}
    }
}
@Composable fun OriginalDeviceIcon(platform:String,size:Dp=44.dp){
    Box(Modifier.size(size).background(MaterialTheme.colorScheme.primaryContainer,androidx.compose.foundation.shape.CircleShape),contentAlignment=Alignment.Center){
        HIcon(when{platform.contains("android",true)->"Symbols.phone_android_rounded";platform.contains("windows",true)->"Symbols.desktop_windows_rounded";else->"Symbols.devices_other_rounded"},size=size*.55f,color=MaterialTheme.colorScheme.onPrimaryContainer)
    }
}
@Composable fun OriginalPage(floating: Boolean = false, topPadding: Dp = 8.dp, bottomPadding: Dp = 32.dp, content: @Composable ColumnScope.() -> Unit) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val bottom = if (floating) 136.dp + with(density) { WindowInsets.navigationBars.getBottom(this).toDp() } else bottomPadding
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start=16.dp,end=16.dp,top=topPadding,bottom=bottom), horizontalAlignment=Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max=1180.dp).fillMaxWidth(), content=content)
    }
}

@Composable fun OriginalHome(model: HingeModel, open: (String)->Unit) = OriginalPage(model.settings["floatingCapsuleNavigation"] == true) {
    val ready = model.ready
    val known = desktopShareTargets(ready, model.recentDevices)
    val peers = ready.ifEmpty {
        val nearby = model.devices.filter { row -> known.any { sameDeviceId(it.text("deviceId"), row.text("deviceId")) } }
        val suggested = nearby.singleOrNull() ?: if (nearby.isEmpty()) known.singleOrNull() ?: model.devices.singleOrNull() else null
        listOfNotNull(suggested)
    }
    var showId by remember { mutableStateOf(false) }
    Surface(onClick = { showId = !showId }, shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) {
            Text("Hinge Work",style=MaterialTheme.typography.titleLarge,color=MaterialTheme.colorScheme.onPrimaryContainer)
            Spacer(Modifier.height(8.dp))
            val id = model.identity.text("deviceId")
            val label = remember(id) { if (id.isBlank()) "" else java.security.MessageDigest.getInstance("SHA-256")
                .digest(id.lowercase().toByteArray()).take(3).joinToString("") { "%02X".format(it) } }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(model.identity.text("name").ifBlank { android.os.Build.MODEL },
                    modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                Spacer(Modifier.width(6.dp))
                HIcon("Symbols.info_rounded", if (showId) "收起本机标识" else "查看本机标识", size = 18.dp)
            }
            if (showId && label.isNotEmpty()) Text("本机标识 $label · 在电脑上区分同名手机",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }; BrandIcon(model) }
    }
    Spacer(Modifier.height(16.dp))
    PhoneActions(model) { open("传输记录") }
    Spacer(Modifier.height(16.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OriginalSectionHeading("我的电脑", Modifier.weight(1f))
        TextButton(onClick = { open("已连接的机型") }) {
            Text(if (ready.isNotEmpty()) "已连接 ${ready.size} 台" else "已连接的电脑")
            HIcon("Symbols.chevron_right_rounded", size = 18.dp)
        }
    }
    Spacer(Modifier.height(8.dp))
    if (peers.isEmpty()) {
        OriginalCard {
            OriginalRow(
                title = "暂无电脑",
                subtitle = "点击进入「已连接的电脑」添加或连接",
                icon = "Symbols.desktop_windows_rounded",
                action = { open("已连接的机型") },
            )
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            peers.forEach { peer ->
                val id = peer.text("deviceId")
                val connected = ready.any { sameDeviceId(it.text("deviceId"), id) }
                val checking = !connected && model.isCheckingConnection(id)
                val nearby = model.devices.any { sameDeviceId(it.text("deviceId"), id) }
                val connecting = sameDeviceId(model.connectingDevice, id)
                val relayOnline = !connected && !nearby && model.deviceReachability(id) == DeviceReachability.RELAY_ONLINE
                val duplicate = connectedDeviceLabel(peer, known) != peer.text("name")
                val readyPeer = ready.firstOrNull { sameDeviceId(it.text("deviceId"), id) }
                val connId = readyPeer?.text("connectionId").orEmpty()
                ComputerHomeCard(
                    model = model,
                    deviceId = id,
                    connectionId = connId,
                    name = peer.text("name"),
                    connected = connected,
                    connecting = connecting,
                    checking = checking,
                    nearby = nearby,
                    relayOnline = relayOnline,
                    deviceIdHint = if (duplicate) "ID ${id.take(8)}" else null,
                    onPreviewClick = {
                        when {
                            readyPeer != null -> {
                                model.selectedPeer = readyPeer
                                open("电脑桌面")
                            }
                            relayOnline && DesktopRelayStore.configured(model.activity, id) -> {
                                val route = runCatching { TunnelRoute.relay(model.activity, id) }.getOrNull()
                                if (route != null) {
                                    model.selectedPeer = peer + mapOf(
                                        "remoteAddress" to route.host,
                                        "tunnel" to route,
                                        "connectionId" to "tunnel-${java.util.UUID.randomUUID()}",
                                    )
                                    model.desktop = emptyMap()
                                    open("电脑桌面")
                                } else {
                                    model.selectedPeer = peer
                                    open("电脑详情")
                                }
                            }
                            nearby -> {
                                model.connectPeer(peer)
                                model.message = "正在连接电脑，连上后再次点击进入桌面"
                            }
                            else -> {
                                model.selectedPeer = peer
                                open("电脑详情")
                            }
                        }
                    },
                ) {
                    model.selectedPeer = readyPeer ?: peer
                    open("电脑详情")
                }
            }
        }
    }
    if (peers.isNotEmpty() || known.isNotEmpty()) {
        Spacer(Modifier.height(16.dp))
        PhoneStorageSummary(model)
    }
}

@Composable internal fun ComputerSummaryRow(
    peer: ShareRow, devices: List<ShareRow>, state: String, address: String, controls: @Composable () -> Unit,
) {
    val name = peer.text("name")
    val duplicate = connectedDeviceLabel(peer, devices) != name
    val status = if (duplicate) "$state · ID ${peer.text("deviceId").take(8)}" else state
    OriginalRow(name.ifBlank { "电脑" }, if (address.isBlank()) status else "$status\n$address",
        leading = { OriginalDeviceIcon(peer.text("platform", "windows"), 32.dp) },
        startPadding = 16.dp, endPadding = 12.dp, singleLineTitle = true, trailing = controls)
}

@Composable private fun BrandIcon(model:HingeModel){
    val name="${model.identity.text("manufacturer")} ${model.identity.text("model")}".lowercase()
    val asset=when{ "honor" in name->"honor.png";"vivo" in name->"vivo.png";listOf("xiaomi","redmi","poco").any{it in name}->"xiaomi.png";"samsung" in name||"galaxy" in name->"samsung.png";"huawei" in name->"huawei.png";"oppo" in name->"oppo.png";else->"android-default.jpg"}
    val bitmap by produceState<android.graphics.Bitmap?>(null,asset){value=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){model.activity.assets.open("brands/$asset").use{android.graphics.BitmapFactory.decodeStream(it)}}}
    Surface(Modifier.width(56.dp).height(48.dp),shape=RoundedCornerShape(8.dp),color=Color.White){bitmap?.let{androidx.compose.foundation.Image(it.asImageBitmap(),null,Modifier.padding(horizontal=6.dp),contentScale=androidx.compose.ui.layout.ContentScale.Fit)}}
}
@Composable private fun PhoneStorageSummary(model: HingeModel) {
    var storage by remember { mutableStateOf<ShareRow>(emptyMap()) }
    var failure by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(model.foreground) {
        loading = true
        failure = ""
        try {
            storage = model.api.call("storageInfo").asMap()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message.orEmpty()
        } finally { loading = false }
    }
    OriginalCard { Column(Modifier.padding(16.dp)) {
        if(loading)HingeLinearProgressIndicator(Modifier.fillMaxWidth())
        if(failure.isNotBlank()){Text(failure,Modifier.padding(vertical=8.dp),color=MaterialTheme.colorScheme.error);Spacer(Modifier.height(10.dp))}
        Text("手机存储",style=MaterialTheme.typography.labelLarge);Spacer(Modifier.height(8.dp))
        if(storage.isNotEmpty()){
            Row(verticalAlignment=Alignment.CenterVertically){HingeLinearProgressIndicator(progress={if(storage.number("totalBytes")>0)(storage.number("usedBytes").toFloat()/storage.number("totalBytes")).coerceIn(0f,1f)else 0f},trackColor=MaterialTheme.colorScheme.surfaceContainerHighest,modifier=Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(8.dp)));Spacer(Modifier.width(14.dp));Text("${formatBytes(storage.number("usedBytes"))} / ${formatBytes(storage.number("totalBytes"))}",style=MaterialTheme.typography.bodyMedium)}
            Spacer(Modifier.height(5.dp));Text("剩余 ${formatBytes(storage.number("freeBytes"))}",color=MaterialTheme.colorScheme.onSurfaceVariant)
        }else if(!loading)Text("当前设备没有返回存储信息",color=MaterialTheme.colorScheme.onSurfaceVariant)
    }}
}
@Composable fun OriginalWorkspace(model: HingeModel, open: (String)->Unit) {
    var notes by remember { mutableStateOf<List<WorkspaceRow>?>(null) }
    var tasks by remember { mutableStateOf<List<WorkspaceRow>?>(null) }
    val today = workspaceToday(model.foreground)
    LaunchedEffect(model.workspaceRevision) {
        notes = runCatching { model.api.call("loadNotes").asRows() }.getOrNull()
        tasks = runCatching { model.api.call("loadTasks").asRows() }.getOrNull()
    }
    var events by remember { mutableIntStateOf(0) }
    var qiliConnected by remember { mutableStateOf(false) }
    var albums by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        val status = runCatching { model.api.call("qiliStatus").asMap() }.getOrDefault(emptyMap())
        qiliConnected = status["enabled"] == true
        val cached = runCatching { model.api.call("qiliCachedEvents").asMap() }.getOrDefault(emptyMap())
        val cachedQili = cached["qiliRows"].asRows()
        val cachedPhone = cached["phoneRows"].asRows()
        val hidden = (status["hiddenSourceIds"] as? List<*>)?.mapNotNull { it?.toString() }?.toSet().orEmpty()
        if (cachedQili.isNotEmpty() || cachedPhone.isNotEmpty()) {
            events = CalendarEventDeduplicator.merge((cachedQili + cachedPhone).map(UnifiedCalendarEvent::fromMap), hidden).events.size
        }
        albums = runCatching { model.api.call("photoAlbums").asRows().size }.getOrDefault(0)
        if (cachedPhone.isEmpty()) {
            val phone = runCatching { model.api.call("calendarEvents").asRows() }.getOrDefault(emptyList())
            if (phone.isNotEmpty() || cachedQili.isNotEmpty()) {
                events = CalendarEventDeduplicator.merge((cachedQili + phone).map(UnifiedCalendarEvent::fromMap), hidden).events.size
            }
        }
    }
    val noteSummary = remember(notes) {
        notes?.let { all ->
            if (all.isEmpty()) null
            else buildList {
                add("${all.size} 篇笔记")
                val books = all.notebooks().size
                if (books > 0) add("$books 个笔记本")
                val pinned = all.count { it["pinned"] == true }
                if (pinned > 0) add("$pinned 篇置顶")
            }.joinToString(" · ")
        }
    }
    val taskSummary = remember(tasks, today) {
        tasks?.let { all ->
            val openTasks = all.filter { it["completed"] != true }
            val overdue = openTasks.count { it.dueDate()?.isBefore(today) == true }
            val due = openTasks.count { it.dueDate() == today }
            when {
                all.isEmpty() -> null
                openTasks.isEmpty() -> "${all.size} 项已完成"
                else -> buildList {
                    if (overdue > 0) add("逾期 $overdue")
                    if (due > 0) add("今天 $due")
                    add("${openTasks.size} 项未完成")
                }.joinToString(" · ")
            }
        }
    }
    OriginalPage(model.settings["floatingCapsuleNavigation"] == true) {
        SegmentedSettingsSurface(color = MaterialTheme.colorScheme.surfaceContainer, outerRadius = 20.dp) {
            OriginalRow("笔记", noteSummary, "Symbols.note_rounded", action = { open("笔记") },
                titleStyle = MaterialTheme.typography.bodyLarge, endPadding = 16.dp)
            OriginalRow("待办", taskSummary, "Symbols.checklist_rounded", action = { open("待办") },
                titleStyle = MaterialTheme.typography.bodyLarge, endPadding = 16.dp)
        }
        Spacer(Modifier.height(16.dp))
        SegmentedSettingsSurface(color = MaterialTheme.colorScheme.surfaceContainer, outerRadius = 20.dp) {
            listOf(Triple("日历", if (events > 0) "$events 条日程" else null, "calendar_month"),
                Triple("相册", if (albums > 0) "$albums 个相册" else null, "photo_library"),
                Triple("通知历史", null, "notifications")
            ).forEach { (title, subtitle, icon) ->
                OriginalRow(title, subtitle, "Symbols.${icon}_rounded", action = { open(title) },
                    titleStyle = MaterialTheme.typography.bodyLarge, endPadding = 16.dp)
            }
        }
    }
}
@Composable fun OriginalSettings(model:HingeModel,open:(String)->Unit)=OriginalPage(model.settings["floatingCapsuleNavigation"]==true) {
    @Composable fun section(title:String, content:@Composable ()->Unit) {
        Text(title,Modifier.padding(start=24.dp),style=MaterialTheme.typography.titleSmall.copy(fontSize=15.sp),color=MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.height(8.dp)); HingeSettingsCard(content=content); Spacer(Modifier.height(32.dp))
    }
    @Composable fun row(title:String,subtitle:String?,icon:String,target:String=title,action:()->Unit={open(target)})=OriginalRow(title,subtitle,"Symbols.${icon}_rounded",40.dp,action=action,titleStyle=MaterialTheme.typography.bodyLarge,endPadding=16.dp)
    section("常规") {
        row("个性化",null,"palette")
        row("配对码（可选）", if (model.settings.text("localPairingCode").isEmpty()) "已关闭" else "已开启", "password", "连接安全")
        row("存储设置",null,"folder_special","存储路径")
    }
    section("手机服务") {
        row("手机互传",null,"nearby_share")
        row("投屏与远控",null,"cast")
        row("无线 ADB",null,"adb")
        row("剪贴板同步",null,"content_paste")
        row("Cloud Relay",if(model.settings["cloudRelay"].asMap().text("deviceToken").isEmpty()) "未配置" else null,"cloud")
        row("默认应用",null,"open_in_new")
        row("短信同步",null,"sms")
    }
    val infoView = androidx.compose.ui.platform.LocalView.current
    val clickFeedback = LocalHingeSettingsClickFeedback.current
    val appInfo = dev.chengeeker.appinfo.rememberAppInfo(model.activity) { clickFeedback(infoView) }
    section("关于与支持") {
        row("权限管理", null, "admin_panel_settings")
        row("检查更新", null, "system_update", action = appInfo.check)
        row("开放源代码许可", null, "description", action = appInfo.licenses)
        row("隐私政策", null, "privacy_tip", action = appInfo.privacy)
        row("关于应用", "Hinge ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", "info", "关于")
    }
}

fun ColorScheme.withNativeRoles(values:Map<String,Long>,dark:Boolean):ColorScheme {
 val prefix=if(dark)"dark." else "light."
 fun c(name:String, fallback:Color)=values[prefix+name]?.let{Color(it.toInt())}?:fallback
 return copy(
  primary=c("primary",primary),
  onPrimary=c("onPrimary",onPrimary),
  primaryContainer=c("primaryContainer",primaryContainer),
  onPrimaryContainer=c("onPrimaryContainer",onPrimaryContainer),
  secondary=c("secondary",secondary),
  onSecondary=c("onSecondary",onSecondary),
  secondaryContainer=c("secondaryContainer",secondaryContainer),
  onSecondaryContainer=c("onSecondaryContainer",onSecondaryContainer),
  tertiary=c("tertiary",tertiary),
  onTertiary=c("onTertiary",onTertiary),
  tertiaryContainer=c("tertiaryContainer",tertiaryContainer),
  onTertiaryContainer=c("onTertiaryContainer",onTertiaryContainer),
  surface=c("surface",surface),
  onSurface=c("onSurface",onSurface),
  onSurfaceVariant=c("onSurfaceVariant",onSurfaceVariant),
  outline=c("outline",outline),
  outlineVariant=c("outlineVariant",outlineVariant),
  surfaceContainerLowest=c("surfaceContainerLowest",surfaceContainerLowest),
  surfaceContainerLow=c("surfaceContainerLow",surfaceContainerLow),
  surfaceContainer=c("surfaceContainer",surfaceContainer),
  surfaceContainerHigh=c("surfaceContainerHigh",surfaceContainerHigh),
  surfaceContainerHighest=c("surfaceContainerHighest",surfaceContainerHighest),
  surfaceBright=c("surfaceBright",surfaceBright),
  surfaceDim=c("surfaceDim",surfaceDim),
  error=c("error",error),
  onError=c("onError",onError),
  errorContainer=c("errorContainer",errorContainer),
  onErrorContainer=c("onErrorContainer",onErrorContainer),
  inversePrimary=c("inversePrimary",inversePrimary),
  inverseSurface=c("inverseSurface",inverseSurface),
  inverseOnSurface=c("onInverseSurface",inverseOnSurface),
 background=c("surface",surface),onBackground=c("onSurface",onSurface))
}

