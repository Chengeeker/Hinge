@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.hinge.office

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListPrefetchScope
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlin.math.abs

/** List state for feeds with expensive cards. Drag, decay and position saving stay with Compose. */
@Composable
internal fun rememberLucentListState(
    initialFirstVisibleItemIndex: Int = 0,
    initialFirstVisibleItemScrollOffset: Int = 0,
): LazyListState = rememberLazyListState(
    initialFirstVisibleItemIndex = initialFirstVisibleItemIndex,
    initialFirstVisibleItemScrollOffset = initialFirstVisibleItemScrollOffset,
    prefetchStrategy = remember { FeedPrefetch() },
)

// List placement uses physical pixels. A few subpixel steps can look idle to the
// scheduler even though the fling hasn't finished. Keep a margin for the next row.
internal fun deferFeedPrefetch(delta: Float, distance: Int): Boolean =
    abs(delta) <= 2f && distance > 32

private class FeedPrefetch : LazyListPrefetchStrategy by LazyListPrefetchStrategy() {
    private class Request(val index: Int, val forward: Boolean) {
        var handle: LazyLayoutPrefetchState.PrefetchHandle? = null
        var measured = false
    }

    private var current: Request? = null

    private fun clear() {
        current?.handle?.cancel()
        current = null
    }

    override fun LazyListPrefetchScope.onVisibleItemsUpdated(layoutInfo: LazyListLayoutInfo) {
        val request = current ?: return
        val items = layoutInfo.visibleItemsInfo
        if (items.isEmpty() || request.index !in 0 until layoutInfo.totalItemsCount ||
            request.index != (if (request.forward) items.last().index + 1 else items.first().index - 1)
        ) clear()
    }

    override fun LazyListPrefetchScope.onScroll(delta: Float, layoutInfo: LazyListLayoutInfo) {
        val items = layoutInfo.visibleItemsInfo
        if (items.isEmpty() || delta == 0f) return
        val forward = delta < 0f
        val edge = if (forward) items.last() else items.first()
        val index = edge.index + if (forward) 1 else -1
        if (current?.index != index || current?.forward != forward) clear()
        if (index !in 0 until layoutInfo.totalItemsCount) return

        val distance = if (forward) {
            edge.offset + edge.size + layoutInfo.mainAxisItemSpacing - layoutInfo.viewportEndOffset
        } else {
            layoutInfo.viewportStartOffset - edge.offset
        }
        if (deferFeedPrefetch(delta, distance)) {
            if (current?.measured == false) clear()
            return
        }
        val request = current ?: Request(index, forward).also { next ->
            current = next
            next.handle = schedulePrefetch(index) { next.measured = true }
        }
        if (distance < abs(delta)) request.handle?.markAsUrgent()
    }
}
