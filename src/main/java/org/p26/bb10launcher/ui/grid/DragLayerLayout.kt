/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.grid

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout

/**
 * Root container for LauncherActivity that hands touch ownership cleanly to [DragController]
 * whenever an icon or folder is being dragged across pages, including when the user holds still
 * to enter drag and lifts without an intervening ACTION_MOVE.
 */
class DragLayerLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var dragController: DragController? = null

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val controller = dragController
        if (controller != null && controller.isDragging) {
            val action = ev.actionMasked
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                // Dispatch child cancellation cleanly first, then always finalize DragController
                // (ViewGroup.dispatchTouchEvent drops onTouchEvent(ACTION_UP) when intercepting
                // on the UP event itself after a stationary long-press).
                super.dispatchTouchEvent(ev)
                controller.handleTouchEvent(ev)
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val controller = dragController
        if (controller != null && controller.isDragging) {
            return true
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val controller = dragController
        if (controller != null && controller.isDragging) {
            return controller.handleTouchEvent(event)
        }
        return super.onTouchEvent(event)
    }
}
