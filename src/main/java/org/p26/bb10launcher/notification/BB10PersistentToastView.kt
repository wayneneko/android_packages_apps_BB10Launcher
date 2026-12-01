/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.notification

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.PendingIntent
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.p26.bb10launcher.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

data class BB10PersistentToastModel(
    val key: String,
    val packageName: String,
    val isBluetooth: Boolean,
    val iconDrawable: Drawable?,
    val title: String,
    val statusText: String,
    val progress: Int,
    val progressMax: Int,
    val indeterminate: Boolean,
    val contentIntent: PendingIntent?,
    val cancelLabel: String?,
    val cancelIntent: PendingIntent?,
) {
    val percentText: String
        get() = when {
            indeterminate || progressMax <= 0 -> statusText
            else -> "${((progress.toLong() * 100L) / progressMax.coerceAtLeast(1)).coerceIn(0L, 100L)}%"
        }
}

/**
 * Authentic BlackBerry 10 OS 10.3 persistent progress toast.
 *
 * Renders active Bluetooth file transfers and system/app downloads outside BlackBerry Hub:
 * - Expanded mode: sharp 2dp BB10 charcoal strip (`#EE1E2126`) showing icon, transfer title,
 *   live percentage, optional cancel action, and a crisp `#0092CC` horizontal progress bar.
 * - Minimized pill mode (for long non-Bluetooth downloads or user swipe-up): compact top-right
 *   `[Icon 64%]` capsule so multi-minute downloads never obstruct reading; tap to re-expand.
 */
