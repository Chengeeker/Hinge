@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.hinge.office

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.UUID

fun MainActivity.setComposeContent() = setContent {
    val configuration=androidx.compose.ui.platform.LocalConfiguration.current
    val localized=remember(configuration){android.content.res.Configuration(configuration).apply{setLocale(java.util.Locale.SIMPLIFIED_CHINESE)}}
    val context=remember(localized){createConfigurationContext(localized)}
    // ConfigurationContext provides localized resources, but it is not an
    // ActivityResultRegistryOwner. Permission launchers need the real Activity.
    CompositionLocalProvider(
        androidx.compose.ui.platform.LocalConfiguration provides localized,
        androidx.compose.ui.platform.LocalContext provides context,
        androidx.activity.compose.LocalActivityResultRegistryOwner provides this@setComposeContent,
    ) { HingeTheme(model) { HingeApp(model) } }
}

@Composable fun HingeTheme(model: HingeModel, content: @Composable () -> Unit) {
    val dark = when (model.settings.text("themePreference")) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
    }
    val dynamic = model.settings["dynamicColorEnabled"] != false && Build.VERSION.SDK_INT >= 31
    val seed = model.settings.number("seedColor", 0xFF6750A4)
    var scheme = if (dynamic) { if (dark) dynamicDarkColorScheme(model.activity) else dynamicLightColorScheme(model.activity) }
        else originalPalette(seed, dark)
    val configuration=androidx.compose.ui.platform.LocalConfiguration.current
    val nativeColors=remember(configuration){model.activity.systemDynamicColors().orEmpty()}
    if(dynamic)scheme=scheme.withNativeRoles(nativeColors,dark)
    if (dark && model.settings["pureBlackDarkMode"] == true) scheme = scheme.copy(background=Color.Black,surface=Color.Black,surfaceDim=Color.Black,surfaceBright=Color(0xff1a1a1a),surfaceContainerLowest=Color.Black,surfaceContainerLow=Color(0xff080808),surfaceContainer=Color(0xff101010),surfaceContainerHigh=Color(0xff181818),surfaceContainerHighest=Color(0xff222222))
    val lightBars = scheme.surface.luminance() > .5f
    LaunchedEffect(model.activity, lightBars) { model.activity.applySystemBarAppearance(lightBars) }
    val baseDensity = androidx.compose.ui.platform.LocalDensity.current
    val appScale = hingeAppFontScale(model.settings["fontScale"])
    val fontDensity = remember(baseDensity, appScale) { hingeFontDensity(baseDensity, appScale) }
    ProvideHingeTapFeedback(model.activity::hapticFeedbackEnabled, model.activity::componentTapFeedback) {
    CompositionLocalProvider(
        androidx.compose.ui.platform.LocalDensity provides fontDensity,
        LocalRippleConfiguration provides null,
        LocalOverscrollFactory provides null,
    ) {
        MaterialTheme(colorScheme = scheme, typography = hingeTypography(model.settings.number("fontWeightLevel").toInt(), scheme, if (model.settings["customFontWeight"] as? Boolean ?: (model.settings.number("fontWeightLevel").toInt() != 0)) model.settings.number("fontWeightDelta", hingeLegacyWeightDelta(model.settings.number("fontWeightLevel").toInt()).toLong()).toInt().coerceIn(-300, 300) else 0)) {
            Surface(Modifier.fillMaxSize().observeHingeInteractiveTap(model.activity::markInteractiveTap), color = scheme.surface, contentColor = scheme.onSurface) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium, content)
            }
        }
    }
    }
}

private fun <T> hingeTabTween(): TweenSpec<T> = tween(260, easing = HingeSlideEasing)

private enum class PageMotion { Forward, Back, Tab }

private data class PageTarget(
    val page: String,
    val tab: Int,
    val motion: PageMotion,
    val tabDirection: Int,
    val layer: Int,
)

