/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.ui.hub.HubTimelineAdapter
import org.p26.bb10launcher.util.IconLoader
import kotlin.math.roundToInt

/**
 * Lightweight, read-only BlackBerry Hub view pixel-aligned with [org.p26.bb10launcher.ui.hub.HubPageView].
 *
 * Shared between:
 * 1. In-launcher bottom-bezel Flow Peek/Drawer (stationary underlay beneath `ViewPager2`), and
 * 2. In-app QuickStep Hub Peek (`HubPeekService` off-screen `SurfaceControlViewHost`).
 */
class HubPeekContentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val d = resources.displayMetrics.density

    private val contentColumn: LinearLayout
    private val topBarSpacer: View
    private val recyclerView: RecyclerView
    private val emptyStateView: LinearLayout

    private var adapter: HubTimelineAdapter? = null
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var dimVeilAlpha: Int = 0

    private val dimVeilPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    init {
        setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bg))

        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        addView(contentColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 1. Exact top spacer matching the Peek solid charcoal Date bar (`topInsetPx + 26dp`).
        //    Matches real BB10 OS 10.3 (Video 2 `00:08` & Video 3 `00:23`): during Peek/Drawer the
        //    dark Date bar cleanly replaces the Hub title bar, followed directly by the cerulean
        //    hairline and live timeline with zero half-clipped header glyphs.
        topBarSpacer = View(context).apply {
            setBackgroundColor(0xFF1E2024.toInt())
        }
        contentColumn.addView(
            topBarSpacer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (PEEK_DATE_ROW_DP * d).toInt(),
            ),
        )

        // 2. Signature 2dp BB10 cerulean hairline directly beneath the Peek Date bar
        val accentLine = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_accent))
        }
        contentColumn.addView(
            accentLine,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (2 * d).toInt()),
        )

        // 3. Timeline container
        val timelineContainer = FrameLayout(context)
        recyclerView = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            itemAnimator = null
            overScrollMode = OVER_SCROLL_NEVER
            clipToPadding = false
            isNestedScrollingEnabled = false
        }
        timelineContainer.addView(
            recyclerView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        emptyStateView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((28 * d).toInt(), (24 * d).toInt(), (28 * d).toInt(), (24 * d).toInt())
            visibility = GONE
        }
        val emptyIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_hub_large)
            alpha = 0.35f
            layoutParams = LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()).apply {
                bottomMargin = (10 * d).toInt()
            }
        }
        val emptyTitle = TextView(context).apply {
            text = context.getString(R.string.hub_empty_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val emptySub = TextView(context).apply {
            text = context.getString(R.string.hub_empty_subtitle)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(0, (4 * d).toInt(), 0, 0)
        }
        emptyStateView.addView(emptyIcon)
        emptyStateView.addView(emptyTitle)
        emptyStateView.addView(emptySub)
        timelineContainer.addView(
            emptyStateView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        contentColumn.addView(
            timelineContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )
    }

    fun configure(iconLoader: IconLoader) {
        if (adapter != null) return
        val readOnlyListener = object : HubTimelineAdapter.RowListener {
            override fun onItemClicked(item: HubItem) = Unit
            override fun onItemLongClicked(item: HubItem) = Unit
            override fun onInlineReplyClicked(item: HubItem) = Unit
        }
        adapter = HubTimelineAdapter(context, iconLoader, readOnlyListener).also {
            recyclerView.adapter = it
        }
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        topInsetPx = topInset.coerceAtLeast(0)
        bottomInsetPx = bottomInset.coerceAtLeast(0)
        val targetSpacerH = topInsetPx + (PEEK_DATE_ROW_DP * d).toInt()
        val lp = topBarSpacer.layoutParams
        if (lp != null && lp.height != targetSpacerH) {
            lp.height = targetSpacerH
            topBarSpacer.layoutParams = lp
        }
        recyclerView.setPadding(0, 0, 0, bottomInsetPx + (12 * d).toInt())
    }

    fun bindState(state: HubUiState) {
        val items = state.peekItems.ifEmpty { state.items.take(30) }
        adapter?.submitHubItems(context, items)
        if (items.isEmpty()) {
            emptyStateView.visibility = VISIBLE
            recyclerView.visibility = GONE
        } else {
            emptyStateView.visibility = GONE
            recyclerView.visibility = VISIBLE
        }
    }

    /**
     * Applies progressive depth veil while uncovering Hub (e.g. 0.35 -> 0.0 as reveal grows).
     */
    fun setDimFraction(fraction: Float) {
        val next = (fraction.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        if (next != dimVeilAlpha) {
            dimVeilAlpha = next
            invalidate()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (dimVeilAlpha > 0) {
            dimVeilPaint.alpha = dimVeilAlpha
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimVeilPaint)
        }
    }

    companion object {
        const val PEEK_DATE_ROW_DP = 26f
    }
}
