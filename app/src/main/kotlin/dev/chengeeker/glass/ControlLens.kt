package dev.chengeeker.glass

import android.os.Build
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop as drawLensBackdrop
import com.kyant.backdrop.effects.blur
import kotlin.math.ceil

/** Only the recorded background passes through the lens. Icons and text stay sharp. */
@Composable
fun Modifier.controlLens(
    glass: LucentGlass,
    source: Backdrop,
    tint: Color,
    shape: Shape = CircleShape,
): Modifier {
    val edge = if (Build.VERSION.SDK_INT < 33) Modifier.border(
        1.dp, Color.White.copy(alpha = glass.highlight * .0025f), shape,
    ) else Modifier
    if (Build.VERSION.SDK_INT >= 31) return then(edge).drawLensBackdrop(
        backdrop = source, shape = { shape }, highlight = null, shadow = null,
        effects = {
            if (Build.VERSION.SDK_INT >= 33) customOptics(glass)
            else if (glass.blur > 0f) blur(glass.blur.dp.toPx())
        },
        onDrawSurface = { drawRect(tint) },
    )
    // Reduce just the control's crop on older devices, without reading back the whole page.
    val sample = rememberGraphicsLayer()
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    return then(edge).clip(shape).onGloballyPositioned { coordinates = it }.drawWithContent {
        if (size.width > 0f && size.height > 0f) {
            if (glass.blur == 0f) {
                with(source) { drawBackdrop(this@drawWithContent, coordinates, null) }
            } else {
                val factor = 1f + glass.blur.dp.toPx()
                val crop = IntSize(ceil(size.width / factor).toInt(), ceil(size.height / factor).toInt())
                sample.compositingStrategy = CompositingStrategy.Offscreen
                sample.record(size = crop) {
                    scale(1f / factor, 1f / factor, Offset.Zero) {
                        with(source) { drawBackdrop(this@scale, coordinates, null) }
                    }
                }
                scale(factor, factor, Offset.Zero) { drawLayer(sample) }
            }
            drawRect(tint)
        }
        drawContent()
    }
}
