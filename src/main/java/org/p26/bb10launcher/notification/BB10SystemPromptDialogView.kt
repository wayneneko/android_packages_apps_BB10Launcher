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
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.p26.bb10launcher.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class BB10PromptDialogModel(
    val key: String,
    val packageName: String,
    val iconDrawable: Drawable?,
    val title: String,
    val body: String,
    val subText: String,
    val negativeLabel: String,
    val negativeIntent: PendingIntent?,
    val positiveLabel: String,
    val positiveIntent: PendingIntent?,
    val contentIntent: PendingIntent?,
)

/**
 * Authentic BlackBerry 10 OS 10.3 centered system modal confirmation dialog.
 *
 * Used for immediate hardware/system handshakes (e.g. Bluetooth OPP incoming file receive confirm,
 * Bluetooth pairing confirm, Nearby/Quick Share incoming request, USB authorization) that belong
 * in a crisp modal popup rather than inside BlackBerry Hub.
 *
 * Supports Zinwa P26 physical keyboard:
 * - `Enter` triggers the primary positive button (or currently focused button)
 * - `Esc` / `Back` closes the modal overlay
 * - `DPAD_LEFT` / `DPAD_RIGHT` navigates cleanly between Decline and Accept
 */
class BB10SystemPromptDialogView(
    context: Context,
    private val callbacks: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun onPositiveClicked(model: BB10PromptDialogModel)
        fun onNegativeClicked(model: BB10PromptDialogModel)
        fun onCloseOverlayOnly(model: BB10PromptDialogModel)
    }

    private val d = resources.displayMetrics.density
    private val decelerate = DecelerateInterpolator()

    private val scrimView: View
    private val dialogCard: LinearLayout
    private val iconView: ImageView
    private val titleView: TextView
    private val closeBtn: TextView
    private val bodyView: TextView
    private val subTextBadge: TextView
    private val negativeBtn: TextView
    private val positiveBtn: TextView

    private var boundModel: BB10PromptDialogModel? = null
    private var animAnimator: ValueAnimator? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true

        scrimView = View(context).apply {
            setBackgroundColor(0x96000000.toInt())
            isClickable = true
            setOnClickListener {
                // Tapping outside does not accidentally decline a file transfer; keep modal safe
            }
        }
        addView(scrimView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(COLOR_DIALOG_BG)
            setStroke(max(1, d.roundToInt()), COLOR_DIALOG_BORDER)
        }

        dialogCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = 16f * d
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, 2f * d)
                }
            }
            isClickable = true
        }

        // Top 3dp BB10 Cerulean accent bar
        val accentStrip = View(context).apply {
            setBackgroundColor(COLOR_ACCENT_BLUE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(3, (3f * d).roundToInt()),
            )
        }
        dialogCard.addView(accentStrip)

        // Header row: [Icon] [Title] [✕]
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (16f * d).roundToInt(),
                (14f * d).roundToInt(),
                (10f * d).roundToInt(),
                (8f * d).roundToInt(),
            )
        }
        iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                (24f * d).roundToInt(),
                (24f * d).roundToInt(),
            ).apply {
                marginEnd = (10f * d).roundToInt()
            }
        }
        titleView = TextView(context).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        closeBtn = TextView(context).apply {
            text = "✕"
            textSize = 15f
            setTextColor(0xB3FFFFFF.toInt())
            gravity = Gravity.CENTER
            contentDescription = context.getString(R.string.bb10_dialog_cd_close)
            background = makeButtonBg(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(
                (34f * d).roundToInt(),
                (34f * d).roundToInt(),
            )
            setOnClickListener {
                val m = boundModel ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onCloseOverlayOnly(m)
            }
        }
        headerRow.addView(iconView)
        headerRow.addView(titleView)
        headerRow.addView(closeBtn)
        dialogCard.addView(headerRow)

        val headerDivider = View(context).apply {
            setBackgroundColor(COLOR_HAIRLINE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(1, d.roundToInt()),
            ).apply {
                marginStart = (16f * d).roundToInt()
                marginEnd = (16f * d).roundToInt()
            }
        }
        dialogCard.addView(headerDivider)

        // Body content
        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (16f * d).roundToInt(),
                (12f * d).roundToInt(),
                (16f * d).roundToInt(),
                (16f * d).roundToInt(),
            )
        }
        bodyView = TextView(context).apply {
            textSize = 14f
            setTextColor(COLOR_TEXT_BODY)
            setLineSpacing(2f * d, 1f)
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
        subTextBadge = TextView(context).apply {
            textSize = 12.5f
            setTextColor(COLOR_ACCENT_LIGHT)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            val badgeBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 2f * d
                setColor(0x220092CC)
                setStroke(max(1, d.roundToInt()), 0x440092CC)
            }
            background = badgeBg
            setPadding(
                (8f * d).roundToInt(),
                (3f * d).roundToInt(),
                (8f * d).roundToInt(),
                (3f * d).roundToInt(),
            )
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (10f * d).roundToInt()
            }
        }
        contentCol.addView(bodyView)
        contentCol.addView(subTextBadge)
        dialogCard.addView(contentCol)

        // Bottom horizontal hairline + 2-column BB10 action buttons
        val footerTopLine = View(context).apply {
            setBackgroundColor(COLOR_HAIRLINE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(1, d.roundToInt()),
            )
        }
        dialogCard.addView(footerTopLine)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (48f * d).roundToInt(),
            )
        }

        negativeBtn = TextView(context).apply {
            textSize = 14.5f
            setTextColor(COLOR_NEGATIVE_TEXT)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = makeButtonBg(COLOR_BTN_BG)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                val m = boundModel ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks.onNegativeClicked(m)
            }
        }

        val btnDivider = View(context).apply {
            setBackgroundColor(COLOR_HAIRLINE)
            layoutParams = LinearLayout.LayoutParams(
                max(1, d.roundToInt()),
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        positiveBtn = TextView(context).apply {
            textSize = 14.5f
            setTextColor(COLOR_ACCENT_LIGHT)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = makeButtonBg(COLOR_BTN_POSITIVE_BG)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                val m = boundModel ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks.onPositiveClicked(m)
            }
        }

        negativeBtn.nextFocusRightId = View.generateViewId().also { positiveBtn.id = it }
        positiveBtn.nextFocusLeftId = View.generateViewId().also { negativeBtn.id = it }

        buttonRow.addView(negativeBtn)
        buttonRow.addView(btnDivider)
        buttonRow.addView(positiveBtn)
        dialogCard.addView(buttonRow)

        val maxCardW = (348f * d).roundToInt()
        val screenW = resources.displayMetrics.widthPixels
        val targetW = min(maxCardW, (screenW * 0.86f).roundToInt()).coerceAtLeast((260f * d).roundToInt())
        addView(
            dialogCard,
            LayoutParams(targetW, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
    }

    fun bindModel(model: BB10PromptDialogModel, animateIn: Boolean) {
        boundModel = model
        if (model.iconDrawable != null) {
            iconView.visibility = VISIBLE
            iconView.setImageDrawable(model.iconDrawable)
        } else {
            iconView.visibility = GONE
        }
        titleView.text = model.title
        bodyView.text = model.body
        bodyView.visibility = if (model.body.isNotEmpty()) VISIBLE else GONE

        if (model.subText.isNotEmpty()) {
            subTextBadge.visibility = VISIBLE
            subTextBadge.text = model.subText
        } else {
            subTextBadge.visibility = GONE
        }

        negativeBtn.text = model.negativeLabel
        positiveBtn.text = model.positiveLabel

        if (animateIn) {
            animAnimator?.cancel()
            scrimView.alpha = 0f
            dialogCard.alpha = 0f
            dialogCard.scaleX = 0.94f
            dialogCard.scaleY = 0.94f
            animAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 170L
                interpolator = decelerate
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    scrimView.alpha = f
                    dialogCard.alpha = f
                    val s = 0.94f + 0.06f * f
                    dialogCard.scaleX = s
                    dialogCard.scaleY = s
                }
                start()
            }
        } else {
            scrimView.alpha = 1f
            dialogCard.alpha = 1f
            dialogCard.scaleX = 1f
            dialogCard.scaleY = 1f
        }

        positiveBtn.post {
            if (isAttachedToWindow) {
                positiveBtn.requestFocus()
            }
        }
    }

    fun animateOut(onEnd: () -> Unit) {
        animAnimator?.cancel()
        val startA = dialogCard.alpha
        animAnimator = ValueAnimator.ofFloat(startA, 0f).apply {
            duration = 135L
            interpolator = decelerate
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                scrimView.alpha = f
                dialogCard.alpha = f
                val s = 0.95f + 0.05f * f
                dialogCard.scaleX = s
                dialogCard.scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    onEnd()
                }
            })
            start()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val m = boundModel
            if (m != null) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BACK -> {
                        callbacks.onCloseOverlayOnly(m)
                        return true
                    }
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (negativeBtn.hasFocus()) {
                            negativeBtn.performClick()
                        } else {
                            positiveBtn.performClick()
                        }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun makeButtonBg(baseColor: Int): Drawable {
        val stateBg = android.graphics.drawable.StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                ColorDrawable(0x2E00A8DF),
            )
            addState(intArrayOf(), ColorDrawable(baseColor))
        }
        return RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            stateBg,
            null,
        )
    }

    companion object {
        private const val COLOR_DIALOG_BG = 0xFF1C1F24.toInt()
        private const val COLOR_DIALOG_BORDER = 0xFF3A404B.toInt()
        private const val COLOR_HAIRLINE = 0xFF2E333D.toInt()
        private const val COLOR_BTN_BG = 0xFF181B20.toInt()
        private const val COLOR_BTN_POSITIVE_BG = 0x1A0092CC
        private const val COLOR_ACCENT_BLUE = 0xFF0092CC.toInt()
        private const val COLOR_ACCENT_LIGHT = 0xFF29B6F6.toInt()
        private const val COLOR_NEGATIVE_TEXT = 0xFFFF6B78.toInt()
        private const val COLOR_TEXT_BODY = 0xFFE2E6EE.toInt()
    }
}
