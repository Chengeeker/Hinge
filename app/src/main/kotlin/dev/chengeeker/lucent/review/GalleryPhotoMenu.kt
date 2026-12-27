package dev.chengeeker.lucent.review

import dev.chengeeker.glass.currentGlass
import dev.chengeeker.glass.customOptics
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import dev.chengeeker.lucent.LocalLucentStyle
import dev.chengeeker.lucent.LucentTokens

data class GalleryPhotoMenuItem(
    val label: String,
    val enabled: Boolean = true,
    val leadingIcon: (@Composable () -> Unit)? = null,
    val trailingIcon: (@Composable () -> Unit)? = null,
    val action: () -> Unit,
)

internal fun galleryMenuGlassOpacity(translucent: Boolean): Float = if (translucent) .56f else .76f

internal fun glassBaseColor(surface: Color): Color = if (surface.luminance() < .5f) Color.Black else Color.White

@Composable
internal fun galleryGlassForeground(): Color {
    val colors = MaterialTheme.colorScheme
    if (!LocalLucentStyle.current.glass || LocalBackdrop.current == null) return colors.onSurface
    return if (glassBaseColor(colors.surface) == Color.Black) Color.White else Color.Black
}

internal fun galleryPhotoMenuWidth(screenWidth: Dp): Dp = (screenWidth * .46f).coerceIn(164.dp, 196.dp)

@Composable
fun BoxScope.GalleryPhotoMenu(
    state: MutableTransitionState<Boolean>,
    items: List<GalleryPhotoMenuItem>,
    topInsets: WindowInsets,
    bottomInsets: WindowInsets,
    onDismiss: () -> Unit,
    onSelect: (() -> Unit) -> Unit,
    paneLabel: String = "照片操作",
    heading: String? = null,
    anchorEndOffset: Dp = 0.dp,
    anchorTopOffset: Dp = 64.dp,
    surfaceModifier: Modifier = Modifier,
) {
    val style = LocalLucentStyle.current
    val close by rememberUpdatedState(onDismiss)
    if (!state.isIdle || state.currentState) {
        Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { close() } })
    }

    val end = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else 0f
    val anchor = TransformOrigin(end, 0f)
    val lift = with(LocalDensity.current) { 22.dp.roundToPx() }
    val width = galleryPhotoMenuWidth(LocalConfiguration.current.screenWidthDp.dp)
    AnimatedVisibility(
        visibleState = state,
        modifier = Modifier.align(Alignment.TopEnd)
            .windowInsetsPadding(topInsets.union(bottomInsets))
            .padding(start = 16.dp, end = 16.dp, top = anchorTopOffset, bottom = 8.dp)
            .padding(end = anchorEndOffset)
            .width(width),
        enter = if (style.motion) {
            scaleIn(tween(145, easing = LinearOutSlowInEasing), initialScale = .62f, transformOrigin = anchor) +
                slideInVertically(tween(145, easing = LinearOutSlowInEasing)) { -lift } +
                fadeIn(tween(95))
        } else EnterTransition.None,
        exit = if (style.motion) {
            scaleOut(tween(105, easing = FastOutLinearInEasing), targetScale = .62f, transformOrigin = anchor) +
                slideOutVertically(tween(105, easing = FastOutLinearInEasing)) { -lift } +
                fadeOut(tween(105))
        } else ExitTransition.None,
        label = "gallery-photo-menu",
    ) {
        val shape = RoundedCornerShape(LucentTokens.cardRadius)
        val focus = remember { FocusRequester() }
        val colorsScheme = MaterialTheme.colorScheme
        val foreground = galleryGlassForeground()
        val colors = MenuDefaults.itemColors(textColor = foreground, leadingIconColor = foreground,
            trailingIconColor = foreground, disabledTextColor = foreground.copy(alpha = .38f))
        val tap = reviewPulse()
        Column(
            surfaceModifier.fillMaxWidth()
                .galleryGlassSurface(shape, colorsScheme.surfaceContainerHigh, galleryMenuGlassOpacity(style.translucent || currentGlass() != null))
                .clip(shape)
                .pointerInput(Unit) { detectTapGestures { } }
                .then(if (state.targetState) Modifier.semantics { paneTitle = paneLabel } else Modifier.clearAndSetSemantics { })
                .focusRequester(focus)
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
        ) {
            if (heading != null) Text(heading, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = foreground, style = MaterialTheme.typography.labelMedium)
            items.forEach { item ->
                DropdownMenuItem(
                    text = { Text(item.label) },
                    leadingIcon = item.leadingIcon,
                    trailingIcon = item.trailingIcon,
                    onClick = {
                        if (state.targetState) {
                            tap()
                            onSelect(item.action)
                        }
                    },
                    enabled = item.enabled,
                    colors = colors,
                    contentPadding = PaddingValues(start = 20.dp, end = 16.dp),
                )
            }
        }
        LaunchedEffect(state.targetState) {
            if (state.targetState) focus.requestFocus()
        }
    }
}

@Composable
fun Modifier.galleryGlassSurface(shape: RoundedCornerShape, solid: Color, tintAlpha: Float): Modifier {
    val style = LocalLucentStyle.current
    if (!style.glass) return background(solid, shape)

    val backdrop = LocalBackdrop.current
    if (backdrop == null) return background(solid, shape)
    val colors = MaterialTheme.colorScheme
    val tint = glassBaseColor(colors.surface).copy(alpha = tintAlpha)
    val custom = currentGlass()
    if (Build.VERSION.SDK_INT < 33) return clip(shape).frostedBackdrop(
        color = tint, panel = true, blur = custom?.blur?.dp ?: if (style.translucent) 6.dp else 2.dp,
        panelAlpha = tint.alpha, showBorder = false,
    )
    val sceneColor = backdrop.scene.background(colors.background)
    val source = remember(backdrop, sceneColor) { NavigationBackdrop(backdrop.layer, { backdrop.origin }, sceneColor) }
    return drawBackdrop(
        backdrop = source,
        shape = { shape },
        effects = {
            if (custom != null) return@drawBackdrop customOptics(custom)
            blur((if (style.translucent) 6.dp else 2.dp).toPx())
            lens(24.dp.toPx(), 24.dp.toPx())
        },
        highlight = if (custom != null) null else ({ Highlight.Default.copy(alpha = .35f) }),
        shadow = null,
        onDrawSurface = { drawRect(tint) },
    )
}