class BB10PersistentToastView(
    context: Context,
    private val callbacks: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun onToastClicked(model: BB10PersistentToastModel)
        fun onCancelActionClicked(model: BB10PersistentToastModel, intent: PendingIntent)
        fun onMinimizedChanged(minimized: Boolean)
    }

    private val d = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val decelerate = DecelerateInterpolator()

    private val expandedCard: LinearLayout
    private val iconView: ImageView
    private val titleView: TextView
    private val statusView: TextView
    private val progressBar: ProgressBar
    private val cancelBtn: TextView
    private val minimizeBtn: TextView

    private val miniPill: LinearLayout
    private val miniIconView: ImageView
    private val miniPercentView: TextView

    private var boundModel: BB10PersistentToastModel? = null
    var isMinimized: Boolean = false
        private set

    private var animAnimator: ValueAnimator? = null
    private var downRawX = 0f
    private var downRawY = 0f
    private var swipingUp = false

    init {
        val cardMarginH = (10f * d).roundToInt()

        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(COLOR_TOAST_BG)
            setStroke(max(1, d.roundToInt()), COLOR_TOAST_BORDER)
        }

        expandedCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = 8f * d
            isClickable = true
            setOnClickListener {
                val m = boundModel ?: return@setOnClickListener
                if (m.contentIntent != null) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    callbacks.onToastClicked(m)
                }
            }
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (12f * d).roundToInt(),
                (9f * d).roundToInt(),
                (8f * d).roundToInt(),
                (7f * d).roundToInt(),
            )
        }

        iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                (20f * d).roundToInt(),
                (20f * d).roundToInt(),
            ).apply {
                marginEnd = (10f * d).roundToInt()
            }
        }

        titleView = TextView(context).apply {
            textSize = 13.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8f * d).roundToInt()
            }
        }

        statusView = TextView(context).apply {
            textSize = 12.5f
            setTextColor(COLOR_ACCENT_LIGHT)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = (6f * d).roundToInt()
            }
        }

        cancelBtn = TextView(context).apply {
            textSize = 12f
            setTextColor(0xFFFF6B78.toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = makeRipple()
            setPadding((8f * d).roundToInt(), (3f * d).roundToInt(), (8f * d).roundToInt(), (3f * d).roundToInt())
            visibility = GONE
            setOnClickListener {
                val m = boundModel ?: return@setOnClickListener
                val ci = m.cancelIntent ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks.onCancelActionClicked(m, ci)
            }
        }

        minimizeBtn = TextView(context).apply {
            text = "—"
            textSize = 13f
            setTextColor(0xB3FFFFFF.toInt())
            gravity = Gravity.CENTER
            contentDescription = context.getString(R.string.bb10_progress_toast_cd_minimize)
            background = makeRipple()
            layoutParams = LinearLayout.LayoutParams(
                (28f * d).roundToInt(),
                (26f * d).roundToInt(),
            )
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                setMinimizedState(true)
            }
        }

        topRow.addView(iconView)
        topRow.addView(titleView)
        topRow.addView(statusView)
        topRow.addView(cancelBtn)
        topRow.addView(minimizeBtn)
        expandedCard.addView(topRow)

        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = ColorStateList.valueOf(COLOR_ACCENT_BLUE)
            indeterminateTintList = ColorStateList.valueOf(COLOR_ACCENT_BLUE)
            progressBackgroundTintList = ColorStateList.valueOf(0x30FFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(3, (3f * d).roundToInt()),
            )
        }
        expandedCard.addView(progressBar)

        addView(
            expandedCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = cardMarginH
                marginEnd = cardMarginH
            },
        )

        // Compact minimized top-right pill
        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * d
            setColor(COLOR_TOAST_BG)
            setStroke(max(1, d.roundToInt()), COLOR_ACCENT_BLUE)
        }
        miniPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            elevation = 8f * d
            visibility = GONE
            contentDescription = context.getString(R.string.bb10_progress_toast_cd_expand)
            setPadding(
                (10f * d).roundToInt(),
                (5f * d).roundToInt(),
                (11f * d).roundToInt(),
                (5f * d).roundToInt(),
            )
            isClickable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                setMinimizedState(false)
            }
        }
        miniIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                (15f * d).roundToInt(),
                (15f * d).roundToInt(),
            ).apply {
                marginEnd = (6f * d).roundToInt()
            }
        }
        miniPercentView = TextView(context).apply {
            textSize = 11.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
        }
        miniPill.addView(miniIconView)
        miniPill.addView(miniPercentView)
        addView(
            miniPill,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END).apply {
                marginEnd = cardMarginH
            },
        )
    }

    fun bindModel(model: BB10PersistentToastModel, animateIn: Boolean) {
        boundModel = model

        if (model.iconDrawable != null) {
            iconView.visibility = VISIBLE
            iconView.setImageDrawable(model.iconDrawable)
            miniIconView.visibility = VISIBLE
            miniIconView.setImageDrawable(model.iconDrawable.constantState?.newDrawable()?.mutate() ?: model.iconDrawable)
        } else {
            iconView.visibility = GONE
            miniIconView.visibility = GONE
        }

        titleView.text = model.title
        val pct = model.percentText
        statusView.text = pct
        statusView.visibility = if (pct.isNotEmpty()) VISIBLE else GONE
        miniPercentView.text = pct.ifEmpty { "…" }

        progressBar.visibility = VISIBLE
        progressBar.isIndeterminate = model.indeterminate
        if (!model.indeterminate) {
            val safeMax = model.progressMax.coerceAtLeast(1)
            progressBar.max = safeMax
            progressBar.progress = model.progress.coerceIn(0, safeMax)
        }

        if (!model.cancelLabel.isNullOrEmpty() && model.cancelIntent != null) {
            cancelBtn.visibility = VISIBLE
            cancelBtn.text = model.cancelLabel
        } else {
            cancelBtn.visibility = GONE
        }

        // Authentic BB10: Bluetooth transfer toast stays expanded; non-Bluetooth allows quick minimize
        minimizeBtn.visibility = if (model.isBluetooth) GONE else VISIBLE

        applyModeVisibility()

        if (animateIn) {
            animAnimator?.cancel()
            translationY = -(48f * d)
            alpha = 0f
            animAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 180L
                interpolator = decelerate
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    translationY = -(48f * d) * (1f - f)
                    alpha = f
                }
                start()
            }
        } else {
            translationY = 0f
            alpha = 1f
        }
    }

    fun showCompletionFlash(completeLabel: String, onFinished: () -> Unit) {
        if (isMinimized) {
            onFinished()
            return
        }
        titleView.text = completeLabel
        statusView.text = "✓"
        cancelBtn.visibility = GONE
        minimizeBtn.visibility = GONE
        progressBar.isIndeterminate = false
        progressBar.max = 100
        progressBar.progress = 100

        animAnimator?.cancel()
        animAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            startDelay = 750L
            duration = 180L
            interpolator = decelerate
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                translationY = -(44f * d) * f
                alpha = 1f - f
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    onFinished()
                }
            })
            start()
        }
    }

    fun setMinimizedState(minimized: Boolean) {
        if (isMinimized == minimized) return
        isMinimized = minimized
        applyModeVisibility()
        callbacks.onMinimizedChanged(minimized)
    }

    fun resetState() {
        animAnimator?.cancel()
        isMinimized = false
        boundModel = null
        translationY = 0f
        alpha = 1f
        applyModeVisibility()
    }

    private fun applyModeVisibility() {
        expandedCard.visibility = if (isMinimized) GONE else VISIBLE
        miniPill.visibility = if (isMinimized) VISIBLE else GONE
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (isMinimized) return super.onInterceptTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                swipingUp = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (dy < -touchSlop && abs(dy) > abs(dx) * 1.15f) {
                    swipingUp = true
                    return true
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (swipingUp) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_UP -> {
                    swipingUp = false
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    setMinimizedState(true)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    swipingUp = false
                    return true
                }
            }
            return true
        }
        return super.onTouchEvent(ev)
    }

    private fun makeRipple(): Drawable {
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), ColorDrawable(Color.TRANSPARENT), null)
    }

    companion object {
        private const val COLOR_TOAST_BG = 0xEE1D2025.toInt()
        private const val COLOR_TOAST_BORDER = 0xFF3A404B.toInt()
        private const val COLOR_ACCENT_BLUE = 0xFF0092CC.toInt()
        private const val COLOR_ACCENT_LIGHT = 0xFF29B6F6.toInt()
    }
}
