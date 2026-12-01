/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.notification

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.p26.bb10launcher.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Data snapshot rendered by [BB10InstantPreviewView].
 */
data class BB10PreviewModel(
    val key: String,
    val packageName: String,
    val iconDrawable: Drawable?,
    val isAvatarIcon: Boolean,
    val title: String,
    val body: String,
    val accentColor: Int,
    val isIncomingCall: Boolean,
    val contentIntent: PendingIntent?,
    val autoCancelOnTap: Boolean,
    val replyAction: ReplySpec?,
    val inlineActions: List<ActionSpec>,
    val otpCode: String? = null,
    val autoDismissMs: Long,
) {
    data class ReplySpec(
        val label: String,
        val remoteInputs: Array<RemoteInput>,
        val actionIntent: PendingIntent,
    )

    data class ActionSpec(
        val label: String,
        val actionIntent: PendingIntent,
        val role: Role,
    ) {
        enum class Role {
            POSITIVE,
            NEGATIVE,
            NEUTRAL,
        }
    }
}

/**
 * 1:1 BlackBerry 10 OS 10.3 (Passport) top-of-screen Instant Preview & Incoming Call toast strip:
 * - 100% full screen width, sharp 0dp corners, zero horizontal margins, compact `#FF1D1F22`
 *   flat charcoal surface sliding directly over the status bar from `y = -H -> 0`, anchored by a
 *   `2dp` bottom accent bar (`#00A8DF` BB10 Cerulean / `#2EB84B` Call Green / `#E5192B` Urgent).
 * - Three-zone horizontal layout:
 *     [34dp Avatar / Monochrome App Icon] | [1-line White Sender + 1-line Grey Snippet] | [Actions]
 * - Right actions adapt cleanly to notification semantics:
 *     1. Incoming Call: flat BB10 crimson Decline handset + emerald Answer handset tiles.
 *     2. System / Bluetooth Confirmation (e.g. "Accept / Decline"): compact flat action tiles + `×`.
 *     3. Messaging / General Notification: `[↩ Reply]` (if RemoteInput present) + `[× Dismiss]`.
 * - Inline Direct Reply expands a single-line dark input bar in-place for instant Zinwa P26
 *   physical QWERTY keyboard typing (`Enter` sends, `Esc`/`Back` closes), pausing auto-dismiss.
 * - Tapping `×` or swiping up/left/right ONLY hides the preview banner (`onDismissPreviewOnly`),
 *   preserving the underlying notification & RemoteInput handle intact in BlackBerry Hub.
 */
