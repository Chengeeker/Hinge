package com.hinge.office

import android.graphics.BitmapFactory
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog

@Composable fun StorageDialog(model:HingeModel,dismiss:()->Unit){
    var images by remember{mutableStateOf(model.settings.text("imageStoragePath"))};var videos by remember{mutableStateOf(model.settings.text("videoStoragePath"))};var files by remember{mutableStateOf(model.settings.text("fileStoragePath"))}
    HingeAlertDialog(onDismissRequest=dismiss,title={Text("存储设置")},text={Column(Modifier.widthIn(max=560.dp).verticalScroll(rememberScrollState())){
        Text("安卓端默认写入 Download/Hinge，并按类型分类保存。");Spacer(Modifier.height(14.dp))
        HingeTextField(images,{images=it},label={Text("图片存储路径")},leadingIcon={HIcon("Symbols.image_rounded")});Spacer(Modifier.height(10.dp))
        HingeTextField(videos,{videos=it},label={Text("视频存储路径")},leadingIcon={HIcon("Symbols.video_library_rounded")});Spacer(Modifier.height(10.dp))
        HingeTextField(files,{files=it},label={Text("其他文件存储路径")},leadingIcon={HIcon("Symbols.folder_rounded")})
    }},dismissButton={TextButton(onClick=dismiss){Text("取消")}},confirmButton={HingeFilledButton(onClick={model.run{
        model.saveStoragePaths(images,videos,files);model.message="存储路径已更新";dismiss()
    }}){Text("保存")}})
}

@Composable fun AboutDialog(model:HingeModel,dismiss:()->Unit){
    val logo=remember{model.activity.assets.open("icon9.png").use{BitmapFactory.decodeStream(it)}}
    Dialog(onDismissRequest=dismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){Surface(Modifier.padding(horizontal=28.dp,vertical=24.dp).widthIn(max=430.dp).hingeWindowTapFeedback(),shape=RoundedCornerShape(28.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh){Column(Modifier.padding(start=24.dp,top=28.dp,end=24.dp,bottom=20.dp).verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally){
        Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest,RoundedCornerShape(24.dp)).padding(14.dp)){Image(logo.asImageBitmap(),"Hinge",Modifier.size(88.dp).clip(RoundedCornerShape(22.dp)))}
        Spacer(Modifier.height(18.dp));Row(verticalAlignment=Alignment.CenterVertically){Text("Hinge",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.W700);Spacer(Modifier.width(10.dp));Text("v${BuildConfig.VERSION_NAME}",Modifier.background(MaterialTheme.colorScheme.primaryContainer,RoundedCornerShape(999.dp)).padding(horizontal=11.dp,vertical=5.dp),fontWeight=FontWeight.W700,color=MaterialTheme.colorScheme.onPrimaryContainer)}
        Spacer(Modifier.height(8.dp));Text("局域网优先的跨设备办公工作台",style=MaterialTheme.typography.bodyLarge,textAlign=TextAlign.Center);Spacer(Modifier.height(20.dp))
        listOf("devices" to "设备发现、连接与文件访问","workspaces" to "笔记、待办、日历与相册工作区","sync" to "数据默认保存在设备本地").forEach{(icon,label)->Row(Modifier.fillMaxWidth().padding(vertical=7.dp)){HIcon("Symbols.${icon}_rounded",size=22.dp,color=MaterialTheme.colorScheme.primary);Spacer(Modifier.width(14.dp));Text(label,Modifier.weight(1f))}}
        Spacer(Modifier.height(12.dp))
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            OriginalRow(
                title = "GitHub 仓库",
                icon = "Symbols.code_rounded",
                iconColor = MaterialTheme.colorScheme.primary,
                action = { model.run { if (model.api.call("openProjectUrl") != true) model.message = "无法打开 GitHub 项目地址" } },
                trailing = { HIcon("Symbols.open_in_new_rounded") },
                endPadding = 16.dp,
            )
        }
        Spacer(Modifier.height(20.dp));HingeFilledButton(onClick=dismiss,modifier=Modifier.fillMaxWidth()){Text("我知道了")}
    }}}
}

@Composable fun OriginalScreenControl(model:HingeModel,open:()->Unit){
    var status by remember{mutableStateOf<Map<String,Any?>>(emptyMap())};var opening by remember{mutableStateOf(false)}
    LaunchedEffect(model.foreground){model.run{status=model.api.call("screenControlStatus").asMap()}}
    OriginalPage{
        HingeSettingsCard {OriginalRow("手机控制电脑","电脑桌面、触控板、局域网开机与公网远控","Icons.computer_outlined",action=open)};Spacer(Modifier.height(16.dp))
        HingeSettingsCard {Column(Modifier.padding(16.dp)){
            Text("电脑控制手机",style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(8.dp));Text(when{status["supported"]==false->"需要 Android 11 及以上系统。";status["developerOptionsEnabled"]==false->"请先开启开发者选项和无线调试。";status["developerOptionsEnabled"]==true->"开发者选项已开启，请在系统设置确认无线调试状态。";else->"请在系统设置中开启无线调试。"})
            Spacer(Modifier.height(16.dp));HingeFilledButton(onClick={opening=true;model.run{try{if(model.api.call("openWirelessDebuggingSettings")!=true)model.message="无法打开系统设置，请手动进入开发者选项中的无线调试。"}finally{opening=false}}},enabled=status["supported"]!=false&&!opening,modifier=Modifier.fillMaxWidth()){HIcon("Icons.settings_outlined");Spacer(Modifier.width(8.dp));Text(if(opening)"正在打开…" else "打开系统调试设置")}
        }};Spacer(Modifier.height(24.dp));Text("连接说明",style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(8.dp));Text("手机与电脑连接同一网络。开启无线调试后，在电脑的“投屏与远控”中完成配对并开始投屏。仅向可信电脑授权。")
    }
}

@Composable internal fun WorkspacePermissions(model: HingeModel, close: () -> Unit) {
    val options = listOf(
        Triple("日历", "hasCalendarPermission", "requestCalendarPermission"),
        Triple("相册", "hasPhotosPermission", "requestPhotosPermission"),
        Triple("视频与音频", "hasMediaPermission", "requestMediaPermission"),
        Triple("浏览所有文件", "hasAllFilesAccess", "openAllFilesAccessSettings"),
        Triple("收件通知", "hasNotificationPermission", "requestNotificationPermission"),
    )
    var revision by remember { mutableIntStateOf(0) }
    var allowed by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(model.foreground, revision) {
        if (model.foreground) allowed = options.filter { model.api.call(it.second) == true }.map { it.second }.toSet()
    }
    HingeAlertDialog(onDismissRequest = close, title = { Text("电脑访问权限") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("只开启需要的功能。用系统选择器发文件无需这些权限。")
            options.forEach { (title, check, request) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f))
                    TextButton(enabled = check !in allowed, onClick = {
                        model.run { model.api.call(request); revision++ }
                    }) { Text(if (check in allowed) "已允许" else "授权") }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("完成") } })
}
