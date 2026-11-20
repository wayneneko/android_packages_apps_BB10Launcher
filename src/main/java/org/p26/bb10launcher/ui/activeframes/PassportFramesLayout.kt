/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.ViewGroup
import org.p26.bb10launcher.model.ActiveFrameTask

/**
 * Custom ViewGroup implementing BlackBerry Passport OS 10.3's dynamic adaptive Active Frames grid:
 * - 1 task  -> 1 large centered frame
 * - 2 tasks -> 2 side-by-side frames
 * - 3-4     -> 2x2 grid
 * - 5       -> 3 top + 2 bottom
 * - 6       -> 3x2 grid
 * - 7       -> 3 top + [Col0 tall | Col1 tall | Col2 2-stacked]
 * - 8       -> Exact Passport 10.3 8-card hero screen:
 *              3 top + [Col0 tall | Col1 2-stacked | Col2 2-stacked]
 * - >8      -> First 8 in Passport hero screen, tasks 9..N in scrollable 3-column rows below.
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
    private val padH = (10 * d).toInt()
    private val padTop = (6 * d).toInt()
    private val padBottom = (8 * d).toInt()
    private val gap = (8.5f * d).toInt()

    private var viewportHeightPx: Int = 0
    private var tasks: List<ActiveFrameTask> = emptyList()
    private var slotBounds: List<Rect> = emptyList()
    private val viewByTaskId = LinkedHashMap<Int, ActiveFrameCardView>()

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
            requestLayout()
        }
    }

    fun submitTasks(newTasks: List<ActiveFrameTask>) {
        tasks = newTasks

        // Prune removed task views
        val activeIds = newTasks.asSequence().map { it.taskId }.toHashSet()
        val iter = viewByTaskId.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in activeIds) {
                removeView(entry.value)
                iter.remove()
            }
        }

        // Reorder/create views matching recency order
        for ((index, task) in newTasks.withIndex()) {
            val card = viewByTaskId.getOrPut(task.taskId) {
                ActiveFrameCardView(context).apply {
                    onCardClick = { t, v -> cardListener?.onCardClicked(t, v) }
                    onCardLongClick = { t, v -> cardListener?.onCardLongClicked(t, v) }
                    onCloseClick = { t -> cardListener?.onCardCloseClicked(t) }
                }.also { addView(it) }
            }
            card.bind(task)
            // Ensure child index matches task order
            if (getChildAt(index) !== card) {
                removeView(card)
                addView(card, index)
            }
        }

        requestLayout()
    }

    fun getCardViewForPackage(packageName: String): ActiveFrameCardView? {
        for (i in 0 until childCount) {
            val card = getChildAt(i) as? ActiveFrameCardView ?: continue
            if (card.boundTask?.packageName == packageName) return card
        }
        return null
    }

    /**
     * Computes the local bounds of [slotIndex] for a hypothetical [totalCount] tasks even before
     * a layout pass finishes (used by GestureNavContract on swipe-up to Home).
     */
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

        if (tasks.isEmpty() || totalW <= 0 || vh <= 0) {
            slotBounds = emptyList()
            setMeasuredDimension(totalW, vh.coerceAtLeast(specH))
            return
        }

        val rects = computeSlots(tasks.size, totalW, vh)
        slotBounds = rects

        var maxBottom = vh
        for (i in 0 until childCount) {
            val rect = rects.getOrNull(i) ?: continue
            val child = getChildAt(i)
            child.measure(
                MeasureSpec.makeMeasureSpec(rect.width(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(rect.height(), MeasureSpec.EXACTLY),
            )
            if (rect.bottom + padBottom > maxBottom) {
                maxBottom = rect.bottom + padBottom
            }
        }

        setMeasuredDimension(totalW, maxBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val rect = slotBounds.getOrNull(i) ?: continue
            getChildAt(i).layout(rect.left, rect.top, rect.right, rect.bottom)
        }
    }

    private fun computeSlots(count: Int, totalW: Int, viewportH: Int): List<Rect> {
        val w = (totalW - padH * 2).coerceAtLeast(1)
        val h = (viewportH - padTop - padBottom).coerceAtLeast(1)
        val x0 = padH
        val y0 = padTop
        val out = ArrayList<Rect>(count)

        when (count) {
            1 -> {
                val cw = (w * 0.74f).toInt()
                val ch = (h * 0.78f).toInt()
                val left = x0 + (w - cw) / 2
                val top = y0 + (h - ch) / 2
                out += Rect(left, top, left + cw, top + ch)
            }
            2 -> {
                val cw = (w - gap) / 2
                val ch = (h * 0.68f).toInt()
                val top = y0 + (h - ch) / 2
                out += Rect(x0, top, x0 + cw, top + ch)
                out += Rect(x0 + cw + gap, top, x0 + cw + gap + cw, top + ch)
            }
            3, 4 -> {
                val cw = (w - gap) / 2
                val ch = (h - gap) / 2
                for (i in 0 until count) {
                    val col = i % 2
                    val row = i / 2
                    val left = x0 + col * (cw + gap)
                    val top = y0 + row * (ch + gap)
                    out += Rect(left, top, left + cw, top + ch)
                }
            }
            5 -> {
                val col3W = (w - gap * 2) / 3
                val col2W = (w - gap) / 2
                val rowH = (h - gap) / 2
                for (col in 0..2) {
                    val left = x0 + col * (col3W + gap)
                    out += Rect(left, y0, left + col3W, y0 + rowH)
                }
                val y1 = y0 + rowH + gap
                for (col in 0..1) {
                    val left = x0 + col * (col2W + gap)
                    out += Rect(left, y1, left + col2W, y1 + rowH)
                }
            }
            6 -> {
                val cw = (w - gap * 2) / 3
                val ch = (h - gap) / 2
                for (i in 0 until 6) {
                    val col = i % 3
                    val row = i / 3
                    val left = x0 + col * (cw + gap)
                    val top = y0 + row * (ch + gap)
                    out += Rect(left, top, left + cw, top + ch)
                }
            }
            7 -> {
                val cw = (w - gap * 2) / 3
                val topH = ((h - gap) * 0.46f).toInt()
                val botH = h - gap - topH
                val smallH = (botH - gap) / 2
                // Top row: 3 tall cards
                for (col in 0..2) {
                    val left = x0 + col * (cw + gap)
                    out += Rect(left, y0, left + cw, y0 + topH)
                }
                val y1 = y0 + topH + gap
                // Col 0 & Col 1: tall cards
                out += Rect(x0, y1, x0 + cw, y1 + botH)
                out += Rect(x0 + cw + gap, y1, x0 + cw + gap + cw, y1 + botH)
                // Col 2: 2 stacked cards
                val x2 = x0 + 2 * (cw + gap)
                out += Rect(x2, y1, x2 + cw, y1 + smallH)
                out += Rect(x2, y1 + smallH + gap, x2 + cw, y1 + botH)
            }
            else -> {
                // Count >= 8: First 8 in authentic Passport 10.3 hero layout
                val cw = (w - gap * 2) / 3
                val topH = ((h - gap) * 0.46f).toInt()
                val botH = h - gap - topH
                val smallH = (botH - gap) / 2
                // Slots 0, 1, 2: Top row
                for (col in 0..2) {
                    val left = x0 + col * (cw + gap)
                    out += Rect(left, y0, left + cw, y0 + topH)
                }
                val y1 = y0 + topH + gap
                // Slot 3: Col 0 tall card
                out += Rect(x0, y1, x0 + cw, y1 + botH)
                // Slots 4, 5: Col 1 stacked
                val x1 = x0 + cw + gap
                out += Rect(x1, y1, x1 + cw, y1 + smallH)
                out += Rect(x1, y1 + smallH + gap, x1 + cw, y1 + botH)
                // Slots 6, 7: Col 2 stacked
                val x2 = x0 + 2 * (cw + gap)
                out += Rect(x2, y1, x2 + cw, y1 + smallH)
                out += Rect(x2, y1 + smallH + gap, x2 + cw, y1 + botH)

                // Overflow tasks (index 8..count-1): scrollable 3-column rows below
                val extraRowH = (h * 0.34f).toInt().coerceAtLeast((110 * d).toInt())
                val startExtraY = y0 + h + gap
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
}
