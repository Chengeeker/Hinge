// Adapted from Review, Copyright 2026 Chengeeker, MIT.
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.chengeeker.lucent.review

import dev.chengeeker.glass.currentGlass
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.Build
import android.widget.ImageView
import coil.compose.SubcomposeAsyncImageContent
import coil.request.ImageRequest
import androidx.core.graphics.drawable.toBitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.calculateTargetValue
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.MotionPhotosOn
import androidx.compose.material.icons.rounded.PauseCircleOutline
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material3.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import dev.chengeeker.lucent.LucentVideo
import dev.chengeeker.lucent.LocalLucentStyle
import dev.chengeeker.lucent.LucentTokens
import dev.chengeeker.lucent.LivePhotoLayer
import dev.chengeeker.lucent.VideoSource
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sign
import kotlin.math.roundToInt
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified

val LocalGalleryOpenFrom = staticCompositionLocalOf<((List<GalleryMedia>, Int, Map<Int, GalleryOrigin>) -> Unit)?> { null }
internal fun GalleryMedia.galleryPreviewUrl(): String = (if (long || (width > 0 && height.toFloat() / width > 2f)) url else preview.ifBlank { url })
    .let { if (gif) it else it }

internal fun finishPhotoDetailsPull(progress: Float, travel: Float, dismissDistance: Float, downwardFling: Boolean): Boolean =
    travel > 0f && (progress >= minOf(.30f, dismissDistance / travel) || (progress > .05f && downwardFling))
internal fun galleryDoubleTapScale(scale: Float, long: Boolean): Float = when {
    scale <= 1.01f -> if (long) 3.5f else 2.5f
    scale <= 3.6f -> 6f
    else -> 1f
}

private val galleryCurve = CubicBezierEasing(.215f, .61f, .355f, 1f)

/** Choose a visible return flight even when rapid swiping outruns image decoding. */
internal enum class GalleryReturnVisual { PAGE, THUMBNAIL, PLACEHOLDER }
internal fun galleryReturnVisual(pageReady: Boolean, thumbnailReady: Boolean): GalleryReturnVisual =
    when {
        pageReady -> GalleryReturnVisual.PAGE
        thumbnailReady -> GalleryReturnVisual.THUMBNAIL
        else -> GalleryReturnVisual.PLACEHOLDER
    }



