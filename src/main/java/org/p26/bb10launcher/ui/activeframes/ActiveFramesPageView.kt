/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R

/**
 * Page 1 (Center Home): BlackBerry 10 Active Frames container.
 *
 * Phase 1 provides the clean BB10 10.3 wallpaper-when-empty Home canvas and long-press menu hook.
 * Phase 2 populates this container with live ActivityTaskManager / TaskSnapshot cards in
 * Passport 10.3's dynamic 1-8 adaptive layout with vertical scroll for >8 tasks.
 */
class ActiveFramesPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var onWallpaperLongPress: (() -> Unit)? = null

    private val emptyHintView: TextView

    init {
        isLongClickable = true
        setOnLongClickListener {
            onWallpaperLongPress?.invoke()
            true
        }

        val d = resources.displayMetrics.density
        emptyHintView = TextView(context).apply {
            text = context.getString(R.string.page_active_frames_empty_hint)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_icon_label))
            textSize = 13f
            alpha = 0.0f // Pure unobstructed wallpaper by default (BB10 10.3 style)
            setShadowLayer(3f * d, 0f, 1.2f * d, ContextCompat.getColor(context, R.color.bb10_icon_label_shadow))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        addView(emptyHintView)
    }

    /** Returns number of active task frames (wired in Phase 2). */
    fun getActiveFrameCount(): Int = 0
}
