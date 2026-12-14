package com.hinge.office

import dev.chengeeker.glass.currentGlass
import dev.chengeeker.glass.customOptics
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop as KyantBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

// A preset list may be inside a remote-control sheet. Sample only that list, never
// the remote desktop or an obscured root tab. Keep the source until the popup leaves.
internal class ListMenuHost(val translucent: Boolean?) {
    var layer by mutableStateOf<GraphicsLayer?>(null)
    var coordinates by mutableStateOf<LayoutCoordinates?>(null)

    val capture: Modifier
        get() {
            val source = layer ?: return Modifier
            return Modifier.onGloballyPositioned { if (layer === source) coordinates = it }.drawWithContent {
                if (source.isReleased) {
                    drawContent()
                } else {
                    source.record { this@drawWithContent.drawContent() }
                    drawLayer(source)
                }
            }
        }
}

@Composable
internal fun rememberListMenuHost(settings: Map<String, Any?>): ListMenuHost {
    val style = if (settings["useLiquidGlass"] == true) settings["translucentNavigationGlass"] == true else null
    return remember(style) { ListMenuHost(style) }
}

// A dropdown has its own window origin, so align both ends in screen coordinates.
private class ListMenuSource(
    val layer: GraphicsLayer,
    val background: Color,
    val host: () -> LayoutCoordinates?,
) : KyantBackdrop {
    override val isCoordinatesDependent = true

    fun offset(menu: LayoutCoordinates?): Offset {
        val page = host()?.takeIf { it.isAttached }?.positionOnScreen() ?: return Offset.Unspecified
        val window = menu?.takeIf { it.isAttached }?.positionOnScreen() ?: return Offset.Unspecified
        return if (page.isSpecified && window.isSpecified) page - window else Offset.Unspecified
    }

    fun DrawScope.paint(menu: LayoutCoordinates?) {
        drawRect(background)
        val delta = offset(menu)
        if (delta.isSpecified && !layer.isReleased) translate(delta.x, delta.y) { drawLayer(layer) }
    }

    override fun DrawScope.drawBackdrop(
        density: Density, coordinates: LayoutCoordinates?, layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) = paint(coordinates)
}

