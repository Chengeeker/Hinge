package dev.chengeeker.lucent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

object LucentTokens {
    val cardRadius = 24.dp
    val controlTarget = 48.dp
    val galleryCircle = 44.dp
    val thumbnailStrip = 64.dp
    val headerHeight = 56.dp
}

@Immutable
data class LucentStyle(
    val glass: Boolean = false,
    val translucent: Boolean = false,
    val motion: Boolean = true,
    val haptics: Boolean = true,
)

val LocalLucentStyle = staticCompositionLocalOf { LucentStyle() }

data class VideoSource(val label: String, val url: String)

@Composable
fun LucentVideo(
    sources: List<VideoSource>,
    modifier: Modifier = Modifier,
    autoplay: Boolean = false,
    title: String = "",
    controlsOverlay: Boolean = false,
    onBack: (() -> Unit)? = null,
    onControlsChanged: ((Boolean) -> Unit)? = null,
    onFullscreenChanged: ((Boolean) -> Unit)? = null,
    onControlsHeightChanged: ((Int) -> Unit)? = null,
    onTap: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
) = Unit

@Composable
fun LivePhotoLayer(
    url: String,
    playing: Boolean,
    onError: () -> Unit = {},
    onStopped: () -> Unit = {},
    modifier: Modifier = Modifier,
) = Unit
