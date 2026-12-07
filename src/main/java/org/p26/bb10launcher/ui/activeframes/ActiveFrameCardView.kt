/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.ActiveFrameTask
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Single BlackBerry 10.3 Active Frame card:
 * - Complete, uncropped `FIT_CENTER` TaskSnapshot preview (zero `CENTER_CROP` edge slicing and
 *   zero `contentInsets.top` header slicing; standard 3×2 cards are proportioned 1:1 on P26 so the
 *   entire 1440×1440 app window fills the preview viewport edge-to-edge without bars, while compact
 *   half-height 7/8-card slots frame the full uncropped screenshot over a subtle ambient matte).
 * - Dedicated bottom title strip (`[Icon] [App Name] [Lock?] [×]`) separated cleanly below the
 *   preview viewport with a subtle hairline seam, cohesive whole-card press feedback, and smooth
 *   physical drawer unfold during QuickStep minimize.
 */
class ActiveFrameCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    private val d = resources.displayMetrics.density
    private val cornerRadiusPx = resources.getDimension(R.dimen.bb10_card_radius)
    private val cardFooterBgColor = ContextCompat.getColor(context, R.color.bb10_card_footer_bg)
    private val defaultPreviewFallbackColor = ContextCompat.getColor(context, R.color.bb10_card_preview_fallback)
    private val cardElevationPx = resources.getDimension(R.dimen.bb10_active_frame_elevation)
    private val isNightMode =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private val baseIconSizePx = resources.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_icon_size)
    private val compactIconSizePx = resources.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_icon_size_compact)
    private val baseTextSizePx = resources.getDimension(R.dimen.bb10_active_frame_footer_text_size)
    private val compactTextSizePx = resources.getDimension(R.dimen.bb10_active_frame_footer_text_size_compact)
    private val baseCloseSizePx = resources.getDimensionPixelSize(R.dimen.bb10_active_frame_close_size)
    private val compactCloseSizePx = resources.getDimensionPixelSize(R.dimen.bb10_active_frame_close_size_compact)

    private val previewContainer: FrameLayout
    private val snapshotImage: FullSnapshotView
    private val fallbackIcon: ImageView
    private val footerClipContainer: FrameLayout
    private val footer: SeamFooterLayout
    private val footerIcon: ImageView
    private val footerTitle: TextView
    private val lockIndicator: ImageView
    private val closeButton: ImageButton

    private val baseCardBorderColor = ContextCompat.getColor(context, R.color.bb10_card_border)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baseCardBorderColor
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
    }
    private val pressVeilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(
            context,
            if (isNightMode) {
                R.color.bb10_active_frame_press_veil_dark
            } else {
                R.color.bb10_active_frame_press_veil_light
            },
        )
        style = Paint.Style.FILL
    }
    private val focusStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_accent)
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
    }
    private val focusFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x220092CC
        style = Paint.Style.FILL
    }

    private val borderRect = RectF()
    private var cardBorderAlpha: Float = 1f
    private var isDyingCard: Boolean = false
    private var isInMinimizeStaging: Boolean = false
    private var appliedFooterHeightPx: Int = -1
    private var appliedIconSizePx: Int = -1
    private var appliedCloseSizePx: Int = -1

    var boundTask: ActiveFrameTask? = null
        private set

    private var suppressFallbackIcon: Boolean = false

    val isMinimizedStaged: Boolean
        get() = isInMinimizeStaging || suppressFallbackIcon

    var onCardClick: ((ActiveFrameTask, ActiveFrameCardView) -> Unit)? = null
    var onCardLongClick: ((ActiveFrameTask, ActiveFrameCardView) -> Unit)? = null
    var onCloseClick: ((ActiveFrameTask) -> Unit)? = null

    init {
        orientation = VERTICAL
        isClickable = true
        isFocusable = true
        setBackgroundColor(cardFooterBgColor)
        elevation = cardElevationPx
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }

        // 1. Top live window preview region (strictly above the dedicated bottom title bar)
        previewContainer = FrameLayout(context).apply {
            setBackgroundColor(defaultPreviewFallbackColor)
        }

        fallbackIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = 0.9f
            val iconSize = (38 * d).roundToInt()
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
        }

        snapshotImage = FullSnapshotView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        previewContainer.addView(fallbackIcon)
        previewContainer.addView(snapshotImage)
        addView(previewContainer, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // 2. Iconic BB10 10.3 bottom title bar flush beneath preview: [Icon] [Title] [Lock?] [×]
        val seamColor = ContextCompat.getColor(
            context,
            if (isNightMode) R.color.bb10_active_frame_seam_dark else R.color.bb10_active_frame_seam_light,
        )
        val initialFooterH = baseFooterHeightPx(resources)
        appliedFooterHeightPx = initialFooterH
        appliedIconSizePx = baseIconSizePx
        appliedCloseSizePx = baseCloseSizePx

        footerClipContainer = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
        }
        footer = SeamFooterLayout(context, seamColor, max(1f, 0.65f * d)).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(cardFooterBgColor)
            setPadding(footerPadStartPx(d), 0, footerPadEndPx(d), 0)
        }

        footerIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LayoutParams(baseIconSizePx, baseIconSizePx).apply {
                marginEnd = footerIconGapPx(d)
            }
        }

        footerTitle = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.bb10_card_footer_text))
            typeface = FOOTER_TYPEFACE
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, baseTextSizePx)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }

        val lockSize = lockIconSizePx(d)
        lockIndicator = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_lock_small)
            visibility = GONE
            layoutParams = LayoutParams(lockSize, lockSize).apply {
                marginStart = lockMarginStartPx(d)
                marginEnd = lockMarginEndPx(d)
            }
        }

        closeButton = ImageButton(context).apply {
            setImageResource(R.drawable.ic_bb10_card_close)
            background = ContextCompat.getDrawable(context, R.drawable.bg_icon_focus_selector)
            scaleType = ImageView.ScaleType.CENTER
            val pad = (4.5f * d).roundToInt()
            setPadding(pad, pad, pad, pad)
            layoutParams = LayoutParams(baseCloseSizePx, baseCloseSizePx)
        }

        footer.addView(footerIcon)
        footer.addView(footerTitle)
        footer.addView(lockIndicator)
        footer.addView(closeButton)
        footerClipContainer.addView(
            footer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        addView(footerClipContainer, LayoutParams(LayoutParams.MATCH_PARENT, initialFooterH))

        setOnClickListener {
            if (isDyingCard || !isEnabled) return@setOnClickListener
            val task = boundTask ?: return@setOnClickListener
            // Snap subtle press scale cleanly back to 1.0 before LauncherActivity samples
            // getLocationInWindow() so ActiveFrameExpandOverlayView starts from exact slot bounds.
            animate().cancel()
            scaleX = 1f
            scaleY = 1f
            translationZ = 0f
            onCardClick?.invoke(task, this)
        }
        setOnLongClickListener {
            if (isDyingCard || !isEnabled) return@setOnLongClickListener false
            val task = boundTask ?: return@setOnLongClickListener false
            onCardLongClick?.invoke(task, this)
            true
        }
        closeButton.setOnClickListener {
            if (isDyingCard || !isEnabled || !closeButton.isEnabled) return@setOnClickListener
            val task = boundTask ?: return@setOnClickListener
            closeButton.isEnabled = false
            closeButton.postDelayed({
                if (!isDyingCard && isEnabled) {
                    closeButton.isEnabled = true
                }
            }, 180L)
            onCloseClick?.invoke(task)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val targetCardH = MeasureSpec.getSize(heightMeasureSpec)
        if (targetCardH > 0) {
            val desiredFooterH = computeFooterHeightPx(targetCardH, resources)
            val stdFrac = computeStandardFraction(targetCardH, resources)
            val desiredIconPx = lerpInt(compactIconSizePx, baseIconSizePx, stdFrac)
            val desiredClosePx = lerpInt(compactCloseSizePx, baseCloseSizePx, stdFrac)
            val desiredTextPx = compactTextSizePx + (baseTextSizePx - compactTextSizePx) * stdFrac

            if (desiredFooterH != appliedFooterHeightPx) {
                appliedFooterHeightPx = desiredFooterH
                (footerClipContainer.layoutParams as? LayoutParams)?.height = desiredFooterH
            }
            if (desiredIconPx != appliedIconSizePx) {
                appliedIconSizePx = desiredIconPx
                (footerIcon.layoutParams as? LayoutParams)?.let { lp ->
                    lp.width = desiredIconPx
                    lp.height = desiredIconPx
                }
            }
            if (desiredClosePx != appliedCloseSizePx) {
                appliedCloseSizePx = desiredClosePx
                (closeButton.layoutParams as? LayoutParams)?.let { lp ->
                    lp.width = desiredClosePx
                    lp.height = desiredClosePx
                }
            }
            if (kotlin.math.abs(footerTitle.textSize - desiredTextPx) > 0.35f) {
                footerTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, desiredTextPx)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun dispatchSetPressed(pressed: Boolean) {
        super.dispatchSetPressed(pressed)
        if (isDyingCard) return
        // Only apply whole-card cohesive press physics when pressing the card body (not the close
        // button alone) and when not mid-minimize staging.
        val bodyPressed = pressed && !closeButton.isPressed && !isInMinimizeStaging && isEnabled
        animate().cancel()
        if (bodyPressed) {
            animate()
                .scaleX(PRESSED_CARD_SCALE)
                .scaleY(PRESSED_CARD_SCALE)
                .translationZ(-1f * d)
                .setDuration(PRESS_IN_DURATION_MS)
                .setInterpolator(PRESS_INTERPOLATOR)
                .start()
        } else {
            animate()
                .scaleX(1f)
                .scaleY(1f)
                .translationZ(0f)
                .setDuration(PRESS_OUT_DURATION_MS)
                .setInterpolator(RELEASE_INTERPOLATOR)
                .start()
        }
        invalidate()
    }

    fun bind(task: ActiveFrameTask) {
        val prevTask = boundTask
        val wasSameAppWithoutSnapshot = prevTask != null &&
            prevTask.packageName == task.packageName &&
            prevTask.userId == task.userId &&
            (prevTask.snapshot == null || prevTask.snapshot.isRecycled)

        animate().cancel()
        snapshotImage.animate().cancel()
        isDyingCard = false
        isEnabled = true
        isClickable = true
        isLongClickable = true
        isFocusable = true
        closeButton.isEnabled = true
        closeButton.isClickable = true
        closeButton.isFocusable = true
        translationZ = 0f
        alpha = 1f
        scaleX = 1f
        scaleY = 1f
        setMinimizeStaging(previewVisible = true, footerProgress = 1f)

        boundTask = task
        footerIcon.setImageBitmap(task.icon)
        footerTitle.text = task.title
        closeButton.contentDescription = context.getString(R.string.cd_close_active_frame, task.title)
        lockIndicator.visibility = if (task.isLocked && !task.isLaunchingPlaceholder) VISIBLE else GONE
        closeButton.visibility = if (task.isLaunchingPlaceholder) INVISIBLE else VISIBLE
        closeButton.isEnabled = !task.isLaunchingPlaceholder
        closeButton.isClickable = !task.isLaunchingPlaceholder

        val snap = task.snapshot
        if (snap != null && !snap.isRecycled) {
            previewContainer.setBackgroundColor(task.fallbackColor)
            snapshotImage.setSnapshot(
                bitmap = snap,
                letterboxLeft = task.letterboxLeftPx,
                letterboxTop = task.letterboxTopPx,
                letterboxRight = task.letterboxRightPx,
                letterboxBottom = task.letterboxBottomPx,
                surfaceColor = task.fallbackColor,
            )
            snapshotImage.visibility = VISIBLE
            if (wasSameAppWithoutSnapshot && isAttachedToWindow && isShown && !suppressFallbackIcon) {
                snapshotImage.alpha = 0f
                snapshotImage.animate()
                    .alpha(1f)
                    .setDuration(140L)
                    .setInterpolator(RELEASE_INTERPOLATOR)
                    .withEndAction {
                        if (boundTask?.snapshot != null) {
                            fallbackIcon.visibility = GONE
                        }
                    }
                    .start()
            } else {
                snapshotImage.alpha = 1f
                fallbackIcon.visibility = GONE
            }
        } else if (task.isLaunchingPlaceholder) {
            snapshotImage.setSnapshot(null, 0, 0, 0, 0, Color.BLACK)
            snapshotImage.alpha = 1f
            snapshotImage.visibility = GONE
            fallbackIcon.visibility = GONE
            previewContainer.setBackgroundColor(Color.BLACK)
        } else {
            snapshotImage.setSnapshot(null, 0, 0, 0, 0, task.fallbackColor)
            snapshotImage.alpha = 1f
            snapshotImage.visibility = GONE
            fallbackIcon.visibility = if (suppressFallbackIcon) GONE else VISIBLE
            fallbackIcon.setImageBitmap(task.icon)
            previewContainer.setBackgroundColor(task.fallbackColor)
        }
    }

    /**
     * Suppresses the center fallback icon while this card is the active minimize landing target
     * so a slow TaskSnapshot read can never flash an icon behind the landing foreground app.
     */
    fun setSuppressFallbackIcon(suppress: Boolean) {
        if (suppressFallbackIcon == suppress) return
        suppressFallbackIcon = suppress
        val task = boundTask ?: return
        val snap = task.snapshot
        if (snap == null || snap.isRecycled) {
            fallbackIcon.visibility = if (task.isLaunchingPlaceholder || suppress) GONE else VISIBLE
        }
    }

    /**
     * Stages this card during QuickStep's live-window minimize into Slot 0:
     * - While [previewVisible] is false (foreground app leash still flying toward Slot 0), both the
     *   preview AND the footer remain tucked/hidden so no disembodied footer bar ever floats in
     *   empty wallpaper space ahead of the arriving app window.
     * - Once [previewVisible] turns true as the leash lands over Slot 0, [previewContainer] snaps
     *   100% opaque beneath the leash while [footer] physically unfolds downward (`-footerH -> 0`)
     *   directly out from beneath `previewContainer.bottom`, with card elevation & border blooming
     *   continuously alongside [footerProgress] (zero end-of-animation snap).
     */
    fun setMinimizeStaging(
        previewVisible: Boolean,
        footerProgress: Float,
    ) {
        val p = footerProgress.coerceIn(0f, 1f)
        val fullySettled = previewVisible && p >= 0.999f
        isInMinimizeStaging = !fullySettled

        if (previewVisible) {
            if (previewContainer.visibility != VISIBLE) {
                previewContainer.visibility = VISIBLE
            }
            if (snapshotImage.visibility == VISIBLE && snapshotImage.alpha < 1f) {
                snapshotImage.animate().cancel()
                snapshotImage.alpha = 1f
            }
        } else {
            if (previewContainer.visibility != INVISIBLE) {
                previewContainer.visibility = INVISIBLE
            }
        }

        if (fullySettled) {
            if (background == null) {
                setBackgroundColor(cardFooterBgColor)
            }
            if (elevation != cardElevationPx) {
                elevation = cardElevationPx
            }
            if (cardBorderAlpha != 1f) {
                cardBorderAlpha = 1f
                invalidate()
            }
        } else if (!previewVisible) {
            if (background != null) {
                background = null
            }
            if (elevation != 0f) {
                elevation = 0f
            }
            if (cardBorderAlpha != 0f) {
                cardBorderAlpha = 0f
                invalidate()
            }
        } else {
            if (p >= 0.94f) {
                if (background == null) setBackgroundColor(cardFooterBgColor)
            } else if (background != null) {
                background = null
            }
            elevation = cardElevationPx * p
            if (kotlin.math.abs(cardBorderAlpha - p) > 0.005f) {
                cardBorderAlpha = p
                invalidate()
            }
        }

        val footerH = (footerClipContainer.height.takeIf { it > 0 } ?: appliedFooterHeightPx).toFloat()
        if (!previewVisible && p <= 0.001f) {
            footer.translationY = -footerH
            footer.alpha = 0f
            footerIcon.alpha = 0f
            footerTitle.alpha = 0f
            lockIndicator.alpha = 0f
            closeButton.alpha = 0f
        } else {
            footer.translationY = if (p >= 0.999f) 0f else -footerH * (1f - p)
            footer.alpha = if (p >= 0.999f) 1f else (p / 0.34f).coerceIn(0f, 1f)
            val contentAlpha = if (p >= 0.999f) 1f else ((p - 0.08f) / 0.74f).coerceIn(0f, 1f)
            footerIcon.alpha = contentAlpha
            footerTitle.alpha = contentAlpha
            lockIndicator.alpha = contentAlpha
            closeButton.alpha = contentAlpha
        }
    }

    /**
     * Disables all touch/focus targets and lowers Z below surviving cards during fade-out.
     */
    fun markDying() {
        isDyingCard = true
        animate().cancel()
        snapshotImage.animate().cancel()
        clearFocus()
        closeButton.clearFocus()
        isPressed = false
        closeButton.isPressed = false
        isEnabled = false
        isClickable = false
        isLongClickable = false
        isFocusable = false
        closeButton.isEnabled = false
        closeButton.isClickable = false
        closeButton.isFocusable = false
        translationZ = -2f * d
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (isPressed && !closeButton.isPressed && !isDyingCard) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), pressVeilPaint)
        }
        if (isFocused && !isDyingCard) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), focusFillPaint)
            val fHalf = focusStrokePaint.strokeWidth * 0.5f
            borderRect.set(fHalf, fHalf, width - fHalf, height - fHalf)
            canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, focusStrokePaint)
        } else if (cardBorderAlpha > 0.005f) {
            val baseA = Color.alpha(baseCardBorderColor)
            borderPaint.alpha = (baseA * cardBorderAlpha).roundToInt().coerceIn(0, 255)
            val half = borderPaint.strokeWidth * 0.5f
            borderRect.set(half, half, width - half, height - half)
            canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, borderPaint)
        }
    }

    /**
     * Footer `LinearLayout` drawing a crisp hairline separator along `y = 0` so light-themed app
     * screenshots remain visually distinct from the white title bar and glide together as one unit.
     */
    private class SeamFooterLayout(
        context: Context,
        seamColor: Int,
        private val seamHeightPx: Float,
    ) : LinearLayout(context) {
        private val seamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = seamColor
            style = Paint.Style.FILL
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (width > 0 && height > 0) {
                canvas.drawRect(0f, 0f, width.toFloat(), seamHeightPx, seamPaint)
            }
        }
    }

    /**
     * Renders the complete `TaskSnapshot` [Bitmap] (including `Config.HARDWARE` HardwareBuffers)
     * aspect-faithfully without slicing off any top, bottom, left, or right app content.
     */
    private class FullSnapshotView(context: Context) : View(context) {

        private val matteVeilColor = ContextCompat.getColor(context, R.color.bb10_active_frame_matte_veil)
        private val innerFrameColor = ContextCompat.getColor(context, R.color.bb10_active_frame_inner_frame)
        private val innerStrokeWidthPx = max(1f, 0.75f * resources.displayMetrics.density)

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val ambientBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = 56
        }
        private val innerFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = innerFrameColor
            style = Paint.Style.STROKE
            strokeWidth = innerStrokeWidthPx
        }

        private val viewportRect = RectF()
        private val scratchDstRect = RectF()
        private val scratchMatrix = Matrix()

        private var currentBitmap: Bitmap? = null
        private var lbLeft: Int = 0
        private var lbTop: Int = 0
        private var lbRight: Int = 0
        private var lbBottom: Int = 0
        private var surfaceColor: Int = Color.BLACK

        fun setSnapshot(
            bitmap: Bitmap?,
            letterboxLeft: Int,
            letterboxTop: Int,
            letterboxRight: Int,
            letterboxBottom: Int,
            surfaceColor: Int,
        ) {
            if (currentBitmap === bitmap &&
                lbLeft == letterboxLeft &&
                lbTop == letterboxTop &&
                lbRight == letterboxRight &&
                lbBottom == letterboxBottom &&
                this.surfaceColor == surfaceColor
            ) {
                return
            }
            currentBitmap = bitmap
            lbLeft = letterboxLeft
            lbTop = letterboxTop
            lbRight = letterboxRight
            lbBottom = letterboxBottom
            this.surfaceColor = surfaceColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val bmp = currentBitmap
            if (bmp == null || bmp.isRecycled || width <= 0 || height <= 0) return
            viewportRect.set(0f, 0f, width.toFloat(), height.toFloat())
            drawFullSnapshotInto(
                canvas = canvas,
                bmp = bmp,
                letterboxLeft = lbLeft,
                letterboxTop = lbTop,
                letterboxRight = lbRight,
                letterboxBottom = lbBottom,
                surfaceColor = surfaceColor,
                matteVeilColor = matteVeilColor,
                viewport = viewportRect,
                bgPaint = bgPaint,
                bitmapPaint = bitmapPaint,
                ambientBitmapPaint = ambientBitmapPaint,
                innerFramePaint = innerFramePaint,
                scratchDstRect = scratchDstRect,
                scratchMatrix = scratchMatrix,
            )
        }
    }

    companion object {
        private const val PRESSED_CARD_SCALE = 0.982f
        private const val PRESS_IN_DURATION_MS = 85L
        private const val PRESS_OUT_DURATION_MS = 165L

        internal val FOOTER_TYPEFACE: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private val PRESS_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0.2f, 1f)
        private val RELEASE_INTERPOLATOR = PathInterpolator(0.18f, 1f, 0.32f, 1f)

        fun baseFooterHeightPx(res: Resources): Int =
            res.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_height)

        /**
         * Returns `1f` for standard-height cards and smoothly ramps down to `0f` on compact
         * half-height split cards (`7..8` task grid) so reflow between split and full slots
         * interpolates footer dimensions without a step discontinuity.
         */
        fun computeStandardFraction(cardHeightPx: Int, res: Resources): Float {
            val minH = res.getDimension(R.dimen.bb10_active_frame_compact_min_height)
            val maxH = res.getDimension(R.dimen.bb10_active_frame_compact_max_height)
            val span = (maxH - minH).coerceAtLeast(1f)
            return ((cardHeightPx - minH) / span).coerceIn(0f, 1f)
        }

        fun computeFooterHeightPx(cardHeightPx: Int, res: Resources): Int {
            val baseH = res.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_height)
            val compactH = res.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_height_compact)
            val stdFrac = computeStandardFraction(cardHeightPx, res)
            return lerpInt(compactH, baseH, stdFrac)
        }

        internal fun footerPadStartPx(density: Float): Int = (6.5f * density).roundToInt()
        internal fun footerPadEndPx(density: Float): Int = (2f * density).roundToInt()
        internal fun footerIconGapPx(density: Float): Int = (6f * density).roundToInt()
        internal fun lockIconSizePx(density: Float): Int = (13f * density).roundToInt()
        internal fun lockMarginStartPx(density: Float): Int = (4f * density).roundToInt()
        internal fun lockMarginEndPx(density: Float): Int = (2f * density).roundToInt()

        private fun lerpInt(a: Int, b: Int, t: Float): Int = (a + (b - a) * t).roundToInt()

        /**
         * Shared zero-allocation renderer used by BOTH [ActiveFrameCardView] and
         * [ActiveFrameExpandOverlayView] so frame 0 of tap-to-open matches the card 1:1 on both
         * full-size 1:1 cards and compact half-height split cards, with zero cropped app content.
         */
        internal fun drawFullSnapshotInto(
            canvas: Canvas,
            bmp: Bitmap,
            letterboxLeft: Int,
            letterboxTop: Int,
            letterboxRight: Int,
            letterboxBottom: Int,
            surfaceColor: Int,
            matteVeilColor: Int,
            viewport: RectF,
            bgPaint: Paint,
            bitmapPaint: Paint,
            ambientBitmapPaint: Paint,
            innerFramePaint: Paint?,
            scratchDstRect: RectF,
            scratchMatrix: Matrix,
        ) {
            val bw = bmp.width
            val bh = bmp.height
            val vw = viewport.width()
            val vh = viewport.height()
            if (bw <= 0 || bh <= 0 || vw <= 0.5f || vh <= 0.5f) return

            val maxTrimX = (bw * 0.35f).toInt()
            val maxTrimY = (bh * 0.35f).toInt()
            val sL = letterboxLeft.coerceIn(0, maxTrimX)
            val sT = letterboxTop.coerceIn(0, maxTrimY)
            val sR = (bw - letterboxRight.coerceIn(0, maxTrimX)).coerceAtLeast(sL + 1)
            val sB = (bh - letterboxBottom.coerceIn(0, maxTrimY)).coerceAtLeast(sT + 1)
            val srcW = (sR - sL).toFloat()
            val srcH = (sB - sT).toFloat()

            val fitScale = min(vw / srcW, vh / srcH)
            val dstW = srcW * fitScale
            val dstH = srcH * fitScale
            val dstL = viewport.left + (vw - dstW) * 0.5f
            val dstT = viewport.top + (vh - dstH) * 0.5f
            scratchDstRect.set(dstL, dstT, dstL + dstW, dstT + dstH)

            val hasMatteBars = (vw - dstW) > 2f || (vh - dstH) > 2f

            bgPaint.color = surfaceColor or 0xFF000000.toInt()
            canvas.drawRect(viewport, bgPaint)

            if (hasMatteBars) {
                val ambSave = canvas.save()
                canvas.clipRect(viewport)
                val coverScale = max(vw / srcW, vh / srcH)
                val ambL = viewport.left + (vw - srcW * coverScale) * 0.5f - sL * coverScale
                val ambT = viewport.top + (vh - srcH * coverScale) * 0.5f - sT * coverScale
                scratchMatrix.reset()
                scratchMatrix.postScale(coverScale, coverScale)
                scratchMatrix.postTranslate(ambL, ambT)
                canvas.drawBitmap(bmp, scratchMatrix, ambientBitmapPaint)
                bgPaint.color = matteVeilColor
                canvas.drawRect(viewport, bgPaint)
                canvas.restoreToCount(ambSave)
            }

            val imgSave = canvas.save()
            canvas.clipRect(scratchDstRect)
            scratchMatrix.reset()
            scratchMatrix.postScale(fitScale, fitScale)
            scratchMatrix.postTranslate(dstL - sL * fitScale, dstT - sT * fitScale)
            canvas.drawBitmap(bmp, scratchMatrix, bitmapPaint)
            canvas.restoreToCount(imgSave)

            if (hasMatteBars && innerFramePaint != null && innerFramePaint.alpha > 2) {
                val half = innerFramePaint.strokeWidth * 0.5f
                scratchDstRect.inset(half, half)
                canvas.drawRect(scratchDstRect, innerFramePaint)
            }
        }
    }
}