@Composable
private fun listMenuGlass(host: ListMenuHost, shape: Shape, translucent: Boolean): Modifier {
    val layer = rememberGraphicsLayer()
    DisposableEffect(host, layer) {
        host.layer = layer
        onDispose {
            if (host.layer === layer) {
                host.layer = null
                host.coordinates = null
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    val source = remember(host, layer, colors.background) {
        ListMenuSource(layer, colors.background) { host.coordinates }
    }
    val custom = currentGlass()
    val tint = (if (colors.surface.luminance() < .5f) Color.Black else Color.White)
        .copy(alpha = if (custom != null || translucent) .56f else .76f)
    val radius = custom?.blur?.dp ?: if (translucent) 6.dp else 2.dp
    if (Build.VERSION.SDK_INT < 33) return Modifier.clip(shape).composed {
        legacyListMenu(source, tint, radius)
    }
    return Modifier.drawBackdrop(
        backdrop = source, shape = { shape },
        effects = {
            if (custom != null) return@drawBackdrop customOptics(custom)
            blur(radius.toPx())
            lens(24.dp.toPx(), 24.dp.toPx())
        },
        highlight = if (custom != null) null else ({ Highlight.Default.copy(alpha = .35f) }),
        shadow = null,
        onDrawSurface = { drawRect(tint) },
    )
}

@Composable
private fun legacyListMenu(source: ListMenuSource, tint: Color, radius: Dp): Modifier {
    val sample = rememberGraphicsLayer()
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var position by remember { mutableStateOf(Offset.Unspecified) }
    val location = Modifier.onGloballyPositioned {
        coordinates = it
        position = source.offset(it)
    }
    if (radius == 0.dp) return location.drawWithContent {
        with(source) { paint(coordinates) }
        drawRect(tint)
        drawContent()
    }
    if (Build.VERSION.SDK_INT >= 31) return location.drawWithContent {
        if (position.isSpecified) {
            sample.renderEffect = BlurEffect(radius.toPx(), radius.toPx(), TileMode.Clamp)
            sample.record { with(source) { paint(coordinates) } }
            drawLayer(sample)
        } else drawRect(source.background)
        drawRect(tint)
        drawContent()
    }
    // Read back only a quarter-resolution crop, only while an older device has a menu open.
    val requests = remember(source, radius) { Channel<Int>(Channel.CONFLATED) }
    var image by remember(source, radius) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(requests) {
        for (blurRadius in requests) {
            val snapshot = try {
                sample.toImageBitmap()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                continue
            }
            image = withContext(Dispatchers.Default) {
                val bitmap = snapshot.asAndroidBitmap().copy(android.graphics.Bitmap.Config.ARGB_8888, true)
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                blurMenuPixels(pixels, bitmap.width, bitmap.height, blurRadius)
                bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                bitmap.asImageBitmap()
            }
        }
    }
    val captured = remember(requests) { MenuCrop() }
    return location.drawWithContent {
        val small = IntSize((size.width / 4).toInt().coerceAtLeast(1), (size.height / 4).toInt().coerceAtLeast(1))
        if (position.isSpecified && (captured.offset != position || captured.size != small)) {
            captured.size = small
            captured.offset = position
            sample.record(size = small) {
                scale(.25f, .25f, Offset.Zero) { with(source) { paint(coordinates) } }
            }
            requests.trySend((radius.toPx() / 4).toInt().coerceAtLeast(1))
        }
        drawRect(source.background)
        if (position.isSpecified) image?.let { drawImage(it, dstSize = IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.Medium) }
        drawRect(tint)
        drawContent()
    }
}

private class MenuCrop {
    var offset = Offset.Unspecified
    var size = IntSize.Zero
}

private fun blurMenuPixels(pixels: IntArray, width: Int, height: Int, radius: Int) {
    require(width > 0 && height > 0 && pixels.size == width * height)
    val r = radius.coerceIn(1, 64)
    val temporary = IntArray(pixels.size)
    // Three sliding box passes approximate the same Gaussian without a full-screen CPU bitmap.
    repeat(3) {
        for (vertical in listOf(false, true)) {
            val source = if (vertical) temporary else pixels
            val target = if (vertical) pixels else temporary
            val lines = if (vertical) width else height
            val length = if (vertical) height else width
            fun index(line: Int, offset: Int) = if (vertical) offset.coerceIn(0, height - 1) * width + line else line * width + offset.coerceIn(0, width - 1)
            for (line in 0 until lines) {
                var a = 0; var red = 0; var green = 0; var blue = 0
                for (n in -r..r) { val c = source[index(line, n)]; a += c ushr 24; red += c shr 16 and 255; green += c shr 8 and 255; blue += c and 255 }
                val count = r * 2 + 1
                for (n in 0 until length) {
                    target[index(line, n)] = (a / count shl 24) or (red / count shl 16) or (green / count shl 8) or (blue / count)
                    val remove = source[index(line, n - r)]; val add = source[index(line, n + r + 1)]
                    a += (add ushr 24) - (remove ushr 24); red += (add shr 16 and 255) - (remove shr 16 and 255)
                    green += (add shr 8 and 255) - (remove shr 8 and 255); blue += (add and 255) - (remove and 255)
                }
            }
        }
    }
}

@Composable
internal fun ListMenu(
    host: ListMenuHost,
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val style = host.translucent
    val feedback = Modifier.hingeWindowTapFeedback()
    if (style == null) {
        DropdownMenu(expanded, onDismissRequest, modifier = feedback, content = content)
        return
    }
    val shape = RoundedCornerShape(12.dp)
    // Only a mounted popup materializes its modifier, including during its exit transition.
    val glass = feedback.composed { listMenuGlass(host, shape, style) }
    DropdownMenu(
        expanded, onDismissRequest, modifier = glass, shape = shape,
        containerColor = Color.Transparent, shadowElevation = 0.dp, content = content,
    )
}
