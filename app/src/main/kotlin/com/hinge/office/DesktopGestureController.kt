package com.hinge.office

import kotlin.math.abs
import kotlin.math.hypot

internal enum class DesktopDragVisual { Idle, Armed, Dragging }

internal interface DesktopGestureCallbacks {
    fun moveRelative(dx: Int, dy: Int)
    fun moveAbsolute(screenX: Float, screenY: Float)
    fun click(button: Int)
    fun holdLeft(down: Boolean)
    fun scroll(wheelDelta: Int)
    fun isExternalMouseHeld(): Boolean
    fun isInVideo(screenX: Float, screenY: Float): Boolean
    fun updateView(zoom: Float, panX: Float, panY: Float)
    fun dragVisualChanged(state: DesktopDragVisual)
    fun hapticTick()
    fun performClick()
    fun scheduleArmDrag(delayMs: Long, token: Int)
    fun cancelArmDrag()
}

/**
 * Pure gesture state machine for remote desktop control, aligned with UU Remote:
 * - Both Pointer (relative) and Direct Touch (absolute) modes support pinch-to-zoom directly
 *   without forcing a separate view mode toggle.
 * - Pointer mode: tap=left, double-tap+move=immediate drag, hold 420ms="拖" armed (haptic + badge),
 *   hold+move=left drag, hold+release=right-click.
 * - Direct touch mode: tap=left at touch point, press+move=immediate left drag,
 *   hold 420ms="拖" armed (haptic + badge), hold+release=right-click at touch point.
 * - Multi-touch: two-finger tap OR (hold 1st finger still + tap 2nd finger) = right-click;
 *   two-finger pinch = local zoom/pan around midpoint; two-finger parallel move = remote scroll.
 * - Scroll defaults to natural direction (fingers up -> scroll page down / negative Win32 delta).
 */
internal class DesktopGestureController(private val callbacks: DesktopGestureCallbacks) {
    var sensitivity: Float = 3f
    var direct: Boolean = false
        set(value) {
            if (field != value) reset()
            field = value
        }
    var panOnly: Boolean = false
        set(value) {
            if (field != value) reset()
            field = value
        }
    var naturalScroll: Boolean = false
    var zoom: Float = 1f
    var panX: Float = 0f
    var panY: Float = 0f
    var widthPx: Int = 0
    var heightPx: Int = 0
    var density: Float = 1f

    private enum class TwoFingerIntent { View, Scroll }

    private val points = linkedMapOf<Int, Pair<Float, Float>>()
    private var startX = 0f
    private var startY = 0f
    private var previousX = 0f
    private var previousY = 0f
    private var primaryDownTime = 0L
    private var primaryInVideo = false
    private var moved = false
    private var multi = false
    private var external = false
    private var armed = false
    private var dragging = false
    private var doubleTapDrag = false
    private var secondPointerId: Int? = null
    private var secondDownTime = 0L
    private var secondDownX = 0f
    private var secondDownY = 0f
    private var secondRightClicked = false
    private var dragVisual = DesktopDragVisual.Idle
    private var armToken = 0

    private var lastTapTime = -10_000L
    private var lastTapX = 0f
    private var lastTapY = 0f

    private var gestureIntent: TwoFingerIntent? = null
    private var baseX = 0f
    private var baseY = 0f
    private var baseP0 = 0f to 0f
    private var baseP1 = 0f to 0f
    private var baseDistance = 0f
    private var baseZoom = 1f
    private var basePanX = 0f
    private var basePanY = 0f
    private var fractionX = 0f
    private var fractionY = 0f
    private var fractionWheel = 0f

    val isDragging: Boolean get() = dragging
    val isDragArmed: Boolean get() = armed

    private fun setDragVisual(next: DesktopDragVisual) {
        if (dragVisual != next) {
            dragVisual = next
            callbacks.dragVisualChanged(next)
        }
    }

    private fun cancelArmTimer() {
        armToken++
        callbacks.cancelArmDrag()
    }

    private fun clearDoubleTapMemory() {
        lastTapTime = -10_000L
    }

