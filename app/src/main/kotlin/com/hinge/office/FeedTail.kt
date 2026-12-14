package com.hinge.office

import android.os.Build
import android.os.Trace
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import kotlin.math.abs
import kotlin.math.roundToInt

// Only split a pixel that has already moved. The next callback releases the
// remainder in the same direction. There is no independent animation clock.
internal fun tailTranslation(step: Int, consumed: Float, available: Float): Float {
    if (available != 0f || abs(step) != 1 || step * consumed <= 0f || abs(consumed) >= 1f) return 0f
    return -step * minOf(0.5f, 1f - abs(consumed))
}

/** Attach directly to a normal, non-reversed vertical feed, inside parent scroll handlers. */
@Composable
internal fun Modifier.smoothFeedTail(state: LazyListState): Modifier {
    val observer = remember(state) { FeedTailObserver(state) }
    return nestedScroll(observer).graphicsLayer {
        val shift = observer.shift
        translationY = if (shift != 0f && state.isScrollInProgress) shift else 0f
        if (Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()) {
            Trace.setCounter("FeedLayerMilliPx", (translationY * 1000f).roundToInt().toLong())
        }
    }
}

private class FeedTailObserver(private val state: LazyListState) : NestedScrollConnection {
    var shift by mutableFloatStateOf(0f)
        private set
    private var flinging = false
    private var index = -1
    private var offset = 0
    private var request = 0f
    private var tracing = false

    override suspend fun onPreFling(available: Velocity): Velocity {
        shift = 0f
        flinging = available.y != 0f
        tracing = Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()
        return Velocity.Zero
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput) reset()
        if (flinging && source == NestedScrollSource.SideEffect) {
            request = available.y
            index = state.firstVisibleItemIndex
            offset = state.firstVisibleItemScrollOffset
        }
        return Offset.Zero
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (flinging && source == NestedScrollSource.SideEffect && index >= 0) {
            val sameRow = index == state.firstVisibleItemIndex
            val step = if (sameRow) offset - state.firstVisibleItemScrollOffset else 0
            shift = if (sameRow && state.canScrollForward && state.canScrollBackward) {
                tailTranslation(step, consumed.y, available.y)
            } else 0f
            if (tracing && Build.VERSION.SDK_INT >= 29 && abs(consumed.y) <= 4f) {
                Trace.setCounter("FeedConsumedMilliPx", (consumed.y * 1000f).roundToInt().toLong())
                Trace.setCounter("FeedPlacementMilliPx", step * 1000L)
                Trace.setCounter("FeedTailMilliPx", (shift * 1000f).roundToInt().toLong())
                Trace.setCounter("FeedRequestMilliPx", (request * 1000f).roundToInt().toLong())
                Trace.setCounter("FeedSameRow", if (sameRow) 1L else 0L)
            }
            index = -1
        }
        return Offset.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        reset()
        return Velocity.Zero
    }

    private fun reset() {
        if (tracing && Build.VERSION.SDK_INT >= 29) Trace.setCounter("FeedTailMilliPx", 0L)
        index = -1
        flinging = false
        tracing = false
        shift = 0f
    }
}
