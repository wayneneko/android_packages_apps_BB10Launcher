/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.activeframes

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import org.p26.bb10launcher.model.ActiveFrameTask
import org.p26.bb10launcher.model.AppEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Page 1 (Center Home): BlackBerry 10 Active Frames container.
 *
 * Hosts [PassportFramesLayout] inside a direction-locked vertical [ScrollView] so:
 * - 0 tasks -> unobstructed BB10 10.3 wallpaper with centered translucent floating date (`11月23日周一`)
 * - 1..8 tasks -> zero vertical scroll, pure Passport adaptive layout on 1 screen
 * - >8 tasks -> smooth vertical scroll with strict slope lock so horizontal swipes to
 *   BlackBerry Hub (right) or App Grid (left) never misfire.
 */
class ActiveFramesPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val d = resources.displayMetrics.density
    private val emptyDateView: TextView
    private val scrollView: DirectionLockedScrollView
    val framesLayout: PassportFramesLayout

    private var taskCount: Int = 0
    private var hasSubmittedOnce: Boolean = false
    private var dateReceiverRegistered: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val footerUnfoldInterpolator = PathInterpolator(0.16f, 1f, 0.30f, 1f)
    private var minimizeFooterAnimator: ValueAnimator? = null
    private var minimizePreviewRevealRunnable: Runnable? = null
    private var minimizeSafetyRunnable: Runnable? = null
    internal var activeMinimizeTaskId: Int = -1
        private set
    private var activeMinimizePkg: String? = null
    private var activeMinimizeUserId: Int = -1
    private var minimizePreviewRevealed: Boolean = true
    private var minimizeFooterProgress: Float = 1f
    private var stagedSplitTaskId: Int = -1

    private val hasActiveMinimizeTarget: Boolean
        get() = activeMinimizeTaskId >= 0 || activeMinimizePkg != null

    private val dateChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshEmptyDateText()
        }
    }

    init {
        clipChildren = true
        clipToPadding = false

        // BB10.3 Passport empty-HOME floating date: uniform weight-300 Light sans-serif across
        // both Latin digits and NotoSansCJK (`Typeface.create(SANS_SERIF, 300, false)`),
        // muted frosted white (~52% alpha) with tight crisp downward drop shadow, centered at
        // y ≈ 194..292px (~13.5%–20.3% H) on 1440x1440 @ 416dpi.
        emptyDateView = TextView(context).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            typeface = Typeface.create(Typeface.SANS_SERIF, 300, false)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 43.0f)
            setTextColor(0x84FFFFFF.toInt())
            letterSpacing = 0.032f
            includeFontPadding = false
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(0.9f * d, 0f, 1.1f * d, 0x72000000)
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            val padH = (24f * d).roundToInt()
            val padBottomShadow = (3f * d).roundToInt()
            setPadding(padH, 0, padH, padBottomShadow)
        }
        val dateLp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = (31.5f * d).roundToInt()
        }
        addView(emptyDateView, dateLp)
        refreshEmptyDateText()

        framesLayout = PassportFramesLayout(context)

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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshEmptyDateText()
        if (hasSubmittedOnce) {
            updateEmptyDateVisibility(isEmpty = taskCount == 0, animate = false)
        }
        if (!dateReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_LOCALE_CHANGED)
            }
            context.registerReceiver(dateChangeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            dateReceiverRegistered = true
        }
    }

    override fun onDetachedFromWindow() {
        if (dateReceiverRegistered) {
            try {
                context.unregisterReceiver(dateChangeReceiver)
            } catch (_: IllegalArgumentException) {
            }
            dateReceiverRegistered = false
        }
        updateEmptyDateVisibility(isEmpty = taskCount == 0, animate = false)
        finishMinimizeLanding()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) {
            refreshEmptyDateText()
        }
    }

    fun submitTasks(
        tasks: List<ActiveFrameTask>,
        listener: PassportFramesLayout.CardListener,
    ) {
        val wasEmpty = taskCount == 0
        taskCount = tasks.size
        framesLayout.cardListener = listener
        framesLayout.setStagedSplitTaskId(stagedSplitTaskId)
        framesLayout.submitTasks(tasks)
        if (tasks.size <= 8 && scrollView.scrollY != 0) {
            scrollView.scrollTo(0, 0)
        }
        updateEmptyDateVisibility(isEmpty = tasks.isEmpty(), animate = hasSubmittedOnce && (wasEmpty != tasks.isEmpty()))
        hasSubmittedOnce = true
    }

    private fun updateEmptyDateVisibility(isEmpty: Boolean, animate: Boolean) {
        emptyDateView.animate().cancel()
        if (isEmpty) {
            refreshEmptyDateText()
            if (animate) {
                if (emptyDateView.visibility != View.VISIBLE) {
                    emptyDateView.alpha = 0f
                    emptyDateView.visibility = View.VISIBLE
                }
                emptyDateView.animate()
                    .alpha(1f)
                    .setDuration(160L)
                    .start()
            } else {
                emptyDateView.alpha = 1f
                emptyDateView.visibility = View.VISIBLE
            }
        } else {
            if (animate && emptyDateView.visibility == View.VISIBLE) {
                emptyDateView.animate()
                    .alpha(0f)
                    .setDuration(100L)
                    .withEndAction {
                        if (taskCount > 0) {
                            emptyDateView.visibility = View.GONE
                        }
                    }
                    .start()
            } else {
                emptyDateView.alpha = 0f
                emptyDateView.visibility = View.GONE
            }
        }
    }

    private fun refreshEmptyDateText() {
        val locale = Locale.getDefault()
        var pattern = DateFormat.getBestDateTimePattern(locale, "MMMdE")
        if (locale.language.equals("zh", ignoreCase = true)) {
            pattern = pattern.replace(" ", "")
        }
        val formatted = SimpleDateFormat(pattern, locale).format(Date())
        if (emptyDateView.text?.toString() != formatted) {
            emptyDateView.text = formatted
        }
    }

    fun getActiveFrameCount(): Int = taskCount

    private fun ensureCardVisibleInScroll(card: ActiveFrameCardView?) {
        if (card == null) {
            if (scrollView.scrollY != 0) {
                scrollView.scrollTo(0, 0)
            }
            return
        }
        val viewportH = scrollView.height - scrollView.paddingTop - scrollView.paddingBottom
        if (viewportH <= 0 || card.bottom <= viewportH) {
            if (scrollView.scrollY != 0) {
                scrollView.scrollTo(0, 0)
            }
        } else if (card.top < scrollView.scrollY || card.bottom > scrollView.scrollY + viewportH) {
            scrollView.scrollTo(0, (card.bottom - viewportH).coerceAtLeast(0))
        }
    }

    fun findCardViewByTaskId(taskId: Int): ActiveFrameCardView? {
        val card = framesLayout.findCardViewByTaskId(taskId)
        ensureCardVisibleInScroll(card)
        return card
    }

    fun findMainLauncherCardView(entry: AppEntry): ActiveFrameCardView? {
        val card = framesLayout.findMainLauncherCardView(entry)
        ensureCardVisibleInScroll(card)
        return card
    }

    fun findCardView(packageName: String, userId: Int): ActiveFrameCardView? {
        val card = framesLayout.findCardView(packageName, userId)
        ensureCardVisibleInScroll(card)
        return card
    }

    fun setStagedSplitTaskId(taskId: Int) {
        stagedSplitTaskId = taskId
        framesLayout.setStagedSplitTaskId(taskId)
    }

    fun setDraggedSourceTaskId(taskId: Int) {
        framesLayout.setDraggedSourceTaskId(taskId)
    }

    fun setDropHighlightedTaskId(taskId: Int) {
        framesLayout.setDropHighlightedTaskId(taskId)
    }

    fun clearSplitDragVisuals() {
        framesLayout.clearSplitDragVisuals()
    }

    fun findDropTargetCardAtRaw(
        rawX: Float,
        rawY: Float,
        excludeTaskId: Int,
    ): ActiveFrameCardView? = framesLayout.findDropTargetCardAtRaw(rawX, rawY, excludeTaskId)

    /**
     * Computes the exact settled screen-space [RectF] of Slot 0's **preview area** (excluding the
     * bottom `30dp` BB10 title strip) where QuickStep's symmetric minimize animation lands the
     * closing app window 1:1 over `TopCropSnapshotView`.
     *
     * Uses settled full-bleed page origin `(paddingLeft, paddingTop)` instead of
     * `getLocationOnScreen()` so switching from App Grid / Hub via `setCurrentItem(..., false)`
     * before layout or mid-scale HOME leash animation can NEVER report an off-screen `±displayW`
     * X coordinate!
     */
    fun resolveGestureTargetScreenRect(
        taskId: Int,
        packageName: String?,
        userId: Int,
    ): RectF? {
        if (width <= 0 || height <= 0) return null
        if (scrollView.scrollY != 0) {
            scrollView.scrollTo(0, 0)
        }

        val alreadyInRecents = framesLayout.hasTask(taskId, packageName, userId)
        val predictedCount = if (alreadyInRecents) taskCount.coerceAtLeast(1) else (taskCount + 1).coerceAtLeast(1)
        val localRect = framesLayout.computePredictableSlotRect(0, predictedCount) ?: return null

        val originX = paddingLeft
        val originY = paddingTop
        val footerHeightPx = ActiveFrameCardView.computeFooterHeightPx(localRect.height(), resources)
        val top = originY + localRect.top
        val previewBottom = (originY + localRect.bottom - footerHeightPx).coerceAtLeast(top + 1)
        return RectF(
            (originX + localRect.left).toFloat(),
            top.toFloat(),
            (originX + localRect.right).toFloat(),
            previewBottom.toFloat(),
        )
    }

    /**
     * Cohesive two-stage landing staging for QuickStep's App -> HOME minimize:
     * 1. While the live app window leash is still flying across the screen toward Slot 0, keeps
     *    BOTH Slot 0's preview AND its bottom footer tucked/hidden (`footerProgress = 0f`) so a
     *    disembodied white title strip never floats in empty wallpaper space ahead of the app.
     * 2. Right as the flying leash aligns onto Slot 0 ([onMinimizeLeashLanding], or fallback at
     *    [MINIMIZE_PREVIEW_REVEAL_DELAY_MS]), snaps Slot 0's opaque preview visible underneath the
     *    leash and physically unfolds `[Icon] [App Name] [×]` downward directly out from beneath
     *    the settled preview's bottom edge along a unified spring-deceleration curve.
     */
    fun prepareMinimizeLanding(
        taskId: Int,
        packageName: String?,
        userId: Int,
    ) {
        finishMinimizeLanding()
        if (taskId < 0 && packageName == null) return
        activeMinimizeTaskId = taskId
        activeMinimizePkg = packageName
        activeMinimizeUserId = userId
        minimizePreviewRevealed = false
        minimizeFooterProgress = 0f

        framesLayout.setMinimizeTargetStaging(
            taskId = taskId,
            packageName = packageName,
            userId = userId,
            previewVisible = false,
            footerProgress = 0f,
        )

        val previewReveal = Runnable {
            minimizePreviewRevealRunnable = null
            revealMinimizePreviewAndUnfoldFooter()
        }
        minimizePreviewRevealRunnable = previewReveal
        mainHandler.postDelayed(previewReveal, MINIMIZE_PREVIEW_REVEAL_DELAY_MS)

        val safety = Runnable {
            minimizeSafetyRunnable = null
            finishMinimizeLanding()
        }
        minimizeSafetyRunnable = safety
        mainHandler.postDelayed(safety, MINIMIZE_CARD_SAFETY_TIMEOUT_MS)
    }

    /**
     * Called by QuickStep right as the opaque flying leash reaches >=92% alignment over Slot 0
     * (~20ms before leash teardown): immediately flips Slot 0's opaque preview visible underneath
     * the leash and unfolds the attached bottom `[Icon] [Title] [×]` footer smoothly out from
     * beneath the preview's bottom edge.
     */
    fun onMinimizeLeashLanding() {
        minimizePreviewRevealRunnable?.let { mainHandler.removeCallbacks(it) }
        minimizePreviewRevealRunnable = null
        revealMinimizePreviewAndUnfoldFooter()
    }

    private fun revealMinimizePreviewAndUnfoldFooter() {
        if (!hasActiveMinimizeTarget) return
        minimizePreviewRevealed = true
        if (minimizeFooterAnimator != null) {
            framesLayout.setMinimizeTargetStaging(
                taskId = activeMinimizeTaskId,
                packageName = activeMinimizePkg,
                userId = activeMinimizeUserId,
                previewVisible = true,
                footerProgress = minimizeFooterProgress,
            )
            return
        }

        framesLayout.setMinimizeTargetStaging(
            taskId = activeMinimizeTaskId,
            packageName = activeMinimizePkg,
            userId = activeMinimizeUserId,
            previewVisible = true,
            footerProgress = minimizeFooterProgress,
        )

        val footerAnim = ValueAnimator.ofFloat(minimizeFooterProgress, 1f).apply {
            duration = MINIMIZE_FOOTER_UNFOLD_DURATION_MS
            interpolator = footerUnfoldInterpolator
            addUpdateListener { anim ->
                if (!hasActiveMinimizeTarget) return@addUpdateListener
                val p = (anim.animatedValue as Float).coerceIn(0f, 1f)
                minimizeFooterProgress = p
                framesLayout.setMinimizeTargetStaging(
                    taskId = activeMinimizeTaskId,
                    packageName = activeMinimizePkg,
                    userId = activeMinimizeUserId,
                    previewVisible = true,
                    footerProgress = p,
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (minimizeFooterAnimator === animation) {
                        minimizeFooterAnimator = null
                        if (hasActiveMinimizeTarget) {
                            finishMinimizeLanding()
                        }
                    }
                }
            })
            start()
        }
        minimizeFooterAnimator = footerAnim
    }

    fun finishMinimizeLanding() {
        minimizeFooterAnimator?.cancel()
        minimizeFooterAnimator = null
        minimizePreviewRevealRunnable?.let { mainHandler.removeCallbacks(it) }
        minimizePreviewRevealRunnable = null
        minimizeSafetyRunnable?.let { mainHandler.removeCallbacks(it) }
        minimizeSafetyRunnable = null
        activeMinimizeTaskId = -1
        activeMinimizePkg = null
        activeMinimizeUserId = -1
        minimizePreviewRevealed = true
        minimizeFooterProgress = 1f
        framesLayout.setMinimizeTargetStaging(
            taskId = -1,
            packageName = null,
            userId = -1,
            previewVisible = true,
            footerProgress = 1f,
        )
    }

    companion object {
        private const val MINIMIZE_FOOTER_UNFOLD_DURATION_MS = 170L
        private const val MINIMIZE_PREVIEW_REVEAL_DELAY_MS = 225L
        private const val MINIMIZE_CARD_SAFETY_TIMEOUT_MS = 560L
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availH = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        if (availH > 0) {
            framesLayout.setViewportHeight(availH)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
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