    private fun releaseDrag() {
        if (dragging) {
            dragging = false
            callbacks.holdLeft(false)
        }
        doubleTapDrag = false
        armed = false
        setDragVisual(DesktopDragVisual.Idle)
    }

    fun reset() {
        cancelArmTimer()
        releaseDrag()
        points.clear()
        secondPointerId = null
        primaryInVideo = false
        moved = false
        multi = false
        external = false
        secondRightClicked = false
        gestureIntent = null
        fractionX = 0f
        fractionY = 0f
        fractionWheel = 0f
    }

    fun onArmDragTimeout(token: Int) {
        if (token != armToken || panOnly || points.size != 1 || moved || multi || external || dragging) return
        if (direct && !primaryInVideo) return
        if (callbacks.isExternalMouseHeld()) return
        armed = true
        setDragVisual(DesktopDragVisual.Armed)
        callbacks.hapticTick()
    }

    private fun emitRelative(dx: Float, dy: Float) {
        val d = density.coerceAtLeast(0.5f)
        fractionX += dx / d * sensitivity
        fractionY += dy / d * sensitivity
        val rx = fractionX.toInt()
        val ry = fractionY.toInt()
        fractionX -= rx
        fractionY -= ry
        if (rx != 0 || ry != 0) callbacks.moveRelative(rx, ry)
    }

    private fun emitScroll(dy: Float) {
        val d = density.coerceAtLeast(0.5f)
        // Win32 MOUSEEVENTF_WHEEL: negative delta scrolls page down (content moves up).
        // Natural scrolling matches finger direction: fingers up (dy < 0) -> negative delta.
        val signedDy = if (naturalScroll) dy else -dy
        fractionWheel += signedDy / d * SCROLL_UNITS_PER_DP
        val wheel = fractionWheel.toInt()
        if (wheel != 0) {
            callbacks.scroll(wheel)
            fractionWheel -= wheel
        }
    }

    private fun startTwoFinger() {
        cancelArmTimer()
        releaseDrag()
        multi = true
        gestureIntent = null
        val pair = points.values.take(2)
        baseP0 = pair[0]
        baseP1 = pair[1]
        baseX = (pair[0].first + pair[1].first) / 2f
        baseY = (pair[0].second + pair[1].second) / 2f
        previousX = baseX
        previousY = baseY
        baseDistance = hypot(pair[0].first - pair[1].first, pair[0].second - pair[1].second)
        baseZoom = zoom
        basePanX = panX + widthPx * (1f - zoom) / 2f
        basePanY = panY + heightPx * (1f - zoom) / 2f
        clearDoubleTapMemory()
    }

    private fun startDragging(triggerHaptic: Boolean) {
        cancelArmTimer()
        if (dragging) return
        armed = false
        dragging = true
        if (direct) callbacks.moveAbsolute(startX, startY)
        callbacks.holdLeft(true)
        setDragVisual(DesktopDragVisual.Dragging)
        if (triggerHaptic) callbacks.hapticTick()
    }

    fun onDown(id: Int, x: Float, y: Float, timeMs: Long, isPrimaryAction: Boolean) {
        if (isPrimaryAction) reset()
        else if (points.isEmpty()) return

        points[id] = x to y
        val d = density.coerceAtLeast(0.5f)

        if (points.size == 1) {
            startX = x
            startY = y
            previousX = x
            previousY = y
            primaryDownTime = timeMs
            primaryInVideo = callbacks.isInVideo(x, y)
            moved = false
            multi = false
            external = !panOnly && callbacks.isExternalMouseHeld()
            armed = false
            secondRightClicked = false
            gestureIntent = null
            setDragVisual(DesktopDragVisual.Idle)

            if (!panOnly && !external) {
                val withinDoubleTap = !direct &&
                    timeMs - lastTapTime <= DOUBLE_TAP_WINDOW_MS &&
                    hypot(x - lastTapX, y - lastTapY) <= DOUBLE_TAP_SLOP_DP * d
                if (withinDoubleTap) {
                    clearDoubleTapMemory()
                    doubleTapDrag = true
                    dragging = true
                    callbacks.holdLeft(true)
                    setDragVisual(DesktopDragVisual.Dragging)
                } else if (!direct || primaryInVideo) {
                    callbacks.scheduleArmDrag(LONG_PRESS_MS, ++armToken)
                }
            }
        } else if (points.size == 2) {
            secondPointerId = id
            secondDownTime = timeMs
            secondDownX = x
            secondDownY = y
            startTwoFinger()
        } else {
            // 3+ fingers cancels tap/right-click candidacy.
            secondPointerId = null
            clearDoubleTapMemory()
        }
    }

