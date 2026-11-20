/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.ActiveFrameTask
import kotlin.math.max

/**
 * Single BlackBerry 10.3 Active Frame card:
 * - Crisp 2.5dp corners with subtle border & elevation
 * - Live top-cropped TaskSnapshot preview (skipping status-bar inset so app toolbar sits flush)
 * - Clean white (dark-adaptive) bottom strip: `[Icon] [App Name] [Lock?] [× Close]`
 */
class ActiveFrameCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    private val d = resources.displayMetrics.density
    private val cornerRadiusPx = resources.getDimension(R.dimen.bb10_card_radius)

    private val previewContainer: FrameLayout
    private val snapshotImage: TopCropSnapshotView
    private val fallbackIcon: ImageView
    private val footerIcon: ImageView
    private val footerTitle: TextView
    private val lockIndicator: ImageView
    private val closeButton: ImageButton

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bb10_card_border)
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
    }
    private val borderRect = RectF()

    var boundTask: ActiveFrameTask? = null
        private set

    var onCardClick: ((ActiveFrameTask, ActiveFrameCardView) -> Unit)? = null
    var onCardLongClick: ((ActiveFrameTask, ActiveFrameCardView) -> Unit)? = null
    var onCloseClick: ((ActiveFrameTask) -> Unit)? = null

    init {
        orientation = VERTICAL
        isClickable = true
        isFocusable = true
        foreground = ContextCompat.getDrawable(context, R.drawable.bg_icon_focus_selector)
        elevation = 3f * d
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }

        // 1. Top live window preview region
        previewContainer = FrameLayout(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_card_preview_fallback))
        }

        fallbackIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = 0.9f
            val iconSize = (38 * d).toInt()
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
        }

        snapshotImage = TopCropSnapshotView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        previewContainer.addView(fallbackIcon)
        previewContainer.addView(snapshotImage)
        addView(previewContainer, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // 2. Subtle hairline separator between app content and white BB10 title strip
        val divider = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_card_border))
        }
        addView(divider, LayoutParams(LayoutParams.MATCH_PARENT, max(1, (0.7f * d).toInt())))

        // 3. Iconic BB10 10.3 bottom white bar: [Icon] [Title] [Lock?] [×]
        val footerHeight = (30 * d).toInt()
        val footer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_card_footer_bg))
            setPadding((6 * d).toInt(), 0, (2 * d).toInt(), 0)
        }

        val smallIconSize = (18 * d).toInt()
        footerIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LayoutParams(smallIconSize, smallIconSize).apply {
                marginEnd = (6 * d).toInt()
            }
        }

        footerTitle = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.bb10_card_footer_text))
            textSize = 11.8f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }

        val lockSize = (13 * d).toInt()
        lockIndicator = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_lock_small)
            visibility = GONE
            layoutParams = LayoutParams(lockSize, lockSize).apply {
                marginStart = (4 * d).toInt()
            }
        }

        val closeBtnSize = (28 * d).toInt()
        closeButton = ImageButton(context).apply {
            setImageResource(R.drawable.ic_bb10_card_close)
            background = ContextCompat.getDrawable(context, R.drawable.bg_icon_focus_selector)
            scaleType = ImageView.ScaleType.CENTER
            val pad = (5 * d).toInt()
            setPadding(pad, pad, pad, pad)
            layoutParams = LayoutParams(closeBtnSize, closeBtnSize)
        }

        footer.addView(footerIcon)
        footer.addView(footerTitle)
        footer.addView(lockIndicator)
        footer.addView(closeButton)
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, footerHeight))

        setOnClickListener {
            boundTask?.let { task -> onCardClick?.invoke(task, this) }
        }
        setOnLongClickListener {
            val task = boundTask ?: return@setOnLongClickListener false
            onCardLongClick?.invoke(task, this)
            true
        }
        closeButton.setOnClickListener {
            val task = boundTask ?: return@setOnClickListener
            closeButton.isEnabled = false
            isEnabled = false
            // Dispatch task removal immediately so concurrent refreshes can never cancel close
            onCloseClick?.invoke(task)
        }
    }

    fun bind(task: ActiveFrameTask) {
        // Reset interactive & transform state in case view was recycled or mid-animation
        animate().cancel()
        isEnabled = true
        isClickable = true
        isLongClickable = true
        isFocusable = true
        closeButton.isEnabled = true
        closeButton.isClickable = true
        translationZ = 0f
        alpha = 1f
        scaleX = 1f
        scaleY = 1f

        boundTask = task
        footerIcon.setImageBitmap(task.icon)
        footerTitle.text = task.title
        closeButton.contentDescription = context.getString(R.string.cd_close_active_frame, task.title)
        lockIndicator.visibility = if (task.isLocked) VISIBLE else GONE

        val snap = task.snapshot
        if (snap != null && !snap.isRecycled) {
            snapshotImage.visibility = VISIBLE
            fallbackIcon.visibility = GONE
            snapshotImage.setSnapshot(snap, task.topContentInsetPx)
        } else {
            snapshotImage.setSnapshot(null, 0)
            snapshotImage.visibility = GONE
            fallbackIcon.visibility = VISIBLE
            fallbackIcon.setImageBitmap(task.icon)
            previewContainer.setBackgroundColor(task.fallbackColor)
        }
    }

    /**
     * Disables all touch/focus targets and lowers Z below surviving cards during fade-out.
     */
    fun markDying() {
        isEnabled = false
        isClickable = false
        isLongClickable = false
        isFocusable = false
        closeButton.isEnabled = false
        closeButton.isClickable = false
        translationZ = -2f * d
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val half = borderPaint.strokeWidth / 2f
        borderRect.set(half, half, width - half, height - half)
        canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, borderPaint)
    }

    /**
     * Renders a [Bitmap] (including HardwareBuffer-backed `Config.HARDWARE` bitmaps) scaled to
     * cover the card width & height while top-aligning right below the status-bar inset.
     */
    private class TopCropSnapshotView(context: Context) : ImageView(context) {

        private val drawMatrix = Matrix()
        private var currentBitmap: Bitmap? = null
        private var topInsetPx: Int = 0

        init {
            scaleType = ScaleType.MATRIX
        }

        fun setSnapshot(bitmap: Bitmap?, topInset: Int) {
            if (currentBitmap === bitmap && topInsetPx == topInset) return
            currentBitmap = bitmap
            topInsetPx = topInset
            setImageBitmap(bitmap)
            recomputeMatrix()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            recomputeMatrix()
        }

        private fun recomputeMatrix() {
            val bmp = currentBitmap
            if (bmp == null || bmp.isRecycled || width <= 0 || height <= 0) return

            val bw = bmp.width.toFloat()
            val bh = bmp.height.toFloat()
            if (bw <= 0f || bh <= 0f) return

            val safeCropTop = topInsetPx.coerceIn(0, (bh * 0.2f).toInt()).toFloat()
            val srcH = (bh - safeCropTop).coerceAtLeast(1f)

            val vw = width.toFloat()
            val vh = height.toFloat()

            val scale = max(vw / bw, vh / srcH)
            val dx = (vw - bw * scale) * 0.5f
            val dy = -safeCropTop * scale

            drawMatrix.reset()
            drawMatrix.postScale(scale, scale)
            drawMatrix.postTranslate(dx, dy)
            imageMatrix = drawMatrix
        }
    }
}
