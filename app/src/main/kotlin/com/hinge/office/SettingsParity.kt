@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class,androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.hinge.office

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable fun OriginalAppearance(model:HingeModel,back:()->Unit){

    val scheme=MaterialTheme.colorScheme
    val backdrop=rememberGlassBackdrop()
    val density=androidx.compose.ui.platform.LocalDensity.current
    val top=with(density){WindowInsets.statusBars.getTop(this).toDp()}+56.dp
    val bottom=with(density){WindowInsets.navigationBars.getBottom(this).toDp()}
    val titleStyle = MaterialTheme.typography.bodyLarge
    val subtitleStyle = MaterialTheme.typography.bodySmall
    fun save(key:String,value:Any)=model.run{model.saveSetting(key,value)}
    @Composable fun toggle(title:String,key:String,icon:String,subtitle:String?=null,default:Boolean=false) {
        AppearanceToggle(title, icon, model.settings[key] as? Boolean ?: default, summary = subtitle.orEmpty()) { save(key, it) }
    }
    Box(Modifier.fillMaxSize()){
    LazyColumn(
        modifier = Modifier.fillMaxSize().glassSource(backdrop),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp + top, bottom = 12.dp + bottom),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item("theme") {
            val modes = listOf("system", "light", "dark")
            AppearanceModes(modes.indexOf(model.settings.text("themePreference","system")), { save("themePreference", modes[it]) },
                model.settings["pureBlackDarkMode"] as? Boolean ?: false, { save("pureBlackDarkMode", it) })
        }
        item("colors") {
            val seeds = listOf(0xffb3261e,0xffff8a00,0xff1976d2,0xff2e7d32,0xff6750a4,0xffe91e63,0xff009688,0xff546e7a)
            AppearancePalette(model.settings["dynamicColorEnabled"] != false, { save("dynamicColorEnabled", it) },
                seeds.indexOf(model.settings.number("seedColor",0xff6750a4) and 0xffffffffL), { save("seedColor", seeds[it]) }, seeds)
        }
        item("fonts") { FontWeightSetting(model.settings["customFontWeight"] as? Boolean ?: (model.settings.number("fontWeightLevel").toInt() != 0),
            model.settings.number("fontWeightDelta", hingeLegacyWeightDelta(model.settings.number("fontWeightLevel").toInt()).toLong()).toInt(), "Hinge",
            hapticsEnabled = model.settings["hapticFeedbackEnabled"] as? Boolean ?: true,
            onReset = { save("customFontWeight", false) }, onCommit = { save("fontWeightDelta", it); save("customFontWeight", true) }) }
        item("font-size") { FontSizeSetting(hingeAppFontScale(model.settings["fontScale"])) { save("fontScale", it) } }
        item("navigation") { AppearanceSection("底部导航"){toggle("使用悬浮底栏","floatingCapsuleNavigation","dock")} }
        item("glass") { AppearanceSection("显示效果"){toggle("使用液态玻璃效果","useLiquidGlass","blur_on","用于悬浮底栏、通知历史和预设列表菜单")
            if(model.settings["useLiquidGlass"] == true) NavigationGlassChoice(model.settings["translucentNavigationGlass"] as? Boolean ?: false, hapticsEnabled = model.settings["hapticFeedbackEnabled"] as? Boolean ?: true) { save("translucentNavigationGlass", it) }
        } }
        item("feedback") { AppearanceSection("触感与震动"){toggle("触感与震动反馈","hapticFeedbackEnabled","vibration",default=true)} }
    }
    AppearanceHeader(model,backdrop,back)
    }
}