@Composable
fun ReviewGallery(media: List<GalleryMedia>, start: Int, sources: Map<Int, GalleryOrigin> = emptyMap(), onClose: () -> Unit, saving: Boolean = false,
    resolveMotion: (suspend (GalleryMedia) -> String?)? = null, originalLoader: GalleryOriginalLoader? = null,
    onPageSettled: (Int) -> Unit = {}, prepareReturn: suspend (Int) -> Unit = {},
    onSave: ((GalleryMedia) -> Unit)? = null,
    photoMenu: ((GalleryMedia) -> List<GalleryPhotoMenuItem>)? = null,
    photoDetails: (@Composable (GalleryMedia, LazyListState) -> Unit)? = null,
    photoActions: ((GalleryMedia) -> GalleryPhotoActions?)? = null,
) {
    require(media.isNotEmpty())
    val initial = start.coerceIn(media.indices)
    val pager = rememberPagerState(initial) { media.size }
    val scope = rememberCoroutineScope()
    val origin = remember { sources[initial] }
    val openingAnchor = remember { origin?.anchor() }
    val openingImage = remember { origin?.bitmap?.takeUnless(Bitmap::isRecycled) }
    val animateOpening = openingAnchor != null && (openingImage != null || media[initial].video.isBlank())
    val motion = remember { GalleryOpeningMotion(scope, if (animateOpening) 0f else 1f) }
    val atStart by remember(motion) { derivedStateOf { motion.position == 0f } }
    val fullyOpen by remember(motion) { derivedStateOf { motion.position == 1f } }
    var flight by remember { mutableStateOf<GalleryFlight?>(null) }
    var returnGeneration by remember { mutableIntStateOf(0) }
    var preparingReturn by remember { mutableStateOf(false) }
    // The settled page changes only when a fling ENDS. During rapid swipes the
    // return destination must follow the CURRENT page immediately.
    LaunchedEffect(pager.currentPage) {
        onPageSettled(pager.currentPage)
    }
    // Used only when neither the full page nor the grid thumbnail has decoded
    // yet. Still morph a visible card back instead of dropping the animation.
    val returnPlaceholder = remember {
        Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.rgb(57, 59, 63)) }
    }
    // The filmstrip may decode a small real preview before the remote full
    // image finishes. Reuse it as the return-flight bitmap when possible.
    val filmstripBitmaps = remember { mutableMapOf<Int, Bitmap>() }
    var viewport by remember { mutableStateOf(Rect.Zero) }
    val pagePlanes = remember { mutableMapOf<Int, () -> GalleryPlane?>() }
    val closing = motion.returning
    val preparingFlight = openingAnchor != null && openingImage != null && atStart && !closing
    val morphing = preparingFlight || (flight != null && (!fullyOpen || closing))
    DisposableEffect(flight) {
        val active = flight
        val source = active?.source
        if (active != null) {
            active.source.retainedHeight = active.anchor.retainedHeight
            active.source.covered = true
        }
        onDispose { source?.covered = false }
    }
    LaunchedEffect(fullyOpen, closing) {
        if (fullyOpen && !closing) {
            withFrameNanos {}
            if (!motion.returning && motion.position == 1f) flight = null
        }
    }
    fun close() {
        if (motion.returning || preparingReturn) return
        preparingReturn = true
        scope.launch {
            try {
                val page = pager.currentPage
                // Freeze an in-progress fling to the page the user is returning
                // from, before the asynchronous list positioning step.
                pager.requestScrollToPage(page)
                prepareReturn(page)
                if (flight == null || motion.position >= 1f) {
                    val source = sources[page]
                    val anchor = source?.anchor()
                    // Fast swipes can outrun OriginalImage's decode; in that
                    // case use the thumbnail bitmap already in memory.
                    val thumbnail = source?.bitmap?.takeUnless(Bitmap::isRecycled)
                        ?: filmstripBitmaps[page]?.takeUnless(Bitmap::isRecycled)
                    val decoded = pagePlanes[page]?.invoke()
                    val plane = when (galleryReturnVisual(decoded != null, thumbnail != null)) {
                        GalleryReturnVisual.PAGE -> requireNotNull(decoded)
                        GalleryReturnVisual.THUMBNAIL -> requireNotNull(thumbnail).let { bitmap ->
                            GalleryPlane(bitmap,
                                galleryImagePlane(viewport,
                                    Size(bitmap.width.toFloat(), bitmap.height.toFloat()), crop = false),
                                viewport)
                        }
                        GalleryReturnVisual.PLACEHOLDER ->
                            GalleryPlane(returnPlaceholder, viewport, viewport)
                    }
                    flight = if (source != null && anchor != null)
                        GalleryFlight(source, anchor, plane) else null
                }
                val generation = ++returnGeneration
                motion.returnToSource {
                    flight?.source?.covered = false
                    scope.launch {
                        withFrameNanos {}
                        snapshotFlow {
                            !motion.holdingGesture || !motion.returning || generation != returnGeneration
                        }.first { it }
                        if (motion.returning && generation == returnGeneration) onClose()
                    }
                }
            } finally {
                preparingReturn = false
            }
        }
    }
    @Composable fun Content(inDialog: Boolean) {
        val pulse = reviewPulse()
        val longPressPulse = reviewHaptic(ReviewHapticKind.LONG_PRESS)
        val item = media[pager.currentPage]
        val context = LocalContext.current
        var zoomed by remember { mutableStateOf(false) }
        var dragY by remember(pager.currentPage) { mutableFloatStateOf(0f) }
        var dragFraction by remember(pager.currentPage) { mutableFloatStateOf(0f) }

        var showControls by remember { mutableStateOf(true) }
        val photoMenuState = remember(item.url) { MutableTransitionState(false) }
        val menuVisible = !photoMenuState.isIdle || photoMenuState.currentState
        var nextMenuAction by remember(item.url) { mutableStateOf<(() -> Unit)?>(null) }
        LaunchedEffect(menuVisible, nextMenuAction) {
            if (!menuVisible) {
                val action = nextMenuAction
                nextMenuAction = null
                action?.invoke()
            }
        }
        var detailsOpen by remember(item.url) { mutableStateOf(false) }
        var pulledDetails by remember(item.url) { mutableFloatStateOf(0f) }
        var pullingDetails by remember(item.url) { mutableStateOf(false) }
        var viewerHeight by remember { mutableIntStateOf(0) }
        val moveDetails = dev.chengeeker.lucent.LocalLucentStyle.current.motion
        val detailProgress by animateFloatAsState(if (detailsOpen) 1f - pulledDetails else 0f,
            if (pullingDetails || !moveDetails) snap() else tween(240, easing = galleryCurve),
            label = "photo-details-progress")
        val detailsVisible = detailsOpen || detailProgress > 0f
        val detailsList = remember(item.url, detailsVisible) { LazyListState() }
        var directDetailsPull by remember(item.url) { mutableStateOf(false) }
        val photoHeight = 1f - .57f * detailProgress
        val topInsets = WindowInsets.statusBarsIgnoringVisibility.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
        val toolbarInset = topInsets.asPaddingValues().calculateTopPadding() + 68.dp
        val photoTop = toolbarInset * detailProgress
        val view = LocalView.current
        val windowHeight = LocalWindowInfo.current.containerSize.height
        val flingThreshold = with(LocalDensity.current) { 650.dp.toPx() }
        val dismissDistance = with(LocalDensity.current) { 96.dp.toPx() }
        fun detailsTravel() = (viewerHeight.takeIf { it > 0 } ?: view.height.takeIf { it > 0 } ?: windowHeight) * .57f
        fun pullDetails(delta: Float): Float {
            val detailsTravel = detailsTravel()
            if (!detailsOpen || detailsTravel <= 0f || (delta < 0f && pulledDetails == 0f)) return 0f
            val next = (pulledDetails + delta / detailsTravel).coerceIn(0f, 1f)
            val consumed = (next - pulledDetails) * detailsTravel
            pullingDetails = true
            pulledDetails = next
            return consumed
        }
        fun releaseDetails(downwardFling: Boolean = false, cancelled: Boolean = false) {
            if (detailsOpen && !cancelled &&
                finishPhotoDetailsPull(pulledDetails, detailsTravel(), dismissDistance, downwardFling)) detailsOpen = false
            pulledDetails = 0f
            pullingDetails = false
        }
        fun openDetails() {
            pulledDetails = 0f
            pullingDetails = false
            directDetailsPull = false
            detailsOpen = true
        }
        val pull by rememberUpdatedState(::pullDetails)
        val release by rememberUpdatedState(::releaseDetails)
        val detailsGlass = dev.chengeeker.lucent.LocalLucentStyle.current.glass
        val detailsPullInput = if (!detailsOpen) Modifier else Modifier.pointerInput(detailsList, detailsGlass) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val panelTop = size.height * .43f - if (detailsGlass) 20.dp.toPx() else 0f
                if (down.position.y >= panelTop && detailsList.canScrollBackward) return@awaitEachGesture
                val slop = viewConfiguration.touchSlop
                val velocity = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
                try {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (event.changes.any { it.id != down.id && it.pressed }) break
                        velocity.addPosition(change.uptimeMillis, change.position)
                        if (!directDetailsPull) {
                            if (!change.pressed) break
                            val offset = change.position - down.position
                            if (offset.y < -slop || (abs(offset.x) > slop && abs(offset.x) >= abs(offset.y))) break
                            if (offset.y > slop) {
                                directDetailsPull = true
                                pull(offset.y - slop)
                            }
                        } else {
                            pull(change.position.y - change.previousPosition.y)
                        }
                        if (directDetailsPull) {
                            change.consume()
                            if (!change.pressed) {
                                release(velocity.calculateVelocity().y > flingThreshold, false)
                                directDetailsPull = false
                            }
                        }
                    } while (change.pressed)
                } finally {
                    if (directDetailsPull) {
                        release(false, true)
                        directDetailsPull = false
                    }
                }
            }
        }
        val detailsScroll = remember(item.url, flingThreshold) {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                    if (!directDetailsPull && source == NestedScrollSource.UserInput && available.y < 0f)
                        Offset(0f, pull(available.y)) else Offset.Zero

                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                    if (!directDetailsPull && source == NestedScrollSource.UserInput && available.y > 0f)
                        Offset(0f, pull(available.y)) else Offset.Zero

                override suspend fun onPreFling(available: Velocity): Velocity {
                    if (directDetailsPull || !pullingDetails) return Velocity.Zero
                    release(available.y > flingThreshold, false)
                    return Velocity(0f, available.y)
                }
            }
        }
        var currentOriginalState by remember { mutableStateOf<GalleryHiResState?>(null) }
        var playingMotion by remember(item.url) { mutableStateOf(false) }
        var motionError by remember(item.url) { mutableStateOf(false) }
        var videoControlsHeight by remember { mutableIntStateOf(0) }
        var videoFullscreen by remember { mutableStateOf(false) }
        val thumbnails = rememberLazyListState(pager.currentPage)
        val mainDragging by pager.interactionSource.collectIsDraggedAsState()
        val thumbnailsDragging by thumbnails.interactionSource.collectIsDraggedAsState()
        var committedPage by remember { mutableIntStateOf(pager.currentPage) }
        var readyPage by remember { mutableStateOf<Int?>(null) }
        fun centeredPage() = galleryPlaybackCandidate(
            pager.currentPage, pager.settledPage, pager.currentPageOffsetFraction,
            moving = mainDragging || pager.isScrollInProgress || thumbnailsDragging || thumbnails.isScrollInProgress,
        )
        val center by remember(pager, thumbnails) { derivedStateOf { centeredPage() } }
        LaunchedEffect(pager, thumbnails) {
            snapshotFlow { centeredPage() }.collectLatest { candidate ->
                readyPage = null
                if (candidate != null) {
                    // A strip request can reach the pager before the next fling frame.
                    delay(120)
                    if (centeredPage() == candidate) {
                        committedPage = candidate
                        readyPage = candidate
                    }
                }
            }
        }
        val pageReady = readyPage != null && readyPage == center
        val liveUrl by produceState<String?>(null, item.url, resolveMotion, pageReady) {
            value = if (pageReady && item.video.isBlank()) resolveMotion?.invoke(item) else null
        }
        LaunchedEffect(mainDragging, thumbnailsDragging) {
            if (mainDragging || thumbnailsDragging) playingMotion = false
        }

        val density = LocalDensity.current
        val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val window = if (inDialog) (view.parent as? DialogWindowProvider)?.window else LocalActivity.current?.window
        DisposableEffect(window, inDialog) {
            if (inDialog) window?.apply {
                setWindowAnimations(0)
                setDimAmount(0f)
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(this, false)
                androidx.core.view.WindowCompat.getInsetsController(this, view).apply { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false }
            }
            val bars = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, view) }
            val lightStatus = bars?.isAppearanceLightStatusBars
            val lightNavigation = bars?.isAppearanceLightNavigationBars
            bars?.apply { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false }
            val status = androidx.core.view.WindowInsetsCompat.Type.statusBars()
            onDispose {
                if (!inDialog) bars?.apply {
                    show(status)
                    isAppearanceLightStatusBars = lightStatus ?: false
                    isAppearanceLightNavigationBars = lightNavigation ?: false
                }
            }
        }
        LaunchedEffect(window, showControls) {
            window?.let {
                val bars = androidx.core.view.WindowCompat.getInsetsController(it, view)
                val status = androidx.core.view.WindowInsetsCompat.Type.statusBars()
                if (showControls) bars.show(status) else bars.hide(status)
            }
        }
        val hasHdr = item.hdr || GalleryHdrRegistry.observeHdr(item.hdrKey)
        var hdrActive by remember(window) { mutableStateOf(false) }
        LaunchedEffect(hasHdr, fullyOpen, closing) {
            if (!hasHdr) hdrActive = false
            else if (motion.position == 1f && !closing) hdrActive = true
        }
        DisposableEffect(window, hdrActive) {
            val original = if (Build.VERSION.SDK_INT >= 26) window?.colorMode else null
            val changed = Build.VERSION.SDK_INT >= 34 && hdrActive && view.display?.isHdr == true && original != ActivityInfo.COLOR_MODE_HDR
            if (Build.VERSION.SDK_INT >= 34 && changed) {
                window?.colorMode = ActivityInfo.COLOR_MODE_HDR
                if (Build.VERSION.SDK_INT >= 35) window?.setDesiredHdrHeadroom(0f)
            }
            onDispose { if (Build.VERSION.SDK_INT >= 34 && changed && original != null) window?.colorMode = original }
        }
        fun back() {
            when {
                menuVisible -> photoMenuState.targetState = false
                detailsOpen -> { detailsOpen = false; releaseDetails() }
                playingMotion -> playingMotion = false
                else -> close()
            }
        }
        BackHandler { back() }
        val mediaLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
        val mediaBackdrop = remember(mediaLayer) { ReviewBackdrop(mediaLayer, BackdropScene.Gallery) }
        CompositionLocalProvider(LocalBackdrop provides mediaBackdrop) {
        // Local gesture geometry is valid even when positionOnScreen() is unavailable.
        Box(Modifier.fillMaxSize().onSizeChanged { viewerHeight = it.height }.onGloballyPositioned { coordinates ->
            val position = coordinates.positionOnScreen()
            if (!position.isSpecified) return@onGloballyPositioned
            viewport = Rect(position, Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
            if (animateOpening && motion.position == 0f && !motion.returning && flight == null) {
                if (origin != null && openingAnchor != null && openingImage != null) {
                    val destination = galleryImagePlane(viewport, Size(openingImage.width.toFloat(), openingImage.height.toFloat()), crop = false)
                    flight = GalleryFlight(origin, openingAnchor, GalleryPlane(openingImage, destination, viewport))
                }
                motion.open()
            }
        }.then(detailsPullInput).galleryOverlayInput(
            target = { if (motion.returning) flight?.anchor?.visible?.translate(-viewport.topLeft) else null },
            canSwipe = { flight != null && media.size > 1 && !motion.returning },
            hold = { motion.holdingGesture = it },
            reopen = { if (motion.returning) { returnGeneration++; flight?.source?.covered = true; pulse(); motion.open() } },
            swipe = { direction ->
                val index = pager.currentPage + if (direction < 0) 1 else -1
                if (index in media.indices) {
                    motion.finishOpening(); flight = null
                    scope.launch { pager.scrollToPage(index) }
                }
            },
        ).graphicsLayer { alpha = if (closing && !morphing) motion.position else 1f }
            .drawBehind { drawRect(Color.Black, alpha = motion.position * (1f - dragFraction).coerceIn(0f, 1f)) }) {
            // Record the padded photo in viewport coordinates so the lens sees the same gap as the screen.
            Box(Modifier.fillMaxSize().clipToBounds().recordBackdrop(mediaBackdrop)) {
            HorizontalPager(pager, userScrollEnabled = !menuVisible && !detailsVisible && !zoomed && !videoFullscreen && !closing && !preparingReturn && !morphing,
                modifier = Modifier.fillMaxWidth().fillMaxHeight(photoHeight)
                    .then(if (menuVisible) Modifier.clearAndSetSemantics { } else Modifier)
                    .padding(top = photoTop).graphicsLayer {
                    alpha = when {
                        morphing -> 0f
                        animateOpening && openingImage == null && !closing -> motion.position
                        else -> 1f
                    }
                }, beyondViewportPageCount = 0) { page ->
                val picture = media[page]
                if (picture.video.isNotBlank()) {
                    if (pageReady && page == readyPage && fullyOpen && !closing) key(picture.video) {
                        LucentVideo(listOf(VideoSource("自动", picture.video)), Modifier.fillMaxSize(), autoplay = true, title = picture.description,
                            onControlsHeight = { videoControlsHeight = it }, onControlsVisibilityChanged = { showControls = it },
                            onFullscreenChanged = { videoFullscreen = it },
                            onHdrMetadataChanged = { detected -> if (detected) GalleryHdrRegistry.recordHdr(picture.hdrKey) })
                    } else Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                        GalleryMediaImage(picture, "视频封面", Modifier.fillMaxSize())
                        Icon(Icons.Rounded.PlayCircle, "播放视频", Modifier.size(56.dp), tint = Color.White)
                    }
                } else run {
                    val firstBitmap = remember(page) { if (page == initial) openingImage else sources[page]?.bitmap }
                    var scale by remember(page) { mutableFloatStateOf(1f) }
                    var pan by remember(page) { mutableStateOf(Offset.Zero) }
                    val highRes = rememberGalleryHiResState(picture.url)
                    SideEffect {
                        if (page == pager.currentPage && currentOriginalState !== highRes)
                            currentOriginalState = highRes
                    }
                    var displayedBitmap by remember(page) { mutableStateOf(firstBitmap) }
                    var fullImageReady by remember(page, picture.url) { mutableStateOf(false) }
                    var zoomAnimation by remember(page) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
                    if (!picture.localSource)
                        GalleryAdjacentPrefetch(media, page, fullImageReady && page == pager.settledPage && !pager.isScrollInProgress && !closing)
                    DisposableEffect(page) {
                        pagePlanes[page] = {
                            displayedBitmap?.takeUnless(Bitmap::isRecycled)?.let { bitmap ->
                                val plane = galleryImagePlane(viewport, Size(bitmap.width.toFloat(), bitmap.height.toFloat()), crop = false)
                                val center = viewport.center
                                GalleryPlane(bitmap, Rect(center + (plane.topLeft - center) * scale + pan + Offset(0f, dragY),
                                    center + (plane.bottomRight - center) * scale + pan + Offset(0f, dragY)), viewport)
                            }
                        }
                        onDispose { pagePlanes.remove(page) }
                    }
                    LaunchedEffect(pager.currentPage, detailsOpen) {
                        zoomAnimation?.cancel(); scale = 1f; pan = Offset.Zero; zoomed = false
                        if (detailsOpen) { playingMotion = false; dragY = 0f; dragFraction = 0f }
                    }
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val density = LocalDensity.current
                        val pageWidth = maxWidth; val pageHeight = maxHeight
                        val width = with(density) { pageWidth.toPx() }; val height = with(density) { pageHeight.toPx() }
                        val gesture = rememberTransformableState { zoom, offset, _ ->
                            zoomAnimation?.cancel()
                            scale = (scale * zoom).coerceIn(1f, 8f)
                            pan = Offset((pan.x + offset.x).coerceIn(-width * (scale - 1) / 2, width * (scale - 1) / 2),
                                (pan.y + offset.y).coerceIn(-height * (scale - 1) / 2, height * (scale - 1) / 2)); zoomed = scale > 1.01f
                        }
                        Box(Modifier.fillMaxSize().transformable(gesture, canPan = { scale > 1f }, enabled = !detailsVisible)
                            .pointerInput(page, width, height, detailsVisible) { if (!detailsVisible) detectTapGestures(onTap = { tap ->
                                if (tap.x >= width / 3 && tap.x < width * 2 / 3) showControls = !showControls else close()
                            }, onLongPress = { if (page == pager.currentPage && liveUrl != null) { longPressPulse(); playingMotion = true } },
                            onPress = { try { tryAwaitRelease() } finally { if (page == pager.currentPage && liveUrl != null) playingMotion = false } }, onDoubleTap = { tap ->
                                pulse()
                                zoomAnimation?.cancel()
                                val target = galleryDoubleTapScale(scale, picture.long)
                                val from = pan
                                val imageSize = displayedBitmap?.takeUnless(Bitmap::isRecycled)?.let { Size(it.width.toFloat(), it.height.toFloat()) }
                                val focus = galleryDoubleTapFocus(Size(width, height), imageSize, scale, pan, dragY, tap)
                                val destination = focus - (focus - from) * (target / scale)
                                val boundX = width * (target - 1) / 2
                                val boundY = height * (target - 1) / 2
                                val to = Offset(destination.x.coerceIn(-boundX, boundX), destination.y.coerceIn(-boundY, boundY))
                                zoomed = true
                                zoomAnimation = scope.launch {
                                    val initialScale = scale
                                    Animatable(0f).animateTo(1f, tween(220, easing = galleryCurve)) {
                                        scale = initialScale + (target - initialScale) * value
                                        pan = from + (to - from) * value
                                    }
                                    zoomed = scale > 1.01f
                                }
                            }) }
                            .pointerInput(page, zoomed, closing, height, detailsVisible) { if (!zoomed && !closing && !detailsVisible) detectVerticalDragGestures(onDragEnd = {
                                if (abs(dragY) > height * .18f) { pulse(); close() }
                                else scope.launch { Animatable(dragY).animateTo(0f, tween(200, easing = galleryCurve)) { dragY = value; dragFraction = abs(value) / (height * .5f) } }
                            }, onDragCancel = { dragY = 0f; dragFraction = 0f }) { _, delta ->
                                dragY += delta; dragFraction = abs(dragY) / (height * .5f)
                            } }, contentAlignment = Alignment.Center) {
                            Box(Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = pan.x; translationY = pan.y + dragY }, contentAlignment = Alignment.Center) {
                                OriginalImage(picture, Modifier.fillMaxSize(), previewBitmap = firstBitmap,
                                    onBitmap = { displayedBitmap = it; fullImageReady = true }, showImage = !morphing)
                                GalleryHighResolutionLayer(picture, highRes, scale, pan, Size(width, height),
                                    originalLoader = originalLoader,
                                    preserveHdr = picture.hdr || GalleryHdrRegistry.observeHdr(picture.hdrKey),
                                    active = page == pager.currentPage && !detailsOpen && !morphing && !closing)
                                if (page == pager.currentPage && liveUrl != null && !detailsOpen && !closing && !morphing)
                                    LivePhotoLayer(liveUrl!!, playingMotion, onError = { playingMotion = false; motionError = true },
                                        onStopped = { playingMotion = false }, modifier = Modifier.fillMaxSize())

                            }
                        }
                    }
                }
            }
            }
            // Keep input attached until the handoff. Sample position only inside the draw phase.
            if (morphing) flight?.let {
                if (!atStart || it.source.covered) GalleryFlightImage(it, viewport.topLeft) { motion.position }
            }
            val chrome = showControls && !detailsVisible && !videoFullscreen && fullyOpen && !closing && dragFraction == 0f
            val layoutItem = media[committedPage.coerceIn(media.indices)]
            val videoThumbnail = layoutItem.video.isNotBlank()
            val bottomInsets = WindowInsets.navigationBarsIgnoringVisibility.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
            var actionsExpanded by rememberSaveable { mutableStateOf(true) }
            val quickActions = if (!videoThumbnail) photoActions?.invoke(layoutItem) else null
            val compactStrip = quickActions != null && (actionsExpanded || media.size == 1)
            val stripSize = density.galleryFilmstripSize(
                if (viewport.isEmpty) LocalWindowInfo.current.containerSize
                else IntSize(viewport.width.roundToInt(), viewport.height.roundToInt()),
                compactStrip,
            )
            val stripBottom = if (videoThumbnail && videoControlsHeight > 0)
                with(density) { videoControlsHeight.toDp() } + 8.dp else if (compactStrip) 12.dp else 32.dp
            val stripPresent = media.size > 1 && !(landscape && videoThumbnail)
            fun toggleActions(expanded: Boolean) {
                if (actionsExpanded != expanded) {
                    actionsExpanded = expanded
                    pulse()
                }
            }
            if (detailsVisible && photoDetails != null) {
                val shape = RoundedCornerShape(topStart = LucentTokens.cardRadius, topEnd = LucentTokens.cardRadius)
                val style = LocalLucentStyle.current
                val solid = MaterialTheme.colorScheme.surfaceContainer
                val overlap = if (style.glass && viewerHeight > 0)
                    with(density) { 20.dp.toPx() } / viewerHeight else 0f
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .fillMaxHeight((.57f + overlap).coerceAtMost(1f))
                    // Move the drawing without moving the scroll input's origin during a drag.
                    .drawWithContent {
                        val shift = size.height * (1f - detailProgress)
                        clipRect { translate(top = shift) { this@drawWithContent.drawContent() } }
                    }
                    .galleryGlassSurface(shape, solid, if (style.translucent || (style.glass && currentGlass() != null)) .76f else .92f)
                    .clip(shape).windowInsetsPadding(bottomInsets).nestedScroll(detailsScroll)) {
                    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) { photoDetails(item, detailsList) }
                }
            }
            if (chrome || detailsOpen) Row(Modifier.fillMaxWidth().zIndex(if (menuVisible) 1f else 0f)
                .then(if (menuVisible) Modifier.clearAndSetSemantics { } else Modifier)
                .windowInsetsPadding(topInsets)
                .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                GalleryGlassButton(Icons.AutoMirrored.Outlined.ArrowBack, "返回",
                    click = { if (detailsOpen || menuVisible) back() else close() })
                Spacer(Modifier.weight(1f))
                if (detailsOpen) Text("照片属性", color = Color.White, style = MaterialTheme.typography.titleMedium)
                else if (liveUrl != null) {
                    val pill = RoundedCornerShape(20.dp)
                    val textColor = if (playingMotion) Color.Black else Color.White
                    val background by animateColorAsState(if (playingMotion) Color.White else Color.Black.copy(alpha = .54f), tween(250), label = "live-background")
                    val outline by animateColorAsState(if (playingMotion) Color.White else Color.White.copy(alpha = .24f), tween(250), label = "live-outline")
                    Row(Modifier.clip(pill).background(background).border(1.dp, outline, pill)
                        .then(if (menuVisible) Modifier else Modifier.reviewClickable { playingMotion = !playingMotion; motionError = false })
                        .padding(horizontal = 15.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (playingMotion) Icons.Rounded.PauseCircleOutline else Icons.Rounded.PlayCircleOutline, null, Modifier.size(16.dp), tint = textColor)
                        Spacer(Modifier.width(5.dp))
                        Text(if (playingMotion) "暂停 Live 图" else "播放 Live 图", color = textColor, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                    }
                } else Text("${pager.currentPage + 1} / ${media.size}",
                    Modifier.background(Color.Black.copy(alpha = .45f), RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
                    color = Color.White, fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                if (!detailsOpen && item.video.isBlank() && (photoMenu != null || photoDetails != null)) {
                    GalleryGlassButton(Icons.Rounded.MoreVert, "更多",
                        enabled = !pager.isScrollInProgress && nextMenuAction == null) {
                        photoMenuState.targetState = !photoMenuState.targetState
                    }
                } else if (!detailsOpen && onSave != null) {
                    GalleryGlassButton(Icons.Rounded.Download, if (item.localSource) "另存副本" else "下载",
                        enabled = !saving, busy = saving) { onSave(item) }
                } else Spacer(Modifier.width(48.dp))
            }
            if (chrome && hasHdr && item.video.isBlank()) HdrBadge(Modifier.align(Alignment.BottomEnd).windowInsetsPadding(bottomInsets)
                .padding(end = 16.dp, bottom = if (compactStrip) {
                    if (stripPresent) 84.dp + stripSize.height else 76.dp
                } else if (media.size > 1) 46.dp + stripSize.height else 24.dp))
            if (motionError && chrome) Text("动态照片播放失败", Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = .7f), RoundedCornerShape(12.dp)).padding(12.dp), color = Color.White)
            // The original-file action follows the same glass preference as the top buttons.
            // Follow the measured filmstrip geometry, including the large-window scale.
            if (chrome && item.showOriginalControl) {
                val highResState = currentOriginalState?.takeIf { it.url == item.url }
                Box(
                    Modifier.align(Alignment.BottomCenter)
                        .windowInsetsPadding(bottomInsets)
                        .padding(bottom = galleryOriginalPillBottomMargin(stripPresent, stripBottom, stripSize.height)),
                    contentAlignment = Alignment.Center,
                ) {
                    GalleryOriginalPill(highResState, hasHdr)
                }
            }
            if (chrome && (stripPresent || quickActions != null)) {
                val bottomPadding by androidx.compose.animation.core.animateDpAsState(stripBottom,
                    animationSpec = if (moveDetails) tween(180) else snap(), label = "gallery-bottom-inset")
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsPadding(bottomInsets)
                    .then(if (menuVisible) Modifier.clearAndSetSemantics { } else Modifier)
                    .padding(bottom = bottomPadding)) {
                    if (stripPresent) GalleryThumbnails(media, pager, Modifier.fillMaxWidth().padding(horizontal = FilmstripEdge),
                        thumbnails = thumbnails,
                        compact = compactStrip, stripSize = stripSize,
                        resolveMotion = resolveMotion,
                        onExpandActions = if (quickActions != null && !menuVisible && pageReady) ::toggleActions else null,
                        onThumbnailReady = { index, bitmap ->
                            if (!bitmap.isRecycled) {
                                filmstripBitmaps[index] = bitmap
                                if (filmstripBitmaps.size > 16) {
                                    filmstripBitmaps.keys.sortedBy { abs(it - pager.currentPage) }
                                        .drop(16).forEach { filmstripBitmaps.remove(it) }
                                }
                            }
                        })
                    if (quickActions != null) AnimatedVisibility(visible = compactStrip,
                        enter = if (moveDetails) slideInVertically(tween(180)) { it } +
                            expandVertically(tween(180), expandFrom = Alignment.Top, clip = false) + fadeIn(tween(120)) else EnterTransition.None,
                        exit = if (moveDetails) slideOutVertically(tween(160)) { it } +
                            shrinkVertically(tween(160), shrinkTowards = Alignment.Top, clip = false) + fadeOut(tween(115)) else ExitTransition.None,
                    ) {
                        Box(Modifier.padding(top = if (stripPresent) 8.dp else 0.dp)) {
                            GalleryQuickActions(quickActions,
                                enabled = compactStrip && !menuVisible && pageReady,
                                onDetails = if (photoDetails != null) ::openDetails else null)
                        }
                    }
                }
            }

            if (item.video.isBlank() && (photoMenu != null || photoDetails != null)) {
                val items = if (menuVisible) buildList {
                    addAll(photoMenu?.invoke(item).orEmpty())
                    if (photoDetails != null) add(GalleryPhotoMenuItem("查看属性", action = ::openDetails))
                } else emptyList()
                GalleryPhotoMenu(photoMenuState, items, topInsets, bottomInsets,
                    onDismiss = { photoMenuState.targetState = false },
                    onSelect = { action ->
                        nextMenuAction = action
                        photoMenuState.targetState = false
                    },
                )
            }

        }
        }
    }
    if (sources.isEmpty()) {
        Dialog(onDismissRequest = ::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) { Content(true) }
    } else Content(false)
}