class BB10InstantPreviewView(
    context: Context,
    private val callbacks: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun onBodyClicked(model: BB10PreviewModel)
        fun onActionClicked(model: BB10PreviewModel, action: BB10PreviewModel.ActionSpec)
        fun onSendInlineReply(
            model: BB10PreviewModel,
            replySpec: BB10PreviewModel.ReplySpec,
            text: String,
        ): Boolean
        fun onCopyOtpClicked(code: String)
        fun onDismissPreviewOnly()
        fun onReplyExpandedChanged(expanded: Boolean)
        fun onUserInteractionActiveChanged(active: Boolean)
    }

    private val d = resources.displayMetrics.density
    private val vc = ViewConfiguration.get(context)
    private val touchSlop = vc.scaledTouchSlop.toFloat()
    private val minFlingVelocity = vc.scaledMinimumFlingVelocity * 2.2f
    private val decelerate = DecelerateInterpolator()

    private val cardColumn: LinearLayout
    private val mainRow: LinearLayout
    private val iconHolder: FrameLayout
    private val iconImage: ImageView
    private val textArea: LinearLayout
    private val titleView: TextView
    private val bodyView: TextView
    private val rightActionsContainer: LinearLayout

    private val replyDivider: View
    private val replyRow: LinearLayout
    private val replyInput: EditText
    private val replySendBtn: GlyphActionView
    private val accentBar: View

    private var boundModel: BB10PreviewModel? = null
    private var minMainRowHeightPx: Int = (58f * d).roundToInt()

    var isReplyExpanded: Boolean = false
        private set

    private var animAnimator: ValueAnimator? = null
    private var isAnimatingOut: Boolean = false

    // Touch gesture tracking
    private enum class GestureAxis { NONE, HORIZONTAL, VERTICAL }
    private var gestureAxis: GestureAxis = GestureAxis.NONE
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var velocityTracker: VelocityTracker? = null

    init {
        clipChildren = false
        clipToPadding = false

        cardColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_SURFACE_BG)
            elevation = 10f * d
            outlineProvider = ViewOutlineProvider.BOUNDS
        }

        mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = minMainRowHeightPx
        }

        val iconBoxPx = (34f * d).roundToInt()
        iconHolder = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(iconBoxPx, iconBoxPx).apply {
                marginStart = (14f * d).roundToInt()
            }
            val r = 2f * d
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            clipToOutline = true
        }
        iconImage = ImageView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        iconHolder.addView(iconImage)
        mainRow.addView(iconHolder)

        textArea = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            background = makeSubtleRipple()
            setPadding(
                (12f * d).roundToInt(),
                (8f * d).roundToInt(),
                (10f * d).roundToInt(),
                (8f * d).roundToInt(),
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val m = boundModel ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks.onBodyClicked(m)
            }
        }

        titleView = TextView(context).apply {
            textSize = 14.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        bodyView = TextView(context).apply {
            textSize = 12.8f
            setTextColor(COLOR_TEXT_SECONDARY)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (1.5f * d).roundToInt()
            }
        }
        textArea.addView(titleView)
        textArea.addView(bodyView)
        mainRow.addView(textArea)

        rightActionsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        mainRow.addView(rightActionsContainer)
        cardColumn.addView(
            mainRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Expandable single-line inline reply bar (BB10 10.3 Passport physical keyboard workflow)
        replyDivider = View(context).apply {
            setBackgroundColor(COLOR_HAIRLINE)
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(1, d.roundToInt()),
            )
        }
        cardColumn.addView(replyDivider)

        replyRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_REPLY_ROW_BG)
            setPadding((14f * d).roundToInt(), 0, (6f * d).roundToInt(), 0)
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (44f * d).roundToInt(),
            )
        }

        replyInput = EditText(context).apply {
            background = null
            setTextColor(Color.WHITE)
            setHintTextColor(COLOR_TEXT_HINT)
            textSize = 14f
            isSingleLine = true
            maxLines = 1
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_CAP_SENTENCES
            setPadding(0, (6f * d).roundToInt(), (8f * d).roundToInt(), (6f * d).roundToInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitInlineReply()
                    true
                } else {
                    false
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            if (!event.isShiftPressed) {
                                submitInlineReply()
                                return@setOnKeyListener true
                            }
                        }
                        KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BACK -> {
                            closeInlineReply(hideKeyboard = true)
                            callbacks.onDismissPreviewOnly()
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
        }

        replySendBtn = GlyphActionView(context, GlyphActionView.Glyph.SEND, COLOR_ACCENT_BLUE).apply {
            contentDescription = context.getString(R.string.bb10_instant_preview_cd_send)
            background = makeSubtleRipple()
            layoutParams = LinearLayout.LayoutParams((40f * d).roundToInt(), (38f * d).roundToInt())
            setOnClickListener { submitInlineReply() }
        }

        replyRow.addView(replyInput)
        replyRow.addView(replySendBtn)
        cardColumn.addView(replyRow)

        accentBar = View(context).apply {
            setBackgroundColor(COLOR_ACCENT_BLUE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(2, (2f * d).roundToInt()),
            )
        }
        cardColumn.addView(accentBar)

        addView(
            cardColumn,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP),
        )
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (isReplyExpanded &&
            event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_UP
        ) {
            closeInlineReply(hideKeyboard = true)
            callbacks.onDismissPreviewOnly()
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    fun updateStatusBarHeight(statusBarHeightPx: Int) {
        val desired = max((58f * d).roundToInt(), statusBarHeightPx + (26f * d).roundToInt())
        if (desired != minMainRowHeightPx) {
            minMainRowHeightPx = desired
            mainRow.minimumHeight = desired
        }
    }

    fun bindModel(model: BB10PreviewModel, animateIn: Boolean) {
        val sameKey = boundModel?.key == model.key
        boundModel = model

        if (!sameKey && isReplyExpanded) {
            closeInlineReply(hideKeyboard = true)
        }

        if (model.iconDrawable != null) {
            iconHolder.visibility = VISIBLE
            iconImage.setImageDrawable(model.iconDrawable)
            val pad = if (model.isAvatarIcon) 0 else (4f * d).roundToInt()
            iconImage.setPadding(pad, pad, pad, pad)
            iconImage.scaleType = if (model.isAvatarIcon) {
                ImageView.ScaleType.CENTER_CROP
            } else {
                ImageView.ScaleType.FIT_CENTER
            }
        } else {
            iconHolder.visibility = GONE
        }

        titleView.text = model.title
        if (model.body.isNotEmpty()) {
            bodyView.visibility = VISIBLE
            bodyView.text = model.body
        } else {
            bodyView.visibility = GONE
        }
        accentBar.setBackgroundColor(model.accentColor)

        rebuildRightActions(model)

        if (animateIn) {
            playSlideIn()
        } else if (!isAnimatingOut) {
            cardColumn.translationX = 0f
            cardColumn.translationY = 0f
            cardColumn.alpha = 1f
        }
    }

    private fun rebuildRightActions(model: BB10PreviewModel) {
        rightActionsContainer.removeAllViews()

        if (model.isIncomingCall && model.inlineActions.isNotEmpty()) {
            // BB10 10.3 Incoming Call banner tiles: [Decline (Red)] | [Answer (Green)]
            val sorted = model.inlineActions.sortedBy {
                when (it.role) {
                    BB10PreviewModel.ActionSpec.Role.NEGATIVE -> 0
                    BB10PreviewModel.ActionSpec.Role.POSITIVE -> 1
                    BB10PreviewModel.ActionSpec.Role.NEUTRAL -> 2
                }
            }
            for (act in sorted.take(2)) {
                addVerticalDivider()
                val isAnswer = act.role == BB10PreviewModel.ActionSpec.Role.POSITIVE
                val glyph = if (isAnswer) GlyphActionView.Glyph.CALL_ANSWER else GlyphActionView.Glyph.CALL_DECLINE
                val tint = if (isAnswer) COLOR_CALL_GREEN else COLOR_URGENT_RED
                val tileBg = if (isAnswer) 0x242EB84B else 0x24E5192B
                val btn = GlyphActionView(context, glyph, tint).apply {
                    contentDescription = act.label.ifEmpty {
                        context.getString(
                            if (isAnswer) R.string.bb10_instant_preview_cd_answer
                            else R.string.bb10_instant_preview_cd_decline,
                        )
                    }
                    background = RippleDrawable(
                        ColorStateList.valueOf(0x33FFFFFF),
                        ColorDrawable(tileBg),
                        null,
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        (50f * d).roundToInt(),
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        callbacks.onActionClicked(model, act)
                    }
                }
                rightActionsContainer.addView(btn)
            }
            return
        }

        val otp = model.otpCode
        if (!otp.isNullOrEmpty()) {
            addVerticalDivider()
            val copyBtn = TextView(context).apply {
                text = context.getString(R.string.bb10_instant_preview_copy_code, otp)
                textSize = 12f
                setTextColor(COLOR_ACCENT_BLUE)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding((10f * d).roundToInt(), 0, (10f * d).roundToInt(), 0)
                background = makeSubtleRipple()
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    animateOutUp { callbacks.onCopyOtpClicked(otp) }
                }
            }
            rightActionsContainer.addView(copyBtn)
        }

        if (model.replyAction == null && model.inlineActions.isNotEmpty() && otp == null) {
            // Interactive action prompt
            for (act in model.inlineActions.take(2)) {
                addVerticalDivider()
                val textColor = when (act.role) {
                    BB10PreviewModel.ActionSpec.Role.POSITIVE -> COLOR_ACCENT_BLUE
                    BB10PreviewModel.ActionSpec.Role.NEGATIVE -> 0xFFFF5C6C.toInt()
                    BB10PreviewModel.ActionSpec.Role.NEUTRAL -> 0xFFE2E6EE.toInt()
                }
                val btn = TextView(context).apply {
                    text = act.label
                    textSize = 12.5f
                    setTextColor(textColor)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setPadding((12f * d).roundToInt(), 0, (12f * d).roundToInt(), 0)
                    background = makeSubtleRipple()
                    isClickable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        callbacks.onActionClicked(model, act)
                    }
                }
                rightActionsContainer.addView(btn)
            }
        } else if (model.replyAction != null) {
            // BB10 10.3 Instant Preview `[↩]` Inline Reply toggle button
            addVerticalDivider()
            val replyBtn = GlyphActionView(context, GlyphActionView.Glyph.REPLY, Color.WHITE).apply {
                contentDescription = context.getString(R.string.bb10_instant_preview_cd_reply)
                background = makeSubtleRipple()
                layoutParams = LinearLayout.LayoutParams(
                    (44f * d).roundToInt(),
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (isReplyExpanded) {
                        closeInlineReply(hideKeyboard = true)
                    } else {
                        openInlineReply()
                    }
                }
            }
            rightActionsContainer.addView(replyBtn)
        }

        // Far-right BB10 `[×]` preview-only dismiss button (never cancels notification in Hub!)
        addVerticalDivider()
        val closeBtn = GlyphActionView(context, GlyphActionView.Glyph.CLOSE, 0xCCFFFFFF.toInt()).apply {
            contentDescription = context.getString(R.string.bb10_instant_preview_cd_dismiss)
            background = makeSubtleRipple()
            layoutParams = LinearLayout.LayoutParams(
                (42f * d).roundToInt(),
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                animateOutUp { callbacks.onDismissPreviewOnly() }
            }
        }
        rightActionsContainer.addView(closeBtn)
    }

    private fun addVerticalDivider() {
        val div = View(context).apply {
            setBackgroundColor(COLOR_HAIRLINE)
            layoutParams = LinearLayout.LayoutParams(
                max(1, d.roundToInt()),
                (28f * d).roundToInt(),
            )
        }
        rightActionsContainer.addView(div)
    }

    fun openInlineReply() {
        val m = boundModel ?: return
        if (m.replyAction == null || isReplyExpanded) return
        isReplyExpanded = true
        replyDivider.visibility = VISIBLE
        replyRow.visibility = VISIBLE
        replyInput.hint = context.getString(
            R.string.bb10_instant_preview_reply_hint,
            m.title,
        )
        replyInput.setText("")
        callbacks.onReplyExpandedChanged(true)
        // Post focus request by 1 frame so WindowManager applies cleared FLAG_NOT_FOCUSABLE first
        replyInput.post {
            if (isReplyExpanded && isAttachedToWindow) {
                replyInput.requestFocus()
                val imm = context.getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(replyInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    fun closeInlineReply(hideKeyboard: Boolean) {
        if (!isReplyExpanded) return
        isReplyExpanded = false
        if (hideKeyboard) {
            val imm = context.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(replyInput.windowToken, 0)
        }
        replyInput.clearFocus()
        replyRow.visibility = GONE
        replyDivider.visibility = GONE
        callbacks.onReplyExpandedChanged(false)
    }

    private fun submitInlineReply() {
        val m = boundModel ?: return
        val spec = m.replyAction ?: return
        val trimmed = replyInput.text?.toString()?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        val ok = callbacks.onSendInlineReply(m, spec, trimmed)
        if (ok) {
            closeInlineReply(hideKeyboard = true)
            animateOutUp { callbacks.onDismissPreviewOnly() }
        }
    }

    private fun playSlideIn() {
        animAnimator?.cancel()
        isAnimatingOut = false
        cardColumn.translationX = 0f
        cardColumn.alpha = 1f
        val startY = -(cardColumn.height.takeIf { it > 0 }?.toFloat() ?: (68f * d))
        cardColumn.translationY = startY
        animAnimator = ValueAnimator.ofFloat(startY, 0f).apply {
            duration = 200L
            interpolator = decelerate
            addUpdateListener { cardColumn.translationY = it.animatedValue as Float }
            start()
        }
    }

    fun animateOutUp(onEnd: () -> Unit) {
        if (isAnimatingOut) return
        isAnimatingOut = true
        if (isReplyExpanded) {
            closeInlineReply(hideKeyboard = true)
        }
        animAnimator?.cancel()
        val startY = cardColumn.translationY
        val targetY = -(cardColumn.height.takeIf { it > 0 }?.toFloat() ?: (72f * d)) - 8f * d
        animAnimator = ValueAnimator.ofFloat(startY, targetY).apply {
            duration = 180L
            interpolator = decelerate
            addUpdateListener { cardColumn.translationY = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    isAnimatingOut = false
                    onEnd()
                }
            })
            start()
        }
    }

    private fun animateOutHorizontal(toRight: Boolean, onEnd: () -> Unit) {
        if (isAnimatingOut) return
        isAnimatingOut = true
        animAnimator?.cancel()
        val startX = cardColumn.translationX
        val w = width.takeIf { it > 0 }?.toFloat() ?: (360f * d)
        val targetX = if (toRight) w else -w
        animAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 175L
            interpolator = decelerate
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                cardColumn.translationX = startX + (targetX - startX) * f
                cardColumn.alpha = (1f - f).coerceIn(0f, 1f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    isAnimatingOut = false
                    onEnd()
                }
            })
            start()
        }
    }

    private fun animateSnapBack() {
        animAnimator?.cancel()
        val startX = cardColumn.translationX
        val startY = cardColumn.translationY
        val startA = cardColumn.alpha
        animAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 150L
            interpolator = decelerate
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                cardColumn.translationX = startX * (1f - f)
                cardColumn.translationY = startY * (1f - f)
                cardColumn.alpha = startA + (1f - startA) * f
            }
            start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (isAnimatingOut) return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureAxis = GestureAxis.NONE
                downRawX = ev.rawX
                downRawY = ev.rawY
                recycleVelocity()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                callbacks.onUserInteractionActiveChanged(true)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (gestureAxis == GestureAxis.NONE) {
                    if (!isReplyExpanded && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                        gestureAxis = GestureAxis.HORIZONTAL
                        return true
                    }
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        gestureAxis = GestureAxis.VERTICAL
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                callbacks.onUserInteractionActiveChanged(false)
                recycleVelocity()
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (isAnimatingOut) return true
        velocityTracker?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (gestureAxis == GestureAxis.NONE) {
                    if (!isReplyExpanded && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                        gestureAxis = GestureAxis.HORIZONTAL
                    } else if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        gestureAxis = GestureAxis.VERTICAL
                    }
                }
                when (gestureAxis) {
                    GestureAxis.HORIZONTAL -> {
                        val w = (width.takeIf { it > 0 } ?: 1080).toFloat()
                        cardColumn.translationX = dx
                        cardColumn.alpha = (1f - (abs(dx) / (w * 0.75f))).coerceIn(0.25f, 1f)
                    }
                    GestureAxis.VERTICAL -> {
                        if (dy < 0f) {
                            cardColumn.translationY = dy
                        } else if (dy > touchSlop * 1.3f && boundModel?.replyAction != null && !isReplyExpanded) {
                            openInlineReply()
                            cardColumn.translationY = 0f
                        }
                    }
                    GestureAxis.NONE -> Unit
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                callbacks.onUserInteractionActiveChanged(false)
                val vt = velocityTracker
                vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f
                val vy = vt?.yVelocity ?: 0f
                recycleVelocity()

                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                val w = (width.takeIf { it > 0 } ?: 1080).toFloat()

                when (gestureAxis) {
                    GestureAxis.HORIZONTAL -> {
                        if (ev.actionMasked == MotionEvent.ACTION_UP &&
                            (abs(dx) > w * 0.22f || abs(vx) > minFlingVelocity)
                        ) {
                            val toRight = if (abs(vx) > minFlingVelocity) vx > 0f else dx > 0f
                            animateOutHorizontal(toRight) { callbacks.onDismissPreviewOnly() }
                        } else {
                            animateSnapBack()
                        }
                    }
                    GestureAxis.VERTICAL -> {
                        if (dy < -touchSlop * 1.2f || vy < -minFlingVelocity * 0.7f) {
                            animateOutUp { callbacks.onDismissPreviewOnly() }
                        } else {
                            animateSnapBack()
                        }
                    }
                    GestureAxis.NONE -> animateSnapBack()
                }
                gestureAxis = GestureAxis.NONE
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    fun resetImmediate() {
        animAnimator?.cancel()
        isAnimatingOut = false
        if (isReplyExpanded) {
            closeInlineReply(hideKeyboard = false)
        }
        recycleVelocity()
        cardColumn.translationX = 0f
        cardColumn.translationY = 0f
        cardColumn.alpha = 1f
        boundModel = null
    }

    private fun recycleVelocity() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun makeSubtleRipple(): Drawable {
        return RippleDrawable(ColorStateList.valueOf(0x2EFFFFFF), null, null)
    }

    /**
     * Crisp vector-free Canvas icon view rendering BB10 10.3 monochrome flat glyphs.
     */
    private class GlyphActionView(
        context: Context,
        private val glyph: Glyph,
        tintColor: Int,
    ) : View(context) {

        enum class Glyph {
            REPLY,
            CLOSE,
            SEND,
            CALL_ANSWER,
            CALL_DECLINE,
        }

        private val d = resources.displayMetrics.density
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tintColor
            style = Paint.Style.STROKE
            strokeWidth = 1.85f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tintColor
            style = Paint.Style.FILL
        }
        private val path = Path()

        init {
            isClickable = true
            isFocusable = false
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            path.reset()
            when (glyph) {
                Glyph.CLOSE -> {
                    val r = 5.6f * d
                    path.moveTo(cx - r, cy - r)
                    path.lineTo(cx + r, cy + r)
                    path.moveTo(cx + r, cy - r)
                    path.lineTo(cx - r, cy + r)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.REPLY -> {
                    // BB10 left-turn reply arrow `↩`
                    val s = 7.5f * d
                    path.moveTo(cx - s * 0.25f, cy - s * 0.72f)
                    path.lineTo(cx - s * 0.92f, cy - s * 0.08f)
                    path.lineTo(cx - s * 0.25f, cy + s * 0.56f)
                    path.moveTo(cx - s * 0.85f, cy - s * 0.08f)
                    path.lineTo(cx + s * 0.28f, cy - s * 0.08f)
                    path.quadTo(cx + s * 0.92f, cy - s * 0.08f, cx + s * 0.92f, cy + s * 0.58f)
                    path.lineTo(cx + s * 0.92f, cy + s * 0.78f)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.SEND -> {
                    // Crisp BB10 paper-plane / right dart
                    val s = 7.8f * d
                    path.moveTo(cx - s * 0.85f, cy - s * 0.75f)
                    path.lineTo(cx + s * 0.95f, cy)
                    path.lineTo(cx - s * 0.85f, cy + s * 0.75f)
                    path.lineTo(cx - s * 0.42f, cy)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                Glyph.CALL_ANSWER -> {
                    drawHandset(canvas, cx, cy, declined = false)
                }
                Glyph.CALL_DECLINE -> {
                    canvas.save()
                    canvas.rotate(135f, cx, cy)
                    drawHandset(canvas, cx, cy, declined = true)
                    canvas.restore()
                }
            }
        }

        private fun drawHandset(canvas: Canvas, cx: Float, cy: Float, declined: Boolean) {
            val k = (if (declined) 0.88f else 0.92f) * d
            val ox = cx - 12f * k
            val oy = cy - 12f * k
            path.reset()
            path.moveTo(ox + 6.62f * k, oy + 10.79f * k)
            path.cubicTo(
                ox + 8.06f * k, oy + 13.62f * k,
                ox + 10.38f * k, oy + 15.93f * k,
                ox + 13.21f * k, oy + 17.38f * k,
            )
            path.lineTo(ox + 15.41f * k, oy + 15.18f * k)
            path.quadTo(ox + 15.80f * k, oy + 14.79f * k, ox + 16.43f * k, oy + 15.00f * k)
            path.quadTo(ox + 18.18f * k, oy + 15.57f * k, ox + 20.00f * k, oy + 15.57f * k)
            path.quadTo(ox + 21.00f * k, oy + 15.57f * k, ox + 21.00f * k, oy + 16.57f * k)
            path.lineTo(ox + 21.00f * k, oy + 20.00f * k)
            path.quadTo(ox + 21.00f * k, oy + 21.00f * k, ox + 20.00f * k, oy + 21.00f * k)
            path.cubicTo(
                ox + 10.61f * k, oy + 21.00f * k,
                ox + 3.00f * k, oy + 13.39f * k,
                ox + 3.00f * k, oy + 4.00f * k,
            )
            path.quadTo(ox + 3.00f * k, oy + 3.00f * k, ox + 4.00f * k, oy + 3.00f * k)
            path.lineTo(ox + 7.50f * k, oy + 3.00f * k)
            path.quadTo(ox + 8.50f * k, oy + 3.00f * k, ox + 8.50f * k, oy + 4.00f * k)
            path.quadTo(ox + 8.50f * k, oy + 5.85f * k, ox + 9.07f * k, oy + 7.57f * k)
            path.quadTo(ox + 9.25f * k, oy + 8.16f * k, ox + 8.82f * k, oy + 8.59f * k)
            path.close()
            canvas.drawPath(path, fillPaint)
        }
    }

    companion object {
        const val COLOR_SURFACE_BG = 0xFF1D1F22.toInt()
        const val COLOR_REPLY_ROW_BG = 0xFF131518.toInt()
        const val COLOR_TEXT_SECONDARY = 0xFFB8BFC7.toInt()
        const val COLOR_TEXT_HINT = 0xFF7D8590.toInt()
        const val COLOR_HAIRLINE = 0x26FFFFFF
        const val COLOR_ACCENT_BLUE = 0xFF00A8DF.toInt()
        const val COLOR_CALL_GREEN = 0xFF2EB84B.toInt()
        const val COLOR_URGENT_RED = 0xFFE5192B.toInt()

        fun classifyActionRole(label: String, semanticAction: Int): BB10PreviewModel.ActionSpec.Role {
            if (semanticAction == android.app.Notification.Action.SEMANTIC_ACTION_CALL) {
                return BB10PreviewModel.ActionSpec.Role.POSITIVE
            }
            if (semanticAction == android.app.Notification.Action.SEMANTIC_ACTION_DELETE) {
                return BB10PreviewModel.ActionSpec.Role.NEGATIVE
            }
            val lower = label.lowercase(Locale.ROOT)
            return when {
                POSITIVE_TOKENS.any { lower.contains(it) } -> BB10PreviewModel.ActionSpec.Role.POSITIVE
                NEGATIVE_TOKENS.any { lower.contains(it) } -> BB10PreviewModel.ActionSpec.Role.NEGATIVE
                else -> BB10PreviewModel.ActionSpec.Role.NEUTRAL
            }
        }

        private val POSITIVE_TOKENS = listOf(
            "接听", "接受", "同意", "允许", "确认", "answer", "accept", "allow", "approve", "confirm",
        )
        private val NEGATIVE_TOKENS = listOf(
            "挂断", "拒接", "拒绝", "取消", "停止", "忽略", "decline", "reject", "hang", "cancel", "deny", "dismiss",
        )
    }
}
