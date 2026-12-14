package com.cragnet.wysawyg

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ScrollView
import kotlin.math.abs

/** Pure coordinate and clamping math for the floating overlay window; unit-tested on the JVM. */
internal object OverlayBounds {
    data class Viewport(
        val screenWidth: Int,
        val screenHeight: Int,
        val statusBarHeight: Int,
        val navBarHeight: Int,
        val editorVisible: Boolean,
        val keyboardTop: Int,
        val keyboardBottom: Int,
        val bottomMargin: Int,
        val minKeyboardHeight: Int,
        val minVisibleHeight: Int
    )

    data class Placement(val x: Int, val y: Int, val availableHeight: Int)

    fun availableHeight(viewport: Viewport): Int {
        val keyboardHeight = (viewport.keyboardBottom - viewport.keyboardTop).coerceAtLeast(0)
        val hasDockedKeyboard = viewport.editorVisible &&
            keyboardHeight >= viewport.minKeyboardHeight &&
            viewport.keyboardTop >= viewport.statusBarHeight + viewport.minVisibleHeight &&
            viewport.keyboardTop < viewport.screenHeight
        val bottom = if (hasDockedKeyboard) {
            viewport.keyboardTop
        } else {
            (viewport.screenHeight - viewport.navBarHeight).coerceAtLeast(viewport.statusBarHeight + 1)
        }
        return (bottom - viewport.statusBarHeight - viewport.bottomMargin).coerceAtLeast(1)
    }

    fun place(
        viewport: Viewport,
        panelWidth: Int,
        panelHeight: Int,
        movedByUser: Boolean,
        preferredX: Int,
        preferredY: Int,
        defaultEndMargin: Int
    ): Placement {
        val available = availableHeight(viewport)
        val maxX = (viewport.screenWidth - panelWidth).coerceAtLeast(0)
        val maxY = (available - panelHeight).coerceAtLeast(0)
        val rawX = if (movedByUser) preferredX else viewport.screenWidth - panelWidth - defaultEndMargin
        val rawY = if (movedByUser) preferredY else available - panelHeight
        return Placement(
            x = rawX.coerceIn(0, maxX),
            y = rawY.coerceIn(0, maxY),
            availableHeight = available
        )
    }

    fun clamp(x: Int, y: Int, screenWidth: Int, availableHeight: Int, panelWidth: Int, panelHeight: Int): Pair<Int, Int> {
        val maxX = (screenWidth - panelWidth).coerceAtLeast(0)
        val maxY = (availableHeight - panelHeight).coerceAtLeast(0)
        return x.coerceIn(0, maxX) to y.coerceIn(0, maxY)
    }

    fun exclusionHeight(panelHeight: Int, maxExclusionHeight: Int): Int =
        panelHeight.coerceIn(0, maxExclusionHeight.coerceAtLeast(0))
}

/** Pure pointer-tracking state machine for overlay drags; unit-tested on the JVM. */
internal class OverlayDragState(private val touchSlop: Int) {
    sealed class MoveResult {
        data object Idle : MoveResult()
        data object YieldedToChild : MoveResult()
        data class Dragging(val x: Int, val y: Int, val startedNow: Boolean) : MoveResult()
    }

    var activePointerId: Int = INVALID_POINTER
        private set
    var dragging: Boolean = false
        private set
    var yieldedToChild: Boolean = false
        private set

    private var downRawX = 0f
    private var downRawY = 0f
    private var startWindowX = 0
    private var startWindowY = 0
    private var deferVerticalToChild = false

    fun onDown(
        pointerId: Int,
        rawX: Float,
        rawY: Float,
        windowX: Int,
        windowY: Int,
        deferVerticalToChild: Boolean
    ) {
        activePointerId = pointerId
        downRawX = rawX
        downRawY = rawY
        startWindowX = windowX
        startWindowY = windowY
        this.deferVerticalToChild = deferVerticalToChild
        dragging = false
        yieldedToChild = false
    }

    fun onMove(pointerId: Int, rawX: Float, rawY: Float): MoveResult {
        if (pointerId != activePointerId || activePointerId == INVALID_POINTER) return MoveResult.Idle
        if (yieldedToChild) return MoveResult.YieldedToChild
        val dx = rawX - downRawX
        val dy = rawY - downRawY
        if (!dragging) {
            val pastX = abs(dx) > touchSlop
            val pastY = abs(dy) > touchSlop
            if (!pastX && !pastY) return MoveResult.Idle
            if (deferVerticalToChild && pastY && abs(dy) >= abs(dx)) {
                yieldedToChild = true
                return MoveResult.YieldedToChild
            }
            dragging = true
            return MoveResult.Dragging(startWindowX + dx.toInt(), startWindowY + dy.toInt(), startedNow = true)
        }
        return MoveResult.Dragging(startWindowX + dx.toInt(), startWindowY + dy.toInt(), startedNow = false)
    }

    /** Re-anchors seamlessly when the active pointer lifts while another finger remains down. */
    fun onPointerUp(
        liftedPointerId: Int,
        replacementPointerId: Int,
        replacementRawX: Float,
        replacementRawY: Float,
        currentWindowX: Int,
        currentWindowY: Int
    ) {
        if (liftedPointerId != activePointerId) return
        activePointerId = replacementPointerId
        downRawX = replacementRawX
        downRawY = replacementRawY
        startWindowX = currentWindowX
        startWindowY = currentWindowY
    }

    fun reset(): Boolean {
        val wasDragging = dragging
        activePointerId = INVALID_POINTER
        dragging = false
        yieldedToChild = false
        deferVerticalToChild = false
        return wasDragging
    }

    companion object {
        const val INVALID_POINTER = -1
    }
}

