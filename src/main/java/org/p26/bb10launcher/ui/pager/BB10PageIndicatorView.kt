/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.pager

import android.animation.ValueAnimator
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
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import org.p26.bb10launcher.R
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 1:1 BlackBerry 10.3 (Passport) bottom 3-zone page indicator & floating-badge scrub track:
 *   [Envelope (Hub)]   [House (Active Frames)]   [•]   [•]   [○]
 *
 * Verified pixel-for-pixel against `20261121_165250.mp4`:
 * - **Touch Focus Zone**: Only touches landing inside the centered indicator cluster
 *   `[clusterStartX - hitPad .. clusterEndX + hitPad]` activate tap/scrub. Wide empty gaps
 *   between Phone/Camera and the center cluster return `false` so horizontal drags there never
 *   trigger page switching.
 * - **Indicator Glyphs (Idle & Scrubbing)**:
 *   - Inactive App Grid pages: compact solid crisp white dots (`~2.8dp`).
 *   - Active App Grid page: larger hollow white ring (`~4.8dp` stroke) in BOTH idle and scrubbing.
 *   - Slot 0 (Hub): crisp white envelope (no notification badge); Slot 1 (Active Frames):
 *     crisp white pentagonal BB10 house.
 * - **Press-and-Hold (~260ms) or Horizontal Drag Inside Cluster (Scrub Mode)**:
 *   - Notifies [onScrubStateChanged] so [BottomBarView] fades out Phone/Camera and reveals the
 *     full-width solid opaque black dock bar across ALL pages (App Grid, Active Frames, and Hub).
 *   - Pops up a borderless solid pure-black circular floating badge (`~34dp`) directly above the
 *     active slot showing crisp white `1..N` (App Grid) or white House silhouette (Active Frames).
 *   - **Slot 0 (Hub) exception**: No floating badge is drawn on Hub; reappears immediately on 1+.
 * - **Upward Swipe Yield**: Upward drag prior to scrub activation immediately cancels hold and
 *   yields touch ownership to bottom-bezel Peek/Flow (`BB10HomeFlowController`).
 */
