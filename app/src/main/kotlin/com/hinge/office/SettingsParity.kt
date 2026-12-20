@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class,androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.hinge.office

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
import androidx.compose.ui.text.style.LineBreak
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

@Composable
internal fun SmsPermissionsCard(
    status: Map<String, Any?>,
    loading: Boolean,
    notificationAccess: Boolean,
    openAppSettings: () -> Unit,
    openNotificationSettings: () -> Unit,
) {
    val iconColor = MaterialTheme.colorScheme.primary
    @Composable fun Permission(title: String, summary: String, icon: String, key: String) {
        OriginalRow(title, summary, icon, iconColor = iconColor, trailing = {
            Text(if (loading) "检查中…" else if (status[key] == true) "已允许" else "未允许")
        })
    }
    HingeSettingsCard {
        Permission("接收短信", "监听新到的 SMS 和验证码短信", "Symbols.sms_rounded", "sms")
        Permission("访问短信/彩信", "读取新短信内容，并兼容部分验证码广播限制", "Symbols.mark_email_read_rounded", "readSms")
        Permission("接收彩信", if (status["mms"] == true) "可以提示新到彩信" else "部分系统会限制第三方应用接收彩信广播",
            "Symbols.perm_media_rounded", "mms")
        OriginalRow("短信通知读取（兼容模式）", "用于厂商系统拦截短信广播时，从短信应用通知中取得新消息",
            "Symbols.notifications_active_rounded", iconColor = iconColor,
            titleStyle = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
            action = if (loading || notificationAccess) null else openNotificationSettings,
            trailing = { Text(if (loading) "检查中…" else if (notificationAccess) "已开启" else "去开启") })
        OriginalRow("打开应用权限设置", icon = "Symbols.settings_rounded", iconColor = iconColor,
            action = openAppSettings)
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
        SmsPermissionsCard(
            status = status, loading = loading, notificationAccess = access,
            openAppSettings = { model.run { model.api.call("openAppSettings") } },
            openNotificationSettings = { model.run { model.api.call("openSmsNotificationAccessSettings") } },
        )
        Spacer(Modifier.height(16.dp));HingeTonalButton(onClick={model.run{val sent=model.api.call("sendSmsRelayTestEvent")==true;model.message=if(sent)"测试消息已进入同步链路，请检查 Windows 的应用内提示" else "请先开启短信同步"}},enabled=enabled,modifier=Modifier.fillMaxWidth()){HIcon("Symbols.send_rounded");Spacer(Modifier.width(8.dp));Text("发送测试消息到 Windows")}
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