/**
 * Root container for the floating overlay.
 * Handles dragging uniformly across every state and surface (including disabled buttons, margins,
 * cards, and the pulsing minimal ring) while preserving taps, long-presses, inner transcript
 * scrolling, and Android 10+ edge back-gesture exclusion.
 */
internal class DraggableOverlayContainer(
    context: Context,
    private val currentPosition: () -> Pair<Int, Int>,
    private val onDragStart: () -> Unit,
    private val onDragMove: (x: Int, y: Int) -> Unit,
    private val onDragEnd: () -> Unit
) : ScrollView(context) {

    private val dragState = OverlayDragState(ViewConfiguration.get(context).scaledTouchSlop)
    private val maxExclusionHeight = (200 * resources.displayMetrics.density).toInt()
    private val exclusionRect = Rect()
    private val childRect = Rect()

    init {
        isFocusable = false
        isFillViewport = false
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        updateSystemGestureExclusion()
    }

    fun updateSystemGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29) return
        val w = width
        val h = OverlayBounds.exclusionHeight(height, maxExclusionHeight)
        if (w <= 0 || h <= 0) return
        if (exclusionRect.left != 0 || exclusionRect.top != 0 || exclusionRect.right != w || exclusionRect.bottom != h) {
            exclusionRect.set(0, 0, w, h)
            systemGestureExclusionRects = listOf(Rect(exclusionRect))
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val (x, y) = currentPosition()
                val onDragGrip = isTouchInsideView(R.id.recordingGrip, ev.rawX, ev.rawY) ||
                    isTouchInsideView(R.id.recoveryGrip, ev.rawX, ev.rawY)
                val deferVertical = !onDragGrip && (canChildScrollVerticallyAt(ev.rawX, ev.rawY) ||
                    canScrollVertically(1) || canScrollVertically(-1))
                dragState.onDown(ev.getPointerId(0), ev.rawX, ev.rawY, x, y, deferVertical)
                if (deferVertical && (canScrollVertically(1) || canScrollVertically(-1))) {
                    super.onInterceptTouchEvent(ev)
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val index = ev.findPointerIndex(dragState.activePointerId)
                if (index < 0) return dragState.dragging
                val (rawX, rawY) = rawCoords(ev, index)
                return when (val result = dragState.onMove(dragState.activePointerId, rawX, rawY)) {
                    is OverlayDragState.MoveResult.Dragging -> {
                        if (result.startedNow) onDragStart()
                        onDragMove(result.x, result.y)
                        true
                    }
                    OverlayDragState.MoveResult.YieldedToChild -> {
                        if (canScrollVertically(1) || canScrollVertically(-1)) {
                            super.onInterceptTouchEvent(ev)
                        } else {
                            false
                        }
                    }
                    OverlayDragState.MoveResult.Idle -> false
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                handlePointerUp(ev)
                return dragState.dragging
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = dragState.reset()
                if (wasDragging) onDragEnd()
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (dragState.yieldedToChild && (canScrollVertically(1) || canScrollVertically(-1))) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                dragState.reset()
            }
            return super.onTouchEvent(ev)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (dragState.activePointerId == OverlayDragState.INVALID_POINTER) {
                    val (x, y) = currentPosition()
                    dragState.onDown(ev.getPointerId(0), ev.rawX, ev.rawY, x, y, deferVerticalToChild = false)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val index = ev.findPointerIndex(dragState.activePointerId)
                if (index < 0) return true
                val (rawX, rawY) = rawCoords(ev, index)
                when (val result = dragState.onMove(dragState.activePointerId, rawX, rawY)) {
                    is OverlayDragState.MoveResult.Dragging -> {
                        if (result.startedNow) onDragStart()
                        onDragMove(result.x, result.y)
                    }
                    else -> Unit
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                handlePointerUp(ev)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = dragState.reset()
                if (wasDragging) onDragEnd()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun handlePointerUp(ev: MotionEvent) {
        val liftedIndex = ev.actionIndex
        val liftedId = ev.getPointerId(liftedIndex)
        if (liftedId != dragState.activePointerId) return
        val nextIndex = if (liftedIndex == 0) 1 else 0
        if (nextIndex >= ev.pointerCount) return
        val (rawX, rawY) = rawCoords(ev, nextIndex)
        val (curX, curY) = currentPosition()
        dragState.onPointerUp(liftedId, ev.getPointerId(nextIndex), rawX, rawY, curX, curY)
    }

    private fun rawCoords(ev: MotionEvent, pointerIndex: Int): Pair<Float, Float> {
        if (pointerIndex == 0) return ev.rawX to ev.rawY
        val offsetX = ev.rawX - ev.x
        val offsetY = ev.rawY - ev.y
        return (ev.getX(pointerIndex) + offsetX) to (ev.getY(pointerIndex) + offsetY)
    }

    private fun isTouchInsideView(id: Int, rawX: Float, rawY: Float): Boolean {
        val target = findViewById<View>(id) ?: return false
        if (target.visibility != View.VISIBLE || target.width <= 0 || target.height <= 0) return false
        val location = IntArray(2)
        target.getLocationOnScreen(location)
        childRect.set(location[0], location[1], location[0] + target.width, location[1] + target.height)
        return childRect.contains(rawX.toInt(), rawY.toInt())
    }

    private fun canChildScrollVerticallyAt(rawX: Float, rawY: Float): Boolean {
        val inner = findViewById<View>(R.id.recoveryScroll) ?: return false
        if (inner.visibility != View.VISIBLE) return false
        if (!inner.canScrollVertically(1) && !inner.canScrollVertically(-1)) return false
        val location = IntArray(2)
        inner.getLocationOnScreen(location)
        childRect.set(location[0], location[1], location[0] + inner.width, location[1] + inner.height)
        return childRect.contains(rawX.toInt(), rawY.toInt())
    }
}
