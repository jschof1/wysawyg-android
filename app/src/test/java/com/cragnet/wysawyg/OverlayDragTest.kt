package com.cragnet.wysawyg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayDragTest {
    private val phoneViewport = OverlayBounds.Viewport(
        screenWidth = 1080,
        screenHeight = 2340,
        statusBarHeight = 96,
        navBarHeight = 126,
        editorVisible = true,
        keyboardTop = 1480,
        keyboardBottom = 2340,
        bottomMargin = 36,
        minKeyboardHeight = 240,
        minVisibleHeight = 480
    )

    @Test fun dragStartsOnceMovementExceedsTouchSlop() {
        val state = OverlayDragState(touchSlop = 24)
        state.onDown(pointerId = 0, rawX = 900f, rawY = 1200f, windowX = 840, windowY = 1100, deferVerticalToChild = false)
        assertEquals(OverlayDragState.MoveResult.Idle, state.onMove(0, 910f, 1215f))
        assertFalse(state.dragging)

        val started = state.onMove(0, 860f, 1205f) as OverlayDragState.MoveResult.Dragging
        assertTrue(started.startedNow)
        assertEquals(800, started.x)
        assertEquals(1105, started.y)
        assertTrue(state.dragging)

        val moved = state.onMove(0, 700f, 900f) as OverlayDragState.MoveResult.Dragging
        assertFalse(moved.startedNow)
        assertEquals(640, moved.x)
        assertEquals(800, moved.y)
        assertTrue(state.reset())
        assertFalse(state.dragging)
    }

    @Test fun verticalScrollInsideScrollableChildYieldsWhileHorizontalStillDragsOverlay() {
        val vertical = OverlayDragState(touchSlop = 20)
        vertical.onDown(0, 500f, 600f, 100, 200, deferVerticalToChild = true)
        assertEquals(OverlayDragState.MoveResult.YieldedToChild, vertical.onMove(0, 505f, 640f))
        assertFalse(vertical.dragging)
        assertTrue(vertical.yieldedToChild)
        // Once yielded for this gesture, later horizontal drift still belongs to the inner scroll view.
        assertEquals(OverlayDragState.MoveResult.YieldedToChild, vertical.onMove(0, 620f, 645f))

        val horizontal = OverlayDragState(touchSlop = 20)
        horizontal.onDown(0, 500f, 600f, 100, 200, deferVerticalToChild = true)
        val dragged = horizontal.onMove(0, 540f, 605f) as OverlayDragState.MoveResult.Dragging
        assertTrue(dragged.startedNow)
        assertEquals(140, dragged.x)
        assertEquals(205, dragged.y)
    }

    @Test fun multiTouchPointerHandoffKeepsPositionContinuousWithoutJumping() {
        val state = OverlayDragState(touchSlop = 20)
        state.onDown(pointerId = 1, rawX = 400f, rawY = 500f, windowX = 300, windowY = 400, deferVerticalToChild = false)
        val first = state.onMove(1, 350f, 450f) as OverlayDragState.MoveResult.Dragging
        assertEquals(250, first.x)
        assertEquals(350, first.y)

        // Finger 1 lifts while finger 2 is at (600, 700); window must not jump.
        state.onPointerUp(
            liftedPointerId = 1,
            replacementPointerId = 2,
            replacementRawX = 600f,
            replacementRawY = 700f,
            currentWindowX = first.x,
            currentWindowY = first.y
        )
        val next = state.onMove(2, 620f, 680f) as OverlayDragState.MoveResult.Dragging
        assertEquals(270, next.x)
        assertEquals(330, next.y)
    }

    @Test fun dockedKeyboardLimitsAvailableHeightButFloatingOrTinyKeyboardDoesNotTrapOverlay() {
        val docked = OverlayBounds.availableHeight(phoneViewport)
        assertEquals(1480 - 96 - 36, docked)

        // A floating keyboard near the top of the screen must not crush availableHeight to 1px.
        val floatingKeyboard = phoneViewport.copy(keyboardTop = 180, keyboardBottom = 900)
        val fullHeight = OverlayBounds.availableHeight(floatingKeyboard)
        assertEquals(2340 - 126 - 96 - 36, fullHeight)

        // A tiny IME bar/animation window must not clamp vertical dragging.
        val tinyIme = phoneViewport.copy(keyboardTop = 2200, keyboardBottom = 2260)
        assertEquals(2340 - 126 - 96 - 36, OverlayBounds.availableHeight(tinyIme))
    }

    @Test fun expandingCardClampsWithoutLosingUsersPreferredBubblePosition() {
        // User parked the 192px bubble near the right edge.
        val bubblePlacement = OverlayBounds.place(
            viewport = phoneViewport,
            panelWidth = 192,
            panelHeight = 192,
            movedByUser = true,
            preferredX = 880,
            preferredY = 500,
            defaultEndMargin = 48
        )
        assertEquals(880, bubblePlacement.x)
        assertEquals(500, bubblePlacement.y)

        // Expanding to a 960px card clamps X to fit on screen.
        val cardPlacement = OverlayBounds.place(
            viewport = phoneViewport,
            panelWidth = 960,
            panelHeight = 480,
            movedByUser = true,
            preferredX = 880,
            preferredY = 500,
            defaultEndMargin = 48
        )
        assertEquals(120, cardPlacement.x)
        assertEquals(500, cardPlacement.y)

        // Collapsing back to the bubble restores the user's right-edge position.
        val restored = OverlayBounds.place(
            viewport = phoneViewport,
            panelWidth = 192,
            panelHeight = 192,
            movedByUser = true,
            preferredX = 880,
            preferredY = 500,
            defaultEndMargin = 48
        )
        assertEquals(880, restored.x)
        assertEquals(500, restored.y)
    }

    @Test fun systemGestureExclusionCapsHeightAtAndroidLimit() {
        assertEquals(192, OverlayBounds.exclusionHeight(panelHeight = 192, maxExclusionHeight = 600))
        assertEquals(600, OverlayBounds.exclusionHeight(panelHeight = 900, maxExclusionHeight = 600))
        assertEquals(0, OverlayBounds.exclusionHeight(panelHeight = -5, maxExclusionHeight = 600))
    }
}
