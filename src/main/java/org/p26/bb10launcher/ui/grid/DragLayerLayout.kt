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
 * whenever an icon or folder is being dragged across pages.
 */
class DragLayerLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var dragController: DragController? = null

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
