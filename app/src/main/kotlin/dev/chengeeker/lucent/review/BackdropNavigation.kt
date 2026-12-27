// Adapted from Review, Copyright 2026 Chengeeker, MIT.
package dev.chengeeker.lucent.review

import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop as KyantBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.effect
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import kotlin.math.roundToInt
import dev.chengeeker.glass.currentGlass
import dev.chengeeker.glass.customOptics

// Reuse the page's existing GPU recording; never capture the navigation into its own source.
internal fun navigationMaterialJelly(velocity: Float, pressure: Float): FloatArray {
    val distortion = if (velocity.isFinite()) (kotlin.math.abs(velocity) / 10).coerceIn(0f, 1f) * .56f * pressure else 0f
    return floatArrayOf(1 - distortion * .5f, 1 + distortion * .3f)
}

internal class NavigationBackdrop(
    val source: GraphicsLayer,
    val origin: () -> Offset,
    val color: Color,
) : KyantBackdrop {
    override val isCoordinatesDependent = true

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        val origin = coordinates?.takeIf { it.isAttached }?.positionInRoot() ?: return
        drawRect(color)
        translate(this@NavigationBackdrop.origin().x - origin.x, this@NavigationBackdrop.origin().y - origin.y) {
            drawLayer(source)
        }
    }
}

