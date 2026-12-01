/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.ActiveFrameTask
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Full-screen overlay rendering the signature BlackBerry 10.3 Active Frame card-to-fullscreen
 * expansion animation used BOTH when:
 * 1. Launching a new app from the Launcher (expanding the Slot-0 pure-black placeholder card
 *    with app name smoothly into full screen);
 * 2. Resuming an existing Active Frame card directly on HOME (expanding the uncropped snapshot
 *    card seamlessly from its exact slot bounds into 1:1 full-screen alignment).
 *
 * Choreography guarantees:
 * - [curPreviewRect] interpolates directly from the card's exact preview viewport (`fromRect` minus
 *   its initial footer height) to `(0, 0, viewportWidth, viewportHeight)` along one continuous
 *   curve — zero piecewise `C1` velocity kink and zero aspect-ratio warp.
 * - At `t = 0`, preview rendering, footer typography (`includeFontPadding = false` medium sans),
 *   title ellipsizing width, seam hairline, optional lock icon, and `×` close glyph match
 *   [ActiveFrameCardView] pixel-for-pixel so nothing pops or jumps on frame 0.
 * - As [curPreviewRect] expands, the bottom `[Icon] [App Name] [Lock?] [×]` strip rides flush
 *   along `curPreviewRect.bottom` while physically retracting upward behind the preview seam and
 *   cross-fading smoothly — the exact physical inverse of QuickStep minimize unfold.
 */
class ActiveFrameExpandOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val d = resources.displayMetrics.density
    private val isNightMode =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private val startCornerRadiusPx = resources.getDimension(R.dimen.bb10_card_radius)
    private val baseIconSizePx = resources.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_icon_size).toFloat()
    private val compactIconSizePx = resources.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_icon_size_compact).toFloat()
    private val baseTextSizePx = resources.getDimension(R.dimen.bb10_active_frame_footer_text_size)
    private val compactTextSizePx = resources.getDimension(R.dimen.bb10_active_frame_footer_text_size_compact)
    private val baseCloseSizePx = resources.getDimensionPixelSize(R.dimen.bb10_active_frame_close_size).toFloat()
    private val compactCloseSizePx = resources.getDimensionPixelSize(R.dimen.bb10_active_frame_close_size_compact).toFloat()

    private val footerPadStartPx = ActiveFrameCardView.footerPadStartPx(d).toFloat()
    private val footerPadEndPx = ActiveFrameCardView.footerPadEndPx(d).toFloat()
    private val footerIconGapPx = ActiveFrameCardView.footerIconGapPx(d).toFloat()
    private val lockIconSizePx = ActiveFrameCardView.lockIconSizePx(d).toFloat()
    private val lockMarginStartPx = ActiveFrameCardView.lockMarginStartPx(d).toFloat()
    private val lockMarginEndPx = ActiveFrameCardView.lockMarginEndPx(d).toFloat()
    private val closeInnerPadPx = (4.5f * d).roundToInt().toFloat()
    private val fallbackIconSizePx = 38f * d
    private val seamHeightPx = max(1f, 0.65f * d)

    private val cardBorderColor = ContextCompat.getColor(context, R.color.bb10_card_border)
    private val footerBgColor = ContextCompat.getColor(context, R.color.bb10_card_footer_bg)
    private val footerTextColor = ContextCompat.getColor(context, R.color.bb10_card_footer_text)
    private val seamColor = ContextCompat.getColor(
        context,
        if (isNightMode) R.color.bb10_active_frame_seam_dark else R.color.bb10_active_frame_seam_light,
    )
    private val matteVeilColor = ContextCompat.getColor(context, R.color.bb10_active_frame_matte_veil)
    private val innerFrameColor = ContextCompat.getColor(context, R.color.bb10_active_frame_inner_frame)

    private val closeDrawable: Drawable? =
        ContextCompat.getDrawable(context, R.drawable.ic_bb10_card_close)?.mutate()
    private val lockDrawable: Drawable? =
        ContextCompat.getDrawable(context, R.drawable.ic_bb10_lock_small)?.mutate()

    private val expandInterpolator = PathInterpolator(0.20f, 0f, 0.10f, 1f)

    private val previewBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ambientBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        alpha = 56
    }
    private val innerFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = innerFrameColor
        style = Paint.Style.STROKE
        strokeWidth = max(1f, 0.75f * d)
    }
    private val fallbackIconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val footerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = footerBgColor
        style = Paint.Style.FILL
    }
    private val seamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = seamColor
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cardBorderColor
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
    }
    private val shadowPenumbraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1E000000
        style = Paint.Style.STROKE
        strokeWidth = 3f * d
    }
    private val footerTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = footerTextColor
        typeface = ActiveFrameCardView.FOOTER_TYPEFACE
        textSize = baseTextSizePx
    }
    private val footerIconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val startPreviewRect = RectF()
    private val endPreviewRect = RectF()
    private val curPreviewRect = RectF()
    private val curCardRect = RectF()
    private val footerClipRect = RectF()
    private val borderRect = RectF()
    private val shadowRect = RectF()
    private val iconDstRect = RectF()
    private val snapshotDstRect = RectF()
    private val iconSrcRect = Rect()
    private val clipPath = Path()
    private val drawMatrix = Matrix()

    private var activeTask: ActiveFrameTask? = null
    private var startFooterHeightPx: Float = 0f
    private var startFooterIconSizePx: Float = baseIconSizePx
    private var startCloseSizePx: Float = baseCloseSizePx
    private var ellipsizedTitle: String = ""
    private var lastEllipsizeWidthPx: Float = -1f
    private var progress: Float = 0f
    private var expandAnimator: ValueAnimator? = null

    val isExpanding: Boolean
        get() = visibility == VISIBLE

    init {
        isClickable = true
        isFocusable = false
        visibility = GONE
    }

    fun startExpand(
        task: ActiveFrameTask,
        fromRect: RectF,
        viewportWidth: Int,
        viewportHeight: Int,
        onProgress: (Float) -> Unit,
        onExpanded: () -> Unit,
    ) {
        expandAnimator?.cancel()
        expandAnimator = null

        activeTask = task
        val cardHInt = fromRect.height().roundToInt().coerceAtLeast(1)
        val stdFrac = ActiveFrameCardView.computeStandardFraction(cardHInt, resources)
        startFooterHeightPx = ActiveFrameCardView.computeFooterHeightPx(cardHInt, resources).toFloat()
        startFooterIconSizePx = lerp(compactIconSizePx, baseIconSizePx, stdFrac)
        startCloseSizePx = lerp(compactCloseSizePx, baseCloseSizePx, stdFrac)
        footerTextPaint.textSize = lerp(compactTextSizePx, baseTextSizePx, stdFrac)

        lastEllipsizeWidthPx = -1f
        ellipsizedTitle = task.title

        val previewBottom = (fromRect.bottom - startFooterHeightPx).coerceAtLeast(fromRect.top + 1f)
        startPreviewRect.set(fromRect.left, fromRect.top, fromRect.right, previewBottom)
        endPreviewRect.set(0f, 0f, viewportWidth.toFloat(), viewportHeight.toFloat())

        progress = 0f
        curPreviewRect.set(startPreviewRect)
        visibility = VISIBLE
        invalidate()

        expandAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = EXPAND_DURATION_MS
            interpolator = expandInterpolator
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                progress = t
                curPreviewRect.set(
                    lerp(startPreviewRect.left, endPreviewRect.left, t),
                    lerp(startPreviewRect.top, endPreviewRect.top, t),
                    lerp(startPreviewRect.right, endPreviewRect.right, t),
                    lerp(startPreviewRect.bottom, endPreviewRect.bottom, t),
                )
                onProgress(t)
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (expandAnimator === animation) {
                        expandAnimator = null
                    }
                    if (!cancelled) {
                        progress = 1f
                        curPreviewRect.set(endPreviewRect)
                        onProgress(1f)
                        invalidate()
                        onExpanded()
                    }
                }
            })
            start()
        }
    }

    fun reset() {
        expandAnimator?.cancel()
        expandAnimator = null
        activeTask = null
        ellipsizedTitle = ""
        lastEllipsizeWidthPx = -1f
        progress = 0f
        visibility = GONE
    }

    override fun onDraw(canvas: Canvas) {
        val task = activeTask ?: return
        if (curPreviewRect.width() <= 1f || curPreviewRect.height() <= 1f) return

        val t = progress.coerceIn(0f, 1f)
        val retractT = smoothStep(0f, 0.72f, t)
        val footerAlphaT = (1f - smoothStep(0f, 0.64f, t)).coerceIn(0f, 1f)
        val chromeDetailAlphaT = (1f - smoothStep(0f, 0.36f, t)).coerceIn(0f, 1f)
        val visibleFooterH = startFooterHeightPx * (1f - retractT)
        val radius = lerp(startCornerRadiusPx, 0f, smoothStep(0f, 0.85f, t))

        curCardRect.set(
            curPreviewRect.left,
            curPreviewRect.top,
            curPreviewRect.right,
            curPreviewRect.bottom + visibleFooterH,
        )

        // Soft ambient card elevation penumbra fading smoothly as card merges into full screen
        val shadowAlphaT = (1f - smoothStep(0f, 0.55f, t)).coerceIn(0f, 1f)
        if (shadowAlphaT > 0.01f) {
            shadowPenumbraPaint.alpha = (0x1E * shadowAlphaT).roundToInt().coerceIn(0, 255)
            val sExpand = shadowPenumbraPaint.strokeWidth * 0.5f
            shadowRect.set(
                curCardRect.left - sExpand,
                curCardRect.top - sExpand * 0.5f,
                curCardRect.right + sExpand,
                curCardRect.bottom + sExpand * 1.2f,
            )
            canvas.drawRoundRect(shadowRect, radius + sExpand, radius + sExpand, shadowPenumbraPaint)
        }

        val saveCount = canvas.save()
        if (radius > 0.5f) {
            clipPath.reset()
            clipPath.addRoundRect(curCardRect, radius, radius, Path.Direction.CW)
            canvas.clipPath(clipPath)
        } else {
            canvas.clipRect(curCardRect)
        }

        // 1. Complete, uncropped preview region matching ActiveFrameCardView pixel-for-pixel at t = 0
        val snap = task.snapshot
        if (snap != null && !snap.isRecycled) {
            val innerAlpha = (Color.alpha(innerFrameColor) * (1f - smoothStep(0.25f, 0.80f, t)))
                .roundToInt()
                .coerceIn(0, 255)
            innerFramePaint.alpha = innerAlpha
            ActiveFrameCardView.drawFullSnapshotInto(
                canvas = canvas,
                bmp = snap,
                letterboxLeft = task.letterboxLeftPx,
                letterboxTop = task.letterboxTopPx,
                letterboxRight = task.letterboxRightPx,
                letterboxBottom = task.letterboxBottomPx,
                surfaceColor = task.fallbackColor,
                matteVeilColor = matteVeilColor,
                viewport = curPreviewRect,
                bgPaint = previewBgPaint,
                bitmapPaint = bitmapPaint,
                ambientBitmapPaint = ambientBitmapPaint,
                innerFramePaint = innerFramePaint,
                scratchDstRect = snapshotDstRect,
                scratchMatrix = drawMatrix,
            )
        } else if (task.isLaunchingPlaceholder) {
            previewBgPaint.color = Color.BLACK
            canvas.drawRect(curPreviewRect, previewBgPaint)
        } else {
            previewBgPaint.color = task.fallbackColor
            canvas.drawRect(curPreviewRect, previewBgPaint)
            val icon = task.icon
            if (!icon.isRecycled && footerAlphaT > 0.01f) {
                val cx = curPreviewRect.centerX()
                val cy = curPreviewRect.centerY()
                val half = fallbackIconSizePx * 0.5f * lerp(1f, 1.32f, t)
                iconDstRect.set(cx - half, cy - half, cx + half, cy + half)
                iconSrcRect.set(0, 0, icon.width, icon.height)
                fallbackIconPaint.alpha = (0.9f * footerAlphaT * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawBitmap(icon, iconSrcRect, iconDstRect, fallbackIconPaint)
            }
        }

        // 2. BB10 bottom title strip ([Icon] [App Name] [Lock?] [×]) physically retracting behind
        //    curPreviewRect.bottom without vertically crushing the icon or jumping on frame 0
        if (visibleFooterH > 0.5f && footerAlphaT > 0.01f) {
            val footerSave = canvas.save()
            footerClipRect.set(
                curPreviewRect.left,
                curPreviewRect.bottom,
                curPreviewRect.right,
                curCardRect.bottom,
            )
            canvas.clipRect(footerClipRect)

            val fAlpha = (footerAlphaT * 255f).roundToInt().coerceIn(0, 255)
            footerBgPaint.alpha = fAlpha
            canvas.drawRect(footerClipRect, footerBgPaint)

            val slideOffsetY = -startFooterHeightPx * 0.42f * retractT
            val footerTopY = curPreviewRect.bottom + slideOffsetY
            val footerCenterY = footerTopY + startFooterHeightPx * 0.5f

            seamPaint.alpha = (Color.alpha(seamColor) * footerAlphaT).roundToInt().coerceIn(0, 255)
            canvas.drawRect(
                curPreviewRect.left,
                curPreviewRect.bottom,
                curPreviewRect.right,
                curPreviewRect.bottom + seamHeightPx,
                seamPaint,
            )

            val iconX = curPreviewRect.left + footerPadStartPx
            val icon = task.icon
            if (!icon.isRecycled) {
                val halfIcon = startFooterIconSizePx * 0.5f
                iconDstRect.set(
                    iconX,
                    footerCenterY - halfIcon,
                    iconX + startFooterIconSizePx,
                    footerCenterY + halfIcon,
                )
                iconSrcRect.set(0, 0, icon.width, icon.height)
                footerIconPaint.alpha = fAlpha
                canvas.drawBitmap(icon, iconSrcRect, iconDstRect, footerIconPaint)
            }

            // Draw right-aligned [Lock?] and [×] chrome at t = 0 dissolving smoothly over early expansion
            val detailAlpha = (chromeDetailAlphaT * footerAlphaT * 255f).roundToInt().coerceIn(0, 255)
            val closeRightX = curPreviewRect.right - footerPadEndPx
            val closeLeftX = closeRightX - startCloseSizePx
            if (!task.isLaunchingPlaceholder && detailAlpha > 2 && closeDrawable != null) {
                val glyphHalf = (startCloseSizePx * 0.5f - closeInnerPadPx).coerceAtLeast(3f * d)
                val closeCx = (closeLeftX + closeRightX) * 0.5f
                closeDrawable.alpha = detailAlpha
                closeDrawable.setBounds(
                    (closeCx - glyphHalf).roundToInt(),
                    (footerCenterY - glyphHalf).roundToInt(),
                    (closeCx + glyphHalf).roundToInt(),
                    (footerCenterY + glyphHalf).roundToInt(),
                )
                closeDrawable.draw(canvas)
            }

            val showLock = task.isLocked && !task.isLaunchingPlaceholder
            if (showLock && detailAlpha > 2 && lockDrawable != null) {
                val lockRightX = closeLeftX - lockMarginEndPx
                val lockLeftX = lockRightX - lockIconSizePx
                val lockHalf = lockIconSizePx * 0.5f
                lockDrawable.alpha = detailAlpha
                lockDrawable.setBounds(
                    lockLeftX.roundToInt(),
                    (footerCenterY - lockHalf).roundToInt(),
                    lockRightX.roundToInt(),
                    (footerCenterY + lockHalf).roundToInt(),
                )
                lockDrawable.draw(canvas)
            }

            // Reserve exact right-side button width at t = 0 so title ellipsizing never jumps on tap
            val lockOccupiedW = if (showLock) (lockMarginStartPx + lockIconSizePx + lockMarginEndPx) else 0f
            val initialRightReserved = footerPadEndPx + startCloseSizePx + lockOccupiedW
            val curRightReserved = lerp(initialRightReserved, footerPadEndPx + 4f * d, smoothStep(0.18f, 0.58f, t))

            val textStartX = iconX + startFooterIconSizePx + footerIconGapPx
            val maxTextW = (curPreviewRect.right - curRightReserved - textStartX).coerceAtLeast(0f)
            if (maxTextW > 4f) {
                if (abs(maxTextW - lastEllipsizeWidthPx) > 2f) {
                    lastEllipsizeWidthPx = maxTextW
                    ellipsizedTitle = TextUtils.ellipsize(
                        task.title,
                        footerTextPaint,
                        maxTextW,
                        TextUtils.TruncateAt.END,
                    ).toString()
                }
                footerTextPaint.alpha = fAlpha
                val fm = footerTextPaint.fontMetrics
                val baseline = footerCenterY - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(ellipsizedTitle, textStartX, baseline, footerTextPaint)
            }

            canvas.restoreToCount(footerSave)
        }

        canvas.restoreToCount(saveCount)

        // 3. Subtle rounded card outline fading smoothly as card merges into full screen
        val borderAlphaT = (1f - smoothStep(0f, 0.62f, t)).coerceIn(0f, 1f)
        if (borderAlphaT > 0.01f) {
            val baseA = Color.alpha(cardBorderColor)
            borderPaint.alpha = (baseA * borderAlphaT).roundToInt().coerceIn(0, 255)
            val half = borderPaint.strokeWidth * 0.5f
            borderRect.set(
                curCardRect.left + half,
                curCardRect.top + half,
                curCardRect.right - half,
                curCardRect.bottom - half,
            )
            canvas.drawRoundRect(borderRect, radius, radius, borderPaint)
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val u = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return u * u * (3f - 2f * u)
    }

    companion object {
        const val EXPAND_DURATION_MS = 235L
    }
}