private fun galleryRatio(media: GalleryMedia): Float = if (media.width > 0 && media.height > 0) media.width.toFloat() / media.height else 1f

internal fun galleryPlaybackCandidate(page: Int, settledPage: Int, offset: Float, moving: Boolean): Int? =
    page.takeIf { !moving && page == settledPage && offset == 0f }

internal fun galleryFilmstripVerticalGesture(x: Float, y: Float, slop: Float): Boolean? = when {
    abs(y) >= slop && abs(y) > abs(x) * 1.25f -> true
    abs(x) >= slop -> false
    else -> null
}

internal fun galleryThumbnailOffsetToRequest(
    thumbnailOffset: Float,
    pagerOffset: Float,
    samePage: Boolean,
    moving: Boolean,
): Float? = when {
    // Replace even a fractional request that the pager has not measured yet.
    !moving -> 0f
    !samePage || abs(pagerOffset - thumbnailOffset) > .001f -> thumbnailOffset
    else -> null
}

private val FilmstripEdge = 12.dp
private val FilmstripReferenceLimit = 400.dp
private val FilmstripScaleThreshold = 600.dp

internal data class GalleryFilmstripSize(val cellWidthPx: Int, val height: Dp, val scale: Float)

// The gallery may be in a split window. Rotating the same viewport keeps its short edge.
internal fun Density.galleryFilmstripSize(viewport: IntSize, compact: Boolean): GalleryFilmstripSize {
    val shortSide = minOf(viewport.width, viewport.height)
    val reference = (shortSide - 2 * FilmstripEdge.roundToPx()).coerceIn(0, FilmstripReferenceLimit.roundToPx())
    val extra = (shortSide - FilmstripScaleThreshold.toPx()).coerceAtLeast(0f)
    val scale = 1f + extra / FilmstripReferenceLimit.toPx()
    val pitch = reference * if (compact) .12f else .16f
    val height = if (compact) 40.dp else 64.dp
    return GalleryFilmstripSize((pitch * scale).roundToInt().coerceAtLeast(1), height * scale, scale)
}