private val rootTabs = listOf("首页", "工作区", "设置")
private val embeddedPages = rootTabs + listOf("已连接的机型", "连接设备", "笔记", "待办", "日历", "相册")
private val pagesWithOwnChrome = setOf("电脑桌面", "游戏模式", "触控板", "通知历史", "传输记录", "个性化", "电脑详情", "电脑文件传输", "日历管理")

@Composable fun HingeApp(model: HingeModel) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        HingeWorkspace(model, currentReadingPanes())
    }
}

@Composable private fun HingeWorkspace(model: HingeModel, panes: ReadingPanes?) {
    var page by rememberSaveable { mutableStateOf("首页") }
    var fromPane by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var routes by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var motion by remember { mutableStateOf(PageMotion.Forward) }
    var layer by remember { mutableIntStateOf(0) }
    var tabDirection by remember { mutableIntStateOf(1) }
    var noteAction by remember { mutableIntStateOf(0) }
    var photoAlbum by remember { mutableStateOf<Map<String, Any?>?>(null) }
    var photoSearchOpen by remember { mutableStateOf(false) }
    var photoSearchQuery by remember { mutableStateOf("") }
    var activeGallery by remember { mutableStateOf<PhotoGalleryRequest?>(null) }
    DisposableEffect(activeGallery != null) {
        model.activity.galleryActive = activeGallery != null
        onDispose { model.activity.galleryActive = false }
    }
    val noteList = rememberSaveable(saver = WorkspaceListState.Saver) { WorkspaceListState() }
    val taskList = rememberSaveable(saver = WorkspaceListState.Saver) { WorkspaceListState() }
    val workspace = remember(model, noteList, taskList) { WorkspaceSession(model, noteList, taskList) }
    var settingsDialog by remember { mutableStateOf("") }
    var sendOrigin by rememberSaveable { mutableStateOf<String?>(null) }
    var previousRoutes by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    // Deliberately not saveable. Restoring navigation must not replay a send.
    val sendScope = rememberCoroutineScope()
    var pendingSend by remember { mutableStateOf<Pair<String, List<ShareRow>>?>(null, referentialEqualityPolicy()) }
    var sendError by remember(model.phone.stage, model.phone.files, sendOrigin) { mutableStateOf("") }
    fun maySend() = model.phone.stage == PhoneStage.Choose && model.phone.shortcut == null &&
        model.foreground && model.tilePanel == null &&
        (sendOrigin == null || (page == "连接设备" && routes.isEmpty()))

    // The sheet and the full discovery page share one explicit, one-shot choice.
    fun sendToComputer(peer: ShareRow, code: String = "") {
        if (!maySend() || model.connectingDevice.isNotEmpty()) return
        val id = peer.text("deviceId")
        val files = model.phone.files
        val request = id to files
        sendError = ""
        pendingSend = request
        if (code.isEmpty() && peer["pairingRequired"] == true &&
            model.ready.none { sameDeviceId(it.text("deviceId"), id) }
        ) {
            model.pairingRequest = peer
            return
        }
        val fromSheet = sendOrigin == null
        val connect = model.connectPeer(peer, code) { error ->
            if (pendingSend === request) {
                if (fromSheet) sendError = error else model.message = error
            }
        }
        sendScope.launch {
            connect.join()
            if (pendingSend !== request) return@launch
            pendingSend = null
            if (maySend() && fromSheet == (sendOrigin == null) && model.phone.files === files &&
                model.ready.any { sameDeviceId(it.text("deviceId"), id) && model.isConnectionReady(it.text("connectionId")) }
            ) model.phone.desktop(id)
        }
    }
    val sendAction: ((ShareRow) -> Unit)? = if (sendOrigin != null && page == "连接设备") {
        { peer -> sendToComputer(peer) }
    } else null

    fun openEmbedded(target: String, destinationTab: Int, nextMotion: PageMotion) {
        if (page == target && tab == destinationTab) return
        if (page == "相册" && target != "相册") {
            photoAlbum = null
            photoSearchOpen = false
            photoSearchQuery = ""
            activeGallery = null
        }
        motion = nextMotion
        tabDirection = if (destinationTab < tab) -1 else 1
        layer += if (nextMotion == PageMotion.Back) -1 else 1
        tab = destinationTab
        fromPane = panes != null && target !in rootTabs
        page = target
    }

    fun navigate(target: String) {
        if (target in embeddedPages) openEmbedded(target, tab, PageMotion.Forward)
        else if (target !in routes) routes = ArrayList(routes + target)
    }

    // Events from the list replace the current selection. Nested routes still push.
    fun selectTab(index: Int) = workspace.navigate {
        if (panes != null && routes.isNotEmpty()) routes = arrayListOf()
        openEmbedded(rootTabs[index], index, PageMotion.Tab)
    }
    fun openFromList(name: String) = workspace.navigate {
        if (panes != null) {
            if (routes.lastOrNull() == name || routes.isEmpty() && page == name) return@navigate
            routes = arrayListOf()
            if (page !in rootTabs) openEmbedded(rootTabs[tab], tab, PageMotion.Back)
        }
        navigate(name)
    }

    fun closeRoute(expected: String) {
        val next = popHingeRoute(routes, expected)
        if (next !== routes) {
            routes = ArrayList(next)
            if (expected == RECEIVED_FILE_LOCATION) model.receivedLocation = null
        }
    }

    LaunchedEffect(model.receivedLocation) {
        if (model.receivedLocation != null) navigate(RECEIVED_FILE_LOCATION)
    }
    LaunchedEffect(model.tileSettings) {
        if (model.tileSettings) {
            model.tileSettings = false
            if (model.tilePanel?.stage == PhoneStage.Visible) model.tilePanel = null
            settingsDialog = ""
            routes = arrayListOf("手机互传")
        }
    }
    LaunchedEffect(model.wakeTileOpen) {
        if (model.wakeTileOpen) {
            model.wakeTileOpen = false
            if (model.tilePanel?.stage == PhoneStage.Visible) model.tilePanel = null
            settingsDialog = ""
            routes = arrayListOf("手机控制电脑")
        }
    }

    val floating = model.settings["floatingCapsuleNavigation"] == true
    val reducedMotion = rememberGlassReducedMotion(model.activity)
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val embedded = (fromPane || panes != null) && page !in rootTabs
    val basePage = if (embedded) rootTabs[tab] else page
    val visibleRoutes = if (embedded) listOf(page) + routes else routes.toList()
    val pageTransition = updateTransition(PageTarget(basePage, tab, motion, tabDirection, layer), label = "workspace")
    val routeTransition = updateTransition<List<String>>(visibleRoutes, label = "pushed routes")
    val movingRoute = routeTransition.currentState != routeTransition.targetState || routeTransition.isRunning
    val overlayPresent = visibleRoutes.isNotEmpty() || routeTransition.currentState.isNotEmpty() || movingRoute
    val front = visibleRoutes.lastOrNull() ?: routeTransition.currentState.lastOrNull()
    val split = panes != null && front != null && supportsDetailPane(front)
    val rootVisible = split || routeTransition.currentState.isEmpty() || routeTransition.targetState.isEmpty()
    val reveal by animateFloatAsState(
        if (split && visibleRoutes.isNotEmpty()) 1f else 0f,
        if (reducedMotion) snap() else tween(260, easing = HingeSlideEasing), label = "workspace panes",
    )
    val tabBacking = pageTransition.animateFloat(
        transitionSpec = {
            if (reducedMotion || targetState.motion != PageMotion.Tab) snap() else hingeTabTween()
        },
        label = "tab backing",
    ) { it.tab.toFloat() }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(model.message) {
        if (model.message.isNotEmpty()) {
            snackbar.showSnackbar(model.message)
            model.message = ""
        }
    }

    fun backEmbedded() {
        when {
            page == "相册" && photoSearchOpen -> {
                photoSearchOpen = false
                photoSearchQuery = ""
            }
            page == "相册" && photoAlbum != null -> {
                photoAlbum = null
                photoSearchOpen = false
                photoSearchQuery = ""
            }
            page !in rootTabs -> openEmbedded(rootTabs[tab], tab, PageMotion.Back)
            page != "首页" -> openEmbedded("首页", 0, PageMotion.Back)
            else -> model.run { model.api.call("moveTaskToBack") }
        }
    }

    val hideBottomBar = activeGallery != null || (basePage == "相册" && (photoAlbum != null || photoSearchOpen))
    BackHandler(enabled = !overlayPresent && activeGallery == null) { backEmbedded() }
    val backdrop = rememberGlassBackdrop()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val listWidth = if (panes != null) maxWidth - (maxWidth - panes.listWidth) * reveal else maxWidth
        val rightWidth = if (split && panes != null) maxWidth - panes.detailStart else maxWidth
        CompositionLocalProvider(LocalGlassBackdrop provides backdrop,
            LocalSelectedPane provides front.takeIf { split && visibleRoutes.isNotEmpty() }) {
        Box(Modifier.width(listWidth).fillMaxHeight().clipToBounds()) {
            Scaffold(
                modifier = if (((overlayPresent || workspace.editing != null) && !split) || activeGallery != null) Modifier.clearAndSetSemantics {} else Modifier,
                topBar = {
                    HingeAlbumAwareTopBar(
                        page = basePage,
                        albumName = if (basePage == "相册") photoAlbum?.text("name").orEmpty() else "",
                        searchOpen = basePage == "相册" && photoSearchOpen,
                        searchQuery = photoSearchQuery,
                        back = if (basePage in rootTabs) null else ({ backEmbedded() }),
                        onOpenSearch = { photoSearchOpen = true },
                        onCloseSearch = {
                            photoSearchOpen = false
                            photoSearchQuery = ""
                        },
                        onSearchQueryChange = { photoSearchQuery = it },
                    ) {
                        when (basePage) {
                            "笔记", "待办" -> IconButton(onClick = { noteAction++ }) {
                                HIcon("Symbols.add_rounded", if (page == "笔记") "新建笔记" else "新建待办")
                            }
                            "首页", "连接设备", "已连接的机型" -> IconButton(onClick = { model.refreshDiscovery() }) {
                                HIcon("Symbols.refresh_rounded", "刷新设备发现")
                            }
                            else -> Unit
                        }
                    }
                },
                bottomBar = {
                    if (!floating && !hideBottomBar) NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        rootTabs.forEachIndexed { index, label ->
                            NavigationBarItem(selected = tab == index, onClick = { selectTab(index) },
                                icon = { HIcon(listOf("Symbols.home_rounded", "Symbols.workspaces_rounded",
                                    "Symbols.settings_rounded")[index], filled = tab == index) },
                                label = { Text(label) })
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    val captureGlass = rootVisible && floating && model.settings["useLiquidGlass"] == true
                    Box(Modifier.fillMaxSize().then(if (captureGlass) Modifier.glassSource(backdrop) else Modifier)) {
                        pageTransition.AnimatedContent(
                            modifier = Modifier.fillMaxSize().clipToBounds(),
                            contentKey = { it.page },
                            transitionSpec = {
                                val direction = if (rtl) -1 else 1
                                val animation = when {
                                    reducedMotion -> EnterTransition.None togetherWith ExitTransition.None
                                    targetState.motion == PageMotion.Tab -> {
                                        val slide = targetState.tabDirection * direction
                                        slideInHorizontally(hingeTabTween()) { it * slide } togetherWith
                                            slideOutHorizontally(hingeTabTween()) { -it * slide }
                                    }
                                    targetState.motion == PageMotion.Back -> EnterTransition.None togetherWith
                                        slideOutHorizontally(tween(220, easing = HingeReturnEasing)) { it * direction }
                                    else -> slideInHorizontally(tween(320, easing = HingeSlideEasing)) { it * direction } togetherWith
                                        ExitTransition.None
                                }
                                animation.targetContentZIndex = targetState.layer.toFloat()
                                animation.using(null)
                            },
                        ) { target ->
                            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                                when (target.page) {
                                    "首页" -> OriginalHome(model, ::openFromList)
                                    "已连接的机型", "连接设备" -> DevicesPage(model, target.page, ::openFromList, sendAction)
                                    "工作区" -> OriginalWorkspace(model, ::openFromList)
                                    "设置" -> OriginalSettings(model) {
                                        if (it == "栖历日历") openFromList("日历管理")
                                        else if (it in listOf("连接安全", "存储路径", "关于")) settingsDialog = it
                                        else openFromList(it)
                                    }
                                    "笔记", "待办" -> OriginalNotes(model, target.page == "待办", noteAction, workspace,
                                        floating, active = target.page == basePage)
                                    "日历" -> OriginalCalendar(model) { openFromList("日历管理") }
                                    "相册" -> OriginalPhotos(
                                        model = model,
                                        album = photoAlbum,
                                        searchQuery = photoSearchQuery,
                                        onAlbumChange = { next ->
                                            photoAlbum = next
                                            photoSearchOpen = false
                                            photoSearchQuery = ""
                                            activeGallery = null
                                        },
                                        onCloseSearch = {
                                            photoSearchOpen = false
                                            photoSearchQuery = ""
                                        },
                                        onGalleryChange = { activeGallery = it },
                                    )
                                }
                            }
                        }
                    }
                    if (floating && !hideBottomBar) FloatingNavigation(model, tab, tabBacking, ::selectTab, rootVisible, Modifier.align(Alignment.BottomCenter))
                }
            }
        }

        }
        fun dismiss(route: String) {
            if (routes.isNotEmpty()) closeRoute(route)
            else if (page == route) backEmbedded()
        }
        BackHandler(enabled = overlayPresent && activeGallery == null) {
            if (!movingRoute) visibleRoutes.lastOrNull()?.let(::dismiss)
        }
        val detail = Modifier.align(Alignment.CenterEnd).width(rightWidth).fillMaxHeight()
        Box(if (workspace.editing != null || activeGallery != null) detail.clearAndSetSemantics {} else detail) {
            HingeRouteOverlay(routeTransition, rtl, reducedMotion) { route, active ->
                if (route in embeddedPages) {
                    val activeAlbumName = if (route == "相册") photoAlbum?.text("name").orEmpty() else ""
                    val handleBack: () -> Unit = {
                        when {
                            route == "相册" && photoSearchOpen -> {
                                photoSearchOpen = false
                                photoSearchQuery = ""
                            }
                            route == "相册" && photoAlbum != null -> {
                                photoAlbum = null
                                photoSearchOpen = false
                                photoSearchQuery = ""
                            }
                            else -> dismiss(route)
                        }
                    }
                    Scaffold(topBar = {
                        HingeAlbumAwareTopBar(
                            page = route,
                            albumName = activeAlbumName,
                            searchOpen = route == "相册" && photoSearchOpen,
                            searchQuery = photoSearchQuery,
                            back = handleBack,
                            onOpenSearch = { photoSearchOpen = true },
                            onCloseSearch = {
                                photoSearchOpen = false
                                photoSearchQuery = ""
                            },
                            onSearchQueryChange = { photoSearchQuery = it },
                        ) {
                            if (route == "笔记" || route == "待办") {
                                IconButton(onClick = { noteAction++ }) { HIcon("Symbols.add_rounded", "新建$route") }
                            } else if (route == "已连接的机型" || route == "连接设备") {
                                IconButton(onClick = { model.refreshDiscovery() }) { HIcon("Symbols.refresh_rounded", "刷新设备发现") }
                            }
                        }
                    }) { padding ->
                        Box(Modifier.fillMaxSize().padding(padding)) {
                            when (route) {
                                "已连接的机型", "连接设备" -> DevicesPage(model, route, ::navigate, sendAction)
                                "笔记", "待办" -> OriginalNotes(model, route == "待办", noteAction, workspace,
                                    floating = false, active = route in visibleRoutes)
                                "日历" -> OriginalCalendar(model) { navigate("日历管理") }
                                "相册" -> OriginalPhotos(
                                    model = model,
                                    album = photoAlbum,
                                    searchQuery = photoSearchQuery,
                                    onAlbumChange = { next ->
                                        photoAlbum = next
                                        photoSearchOpen = false
                                        photoSearchQuery = ""
                                        activeGallery = null
                                    },
                                    onCloseSearch = {
                                        photoSearchOpen = false
                                        photoSearchQuery = ""
                                    },
                                    onGalleryChange = { activeGallery = it },
                                )
                            }
                        }
                    }
                } else HingePushedPage(model, route, active, ::navigate) { dismiss(route) }
            }
        }

        WorkspaceEditorLayer(workspace, detail)
        val density = androidx.compose.ui.platform.LocalDensity.current
        val ime = WindowInsets.ime
        val nav = WindowInsets.navigationBars
        val capsuleVisible = workspace.editing == null && !overlayPresent && floating && !hideBottomBar && ime.getBottom(density) == 0
        val bottom = when {
            capsuleVisible -> (if (nav.getBottom(density) > 0) 6.dp else 14.dp) + 76.dp
            workspace.editing == null && !overlayPresent && !floating && !hideBottomBar -> 80.dp
            else -> 0.dp
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)
            .windowInsetsPadding(nav.union(ime)).padding(bottom = bottom)) { data ->
            Surface(
                Modifier.padding(horizontal = if (capsuleVisible) 16.dp else 0.dp).fillMaxWidth().heightIn(min = 48.dp),
                shape = if (capsuleVisible) RoundedCornerShape(4.dp) else androidx.compose.ui.graphics.RectangleShape,
                color = MaterialTheme.colorScheme.inverseSurface,
            ) {
                Text(data.visuals.message, Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.inverseOnSurface)
            }
        }
        // 1:1 Lucent Player fullscreen photo viewer overlay at root level (covers TopAppBar & bottom bar).
        activeGallery?.let { request ->
            val lucentStyle = remember(model.settings["useLiquidGlass"]) {
                dev.chengeeker.lucent.LucentStyle(
                    glass = model.settings["useLiquidGlass"] == true,
                    translucent = false,
                    motion = true,
                    haptics = model.settings["hapticFeedbackEnabled"] != false,
                )
            }
            CompositionLocalProvider(
                dev.chengeeker.lucent.LocalLucentStyle provides lucentStyle,
                dev.chengeeker.lucent.review.LocalReviewHapticsEnabled provides { model.settings["hapticFeedbackEnabled"] != false },
            ) {
                key(request.start, request.media.firstOrNull()?.url, request.media.size) {
                    dev.chengeeker.lucent.review.ReviewGallery(
                        media = request.media,
                        start = request.start,
                        sources = request.sources,
                        onClose = request.onClose,
                        photoMenu = request.photoMenu,
                        photoDetails = request.photoDetails,
                        photoActions = request.photoActions,
                    )
                }
            }
        }
    }
    val nearby = PhoneTileSession.receiver
    LaunchedEffect(nearby, nearby?.stage, model.foreground) {
        if (model.foreground && (nearby?.stage == PhoneStage.Confirm || nearby?.stage == PhoneStage.ConfirmLink)) model.tilePanel = nearby
    }
    val panel = model.tilePanel
    LaunchedEffect(panel, panel?.stage) {
        if (panel?.stage == PhoneStage.Idle) model.tilePanel = null
    }
    LaunchedEffect(sendOrigin, page, routes, model.phone.stage, model.phone.files, model.foreground, panel) {
        if (pendingSend != null && (!maySend() || pendingSend?.second !== model.phone.files)) {
            pendingSend = null
            model.pairingRequest = null
        }
        val origin = sendOrigin ?: return@LaunchedEffect
        if (page != "连接设备" || model.phone.stage != PhoneStage.Choose) {
            if (page == "连接设备" || page == rootTabs[tab]) {
                openEmbedded(origin, tab, PageMotion.Back)
                routes = previousRoutes
            }
            sendOrigin = null
            pendingSend = null
            model.pairingRequest = null
        }
    }
    if (panel != null && panel.active) {
        PhoneShareSheet(model, panel) { navigate("传输记录") }
        return
    }
    val onSheet = model.phone.active && sendOrigin == null
    if (onSheet) {
        PhoneShareSheet(model, sendNearby = { sendToComputer(it) }, sendError = sendError, connect = {
            pendingSend = null
            sendOrigin = page
            previousRoutes = ArrayList(routes)
            routes = arrayListOf()
            navigate("连接设备")
        }) { navigate("传输记录") }
    }
    model.pairingRequest?.let { peer ->
        val id = peer.text("deviceId")
        val live = model.ready.any { sameDeviceId(it.text("deviceId"), id) }
        val current = model.devices.firstOrNull { sameDeviceId(it.text("deviceId"), id) }
        val sending = maySend() && pendingSend?.let { sameDeviceId(it.first, id) && it.second === model.phone.files } == true
        fun dismissPairing() { model.pairingRequest = null; pendingSend = null }
        if (live || current?.get("pairingRequired") != true || !model.foreground || (model.phone.active && !sending)) {
            LaunchedEffect(peer) { dismissPairing() }
        } else key(id) {
            ComputerPairingDialog(current, sending, ::dismissPairing) { code ->
                dismissPairing()
                if (sending) sendToComputer(current, code) else model.connectPeer(current, code)
            }
        }
    }
    if (onSheet || sendOrigin != null) return
    if (model.foreground && model.pairingRequest == null && settingsDialog.isEmpty()) {
        if (model.receivedFiles.isNotEmpty()) ReceivedFileDialog(model, model.receivedFiles) { navigate("传输记录") }
        model.pendingRelayInvite?.let { (sender, invite) ->
            val host = remember(invite.endpoint) {
                runCatching { java.net.URI(invite.endpoint).host ?: invite.endpoint }.getOrDefault(invite.endpoint)
            }
            var accepting by remember(invite) { mutableStateOf(false) }
            var inviteError by remember(invite) { mutableStateOf("") }
            HingeAlertDialog(
                onDismissRequest = { if (!accepting) model.pendingRelayInvite = null },
                title = { Text("接入 Cloud Relay") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("「$sender」正在邀请本机接入统一中转服务（$host），包含实时在线状态、公网桌面远控与加密文件中转。")
                        if (accepting) HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                        if (inviteError.isNotEmpty()) {
                            Text(inviteError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    HingeFilledButton(
                        enabled = !accepting,
                        onClick = {
                            accepting = true
                            inviteError = ""
                            model.run {
                                try {
                                    model.acceptRelayInvite(invite)
                                    model.activity.runOnUiThread {
                                        android.widget.Toast.makeText(
                                            model.activity,
                                            "已接入 Cloud Relay 并启用",
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    inviteError = "接入失败：${e.message}"
                                } finally {
                                    accepting = false
                                }
                            }
                        }
                    ) { Text("一键接入") }
                },
                dismissButton = {
                    TextButton(enabled = !accepting, onClick = { model.pendingRelayInvite = null }) {
                        Text("忽略")
                    }
                }
            )
        }
    }
    when(settingsDialog){
        "连接安全"->PairingSettings(model){settingsDialog=""}
        "存储路径"->StorageDialog(model){settingsDialog=""}
        "关于"->AboutDialog(model){settingsDialog=""}
    }
}

@Composable
private fun HingeAlbumAwareTopBar(
    page: String,
    albumName: String,
    searchOpen: Boolean,
    searchQuery: String,
    back: (() -> Unit)?,
    onOpenSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
) {
    if (page == "相册" && searchOpen) {
        val placeholder = if (albumName.isNotEmpty()) "搜索当前相册" else "搜索全部图片"
        TopAppBar(
            expandedHeight = 56.dp,
            navigationIcon = {
                IconButton(onClick = onCloseSearch) { HIcon("Symbols.arrow_back_rounded", "关闭搜索") }
            },
            title = {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                androidx.compose.foundation.text.BasicTextField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (searchQuery.isEmpty()) {
                                Text(placeholder, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            inner()
                        }
                    },
                )
            },
            actions = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchQueryChange("") }) { HIcon("Symbols.close_rounded", "清空") }
                }
                Spacer(Modifier.width(8.dp))
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
                scrolledContainerColor = MaterialTheme.colorScheme.surface,
            ),
        )
    } else {
        HingePageBar(if (page == "相册" && albumName.isNotEmpty()) albumName else page, back) {
            if (page == "相册") {
                val desc = if (albumName.isNotEmpty()) "搜索当前相册" else "搜索全部图片"
                IconButton(onClick = onOpenSearch) { HIcon("Symbols.search_rounded", desc) }
            }
            actions()
        }
    }
}