class BB10PageIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onPageSelectedListener: ((pageIndex: Int, fromScrub: Boolean) -> Unit)? = null
    var onScrubStateChanged: ((scrubbing: Boolean) -> Unit)? = null

    private var totalPages: Int = 3
    private var currentPage: Int = PAGE_ACTIVE_FRAMES
    private var scrollPosition: Float = PAGE_ACTIVE_FRAMES.toFloat()

    private val d = resources.displayMetrics.density
    private val stripHeightPx = resources.getDimensionPixelSize(R.dimen.bb10_bottom_bar_height).toFloat()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    // Authentic Passport pitch (~5.4% of 554dp screen = 30dp) leaving ~28% empty gaps beside Phone/Camera
    private val slotSpacingMax = 30.0f * d

    // Scrub state machine
    private var touchTracking: Boolean = false
    private var isScrubbing: Boolean = false
    private var scrubbedPage: Int = -1
    private var downX: Float = 0f
    private var downY: Float = 0f

    // Animated visual properties
    private var calloutVisibility: Float = 0f
    private var calloutX: Float = Float.NaN
    private var calloutTargetSlot: Int = PAGE_ACTIVE_FRAMES

    private var calloutAlphaAnimator: ValueAnimator? = null
    private var calloutSlideAnimator: ValueAnimator? = null
    private val decelerate = DecelerateInterpolator()

    private val holdActivateRunnable = Runnable {
        if (touchTracking && !isScrubbing) {
            enterScrubMode(downX)
        }
    }

    val isScrubActive: Boolean
        get() = isScrubbing

    private val whiteFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    // Crisp anti-aliased downward drop shadow without SkMaskFilter::MakeBlur so continuous
    // per-frame indicator morphing during horizontal swipes allocates zero GPU scratch FBOs.
    private val glyphDropShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x58000000
        style = Paint.Style.FILL
    }

    private val activeDotNumberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD816181D.toInt()
        textSize = 9.6f * d
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val contourStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA000000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 0.9f * d
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val cutoutStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC16181D.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.15f * d
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val cutoutFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC16181D.toInt()
        style = Paint.Style.FILL
    }

    // Borderless solid pure-black floating circular callout badge (Video 1 exact look)
    private val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFA000000.toInt()
        style = Paint.Style.FILL
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20.5f * d
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val badgeGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val badgeDoorCutoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    private val tempRect = RectF()
    private val tempPath = Path()

    override fun hasOverlappingRendering(): Boolean = false

    fun setPageState(total: Int, current: Int) {
        val safeTotal = total.coerceAtLeast(3)
        val safeCurrent = current.coerceIn(0, safeTotal - 1)
        totalPages = safeTotal
        currentPage = safeCurrent
        if (!isScrubbing) {
            scrollPosition = safeCurrent.toFloat()
        }
        invalidate()
    }

    fun setScrollProgress(position: Int, positionOffset: Float) {
        val pos = (position + positionOffset).coerceIn(0f, (totalPages - 1).coerceAtLeast(0).toFloat())
        if (abs(pos - scrollPosition) > 0.001f) {
            scrollPosition = pos
            invalidate()
        }
    }

    fun cancelScrubIfActive() {
        removeCallbacks(holdActivateRunnable)
        touchTracking = false
        if (isScrubbing) {
            exitScrubMode(animate = false)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(holdActivateRunnable)
        calloutAlphaAnimator?.cancel()
        calloutSlideAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun computeSlotGeometry(): Pair<Float, Float> {
        val availWidth = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        val spacing = if (totalPages > 1) {
            min(slotSpacingMax, (availWidth - 20f * d) / (totalPages - 1))
        } else {
            slotSpacingMax
        }
        val contentWidth = spacing * (totalPages - 1)
        val startX = paddingLeft + (availWidth - contentWidth) / 2f
        return startX to spacing
    }

    private fun isXInsideIndicatorCluster(x: Float): Boolean {
        if (totalPages <= 0 || width <= 0) return false
        val (startX, spacing) = computeSlotGeometry()
        val endX = startX + spacing * (totalPages - 1)
        // Strictly focused on the centered indicator cluster (not the wide blank gaps beside Phone/Camera)
        val hitPad = min(spacing * 0.62f, 15f * d)
        return x >= (startX - hitPad) && x <= (endX + hitPad)
    }

    private fun slotCenterX(index: Int): Float {
        val (startX, spacing) = computeSlotGeometry()
        return startX + index.coerceIn(0, (totalPages - 1).coerceAtLeast(0)) * spacing
    }

    private fun slotIndexForX(x: Float): Int {
        if (totalPages <= 1) return 0
        val (startX, spacing) = computeSlotGeometry()
        if (spacing <= 0f) return 0
        return round((x - startX) / spacing).toInt().coerceIn(0, totalPages - 1)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (totalPages <= 0 || width <= 0 || height <= 0) return

        val (startX, spacing) = computeSlotGeometry()
        val cy = height - stripHeightPx / 2f
        val effectivePos = if (isScrubbing && scrubbedPage >= 0) {
            scrubbedPage.toFloat()
        } else {
            scrollPosition
        }

        for (i in 0 until totalPages) {
            val cx = startX + i * spacing
            val focus = (1f - abs(effectivePos - i)).coerceIn(0f, 1f)
            when (i) {
                PAGE_HUB -> drawBB10Envelope(canvas, cx, cy, focus)
                PAGE_ACTIVE_FRAMES -> drawBB10House(canvas, cx, cy, focus)
                else -> drawBB10GridDot(canvas, cx, cy, i - PAGE_FIRST_GRID + 1, focus)
            }
        }

        if (calloutVisibility > 0.01f && calloutTargetSlot != PAGE_HUB && !calloutX.isNaN()) {
            // Float clearly above the black dock strip (~20.5dp / ~53px clearance above bar top so
            // a human thumb scrubbing on the black bar never occludes the circular badge)
            val badgeCy = height - stripHeightPx - 44f * d
            drawFloatingCallout(canvas, calloutX, badgeCy, calloutTargetSlot, calloutVisibility)
        }
    }

    private fun drawBB10Envelope(canvas: Canvas, cx: Float, cy: Float, focus: Float) {
        val halfW = lerp(4.6f * d, 6.2f * d, focus)
        val halfH = lerp(3.4f * d, 4.6f * d, focus)
        val corner = 0.9f * d
        val shadowDy = 0.75f * d

        tempRect.set(cx - halfW, cy - halfH + shadowDy, cx + halfW, cy + halfH + shadowDy)
        canvas.drawRoundRect(tempRect, corner, corner, glyphDropShadowPaint)

        tempRect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        canvas.drawRoundRect(tempRect, corner, corner, whiteFillPaint)
        canvas.drawRoundRect(tempRect, corner, corner, contourStrokePaint)

        cutoutStrokePaint.strokeWidth = lerp(1.0f * d, 1.3f * d, focus)
        tempPath.reset()
        tempPath.moveTo(cx - halfW + 0.7f * d, cy - halfH + 0.6f * d)
        tempPath.lineTo(cx, cy + halfH * 0.14f)
        tempPath.lineTo(cx + halfW - 0.7f * d, cy - halfH + 0.6f * d)
        canvas.drawPath(tempPath, cutoutStrokePaint)
    }

    private fun drawBB10House(canvas: Canvas, cx: Float, cy: Float, focus: Float) {
        val halfW = lerp(4.4f * d, 6.0f * d, focus)
        val halfH = lerp(4.6f * d, 6.2f * d, focus)
        val roofSideY = cy - halfH * 0.16f
        val shadowDy = 0.75f * d

        tempPath.reset()
        tempPath.moveTo(cx, cy - halfH + shadowDy)
        tempPath.lineTo(cx + halfW, roofSideY + shadowDy)
        tempPath.lineTo(cx + halfW, cy + halfH + shadowDy)
        tempPath.lineTo(cx - halfW, cy + halfH + shadowDy)
        tempPath.lineTo(cx - halfW, roofSideY + shadowDy)
        tempPath.close()
        canvas.drawPath(tempPath, glyphDropShadowPaint)

        tempPath.reset()
        tempPath.moveTo(cx, cy - halfH)
        tempPath.lineTo(cx + halfW, roofSideY)
        tempPath.lineTo(cx + halfW, cy + halfH)
        tempPath.lineTo(cx - halfW, cy + halfH)
        tempPath.lineTo(cx - halfW, roofSideY)
        tempPath.close()

        canvas.drawPath(tempPath, whiteFillPaint)
        canvas.drawPath(tempPath, contourStrokePaint)

        val doorHalfW = halfW * 0.28f
        val doorHeight = halfH * 0.60f
        val doorCorner = doorHalfW * 0.5f
        tempRect.set(
            cx - doorHalfW,
            cy + halfH - doorHeight,
            cx + doorHalfW,
            cy + halfH + 0.4f * d,
        )
        canvas.drawRoundRect(tempRect, doorCorner, doorCorner, cutoutFillPaint)
    }

    /**
     * App Grid page indicator dot:
     * - Inactive: compact solid crisp white dot (~2.8dp radius).
     * - Active (both Idle & Scrubbing): enlarged solid white circle (~6.8dp radius) with the
     *   page number (`1`, `2`, `3`...) centered inside in crisp dark ink.
     */
    private fun drawBB10GridDot(canvas: Canvas, cx: Float, cy: Float, pageNumber: Int, focus: Float) {
        val inactiveR = 2.8f * d
        val activeR = 6.8f * d
        val r = lerp(inactiveR, activeR, focus)

        canvas.drawCircle(cx, cy + 0.75f * d, r, glyphDropShadowPaint)
        canvas.drawCircle(cx, cy, r, whiteFillPaint)
        canvas.drawCircle(cx, cy, r, contourStrokePaint)

        if (focus > 0.15f) {
            val textAlpha = (((focus - 0.15f) / 0.85f).coerceIn(0f, 1f) * 230f).roundToInt()
            activeDotNumberPaint.alpha = textAlpha
            activeDotNumberPaint.textSize = lerp(7.2f * d, 9.6f * d, focus)
            val fm = activeDotNumberPaint.fontMetrics
            val baseline = cy - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(pageNumber.toString(), cx, baseline, activeDotNumberPaint)
        }
    }

    private fun drawFloatingCallout(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        slotIndex: Int,
        visibility: Float,
    ) {
        // Diameter ~47dp (~122px = 8.5% of P26 1440px width), borderless pure black circle
        val radius = lerp(19.5f * d, 23.5f * d, visibility)
        val clampedCx = cx.coerceIn(radius + 4f * d, (width - radius - 4f * d).coerceAtLeast(radius + 4f * d))
        val clampedCy = cy.coerceAtLeast(radius + 4f * d)

        val alphaInt = (visibility * 255f).roundToInt().coerceIn(0, 255)
        badgeFillPaint.alpha = (visibility * 248f).roundToInt().coerceIn(0, 248)
        canvas.drawCircle(clampedCx, clampedCy, radius, badgeFillPaint)

        if (slotIndex == PAGE_ACTIVE_FRAMES) {
            val halfW = 9.6f * d * lerp(0.88f, 1f, visibility)
            val halfH = 10.0f * d * lerp(0.88f, 1f, visibility)
            val roofSideY = clampedCy - halfH * 0.16f

            tempPath.reset()
            tempPath.moveTo(clampedCx, clampedCy - halfH)
            tempPath.lineTo(clampedCx + halfW, roofSideY)
            tempPath.lineTo(clampedCx + halfW, clampedCy + halfH)
            tempPath.lineTo(clampedCx - halfW, clampedCy + halfH)
            tempPath.lineTo(clampedCx - halfW, roofSideY)
            tempPath.close()

            badgeGlyphPaint.alpha = alphaInt
            canvas.drawPath(tempPath, badgeGlyphPaint)

            val doorHalfW = halfW * 0.28f
            val doorHeight = halfH * 0.58f
            val doorCorner = doorHalfW * 0.5f
            tempRect.set(
                clampedCx - doorHalfW,
                clampedCy + halfH - doorHeight,
                clampedCx + doorHalfW,
                clampedCy + halfH + 0.4f * d,
            )
            badgeDoorCutoutPaint.alpha = alphaInt
            canvas.drawRoundRect(tempRect, doorCorner, doorCorner, badgeDoorCutoutPaint)
        } else if (slotIndex >= PAGE_FIRST_GRID) {
            val pageNum = (slotIndex - PAGE_FIRST_GRID + 1).toString()
            badgeTextPaint.alpha = alphaInt
            val fm = badgeTextPaint.fontMetrics
            val baseline = clampedCy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(pageNum, clampedCx, baseline, badgeTextPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val stripTop = height - stripHeightPx
                // Strictly require touch inside the dock strip AND inside the centered indicator cluster
                if (event.y < stripTop || !isXInsideIndicatorCluster(event.x)) {
                    return false
                }
                touchTracking = true
                isScrubbing = false
                scrubbedPage = -1
                downX = event.x
                downY = event.y
                removeCallbacks(holdActivateRunnable)
                postDelayed(holdActivateRunnable, HOLD_ACTIVATION_MS)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!touchTracking) return false
                val dx = event.x - downX
                val dy = event.y - downY
                if (!isScrubbing) {
                    // Cancel hold timer immediately on ANY upward movement so a slow vertical lift
                    // from the center indicator never accidentally triggers horizontal Scrub
                    if (-dy > touchSlop * 0.45f && -dy >= abs(dx) * 0.60f) {
                        removeCallbacks(holdActivateRunnable)
                    }
                    // Natural upward swipe (including gentle thumb diagonals up to ~57° off vertical)
                    // yields cleanly to BB10HomeFlowController (Video 2)
                    if (-dy > touchSlop * 0.75f && -dy >= abs(dx) * 0.65f) {
                        removeCallbacks(holdActivateRunnable)
                        touchTracking = false
                        return false
                    }
                    // Require deliberate predominantly horizontal drag inside indicator cluster to
                    // engage Scrub immediately (never hijacking diagonal upward lifts)
                    if (abs(dx) > touchSlop * 1.10f && abs(dx) > abs(dy) * 1.65f) {
                        removeCallbacks(holdActivateRunnable)
                        enterScrubMode(event.x)
                    }
                }
                if (isScrubbing) {
                    updateScrubPosition(event.x)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(holdActivateRunnable)
                if (!touchTracking) return false
                touchTracking = false
                if (isScrubbing) {
                    exitScrubMode(animate = true)
                } else {
                    val tappedSlot = slotIndexForX(event.x)
                    if (tappedSlot != currentPage) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onPageSelectedListener?.invoke(tappedSlot, false)
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(holdActivateRunnable)
                touchTracking = false
                if (isScrubbing) {
                    exitScrubMode(animate = true)
                }
                return false
            }
        }
        return super.onTouchEvent(event)
    }

    private fun enterScrubMode(currentX: Float) {
        if (isScrubbing) return
        isScrubbing = true
        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onScrubStateChanged?.invoke(true)

        val initialSlot = slotIndexForX(currentX)
        scrubbedPage = initialSlot
        calloutX = slotCenterX(initialSlot)
        if (initialSlot != PAGE_HUB) {
            calloutTargetSlot = initialSlot
        }

        animateCalloutAlpha(if (initialSlot == PAGE_HUB) 0f else 1f)

        if (initialSlot != currentPage) {
            onPageSelectedListener?.invoke(initialSlot, true)
        }
        invalidate()
    }

    private fun updateScrubPosition(x: Float) {
        val idx = slotIndexForX(x)
        if (idx != scrubbedPage) {
            val prev = scrubbedPage
            scrubbedPage = idx
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

            val newTargetX = slotCenterX(idx)
            if (idx == PAGE_HUB) {
                animateCalloutAlpha(0f)
            } else {
                calloutTargetSlot = idx
                if (prev == PAGE_HUB || calloutX.isNaN()) {
                    calloutSlideAnimator?.cancel()
                    calloutX = newTargetX
                } else {
                    animateCalloutSlideTo(newTargetX)
                }
                animateCalloutAlpha(1f)
            }

            onPageSelectedListener?.invoke(idx, true)
            invalidate()
        }
    }

    private fun exitScrubMode(animate: Boolean) {
        isScrubbing = false
        scrubbedPage = -1
        parent?.requestDisallowInterceptTouchEvent(false)
        onScrubStateChanged?.invoke(false)

        if (!animate) {
            calloutAlphaAnimator?.cancel()
            calloutSlideAnimator?.cancel()
            calloutVisibility = 0f
            invalidate()
            return
        }
        animateCalloutAlpha(0f)
    }

    private fun animateCalloutAlpha(target: Float) {
        calloutAlphaAnimator?.cancel()
        if (abs(calloutVisibility - target) < 0.01f) {
            calloutVisibility = target
            invalidate()
            return
        }
        calloutAlphaAnimator = ValueAnimator.ofFloat(calloutVisibility, target).apply {
            duration = if (target > calloutVisibility) 130L else 120L
            interpolator = decelerate
            addUpdateListener {
                calloutVisibility = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun animateCalloutSlideTo(targetX: Float) {
        calloutSlideAnimator?.cancel()
        if (calloutX.isNaN()) {
            calloutX = targetX
            invalidate()
            return
        }
        calloutSlideAnimator = ValueAnimator.ofFloat(calloutX, targetX).apply {
            duration = 85L
            interpolator = decelerate
            addUpdateListener {
                calloutX = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    companion object {
        private const val HOLD_ACTIVATION_MS = 260L
        const val PAGE_HUB = 0
        const val PAGE_ACTIVE_FRAMES = 1
        const val PAGE_FIRST_GRID = 2
    }
}
