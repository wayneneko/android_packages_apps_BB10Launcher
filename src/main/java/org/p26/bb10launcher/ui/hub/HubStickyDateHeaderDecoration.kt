/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import kotlin.math.roundToInt

/**
 * Authentic BlackBerry 10 OS 10.3 pinned sticky date header decoration for the Hub timeline.
 *
 * Renders the active date section band flush at `y = 0` beneath the cerulean Hub header line,
 * smoothly pushing it upward as the next date header scrolls into `[0 .. stickyHeaderHeightPx]`,
 * and exposes hit-testing via [findTappedStickyCutoff] to trigger "Mark Prior Read".
 */
class HubStickyDateHeaderDecoration(
    private val context: Context,
    private val provider: HeaderProvider,
) : RecyclerView.ItemDecoration() {

    interface HeaderProvider {
        fun isHeader(position: Int): Boolean
        fun getHeaderLabelForPosition(position: Int): String?
        fun getHeaderCutoffTimestampForPosition(position: Int): Long
    }

    private val metrics = context.resources.displayMetrics
    private val density = metrics.density

    val stickyHeaderHeightPx: Int = (28f * density).roundToInt().coerceAtLeast(1)
    private val horizontalPaddingPx: Float = 14f * density

    private val bgPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val topBorderPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val bottomBorderPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, metrics)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        if (state.itemCount <= 0) return
        val itemCount = parent.adapter?.itemCount ?: state.itemCount
        val width = parent.width.toFloat()
        val height = parent.height.toFloat()
        if (itemCount <= 0 || parent.childCount <= 0 || width <= 0f || height <= 0f) return

        val layout = computeStickyLayout(parent, itemCount) ?: return
        val label = resolveHeaderLabel(layout.activePos, itemCount) ?: return

        bgPaint.color = ContextCompat.getColor(context, R.color.bb10_hub_section_bg)
        topBorderPaint.color = ContextCompat.getColor(context, R.color.bb10_hub_section_border_top)
        bottomBorderPaint.color = ContextCompat.getColor(context, R.color.bb10_hub_section_border_bottom)
        textPaint.color = ContextCompat.getColor(context, R.color.bb10_hub_section_text)

        val bandH = stickyHeaderHeightPx.toFloat()
        val top = layout.topY
        val bottom = top + bandH

        val saveCount = c.save()
        c.clipRect(0f, 0f, width, height)

        c.drawRect(0f, top, width, bottom, bgPaint)
        c.drawRect(0f, top, width, top + 1f, topBorderPaint)
        c.drawRect(0f, bottom - 2f, width, bottom, bottomBorderPaint)

        val maxTextWidth = (width - horizontalPaddingPx * 2f).coerceAtLeast(0f)
        val renderedText = if (maxTextWidth > 0f && textPaint.measureText(label) > maxTextWidth) {
            TextUtils.ellipsize(label, textPaint, maxTextWidth, TextUtils.TruncateAt.END).toString()
        } else {
            label
        }

        val fm = textPaint.fontMetrics
        val baseline = top + bandH * 0.5f - (fm.ascent + fm.descent) * 0.5f
        c.drawText(renderedText, horizontalPaddingPx, baseline, textPaint)

        c.restoreToCount(saveCount)
    }

    /**
     * Hit-tests whether a touch at `(x, y)` in [recyclerView] coordinates landed on the pinned
     * sticky date header band `[0 .. stickyHeaderHeightPx]`, returning `(cutoffTimestampMs, label)`
     * so `HubPageView` can offer "Mark Prior Read".
     */
    fun findTappedStickyCutoff(
        x: Float,
        y: Float,
        recyclerView: RecyclerView,
    ): Pair<Long, String>? {
        val bandH = stickyHeaderHeightPx.toFloat()
        if (y !in 0f..bandH) return null
        val width = recyclerView.width.toFloat()
        if (width > 0f && x !in 0f..width) return null

        val itemCount = recyclerView.adapter?.itemCount ?: 0
        if (itemCount <= 0 || recyclerView.childCount <= 0) return null

        val layout = computeStickyLayout(recyclerView, itemCount) ?: return null
        val stickyBottom = layout.topY + bandH
        val targetPos = if (y <= stickyBottom || layout.nextHeaderPos == RecyclerView.NO_POSITION) {
            layout.activePos
        } else {
            layout.nextHeaderPos
        }

        val label = resolveHeaderLabel(targetPos, itemCount) ?: return null
        val cutoffTimestampMs = resolveHeaderCutoff(targetPos, itemCount)
        if (cutoffTimestampMs <= 0L) return null
        return cutoffTimestampMs to label
    }

    private fun computeStickyLayout(recyclerView: RecyclerView, itemCount: Int): StickyLayout? {
        var topPos = RecyclerView.NO_POSITION
        var topChildTop = Int.MAX_VALUE

        val childCount = recyclerView.childCount
        for (i in 0 until childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val pos = recyclerView.getChildAdapterPosition(child)
            if (pos == RecyclerView.NO_POSITION || pos !in 0 until itemCount) continue

            val visualTop = child.top + child.translationY.roundToInt()
            val visualBottom = child.bottom + child.translationY.roundToInt()
            if (visualBottom <= 0) continue

            if (visualTop < topChildTop || (visualTop == topChildTop && pos < topPos)) {
                topChildTop = visualTop
                topPos = pos
            }
        }

        if (topPos == RecyclerView.NO_POSITION) return null

        val activePos = if (topChildTop > 0 && topPos > 0) {
            topPos - 1
        } else {
            topPos
        }

        val bandH = stickyHeaderHeightPx.toFloat()
        var nextHeaderPos = RecyclerView.NO_POSITION
        var nextHeaderTop = bandH

        for (i in 0 until childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val pos = recyclerView.getChildAdapterPosition(child)
            if (pos == RecyclerView.NO_POSITION || pos <= activePos || pos >= itemCount) continue
            if (!provider.isHeader(pos)) continue

            val visualTop = child.top + child.translationY
            if (visualTop > 0f && visualTop < nextHeaderTop) {
                nextHeaderTop = visualTop
                nextHeaderPos = pos
            }
        }

        val topY = if (nextHeaderPos != RecyclerView.NO_POSITION) {
            nextHeaderTop - bandH
        } else {
            0f
        }
        return StickyLayout(
            activePos = activePos,
            topY = topY,
            nextHeaderPos = nextHeaderPos,
        )
    }

    private fun resolveHeaderLabel(position: Int, itemCount: Int): String? {
        if (position !in 0 until itemCount) return null
        provider.getHeaderLabelForPosition(position)?.takeIf { it.isNotEmpty() }?.let { return it }
        for (p in position downTo 0) {
            if (provider.isHeader(p)) {
                return provider.getHeaderLabelForPosition(p)?.takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun resolveHeaderCutoff(position: Int, itemCount: Int): Long {
        if (position !in 0 until itemCount) return 0L
        val direct = provider.getHeaderCutoffTimestampForPosition(position)
        if (direct > 0L) return direct
        for (p in position downTo 0) {
            if (provider.isHeader(p)) {
                val fallback = provider.getHeaderCutoffTimestampForPosition(p)
                if (fallback > 0L) return fallback
            }
        }
        return 0L
    }

    private data class StickyLayout(
        val activePos: Int,
        val topY: Float,
        val nextHeaderPos: Int,
    )
}
