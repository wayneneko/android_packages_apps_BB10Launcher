/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub.mail

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.ui.hub.HubCategoryIcons
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shared BlackBerry 10 OS 10.3 full-screen secondary overlay sheet base supporting:
 * - Authentic `#F0F0F0` (or dynamically account-color-tinted) header bar + `4dp` bottom rule
 * - `1:1` horizontal finger swipe-back (both left-to-right drag and right-edge inward swipe)
 * - Unified Android 17 predictive back (`onPredictiveBackProgressed` / `onPredictiveBackCancelled`)
 * - Physical `ESC` key close & `applySystemInsets(topInset, bottomInset)`
 */
abstract class BB10MailSheetBase @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var onClosed: (() -> Unit)? = null

    private var showing: Boolean = false
    val isShowing: Boolean
        get() = showing

    protected val d: Float = resources.displayMetrics.density
    private val decelerate = DecelerateInterpolator()

    protected val rootColumn: LinearLayout
    private val statusBarSpacer: View
    protected val headerBar: LinearLayout
    protected val backBtn: ImageButton
    protected val headerTitleView: TextView
    protected val headerSubtitleView: TextView
    protected val headerActionsContainer: LinearLayout
    protected val headerRuleView: View
    protected val bodyHost: FrameLayout
    protected val bottomBarHost: LinearLayout

    protected var topInsetPx: Int = 0
    protected var bottomInsetPx: Int = 0

    private var sheetAnimator: ValueAnimator? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val flingCloseVelocityPxPerSec = 520f * d
    private val rightEdgeSwipeZonePx = 36f * d
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downInsideHorizontalScroller: Boolean = false
    private var isDraggingBack: Boolean = false
    private var dragFromRightEdge: Boolean = false
    private var velocityTracker: VelocityTracker? = null

    init {
        visibility = GONE
        setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bg))
        elevation = 16f * d
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true

        rootColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        addView(rootColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        statusBarSpacer = View(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        rootColumn.addView(
            statusBarSpacer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0),
        )

        headerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            minimumHeight = dp(50f)
            setPadding(dp(4f), dp(6f), dp(8f), dp(6f))
        }

        val headerIconTint = ContextCompat.getColor(context, R.color.bb10_hub_header_icon)
        backBtn = ImageButton(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.BACK_ARROW, headerIconTint),
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createBorderlessRipple()
            contentDescription = context.getString(R.string.action_cancel)
            val pad = dp(10f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close()
            }
        }

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(4f), 0, dp(4f), 0)
        }

        headerTitleView = TextView(context).apply {
            textSize = 17f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_header_text))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        headerSubtitleView = TextView(context).apply {
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = GONE
        }

        titleCol.addView(headerTitleView)
        titleCol.addView(headerSubtitleView)

        headerActionsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        headerBar.addView(backBtn)
        headerBar.addView(titleCol)
        headerBar.addView(headerActionsContainer)
        rootColumn.addView(
            headerBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        headerRuleView = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_accent))
        }
        rootColumn.addView(
            headerRuleView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(4, dp(4f)),
            ),
        )

        bodyHost = FrameLayout(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
        }
        rootColumn.addView(
            bodyHost,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        bottomBarHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_bg))
            visibility = GONE
        }
        rootColumn.addView(
            bottomBarHost,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    protected fun isZhLocale(): Boolean {
        val loc = resources.configuration.locales.takeIf { !it.isEmpty }?.get(0)
        return loc?.language?.startsWith("zh", ignoreCase = true) == true
    }

    protected fun tr(zh: String, en: String): String = if (isZhLocale()) zh else en

    protected fun findHostActivity(): Activity? {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    protected fun setHeaderAppearance(
        @ColorInt bgColor: Int,
        @ColorInt bottomRuleColor: Int,
        lightContentOnDarkBg: Boolean,
    ) {
        headerBar.setBackgroundColor(bgColor)
        headerRuleView.setBackgroundColor(bottomRuleColor)
        val fgColor = if (lightContentOnDarkBg) {
            Color.WHITE
        } else {
            ContextCompat.getColor(context, R.color.bb10_hub_header_text)
        }
        val subColor = if (lightContentOnDarkBg) {
            0xE0FFFFFF.toInt()
        } else {
            ContextCompat.getColor(context, R.color.bb10_hub_text_secondary)
        }
        val iconColor = if (lightContentOnDarkBg) {
            Color.WHITE
        } else {
            ContextCompat.getColor(context, R.color.bb10_hub_header_icon)
        }
        headerTitleView.setTextColor(fgColor)
        headerSubtitleView.setTextColor(subColor)
        backBtn.setImageDrawable(
            HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.BACK_ARROW, iconColor),
        )
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        topInsetPx = topInset.coerceAtLeast(0)
        bottomInsetPx = bottomInset.coerceAtLeast(0)
        statusBarSpacer.layoutParams = statusBarSpacer.layoutParams.apply {
            height = topInsetPx
        }
        bottomBarHost.setPadding(0, 0, 0, bottomInsetPx)
    }

    protected fun openSheetAnimated() {
        sheetAnimator?.cancel()
        sheetAnimator = null
        val wasAlreadyShowing = showing
        showing = true
        visibility = VISIBLE
        bringToFront()

        if (!wasAlreadyShowing || translationX > 0.5f) {
            val sheetWidth = currentSheetWidth().toFloat()
            val startX = if (wasAlreadyShowing && translationX > 0.5f) translationX else sheetWidth
            translationX = startX
            sheetAnimator = ValueAnimator.ofFloat(startX, 0f).apply {
                duration = SLIDE_DURATION_MS
                interpolator = decelerate
                addUpdateListener { anim ->
                    translationX = anim.animatedValue as Float
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (sheetAnimator === animation) sheetAnimator = null
                            if (showing) translationX = 0f
                        }
                    },
                )
                start()
            }
        } else {
            translationX = 0f
        }
        requestFocus()
    }

    open fun close() {
        if (!showing) return
        showing = false
        isDraggingBack = false
        dragFromRightEdge = false
        recycleVelocityTracker()
        hideSoftKeyboard()
        parent?.requestDisallowInterceptTouchEvent(false)
        clearFocus()

        onClosed?.invoke()

        sheetAnimator?.cancel()
        sheetAnimator = null

        val sheetWidth = currentSheetWidth()
        if (!isAttachedToWindow || sheetWidth <= 0) {
            translationX = 0f
            visibility = GONE
            return
        }

        val startX = translationX
        val targetX = sheetWidth.toFloat()
        val remainingFraction = if (targetX > 0f) {
            ((targetX - startX) / targetX).coerceIn(0f, 1f)
        } else {
            1f
        }
        val animDuration = (SLIDE_DURATION_MS * remainingFraction).toLong().coerceIn(70L, SLIDE_DURATION_MS)
        sheetAnimator = ValueAnimator.ofFloat(startX, targetX).apply {
            duration = animDuration
            interpolator = decelerate
            var cancelled = false
            addUpdateListener { anim ->
                translationX = anim.animatedValue as Float
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (sheetAnimator === animation) sheetAnimator = null
                        if (!cancelled && !showing) {
                            translationX = 0f
                            visibility = GONE
                        }
                    }
                },
            )
            start()
        }
    }

    fun onPredictiveBackProgressed(progress: Float) {
        if (!showing || isDraggingBack) return
        sheetAnimator?.cancel()
        sheetAnimator = null
        val sheetW = currentSheetWidth().toFloat()
        translationX = (progress.coerceIn(0f, 1f) * sheetW * 0.42f).coerceIn(0f, sheetW)
    }

    fun onPredictiveBackCancelled() {
        if (!showing || isDraggingBack) return
        settleBackToOpen()
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (showing && event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) {
                close()
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (showing) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!showing) return super.onInterceptTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                isDraggingBack = false
                dragFromRightEdge = false
                downInsideHorizontalScroller = isPointInsideHorizontalScroller(this, ev.rawX, ev.rawY)
                resetVelocityTracker(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                if (isDraggingBack) return true
                if (hasActiveTextSelection(this)) return false

                val dx = ev.x - downX
                val dy = ev.y - downY
                val adx = abs(dx)
                val ady = abs(dy)
                val viewW = currentSheetWidth().toFloat()

                val swipeLeftFromRightEdge = downX >= (viewW - rightEdgeSwipeZonePx) &&
                    dx < -touchSlop &&
                    adx > ady * HORIZONTAL_SWIPE_DOMINANCE
                val swipeRightBack = !downInsideHorizontalScroller &&
                    (downX <= dp(48f) || !isPointInsideFocusedEditor(ev.rawX, ev.rawY)) &&
                    dx > touchSlop &&
                    adx > ady * HORIZONTAL_SWIPE_DOMINANCE

                if (swipeRightBack || swipeLeftFromRightEdge) {
                    isDraggingBack = true
                    dragFromRightEdge = swipeLeftFromRightEdge
                    hideSoftKeyboard()
                    sheetAnimator?.cancel()
                    sheetAnimator = null
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDraggingBack = false
                dragFromRightEdge = false
                downInsideHorizontalScroller = false
                recycleVelocityTracker()
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!showing) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                isDraggingBack = false
                dragFromRightEdge = false
                resetVelocityTracker(ev)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                val adx = abs(dx)
                val ady = abs(dy)
                val sheetW = currentSheetWidth().toFloat()

                if (!isDraggingBack) {
                    val swipeRightBack = dx > touchSlop && adx > ady * HORIZONTAL_SWIPE_DOMINANCE
                    val swipeLeftFromRightEdge = downX >= (sheetW - rightEdgeSwipeZonePx) &&
                        dx < -touchSlop &&
                        adx > ady * HORIZONTAL_SWIPE_DOMINANCE
                    if (swipeRightBack || swipeLeftFromRightEdge) {
                        isDraggingBack = true
                        dragFromRightEdge = swipeLeftFromRightEdge
                        sheetAnimator?.cancel()
                        sheetAnimator = null
                    }
                }

                if (isDraggingBack) {
                    val offsetPx = if (dragFromRightEdge) {
                        (-dx).coerceIn(0f, sheetW)
                    } else {
                        dx.coerceIn(0f, sheetW)
                    }
                    translationX = offsetPx
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                recycleVelocityTracker()

                if (isDraggingBack) {
                    val fromRightEdge = dragFromRightEdge
                    isDraggingBack = false
                    dragFromRightEdge = false
                    val sheetW = currentSheetWidth().toFloat()
                    val flingDismiss = if (fromRightEdge) {
                        vx < -flingCloseVelocityPxPerSec
                    } else {
                        vx > flingCloseVelocityPxPerSec
                    }
                    if (translationX >= sheetW * DISMISS_DISTANCE_FRACTION || flingDismiss) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        close()
                    } else {
                        settleBackToOpen()
                    }
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                if (isDraggingBack) {
                    isDraggingBack = false
                    dragFromRightEdge = false
                    val sheetW = currentSheetWidth().toFloat()
                    if (translationX >= sheetW * 0.5f) close() else settleBackToOpen()
                    return true
                }
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun isPointInsideHorizontalScroller(view: View, rawX: Float, rawY: Float): Boolean {
        if (view.visibility != VISIBLE) return false
        if (view is HorizontalScrollView && hitTestRaw(view, rawX, rawY)) {
            return true
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (isPointInsideHorizontalScroller(view.getChildAt(i), rawX, rawY)) return true
            }
        }
        return false
    }

    private fun isPointInsideFocusedEditor(rawX: Float, rawY: Float): Boolean {
        val focused = findFocus() as? EditText ?: return false
        return hitTestRaw(focused, rawX, rawY)
    }

    private fun hasActiveTextSelection(view: View): Boolean {
        if (view is TextView && view.hasSelection()) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (hasActiveTextSelection(view.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun hitTestRaw(view: View, rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + view.width &&
            rawY >= loc[1] && rawY <= loc[1] + view.height
    }

    private fun settleBackToOpen() {
        sheetAnimator?.cancel()
        val startX = translationX
        if (abs(startX) < 0.5f) {
            translationX = 0f
            sheetAnimator = null
            return
        }
        sheetAnimator = ValueAnimator.ofFloat(startX, 0f).apply {
            duration = 150L
            interpolator = decelerate
            addUpdateListener { anim ->
                translationX = anim.animatedValue as Float
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (sheetAnimator === animation) sheetAnimator = null
                        if (showing && !isDraggingBack) translationX = 0f
                    }
                },
            )
            start()
        }
    }

    protected fun hideSoftKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        val token = windowToken ?: rootView?.windowToken
        if (token != null) {
            imm?.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun currentSheetWidth(): Int {
        return width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
    }

    private fun resetVelocityTracker(ev: MotionEvent) {
        velocityTracker?.clear() ?: run { velocityTracker = VelocityTracker.obtain() }
        velocityTracker?.addMovement(ev)
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun onDetachedFromWindow() {
        recycleVelocityTracker()
        sheetAnimator?.cancel()
        sheetAnimator = null
        super.onDetachedFromWindow()
    }

    protected fun dp(value: Float): Int = (value * d).roundToInt()

    protected fun createBorderlessRipple(lightRipple: Boolean = false): Drawable {
        val color = if (lightRipple) 0x33FFFFFF else 0x22000000
        return RippleDrawable(ColorStateList.valueOf(color), null, null)
    }

    protected fun createPrimaryButtonBg(@ColorInt fillColor: Int): Drawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 3f * d
            setColor(fillColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 3f * d
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), base, mask)
    }

    protected fun createSecondaryButtonBg(): Drawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 3f * d
            setColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
            setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_border))
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 3f * d
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x220092CC), base, mask)
    }

    protected fun createInputFieldBg(): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 3f * d
            setColor(ContextCompat.getColor(context, R.color.bb10_hub_instant_reply_input_bg))
            setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
        }
    }

    protected fun createChipBg(selected: Boolean, @ColorInt accentColor: Int): Drawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * d
            if (selected) {
                setColor(accentColor)
            } else {
                setColor(ContextCompat.getColor(context, R.color.bb10_hub_section_bg))
                setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * d
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x220092CC), base, mask)
    }

    protected fun buildSectionHeader(title: String): TextView {
        return TextView(context).apply {
            text = title
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_section_text))
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_section_bg))
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    protected fun buildDivider(): View {
        return View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_divider))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        }
    }

    companion object {
        private const val SLIDE_DURATION_MS = 180L
        private const val HORIZONTAL_SWIPE_DOMINANCE = 1.15f
        private const val DISMISS_DISTANCE_FRACTION = 0.24f
    }
}