@RequiresApi(33)
@Composable
internal fun Modifier.glassHeaderBackdrop(background: Color, translucent: Boolean): Modifier {
    val backdrop = LocalBackdrop.current ?: return this.background(background)
    val custom = currentGlass()
    val base = if (background.luminance() < .5f) background else Color.White
    val tint = base.copy(alpha = if (custom != null || translucent) .70f else .92f)
    val blurRadius = if (translucent) 6.dp else 2.dp
    val source = remember(backdrop, background) {
        NavigationBackdrop(backdrop.layer, { backdrop.origin }, background)
    }
    return drawBackdrop(
        backdrop = source,
        shape = { RoundedCornerShape(0.dp) },
        effects = {
            if (custom != null) return@drawBackdrop customOptics(custom, header = true)
            blur(blurRadius.toPx())
            val edge = minOf(24.dp.toPx(), size.height / 2f)
            if (edge > 0f) {
                val shader = obtainRuntimeShader("ReadingHeaderRefraction", HEADER_REFRACTION_SHADER)
                shader.setFloatUniform("height", size.height)
                shader.setFloatUniform("inset", padding)
                shader.setFloatUniform("edge", edge)
                effect(android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content"))
            }
        },
        highlight = null,
        shadow = null,
        onDrawSurface = { drawRect(tint) },
    )
}

// The screen sides are clipped, so only the horizontal glass edges refract.
internal const val HEADER_REFRACTION_SHADER = """
    uniform shader content;
    uniform float height;
    uniform float inset;
    uniform float edge;

    half4 main(float2 coord) {
        float top = coord.y - inset;
        float bottom = height - top;
        float t = clamp(1.0 - min(top, bottom) / edge, 0.0, 1.0);
        float shift = (1.0 - sqrt(1.0 - t * t)) * edge;
        float2 sampleAt = coord + float2(0.0, top < bottom ? shift : -shift);
        return content.eval(sampleAt);
    }
"""

@RequiresApi(33)
@Composable
internal fun BackdropNavigation(
    backdrop: GraphicsLayer,
    sourceOrigin: () -> Offset,
    labels: GraphicsLayer,
    activeLabels: GraphicsLayer,
    translucent: Boolean,
    position: Float,
    pressed: Float,
    dark: Boolean,
    sceneColor: Color,
    modifier: Modifier,
    count: Int,
    showSelection: Boolean = true,
) {
    val origin by rememberUpdatedState(sourceOrigin)
    val source = remember(backdrop, sceneColor) { NavigationBackdrop(backdrop, { origin() }, sceneColor) }
    val panel = rememberLayerBackdrop()
    val surface = rememberLayerBackdrop()
    val panelSource = rememberCombinedBackdrop(source, panel)
    val waterSource = rememberCombinedBackdrop(source, surface)
    val density = LocalDensity.current
    val currentPosition by rememberUpdatedState(position)
    var velocity by remember { mutableFloatStateOf(0f) }
    val water = pressed > .001f
    LaunchedEffect(water) {
        velocity = 0f
        if (water) {
            var previousTime = withFrameNanos { it }
            var previousPosition = currentPosition
            while (true) {
                val time = withFrameNanos { it }
                velocity = (currentPosition - previousPosition) * 1_000_000_000f / (time - previousTime)
                previousTime = time
                previousPosition = currentPosition
            }
        }
    }
    val navigationRim = remember { Brush.verticalGradient(listOf(Color.White.copy(alpha = .45f), Color.White.copy(alpha = .12f))) }
    val custom = currentGlass()
    val clear = translucent || custom != null
    val tint = (if (dark) Color.Black else if (clear) Color(0xFFF5F5F5) else Color.White)
        .copy(alpha = if (!clear) .75f else if (dark) .4f else .42f)
    BoxWithConstraints(modifier) {
        val barWidth = maxWidth - 40.dp
        val barHeight = maxHeight - 30.dp
        val slot = (maxWidth - 48.dp) / count
        val jelly = navigationMaterialJelly(velocity, pressed)
        val width = (slot * (1 + .06f * pressed) + 24.dp * pressed) * jelly[0]
        val height = ((barHeight - 8.dp) * (1 + .06f * pressed) + 16.dp * pressed) * jelly[1]
        val left = 24.dp + slot * (position + .5f) - width / 2
        val top = (maxHeight - height) / 2
        val pill = with(density) { Rect(left.toPx(), top.toPx(), (left + width).toPx(), (top + height).toPx()) }
        val mask = remember(pill) {
            Path().apply { addRoundRect(RoundRect(pill, CornerRadius(pill.height / 2))) }
        }
        Box(Modifier.fillMaxSize().then(if (water && showSelection) Modifier.layerBackdrop(surface) else Modifier)) {
            Box(
                Modifier.offset(20.dp, 15.dp).size(barWidth, barHeight)
                    .drawBackdrop(
                        backdrop = source,
                        shape = { RoundedCornerShape(50) },
                        effects = {
                            if (custom != null) return@drawBackdrop customOptics(custom)
                            blur((if (translucent && !dark) 6f else 2f).dp.toPx())
                            lens(24.dp.toPx(), 24.dp.toPx())
                        },
                        highlight = if (custom != null) null else ({ Highlight.Default.copy(alpha = if (dark) .35f else .65f) }),
                        shadow = null,
                        exportedBackdrop = panel,
                        onDrawSurface = { drawRect(tint) },
                    )
                    .then(if (dark && custom == null) Modifier.border(.75.dp, navigationRim, RoundedCornerShape(50)) else Modifier)
            )
            if (showSelection) Box(
                Modifier.offset { IntOffset(with(density) { left.toPx().roundToInt() }, with(density) { top.toPx().roundToInt() }) }
                    .size(width, height)
                    .graphicsLayer { alpha = 1f - pressed }
                    .drawPlainBackdrop(
                        backdrop = panelSource,
                        shape = { RoundedCornerShape(50) },
                        effects = { if (custom == null) blur(6.dp.toPx()) },
                        onDrawSurface = {
                            drawRect((if (dark) Color.White else Color.Black).copy(
                                alpha = if (clear && !dark) .08f else 38f / 255,
                            ))
                        },
                    )
            )
            Box(Modifier.fillMaxSize().drawWithContent {
                if (showSelection) {
                    clipPath(mask, ClipOp.Difference) { drawLayer(labels) }
                    clipPath(mask) { drawLayer(activeLabels) }
                } else drawLayer(labels)
            })
        }
        if (water && showSelection) {
            Box(
                Modifier.offset { IntOffset(with(density) { left.toPx().roundToInt() }, with(density) { top.toPx().roundToInt() }) }
                    .size(width, height)
                    .graphicsLayer { alpha = pressed }
                    .drawBackdrop(
                        backdrop = waterSource,
                        shape = { RoundedCornerShape(50) },
                        effects = {
                            if (custom != null) return@drawBackdrop customOptics(custom, water = pressed)
                            lens(10.dp.toPx() * pressed, 14.dp.toPx() * pressed, chromaticAberration = true)
                        },
                        highlight = if (custom != null) null else ({ Highlight.Default.copy(alpha = pressed) }),
                        shadow = null,
                    )
            )
        }
    }
}