@Composable
internal fun GalleryThumbnails(media: List<GalleryMedia>, pager: androidx.compose.foundation.pager.PagerState, modifier: Modifier,
    thumbnails: LazyListState,
    stripSize: GalleryFilmstripSize,
    compact: Boolean = false, onExpandActions: ((Boolean) -> Unit)? = null,
    resolveMotion: (suspend (GalleryMedia) -> String?)? = null,
    onThumbnailReady: (Int, Bitmap) -> Unit = { _, _ -> }) {
    val dragged by thumbnails.interactionSource.collectIsDraggedAsState()
    val mainDragged by pager.interactionSource.collectIsDraggedAsState()
    var scrollOwner by remember(compact) { mutableIntStateOf(1) }
    var stripPressed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val tick = reviewPulse()
    LaunchedEffect(dragged, mainDragged, compact) {
        if (dragged) { scrollOwner = 2; pager.stopScroll() }
        else if (mainDragged && !stripPressed) { scrollOwner = 1; thumbnails.stopScroll() }
    }
    val changeActions by rememberUpdatedState(onExpandActions)
    val currentCompact by rememberUpdatedState(compact)
    val stripModifier = modifier.then(if (onExpandActions == null) Modifier else Modifier.semantics {
        customActions = listOf(CustomAccessibilityAction(if (compact) "收起快捷操作" else "展开快捷操作") {
            changeActions?.invoke(!compact); true
        })
    }).pointerInput(Unit) {
            val slop = viewConfiguration.touchSlop
            val threshold = slop + 24.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.isConsumed) return@awaitEachGesture
                stripPressed = true
                var vertical: Boolean? = null
                try {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (event.changes.any { it.id != down.id && it.pressed }) break
                        val delta = change.position - down.position
                        if (vertical == null && change.pressed) {
                            vertical = galleryFilmstripVerticalGesture(delta.x, delta.y, slop)
                            if (vertical == false) scrollOwner = 2
                            if (vertical == true && changeActions == null) vertical = false
                        }
                        if (vertical == true) {
                            change.consume()
                            if (!change.pressed && abs(delta.y) >= threshold)
                                changeActions?.invoke(galleryActionsAfterSwipe(currentCompact, delta.y, threshold))
                        }
                    } while (change.pressed)
                } finally {
                    stripPressed = false
                }
            }
        }
    BoxWithConstraints(stripModifier) {
        val density = LocalDensity.current
        val scale = stripSize.scale
        val cellPixels = stripSize.cellWidthPx.coerceAtMost(constraints.maxWidth).coerceAtLeast(1).toFloat()
        val cell = with(density) { cellPixels.toDp() }
        val decay = rememberSplineBasedDecay<Float>()
        var dragDirection by remember { mutableFloatStateOf(0f) }
        LaunchedEffect(dragged, cellPixels) {
            if (dragged) {
                dragDirection = 0f
                var previous: Float? = null
                snapshotFlow { thumbnails.firstVisibleItemIndex * cellPixels + thumbnails.firstVisibleItemScrollOffset }
                    .collect { position ->
                        previous?.let { if (abs(position - it) > .1f) dragDirection = (position - it).sign }
                        previous = position
                    }
            }
        }
        val direction by rememberUpdatedState(dragDirection)
        val fling = remember(thumbnails, cellPixels, media.size, decay) {
            object : FlingBehavior {
                override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
                    val layout = thumbnails.layoutInfo
                    val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
                    val item = layout.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - center) } ?: return initialVelocity
                    val position = (item.index + (center - item.offset - item.size / 2f) / cellPixels).coerceIn(0f, media.lastIndex.toFloat())
                    val projected = (position + decay.calculateTargetValue(0f, initialVelocity) / cellPixels).coerceIn(0f, media.lastIndex.toFloat())
                    val motion = if (abs(initialVelocity) > 1f) initialVelocity.sign else direction
                    val target = when { motion > 0f -> ceil(projected); motion < 0f -> floor(projected); else -> projected.roundToInt().toFloat() }.coerceIn(0f, media.lastIndex.toFloat())
                    val distance = (target - position) * cellPixels
                    if (abs(distance) < .5f) return 0f
                    val duration = (abs(distance) / abs(initialVelocity).coerceAtLeast(cellPixels * 2f) * 2000f).roundToInt().coerceIn(180, 700)
                    var consumed = 0f
                    animate(0f, distance, animationSpec = tween(duration, easing = LinearOutSlowInEasing)) { value, _ ->
                        consumed += scrollBy(value - consumed)
                    }
                    return 0f
                }
            }
        }
        LaunchedEffect(scrollOwner, cellPixels) {
            if (scrollOwner == 1) {
                snapshotFlow {
                    if (stripPressed || dragged) null else pager.currentPage to pager.currentPageOffsetFraction
                }.collectLatest { position ->
                    val (page, fraction) = position ?: return@collectLatest
                    // The default scroll priority yields to a new thumbnail drag.
                    if (scrollOwner == 1 && !stripPressed && !dragged)
                        thumbnails.scrollToItem(page, (fraction * cellPixels).roundToInt())
                }
            } else {
                var previousPage = -1
                var lastTick = 0L
                snapshotFlow {
                    val layout = thumbnails.layoutInfo
                    val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
                    val position = layout.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - center) }
                        ?.let { it.index + (center - it.offset - it.size / 2f) / cellPixels }
                    Triple(position, dragged || thumbnails.isScrollInProgress, stripPressed)
                }.collectLatest { (rawPosition, moving, pressed) ->
                    if (rawPosition == null || scrollOwner != 2 || mainDragged) return@collectLatest
                    if (!moving) {
                        if (pressed) return@collectLatest
                        // Drag release can briefly report idle before the fling starts.
                        withFrameNanos {}
                        if (scrollOwner != 2 || mainDragged || stripPressed || dragged || thumbnails.isScrollInProgress)
                            return@collectLatest
                    }
                    val position = rawPosition.coerceIn(0f, media.lastIndex.toFloat())
                    val page = position.roundToInt()
                    if (page != previousPage) {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastTick >= 12L) { tick(); lastTick = now }
                        previousPage = page
                    }
                    galleryThumbnailOffsetToRequest(position - page, pager.currentPageOffsetFraction,
                        samePage = pager.currentPage == page, moving = moving)?.let { fraction ->
                        pager.scrollToPage(page, fraction)
                    }
                }
            }
        }
        LazyRow(state = thumbnails, flingBehavior = fling, overscrollEffect = null,
            contentPadding = PaddingValues(horizontal = (maxWidth - cell).coerceAtLeast(0.dp) / 2),
            modifier = Modifier.height(stripSize.height)) {
            items(media.size) { index ->
                val item = media[index]
                val selected = pager.currentPage == index
                val outline = RoundedCornerShape(8.dp * scale)
                Box(Modifier.width(cell).fillMaxHeight().padding(horizontal = 3.dp * scale, vertical = 2.dp * scale)
                    .then(if (selected) Modifier.border(2.dp * scale, Color.White, outline) else Modifier)
                    .semantics { this.selected = selected }
                    .reviewClickable { scrollOwner = 1; scope.launch { pager.scrollToPage(index) } }) {
                    Box(Modifier.fillMaxSize().padding(2.dp * scale).clip(RoundedCornerShape(6.dp * scale))) {
                        val isHdr = item.hdr || GalleryHdrRegistry.observeHdr(item.hdrKey)
                        val isLive = if (compact && item.video.isBlank() && resolveMotion != null) {
                            produceState(false, item.url, item.sourceVersion, resolveMotion) {
                                value = false
                                snapshotFlow { !thumbnails.isScrollInProgress && !pager.isScrollInProgress }.first { it }
                                value = resolveMotion(item) != null
                            }.value
                        } else false
                        val image = Modifier.fillMaxSize()
                        GalleryMediaImage(item.copy(url = item.preview.ifBlank { item.url }),
                            if (item.video.isNotBlank()) "第 ${index + 1} 个视频封面" else "第 ${index + 1} 张图片", image, onBitmap = { bitmap -> onThumbnailReady(index, bitmap) })
                        if (item.video.isNotBlank()) Icon(Icons.Rounded.PlayCircle, null,
                            Modifier.align(Alignment.Center).size(20.dp * scale), tint = Color.White)
                        if (item.duration.isNotBlank()) Text(item.duration,
                            Modifier.align(Alignment.BottomEnd).padding(2.dp * scale)
                                .padding(end = if (compact && isHdr) 7.dp * scale else 0.dp)
                                .background(Color.Black.copy(alpha = .7f), RoundedCornerShape(3.dp))
                                .padding(horizontal = 3.dp, vertical = 1.dp),
                            color = Color.White, fontSize = 8.sp)
                        if (!selected) Box(Modifier.matchParentSize().background(Color.White.copy(alpha = .5f)))
                        if (compact && (isHdr || isLive)) {
                            val label = when {
                                isLive && isHdr -> "第 ${index + 1} 张 HDR 实况照片"
                                isLive -> "第 ${index + 1} 张实况照片"
                                item.video.isNotBlank() -> "第 ${index + 1} 个 HDR 视频"
                                else -> "第 ${index + 1} 张 HDR 图片"
                            }
                            Box(Modifier.align(Alignment.BottomEnd).padding(3.dp * scale).size(5.dp * scale)
                                .drawBehind {
                                    val orange = Color(0xFFFF9B38)
                                    if (isHdr && isLive) {
                                        drawArc(Color.White, 90f, 180f, useCenter = true)
                                        drawArc(orange, 270f, 180f, useCenter = true)
                                    } else drawCircle(if (isHdr) Color.White else orange)
                                }
                                .border(.5.dp * scale, Color.Black.copy(alpha = .45f), CircleShape)
                                .semantics { contentDescription = label })
                        } else if (isHdr) {
                            val label = if (item.video.isNotBlank()) "第 ${index + 1} 个 HDR 视频" else "第 ${index + 1} 张 HDR 图片"
                            HdrBadge(
                                Modifier.align(if (item.video.isNotBlank()) Alignment.TopEnd else Alignment.BottomEnd).padding(3.dp * scale),
                                description = label, compact = true)
                        }
                    }
                }
            }
            }
    }
}


