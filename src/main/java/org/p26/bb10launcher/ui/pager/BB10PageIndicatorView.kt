/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.pager

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import kotlin.math.min

/**
 * Iconic BlackBerry 10.3 bottom page indicator:
 *   [Envelope (Hub)]  [House (Active Frames)]  [1 / •]  [2 / •]  ...
 *
 * Highlights the active slot:
 *   - Page 0: bright envelope (with red dot when unread)
 *   - Page 1: bright filled house
 *   - Page 2+: bright white circle with dark page number (1, 2, 3...)
 *
 * Supports both tap-to-jump and horizontal finger scrub across indicators.
 */
class BB10PageIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onPageSelectedListener: ((pageIndex: Int) -> Unit)? = null

    private var totalPages: Int = 3 // [Hub, ActiveFrames, GridPage1]
    private var currentPage: Int = PAGE_ACTIVE_FRAMES
    private var hubHasUnread: Boolean = false
    private var lastScrubbedPage: Int = -1

    private val density = resources.displayMetrics.density
    private val slotSpacingMax = 24f * density
    private val activeCircleRadius = 8.5f * density
    private val dotRadius = 3.2f * density

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_indicator_active_fill)
        style = Paint.Style.FILL
    }

    private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_indicator_inactive)
        style = Paint.Style.FILL
    }

    private val activeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_indicator_active_fill)
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val inactiveStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_indicator_inactive)
        style = Paint.Style.STROKE
        strokeWidth = 1.3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_indicator_active_text)
        textSize = 10.5f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val unreadDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_splat_red)
        style = Paint.Style.FILL
    }

    private val tempRect = RectF()
    private val tempPath = Path()

    fun setPageState(total: Int, current: Int) {
        val safeTotal = total.coerceAtLeast(3)
        val safeCurrent = current.coerceIn(0, safeTotal - 1)
        if (totalPages != safeTotal || currentPage != safeCurrent) {
            totalPages = safeTotal
            currentPage = safeCurrent
            invalidate()
        }
    }

    fun setHubUnread(hasUnread: Boolean) {
        if (hubHasUnread != hasUnread) {
            hubHasUnread = hasUnread
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (totalPages <= 0 || width <= 0 || height <= 0) return

        val availWidth = (width - paddingLeft - paddingRight).toFloat()
        val spacing = if (totalPages > 1) {
            min(slotSpacingMax, (availWidth - 20f * density) / (totalPages - 1))
        } else {
            slotSpacingMax
        }
        val contentWidth = spacing * (totalPages - 1)
        val startX = paddingLeft + (availWidth - contentWidth) / 2f
        val cy = height / 2f

        for (i in 0 until totalPages) {
            val cx = startX + i * spacing
            val isActive = (i == currentPage)
            when (i) {
                PAGE_HUB -> drawEnvelopeIcon(canvas, cx, cy, isActive)
                PAGE_ACTIVE_FRAMES -> drawHomeIcon(canvas, cx, cy, isActive)
                else -> drawGridDotOrNumber(canvas, cx, cy, i - PAGE_FIRST_GRID + 1, isActive)
            }
        }
    }

    private fun drawEnvelopeIcon(canvas: Canvas, cx: Float, cy: Float, active: Boolean) {
        val halfW = if (active) 7.5f * density else 6.0f * density
        val halfH = if (active) 5.5f * density else 4.4f * density
        val r = 1.3f * density
        tempRect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)

        if (active) {
            canvas.drawRoundRect(tempRect, r, r, activePaint)
            // Dark V flap cut line inside filled envelope
            val flapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ContextCompat.getColor(context, R.color.bb10_indicator_active_text)
                style = Paint.Style.STROKE
                strokeWidth = 1.4f * density
                strokeJoin = Paint.Join.ROUND
            }
            tempPath.reset()
            tempPath.moveTo(cx - halfW + 1f * density, cy - halfH + 1f * density)
            tempPath.lineTo(cx, cy + 0.8f * density)
            tempPath.lineTo(cx + halfW - 1f * density, cy - halfH + 1f * density)
            canvas.drawPath(tempPath, flapPaint)
        } else {
            canvas.drawRoundRect(tempRect, r, r, inactiveStrokePaint)
            tempPath.reset()
            tempPath.moveTo(cx - halfW, cy - halfH + 0.5f * density)
            tempPath.lineTo(cx, cy + 0.8f * density)
            tempPath.lineTo(cx + halfW, cy - halfH + 0.5f * density)
            canvas.drawPath(tempPath, inactiveStrokePaint)
        }

        if (hubHasUnread) {
            canvas.drawCircle(cx + halfW, cy - halfH, 2.8f * density, unreadDotPaint)
        }
    }

    private fun drawHomeIcon(canvas: Canvas, cx: Float, cy: Float, active: Boolean) {
        val halfW = if (active) 7.2f * density else 5.8f * density
        val halfH = if (active) 6.6f * density else 5.3f * density
        val roofY = cy - 0.6f * density

        tempPath.reset()
        tempPath.moveTo(cx, cy - halfH)
        tempPath.lineTo(cx + halfW, roofY)
        tempPath.lineTo(cx + halfW * 0.72f, roofY)
        tempPath.lineTo(cx + halfW * 0.72f, cy + halfH)
        tempPath.lineTo(cx - halfW * 0.72f, cy + halfH)
        tempPath.lineTo(cx - halfW * 0.72f, roofY)
        tempPath.lineTo(cx - halfW, roofY)
        tempPath.close()

        if (active) {
            canvas.drawPath(tempPath, activePaint)
            // Small dark doorway cutout
            val doorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ContextCompat.getColor(context, R.color.bb10_indicator_active_text)
                style = Paint.Style.FILL
            }
            val dw = halfW * 0.25f
            val dh = halfH * 0.5f
            canvas.drawRect(cx - dw, cy + halfH - dh, cx + dw, cy + halfH, doorPaint)
        } else {
            canvas.drawPath(tempPath, inactiveStrokePaint)
        }
    }

    private fun drawGridDotOrNumber(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        gridNumber: Int,
        active: Boolean,
    ) {
        if (active) {
            canvas.drawCircle(cx, cy, activeCircleRadius, activePaint)
            val fm = numberPaint.fontMetrics
            val baseline = cy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(gridNumber.toString(), cx, baseline, numberPaint)
        } else {
            canvas.drawCircle(cx, cy, dotRadius, inactivePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastScrubbedPage = -1
                handleTouchAtX(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                handleTouchAtX(event.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                lastScrubbedPage = -1
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleTouchAtX(x: Float) {
        if (totalPages <= 0 || width <= 0) return
        val availWidth = (width - paddingLeft - paddingRight).toFloat()
        val spacing = if (totalPages > 1) {
            min(slotSpacingMax, (availWidth - 20f * density) / (totalPages - 1))
        } else {
            slotSpacingMax
        }
        val contentWidth = spacing * (totalPages - 1)
        val startX = paddingLeft + (availWidth - contentWidth) / 2f
        val idx = if (spacing > 0f) {
            kotlin.math.round((x - startX) / spacing).toInt().coerceIn(0, totalPages - 1)
        } else {
            0
        }
        if (idx != lastScrubbedPage) {
            lastScrubbedPage = idx
            if (idx != currentPage) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onPageSelectedListener?.invoke(idx)
            }
        }
    }

    companion object {
        const val PAGE_HUB = 0
        const val PAGE_ACTIVE_FRAMES = 1
        const val PAGE_FIRST_GRID = 2
    }
}
