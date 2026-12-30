package com.hinge.office

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal fun ColorScheme.settingsCardColor(pageColor: Color = background): Color {
    val page = pageColor.luminance() + .05f
    val card = surfaceContainerHigh.luminance() + .05f
    // Some wallpaper palettes leave the high container too close to the actual page color.
    return if (maxOf(page, card) >= minOf(page, card) * 1.12f) surfaceContainerHigh
    else onSurface.copy(alpha = .10f).compositeOver(pageColor)
}

internal val SettingsSegmentGap = 2.dp
internal val SettingsSegmentInnerRadius = 4.dp

internal fun segmentedItemShape(
    index: Int,
    count: Int,
    outerRadius: Dp,
    innerRadius: Dp = SettingsSegmentInnerRadius,
): RoundedCornerShape {
    val top = if (index == 0) outerRadius else innerRadius
    val bottom = if (index == count - 1) outerRadius else innerRadius
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

private class SegmentBounds {
    val items = ArrayList<Pair<Int, Int>>()
}

@Composable
internal fun SegmentedSettingsSurface(
    color: Color,
    outerRadius: Dp = 24.dp,
    modifier: Modifier = Modifier,
    gap: Dp = SettingsSegmentGap,
    innerRadius: Dp = SettingsSegmentInnerRadius,
    content: @Composable () -> Unit,
) {
    val contentColor = contentColorFor(color)
    val bounds = remember { SegmentBounds() }
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Layout(
            content = content,
            modifier = modifier
                .fillMaxWidth()
                .drawBehind {
                    val count = bounds.items.size
                    if (count == 0) return@drawBehind
                    bounds.items.forEachIndexed { index, (top, height) ->
                        if (height <= 0) return@forEachIndexed
                        val shape = segmentedItemShape(index, count, outerRadius, innerRadius)
                        val outline = shape.createOutline(
                            size = Size(size.width, height.toFloat()),
                            layoutDirection = layoutDirection,
                            density = this,
                        )
                        translate(top = top.toFloat()) {
                            drawOutline(outline = outline, color = color)
                        }
                    }
                },
        ) { measurables, constraints ->
            val gapPx = gap.roundToPx()
            val childConstraints = if (constraints.hasBoundedWidth) {
                constraints.copy(minWidth = constraints.maxWidth, minHeight = 0)
            } else {
                constraints.copy(minWidth = 0, minHeight = 0)
            }
            val placeables = measurables.map { it.measure(childConstraints) }
            val visible = placeables.filter { it.height > 0 }
            val layoutWidth = if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                visible.maxOfOrNull { it.width } ?: 0
            }
            var y = 0
            bounds.items.clear()
            visible.forEachIndexed { index, placeable ->
                if (index > 0) y += gapPx
                bounds.items.add(y to placeable.height)
                y += placeable.height
            }
            val totalHeight = y.coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(layoutWidth, totalHeight) {
                val count = visible.size
                visible.forEachIndexed { index, placeable ->
                    val top = bounds.items[index].first
                    val itemShape = segmentedItemShape(index, count, outerRadius, innerRadius)
                    placeable.placeWithLayer(0, top) {
                        shape = itemShape
                        clip = true
                    }
                }
            }
        }
    }
}