@Composable
private fun HingePageBar(
    page: String,
    back: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        expandedHeight = 56.dp,
        title = { Text(when (page) {
            "连接与保活" -> "保活设置"
            "连接设备" -> "连接电脑"
            "已连接的机型" -> "已连接的电脑"
            else -> page
        }, style = MaterialTheme.typography.titleLarge) },
        navigationIcon = {
            if (back != null) IconButton(onClick = back) { HIcon("Symbols.arrow_back_rounded", "返回上一页") }
        },
        actions = { actions(); Spacer(Modifier.width(8.dp)) },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
    )
}

@Composable
internal fun HingePushedPage(model: HingeModel, route: String, active: Boolean, open: (String) -> Unit, back: () -> Unit) {
    if (route in pagesWithOwnChrome) {
        when (route) {
            "个性化" -> OriginalAppearance(model, back)
            "通知历史" -> OriginalNotifications(model, back)
            "传输记录" -> OriginalHistory(model, back)
            "电脑详情" -> ComputerDetailPage(model, open, back)
            "电脑文件传输" -> ComputerFileTransferPage(model, back)
            "电脑桌面", "触控板", "游戏模式" -> DesktopPage(model, route, active, back)
            "日历管理" -> CalendarManagePage(model, back)
        }
    } else Scaffold(topBar = { HingePageBar(route, back) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (route) {
                "投屏与远控" -> OriginalScreenControl(model) { open("手机控制电脑") }
                "无线 ADB" -> WirelessAdbPage(model)
                "剪贴板同步" -> ClipboardSyncPage(model, open)
                "手机控制电脑" -> PhoneRemoteSettings(model, open)
                "公网远控" -> TunnelSettings(model, active, open)
                "权限管理" -> OriginalPermissionsPage(model)
                "连接与保活" -> OriginalKeepAlive(model)
                "手机互传" -> PhoneSharingSettings(model)
                "短信同步" -> OriginalSms(model)
                "默认应用" -> OriginalDefaultApps(model)
                "Cloud Relay" -> RelaySettingsPage(model)
                "按键预设" -> PresetsPage(model)
                RECEIVED_FILE_LOCATION -> model.receivedLocation?.let { ReceivedFileLocation(model, it) }
                    ?: Text("请从接收提示打开文件位置。", Modifier.padding(16.dp))
            }
        }
    }
}

@Composable fun Entry(title: String, detail: String = "", onClick: (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null) {
    val modifier = Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    Surface(modifier, shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.padding(16.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleMedium); if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            trailing?.invoke()
        }
    }
}
@Composable fun ContentColumn(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

fun copyText(model: HingeModel, value: String) { (model.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Hinge", value)); model.message = "已复制" }
@Composable fun ConfirmDelete(title: String, dismiss: () -> Unit, confirm: () -> Unit) = HingeAlertDialog(onDismissRequest = dismiss, title = { Text(title) }, confirmButton = { HingeFilledButton(onClick = confirm) { Text("确定") } }, dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
