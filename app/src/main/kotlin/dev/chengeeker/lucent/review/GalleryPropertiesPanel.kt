package dev.chengeeker.lucent.review

import dev.chengeeker.glass.currentGlass
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.chengeeker.lucent.LocalLucentStyle
import dev.chengeeker.lucent.LucentTokens

@Composable
fun BoxScope.GalleryPropertiesPanel(
    state: MutableTransitionState<Boolean>,
    title: String,
    bottomInsets: WindowInsets,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (state.isIdle && !state.targetState) return
    val style = LocalLucentStyle.current
    val dismiss by rememberUpdatedState(onDismiss)
    AnimatedVisibility(
        visibleState = state,
        modifier = Modifier.matchParentSize(),
        enter = EnterTransition.None,
        exit = ExitTransition.None,
        label = "gallery-properties",
    ) {
        val shape = RoundedCornerShape(LucentTokens.cardRadius)
        val foreground = galleryGlassForeground()
        val focus = remember { FocusRequester() }
        val heightLimit = LocalConfiguration.current.screenHeightDp.dp * .68f
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { dismiss() } }
                .then(if (style.motion) Modifier.animateEnterExit(fadeIn(tween(145)), fadeOut(tween(105))) else Modifier)
                .background(Color.Black.copy(alpha = .28f)))
            Column(
                Modifier.align(Alignment.BottomCenter).windowInsetsPadding(bottomInsets)
                    .padding(12.dp).widthIn(max = 560.dp).fillMaxWidth().heightIn(max = heightLimit)
                    .then(if (style.motion) Modifier.animateEnterExit(
                        slideInVertically(tween(200)) { it }, slideOutVertically(tween(160)) { it }) else Modifier)
                    .galleryGlassSurface(shape, MaterialTheme.colorScheme.surfaceContainerHigh,
                        if (style.translucent || (style.glass && currentGlass() != null)) .76f else .92f)
                    .clip(shape).pointerInput(Unit) { detectTapGestures { } }
                    .then(if (state.targetState) Modifier.semantics { paneTitle = title } else Modifier.clearAndSetSemantics { })
                    .focusRequester(focus)
                    .focusProperties { onExit = { cancelFocusChange() } }
                    .focusGroup()
                    .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp),
            ) {
                CompositionLocalProvider(LocalContentColor provides foreground) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(12.dp))
                    Box(Modifier.weight(1f, fill = false)) { content() }
                    TextButton(onClick = hapticClick(onDismiss), modifier = Modifier.align(Alignment.End)) {
                        Text("关闭", color = foreground)
                    }
                }
            }
        }
        LaunchedEffect(state.targetState) {
            if (state.targetState) focus.requestFocus()
        }
    }
}
