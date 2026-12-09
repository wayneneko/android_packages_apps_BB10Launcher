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
import android.view.animation.PathInterpolator
import org.p26.bb10launcher.model.ActiveFrameTask
import org.p26.bb10launcher.model.AppEntry
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Custom ViewGroup implementing BlackBerry Passport OS 10.3's Active Frames grid & cohesive reflow:
 *
 * Base cell grid is ALWAYS `3 columns × 2 rows`, with `rowH` proportioned so each standard card's
 * preview viewport above the `30dp` title strip matches the display's true aspect ratio (`1:1`
 * square on Zinwa P26's `1440×1440` panel, clamped cleanly within `(H - gap)/2`):
 * - 1..6 tasks: placed sequentially left-to-right, top-to-bottom in the 3×2 grid.
 * - 7 tasks: Slots 0..4 occupy full `colW × rowH` cells; `(Row 1, Col 2)` splits vertically into 2.
 * - 8 tasks: Slots 0..3 occupy full `colW × rowH` cells; `(Row 1, Col 1)` & `(Row 1, Col 2)` split
 *   into 4 compact cards ordered row-by-row (Slots 4,5 top half; Slots 6,7 bottom half).
 * - >8 tasks: First 8 in the Passport 8-card screen; tasks 9..N in scrollable `colW × rowH` 3-col rows.
 *
 * During reflow, same-sized cards translate via subpixel GPU `translationX`/`translationY` with
 * zero per-frame `measure()` churn or ±1px width jitter, while resizing cards (`smallH <-> rowH`)
 * interpolate width & height directly along the unified BB10 curve.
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
    private val padH = (7f * d).roundToInt()
    private val minPadTop = (6f * d).roundToInt()
    private val minPadBottom = (10f * d).roundToInt()
    private val gap = (6.5f * d).roundToInt()

    private val reflowInterpolator = PathInterpolator(0.20f, 0f, 0.10f, 1f)
    private val dismissInterpolator = PathInterpolator(0.25f, 0f, 0.20f, 1f)

    private var viewportHeightPx: Int = 0
    private var lastTotalW: Int = 0
    private var lastViewportH: Int = 0
    private var tasks: List<ActiveFrameTask> = emptyList()

    private val targetSlotByTaskId = HashMap<Int, Rect>()
    private val displayedSlotByTaskId = HashMap<Int, Rect>()
    private val animStartSlotByTaskId = HashMap<Int, Rect>()
    private val viewByTaskId = LinkedHashMap<Int, ActiveFrameCardView>()
    private val dyingViews = HashMap<ActiveFrameCardView, Rect>()
    private val dyingAnimators = HashMap<ActiveFrameCardView, ValueAnimator>()

    private var reflowAnimator: ValueAnimator? = null
    private var pendingAnimatedReflow: Boolean = false
    private var shouldStartReflowInLayout: Boolean = false

    private var minimizeHiddenTaskId: Int = -1
    private var minimizeHiddenPkg: String? = null
    private var minimizeHiddenUserId: Int = -1
    private var minimizePreviewVisible: Boolean = true
    private var minimizeFooterProgress: Float = 1f

    private var stagedSplitTaskId: Int = -1
    private var draggedSourceTaskId: Int = -1
    private var dropHighlightedTaskId: Int = -1
    private val scratchScreenLoc = IntArray(2)

    private val hasActiveMinimizeTarget: Boolean
        get() = minimizeHiddenTaskId >= 0 || minimizeHiddenPkg != null

    var cardListener: CardListener? = null
    var onEmptyAreaClick: (() -> Unit)? = null

    init {
        clipChildren = false
        clipToPadding = false
        isClickable = true
        setOnClickListener { onEmptyAreaClick?.invoke() }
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
        val prevIds = tasks.map { it.taskId }
        val newIds = newTasks.map { it.taskId }
        val structureChanged = hadExistingCards && prevIds != newIds

        tasks = newTasks
        val activeSet = newIds.toHashSet()
        val canAnimate = isAttachedToWindow && isShown && ValueAnimator.areAnimatorsEnabled()

        // Transition removed cards into non-interactive fade-out views underneath surviving cards
        val iter = viewByTaskId.entries.iterator()
        while (iter.hasNext()) {
            val (taskId, card) = iter.next()
            if (taskId !in activeSet) {
                iter.remove()
                targetSlotByTaskId.remove(taskId)
                animStartSlotByTaskId.remove(taskId)
                val tx = card.translationX.roundToInt()
                val ty = card.translationY.roundToInt()
                val baseRect = displayedSlotByTaskId.remove(taskId)
                    ?: Rect(card.left, card.top, card.right, card.bottom)
                val lastRect = Rect(
                    baseRect.left + tx,
                    baseRect.top + ty,
                    baseRect.right + tx,
                    baseRect.bottom + ty,
                )
                card.translationX = 0f
                card.translationY = 0f

                dyingAnimators.remove(card)?.cancel()
                if (canAnimate && lastRect.width() > 0 && lastRect.height() > 0) {
                    card.markDying()
                    dyingViews[card] = Rect(lastRect)
                    card.pivotX = lastRect.width() * 0.5f
                    card.pivotY = lastRect.height() * 0.5f
                    val startAlpha = card.alpha.coerceIn(0f, 1f)
                    val startScaleX = card.scaleX
                    val startScaleY = card.scaleY
                    val dismissAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = DISMISS_DURATION_MS
                        interpolator = dismissInterpolator
                        addUpdateListener { va ->
                            val t = (va.animatedValue as Float).coerceIn(0f, 1f)
                            card.alpha = startAlpha * (1f - t)
                            card.scaleX = startScaleX + (0.90f - startScaleX) * t
                            card.scaleY = startScaleY + (0.90f - startScaleY) * t
                        }
                        addListener(object : AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: Animator) {
                                val removed = dyingAnimators.remove(card)
                                if (removed !== null && removed !== animation) {
                                    dyingAnimators[card] = removed
                                    return
                                }
                                dyingViews.remove(card)
                                if (card.parent === this@PassportFramesLayout) {
                                    removeView(card)
                                }
                                invalidate()
                                (parent as? android.view.View)?.invalidate()
                            }
                        })
                    }
                    dyingAnimators[card] = dismissAnim
                    dismissAnim.start()
                } else {
                    dyingViews.remove(card)
                    if (card.parent === this) {
                        removeView(card)
                    }
                }
            }
        }

        if (structureChanged && canAnimate && !hasActiveMinimizeTarget) {
            reflowAnimator?.cancel()
            animStartSlotByTaskId.clear()
            for ((taskId, card) in viewByTaskId) {
                if (card.width > 0 && card.height > 0) {
                    val tx = card.translationX.roundToInt()
                    val ty = card.translationY.roundToInt()
                    val baseRect = displayedSlotByTaskId[taskId]
                        ?: Rect(card.left, card.top, card.right, card.bottom)
                    val liveRect = Rect(
                        baseRect.left + tx,
                        baseRect.top + ty,
                        baseRect.right + tx,
                        baseRect.bottom + ty,
                    )
                    card.translationX = 0f
                    card.translationY = 0f
                    displayedSlotByTaskId[taskId] = liveRect
                    animStartSlotByTaskId[taskId] = Rect(liveRect)
                }
            }
            pendingAnimatedReflow = viewByTaskId.isNotEmpty()
        } else if (structureChanged) {
            reflowAnimator?.cancel()
            reflowAnimator = null
            pendingAnimatedReflow = false
            shouldStartReflowInLayout = false
            animStartSlotByTaskId.clear()
            displayedSlotByTaskId.clear()
            resetAllCardTranslations()
        }

        val currentTargetTaskId = if (minimizeHiddenTaskId >= 0) {
            minimizeHiddenTaskId
        } else {
            val pkg = minimizeHiddenPkg
            if (pkg != null) {
                newTasks.firstOrNull { it.packageName == pkg && it.userId == minimizeHiddenUserId }?.taskId
            } else {
                null
            }
        }

        for (task in newTasks) {
            val card = viewByTaskId.remove(task.taskId)
                ?: ActiveFrameCardView(context).apply {
                    onCardClick = { t, v -> cardListener?.onCardClicked(t, v) }
                    onCardLongClick = { t, v -> cardListener?.onCardLongClicked(t, v) }
                    onCloseClick = { t -> cardListener?.onCardCloseClicked(t) }
                }.also { addView(it) }
            viewByTaskId[task.taskId] = card
            val isMinimizeTarget = currentTargetTaskId != null && task.taskId == currentTargetTaskId
            card.setSuppressFallbackIcon(isMinimizeTarget)
            card.bind(task)
            card.setSplitStagedSource(stagedSplitTaskId >= 0 && task.taskId == stagedSplitTaskId)
            card.setDragSourceDimmed(draggedSourceTaskId >= 0 && task.taskId == draggedSourceTaskId)
            card.setSplitDropHighlight(dropHighlightedTaskId >= 0 && task.taskId == dropHighlightedTaskId)
        }

        applyMinimizeStagingToAllCards(forceResetAllNonTargets = false)

        requestLayout()
    }

    /**
     * Resolves the single Active Frame `taskId` currently staged for QuickStep Slot-0 minimize:
     * - When [minimizeHiddenTaskId] >= 0, matches **strictly by `taskId == minimizeHiddenTaskId`**
     *   and NEVER falls back to `packageName` (even before the closing task arrives in [tasks], so
     *   sibling tasks of the same package like WeChat Main vs. WeChat Mini Programs remain 100%
     *   visible while reflowing to Slot 1+).
     * - Only when [minimizeHiddenTaskId] < 0 && [minimizeHiddenPkg] != null does it fall back to
     *   solely the first task in [tasks] matching `(packageName, userId)`.
     */
    private fun resolveMinimizeTargetTaskId(): Int? {
        if (minimizeHiddenTaskId >= 0) {
            return minimizeHiddenTaskId.takeIf { viewByTaskId.containsKey(it) }
        }
        val pkg = minimizeHiddenPkg ?: return null
        return tasks.firstOrNull { it.packageName == pkg && it.userId == minimizeHiddenUserId }?.taskId
            ?: viewByTaskId.entries.firstOrNull { (_, card) ->
                val t = card.boundTask
                t != null && t.packageName == pkg && t.userId == minimizeHiddenUserId
            }?.key
    }

    /**
     * Enforces the defensive restoration invariant across all live cards in [viewByTaskId]:
     * applies minimize staging strictly to the single resolved target card (if any) and resets
     * every non-target card (and all cards when fully restored) back to settled visibility.
     */
    private fun applyMinimizeStagingToAllCards(forceResetAllNonTargets: Boolean) {
        val targetTaskId = resolveMinimizeTargetTaskId()
        for ((cardTaskId, card) in viewByTaskId) {
            if (targetTaskId != null && cardTaskId == targetTaskId) {
                card.setSuppressFallbackIcon(true)
                card.setMinimizeStaging(
                    previewVisible = minimizePreviewVisible,
                    footerProgress = minimizeFooterProgress,
                )
            } else if (forceResetAllNonTargets || card.isMinimizedStaged) {
                card.setSuppressFallbackIcon(false)
                card.setMinimizeStaging(
                    previewVisible = true,
                    footerProgress = 1f,
                )
            }
        }
    }

    fun setMinimizeTargetStaging(
        taskId: Int,
        packageName: String?,
        userId: Int,
        previewVisible: Boolean,
        footerProgress: Float,
    ) {
        val clampedProgress = footerProgress.coerceIn(0f, 1f)
        val isFullyRestored = (taskId < 0 && packageName == null) ||
            (previewVisible && clampedProgress >= 0.999f)
        if (isFullyRestored) {
            minimizeHiddenTaskId = -1
            minimizeHiddenPkg = null
            minimizeHiddenUserId = -1
            minimizePreviewVisible = true
            minimizeFooterProgress = 1f
            applyMinimizeStagingToAllCards(forceResetAllNonTargets = true)
            return
        }
        minimizeHiddenTaskId = taskId
        minimizeHiddenPkg = packageName
        minimizeHiddenUserId = userId
        minimizePreviewVisible = previewVisible
        minimizeFooterProgress = clampedProgress
        applyMinimizeStagingToAllCards(forceResetAllNonTargets = false)
    }

    fun hasTask(taskId: Int, packageName: String?, userId: Int): Boolean {
        if (taskId >= 0) {
            return tasks.any { it.taskId == taskId }
        }
        return packageName != null && tasks.any { it.packageName == packageName && it.userId == userId }
    }

    fun hasTask(packageName: String, userId: Int): Boolean =
        hasTask(taskId = -1, packageName = packageName, userId = userId)

    fun findCardViewByTaskId(taskId: Int): ActiveFrameCardView? {
        return viewByTaskId[taskId]
    }

    fun findMainLauncherCardView(entry: AppEntry): ActiveFrameCardView? {
        return viewByTaskId.values.firstOrNull { card ->
            card.boundTask?.matchesMainLauncherEntry(entry) == true
        }
    }

    fun findCardView(packageName: String, userId: Int): ActiveFrameCardView? {
        return viewByTaskId.values.firstOrNull { card ->
            val t = card.boundTask
            t != null && t.packageName == packageName && t.userId == userId
        }
    }

    fun setStagedSplitTaskId(taskId: Int) {
        if (stagedSplitTaskId == taskId) return
        stagedSplitTaskId = taskId
        for ((cardTaskId, card) in viewByTaskId) {
            card.setSplitStagedSource(taskId >= 0 && cardTaskId == taskId)
        }
    }

    fun setDraggedSourceTaskId(taskId: Int) {
        if (draggedSourceTaskId == taskId) return
        draggedSourceTaskId = taskId
        for ((cardTaskId, card) in viewByTaskId) {
            card.setDragSourceDimmed(taskId >= 0 && cardTaskId == taskId)
        }
    }

    fun setDropHighlightedTaskId(taskId: Int) {
        if (dropHighlightedTaskId == taskId) return
        dropHighlightedTaskId = taskId
        for ((cardTaskId, card) in viewByTaskId) {
            card.setSplitDropHighlight(taskId >= 0 && cardTaskId == taskId)
        }
    }

    fun clearSplitDragVisuals() {
        draggedSourceTaskId = -1
        dropHighlightedTaskId = -1
        for (card in viewByTaskId.values) {
            card.setDragSourceDimmed(false)
            card.setSplitDropHighlight(false)
        }
    }

    fun findDropTargetCardAtRaw(
        rawX: Float,
        rawY: Float,
        excludeTaskId: Int,
    ): ActiveFrameCardView? {
        for ((cardTaskId, card) in viewByTaskId) {
            if (cardTaskId == excludeTaskId) continue
            val bound = card.boundTask ?: continue
            if (bound.isLaunchingPlaceholder || bound.taskId < 0) continue
            if (!card.isShown || card.width <= 0 || card.height <= 0) continue
            card.getLocationOnScreen(scratchScreenLoc)
            val left = scratchScreenLoc[0].toFloat()
            val top = scratchScreenLoc[1].toFloat()
            if (rawX >= left && rawX <= left + card.width &&
                rawY >= top && rawY <= top + card.height
            ) {
                return card
            }
        }
        return null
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

        val sizeChanged = (lastTotalW > 0 && totalW != lastTotalW) ||
            (lastViewportH > 0 && vh != lastViewportH)
        lastTotalW = totalW
        lastViewportH = vh

        if (sizeChanged) {
            reflowAnimator?.cancel()
            pendingAnimatedReflow = false
            shouldStartReflowInLayout = false
            animStartSlotByTaskId.clear()
            displayedSlotByTaskId.clear()
            resetAllCardTranslations()
            clearDyingViewsImmediate(inLayout = true)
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
            val isResizing = startRect != null &&
                (startRect.width() != targetRect.width() || startRect.height() != targetRect.height())

            val measureRect = if (pendingAnimatedReflow && startRect != null && startRect != targetRect) {
                anyMoving = true
                if (isResizing) startRect else targetRect
            } else {
                if (sizeChanged || reflowAnimator?.isRunning != true || startRect == null) {
                    displayedSlotByTaskId[task.taskId] = Rect(targetRect)
                }
                if (isResizing) (displayedSlotByTaskId[task.taskId] ?: targetRect) else targetRect
            }

            val card = viewByTaskId[task.taskId] ?: continue
            card.measure(
                MeasureSpec.makeMeasureSpec(measureRect.width().coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measureRect.height().coerceAtLeast(1), MeasureSpec.EXACTLY),
            )
            if (targetRect.bottom + minPadBottom > maxBottom) {
                maxBottom = targetRect.bottom + minPadBottom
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
            val target = targetSlotByTaskId[taskId] ?: continue
            val start = animStartSlotByTaskId[taskId]
            val isResizing = start != null &&
                (start.width() != target.width() || start.height() != target.height())
            if ((pendingAnimatedReflow && shouldStartReflowInLayout) || reflowAnimator?.isRunning == true) {
                if (isResizing) {
                    val rect = if (pendingAnimatedReflow) start!! else (displayedSlotByTaskId[taskId] ?: target)
                    card.translationX = 0f
                    card.translationY = 0f
                    card.layout(rect.left, rect.top, rect.right, rect.bottom)
                } else {
                    card.layout(target.left, target.top, target.right, target.bottom)
                    if (pendingAnimatedReflow && start != null) {
                        displayedSlotByTaskId[taskId] = Rect(target)
                        card.translationX = (start.left - target.left).toFloat()
                        card.translationY = (start.top - target.top).toFloat()
                    }
                }
            } else {
                card.translationX = 0f
                card.translationY = 0f
                displayedSlotByTaskId[taskId] = Rect(target)
                card.layout(target.left, target.top, target.right, target.bottom)
            }
        }

        if (pendingAnimatedReflow) {
            pendingAnimatedReflow = false
            if (shouldStartReflowInLayout) {
                shouldStartReflowInLayout = false
                startReflowAnimation()
            } else {
                animStartSlotByTaskId.clear()
                resetAllCardTranslations()
            }
        }
    }

    private fun startReflowAnimation() {
        reflowAnimator?.cancel()
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = REFLOW_DURATION_MS
            interpolator = reflowInterpolator
            addUpdateListener { va ->
                val e = (va.animatedValue as Float).coerceIn(0f, 1f)
                for ((taskId, card) in viewByTaskId) {
                    val target = targetSlotByTaskId[taskId] ?: continue
                    val start = animStartSlotByTaskId[taskId] ?: target
                    val isResizing = start.width() != target.width() || start.height() != target.height()
                    if (!isResizing) {
                        card.translationX = (start.left - target.left) * (1f - e)
                        card.translationY = (start.top - target.top) * (1f - e)
                    } else {
                        val curL = lerpInt(start.left, target.left, e)
                        val curT = lerpInt(start.top, target.top, e)
                        val curW = lerpInt(start.width(), target.width(), e).coerceAtLeast(1)
                        val curH = lerpInt(start.height(), target.height(), e).coerceAtLeast(1)
                        val cur = displayedSlotByTaskId.getOrPut(taskId) { Rect(target) }
                        cur.set(curL, curT, curL + curW, curT + curH)
                        card.translationX = 0f
                        card.translationY = 0f
                        card.measure(
                            MeasureSpec.makeMeasureSpec(curW, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(curH, MeasureSpec.EXACTLY),
                        )
                        card.layout(cur.left, cur.top, cur.right, cur.bottom)
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var wasCancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    wasCancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (reflowAnimator === animation) {
                        reflowAnimator = null
                        if (!wasCancelled) {
                            animStartSlotByTaskId.clear()
                            for ((taskId, card) in viewByTaskId) {
                                val target = targetSlotByTaskId[taskId] ?: continue
                                displayedSlotByTaskId[taskId] = Rect(target)
                                card.translationX = 0f
                                card.translationY = 0f
                            }
                        }
                    }
                }
            })
        }
        reflowAnimator = animator
        animator.start()
    }

    private fun resetAllCardTranslations() {
        for (card in viewByTaskId.values) {
            card.translationX = 0f
            card.translationY = 0f
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        val hadActiveReflow = reflowAnimator != null || pendingAnimatedReflow || shouldStartReflowInLayout
        reflowAnimator?.cancel()
        reflowAnimator = null
        pendingAnimatedReflow = false
        shouldStartReflowInLayout = false
        animStartSlotByTaskId.clear()
        displayedSlotByTaskId.clear()
        for ((taskId, target) in targetSlotByTaskId) {
            displayedSlotByTaskId[taskId] = Rect(target)
        }
        resetAllCardTranslations()
        clearDyingViewsImmediate(inLayout = false)
        if (hadActiveReflow) {
            requestLayout()
        }
    }

    private fun clearDyingViewsImmediate(inLayout: Boolean = false) {
        val copy = dyingViews.keys.toList()
        dyingViews.clear()
        if (dyingAnimators.isNotEmpty()) {
            val anims = dyingAnimators.values.toList()
            dyingAnimators.clear()
            for (anim in anims) {
                anim.removeAllListeners()
                anim.cancel()
            }
        }
        if (copy.isNotEmpty()) {
            for (v in copy) {
                v.animate().cancel()
                if (v.parent === this) {
                    if (inLayout) {
                        removeViewInLayout(v)
                    } else {
                        removeView(v)
                    }
                }
            }
            invalidate()
        }
    }

    private fun computeSlots(count: Int, totalW: Int, viewportH: Int): List<Rect> {
        val w = (totalW - padH * 2).coerceAtLeast(16)
        val availGridH = (viewportH - minPadTop - minPadBottom).coerceAtLeast(16)
        val x0 = padH

        val cw = ((w - gap * 2) / 3).coerceAtLeast(1)
        val maxRowH = ((availGridH - gap) / 2).coerceAtLeast(1)

        val dm = resources.displayMetrics
        val displayAspectHOverW = if (dm.widthPixels > 0 && dm.heightPixels > 0) {
            (dm.heightPixels.toFloat() / dm.widthPixels.toFloat()).coerceIn(0.6f, 2.2f)
        } else {
            1f
        }
        val baseFooterH = ActiveFrameCardView.baseFooterHeightPx(resources)
        val idealRowH = ((cw * displayAspectHOverW).roundToInt() + baseFooterH).coerceAtLeast(1)
        val rowH = min(maxRowH, idealRowH)

        // Vertically balance the 2-row Passport grid inside available height so Row 0 stays at an
        // invariant Y coordinate across 1..N tasks while standard cards hold an exact 1:1 preview.
        val twoRowUsedH = rowH * 2 + gap
        val verticalSlack = (availGridH - twoRowUsedH).coerceAtLeast(0)
        val y0 = minPadTop + (verticalSlack * 0.44f).roundToInt()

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

                // Scrollable overflow rows use full aspect-matched `rowH` so tasks 9..N also render
                // 100% uncropped edge-to-edge screenshots.
                val extraRowH = rowH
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
        private const val REFLOW_DURATION_MS = 245L
        private const val DISMISS_DURATION_MS = 165L
    }
}
