package com.hinge.office

import org.junit.Assert.*
import org.junit.Test

class DesktopGestureControllerTest {
    private class FakeHost : DesktopGestureCallbacks {
        val events = mutableListOf<String>()
        var externalHeld = false
        var inVideo: (Float, Float) -> Boolean = { _, _ -> true }
        var scheduledToken: Int? = null
        var scheduledDelay: Long? = null
        var lastZoom = 1f
        var lastPanX = 0f
        var lastPanY = 0f
        val dragStates = mutableListOf<DesktopDragVisual>()
        var haptics = 0

        override fun moveRelative(dx: Int, dy: Int) { events += "rel:$dx,$dy" }
        override fun moveAbsolute(screenX: Float, screenY: Float) { events += "abs:${screenX.toInt()},${screenY.toInt()}" }
        override fun click(button: Int) { events += "click:$button" }
        override fun holdLeft(down: Boolean) { events += "hold:$down" }
        override fun scroll(wheelDelta: Int) { events += "wheel:$wheelDelta" }
        override fun isExternalMouseHeld(): Boolean = externalHeld
        override fun isInVideo(screenX: Float, screenY: Float): Boolean = inVideo(screenX, screenY)
        override fun updateView(zoom: Float, panX: Float, panY: Float) {
            lastZoom = zoom; lastPanX = panX; lastPanY = panY
            events += "view:${"%.2f".format(zoom)}"
        }
        override fun dragVisualChanged(state: DesktopDragVisual) { dragStates += state }
        override fun hapticTick() { haptics++; events += "haptic" }
        override fun performClick() { events += "a11yClick" }
        override fun scheduleArmDrag(delayMs: Long, token: Int) { scheduledDelay = delayMs; scheduledToken = token }
        override fun cancelArmDrag() { scheduledToken = null; scheduledDelay = null }
    }

    private fun controller(host: FakeHost, direct: Boolean = false) = DesktopGestureController(host).apply {
        this.direct = direct
        widthPx = 1000
        heightPx = 500
        density = 1f
        sensitivity = 3f
    }

    @Test fun pointerModeTapDoubleTapAndImmediateDoubleTapDrag() {
        val host = FakeHost()
        val ctl = controller(host, direct = false)

        // Single tap -> left click
        ctl.onDown(1, 100f, 100f, 0L, true)
        ctl.onUp(1, 100f, 100f, 80L)
        assertEquals(listOf("click:0", "a11yClick"), host.events)
        host.events.clear()

        // Second tap within 300ms + move -> immediate left drag without waiting 420ms
        ctl.onDown(1, 104f, 102f, 200L, true)
        assertTrue(ctl.isDragging)
        assertEquals(listOf("hold:true"), host.events)
        assertEquals(DesktopDragVisual.Dragging, host.dragStates.last())
        ctl.onMove(listOf(Triple(1, 124f, 102f)))
        ctl.onUp(1, 124f, 102f, 350L)
        assertEquals(listOf("hold:true", "rel:60,0", "hold:false"), host.events)
        assertEquals(DesktopDragVisual.Idle, host.dragStates.last())
    }

    @Test fun pointerModeLongPressArmsShowsBadgeHapticsThenDragsOrRightClicks() {
        val host = FakeHost()
        val ctl = controller(host, direct = false)

        // Hold 420ms -> Armed + haptic, move -> drag, release -> drop
        ctl.onDown(1, 200f, 200f, 0L, true)
        assertEquals(DesktopGestureController.LONG_PRESS_MS, host.scheduledDelay)
        ctl.onArmDragTimeout(host.scheduledToken!!)
        assertTrue(ctl.isDragArmed)
        assertEquals(DesktopDragVisual.Armed, host.dragStates.last())
        assertEquals(1, host.haptics)
        ctl.onMove(listOf(Triple(1, 220f, 200f)))
        assertTrue(ctl.isDragging)
        assertEquals(DesktopDragVisual.Dragging, host.dragStates.last())
        ctl.onUp(1, 220f, 200f, 600L)
        assertFalse(ctl.isDragging)
        assertEquals(listOf("haptic", "hold:true", "rel:60,0", "hold:false"), host.events)

        // Hold 420ms and lift without moving -> right-click
        host.events.clear()
        ctl.onDown(1, 300f, 200f, 1000L, true)
        ctl.onArmDragTimeout(host.scheduledToken!!)
        ctl.onUp(1, 300f, 200f, 1500L)
        assertEquals(listOf("haptic", "click:1"), host.events)
        assertEquals(DesktopDragVisual.Idle, host.dragStates.last())
    }

    @Test fun directTouchModeImmediateDragAndLongPressRightClick() {
        val host = FakeHost()
        val ctl = controller(host, direct = true)

        // Immediate drag grabs at start point and drags with left button held
        ctl.onDown(1, 100f, 100f, 0L, true)
        ctl.onMove(listOf(Triple(1, 120f, 100f)))
        ctl.onMove(listOf(Triple(1, 150f, 110f)))
        ctl.onUp(1, 150f, 110f, 200L)
        assertEquals(listOf("abs:100,100", "hold:true", "abs:120,100", "abs:150,110", "hold:false"), host.events)

        // Long-press and release -> right-click at start point
        host.events.clear()
        ctl.onDown(1, 240f, 180f, 500L, true)
        ctl.onArmDragTimeout(host.scheduledToken!!)
        ctl.onUp(1, 240f, 180f, 1000L)
        assertEquals(listOf("haptic", "abs:240,180", "click:1"), host.events)
    }

