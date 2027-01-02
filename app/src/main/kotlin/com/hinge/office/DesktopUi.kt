@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.hinge.office

import android.content.pm.ActivityInfo
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.*

@Composable fun DesktopPage(model: HingeModel, mode: String, active: Boolean, exit: () -> Unit) {
    val desktopMode = mode == "电脑桌面"
    val selected = remember(model.selectedPeer) { model.selectedPeer.ifEmpty { model.ready.firstOrNull().orEmpty() } }
    val tunnel = selected["tunnel"] as? TunnelRoute
    val options=remember(selected.text("deviceId"), tunnel) { DesktopOptions().apply {
        mapping=mode=="游戏模式"
        gameHaptics=model.settings["hapticFeedbackEnabled"]!=false
        if (tunnel != null) streamProfile = "dataSaver"
    } }
    LaunchedEffect(mode) {
        if (mode == "游戏模式") {
            model.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }
    DisposableEffect(Unit) {
        onDispose { model.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    val peer = when {
        tunnel != null -> selected.takeIf { it.isNotEmpty() }
        desktopMode -> readyRemotePeer(selected, model.connections.values)
            ?: selected.takeIf { it.isNotEmpty() && model.isConnectionReady(it.text("connectionId")) }
            ?: selected.takeIf {
                it.isNotEmpty() && model.remote?.let { r ->
                    r.desktopWatching && !r.isClosed && sameDeviceId(r.peer.text("deviceId"), it.text("deviceId"))
                } == true
            }
        model.foreground -> readyRemotePeer(selected, model.connections.values)
        else -> null
    }
    if (peer == null) {
        BackHandler(enabled = active, onBack = exit)
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            TopAppBar(title = { Text(mode) }, navigationIcon = { HingeBackButton(exit) })
            Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(if (selected.isEmpty()) "请先连接 Windows 电脑。" else "正在等待电脑重新连接…", textAlign = TextAlign.Center)
            }
        }
        return
    }
    var sensitivityDialog by remember{mutableStateOf(false)}
    var gameDocument by remember { mutableStateOf<PresetDocument?>(null) }
    val remote = remember(peer.text("connectionId"), desktopMode, model.remoteRevision, tunnel) {
        RemoteController(model, peer, desktopMode, options.streamProfile, options.streamAudio)
    }
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val railWidth=(LocalConfiguration.current.screenWidthDp*.07f).coerceIn(64f,72f).dp
    val density=androidx.compose.ui.platform.LocalDensity.current
    val cutouts=WindowInsets.displayCutout
    val railExtent=railWidth+with(density){maxOf(cutouts.getLeft(density,androidx.compose.ui.unit.LayoutDirection.Ltr),cutouts.getRight(density,androidx.compose.ui.unit.LayoutDirection.Ltr)).toDp()}
    val fullDesktop = desktopMode && (options.full || landscape || options.mapping)
    val showMappingControls = options.mapping && !options.zoomMode
    val showDesktopRails = fullDesktop && !showMappingControls
    LaunchedEffect(model.settings["remoteScrollMode"]) {
        options.naturalScroll = isNaturalScroll(model.settings)
    }
    LaunchedEffect(Unit) {
        gameDocument=loadGameDocument(model,desktopMode)
        if (desktopMode) {
            val peerId = peer.text("deviceId")
            options.direct = model.api.call("loadInputMode", mapOf("peerId" to "desktopInputMode.$peerId"), "hinge/desktop_video") == true
        }
        options.naturalScroll = isNaturalScroll(model.settings)
    }
    DisposableEffect(remote) {
        model.remote=remote
        if(!desktopMode) remote.start()
        onDispose { remote.close(); if(model.remote===remote) model.remote=null }
    }
    LaunchedEffect(model.desktop["sessionId"]){options.systemPending=false}
    LaunchedEffect(remote){if(desktopMode){while(!model.activity.desktopSurface.isAvailable)delay(30);remote.start()}}
    LaunchedEffect(model.presetRevision,options.editing){if(!options.editing){remote.releaseKeys();gameDocument=loadGameDocument(model,desktopMode)}}
    LaunchedEffect(options.actions,options.editing,options.presetPicker,options.gamePreferences,options.viewOnly,options.zoomMode){remote.releaseKeys()}
    DisposableEffect(fullDesktop,options.mapping){
        val controller=androidx.core.view.WindowCompat.getInsetsController(model.activity.window,model.activity.window.decorView)
        if(fullDesktop||options.mapping){controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars());controller.systemBarsBehavior=androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE}
        else controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        onDispose{controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())}
    }
    SideEffect{remote.allowRecovery=!options.systemPending}
    val statistics=desktopStatistics(model,desktopMode&&options.showStats)
    val canInput = remote.ready && !options.viewOnly && !options.systemPending && !options.zoomMode
    val canAdjustView = remote.ready && !options.systemPending
    val zoomLabel = if (options.zoomMode) "鼠标操作" else "缩放画面"
    val zoomIcon = if (options.zoomMode) "mouse" else "zoom_in"
    fun toggleZoomMode() {
        if (!canAdjustView) return
        remote.releaseKeys()
        options.zoomMode = !options.zoomMode
    }
    fun setDesktopFullscreen(full: Boolean) {
        remote.releaseKeys()
        options.full = full
        if (full) options.zoomMode = false else options.mapping = false
        model.activity.requestedOrientation = if (full) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    }
    BackHandler(enabled = active) {
        when {
            fullDesktop -> setDesktopFullscreen(false)
            options.mapping -> options.mapping = false
            else -> exit()
        }
    }
    fun shortcut(key:Int) { if(!canInput)return;remote.key(91,true);remote.key(key,true);remote.key(key,false);remote.key(91,false) }
    @Composable fun icon(name:String,label:String,enabled:Boolean=true,click:()->Unit) { IconButton(onClick=click,enabled=enabled){ HIcon("Icons.$name",label) } }
    @Composable fun rail(left:Boolean) {
        Box(Modifier.width(railExtent).fillMaxHeight().background(Color(0xff050505)).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + if(left)WindowInsetsSides.Left else WindowInsetsSides.Right))){
        Column(Modifier.width(railWidth).fillMaxHeight().align(if(left)Alignment.TopStart else Alignment.TopEnd).verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally) {
            @Composable fun button(label:String,name:String,enabled:Boolean=true,click:()->Unit) {
                val color=Color.White.copy(alpha=if(enabled)1f else .38f)
                Column(Modifier.fillMaxWidth().clickable(enabled=enabled,onClick=click).heightIn(min=64.dp).padding(horizontal=3.dp,vertical=8.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center){HIcon("Icons.$name",size=22.dp,color=color);Spacer(Modifier.height(3.dp));Text(label,color=color,fontSize=11.sp,lineHeight=12.1.sp,textAlign=TextAlign.Center,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)}
            }
            if (left) {
                if (options.mouseButtons) button("右键", "mouse_outlined", canInput) {
                    if (canInput) remote.input(Wire.input(4, 1))
                }
                button(zoomLabel, zoomIcon, canAdjustView, ::toggleZoomMode)
                button("显示桌面", "desktop_windows_outlined", canInput) { shortcut(68) }
                button("所有窗口", "grid_view", canInput) { shortcut(9) }
            } else {
                button("操作","tune",model.desktop.text("state") in listOf("ready","stats","format")){options.panelPage="操作";options.actions=true}
                button("显示","monitor",model.desktop.text("state") in listOf("ready","stats","format")){options.panelPage="显示";options.actions=true}
                button("键盘","keyboard",canInput){options.textInput=true}
                button("退出全屏","fullscreen_exit"){setDesktopFullscreen(false)}
            }
        }
        }
    }
    @Composable fun surface(modifier:Modifier) {
        Box(modifier.then(if(fullDesktop)Modifier else Modifier.border(1.dp,MaterialTheme.colorScheme.outlineVariant,RoundedCornerShape(20.dp)).clip(androidx.compose.foundation.shape.RoundedCornerShape(20.dp))).clipToBounds().background(if(desktopMode) Color.Black else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha=.55f))) {
            if(desktopMode) {
                val width = model.desktop.number("width",16).toFloat();val height=model.desktop.number("height",9).toFloat()
                BoxWithConstraints(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                    val videoWidth=minOf(maxWidth.value,maxHeight.value*width/height)
                    AndroidView(factory={model.activity.desktopSurface},modifier=Modifier.size(videoWidth.dp,(videoWidth*height/width).dp).graphicsLayer{scaleX=options.zoom;scaleY=options.zoom;translationX=options.panX;translationY=options.panY})
                }
            } else if(landscape)Row(Modifier.align(Alignment.BottomCenter).padding(bottom=12.dp)){listOf("左键","右键").forEach{Text(it,Modifier.weight(1f),textAlign=TextAlign.Center,style=MaterialTheme.typography.labelMedium)}}
            else Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                Text("单指移动 · 轻点左键\n双指轻点右键 · 双指滑动滚动\n双击后按住并移动以拖拽",textAlign=TextAlign.Center,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            key(remote) { AndroidView(
                factory = { GestureSurface(model.activity, remote) },
                modifier = Modifier.fillMaxSize(),
                update = {
                    it.sensitivity = options.sensitivity
                    it.isHapticFeedbackEnabled = model.settings["hapticFeedbackEnabled"] != false
                    it.desktop = desktopMode
                    it.panOnly = options.zoomMode
                    it.direct = options.direct && desktopMode && model.desktop["absoluteMouse"] == true
                    it.naturalScroll = options.naturalScroll
                    it.inputEnabled = (canInput || (options.zoomMode && canAdjustView)) &&
                        !options.actions && !options.editing && !options.presetPicker && !options.gamePreferences
                    it.aspect = model.desktop.number("width", 16).toFloat() / model.desktop.number("height", 9)
                    it.zoom = options.zoom
                    it.panX = options.panX
                    it.panY = options.panY
                    it.onViewChanged = { scale, x, y -> options.zoom = scale; options.panX = x; options.panY = y }
                    it.onDragVisualChanged = { visual -> options.dragVisual = visual }
                },
            ) }
            if(desktopMode&&model.desktop.text("state") !in listOf("ready","stats","format"))Column(Modifier.align(Alignment.Center).padding(20.dp),horizontalAlignment=Alignment.CenterHorizontally){
                Text(remote.status,color=Color.White,textAlign=TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                TextButton(enabled=model.desktop.text("state") in listOf("error","stopped")||remote.isClosed,
                    onClick={ if (tunnel == null) model.remoteRevision++ else exit() }) {
                    Text(if (tunnel == null) "重新连接" else "返回公网远控")
                }
            }
            if(desktopMode&&model.desktop.text("state") in listOf("ready","stats","format")){
                val inputLabel=if(options.zoomMode)"画面缩放 / 平移" else if(options.viewOnly)"仅观看" else if(options.mapping)"按键映射 · ${if(options.gameCamera)"游戏视角" else if(options.direct&&model.desktop["absoluteMouse"]==true)"直接触控" else "鼠标指针"}" else if(options.direct&&model.desktop["absoluteMouse"]==true)"直接触控" else "鼠标指针"
                val caption = if (tunnel == null) inputLabel else {
                    val warning = if (model.desktop["budgetReached"] == true) " · 已达月预算" else ""
                    "公网 · ${trafficSize(model.desktop.number("tunnelBytes"))}$warning · $inputLabel"
                }
                Text(caption,Modifier.align(Alignment.BottomStart).padding(start=12.dp,bottom=12.dp).background(Color.Black.copy(alpha=.54f),RoundedCornerShape(12.dp)).padding(horizontal=10.dp,vertical=6.dp),color=Color.White,style=MaterialTheme.typography.bodyMedium.flutterFontSize(12f))
                if (options.dragVisual != DesktopDragVisual.Idle && !options.zoomMode && !options.viewOnly) {
                    val dragLabel = if (options.dragVisual == DesktopDragVisual.Dragging) "拖 · 拖动中" else "拖 · 移动拖拽 / 松手右键"
                    Surface(
                        Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = 12.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = .92f),
                    ) {
                        Text(
                            dragLabel,
                            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            style = MaterialTheme.typography.labelLarge.flutterFontSize(12f),
                        )
                    }
                }
                if (options.zoom > 1.01f) {
                    Surface(
                        onClick = { options.zoom = 1f; options.panX = 0f; options.panY = 0f },
                        modifier = Modifier.align(Alignment.TopEnd).padding(end = 12.dp, top = 12.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = Color.Black.copy(alpha = .6f),
                    ) {
                        Text(
                            "${(options.zoom * 100).roundToInt()}% · 还原",
                            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge.flutterFontSize(12f),
                        )
                    }
                }
                if(options.showStats)Text(statistics.ifEmpty{remote.status},Modifier.align(Alignment.TopStart).padding(8.dp).fillMaxWidth().background(Color.Black.copy(alpha=.54f),RoundedCornerShape(8.dp)).padding(6.dp),color=Color.White,style=MaterialTheme.typography.bodyMedium.flutterFontSize(11f),maxLines=7,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
    val currentPreset=gameDocument?.let{d->d.presets.firstOrNull{it.id==d.selected}?:d.presets.first()}
    Box(Modifier.fillMaxSize()
        .then(if (options.actions) Modifier.clearAndSetSemantics {} else Modifier)
        .then(if(fullDesktop)Modifier else Modifier.windowInsetsPadding(WindowInsets.displayCutout))) {
        if(fullDesktop) {
            Row(Modifier.fillMaxSize().background(Color.Black)) {
                if (showDesktopRails) rail(true) else Spacer(Modifier.width(railExtent))
                surface(Modifier.weight(1f).fillMaxHeight())
                if (showDesktopRails) rail(false) else Spacer(Modifier.width(railExtent))
            }
        } else if(!desktopMode&&landscape&&!options.mapping)Column(Modifier.fillMaxSize().systemBarsPadding()){
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())){
                Row(verticalAlignment=Alignment.CenterVertically){HingeBackButton(exit);Text(remote.status,Modifier.weight(1f),maxLines=1,style=MaterialTheme.typography.titleSmall)
                    icon("sports_esports","游戏模式",enabled=canInput&&remote.supportsGameKeys){if(remote.ready&&remote.supportsGameKeys)options.mapping=true}
                    icon("speed","调节灵敏度"){sensitivityDialog=true};icon("keyboard","发送文本",enabled=canInput){options.textInput=true};icon("screen_rotation","切换竖屏"){model.activity.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}}
                Text("左侧轻点：左键 · 右侧轻点：右键 · 单指滑动：移动鼠标 · 双指滑动：滚动 · 左侧双击按住：拖拽",Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.bodySmall)
            }
            surface(Modifier.weight(3f).fillMaxWidth().padding(start=16.dp,top=4.dp,end=16.dp,bottom=8.dp))
        } else Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            TopAppBar(expandedHeight = 56.dp, title={
                Text(mode, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },navigationIcon={HingeBackButton(exit)},actions={
                if(desktopMode) { icon("tune","桌面操作"){options.panelPage="操作";options.actions=true};icon(zoomIcon,zoomLabel,enabled=canAdjustView,click=::toggleZoomMode);icon("fullscreen","全屏显示桌面"){setDesktopFullscreen(true)} }
                else { icon("screen_rotation","切换横屏"){model.activity.requestedOrientation=if(landscape)ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE};icon("sports_esports","游戏模式",enabled=canInput&&remote.supportsGameKeys){if(remote.supportsGameKeys){options.mapping=true;model.activity.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE}} }
                icon("keyboard","虚拟键盘输入",enabled=canInput){if(desktopMode){options.panelPage="键盘";options.actions=true}else options.textInput=true}
            })
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).padding(horizontal=16.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically){HIcon(if(remote.ready)"Icons.check_circle" else "Icons.info_outline",color=if(remote.ready)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant);Spacer(Modifier.width(16.dp));Text(remote.status,style=MaterialTheme.typography.bodyMedium)}
            if(!desktopMode) Row(Modifier.padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){ HIcon("Icons.speed",size=18.dp);Spacer(Modifier.width(8.dp));Text("灵敏度 ${"%.1f".format(options.sensitivity)}×",style=MaterialTheme.typography.bodySmall);HingeSlider(options.sensitivity,{options.sensitivity=it},valueRange=1.5f..5f,steps=13,enabled=canInput,modifier=Modifier.weight(1f)) }
            surface(Modifier.weight(1f).fillMaxWidth().padding(start=16.dp,top=4.dp,end=16.dp,bottom=8.dp))
            if(!desktopMode||options.mouseButtons) Row(Modifier.padding(start=16.dp,end=16.dp,bottom=12.dp,top=4.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                HingeTonalButton(onClick={remote.input(Wire.input(4))},enabled=canInput,modifier=Modifier.weight(1f)){Text("左键")}
                FilledTonalIconButton(onClick={options.textInput=true},enabled=canInput){HIcon("Icons.keyboard","发送文本")}
                HingeTonalButton(onClick={remote.input(Wire.input(4,1))},enabled=canInput,modifier=Modifier.weight(1f)){Text("右键")}
            }
            Text(if(desktopMode) "双指捏合缩放、滑动滚动、轻点右键；指针模式双击后按住或长按见「拖」再移动拖拽，触控模式按下即可拖拽，长按松手右键。" else "此功能传输控制输入，不显示电脑画面。${if(remote.encrypted)"当前控制流已加密。" else "当前局域网控制流未加密，请勿输入密码或敏感内容。"}",modifier=Modifier.padding(start=20.dp,end=20.dp,bottom=8.dp),style=MaterialTheme.typography.bodySmall,textAlign=TextAlign.Center)
        }
        if (showMappingControls && currentPreset != null) {
            Box(Modifier.fillMaxSize().then(if(fullDesktop)Modifier.windowInsetsPadding(WindowInsets.displayCutout)else Modifier)){
                key(remote) { GameOverlay(model,remote,currentPreset,desktopMode,options) }
                Row(Modifier.align(Alignment.TopCenter).padding(top=2.dp)){FilledTonalIconButton(onClick={options.mapping=false}){HIcon("Icons.close","退出按键映射")};if(desktopMode){Spacer(Modifier.width(8.dp));FilledTonalIconButton(onClick={remote.releaseKeys();options.actions=true}){HIcon("Icons.settings_outlined","按键映射设置")}}}
                if(!desktopMode)FilledTonalIconButton(onClick={remote.releaseKeys();options.presetPicker=true},modifier=Modifier.align(Alignment.TopEnd).padding(top=2.dp,end=8.dp)){HIcon("Icons.settings_outlined","游戏预设")}
                if(!remote.ready||!remote.supportsGameKeys)Surface(Modifier.align(Alignment.BottomCenter).padding(start=16.dp,end=16.dp,bottom=8.dp),shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.errorContainer){Text("控制已停止，所有按键已释放。请返回触控板重新连接。",Modifier.padding(12.dp),color=MaterialTheme.colorScheme.onErrorContainer)}
            }
        }
    }
    if(options.editing && currentPreset!=null) {
        remote.releaseKeys()
        PresetEditor(model,currentPreset,{options.editing=false}) { preset -> model.run {
            val doc=loadGameDocument(model,desktopMode);require(doc.presets.any{it.id==preset.id}){"该预设已在其他设备删除，请重新打开布局"};val next=doc.copy(presets=doc.presets.map{if(it.id==preset.id)preset else it})
            saveGameDocument(model,next,desktopMode);gameDocument=next;options.editing=false
        } }
    }
    if(model.desktop.text("state")=="verify" && desktopMode) HingeAlertDialog(onDismissRequest={remote.close();exit()},dismissOnClickOutside=false,title={Text("核对电脑桌面身份")},text={Text("请确认电脑也显示完全相同的身份码：\n\n${model.desktop.text("code")}\n\n两端一致后分别允许，后续无需重复确认。")},confirmButton={HingeFilledButton(onClick={model.run{model.api.call("confirm",mapOf("sessionId" to model.desktop.number("sessionId"),"allow" to true),"hinge/desktop_video");model.desktop=model.desktop+("state" to "connecting")}}){Text("身份码一致")}},dismissButton={TextButton(onClick={remote.close();exit()}){Text("拒绝")}})
    if(remote.needsKey) {
        var key by remember{mutableStateOf("")};var rememberKey by remember{mutableStateOf(true)}
        HingeAlertDialog(onDismissRequest={remote.close();exit()},title={Text("加密远控密钥")},text={Column{HingeTextField(key,{key=it},label={Text("Windows 投屏与远控 → 手机远控电脑 → 密钥")},placeholder={Text("HRC1-…")},visualTransformation=PasswordVisualTransformation());Row{Checkbox(rememberKey,{rememberKey=it});Text("安全保存在此手机")};Text("使用 Android Keystore 加密保护\n仅在电脑启用远控加密时需要输入。")}},confirmButton={TextButton(onClick={model.run{require(key.trim().startsWith("HRC1-")){"请输入电脑端的远控密钥"};remote.acceptKey(java.util.Base64.getDecoder().decode(key.trim().removePrefix("HRC1-")),rememberKey)}}){Text("连接")}},dismissButton={TextButton(onClick={remote.close();exit()}){Text("取消")}})
    }
    if(sensitivityDialog)HingeAlertDialog(onDismissRequest={sensitivityDialog=false},title={Text("触控板设置")},text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){Text("灵敏度 ${"%.1f".format(options.sensitivity)}×");HingeSlider(options.sensitivity,{options.sensitivity=it},valueRange=1.5f..5f,steps=13);Text("双指滚动方向",style=MaterialTheme.typography.labelLarge);Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){val win=!options.naturalScroll;val onWin:()->Unit={options.naturalScroll=false;model.run{model.saveSetting("remoteScrollMode","windows")}};val onMac:()->Unit={options.naturalScroll=true;model.run{model.saveSetting("remoteScrollMode","mac")}};if(win){HingeFilledButton(onClick=onWin,modifier=Modifier.weight(1f)){Text("Windows",maxLines=1)};HingeTonalButton(onClick=onMac,modifier=Modifier.weight(1f)){Text("Mac",maxLines=1)}}else{HingeTonalButton(onClick=onWin,modifier=Modifier.weight(1f)){Text("Windows",maxLines=1)};HingeFilledButton(onClick=onMac,modifier=Modifier.weight(1f)){Text("Mac",maxLines=1)}}}}},confirmButton={TextButton(onClick={sensitivityDialog=false}){Text("完成")}})
    if(options.textInput) { var text by remember{mutableStateOf("")};HingeAlertDialog(onDismissRequest={options.textInput=false},title={Text("向电脑光标处发送文本")},text={HingeTextField(text,{text=it.take(4096)},autofocus=true,placeholder={Text("输入要发送到远程电脑光标处的文本…")},supportingText={Text("${text.length}/4096",Modifier.fillMaxWidth(),textAlign=TextAlign.End)})},confirmButton={HingeFilledButton(onClick={if(canInput&&text.isNotEmpty())remote.sendText(text);options.textInput=false}){HIcon("Symbols.send_rounded",size=16.dp);Spacer(Modifier.width(8.dp));Text("发送文本")}},dismissButton={TextButton(onClick={options.textInput=false}){Text("取消")}}) }
    if (desktopMode) DesktopTools(
        model, remote, options, currentPreset?.name ?: "桌面精简布局",
        active, fullDesktop, showDesktopRails, exit, toggleFull = { setDesktopFullscreen(!fullDesktop) },
        enableMapping = { enabled ->
            remote.releaseKeys()
            if (enabled && !fullDesktop) setDesktopFullscreen(true)
            options.mapping = enabled
            if (enabled) options.zoomMode = false
        },
    )
    if(options.presetPicker) ModalBottomSheet(dragHandle=null,onDismissRequest={options.presetPicker=false;model.run{gameDocument=loadGameDocument(model,desktopMode)}},sheetMaxWidth=if(desktopMode)420.dp else 640.dp) {
        Box(Modifier.fillMaxHeight(.9f).hingeWindowTapFeedback()){PresetsPage(model,desktopMode,edit={preset->options.presetPicker=false;model.run{gameDocument=loadGameDocument(model,desktopMode).copy(selected=preset.id);options.editing=true}},preferences=if(desktopMode)null else ({GamePreferences(options,false)}))}
    }
    if(options.gamePreferences) ModalBottomSheet(dragHandle=null,onDismissRequest={options.gamePreferences=false},sheetMaxWidth=if(desktopMode)420.dp else 640.dp) {
        val type=MaterialTheme.typography
        val typography=if(desktopMode)type.copy(titleLarge=type.titleLarge.flutterFontSize(18f),bodyLarge=type.bodyLarge.flutterFontSize(13f),bodyMedium=type.bodyMedium.flutterFontSize(13f),bodySmall=type.bodySmall.flutterFontSize(11f))else type
        MaterialTheme(typography=typography){ProvideTextStyle(typography.bodyMedium){Column(Modifier.fillMaxHeight(.9f).hingeWindowTapFeedback().verticalScroll(rememberScrollState()).padding(16.dp)){Text("映射设置",style=MaterialTheme.typography.titleLarge);GamePreferences(options,desktopMode)}}}
    }
}

