/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.pager

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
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
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.round

/**
 * 1:1 BlackBerry 10.3 (Passport) bottom 3-zone page indicator:
 *   [Envelope (Hub)]   [House (Active Frames)]   [1 / •]   [•]   [•]
 *
 * Authentic BB10 10.3 visual details:
 * - Every slot (active AND inactive) is crisp solid pure white (#FFFFFF) with a tight dark
 *   contour/shadow so every glyph remains razor-sharp on any bright or dark wallpaper.
 * - Active state is communicated by smooth size morphing & internal detail:
 *     * Page 0 (Hub): solid white envelope with dark V-flap cut; scales larger when active
 *       (+ optional red/white '*' splat dot when Hub has unread items).
 *     * Page 1 (Active Frames): solid white pentagonal no-eave BB10 house with centered dark
 *       doorway notch; scales larger when active.
 *     * Page 2+ (App Grid): solid white outlined dots that smoothly expand into a larger solid
 *       white circle containing the dark page numeral (1, 2, 3...) when active.
 * - Supports live scroll interpolation via [setScrollProgress], plus tap & horizontal scrub.
 */
class BB10PageIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onPageSelectedListener: ((pageIndex: Int) -> Unit)? = null

    private var totalPages: Int = 3
    private var currentPage: Int = PAGE_ACTIVE_FRAMES
    private var scrollPosition: Float = PAGE_ACTIVE_FRAMES.toFloat()
    private var hubHasUnread: Boolean = false
    private var lastScrubbedPage: Int = -1

    private val d = resources.displayMetrics.density
    private val slotSpacingMax = 30f * d

    // Pure solid white fill for all BB10 glyphs
    private val whiteFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    // Crisp thin dark contour around every white glyph (exact BB10 10.3 look)
    private val contourStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA000000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * d
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    // Dark V-flap & doorway cutouts inside white glyphs
    private val cutoutStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC16181D.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * d
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val cutoutFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC16181D.toInt()
        style = Paint.Style.FILL
    }

    // Bold condensed-feeling dark numeral inside active page circle
    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF16181D.toInt()
        textSize = 11.5f * d
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val unreadSplatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_splat_red)
        style = Paint.Style.FILL
    }

    private val tempRect = RectF()
    private val tempPath = Path()

    init {
        // Software-free crisp shadow via explicit contour stroke + subtle drop shadow
        whiteFillPaint.setShadowLayer(1.6f * d, 0f, 0.8f * d, 0x80000000.toInt())
    }

    fun setPageState(total: Int, current: Int) {
        val safeTotal = total.coerceAtLeast(3)
        val safeCurrent = current.coerceIn(0, safeTotal - 1)
        totalPages = safeTotal
        currentPage = safeCurrent
        scrollPosition = safeCurrent.toFloat()
        invalidate()
    }

    fun setScrollProgress(position: Int, positionOffset: Float) {
        val pos = (position + positionOffset).coerceIn(0f, (totalPages - 1).coerceAtLeast(0).toFloat())
        if (abs(pos - scrollPosition) > 0.001f) {
            scrollPosition = pos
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
            min(slotSpacingMax, (availWidth - 24f * d) / (totalPages - 1))
        } else {
            slotSpacingMax
        }
        val contentWidth = spacing * (totalPages - 1)
        val startX = paddingLeft + (availWidth - contentWidth) / 2f
        val cy = height / 2f

        for (i in 0 until totalPages) {
            val cx = startX + i * spacing
            val focus = (1f - abs(scrollPosition - i)).coerceIn(0f, 1f)
            when (i) {
                PAGE_HUB -> drawBB10Envelope(canvas, cx, cy, focus)
                PAGE_ACTIVE_FRAMES -> drawBB10House(canvas, cx, cy, focus)
                else -> drawBB10GridDot(canvas, cx, cy, i - PAGE_FIRST_GRID + 1, focus)
            }
        }
    }

    /**
     * Exact BB10 10.3 Hub envelope: solid pure white rounded rectangle with a crisp dark V-flap
     * cut from top-left to center to top-right, scaling smoothly when active.
     */
    private fun drawBB10Envelope(canvas: Canvas, cx: Float, cy: Float, focus: Float) {
        val halfW = lerp(5.4f * d, 8.2f * d, focus)
        val halfH = lerp(3.9f * d, 5.9f * d, focus)
        val corner = 1.0f * d

        tempRect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        canvas.drawRoundRect(tempRect, corner, corner, whiteFillPaint)
        canvas.drawRoundRect(tempRect, corner, corner, contourStrokePaint)

        // Crisp V-shaped envelope flap crease
        cutoutStrokePaint.strokeWidth = lerp(1.1f * d, 1.45f * d, focus)
        tempPath.reset()
        tempPath.moveTo(cx - halfW + 0.8f * d, cy - halfH + 0.7f * d)
        tempPath.lineTo(cx, cy + halfH * 0.12f)
        tempPath.lineTo(cx + halfW - 0.8f * d, cy - halfH + 0.7f * d)
        canvas.drawPath(tempPath, cutoutStrokePaint)

        if (hubHasUnread) {
            val r = 2.9f * d
            canvas.drawCircle(cx + halfW + 0.5f * d, cy - halfH - 0.5f * d, r, unreadSplatPaint)
        }
    }

    /**
     * Exact BB10 10.3 Active Frames house: solid pure white sleek pentagonal house (no wide eaves)
     * with a crisp dark doorway cutout at bottom center; grows dramatically when active.
     */
    private fun drawBB10House(canvas: Canvas, cx: Float, cy: Float, focus: Float) {
        val halfW = lerp(5.2f * d, 7.6f * d, focus)
        val halfH = lerp(5.4f * d, 8.0f * d, focus)
        val roofSideY = cy - halfH * 0.16f

        tempPath.reset()
        tempPath.moveTo(cx, cy - halfH)                  // Roof apex
        tempPath.lineTo(cx + halfW, roofSideY)           // Right shoulder
        tempPath.lineTo(cx + halfW, cy + halfH)          // Bottom-right
        tempPath.lineTo(cx - halfW, cy + halfH)          // Bottom-left
        tempPath.lineTo(cx - halfW, roofSideY)           // Left shoulder
        tempPath.close()

        canvas.drawPath(tempPath, whiteFillPaint)
        canvas.drawPath(tempPath, contourStrokePaint)

        // Crisp dark centered doorway cutout at bottom edge
        val doorHalfW = halfW * 0.28f
        val doorHeight = halfH * 0.62f
        val doorCorner = doorHalfW * 0.55f
        tempRect.set(
            cx - doorHalfW,
            cy + halfH - doorHeight,
            cx + doorHalfW,
            cy + halfH + 0.4f * d,
        )
        canvas.drawRoundRect(tempRect, doorCorner, doorCorner, cutoutFillPaint)
    }

    /**
     * Exact BB10 10.3 App Grid dot -> active numbered white circle (①, ②, ③...):
     * Inactive dots are solid pure white with a tight dark contour; active slot expands smoothly
     * into a crisp solid white circle with dark condensed page numeral inside.
     */
    private fun drawBB10GridDot(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        gridNumber: Int,
        focus: Float,
    ) {
        val radius = lerp(4.0f * d, 9.4f * d, focus)
        canvas.drawCircle(cx, cy, radius, whiteFillPaint)
        canvas.drawCircle(cx, cy, radius, contourStrokePaint)

        if (focus > 0.35f) {
            val alpha = (((focus - 0.35f) / 0.65f) * 255f).toInt().coerceIn(0, 255)
            numberPaint.alpha = alpha
            numberPaint.textSize = lerp(9.5f * d, 11.8f * d, focus)
            val fm = numberPaint.fontMetrics
            val baseline = cy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(gridNumber.toString(), cx, baseline, numberPaint)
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
            min(slotSpacingMax, (availWidth - 24f * d) / (totalPages - 1))
        } else {
            slotSpacingMax
        }
        val contentWidth = spacing * (totalPages - 1)
        val startX = paddingLeft + (availWidth - contentWidth) / 2f
        val idx = if (spacing > 0f) {
            round((x - startX) / spacing).toInt().coerceIn(0, totalPages - 1)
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

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    companion object {
        const val PAGE_HUB = 0
        const val PAGE_ACTIVE_FRAMES = 1
        const val PAGE_FIRST_GRID = 2
    }
}