    @Test fun normalModeSupportsTwoFingerPinchZoomAndNaturalScroll() {
        val host = FakeHost()
        val ctl = controller(host, direct = false)

        // Pinch outward in normal mode zooms in directly
        ctl.onDown(1, 400f, 250f, 0L, true)
        ctl.onDown(2, 600f, 250f, 10L, false)
        ctl.onMove(listOf(Triple(1, 300f, 250f), Triple(2, 700f, 250f)))
        assertTrue("Expected zoom > 1.5, got ${host.lastZoom}", host.lastZoom > 1.5f)
        ctl.onUp(1, 300f, 250f, 100L)
        ctl.onUp(2, 700f, 250f, 110L)
        assertFalse(host.events.any { it.startsWith("click:") || it.startsWith("wheel:") })

        // Parallel swipe UP (dy < 0) with naturalScroll=true sends NEGATIVE Win32 delta (scroll page down)
        host.events.clear()
        ctl.onDown(1, 400f, 300f, 200L, true)
        ctl.onDown(2, 500f, 300f, 210L, false)
        ctl.onMove(listOf(Triple(1, 400f, 250f), Triple(2, 500f, 250f)))
        ctl.onUp(1, 400f, 250f, 300L)
        ctl.onUp(2, 500f, 250f, 310L)
        val wheelsNatural = host.events.filter { it.startsWith("wheel:") }.map { it.substringAfter(":").toInt() }
        assertTrue("Natural swipe up should emit negative wheel delta: $wheelsNatural", wheelsNatural.isNotEmpty() && wheelsNatural.all { it < 0 })

        // Traditional scroll flips sign
        host.events.clear()
        ctl.naturalScroll = false
        ctl.onDown(1, 400f, 300f, 400L, true)
        ctl.onDown(2, 500f, 300f, 410L, false)
        ctl.onMove(listOf(Triple(1, 400f, 250f), Triple(2, 500f, 250f)))
        ctl.onUp(1, 400f, 250f, 500L)
        ctl.onUp(2, 500f, 250f, 510L)
        val wheelsTraditional = host.events.filter { it.startsWith("wheel:") }.map { it.substringAfter(":").toInt() }
        assertTrue("Traditional swipe up should emit positive wheel delta: $wheelsTraditional", wheelsTraditional.isNotEmpty() && wheelsTraditional.all { it > 0 })
    }

    @Test fun holdOneFingerAndTapSecondTriggersRightClickWithoutLeftClick() {
        val host = FakeHost()
        val ctl = controller(host, direct = false)

        ctl.onDown(1, 200f, 200f, 0L, true)
        ctl.onDown(2, 350f, 200f, 250L, false)
        ctl.onUp(2, 350f, 200f, 320L)
        assertEquals(listOf("click:1"), host.events)
        ctl.onUp(1, 200f, 200f, 500L)
        assertEquals(listOf("click:1"), host.events)
    }

    @Test fun directTouchLetterboxBlocksSingleClickButAllowsTwoFingerZoom() {
        val host = FakeHost().apply { inVideo = { x, _ -> x in 100f..900f } }
        val ctl = controller(host, direct = true)

        // Single tap on left black bar ignored
        ctl.onDown(1, 20f, 250f, 0L, true)
        ctl.onUp(1, 20f, 250f, 80L)
        assertTrue(host.events.isEmpty())

        // Pinch starting on black bar still zooms
        ctl.onDown(1, 20f, 250f, 200L, true)
        ctl.onDown(2, 500f, 250f, 210L, false)
        ctl.onMove(listOf(Triple(1, 20f, 250f), Triple(2, 750f, 250f)))
        assertTrue("Expected zoom > 1.3, got ${host.lastZoom}", host.lastZoom > 1.3f)
        ctl.onUp(1, 20f, 250f, 300L)
        ctl.onUp(2, 750f, 250f, 310L)
        assertFalse(host.events.any { it.startsWith("click:") })
    }

    @Test fun directTouchTwoFingerTapMovesCursorToMidpointBeforeRightClick() {
        val host = FakeHost()
        val ctl = controller(host, direct = true)

        ctl.onDown(1, 300f, 200f, 0L, true)
        ctl.onDown(2, 500f, 240f, 10L, false)
        ctl.onUp(1, 300f, 200f, 60L)
        ctl.onUp(2, 500f, 240f, 70L)
        assertEquals(listOf("abs:400,220", "click:1"), host.events)
    }

    @Test fun resetReleasesActiveDragAndExternalMouseStaysRelative() {
        val host = FakeHost()
        val ctl = controller(host, direct = true)

        ctl.onDown(1, 200f, 200f, 0L, true)
        ctl.onMove(listOf(Triple(1, 240f, 200f)))
        assertTrue(ctl.isDragging)
        ctl.reset()
        assertFalse(ctl.isDragging)
        assertEquals("hold:false", host.events.last())
        assertEquals(DesktopDragVisual.Idle, host.dragStates.last())

        // External button held -> relative move without stealing drag/click
        host.events.clear()
        host.externalHeld = true
        ctl.onDown(1, 200f, 200f, 500L, true)
        ctl.onMove(listOf(Triple(1, 210f, 205f)))
        ctl.onUp(1, 210f, 205f, 600L)
        assertEquals(listOf("rel:30,15"), host.events)
    }
}