    fun onMove(positions: List<Triple<Int, Float, Float>>) {
        if (points.isEmpty()) return
        val oldFirst = points.values.first()
        for ((id, x, y) in positions) {
            if (id in points) points[id] = x to y
        }
        val d = density.coerceAtLeast(0.5f)

        if (points.size >= 2) {
            val pair = points.values.take(2)
            val x = (pair[0].first + pair[1].first) / 2f
            val y = (pair[0].second + pair[1].second) / 2f
            val distance = hypot(pair[0].first - pair[1].first, pair[0].second - pair[1].second)

            if (!panOnly && (external || (callbacks.isExternalMouseHeld() && !dragging))) {
                external = true
                emitRelative(x - previousX, y - previousY)
                previousX = x
                previousY = y
                return
            }

            if (gestureIntent == null) {
                val pinchDelta = abs(distance - baseDistance)
                val moveDelta = hypot(x - baseX, y - baseY)
                val pinchThreshold = PINCH_SLOP_DP * d
                val moveThreshold = SCROLL_SLOP_DP * d
                val dy0 = pair[0].second - baseP0.second
                val dy1 = pair[1].second - baseP1.second
                val sameVerticalDirection = dy0 * dy1 > 0f
                val cannotZoomOut = !panOnly && zoom <= 1.01f && distance < baseDistance
                val allowPinch = !cannotZoomOut && pinchDelta > pinchThreshold &&
                    (panOnly || pinchDelta > moveDelta * PINCH_BIAS)
                gestureIntent = when {
                    allowPinch -> TwoFingerIntent.View
                    moveDelta > moveThreshold && (sameVerticalDirection || !allowPinch) ->
                        if (panOnly) TwoFingerIntent.View else TwoFingerIntent.Scroll
                    else -> return
                }
                if (gestureIntent == TwoFingerIntent.Scroll) {
                    emitScroll(y - baseY)
                    previousX = x
                    previousY = y
                    return
                }
            }

            when (gestureIntent) {
                TwoFingerIntent.View -> {
                    val safeDist = baseDistance.coerceAtLeast(d)
                    val next = (baseZoom * distance / safeDist).coerceIn(1f, MAX_ZOOM)
                    val px = (x - (baseX - basePanX) * (next / baseZoom))
                        .coerceIn(widthPx * (1f - next), 0f)
                    val py = (y - (baseY - basePanY) * (next / baseZoom))
                        .coerceIn(heightPx * (1f - next), 0f)
                    zoom = next
                    panX = px - widthPx * (1f - next) / 2f
                    panY = py - heightPx * (1f - next) / 2f
                    callbacks.updateView(zoom, panX, panY)
                }
                TwoFingerIntent.Scroll -> emitScroll(y - previousY)
                null -> Unit
            }
            previousX = x
            previousY = y
            return
        }

        if (multi) return
        val point = points.values.first()
        val dx = point.first - oldFirst.first
        val dy = point.second - oldFirst.second

        if (!moved && hypot(point.first - startX, point.second - startY) > TOUCH_SLOP_DP * d) {
            moved = true
            if (!panOnly && !external && !callbacks.isExternalMouseHeld()) {
                when {
                    dragging -> Unit
                    armed -> startDragging(triggerHaptic = false)
                    direct && primaryInVideo -> startDragging(triggerHaptic = false)
                    else -> cancelArmTimer()
                }
            }
        }

        if (panOnly) {
            panX = (panX + dx).coerceIn(widthPx * (1f - zoom) / 2f, widthPx * (zoom - 1f) / 2f)
            panY = (panY + dy).coerceIn(heightPx * (1f - zoom) / 2f, heightPx * (zoom - 1f) / 2f)
            callbacks.updateView(zoom, panX, panY)
        } else if (external || (callbacks.isExternalMouseHeld() && !dragging)) {
            external = true
            emitRelative(dx, dy)
        } else if (direct) {
            if (dragging) callbacks.moveAbsolute(point.first, point.second)
        } else {
            emitRelative(dx, dy)
        }
    }

