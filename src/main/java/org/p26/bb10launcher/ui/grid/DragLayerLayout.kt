/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.grid

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout
import org.p26.bb10launcher.ui.activeframes.ActiveFrameSplitDragController
import org.p26.bb10launcher.ui.flow.BB10HomeFlowController

/**
 * Root container for LauncherActivity that arbitrates touch ownership cleanly between:
 * 1. [DragController] whenever an icon or folder is being dragged across pages;
 * 2. [BB10HomeFlowController] for bottom-bezel upward Peek / Active Frames / Hub Drawer gestures;
 * 3. Full-screen system edge-back gesture exclusion so left/right edge swipes belong to the
 *    Launcher pager / BB10 Flow instead of triggering the system `<` back arrow (exempt from
 *    the 200dp vertical exclusion cap because `LauncherActivity` is `ACTIVITY_TYPE_HOME`).
 */
class DragLayerLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var dragController: DragController? = null
    var splitDragController: ActiveFrameSplitDragController? = null
    var homeFlowController: BB10HomeFlowController? = null

    /**
     * When true (an in-Launcher secondary page, drawer, modal, or filtered Hub sub-page is open),
     * clears `systemGestureExclusionRects` so Android's system left/right edge-back gesture
     * (`EdgeBackGestureHandler` `<` arrow) works identically to external secondary Activities.
     * When false (Launcher root: Hub unified inbox, Active Frames, or App Grid), excludes the
     * full Home window so edge swipes belong cleanly to BB10 Flow & ViewPager2.
     */
    var allowSystemBackGesture: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                applySystemGestureExclusion()
            }
        }

    private val fullScreenExclusionRect = Rect()
    private val systemGestureExclusionList = listOf(fullScreenExclusionRect)

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        applySystemGestureExclusion()
    }

    private fun applySystemGestureExclusion() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (allowSystemBackGesture) {
            systemGestureExclusionRects = emptyList()
        } else {
            fullScreenExclusionRect.set(0, 0, w, h)
            systemGestureExclusionRects = systemGestureExclusionList
        }
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        val flow = homeFlowController
        // Keep DragLayerLayout eligible to intercept upward bottom-bezel swipes (e.g., exiting
        // BlackBerry Hub via bottom bezel where HubTimelineRecyclerView calls disallowIntercept on
        // ACTION_DOWN) while preserving child-level ViewPager2 disallowance for row swipes.
        if (disallowIntercept && flow != null && flow.isTrackingEdge && !flow.isIndicatorScrubbingNow()) {
            return
        }
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val splitDrag = splitDragController
        if (splitDrag != null && splitDrag.isSessionActive) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    splitDrag.handleTouchEvent(ev)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val cancelChild = MotionEvent.obtain(ev).apply {
                        action = MotionEvent.ACTION_CANCEL
                    }
                    try {
                        super.dispatchTouchEvent(cancelChild)
                    } finally {
                        cancelChild.recycle()
                    }
                    splitDrag.handleTouchEvent(ev)
                    return true
                }
            }
        }
        val controller = dragController
        if (controller != null && controller.isDragging) {
            val action = ev.actionMasked
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                super.dispatchTouchEvent(ev)
                controller.handleTouchEvent(ev)
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val splitDrag = splitDragController
        if (splitDrag != null && splitDrag.isSessionActive) {
            return true
        }
        val controller = dragController
        if (controller != null && controller.isDragging) {
            return true
        }
        val flow = homeFlowController
        if (flow != null && flow.onInterceptTouchEvent(ev)) {
            return true
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val controller = dragController
        if (controller != null && controller.isDragging) {
            return controller.handleTouchEvent(event)
        }
        val flow = homeFlowController
        if (flow != null && flow.isHandlingGesture) {
            return flow.onTouchEvent(event)
        }
        return super.onTouchEvent(event)
    }
}
