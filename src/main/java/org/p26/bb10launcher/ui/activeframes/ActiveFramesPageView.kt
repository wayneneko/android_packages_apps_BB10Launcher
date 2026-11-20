/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.content.Context
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ScrollView
import org.p26.bb10launcher.model.ActiveFrameTask
import kotlin.math.abs

/**
 * Page 1 (Center Home): BlackBerry 10 Active Frames container.
 *
 * Hosts [PassportFramesLayout] inside a direction-locked vertical [ScrollView] so:
 * - 0 tasks -> pure unobstructed BB10 10.3 wallpaper
 * - 1..8 tasks -> zero vertical scroll, pure Passport adaptive layout on 1 screen
 * - >8 tasks -> smooth vertical scroll with strict slope lock so horizontal swipes to
 *   BlackBerry Hub (right) or App Grid (left) never misfire.
 */
class ActiveFramesPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var onWallpaperLongPress: (() -> Unit)? = null

    private val scrollView: DirectionLockedScrollView
    val framesLayout: PassportFramesLayout

    private var taskCount: Int = 0

    init {
        clipChildren = false
        clipToPadding = false

        framesLayout = PassportFramesLayout(context).apply {
            onEmptyAreaLongClick = { onWallpaperLongPress?.invoke() }
        }

        scrollView = DirectionLockedScrollView(context).apply {
            isFillViewport = true
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(
                framesLayout,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }

        addView(
            scrollView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
    }

    fun submitTasks(
        tasks: List<ActiveFrameTask>,
        listener: PassportFramesLayout.CardListener,
    ) {
        taskCount = tasks.size
        framesLayout.cardListener = listener
        framesLayout.submitTasks(tasks)
        if (tasks.size <= 8 && scrollView.scrollY != 0) {
            scrollView.scrollTo(0, 0)
        }
    }

    fun getActiveFrameCount(): Int = taskCount

    /**
     * Computes the exact screen-space [RectF] where [packageName]'s Active Frame card sits (or
     * Slot 0 when minimizing a newly opened app), enabling Android's GestureNavContract to
     * shrink the closing window smoothly into that Active Frame card.
     */
    fun resolveGestureTargetScreenRect(packageName: String): RectF? {
        if (width <= 0 || height <= 0) return null

        val loc = IntArray(2)
        // 1. Check if an existing card for this package is already laid out on screen
        val existingCard = framesLayout.getCardViewForPackage(packageName)
        if (existingCard != null && existingCard.width > 0 && existingCard.height > 0) {
            existingCard.getLocationOnScreen(loc)
            return RectF(
                loc[0].toFloat(),
                loc[1].toFloat(),
                (loc[0] + existingCard.width).toFloat(),
                (loc[1] + existingCard.height).toFloat(),
            )
        }

        // 2. Newly minimized app becomes Slot 0 in (taskCount + 1) layout
        val predictedCount = (taskCount + 1).coerceAtLeast(1)
        val localRect = framesLayout.computePredictableSlotRect(0, predictedCount) ?: return null
        framesLayout.getLocationOnScreen(loc)
        return RectF(
            (loc[0] + localRect.left).toFloat(),
            (loc[1] + localRect.top - scrollView.scrollY).toFloat(),
            (loc[0] + localRect.right).toFloat(),
            (loc[1] + localRect.bottom - scrollView.scrollY).toFloat(),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val availH = (h - paddingTop - paddingBottom).coerceAtLeast(0)
        framesLayout.setViewportHeight(availH)
    }

    override fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
        super.setPadding(left, top, right, bottom)
        val availH = (height - top - bottom).coerceAtLeast(0)
        if (availH > 0) {
            framesLayout.setViewportHeight(availH)
        }
    }

    /**
     * Vertical ScrollView that yields horizontal gestures cleanly to ViewPager2 unless
     * content actually overflows (>8 cards) AND vertical movement clearly dominates (`dy > 1.35 * dx`).
     */
    private class DirectionLockedScrollView(context: Context) : ScrollView(context) {

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var lockedHorizontal = false

        private fun canActuallyScrollVertically(): Boolean {
            val child = getChildAt(0) ?: return false
            return child.measuredHeight > (height - paddingTop - paddingBottom + 2)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!canActuallyScrollVertically()) {
                return false
            }

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    lockedHorizontal = false
                    super.onInterceptTouchEvent(ev)
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (lockedHorizontal) return false
                    val dx = abs(ev.x - downX)
                    val dy = abs(ev.y - downY)
                    if (dx > touchSlop && dx >= dy) {
                        lockedHorizontal = true
                        return false
                    }
                    if (dy > touchSlop && dy > dx * 1.35f) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return super.onInterceptTouchEvent(ev)
                    }
                    return false
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!canActuallyScrollVertically()) {
                return false
            }
            return super.onTouchEvent(ev)
        }
    }
}