data class GalleryMedia(val url: String, val preview: String = "", val width: Int = 0, val height: Int = 0,
    val long: Boolean = false, val gif: Boolean = false, val hdr: Boolean = false, val description: String = "图片",
    val video: String = "", val duration: String = "", val sourceVersion: String = "")

internal val GalleryMedia.localSource: Boolean
    get() = url.startsWith("content://", ignoreCase = true) || url.startsWith("file://", ignoreCase = true)

internal val GalleryMedia.hdrKey: String get() = if (sourceVersion.isEmpty()) url else "$url|$sourceVersion"

internal val GalleryMedia.showOriginalControl: Boolean get() = video.isEmpty() && !localSource

internal fun galleryOriginalTargetAlpha(ready: Boolean, handedOff: Boolean): Float =
    if (ready && handedOff) 1f else 0f

internal fun GalleryMedia.imageRequest(context: android.content.Context, source: String = url): ImageRequest =
    ImageRequest.Builder(context).data(source).allowHardware(false).apply {
        if (localSource && sourceVersion.isNotEmpty()) setParameter("sourceVersion", sourceVersion, sourceVersion)
    }.build()

@Composable private fun GalleryMediaImage(
    media: GalleryMedia, description: String, modifier: Modifier,
    onBitmap: ((Bitmap) -> Unit)? = null,
) {
    val context = LocalContext.current
    val request = remember(context, media.url, media.sourceVersion) { media.imageRequest(context) }
    coil.compose.AsyncImage(request, description, modifier,
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        onSuccess = { state -> onBitmap?.invoke(state.result.drawable.galleryBitmap()) })
}