    fun onUp(id: Int, x: Float, y: Float, timeMs: Long) {
        val removed = points.remove(id) ?: return
        cancelArmTimer()
        val d = density.coerceAtLeast(0.5f)

        // UU secondary right-click: hold 1st finger still, tap 2nd finger briefly.
        if (multi && !panOnly && !external && !secondRightClicked &&
            gestureIntent == null && id == secondPointerId &&
            points.size == 1 && !moved &&
            (secondDownTime - primaryDownTime) >= HOLD_TAP_MIN_MS &&
            (timeMs - secondDownTime) <= TAP_MAX_MS &&
            hypot(removed.first - secondDownX, removed.second - secondDownY) <= TOUCH_SLOP_DP * d
        ) {
            secondRightClicked = true
            if (direct && callbacks.isInVideo(startX, startY)) {
                callbacks.moveAbsolute(startX, startY)
            }
            if (!direct || callbacks.isInVideo(startX, startY)) {
                callbacks.click(RIGHT_BUTTON)
            }
            secondPointerId = null
            return
        }

        if (points.isNotEmpty()) return

        if (!panOnly && !external && !secondRightClicked) {
            when {
                dragging -> {
                    val wasDoubleTapDrag = doubleTapDrag
                    val stayedStill = !moved
                    releaseDrag()
                    if (wasDoubleTapDrag && stayedStill) {
                        callbacks.performClick()
                    }
                }
                multi -> {
                    if (gestureIntent == null) {
                        if (direct) {
                            if (callbacks.isInVideo(baseX, baseY)) {
                                callbacks.moveAbsolute(baseX, baseY)
                                callbacks.click(RIGHT_BUTTON)
                            }
                        } else {
                            callbacks.click(RIGHT_BUTTON)
                        }
                    }
                }
                armed -> {
                    // Long-press held still and released -> right-click (UU / Windows touch habit).
                    armed = false
                    setDragVisual(DesktopDragVisual.Idle)
                    if (direct) {
                        if (primaryInVideo) {
                            callbacks.moveAbsolute(startX, startY)
                            callbacks.click(RIGHT_BUTTON)
                        }
                    } else {
                        callbacks.click(RIGHT_BUTTON)
                    }
                    clearDoubleTapMemory()
                }
                !moved && !callbacks.isExternalMouseHeld() -> {
                    if (direct) {
                        if (primaryInVideo) {
                            callbacks.moveAbsolute(x, y)
                            callbacks.click(LEFT_BUTTON)
                            callbacks.performClick()
                        }
                    } else {
                        callbacks.click(LEFT_BUTTON)
                        callbacks.performClick()
                        lastTapTime = timeMs
                        lastTapX = x
                        lastTapY = y
                    }
                }
                else -> clearDoubleTapMemory()
            }
        } else {
            releaseDrag()
            if (moved || multi || secondRightClicked) clearDoubleTapMemory()
        }

        secondPointerId = null
        primaryInVideo = false
        moved = false
        multi = false
        external = false
        secondRightClicked = false
        gestureIntent = null
    }

    companion object {
        const val LEFT_BUTTON = 0
        const val RIGHT_BUTTON = 1
        const val LONG_PRESS_MS = 420L
        const val DOUBLE_TAP_WINDOW_MS = 300L
        const val HOLD_TAP_MIN_MS = 180L
        const val TAP_MAX_MS = 400L
        const val TOUCH_SLOP_DP = 8f
        const val DOUBLE_TAP_SLOP_DP = 32f
        const val PINCH_SLOP_DP = 18f
        const val SCROLL_SLOP_DP = 8f
        const val PINCH_BIAS = 1.25f
        const val SCROLL_UNITS_PER_DP = 5f
        const val MAX_ZOOM = 4f
    }
}
