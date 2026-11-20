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
 * Custom ViewGroup implementing BlackBerry Passport OS 10.3's dynamic adaptive Active Frames grid.
 * Maps slots by taskId rather than child index to avoid detach/reattach churn when tasks reorder.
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
    private val slotByTaskId = HashMap<Int, Rect>()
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

        val activeIds = newTasks.asSequence().map { it.taskId }.toHashSet()
        val iter = viewByTaskId.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in activeIds) {
                removeView(entry.value)
                iter.remove()
            }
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

        slotByTaskId.clear()
        if (tasks.isEmpty() || totalW <= 0 || vh <= 0) {
            setMeasuredDimension(totalW, vh.coerceAtLeast(specH))
            return
        }

        val rects = computeSlots(tasks.size, totalW, vh)
        var maxBottom = vh
        for (i in tasks.indices) {
            val task = tasks[i]
            val rect = rects.getOrNull(i) ?: continue
            slotByTaskId[task.taskId] = rect
            val card = viewByTaskId[task.taskId] ?: continue
            card.measure(
                MeasureSpec.makeMeasureSpec(rect.width().coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(rect.height().coerceAtLeast(1), MeasureSpec.EXACTLY),
            )
            if (rect.bottom + padBottom > maxBottom) {
                maxBottom = rect.bottom + padBottom
            }
        }

        setMeasuredDimension(totalW, maxBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val child = getChildAt(i) as? ActiveFrameCardView ?: continue
            val taskId = child.boundTask?.taskId ?: continue
            val rect = slotByTaskId[taskId] ?: continue
            child.layout(rect.left, rect.top, rect.right, rect.bottom)
        }
    }

    private fun computeSlots(count: Int, totalW: Int, viewportH: Int): List<Rect> {
        val w = (totalW - padH * 2).coerceAtLeast(16)
        val h = (viewportH - padTop - padBottom).coerceAtLeast(16)
        val x0 = padH
        val y0 = padTop
        val out = ArrayList<Rect>(count)

        when (count) {
            1 -> {
                val cw = (w * 0.74f).toInt().coerceAtLeast(1)
                val ch = (h * 0.78f).toInt().coerceAtLeast(1)
                val left = x0 + (w - cw) / 2
                val top = y0 + (h - ch) / 2
                out += Rect(left, top, left + cw, top + ch)
            }
            2 -> {
                val cw = ((w - gap) / 2).coerceAtLeast(1)
                val ch = (h * 0.68f).toInt().coerceAtLeast(1)
                val top = y0 + (h - ch) / 2
                out += Rect(x0, top, x0 + cw, top + ch)
                out += Rect(x0 + cw + gap, top, x0 + cw + gap + cw, top + ch)
            }
            3, 4 -> {
                val cw = ((w - gap) / 2).coerceAtLeast(1)
                val ch = ((h - gap) / 2).coerceAtLeast(1)
                for (i in 0 until count) {
                    val col = i % 2
                    val row = i / 2
                    val left = x0 + col * (cw + gap)
                    val top = y0 + row * (ch + gap)
                    out += Rect(left, top, left + cw, top + ch)
                }
            }
            5 -> {
                val col3W = ((w - gap * 2) / 3).coerceAtLeast(1)
                val col2W = ((w - gap) / 2).coerceAtLeast(1)
                val rowH = ((h - gap) / 2).coerceAtLeast(1)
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
                val cw = ((w - gap * 2) / 3).coerceAtLeast(1)
                val ch = ((h - gap) / 2).coerceAtLeast(1)
                for (i in 0 until 6) {
                    val col = i % 3
                    val row = i / 3
                    val left = x0 + col * (cw + gap)
                    val top = y0 + row * (ch + gap)
                    out += Rect(left, top, left + cw, top + ch)
                }
            }
            7 -> {
                val cw = ((w - gap * 2) / 3).coerceAtLeast(1)
                val topH = ((h - gap) * 0.46f).toInt().coerceAtLeast(1)
                val botH = (h - gap - topH).coerceAtLeast(1)
                val smallH = ((botH - gap) / 2).coerceAtLeast(1)
                for (col in 0..2) {
                    val left = x0 + col * (cw + gap)
                    out += Rect(left, y0, left + cw, y0 + topH)
                }
                val y1 = y0 + topH + gap
                out += Rect(x0, y1, x0 + cw, y1 + botH)
                out += Rect(x0 + cw + gap, y1, x0 + cw + gap + cw, y1 + botH)
                val x2 = x0 + 2 * (cw + gap)
                out += Rect(x2, y1, x2 + cw, y1 + smallH)
                out += Rect(x2, y1 + smallH + gap, x2 + cw, (y1 + botH).coerceAtLeast(y1 + smallH + gap + 1))
            }
            else -> {
                val cw = ((w - gap * 2) / 3).coerceAtLeast(1)
                val topH = ((h - gap) * 0.46f).toInt().coerceAtLeast(1)
                val botH = (h - gap - topH).coerceAtLeast(1)
                val smallH = ((botH - gap) / 2).coerceAtLeast(1)
                for (col in 0..2) {
                    val left = x0 + col * (cw + gap)
                    out += Rect(left, y0, left + cw, y0 + topH)
                }
                val y1 = y0 + topH + gap
                out += Rect(x0, y1, x0 + cw, y1 + botH)
                val x1 = x0 + cw + gap
                val bottomCellBottom = (y1 + botH).coerceAtLeast(y1 + smallH + gap + 1)
                out += Rect(x1, y1, x1 + cw, y1 + smallH)
                out += Rect(x1, y1 + smallH + gap, x1 + cw, bottomCellBottom)
                val x2 = x0 + 2 * (cw + gap)
                out += Rect(x2, y1, x2 + cw, y1 + smallH)
                out += Rect(x2, y1 + smallH + gap, x2 + cw, bottomCellBottom)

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
