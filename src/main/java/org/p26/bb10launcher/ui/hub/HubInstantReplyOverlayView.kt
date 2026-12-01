/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.StyleSpan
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
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.util.IconLoader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Authentic BlackBerry 10 OS 10.3 Top-Docked Instant Reply Overlay
 * (`IMG_20261124_220527_102133.png` + Video `00:18–00:21`).
 *
 * Visuals & Mechanics:
 * - Full-screen [FrameLayout] (`visibility = GONE` when closed) with a `25%` black modal scrim
 *   (`0x40000000`) beneath a top-docked `#F5FAFAFA` card bounded at the bottom by a `2dp`
 *   `#333333` rule.
 * - Header displays a `28dp` colored BB10 category glyph (unread gold `#ECC01B` SMS/Bell or
 *   semantic category color when [HubCategoryIcons.usesNativeCategoryGlyph] applies, otherwise the
 *   full-color app icon), `16sp` sender title, and `✕` close button.
 * - Shows up to 4 lines of message context (`fullBody.ifBlank { body }`) above the `#F2F2F2`
 *   reply input (`2dp` radius, `#0092CC` cursor, italic `写入消息` hint) and `#E4E4E4` `发送` button.
 * - Opening immediately invokes [Callbacks.onOpenedMarkRead] (`Video 00:21`), animates the card
 *   down from `-height -> 0f`, focuses the input, and supports Zinwa P26 physical QWERTY typing
 *   (`Enter` without `Shift` sends, `Esc` closes).
 */
class HubInstantReplyOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Callbacks {
        fun onOpenedMarkRead(item: HubItem)
        fun onSendReply(item: HubItem, text: String): Boolean
        fun onClosed()
    }

    var callbacks: Callbacks? = null

    private var showing: Boolean = false
    val isShowing: Boolean
        get() = showing

    private val d = resources.displayMetrics.density
    private val decelerate = DecelerateInterpolator()

    private val scrimView: View
    private val topCard: LinearLayout
    private val cardContent: LinearLayout
    private val headerIconView: ImageView
    private val titleView: TextView
    private val closeBtn: TextView
    private val previewBodyView: TextView
    private val replyInput: ReplyEditText
    private val sendBtn: TextView
    private val bottomBorderView: View

    private var currentItem: HubItem? = null
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var imeBottomPx: Int = 0
    private var cardAnimator: ValueAnimator? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val flingCloseVelocityPxPerSec = 480f * d
    private val edgeSwipeZonePx = 32f * d
    private val tmpLoc = IntArray(2)
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downInsideInput: Boolean = false
    private var isDraggingDismiss: Boolean = false
    private var dragHorizontal: Boolean = false
    private var velocityTracker: VelocityTracker? = null

    init {
        visibility = GONE
        clipChildren = false
        clipToPadding = false

        scrimView = View(context).apply {
            setBackgroundColor(COLOR_MODAL_SCRIM)
            alpha = 0f
            isClickable = true
            isFocusable = false
            setOnClickListener { close() }
        }
        addView(scrimView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        topCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_instant_reply_bg))
            elevation = 12f * d
            isClickable = true
            isFocusable = false
            setPadding(0, dp(10f), 0, 0)
        }

        cardContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), 0, dp(14f), 0)
        }

        // 1. Header row: [28dp Colored Category/App Icon] + [16sp Title] + [✕ Close button]
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        headerIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(28f), dp(28f)).apply {
                marginEnd = dp(10f)
            }
        }

        titleView = TextView(context).apply {
            textSize = 16f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        }

        closeBtn = TextView(context).apply {
            text = "✕"
            textSize = 16f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            gravity = Gravity.CENTER
            contentDescription = context.getString(R.string.action_cancel)
            background = createBorderlessRipple()
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                close()
            }
        }

        headerRow.addView(headerIconView)
        headerRow.addView(titleView)
        headerRow.addView(closeBtn)
        cardContent.addView(
            headerRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 2. Message context preview (13sp, R.color.bb10_hub_text_secondary, max 4 lines)
        previewBodyView = TextView(context).apply {
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(2f * d, 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6f)
            }
        }
        cardContent.addView(previewBodyView)

        // 3. Input & Send row (topMargin = 10dp, bottomMargin = 10dp)
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(10f)
                bottomMargin = dp(10f)
            }
        }

        replyInput = ReplyEditText(context).apply {
            background = createInputBackground()
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            hint = createItalicHint(context.getString(R.string.hub_instant_reply_placeholder))
            textSize = 14f
            minHeight = dp(38f)
            maxLines = 3
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            applyCeruleanCursor(this)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }

            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitReply()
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
                                submitReply()
                                return@setOnKeyListener true
                            }
                        }
                        KeyEvent.KEYCODE_ESCAPE -> {
                            close()
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }

            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        updateSendButtonState(s)
                    }
                },
            )
        }

        sendBtn = TextView(context).apply {
            text = context.getString(R.string.hub_instant_reply_send)
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minHeight = dp(38f)
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
            contentDescription = context.getString(R.string.cd_hub_send_reply)
            background = createSendButtonBackground()
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { submitReply() }
        }

        inputRow.addView(replyInput)
        inputRow.addView(sendBtn)
        cardContent.addView(inputRow)

        topCard.addView(
            cardContent,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        bottomBorderView = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_instant_reply_border))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(2, dp(2f)),
            )
        }
        topCard.addView(bottomBorderView)

        addView(
            topCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP),
        )
        updateSendButtonState(null)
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
                downInsideInput = isTouchInsideReplyInput(ev.rawX, ev.rawY)
                isDraggingDismiss = false
                dragHorizontal = false
                resetVelocityTracker(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                if (isDraggingDismiss) return true

                val dx = ev.x - downX
                val dy = ev.y - downY
                val adx = abs(dx)
                val ady = abs(dy)
                val viewW = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
                val startedAtEdge = downX <= edgeSwipeZonePx || downX >= (viewW - edgeSwipeZonePx)

                val swipeUp = dy < -touchSlop && ady > adx * 1.15f &&
                    (!downInsideInput || !replyInput.canScrollVertically(-1))
                val swipeHorizontalBack = (startedAtEdge || (!downInsideInput && !replyInput.hasSelection())) &&
                    adx > touchSlop * 1.25f &&
                    adx > ady * 1.25f

                if (swipeUp || swipeHorizontalBack) {
                    isDraggingDismiss = true
                    dragHorizontal = swipeHorizontalBack && !swipeUp
                    cardAnimator?.cancel()
                    cardAnimator = null
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDraggingDismiss = false
                dragHorizontal = false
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
                downInsideInput = isTouchInsideReplyInput(ev.rawX, ev.rawY)
                isDraggingDismiss = false
                dragHorizontal = false
                resetVelocityTracker(ev)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                val adx = abs(dx)
                val ady = abs(dy)
                val viewW = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
                val startedAtEdge = downX <= edgeSwipeZonePx || downX >= (viewW - edgeSwipeZonePx)

                if (!isDraggingDismiss) {
                    val swipeUp = dy < -touchSlop && ady > adx * 1.15f
                    val swipeHorizontalBack = (startedAtEdge || !downInsideInput) &&
                        adx > touchSlop * 1.25f &&
                        adx > ady * 1.25f
                    if (swipeUp || swipeHorizontalBack) {
                        isDraggingDismiss = true
                        dragHorizontal = swipeHorizontalBack && !swipeUp
                        cardAnimator?.cancel()
                        cardAnimator = null
                    }
                }

                if (isDraggingDismiss) {
                    val cardH = topCard.height.coerceAtLeast(dp(120f)).toFloat()
                    val targetTy = if (dragHorizontal) {
                        (-adx * 0.65f).coerceIn(-cardH, 0f)
                    } else {
                        dy.coerceIn(-cardH, 0f)
                    }
                    topCard.translationY = targetTy
                    scrimView.alpha = (1f + targetTy / cardH).coerceIn(0f, 1f)
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                val vy = velocityTracker?.yVelocity ?: 0f
                recycleVelocityTracker()

                if (isDraggingDismiss) {
                    val wasHorizontal = dragHorizontal
                    isDraggingDismiss = false
                    dragHorizontal = false
                    val cardH = topCard.height.coerceAtLeast(dp(120f)).toFloat()
                    val shouldDismiss = -topCard.translationY >= cardH * 0.22f ||
                        vy < -flingCloseVelocityPxPerSec ||
                        (wasHorizontal && abs(vx) > flingCloseVelocityPxPerSec)
                    if (shouldDismiss) {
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
                if (isDraggingDismiss) {
                    isDraggingDismiss = false
                    dragHorizontal = false
                    val cardH = topCard.height.coerceAtLeast(dp(120f)).toFloat()
                    if (-topCard.translationY >= cardH * 0.5f) {
                        close()
                    } else {
                        settleBackToOpen()
                    }
                    return true
                }
            }
        }
        return super.onTouchEvent(ev)
    }

    fun onPredictiveBackProgressed(progress: Float) {
        if (!showing || isDraggingDismiss) return
        cardAnimator?.cancel()
        cardAnimator = null
        val cardH = topCard.height.coerceAtLeast(dp(120f)).toFloat()
        val p = progress.coerceIn(0f, 1f)
        topCard.translationY = -p * cardH * 0.38f
        scrimView.alpha = (1f - p * 0.38f).coerceIn(0f, 1f)
    }

    fun onPredictiveBackCancelled() {
        if (!showing || isDraggingDismiss) return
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

    fun applySystemInsets(topInset: Int, bottomInset: Int, imeBottom: Int) {
        topInsetPx = topInset.coerceAtLeast(0)
        bottomInsetPx = bottomInset.coerceAtLeast(0)
        imeBottomPx = imeBottom.coerceAtLeast(0)

        topCard.setPadding(0, topInsetPx + dp(10f), 0, 0)
        val effectiveBottom = max(bottomInsetPx, imeBottomPx)
        (topCard.layoutParams as? LayoutParams)?.let { lp ->
            if (lp.bottomMargin != effectiveBottom) {
                lp.bottomMargin = effectiveBottom
                topCard.layoutParams = lp
            }
        }
    }

    fun openForItem(item: HubItem, iconLoader: IconLoader) {
        cardAnimator?.cancel()
        cardAnimator = null

        currentItem = item
        showing = true
        visibility = VISIBLE

        bindHeaderIcon(item, iconLoader)
        titleView.text = item.title.ifBlank {
            item.appName.ifBlank { context.getString(R.string.hub_unknown_sender) }
        }

        val preview = item.fullBody.ifBlank { item.body }
        if (preview.isNotEmpty()) {
            previewBodyView.text = preview
            previewBodyView.visibility = VISIBLE
        } else {
            previewBodyView.text = ""
            previewBodyView.visibility = GONE
        }

        replyInput.setText("")
        updateSendButtonState(replyInput.text)

        // Video 00:21: Opening Instant Reply immediately marks the target message as read
        callbacks?.onOpenedMarkRead(item)

        val measuredCardHeight = resolveCardHeightForEntry()
        val startY = -measuredCardHeight.toFloat()
        topCard.translationY = startY

        val startScrimAlpha = scrimView.alpha
        cardAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OPEN_DURATION_MS
            interpolator = decelerate
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                topCard.translationY = startY * (1f - t)
                scrimView.alpha = startScrimAlpha + (1f - startScrimAlpha) * t
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (cardAnimator === animation) {
                            cardAnimator = null
                        }
                        if (showing) {
                            topCard.translationY = 0f
                            scrimView.alpha = 1f
                        }
                    }
                },
            )
            start()
        }

        replyInput.requestFocus()
        replyInput.post {
            if (showing && isAttachedToWindow) {
                replyInput.requestFocus()
                val imm = context.getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(replyInput, 0)
            }
        }
    }

    fun close() {
        if (!showing) return
        showing = false
        isDraggingDismiss = false
        dragHorizontal = false
        recycleVelocityTracker()
        currentItem = null
        parent?.requestDisallowInterceptTouchEvent(false)

        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(replyInput.windowToken, 0)
        replyInput.clearFocus()

        callbacks?.onClosed()

        cardAnimator?.cancel()
        cardAnimator = null

        val cardH = topCard.height
        if (!isAttachedToWindow || cardH <= 0) {
            topCard.translationY = 0f
            scrimView.alpha = 0f
            visibility = GONE
            return
        }

        val startY = topCard.translationY
        val targetY = -cardH.toFloat()
        val startScrimAlpha = scrimView.alpha
        val remainingFraction = ((startY - targetY) / cardH.toFloat()).coerceIn(0f, 1f)
        val animDuration = (CLOSE_DURATION_MS * remainingFraction).toLong().coerceIn(70L, CLOSE_DURATION_MS)

        cardAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = animDuration
            interpolator = decelerate
            var cancelled = false
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                topCard.translationY = startY + (targetY - startY) * t
                scrimView.alpha = startScrimAlpha * (1f - t)
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (cardAnimator === animation) {
                            cardAnimator = null
                        }
                        if (!cancelled && !showing) {
                            topCard.translationY = 0f
                            scrimView.alpha = 0f
                            visibility = GONE
                        }
                    }
                },
            )
            start()
        }
    }

    private fun settleBackToOpen() {
        cardAnimator?.cancel()
        val startY = topCard.translationY
        val startAlpha = scrimView.alpha
        if (abs(startY) < 0.5f && abs(1f - startAlpha) < 0.01f) {
            topCard.translationY = 0f
            scrimView.alpha = 1f
            cardAnimator = null
            return
        }
        cardAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 150L
            interpolator = decelerate
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                topCard.translationY = startY * (1f - t)
                scrimView.alpha = startAlpha + (1f - startAlpha) * t
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (cardAnimator === animation) {
                            cardAnimator = null
                        }
                        if (showing && !isDraggingDismiss) {
                            topCard.translationY = 0f
                            scrimView.alpha = 1f
                        }
                    }
                },
            )
            start()
        }
    }

    private fun isTouchInsideReplyInput(rawX: Float, rawY: Float): Boolean {
        if (!replyInput.isShown) return false
        replyInput.getLocationOnScreen(tmpLoc)
        val left = tmpLoc[0].toFloat()
        val top = tmpLoc[1].toFloat()
        return rawX >= left && rawX <= left + replyInput.width &&
            rawY >= top && rawY <= top + replyInput.height
    }

    private fun resetVelocityTracker(ev: MotionEvent) {
        velocityTracker?.clear() ?: run {
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(ev)
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun onDetachedFromWindow() {
        recycleVelocityTracker()
        cardAnimator?.cancel()
        cardAnimator = null
        super.onDetachedFromWindow()
    }

    private fun submitReply() {
        val item = currentItem ?: return
        val trimmed = replyInput.text?.toString()?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        val sent = callbacks?.onSendReply(item, trimmed) ?: false
        if (sent) {
            close()
        }
    }

    private fun bindHeaderIcon(item: HubItem, iconLoader: IconLoader) {
        headerIconView.colorFilter = null
        if (HubCategoryIcons.usesNativeCategoryGlyph(item)) {
            val unreadGold = ContextCompat.getColor(context, R.color.bb10_hub_icon_unread_gold)
            val (glyph, tint) = HubCategoryIcons.resolveRowGlyphAndColor(
                item = item.copy(isRead = false),
                unreadGold = unreadGold,
                readGray = unreadGold,
                missedRed = ContextCompat.getColor(context, R.color.bb10_hub_call_missed),
                answeredTeal = ContextCompat.getColor(context, R.color.bb10_hub_call_answered),
                accentBlue = ContextCompat.getColor(context, R.color.bb10_accent),
            )
            headerIconView.setImageDrawable(HubCategoryIcons.createDrawable(glyph, tint))
        } else {
            headerIconView.setImageBitmap(iconLoader.getPackageIcon(item.packageName, item.userId))
        }
    }

    private fun resolveCardHeightForEntry(): Int {
        val parentW = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val availH = (height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) -
            max(bottomInsetPx, imeBottomPx)
        topCard.measure(
            MeasureSpec.makeMeasureSpec(parentW.coerceAtLeast(1), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(availH.coerceAtLeast(1), MeasureSpec.AT_MOST),
        )
        return topCard.measuredHeight.takeIf { it > 0 } ?: dp(176f)
    }

    private fun updateSendButtonState(text: CharSequence?) {
        val hasText = !text.isNullOrBlank()
        sendBtn.alpha = if (hasText) 1f else 0.62f
    }

    private fun createItalicHint(rawHint: String): CharSequence {
        return SpannableString(rawHint).apply {
            if (isNotEmpty()) {
                setSpan(StyleSpan(Typeface.ITALIC), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private fun applyCeruleanCursor(editText: EditText) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cursorDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setSize(max(2, dp(2f)), dp(18f))
                setColor(ContextCompat.getColor(context, R.color.bb10_accent))
            }
            editText.textCursorDrawable = cursorDrawable
        }
    }

    private fun createInputBackground(): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(ContextCompat.getColor(context, R.color.bb10_hub_instant_reply_input_bg))
            setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_divider))
        }
    }

    private fun createSendButtonBackground(): Drawable {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val borderColor = if (isNight) {
            ContextCompat.getColor(context, R.color.bb10_hub_divider)
        } else {
            COLOR_SEND_BTN_BORDER_LIGHT
        }
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(ContextCompat.getColor(context, R.color.bb10_hub_instant_reply_btn_bg))
            setStroke(1, borderColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x260092CC), base, mask)
    }

    private fun createBorderlessRipple(): Drawable {
        return RippleDrawable(ColorStateList.valueOf(0x22000000), null, null)
    }

    private fun dp(value: Float): Int = (value * d).roundToInt()

    /**
     * Multi-line wrapping [AppCompatEditText] that preserves `IME_ACTION_SEND` on soft keyboards
     * while still allowing `Shift+Enter` newlines on the Zinwa P26 physical QWERTY keyboard.
     */
    private class ReplyEditText(context: Context) : AppCompatEditText(context) {
        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val connection = super.onCreateInputConnection(outAttrs)
            outAttrs.imeOptions = (outAttrs.imeOptions and
                (EditorInfo.IME_MASK_ACTION or EditorInfo.IME_FLAG_NO_ENTER_ACTION).inv()) or
                EditorInfo.IME_ACTION_SEND or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI
            return connection
        }
    }

    companion object {
        private const val COLOR_MODAL_SCRIM = 0x40000000
        private const val COLOR_SEND_BTN_BORDER_LIGHT = 0xFFD0D0D0.toInt()
        private const val OPEN_DURATION_MS = 190L
        private const val CLOSE_DURATION_MS = 160L
    }
}
