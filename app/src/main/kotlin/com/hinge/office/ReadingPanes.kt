package com.hinge.office

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker

internal data class ReadingPanes(val listWidth: Dp, val detailStart: Dp)

internal fun readingPanes(width: Dp, height: Dp, hinge: Pair<Dp, Dp>? = null): ReadingPanes? {
    if (width < 840.dp || height < 480.dp || width <= height) return null
    val middle = (width * .41f).coerceIn(320.dp, 560.dp)
    val left = (hinge?.first ?: middle) - 8.dp
    val right = (hinge?.second ?: middle) + 8.dp
    if (left < 300.dp || width - right < 400.dp) return null
    return ReadingPanes(left, right)
}

@Composable
internal fun BoxWithConstraintsScope.currentReadingPanes(): ReadingPanes? {
    val activity = LocalActivity.current
    val density = LocalDensity.current
    val eligible = readingPanes(maxWidth, maxHeight) ?: return null
    if (activity == null) return eligible
    val feature by produceState<FoldingFeature?>(null, activity) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).collect { info ->
            value = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull {
                it.isSeparating || it.occlusionType == FoldingFeature.OcclusionType.FULL
            }
        }
    }
    val fold = feature ?: return eligible
    if (fold.orientation != FoldingFeature.Orientation.VERTICAL) return null
    val hinge = with(density) { fold.bounds.left.toDp() to fold.bounds.right.toDp() }
    return readingPanes(maxWidth, maxHeight, hinge)
}

internal val LocalSelectedPane = compositionLocalOf<String?> { null }

internal fun supportsDetailPane(page: String) = page !in setOf(
    "电脑桌面", "游戏模式", "触控板", "按键预设", "投屏与远控",
)
