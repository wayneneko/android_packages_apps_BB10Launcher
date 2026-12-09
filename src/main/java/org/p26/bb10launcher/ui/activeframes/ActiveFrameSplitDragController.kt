/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.ActiveFrameTask
import org.p26.bb10launcher.ui.grid.DragLayerLayout
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Coordinates Path 2 floating-overlay Drag-to-Split in BB10 Active Frames:
 * - Locks `flowPager.isUserInputEnabled = false` and `requestDisallowInterceptTouchEvent(true)`
 *   immediately on long-press engage (BEFORE `ACTION_MOVE`) so `ViewPager2` can never steal
 *   horizontal drags toward Hub or App Grid.
 * - Preserves 100% existing stationary long-press behavior: releasing without dragging beyond
 *   [touchSlop] restores `flowPager.isUserInputEnabled = true` and opens the card action menu.
 * - Once dragged beyond [touchSlop], renders a hardware-accelerated floating preview inside the
 *   unclipped top-level [overlayContainer] (supporting `Config.HARDWARE` `TaskSnapshot` bitmaps and
 *   immune to live `TaskSnapshot` reflows inside `ActiveFramesPageView`), highlights hovered target
 *   cards with BB10 cyan `#0092CC`, and pairs on drop.
 */
class ActiveFrameSplitDragController(
    private val context: Context,
    private val dragLayer: DragLayerLayout,
    private val overlayContainer: FrameLayout,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun setPagerUserInputEnabled(enabled: Boolean)
        fun getActiveFramesPageView(): ActiveFramesPageView?
        fun onDragExceededSlop()
        fun onStationaryLongPress(task: ActiveFrameTask)
        fun onPairDroppedTasks(targetB: ActiveFrameTask, draggedA: ActiveFrameTask)
    }

    private class Session(
        val task: ActiveFrameTask,
        val sourceCard: ActiveFrameCardView,
        val engageRawX: Float,
        val engageRawY: Float,
        val initialOverlayLeft: Float,
        val initialOverlayTop: Float,
        val cardWidth: Int,
        val cardHeight: Int,
    ) {
        var hasExceededSlop: Boolean = false
        var floatingView: FloatingSplitDragCardView? = null
        var hoveredTargetTaskId: Int = -1
        var hoveredTargetTask: ActiveFrameTask? = null
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val scratchCardLoc = IntArray(2)
    private val scratchHostLoc = IntArray(2)

    private var session: Session? = null

    val isSessionActive: Boolean
        get() = session != null

    val isDraggingOverlay: Boolean
        get() = session?.hasExceededSlop == true

    fun beginArmedSession(
        task: ActiveFrameTask,
        sourceCard: ActiveFrameCardView,
        engageRawX: Float,
        engageRawY: Float,
    ) {
        cancel()
        if (task.isLaunchingPlaceholder || task.taskId < 0) return

        sourceCard.getLocationOnScreen(scratchCardLoc)
        overlayContainer.getLocationOnScreen(scratchHostLoc)
        val initialLeft = (scratchCardLoc[0] - scratchHostLoc[0]).toFloat()
        val initialTop = (scratchCardLoc[1] - scratchHostLoc[1]).toFloat()
        val w = sourceCard.width.coerceAtLeast(1)
        val h = sourceCard.height.coerceAtLeast(1)

        // Immediately lock ViewPager2 and parent interceptors BEFORE any ACTION_MOVE arrives!
        sourceCard.parent?.requestDisallowInterceptTouchEvent(true)
        callbacks.setPagerUserInputEnabled(false)

        session = Session(
            task = task,
            sourceCard = sourceCard,
            engageRawX = engageRawX,
            engageRawY = engageRawY,
            initialOverlayLeft = initialLeft,
            initialOverlayTop = initialTop,
            cardWidth = w,
            cardHeight = h,
        )
    }

    fun handleTouchEvent(event: MotionEvent): Boolean {
        val active = session ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - active.engageRawX
                val dy = event.rawY - active.engageRawY
                if (!active.hasExceededSlop) {
                    if (hypot(dx, dy) <= touchSlop) {
                        return true
                    }
                    active.hasExceededSlop = true
                    callbacks.onDragExceededSlop()
                    active.sourceCard.setDragSourceDimmed(true)
                    callbacks.getActiveFramesPageView()?.setDraggedSourceTaskId(active.task.taskId)

                    val floating = FloatingSplitDragCardView(
                        context = context,
                        task = active.task,
                        cardWidthPx = active.cardWidth,
                        cardHeightPx = active.cardHeight,
                    ).apply {
                        layoutParams = FrameLayout.LayoutParams(active.cardWidth, active.cardHeight)
                        pivotX = active.cardWidth * 0.5f
                        pivotY = active.cardHeight * 0.5f
                        scaleX = FLOATING_CARD_SCALE
                        scaleY = FLOATING_CARD_SCALE
                        alpha = FLOATING_CARD_ALPHA
                        elevation = 18f * context.resources.displayMetrics.density
                        translationX = active.initialOverlayLeft + dx
                        translationY = active.initialOverlayTop + dy
                    }
                    overlayContainer.addView(floating)
                    active.floatingView = floating
                } else {
                    active.floatingView?.apply {
                        translationX = active.initialOverlayLeft + dx
                        translationY = active.initialOverlayTop + dy
                    }
                }

                updateHoveredDropTarget(active, event.rawX, event.rawY)
                return true
            }

            MotionEvent.ACTION_UP -> {
                val exceeded = active.hasExceededSlop
                val dropTarget = active.hoveredTargetTask
                val draggedTask = active.task
                try {
                    cleanupSessionInternal()
                    if (!exceeded) {
                        callbacks.onStationaryLongPress(draggedTask)
                    } else if (dropTarget != null && dropTarget.taskId != draggedTask.taskId) {
                        dragLayer.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        callbacks.onPairDroppedTasks(targetB = dropTarget, draggedA = draggedTask)
                    }
                } finally {
                    cleanupSessionInternal()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cleanupSessionInternal()
                return true
            }
        }
        return true
    }

    fun cancel() {
        if (session != null) {
            cleanupSessionInternal()
        }
    }

    private fun updateHoveredDropTarget(active: Session, rawX: Float, rawY: Float) {
        val pageView = callbacks.getActiveFramesPageView()
        val hitCard = pageView?.findDropTargetCardAtRaw(
            rawX = rawX,
            rawY = rawY,
            excludeTaskId = active.task.taskId,
        )
        val hitTask = hitCard?.boundTask?.takeIf {
            it.taskId != active.task.taskId && !it.isLaunchingPlaceholder && it.taskId >= 0
        }
        val newTargetId = hitTask?.taskId ?: -1
        if (newTargetId != active.hoveredTargetTaskId) {
            active.hoveredTargetTaskId = newTargetId
            active.hoveredTargetTask = hitTask
            pageView?.setDropHighlightedTaskId(newTargetId)
            if (newTargetId >= 0) {
                dragLayer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
    }

    private fun cleanupSessionInternal() {
        val prev = session
        session = null
        try {
            prev?.floatingView?.let { fv ->
                if (fv.parent === overlayContainer) {
                    overlayContainer.removeView(fv)
                }
            }
            prev?.sourceCard?.setDragSourceDimmed(false)
            callbacks.getActiveFramesPageView()?.clearSplitDragVisuals()
        } finally {
            callbacks.setPagerUserInputEnabled(true)
        }
    }

    /**
     * Hardware-accelerated floating Active Frame preview card hosted in [overlayContainer].
     * Renders `Config.HARDWARE` `TaskSnapshot` bitmaps directly via GPU [Canvas] without software
     * bitmap copies.
     */
    private class FloatingSplitDragCardView(
        context: Context,
        private val task: ActiveFrameTask,
        cardWidthPx: Int,
        cardHeightPx: Int,
    ) : View(context) {

        private val d = resources.displayMetrics.density
        private val isNightMode =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        private val cornerRadiusPx = resources.getDimension(R.dimen.bb10_card_radius)

        private val stdFrac = ActiveFrameCardView.computeStandardFraction(cardHeightPx, resources)
        private val footerHeightPx = ActiveFrameCardView.computeFooterHeightPx(cardHeightPx, resources).toFloat()
        private val iconSizePx = lerp(
            resources.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_icon_size_compact).toFloat(),
            resources.getDimensionPixelSize(R.dimen.bb10_active_frame_footer_icon_size).toFloat(),
            stdFrac,
        )
        private val textSizePx = lerp(
            resources.getDimension(R.dimen.bb10_active_frame_footer_text_size_compact),
            resources.getDimension(R.dimen.bb10_active_frame_footer_text_size),
            stdFrac,
        )
        private val padStartPx = ActiveFrameCardView.footerPadStartPx(d).toFloat()
        private val padEndPx = (8f * d)
        private val iconGapPx = ActiveFrameCardView.footerIconGapPx(d).toFloat()
        private val fallbackIconSizePx = 38f * d
        private val seamHeightPx = max(1f, 0.65f * d)

        private val footerBgColor = ContextCompat.getColor(context, R.color.bb10_card_footer_bg)
        private val footerTextColor = ContextCompat.getColor(context, R.color.bb10_card_footer_text)
        private val matteVeilColor = ContextCompat.getColor(context, R.color.bb10_active_frame_matte_veil)
        private val innerFrameColor = ContextCompat.getColor(context, R.color.bb10_active_frame_inner_frame)
        private val seamColor = ContextCompat.getColor(
            context,
            if (isNightMode) R.color.bb10_active_frame_seam_dark else R.color.bb10_active_frame_seam_light,
        )

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val ambientBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = 56
        }
        private val innerFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = innerFrameColor
            style = Paint.Style.STROKE
            strokeWidth = max(1f, 0.75f * d)
        }
        private val footerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = footerBgColor
            style = Paint.Style.FILL
        }
        private val seamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = seamColor
            style = Paint.Style.FILL
        }
        private val accentStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.bb10_accent)
            style = Paint.Style.STROKE
            strokeWidth = 2f * d
        }
        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = footerTextColor
            typeface = ActiveFrameCardView.FOOTER_TYPEFACE
            textSize = textSizePx
        }

        private val previewRect = RectF()
        private val footerRect = RectF()
        private val borderRect = RectF()
        private val iconDstRect = RectF()
        private val scratchDstRect = RectF()
        private val iconSrcRect = Rect()
        private val scratchMatrix = Matrix()
        private val ellipsizedTitle: String

        init {
            isClickable = false
            isFocusable = false
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            val availTitleW = (cardWidthPx - padStartPx - iconSizePx - iconGapPx - padEndPx).coerceAtLeast(8f)
            ellipsizedTitle = TextUtils.ellipsize(
                task.title,
                titlePaint,
                availTitleW,
                TextUtils.TruncateAt.END,
            ).toString()
        }

        override fun onDraw(canvas: Canvas) {
            if (width <= 0 || height <= 0) return
            val w = width.toFloat()
            val h = height.toFloat()
            val previewBottom = (h - footerHeightPx).coerceAtLeast(1f)
            previewRect.set(0f, 0f, w, previewBottom)
            footerRect.set(0f, previewBottom, w, h)

            val snap = task.snapshot
            if (snap != null && !snap.isRecycled) {
                ActiveFrameCardView.drawFullSnapshotInto(
                    canvas = canvas,
                    bmp = snap,
                    letterboxLeft = task.letterboxLeftPx,
                    letterboxTop = task.letterboxTopPx,
                    letterboxRight = task.letterboxRightPx,
                    letterboxBottom = task.letterboxBottomPx,
                    surfaceColor = task.fallbackColor,
                    matteVeilColor = matteVeilColor,
                    viewport = previewRect,
                    bgPaint = bgPaint,
                    bitmapPaint = bitmapPaint,
                    ambientBitmapPaint = ambientBitmapPaint,
                    innerFramePaint = innerFramePaint,
                    scratchDstRect = scratchDstRect,
                    scratchMatrix = scratchMatrix,
                )
            } else {
                bgPaint.color = task.fallbackColor or 0xFF000000.toInt()
                canvas.drawRect(previewRect, bgPaint)
                val icon = task.icon
                if (!icon.isRecycled) {
                    val cx = previewRect.centerX()
                    val cy = previewRect.centerY()
                    val half = fallbackIconSizePx * 0.5f
                    iconDstRect.set(cx - half, cy - half, cx + half, cy + half)
                    iconSrcRect.set(0, 0, icon.width, icon.height)
                    canvas.drawBitmap(icon, iconSrcRect, iconDstRect, bitmapPaint)
                }
            }

            canvas.drawRect(footerRect, footerBgPaint)
            canvas.drawRect(0f, previewBottom, w, previewBottom + seamHeightPx, seamPaint)

            val footerCenterY = previewBottom + footerHeightPx * 0.5f
            val icon = task.icon
            if (!icon.isRecycled) {
                val halfIcon = iconSizePx * 0.5f
                iconDstRect.set(
                    padStartPx,
                    footerCenterY - halfIcon,
                    padStartPx + iconSizePx,
                    footerCenterY + halfIcon,
                )
                iconSrcRect.set(0, 0, icon.width, icon.height)
                canvas.drawBitmap(icon, iconSrcRect, iconDstRect, bitmapPaint)
            }

            if (ellipsizedTitle.isNotEmpty()) {
                val fm = titlePaint.fontMetrics
                val baseline = footerCenterY - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(ellipsizedTitle, padStartPx + iconSizePx + iconGapPx, baseline, titlePaint)
            }

            val halfStroke = accentStrokePaint.strokeWidth * 0.5f
            borderRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)
            canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, accentStrokePaint)
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    }

    companion object {
        private const val FLOATING_CARD_SCALE = 0.88f
        private const val FLOATING_CARD_ALPHA = 0.90f
    }
}