@Composable private fun GamePreferences(options:DesktopOptions,desktop:Boolean){
    OriginalRow("触控反馈",minHeight=if(desktop)48.dp else null,trailing={Switch(options.gameHaptics,{options.gameHaptics=it})})
    Text("${if(desktop)"鼠标" else "视角"}灵敏度 ${"%.1f".format(options.sensitivity)}")
    HingeSlider(options.sensitivity,{options.sensitivity=it},valueRange=1.5f..5f,steps=13)
    if(desktop){Text("按键不透明度 ${(options.opacity*100).roundToInt()}%");HingeSlider(options.opacity,{options.opacity=it},valueRange=.2f.. .9f,steps=13)}
    Text(if(desktop)"沿用操作面板所选的触控或指针模式；按住映射的鼠标键滑动可拖拽。" else "此模式控制电脑键鼠；电脑画面仍需在电脑屏幕查看。部分游戏或管理员窗口可能不接受系统模拟输入。")
}

private class GestureSurface(context:android.content.Context,private val remote:RemoteController):View(context) {
    var sensitivity=3f
        set(value){field=value;desktopController.sensitivity=value}
    var direct=false
        set(value){if(field!=value){field=value;desktopController.direct=value}}
    var inputEnabled=false
        set(value){if(field!=value){field=value;resetDesktop()}}
    var desktop=false
    var naturalScroll=false
        set(value){field=value;desktopController.naturalScroll=value;touchpad.naturalScroll=value}
    var zoom=1f
        set(value){field=value;desktopController.zoom=value}
    var aspect=16f/9
    var panOnly=false
        set(value){if(field!=value){field=value;desktopController.panOnly=value}}
    var panX = 0f
        set(value){field=value;desktopController.panX=value}
    var panY = 0f
        set(value){field=value;desktopController.panY=value}
    var onViewChanged:(Float,Float,Float)->Unit={_,_,_->}
    var onDragVisualChanged:(DesktopDragVisual)->Unit={}
    private val touchpad=TouchpadGesture({x,y->remote.input(Wire.input(1,x=x,y=y))},{remote.input(Wire.input(6,wheel=it))},{remote.input(Wire.input(4,it))},{remote.key(-1,it)})
    private var pendingArmRunnable:Runnable?=null
    private val desktopController: DesktopGestureController = DesktopGestureController(object:DesktopGestureCallbacks{
        override fun moveRelative(dx:Int,dy:Int){remote.input(Wire.input(1,flags=4,x=dx,y=dy))}
        override fun moveAbsolute(screenX:Float,screenY:Float)=absolute(screenX,screenY)
        override fun click(button:Int){remote.input(Wire.input(4,button))}
        override fun holdLeft(down:Boolean){remote.key(-1,down)}
        override fun scroll(wheelDelta:Int){remote.input(Wire.input(6,wheel=wheelDelta))}
        override fun isExternalMouseHeld():Boolean=remote.mouseHeld
        override fun isInVideo(screenX:Float,screenY:Float):Boolean=mapped(screenX,screenY)!=null
        override fun updateView(zoom:Float,panX:Float,panY:Float){
            this@GestureSurface.zoom=zoom;this@GestureSurface.panX=panX;this@GestureSurface.panY=panY
            onViewChanged(zoom,panX,panY)
        }
        override fun dragVisualChanged(state:DesktopDragVisual){onDragVisualChanged(state)}
        override fun hapticTick(){performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)}
        override fun performClick(){this@GestureSurface.performClick()}
        override fun scheduleArmDrag(delayMs:Long,token:Int){
            cancelArmDrag()
            val task=Runnable{desktopController.onArmDragTimeout(token)}
            pendingArmRunnable=task
            postDelayed(task,delayMs)
        }
        override fun cancelArmDrag(){pendingArmRunnable?.let{removeCallbacks(it)};pendingArmRunnable=null}
    })
    init{isClickable=true;contentDescription="电脑触控区域"}
    override fun performClick():Boolean {super.performClick();return true}
    private fun mapped(x:Float,y:Float):Pair<Float,Float>? {
        val displayWidth=minOf(width.toFloat(),height*aspect);val displayHeight=displayWidth/aspect
        val left=(width-displayWidth)/2;val top=(height-displayHeight)/2
        val sceneX=(x-panX-width/2)/zoom+width/2;val sceneY=(y-panY-height/2)/zoom+height/2
        if(sceneX !in left..left+displayWidth || sceneY !in top..top+displayHeight)return null
        return ((sceneX-left)/(displayWidth-resources.displayMetrics.density).coerceAtLeast(1f)).coerceIn(0f,1f) to ((sceneY-top)/(displayHeight-resources.displayMetrics.density).coerceAtLeast(1f)).coerceIn(0f,1f)
    }
    private fun absolute(x:Float,y:Float){mapped(x,y)?.let{(nx,ny)->remote.input(Wire.input(1,flags=8,x=(nx*65535).roundToInt(),y=(ny*65535).roundToInt()))}}
    private fun resetDesktop(){touchpad.cancel();desktopController.reset()}
    private fun desktopTouch(e:MotionEvent):Boolean{
        desktopController.widthPx=width
        desktopController.heightPx=height
        desktopController.density=resources.displayMetrics.density
        val index=e.actionIndex;val id=e.getPointerId(index)
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN,MotionEvent.ACTION_POINTER_DOWN->
                desktopController.onDown(id,e.getX(index),e.getY(index),e.eventTime,e.actionMasked==MotionEvent.ACTION_DOWN)
            MotionEvent.ACTION_MOVE->
                desktopController.onMove(List(e.pointerCount){i->Triple(e.getPointerId(i),e.getX(i),e.getY(i))})
            MotionEvent.ACTION_UP,MotionEvent.ACTION_POINTER_UP->
                desktopController.onUp(id,e.getX(index),e.getY(index),e.eventTime)
            MotionEvent.ACTION_CANCEL->desktopController.reset()
        }
        return true
    }
    override fun onTouchEvent(event:MotionEvent):Boolean {
        if(!inputEnabled){resetDesktop();return true}
        if(desktop)return desktopTouch(event)
        val density=resources.displayMetrics.density
        touchpad.sensitivity=sensitivity
        touchpad.naturalScroll=naturalScroll
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN,MotionEvent.ACTION_POINTER_DOWN->{val i=event.actionIndex;touchpad.down(event.getPointerId(i),event.getX(i)/density,event.getY(i)/density,event.eventTime,resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE&&event.getX(i)>=width/2)}
            MotionEvent.ACTION_MOVE->touchpad.move(List(event.pointerCount){i->Triple(event.getPointerId(i),event.getX(i)/density,event.getY(i)/density)})
            MotionEvent.ACTION_UP,MotionEvent.ACTION_POINTER_UP->{val i=event.actionIndex;touchpad.up(event.getPointerId(i),event.getX(i)/density,event.getY(i)/density,event.eventTime);if(event.actionMasked==MotionEvent.ACTION_UP)performClick()}
            MotionEvent.ACTION_CANCEL->touchpad.cancel()
        }
        return true
    }
    override fun onDetachedFromWindow(){resetDesktop();super.onDetachedFromWindow()}
}