@Composable fun OriginalKeepAlive(model:HingeModel){
    var status by remember{mutableStateOf<Map<String,Any?>>(emptyMap())}
    var revision by remember{mutableIntStateOf(0)};var loading by remember{mutableStateOf(true)}
    val context=LocalContext.current
    var awaitingOverlayPermission by remember{mutableStateOf(false)}
    val overlayPermissionLauncher=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){
        if(awaitingOverlayPermission){
            awaitingOverlayPermission=false
            if(Settings.canDrawOverlays(context))model.run{model.saveSetting("overlayKeepAliveEnabled",true);revision++}
            else model.message="未授予悬浮窗权限，保活增强保持关闭"
        }
    }
    LaunchedEffect(model.foreground,revision){model.run{try{status=model.api.call("keepAliveStatus").asMap()}finally{loading=false}}}
    fun invoke(method:String)=model.run{if(model.api.call(method)==false)model.message="当前设备没有可用的设置页面";revision++}
    @Composable fun checklist(title:String,subtitle:String,icon:String,statusText:String,action:String?=null,onClick:()->Unit){
        Row(Modifier.fillMaxWidth().clickable(onClick=onClick).padding(horizontal=16.dp,vertical=14.dp),verticalAlignment=Alignment.CenterVertically){
            Box(Modifier.width(48.dp),contentAlignment=Alignment.Center){HIcon("Symbols.${icon}_rounded",size=28.dp,color=MaterialTheme.colorScheme.primary)}
            Spacer(Modifier.width(12.dp));Column(Modifier.weight(1f)){Text(title,style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(4.dp));Text(subtitle,style=MaterialTheme.typography.bodyMedium)}
            Spacer(Modifier.width(12.dp));Box(Modifier.width(104.dp),contentAlignment=Alignment.Center){
                if(action==null)Text(if(loading)"检查中…" else statusText,style=MaterialTheme.typography.labelMedium,textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                else HingeTonalButton(onClick=onClick,modifier=Modifier.widthIn(min=96.dp).height(44.dp),contentPadding=PaddingValues(horizontal=12.dp)){Text(action)}
            }
        }
    }
    OriginalPage{
        HingeSettingsCard {Column(Modifier.padding(16.dp)){
            val assisted = status["standbyModule"] == true
            Text(if (assisted) "待命助手已接入" else "让 Hinge 在后台保持待命", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(when {
                !assisted -> "Hinge 使用 Android 前台服务提供局域网发现、连接恢复和唤醒入口。无操作时会进入低功耗待命。"
                status["standbyArmed"] == true -> "已登记蓝牙唤醒。下方两个开关均可关闭，无需开启悬浮窗或电池豁免。连接服务运行时，系统仍可能显示通知。"
                else -> "两个开关均可关闭。按需唤醒尚未就绪，请检查下方的电脑绑定、附近设备权限和蓝牙状态。"
            }, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            OriginalRow("常驻通知",icon="Symbols.notifications_active_rounded",startPadding=0.dp,endPadding=0.dp,iconColor=MaterialTheme.colorScheme.primary,trailing={Switch(status["persistentNotification"]!=false,{enabled->model.run{
                if(enabled&&status["notificationPermission"]!=true&&model.api.call("requestNotificationPermission")!=true){model.message="请先允许通知，常驻通知才能显示"}else model.api.call("setPersistentNotificationEnabled",mapOf("enabled" to enabled));revision++
            }})})
            OriginalRow("透明悬浮窗（实验性）","仅在后台低功耗待命时显示不可见的 1×1 窗口，可能降低进程被回收概率；不保证阻止厂商冻结。需要系统悬浮窗权限。","Symbols.picture_in_picture_alt_rounded",iconColor=MaterialTheme.colorScheme.primary,trailing={Switch(status["overlayKeepAliveEnabled"]==true,{enabled->
                if(enabled){
                    if(Settings.canDrawOverlays(context))model.run{model.saveSetting("overlayKeepAliveEnabled",true);revision++}
                    else runCatching{awaitingOverlayPermission=true;overlayPermissionLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:${context.packageName}")))}.onFailure{awaitingOverlayPermission=false;model.message="无法打开系统悬浮窗权限页面"}
                }else model.run{model.saveSetting("overlayKeepAliveEnabled",false);revision++}
            })},showActionChevron=false)
        }};Spacer(Modifier.height(16.dp))
        HingeSettingsCard {Column(Modifier.padding(16.dp)){
            Text("Windows 自动唤醒（实验性）",style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(6.dp));Text("绑定后，手机连接中断或在电脑上右键发送文件时，Windows 会尝试通过蓝牙唤醒手机，恢复局域网连接。");Spacer(Modifier.height(10.dp))
            Text(if(status["companionSupported"]!=true)"当前系统没有 Companion Device 支持" else if(status["companionAssociated"]==true)"已绑定 Windows BLE 唤醒设备" else "尚未绑定",style=MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(8.dp));if(status["companionSupported"]==true){if(status["companionAssociated"]==true)HingeOutlinedButton(enabled=!loading,onClick={invoke("removeCompanion")}){Text("解除绑定")}else HingeTonalButton(enabled=!loading,onClick={invoke("associateCompanion")}){Text("开始绑定")}}
            if (status["companionScanNeedsPermission"] == true) {
                HingeOutlinedButton(enabled = !loading, onClick = {
                    model.run {
                        if (model.api.call("requestCompanionScan") == false) model.message = "尚未允许附近设备权限"
                        revision++
                    }
                }) { Text("允许附近设备") }
                Text("用于在电脑蓝牙地址变化后继续识别同一台电脑。", style = MaterialTheme.typography.bodySmall)
            } else if (status["companionScanNeedsBindingPayload"] == true) {
                Text("重新绑定可在电脑蓝牙地址变化后继续识别同一台电脑。", style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(6.dp));Text("绑定时请先在 Windows Hinge 托盘菜单或设置页开启“60 秒 BLE 配对广播”。",style=MaterialTheme.typography.bodySmall)
        }};Spacer(Modifier.height(16.dp));Text(if (status["standbyModule"] == true) "可选设置与诊断" else "保活清单",Modifier.padding(horizontal=26.dp),style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(8.dp))
        HingeSettingsCard {
            val notification=status["notificationPermission"]==true;val battery=status["batteryOptimizationIgnored"]==true
            checklist("通知设置",if(notification)"已允许接收文件和连接状态通知" else "未允许，常驻通知和文件接收提醒无法显示","notifications",if(notification)"已开启" else "未开启",if(notification)null else "去开启"){invoke("openNotificationSettings")}
            checklist("电池优化豁免",if(battery)"已豁免 Android 电池优化；厂商后台冻结需另外检查" else "允许后台连接使用 CPU 和网络；厂商仍可能额外限制","battery_saver",if(battery)"已豁免" else "未开启",if(battery)"查看" else "去设置"){invoke("openBatteryOptimizationSettings")}
            checklist("锁定后台 / 自启动","打开厂商的后台保护页面，将 Hinge 加入允许后台运行的清单","lock_clock","按设备提供","去设置"){invoke("openBackgroundProtectionSettings")}
            checklist("应用详情","手动检查通知、电池、后台数据和权限状态","settings_applications","系统页面","打开"){invoke("openAppSettings")}
            checklist("复制连接诊断","导出服务、网络、心跳和重连记录，不包含文件内容、验证码或配对码","content_copy","本机日志","复制"){model.run{copyText(model,model.api.call("readConnectionDiagnostics")?.toString().orEmpty())}}
        };Spacer(Modifier.height(16.dp));HingeSettingsCard {Text("锁屏后可从已绑定的电脑发送小文件测试。若系统未投递唤醒，打开 Hinge 可恢复连接。",Modifier.padding(16.dp))}
    }
}

@Composable fun OriginalSms(model:HingeModel){
    var enabled by remember{mutableStateOf(false)};var status by remember{mutableStateOf<Map<String,Any?>>(emptyMap())};var access by remember{mutableStateOf(false)};var revision by remember{mutableIntStateOf(0)};var loading by remember{mutableStateOf(true)};var working by remember{mutableStateOf(false)}
    LaunchedEffect(model.foreground,revision){model.run{try{enabled=model.api.call("smsRelayEnabled")==true;status=model.api.call("smsPermissionStatus").asMap();access=model.api.call("smsNotificationAccessEnabled")==true}finally{loading=false}}}
    OriginalPage{
        HingeSettingsCard {Column(Modifier.padding(16.dp)){
            Text("将新短信转发到 Windows",style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(8.dp));Text("仅在你主动开启、并且已建立可信 Windows 会话时转发。Hinge 不读取短信历史，也不会把短信保存到本地文件。验证码通知会提供“复制验证码”按钮。");Spacer(Modifier.height(8.dp))
            OriginalRow("短信同步",if(loading)"检查中…" else if(enabled)"已开启，仅发送给当前可信会话" else "已关闭","Symbols.sms_rounded",startPadding=0.dp,endPadding=0.dp,iconColor=MaterialTheme.colorScheme.primary,trailing={Switch(enabled,{value->working=true;model.run{try{
                if(value&&(status["sms"]!=true||status["readSms"]!=true))status=model.api.call("requestSmsPermissions").asMap()
                if(value&&status["sms"]!=true)model.message="未获得“接收短信”权限，短信同步未开启" else enabled=model.api.call("setSmsRelayEnabled",mapOf("enabled" to value))==true
                revision++
            }finally{working=false}}},enabled=!working)})
        }};Spacer(Modifier.height(16.dp))
        HingeSettingsCard {
            listOf(listOf("接收短信","监听新到的 SMS 和验证码短信","sms","sms"),listOf("访问短信/彩信","读取新短信内容，并兼容部分验证码广播限制","mark_email_read","readSms"),listOf("接收彩信",if(status["mms"]==true)"可以提示新到彩信" else "部分系统会限制第三方应用接收彩信广播","perm_media","mms")).forEach{row->OriginalRow(row[0],row[1],"Symbols.${row[2]}_rounded",40.dp,iconColor=MaterialTheme.colorScheme.primary,trailing={Text(if(loading)"检查中…" else if(status[row[3]]==true)"已允许" else "未允许")})}
            OriginalRow("打开应用权限设置",icon="Symbols.settings_rounded",iconColor=MaterialTheme.colorScheme.primary,action={model.run{model.api.call("openAppSettings")}})
            OriginalRow("短信通知读取（兼容模式）","用于厂商系统拦截短信广播时，从短信应用通知中取得新消息","Symbols.notifications_active_rounded",40.dp,iconColor=MaterialTheme.colorScheme.primary,action={if(!access)model.run{model.api.call("openSmsNotificationAccessSettings")}},trailing={Text(if(access)"已开启" else "去开启")})
        };Spacer(Modifier.height(16.dp));HingeTonalButton(onClick={model.run{val sent=model.api.call("sendSmsRelayTestEvent")==true;model.message=if(sent)"测试消息已进入同步链路，请检查 Windows 的应用内提示" else "请先开启短信同步"}},enabled=enabled,modifier=Modifier.fillMaxWidth()){HIcon("Symbols.send_rounded");Spacer(Modifier.width(8.dp));Text("发送测试消息到 Windows")}
        Spacer(Modifier.height(16.dp));HingeSettingsCard {Text("说明：Android 将短信和彩信权限列为高敏感权限，部分系统还会限制验证码广播。兼容模式只处理系统短信应用发出的消息通知，忽略其他应用通知；正文和验证码仅在内存中处理，并通过已连接的可信会话发送。",Modifier.padding(16.dp))}
    }
}

@Composable fun OriginalDefaultApps(model:HingeModel){
    val selections=remember{mutableStateMapOf<String,Map<String,Any?>>()};var selected by remember{mutableStateOf<String?>(null)};var options by remember{mutableStateOf<List<Map<String,Any?>>>(emptyList())}
    val loading=remember{mutableStateMapOf<String,Boolean>()}
    val types=listOf("image" to "图片","video" to "视频","file" to "文件")
    LaunchedEffect(Unit){model.run{for((type,_)in types){val current=model.api.call("defaultApp",mapOf("type" to type)) as? String;if(!current.isNullOrEmpty())selections[type]=model.api.call("defaultAppOptions",mapOf("type" to type)).asRows().firstOrNull{it.text("packageName")==current}?:mapOf("packageName" to current,"label" to "已选择应用")}}}
    OriginalPage(bottomPadding=24.dp){Text("用于打开“收到文件”通知和文件传输记录中的本机文件。未选择时由 Android 决定打开方式。",style=MaterialTheme.typography.bodyLarge);Spacer(Modifier.height(16.dp));HingeSettingsCard {types.forEach{(type,title)->OriginalRow(title,selections[type]?.text("label")?:"系统默认","Symbols.${if(type=="image")"image" else if(type=="video")"movie" else "description"}_rounded",iconColor=MaterialTheme.colorScheme.primary,leading=selections[type]?.takeIf{it.text("packageName").isNotEmpty()}?.let{option->{EncodedAppIcon(option.text("iconBase64"))}},trailing={if(loading[type]==true)HingeCircularProgressIndicator(Modifier.size(20.dp),strokeWidth=2.dp)else HIcon("Symbols.chevron_right_rounded")},action={if(loading[type]!=true){loading[type]=true;model.run{try{options=model.api.call("defaultAppOptions",mapOf("type" to type)).asRows();selected=type}finally{loading[type]=false}}}})}}}
    selected?.let{type->ModalBottomSheet(onDismissRequest={selected=null}){LazyColumn(Modifier.hingeWindowTapFeedback().navigationBarsPadding(),contentPadding=PaddingValues(bottom=16.dp)){
        fun choose(option:Map<String,Any?>){model.run{model.api.call("setDefaultApp",mapOf("type" to type,"packageName" to option["packageName"]));selections[type]=option;selected=null}}
        item{OriginalRow("系统询问",icon="Symbols.help_outline_rounded",iconColor=MaterialTheme.colorScheme.primary,action={choose(emptyMap())},trailing={if(selections[type]?.text("packageName").isNullOrEmpty())HIcon("Symbols.check_rounded")})}
        items(options){option->Row(Modifier.fillMaxWidth().clickable{choose(option)}.heightIn(min=72.dp).padding(start=16.dp,end=24.dp,top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically){EncodedAppIcon(option.text("iconBase64"));Spacer(Modifier.width(16.dp));Column(Modifier.weight(1f)){Text(option.text("label","未命名应用"),style=MaterialTheme.typography.bodyLarge);Text(option.text("packageName"),style=MaterialTheme.typography.bodyMedium)};if(selections[type]?.text("packageName")==option.text("packageName"))HIcon("Symbols.check_rounded")}}
        if(options.isEmpty())item{Text("没有找到可处理此类型文件的应用。",Modifier.padding(start=24.dp,top=8.dp,end=24.dp,bottom=24.dp))}
    }}}
}