@Composable private fun OriginalImage(
    media: GalleryMedia,
    modifier: Modifier,
    previewBitmap: Bitmap?,
    onBitmap: (Bitmap) -> Unit,
    showImage: Boolean,
) {
    var attempt by remember(media.url, media.sourceVersion) { mutableIntStateOf(0) }
    val context = LocalContext.current
    val motionEnabled = dev.chengeeker.lucent.LocalLucentStyle.current.motion
    val request = remember(context, media.url, media.sourceVersion, attempt) { media.imageRequest(context) }
    var decoded by remember(request) { mutableStateOf<Bitmap?>(null) }
    var failure by remember(media.url, media.sourceVersion, attempt) { mutableStateOf<Throwable?>(null) }
    var handedOff by remember(media.url, media.sourceVersion) { mutableStateOf(showImage) }
    SideEffect { if (showImage && !handedOff) handedOff = true }
    val fullAlpha = androidx.compose.animation.core.animateFloatAsState(
        targetValue = galleryOriginalTargetAlpha(decoded != null, handedOff),
        animationSpec = tween(if (motionEnabled) 180 else 0, easing = galleryCurve),
        label = "progressive-image-quality",
    )
    val originalVisible by remember(fullAlpha) { derivedStateOf { fullAlpha.value >= 1f } }
    val reportBitmap by rememberUpdatedState(onBitmap)
    LaunchedEffect(decoded, originalVisible) {
        if (originalVisible) decoded?.let(reportBitmap)
    }
    // The thumbnail stays opaque until the original has visibly replaced it.
    val preview = previewBitmap?.takeUnless(Bitmap::isRecycled)
    val showingPreview = preview != null && !originalVisible
    Box(modifier, contentAlignment = Alignment.Center) {
        if (preview != null && showingPreview) {
            androidx.compose.foundation.Image(
                bitmap = preview.asImageBitmap(),
                contentDescription = media.description,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    alpha = if (showImage) 1f else 0f
                },
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
            )
        }
        key(media.url, media.sourceVersion, attempt) {
            coil.compose.SubcomposeAsyncImage(
                request, media.description,
                Modifier.fillMaxSize().graphicsLayer {
                    alpha = if (showImage) fullAlpha.value else 0f
                }.drawBehind {
                    // Blend away any margins left by a differently cropped system thumbnail.
                    if (preview != null && showingPreview) {
                        val plane = galleryImagePlane(Rect(Offset.Zero, size),
                            Size(preview.width.toFloat(), preview.height.toFloat()), crop = false)
                        drawRect(Color.Black, topLeft = plane.topLeft, size = plane.size)
                    }
                },
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                onSuccess = { state ->
                    failure = null
                    val bitmap = state.result.drawable.galleryBitmap()
                    if (bitmapHasHdrGainmap(bitmap)) GalleryHdrRegistry.recordHdr(media.hdrKey)
                    decoded = bitmap
                },
                onError = { state -> decoded = null; failure = state.result.throwable },
                success = { state ->
                    val bitmap = (state.result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    if (bitmap == null) SubcomposeAsyncImageContent()
                    else AndroidView(
                        factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
                        modifier = Modifier.fillMaxSize(),
                        update = { it.setImageBitmap(bitmap); it.contentDescription = media.description },
                        onRelease = { it.setImageDrawable(null) },
                    )
                },
                loading = {},
                error = {},
            )
        }
        // The spinner is a fallback only when there was no grid bitmap to show.
        if (showImage && decoded == null && preview == null && failure == null) {
            CircularProgressIndicator(Modifier.size(24.dp), color = Color.White)
        }
        if (showImage && failure != null) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = if (preview != null) Alignment.BottomCenter else Alignment.Center) {
                TextButton(
                    onClick = hapticClick { attempt++ },
                    modifier = Modifier.background(Color.Black.copy(alpha = .7f), RoundedCornerShape(12.dp)),
                ) {
                    Text(galleryLoadError(failure!!, media.localSource) + "\n点击重试", color = Color.White,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}
internal fun galleryLoadError(error: Throwable, localSource: Boolean = false): String = when {
    localSource -> when (error) {
        is SecurityException -> "无法访问此图片，请检查媒体权限"
        is java.io.FileNotFoundException -> "图片已移动、删除或所在存储设备不可用"
        else -> "无法读取此图片，请检查文件或图片格式"
    }
    else -> when (error) {
        is coil.network.HttpException -> when (val code = error.response.code) {
            401, 403 -> "服务器拒绝访问（HTTP $code），请检查账号权限"
            404 -> "图片不存在或已移动（HTTP 404）"
            in 300..399 -> "图片地址跳转未成功（HTTP $code）"
            else -> "服务器返回错误（HTTP $code）"
        }
        is javax.net.ssl.SSLException -> "安全连接失败，请检查服务器证书"
        is java.net.UnknownHostException -> "无法找到服务器，请检查网络和地址"
        is java.net.SocketTimeoutException -> "连接超时，请检查网络后重试"
        is java.io.IOException -> "图片传输失败，请检查网络后重试"
        else -> "图片无法解码或加载，请检查格式及文件"
    }
}

@Composable
fun HdrBadge(modifier: Modifier = Modifier, description: String = "HDR 图片", compact: Boolean = false) {
    Text("HDR", modifier.semantics { contentDescription = description }
        .background(Color.Black.copy(alpha = .4f), RoundedCornerShape(4.dp))
        .padding(horizontal = if (compact) 3.dp else 6.dp, vertical = if (compact) 1.dp else 2.dp),
        color = Color.White, fontSize = if (compact) 8.sp else 10.sp, lineHeight = if (compact) 9.sp else 12.sp,
        fontWeight = FontWeight.Normal)
}

internal fun android.graphics.drawable.Drawable.galleryBitmap(): Bitmap {
    if (this is android.graphics.drawable.BitmapDrawable) return bitmap
    val width = intrinsicWidth.coerceAtLeast(1)
    val height = intrinsicHeight.coerceAtLeast(1)
    val scale = minOf(1f, 1024f / maxOf(width, height))
    return toBitmap((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
}
