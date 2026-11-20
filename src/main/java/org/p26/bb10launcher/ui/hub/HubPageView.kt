/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R

/**
 * Page 0 (left of Active Frames): Native BlackBerry Hub surface.
 *
 * Phase 1 establishes the BB10 visual container & header hierarchy.
 * Phase 3 connects the live NotificationListenerService + SMS/CallLog/Calendar timeline,
 * category color bars, pull-down agenda, quick reply, and Splat badge sync.
 */
class HubPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    init {
        orientation = VERTICAL
        setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bg))
        val d = resources.displayMetrics.density

        // BB10 Hub top bar
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            setPadding((16 * d).toInt(), (14 * d).toInt(), (16 * d).toInt(), (14 * d).toInt())
        }

        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_hub_large)
            layoutParams = LayoutParams((26 * d).toInt(), (26 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        }

        val title = TextView(context).apply {
            text = context.getString(R.string.page_hub_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            textSize = 18f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        header.addView(icon)
        header.addView(title)
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Crisp BB10 cerulean accent hairline under header
        val accentLine = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_accent))
        }
        addView(accentLine, LayoutParams(LayoutParams.MATCH_PARENT, (2 * d).toInt()))

        // Body placeholder for Phase 3 timeline
        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding((28 * d).toInt(), (24 * d).toInt(), (28 * d).toInt(), (24 * d).toInt())
        }

        val hint = TextView(context).apply {
            text = context.getString(R.string.page_hub_phase_hint)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            textSize = 14f
            gravity = Gravity.CENTER
            setLineSpacing(4f * d, 1f)
        }
        body.addView(hint)
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }
}
