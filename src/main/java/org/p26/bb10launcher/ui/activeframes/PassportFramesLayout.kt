/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import org.p26.bb10launcher.model.ActiveFrameTask
import kotlin.math.roundToInt

/**
 * Custom ViewGroup implementing BlackBerry Passport OS 10.3's exact Active Frames grid & reflow:
 *
 * Base cell grid is ALWAYS `3 columns × 2 rows` (`colW = (W - 2*gap)/3`, `rowH = (H - gap)/2`):
 * - 1..6 tasks: placed sequentially left-to-right, top-to-bottom in the fixed 3×2 grid.
 * - 7 tasks: Slots 0..4 occupy full `colW × rowH` cells; `(Row 1, Col 2)` splits vertically into 2.
 * - 8 tasks: Slots 0..3 occupy full `colW × rowH` cells; `(Row 1, Col 1)` & `(Row 1, Col 2)` split
 *   into 4 half-height cards ordered row-by-row (Slots 4,5 top half; Slots 6,7 bottom half).
 * - >8 tasks: First 8 in the Passport 8-card screen; tasks 9..N in scrollable 3-column rows below.
 */
class PassportFramesLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    interface CardListener {
        fun onCardClicked(task: ActiveFrameTask, cardView: ActiveFrameCardView)
        fun onCardLongClicked(task: ActiveFrameTask, cardView: ActiveFrameCardView)
        fun onCardCloseClicked(task: ActiveFrameTask)
    }

    private val d = resources.displayMetrics.density
    private val padH = (7 * d).toInt()
    private val padTop = (6 * d).toInt()
    private val padBottom = (10 * d).toInt()
    private val gap = (6.5f * d).toInt()

    private var viewportHeightPx: Int = 0
    private var lastTotalW: Int = 0
    private var lastViewportH: Int = 0
    private var tasks: List<ActiveFrameTask> = emptyList()

    private val targetSlotByTaskId = HashMap<Int, Rect>()
    private val displayedSlotByTaskId = HashMap<Int, Rect>()
    private val animStartSlotByTaskId = HashMap<Int, Rect>()
    private val viewByTaskId = LinkedHashMap<Int, ActiveFrameCardView>()
    private val dyingViews = HashMap<ActiveFrameCardView, Rect>()

    private var reflowAnimator: ValueAnimator? = null
    private var pendingAnimatedReflow: Boolean = false
    private var shouldStartReflowInLayout: Boolean = false

    var cardListener: CardListener? = null
    var onEmptyAreaClick: (() -> Unit)? = null
    var onEmptyAreaLongClick: (() -> Unit)? = null

    init {
        clipChildren = false
        clipToPadding = false
        isClickable = true
        isLongClickable = true
        setOnClickListener { onEmptyAreaClick?.invoke() }
        setOnLongClickListener {
            onEmptyAreaLongClick?.invoke()
            true
        }
    }

    fun setViewportHeight(heightPx: Int) {
        if (viewportHeightPx != heightPx && heightPx > 0) {
            viewportHeightPx = heightPx
            if (!isInLayout) {
                requestLayout()
            }
        }
    }

    fun submitTasks(newTasks: List<ActiveFrameTask>) {
        val hadExistingCards = viewByTaskId.isNotEmpty()
        val prevIds = viewByTaskId.keys.toList()
        val newIds = newTasks.map { it.taskId }
        val structureChanged = hadExistingCards && prevIds != newIds

        tasks = newTasks
        val activeSet = newIds.toHashSet()

        // Transition removed cards into non-interactive fade-out views underneath surviving cards
        val iter = viewByTaskId.entries.iterator()
        while (iter.hasNext()) {
            val (taskId, card) = iter.next()
            if (taskId !in activeSet) {
                iter.remove()
                targetSlotByTaskId.remove(taskId)
                animStartSlotByTaskId.remove(taskId)
                val lastRect = displayedSlotByTaskId.remove(taskId)
                    ?: Rect(card.left, card.top, card.right, card.bottom)

                if (isAttachedToWindow && lastRect.width() > 0 && lastRect.height() > 0) {
                    card.markDying()
                    dyingViews[card] = Rect(lastRect)
                    card.animate().cancel()
                    card.animate()
                        .alpha(0f)
                        .scaleX(0.92f)
                        .scaleY(0.92f)
                        .setDuration(130L)
                        .withEndAction {
                            dyingViews.remove(card)
                            removeView(card)
                        }
                        .start()
                } else {
                    removeView(card)
                }
            }
        }

        if (structureChanged && isAttachedToWindow) {
            reflowAnimator?.cancel()
            animStartSlotByTaskId.clear()
            for ((taskId, card) in viewByTaskId) {
                if (card.width > 0 && card.height > 0) {
                    val liveRect = Rect(card.left, card.top, card.right, card.bottom)
                    displayedSlotByTaskId[taskId] = liveRect
                    animStartSlotByTaskId[taskId] = Rect(liveRect)
                }
            }
            pendingAnimatedReflow = viewByTaskId.isNotEmpty()
        }

        for (task in newTasks) {
            val card = viewByTaskId.getOrPut(task.taskId) {
                ActiveFrameCardView(context).apply {
                    onCardClick = { t, v -> cardListener?.onCardClicked(t, v) }
                    onCardLongClick = { t, v -> cardListener?.onCardLongClicked(t, v) }
                    onCloseClick = { t -> cardListener?.onCardCloseClicked(t) }
                }.also { addView(it) }
            }
            card.bind(task)
        }

        requestLayout()
    }

    fun hasTask(packageName: String, userId: Int): Boolean {
        return tasks.any { it.packageName == packageName && it.userId == userId }
    }

    fun computePredictableSlotRect(slotIndex: Int, totalCount: Int): Rect? {
        if (width <= 0) return null
        val vh = viewportHeightPx.takeIf { it > 0 } ?: height
        if (vh <= 0) return null
        val rects = computeSlots(totalCount.coerceAtLeast(1), width, vh)
        return rects.getOrNull(slotIndex)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalW = MeasureSpec.getSize(widthMeasureSpec)
        val specH = MeasureSpec.getSize(heightMeasureSpec)
        val vh = viewportHeightPx.takeIf { it > 0 } ?: specH

        // If container dimensions changed (rotation / multi-window / inset update), discard any
        // stale previous-orientation animation rects and snap cleanly to the new viewport.
        val sizeChanged = (lastTotalW > 0 && totalW != lastTotalW) ||
            (lastViewportH > 0 && vh != lastViewportH)
        lastTotalW = totalW
        lastViewportH = vh

        if (sizeChanged) {
            reflowAnimator?.cancel()
            pendingAnimatedReflow = false
            shouldStartReflowInLayout = false
            animStartSlotByTaskId.clear()
            clearDyingViewsImmediate()
        }

        for ((dyingCard, dyingRect) in dyingViews) {
            dyingCard.measure(
                MeasureSpec.makeMeasureSpec(dyingRect.width().coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(dyingRect.height().coerceAtLeast(1), MeasureSpec.EXACTLY),
            )
        }

        targetSlotByTaskId.clear()
        if (tasks.isEmpty() || totalW <= 0 || vh <= 0) {
            pendingAnimatedReflow = false
            shouldStartReflowInLayout = false
            animStartSlotByTaskId.clear()
            setMeasuredDimension(totalW, vh.coerceAtLeast(specH))
            return
        }

        val rects = computeSlots(tasks.size, totalW, vh)
        var maxBottom = vh
        var anyMoving = false

        for (i in tasks.indices) {
            val task = tasks[i]
            val targetRect = rects.getOrNull(i) ?: continue
            targetSlotByTaskId[task.taskId] = targetRect

            val startRect = animStartSlotByTaskId[task.taskId]
            val activeRect = if (pendingAnimatedReflow && startRect != null && startRect != targetRect) {
                anyMoving = true
                startRect
            } else {
                if (sizeChanged || reflowAnimator?.isRunning != true || startRect == null) {
                    displayedSlotByTaskId[task.taskId] = Rect(targetRect)
                }
                displayedSlotByTaskId[task.taskId] ?: targetRect
            }

            val card = viewByTaskId[task.taskId] ?: continue
            card.measure(
                MeasureSpec.makeMeasureSpec(activeRect.width().coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(activeRect.height().coerceAtLeast(1), MeasureSpec.EXACTLY),
            )
            if (targetRect.bottom + padBottom > maxBottom) {
                maxBottom = targetRect.bottom + padBottom
            }
        }

        shouldStartReflowInLayout = pendingAnimatedReflow && anyMoving
        setMeasuredDimension(totalW, maxBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for ((dyingCard, rect) in dyingViews) {
            dyingCard.layout(rect.left, rect.top, rect.right, rect.bottom)
        }
        for ((taskId, card) in viewByTaskId) {
            val rect = displayedSlotByTaskId[taskId] ?: targetSlotByTaskId[taskId] ?: continue
            card.layout(rect.left, rect.top, rect.right, rect.bottom)
        }

        if (pendingAnimatedReflow) {
            pendingAnimatedReflow = false
            if (shouldStartReflowInLayout) {
                shouldStartReflowInLayout = false
                startReflowAnimation()
            } else {
                animStartSlotByTaskId.clear()
            }
        }
    }

    private fun startReflowAnimation() {
        reflowAnimator?.cancel()
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = REFLOW_DURATION_MS
            interpolator = DecelerateInterpolator(1.75f)
            addUpdateListener { va ->
                val f = va.animatedFraction
                if (f <= 0f) return@addUpdateListener
                for ((taskId, card) in viewByTaskId) {
                    val target = targetSlotByTaskId[taskId] ?: continue
                    val start = animStartSlotByTaskId[taskId] ?: target
                    val cur = displayedSlotByTaskId.getOrPut(taskId) { Rect(target) }
                    cur.set(
                        lerpInt(start.left, target.left, f),
                        lerpInt(start.top, target.top, f),
                        lerpInt(start.right, target.right, f),
                        lerpInt(start.bottom, target.bottom, f),
                    )
                    card.measure(
                        MeasureSpec.makeMeasureSpec(cur.width().coerceAtLeast(1), MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(cur.height().coerceAtLeast(1), MeasureSpec.EXACTLY),
                    )
                    card.layout(cur.left, cur.top, cur.right, cur.bottom)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (reflowAnimator === animation) {
                        animStartSlotByTaskId.clear()
                    }
                }
            })
        }
        reflowAnimator = animator
        animator.start()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        reflowAnimator?.cancel()
        reflowAnimator = null
        pendingAnimatedReflow = false
        shouldStartReflowInLayout = false
        animStartSlotByTaskId.clear()
        clearDyingViewsImmediate()
    }

    private fun clearDyingViewsImmediate() {
        if (dyingViews.isNotEmpty()) {
            val copy = dyingViews.keys.toList()
            dyingViews.clear()
            for (v in copy) {
                v.animate().cancel()
                removeView(v)
            }
        }
    }

    private fun computeSlots(count: Int, totalW: Int, viewportH: Int): List<Rect> {
        val w = (totalW - padH * 2).coerceAtLeast(16)
        val h = (viewportH - padTop - padBottom).coerceAtLeast(16)
        val x0 = padH
        val y0 = padTop

        val cw = ((w - gap * 2) / 3).coerceAtLeast(1)
        val rowH = ((h - gap) / 2).coerceAtLeast(1)
        val smallH = ((rowH - gap) / 2).coerceAtLeast(1)

        val x1 = x0 + cw + gap
        val x2 = x0 + 2 * (cw + gap)
        val y1 = y0 + rowH + gap
        val y1Bottom = y1 + smallH + gap
        val row1BottomEdge = (y1 + rowH).coerceAtLeast(y1Bottom + 1)

        val out = ArrayList<Rect>(count)

        when {
            count <= 6 -> {
                for (i in 0 until count) {
                    val col = i % 3
                    val row = i / 3
                    val left = x0 + col * (cw + gap)
                    val top = y0 + row * (rowH + gap)
                    out += Rect(left, top, left + cw, top + rowH)
                }
            }
            count == 7 -> {
                out += Rect(x0, y0, x0 + cw, y0 + rowH)
                out += Rect(x1, y0, x1 + cw, y0 + rowH)
                out += Rect(x2, y0, x2 + cw, y0 + rowH)
                out += Rect(x0, y1, x0 + cw, row1BottomEdge)
                out += Rect(x1, y1, x1 + cw, row1BottomEdge)
                out += Rect(x2, y1, x2 + cw, y1 + smallH)
                out += Rect(x2, y1Bottom, x2 + cw, row1BottomEdge)
            }
            else -> {
                out += Rect(x0, y0, x0 + cw, y0 + rowH)
                out += Rect(x1, y0, x1 + cw, y0 + rowH)
                out += Rect(x2, y0, x2 + cw, y0 + rowH)
                out += Rect(x0, y1, x0 + cw, row1BottomEdge)
                out += Rect(x1, y1, x1 + cw, y1 + smallH)
                out += Rect(x2, y1, x2 + cw, y1 + smallH)
                out += Rect(x1, y1Bottom, x1 + cw, row1BottomEdge)
                out += Rect(x2, y1Bottom, x2 + cw, row1BottomEdge)

                val extraRowH = (h * 0.34f).toInt().coerceAtLeast((110 * d).toInt())
                val startExtraY = row1BottomEdge + gap
                for (i in 8 until count) {
                    val extraIdx = i - 8
                    val col = extraIdx % 3
                    val row = extraIdx / 3
                    val left = x0 + col * (cw + gap)
                    val top = startExtraY + row * (extraRowH + gap)
                    out += Rect(left, top, left + cw, top + extraRowH)
                }
            }
        }
        return out
    }

    private fun lerpInt(a: Int, b: Int, t: Float): Int = (a + (b - a) * t).roundToInt()

    companion object {
        private const val REFLOW_DURATION_MS = 210L
    }
}
