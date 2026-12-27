package com.hinge.office

import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView

internal class TapHaptics {
    private var gestureActive = false
    private var componentFeedbackEmitted = false
    private var interactiveConsumed = false
    internal var componentSeq = 0L
        private set

    // The gesture owns its feedback; no time gate that could swallow the next tap.
    fun dispatchTouch(event: MotionEvent, density: Float, enabled: () -> Boolean,
        emit: () -> Unit, dispatch: () -> Boolean): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            gestureActive = true
            componentFeedbackEmitted = false
            interactiveConsumed = false
        }
        val tap = onTouch(event, density)
        try {
            val handled = dispatch()
            if (tap && enabled() && !componentFeedbackEmitted && interactiveConsumed) emit()
            return handled
        } finally {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                gestureActive = false
                interactiveConsumed = false
            }
        }
    }

    fun markInteractive() {
        if (gestureActive) interactiveConsumed = true
    }

    fun componentFeedback(emit: () -> Unit) {
        componentSeq++
        if (gestureActive) componentFeedbackEmitted = true
        emit()
    }

    private var tracking = false
    private var moved = false
    private var startX = 0f
    private var startY = 0f

    fun cancel(): Boolean = tracking.also { tracking = false }

    fun onTouch(event: MotionEvent, density: Float): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val tool = event.getToolType(0)
                tracking = tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_STYLUS
                moved = false
                startX = event.x
                startY = event.y
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (tracking) {
                val limit = 12f * density
                fun exceeded(x: Float, y: Float): Boolean {
                    val dx = x - startX
                    val dy = y - startY
                    return dx * dx + dy * dy > limit * limit
                }
                for (index in 0 until event.historySize) {
                    if (moved) break
                    moved = exceeded(event.getHistoricalX(index), event.getHistoricalY(index))
                }
                moved = moved || exceeded(event.x, event.y)
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    cancel()
                    return !moved
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> cancel()
        }
        return false
    }
}

internal val LocalHingeTapFeedbackEnabled = staticCompositionLocalOf<() -> Boolean> { { false } }
internal val LocalHingeComponentFeedbackSeq = staticCompositionLocalOf<() -> Long> { { 0L } }

internal fun Modifier.observeHingeInteractiveTap(
    onInteractiveTap: () -> Unit,
    onDown: () -> Unit = {},
    canEmit: () -> Boolean = { true },
): Modifier = pointerInput(onInteractiveTap, onDown, canEmit) {
    val slopPx = 12f * density
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
        onDown()
        val start = down.position
        var moved = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (event.changes.any { it.id != down.id && it.pressed }) {
                moved = true
            }
            if (!moved && (change.position - start).getDistanceSquared() > slopPx * slopPx) {
                moved = true
            }
            if (!change.pressed) {
                if (!moved && change.isConsumed && canEmit()) onInteractiveTap()
                break
            }
        }
    }
}

// Dialogs and popups receive their own Android events outside Activity.dispatchTouchEvent.
internal fun Modifier.hingeWindowTapFeedback(): Modifier = composed {
    val view = LocalView.current
    val enabled = LocalHingeTapFeedbackEnabled.current
    val componentSeq = LocalHingeComponentFeedbackSeq.current
    val seqAtDown = remember { longArrayOf(0L) }
    observeHingeInteractiveTap(
        onInteractiveTap = {
            if (enabled()) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        },
        onDown = { seqAtDown[0] = componentSeq() },
        canEmit = { componentSeq() == seqAtDown[0] },
    )
}


internal val LocalHingeSettingsClickFeedback = staticCompositionLocalOf<(android.view.View) -> Unit> {
    { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
}

@androidx.compose.runtime.Composable
internal fun ProvideHingeTapFeedback(enabled: () -> Boolean, emit: (() -> Unit) -> Unit,
    content: @androidx.compose.runtime.Composable () -> Unit) {
    val enabledNow = androidx.compose.runtime.rememberUpdatedState(enabled)
    val emitNow = androidx.compose.runtime.rememberUpdatedState(emit)
    val seq = remember { longArrayOf(0L) }
    val platform = androidx.compose.ui.platform.LocalHapticFeedback.current
    val feedback = remember(platform) { object : androidx.compose.ui.hapticfeedback.HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: androidx.compose.ui.hapticfeedback.HapticFeedbackType) {
            if (enabledNow.value()) {
                seq[0]++
                emitNow.value { platform.performHapticFeedback(hapticFeedbackType) }
            }
        }
    } }
    val click = remember { { view: android.view.View ->
        if (enabledNow.value()) {
            seq[0]++
            emitNow.value { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        }
    } }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalHingeTapFeedbackEnabled provides enabled,
        LocalHingeComponentFeedbackSeq provides { seq[0] },
        LocalHingeSettingsClickFeedback provides click,
        androidx.compose.ui.platform.LocalHapticFeedback provides feedback,
        content = content,
    )
}
