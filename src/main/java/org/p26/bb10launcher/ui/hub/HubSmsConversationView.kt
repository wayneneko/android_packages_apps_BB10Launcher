/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Process
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.style.ClickableSpan
import android.util.AttributeSet
import android.util.TypedValue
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
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.hub.HubWorkProfileGuard
import org.p26.bb10launcher.hub.SmsConversationHeaderInfo
import org.p26.bb10launcher.hub.SmsThreadBubble
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.nativecore.DetectedEntityKind
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Built-in BlackBerry 10 OS 10.3 SMS / MMS Conversation Client inside BlackBerry Hub.
 *
 * Architectural guarantees:
 * - Dedicated conversation surface separate from the zero-`EditText` [HubItemDetailView] reader.
 * - BB10 `#F0F0F0` / dark header with Contact Name + raw phone number subtitle, Direct Call (`📞`),
 *   Contact X-Ray, Flag, and Delete actions above the `4dp` `#0092CC` cyan rule.
 * - Frame-1 immediate bubble synthesis from `item.fullBody.ifBlank { item.body }` (zero blank flash)
 *   upgraded seamlessly with full `Telephony.Sms` + `Telephony.Mms` history and live updates.
 * - Strict zero auto-focus on conversation open (`composeInput` stays non-focusable until the user
 *   explicitly taps the compose box or presses `R` on Zinwa P26's physical QWERTY keyboard), local
 *   consumption of `WindowInsetsCompat.Type.ime()`, and deterministic IME hide + focus lock on close
 *   or horizontal back-swipe start.
 */
class HubSmsConversationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Callbacks {
        suspend fun resolveSmsConversationInfo(item: HubItem): SmsConversationHeaderInfo
        suspend fun resolveSmsConversationInfoByAddress(address: String): SmsConversationHeaderInfo
        suspend fun loadSmsThreadHistory(
            threadId: Long,
            address: String?,
            fallbackItem: HubItem?,
        ): List<SmsThreadBubble>
        fun onSendSmsDirect(address: String, body: String): Boolean
        fun onSendInlineReply(item: HubItem, replyText: String): Boolean = false
        fun onCallNumber(number: String?)
        fun onOpenContactXRay(item: HubItem)
        fun onToggleFlag(item: HubItem)
        fun onDelete(item: HubItem)
        fun onCopyTextForUser(userId: Int, label: String, text: String)
        fun onDetailSecurityStateChanged(disallowScreenshot: Boolean) = Unit
        fun onClosed()
    }

    var callbacks: Callbacks? = null

    private var showing: Boolean = false
    val isShowing: Boolean
        get() = showing

    val activeConversationItem: HubItem?
        get() = if (showing) currentItem else null

    val isComposeInputFocused: Boolean
        get() = showing && composeInput.isFocusable && composeInput.hasFocus()

    private val d = resources.displayMetrics.density
    private val decelerate = DecelerateInterpolator()
    private var uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loadJob: Job? = null
    private var activeRequiresFlagSecure: Boolean = false

    private val rootColumn: LinearLayout
    private val statusBarSpacer: View
    private val headerBar: LinearLayout
    private val backBtn: ImageButton
    private val titleBlock: LinearLayout
    private val contactNameView: TextView
    private val rawNumberView: TextView
    private val callBtn: ImageButton
    private val xrayBtn: ImageButton
    private val flagBtn: ImageButton
    private val deleteBtn: ImageButton
    private val accentRule: View

    private val otpBannerBtn: LinearLayout
    private val otpBannerLabelView: TextView

    private val messagesRecyclerView: RecyclerView
    private val layoutManager: LinearLayoutManager
    private val bubbleAdapter: SmsBubbleAdapter

    private val composeBarContainer: LinearLayout
    private val composeInputRow: LinearLayout
    private val composeInput: AppCompatEditText
    private val sendBtn: TextView
    private val lockedBottomSpacer: View

    private var currentItem: HubItem? = null
    private var activeThreadId: Long = -1L
    private var activeRawAddress: String = ""
    private var activeDisplayName: String = ""
    private var activeUserId: Int = Process.myUserHandle().identifier
    private var activeWorkLocked: Boolean = false
    private var activeCopyBlocked: Boolean = false

    private val optimisticOutgoingBubbles = ArrayList<SmsThreadBubble>(4)

    private var topInsetPx: Int = 0
    private var navBottomInsetPx: Int = 0
    private var imeBottomInsetPx: Int = 0
    private var sheetAnimator: ValueAnimator? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val flingCloseVelocityPxPerSec = 520f * d
    private val rightEdgeSwipeZonePx = 36f * d
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var isDraggingBack: Boolean = false
    private var dragFromRightEdge: Boolean = false
    private var velocityTracker: VelocityTracker? = null

    init {
        visibility = GONE
        setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bg))
        elevation = 14f * d
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS

        rootColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        addView(rootColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 0. Pure #000000 status bar band
        statusBarSpacer = View(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        rootColumn.addView(
            statusBarSpacer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0),
        )

        // 1. BB10 #F0F0F0 / dark header bar
        val headerIconTint = ContextCompat.getColor(context, R.color.bb10_hub_header_icon)
        val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
        val callTint = ContextCompat.getColor(context, R.color.bb10_hub_call_answered)

        headerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            minimumHeight = dp(52f)
            setPadding(dp(4f), dp(5f), dp(4f), dp(5f))
        }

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

        titleBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = createBorderlessRipple()
            setPadding(dp(4f), dp(2f), dp(6f), dp(2f))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (!activeWorkLocked) {
                    val item = resolveOrSynthesizeCurrentHubItem()
                    if (item != null) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        callbacks?.onOpenContactXRay(item)
                    }
                }
            }
        }

        contactNameView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_header_text))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }

        rawNumberView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(1.5f)
            }
        }

        titleBlock.addView(contactNameView)
        titleBlock.addView(rawNumberView)

        callBtn = ImageButton(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.CALL_OUTGOING, callTint),
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createBorderlessRipple()
            contentDescription = context.getString(R.string.hub_action_call_back)
            val pad = dp(9f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(40f), dp(44f))
            setOnClickListener {
                val dialAddr = activeRawAddress.trim()
                if (dialAddr.isNotEmpty()) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    lockAndHideIme()
                    callbacks?.onCallNumber(dialAddr)
                }
            }
        }

        xrayBtn = ImageButton(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.CONTACT_XRAY, accentColor),
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createBorderlessRipple()
            contentDescription = context.getString(R.string.hub_action_contact_xray)
            val pad = dp(10f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(40f), dp(44f))
            setOnClickListener {
                val target = resolveOrSynthesizeCurrentHubItem() ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                lockAndHideIme()
                callbacks?.onOpenContactXRay(target)
            }
        }

        flagBtn = ImageButton(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.FLAG, headerIconTint),
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createBorderlessRipple()
            contentDescription = context.getString(R.string.hub_action_flag)
            val pad = dp(10f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(40f), dp(44f))
            setOnClickListener {
                val target = currentItem ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                val next = target.copy(isFlagged = !target.isFlagged)
                currentItem = next
                syncFlagIcon(next)
                callbacks?.onToggleFlag(target)
            }
        }

        deleteBtn = ImageButton(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.TRASH, headerIconTint),
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createBorderlessRipple()
            contentDescription = context.getString(R.string.hub_action_delete)
            val pad = dp(10f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(42f), dp(44f))
            setOnClickListener {
                val target = currentItem ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks?.onDelete(target)
                close()
            }
        }

        headerBar.addView(backBtn)
        headerBar.addView(titleBlock)
        headerBar.addView(callBtn)
        headerBar.addView(xrayBtn)
        headerBar.addView(flagBtn)
        headerBar.addView(deleteBtn)
        rootColumn.addView(
            headerBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Signature 4dp #0092CC cyan bottom rule
        accentRule = View(context).apply {
            setBackgroundColor(accentColor)
        }
        rootColumn.addView(
            accentRule,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(4, dp(4f)),
            ),
        )

        // Optional prominent 1-tap OTP / Pickup Code copy strip right beneath the 4dp cyan rule
        val otpWrap = FrameLayout(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
        }
        otpBannerBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = createPrimaryAccentBackground(accentColor)
            minimumHeight = dp(38f)
            setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
            isClickable = true
            isFocusable = true
            visibility = GONE
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(dp(14f), dp(8f), dp(14f), dp(4f))
            }
            setOnClickListener {
                val target = currentItem ?: return@setOnClickListener
                val otp = target.otpCode?.takeIf { it.isNotEmpty() } ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                val copyRes = if (target.isPickupCode) {
                    R.string.hub_context_copy_pickup
                } else {
                    R.string.hub_context_copy_otp
                }
                callbacks?.onCopyTextForUser(
                    target.userId,
                    context.getString(copyRes, otp),
                    otp,
                )
            }
        }
        val otpCopyIcon = ImageView(context).apply {
            setImageDrawable(HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.COPY, Color.WHITE))
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(17f), dp(17f)).apply {
                marginEnd = dp(8f)
            }
        }
        otpBannerLabelView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        otpBannerBtn.addView(otpCopyIcon)
        otpBannerBtn.addView(otpBannerLabelView)
        otpWrap.addView(otpBannerBtn)
        rootColumn.addView(
            otpWrap,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 2. Dedicated SMS/MMS Conversation RecyclerView
        layoutManager = LinearLayoutManager(context).apply {
            orientation = LinearLayoutManager.VERTICAL
            stackFromEnd = false
        }
        bubbleAdapter = SmsBubbleAdapter()
        messagesRecyclerView = RecyclerView(context).apply {
            this.layoutManager = this@HubSmsConversationView.layoutManager
            this.adapter = bubbleAdapter
            itemAnimator = null
            clipToPadding = false
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
            setPadding(0, dp(10f), 0, dp(14f))
        }
        rootColumn.addView(
            messagesRecyclerView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // 3. Self-contained Bottom SMS Compose Bar (strictly non-auto-focusing on open!)
        composeBarContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
        }
        val topBorder = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_border))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        }
        composeBarContainer.addView(topBorder)

        composeInputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }

        composeInput = AppCompatEditText(context).apply {
            hint = context.getString(R.string.hub_sms_input_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minHeight = dp(38f)
            maxLines = 4
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 3f * d
                setColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
                setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
            }
            setPadding(dp(11f), dp(8f), dp(11f), dp(8f))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                textCursorDrawable = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setSize(max(2, dp(2f)), dp(18f))
                    setColor(accentColor)
                }
            }
            // Start locked out of focus traversal so opening SMS detail on P26 NEVER auto-focuses
            isFocusable = false
            isFocusableInTouchMode = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }

            @SuppressLint("ClickableViewAccessibility")
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN && canReplyInConversation()) {
                    if (!isFocusable || !isFocusableInTouchMode) {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        requestFocus()
                        applySystemInsets(topInsetPx, navBottomInsetPx, imeBottomInsetPx)
                        post {
                            if (showing && isAttachedToWindow && hasFocus()) {
                                val imm = context.getSystemService(InputMethodManager::class.java)
                                imm?.showSoftInput(this, 0)
                            }
                        }
                    }
                }
                false
            }

            setOnFocusChangeListener { _, _ ->
                applySystemInsets(topInsetPx, navBottomInsetPx, imeBottomInsetPx)
            }

            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    dispatchSmsSend()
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
                                dispatchSmsSend()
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
                        syncReplyControlsState()
                    }
                },
            )
        }

        sendBtn = TextView(context).apply {
            text = context.getString(R.string.hub_instant_reply_send)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minHeight = dp(38f)
            background = createPrimaryAccentBackground(accentColor)
            setPadding(dp(15f), dp(8f), dp(15f), dp(8f))
            isClickable = true
            isFocusable = false
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                dispatchSmsSend()
            }
        }

        composeInputRow.addView(composeInput)
        composeInputRow.addView(sendBtn)
        composeBarContainer.addView(
            composeInputRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        rootColumn.addView(
            composeBarContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        lockedBottomSpacer = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            visibility = GONE
        }
        rootColumn.addView(
            lockedBottomSpacer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0),
        )

        syncReplyControlsState()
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
                resetVelocityTracker(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                if (isDraggingBack) return true
                if (composeInput.hasSelection()) return false

                val dx = ev.x - downX
                val dy = ev.y - downY
                val adx = abs(dx)
                val ady = abs(dy)
                val viewW = currentSheetWidth().toFloat()

                val swipeRightBack = dx > touchSlop && adx > ady * HORIZONTAL_SWIPE_DOMINANCE
                val swipeLeftFromRightEdge = downX >= (viewW - rightEdgeSwipeZonePx) &&
                    dx < -touchSlop &&
                    adx > ady * HORIZONTAL_SWIPE_DOMINANCE

                if (swipeRightBack || swipeLeftFromRightEdge) {
                    beginBackDrag(swipeLeftFromRightEdge)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDraggingBack = false
                dragFromRightEdge = false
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

                if (!isDraggingBack && !composeInput.hasSelection()) {
                    val swipeRightBack = dx > touchSlop && adx > ady * HORIZONTAL_SWIPE_DOMINANCE
                    val swipeLeftFromRightEdge = downX >= (sheetW - rightEdgeSwipeZonePx) &&
                        dx < -touchSlop &&
                        adx > ady * HORIZONTAL_SWIPE_DOMINANCE
                    if (swipeRightBack || swipeLeftFromRightEdge) {
                        beginBackDrag(swipeLeftFromRightEdge)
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
                    if (translationX >= sheetW * 0.5f) {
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

    private fun beginBackDrag(fromRightEdge: Boolean) {
        isDraggingBack = true
        dragFromRightEdge = fromRightEdge
        lockAndHideIme()
        sheetAnimator?.cancel()
        sheetAnimator = null
    }

    fun onPredictiveBackStarted() {
        if (!showing) return
        lockAndHideIme()
    }

    fun onPredictiveBackProgressed(progress: Float) {
        if (!showing || isDraggingBack) return
        lockAndHideIme()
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

    /**
     * Applies status bar, navigation bar, and IME insets strictly locally inside
     * [HubSmsConversationView] without ever mutating `HubBottomActionBarView`.
     */
    fun applySystemInsets(
        topInset: Int,
        navBottomInset: Int,
        imeBottomInset: Int = imeBottomInsetPx,
    ) {
        val prevIme = imeBottomInsetPx
        topInsetPx = topInset.coerceAtLeast(0)
        navBottomInsetPx = navBottomInset.coerceAtLeast(0)
        imeBottomInsetPx = imeBottomInset.coerceAtLeast(0)

        statusBarSpacer.layoutParams = statusBarSpacer.layoutParams.apply {
            height = topInsetPx
        }
        val localBottom = if (isComposeInputFocused) {
            max(navBottomInsetPx, imeBottomInsetPx)
        } else {
            navBottomInsetPx
        }
        composeBarContainer.setPadding(0, 0, 0, localBottom)
        lockedBottomSpacer.layoutParams = lockedBottomSpacer.layoutParams.apply {
            height = navBottomInsetPx
        }

        if (showing && isComposeInputFocused && imeBottomInsetPx > prevIme) {
            scrollToLatestMessage(smooth = false)
        }
    }

    fun scrollPage(up: Boolean) {
        if (!showing) return
        val viewport = messagesRecyclerView.height
        val step = if (viewport > 0) (viewport * 0.85f).roundToInt().coerceAtLeast(dp(120f)) else dp(280f)
        messagesRecyclerView.smoothScrollBy(0, if (up) -step else step)
    }

    /**
     * Explicitly unlocks and focuses the bottom SMS reply box (triggered when the user presses `R`
     * on Zinwa P26's physical keyboard or opens a direct SMS compose window).
     */
    fun focusReplyInput(showSoftInput: Boolean = true): Boolean {
        if (!showing || !canReplyInConversation() || composeBarContainer.visibility != VISIBLE) {
            return false
        }
        composeInput.isFocusable = true
        composeInput.isFocusableInTouchMode = true
        composeInput.requestFocus()
        composeInput.setSelection(composeInput.text?.length ?: 0)
        applySystemInsets(topInsetPx, navBottomInsetPx, imeBottomInsetPx)
        if (showSoftInput) {
            composeInput.post {
                if (showing && isAttachedToWindow && composeInput.hasFocus()) {
                    val imm = context.getSystemService(InputMethodManager::class.java)
                    imm?.showSoftInput(composeInput, 0)
                }
            }
        }
        return true
    }

    fun updateActiveItemInPlace(updated: HubItem) {
        if (!showing || currentItem?.id != updated.id) return
        currentItem = updated
        syncFlagIcon(updated)
        syncReplyControlsState()
    }

    /**
     * Invoked whenever `HubRepository.smsProviderGeneration` increments while this view is open,
     * refreshing thread bubbles seamlessly in-place.
     */
    fun onSmsProviderChanged() {
        if (!showing || activeWorkLocked) return
        val item = currentItem
        val threadId = activeThreadId
        val rawAddr = activeRawAddress
        if (item == null && threadId <= 0L && rawAddr.isBlank()) return

        ensureUiScope()
        loadJob?.cancel()
        loadJob = uiScope.launch {
            val loaded = callbacks?.loadSmsThreadHistory(
                threadId = threadId,
                address = rawAddr.ifBlank { item?.replyAddress?.ifBlank { item.senderAddress } },
                fallbackItem = item,
            ).orEmpty()
            if (!showing) return@launch
            val merged = mergeWithFallbackAndOptimistic(loaded, item)
            if (merged.isNotEmpty()) {
                val atBottom = !messagesRecyclerView.canScrollVertically(1)
                bubbleAdapter.submitBubbles(merged, targetHighlightId = extractSmsRowId(item))
                if (atBottom) {
                    scrollToLatestMessage(smooth = true)
                }
            }
        }
    }

    /**
     * Opens an SMS / MMS Hub item into the built-in conversation page.
     * Strictly keeps `composeInput` non-focusable on open so IME never auto-pops on P26!
     */
    fun showConversation(item: HubItem) {
        ensureUiScope()
        loadJob?.cancel()
        loadJob = null
        sheetAnimator?.cancel()
        sheetAnimator = null

        val wasAlreadyShowing = showing
        val isSwitchingTarget = currentItem?.id != item.id
        if (isSwitchingTarget) {
            optimisticOutgoingBubbles.clear()
        }

        currentItem = item
        activeUserId = item.userId
        activeThreadId = item.smsThreadId
        activeRawAddress = item.replyAddress.ifBlank { item.senderAddress }
        activeDisplayName = item.title.ifBlank {
            activeRawAddress.ifBlank {
                item.appName.ifBlank { context.getString(R.string.hub_unknown_sender) }
            }
        }
        showing = true
        visibility = VISIBLE

        // Strictly prevent any auto-focus on composeInput when opening an SMS item!
        lockAndHideIme()
        if (isSwitchingTarget) {
            composeInput.setText("")
        }

        val disallowScreenshot = HubWorkProfileGuard.shouldDisallowScreenshot(context, item.userId)
        activeRequiresFlagSecure = disallowScreenshot
        callbacks?.onDetailSecurityStateChanged(disallowScreenshot)

        activeWorkLocked = HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId)
        activeCopyBlocked = activeWorkLocked ||
            HubWorkProfileGuard.isCrossProfileCopyBlocked(context, item.userId)

        flagBtn.visibility = VISIBLE
        deleteBtn.visibility = VISIBLE
        syncFlagIcon(item)
        bindHeaderTextAndActions()
        bindOtpBanner(item)

        if (activeWorkLocked) {
            composeBarContainer.visibility = GONE
            lockedBottomSpacer.visibility = VISIBLE
            val masked = SmsThreadBubble(
                id = -1L,
                body = context.getString(R.string.hub_work_profile_locked_mask),
                timestampMs = item.timestampMs,
                isIncoming = true,
            )
            bubbleAdapter.submitBubbles(listOf(masked), targetHighlightId = null)
        } else {
            composeBarContainer.visibility = VISIBLE
            lockedBottomSpacer.visibility = GONE
            applySystemInsets(topInsetPx, navBottomInsetPx, imeBottomInsetPx)
            syncReplyControlsState()

            // Frame 1: Immediately render fallback bubble from item's fullBody/body (zero blank flash!)
            val immediateFallback = synthesizeImmediateBubbles(item)
            val targetSmsId = extractSmsRowId(item)
            bubbleAdapter.submitBubbles(immediateFallback, targetHighlightId = targetSmsId)
            scrollToLatestMessage(smooth = false)

            // Async: Resolve canonical contact name + raw phone number + full SMS/MMS thread history
            val targetItemId = item.id
            loadJob = uiScope.launch {
                val info = runCatching { callbacks?.resolveSmsConversationInfo(item) }.getOrNull()
                if (!showing || currentItem?.id != targetItemId) return@launch
                if (info != null) {
                    if (info.threadId > 0L) activeThreadId = info.threadId
                    if (info.rawAddress.isNotBlank()) activeRawAddress = info.rawAddress
                    if (info.displayName.isNotBlank()) activeDisplayName = info.displayName
                    bindHeaderTextAndActions()
                    syncReplyControlsState()
                }

                val queryAddr = activeRawAddress.ifBlank {
                    item.replyAddress.ifBlank { item.senderAddress }
                }
                val loaded = runCatching {
                    callbacks?.loadSmsThreadHistory(
                        threadId = activeThreadId,
                        address = queryAddr,
                        fallbackItem = item,
                    ).orEmpty()
                }.getOrDefault(emptyList())
                if (!showing || currentItem?.id != targetItemId) return@launch

                val merged = mergeWithFallbackAndOptimistic(loaded, item)
                bubbleAdapter.submitBubbles(merged, targetHighlightId = targetSmsId)
                scrollToTargetOrLatest(merged, item, targetSmsId)
            }
        }

        animateSheetEntryIfNeeded(wasAlreadyShowing)
        requestFocus()
    }

    /**
     * Opens a direct SMS conversation for [rawAddress] (e.g. from Contact X-Ray or Send SMS action).
     */
    fun openDirectCompose(
        rawAddress: String,
        displayName: String? = null,
        focusInputOnOpen: Boolean = true,
    ) {
        val cleanAddr = rawAddress.trim()
        if (cleanAddr.isEmpty()) return

        ensureUiScope()
        loadJob?.cancel()
        loadJob = null
        sheetAnimator?.cancel()
        sheetAnimator = null

        val wasAlreadyShowing = showing
        optimisticOutgoingBubbles.clear()
        currentItem = null
        activeUserId = Process.myUserHandle().identifier
        activeThreadId = -1L
        activeRawAddress = cleanAddr
        activeDisplayName = displayName?.takeIf { it.isNotBlank() } ?: cleanAddr
        activeWorkLocked = false
        activeCopyBlocked = false
        showing = true
        visibility = VISIBLE

        activeRequiresFlagSecure = false
        callbacks?.onDetailSecurityStateChanged(false)

        composeInput.setText("")
        if (!focusInputOnOpen) {
            lockAndHideIme()
        }

        flagBtn.visibility = GONE
        deleteBtn.visibility = GONE
        otpBannerBtn.visibility = GONE
        composeBarContainer.visibility = VISIBLE
        lockedBottomSpacer.visibility = GONE
        bindHeaderTextAndActions()
        syncReplyControlsState()
        bubbleAdapter.submitBubbles(emptyList(), targetHighlightId = null)

        val targetAddr = cleanAddr
        loadJob = uiScope.launch {
            val info = runCatching {
                callbacks?.resolveSmsConversationInfoByAddress(targetAddr)
            }.getOrNull()
            if (!showing || currentItem != null || activeRawAddress != targetAddr) return@launch
            if (info != null) {
                if (info.threadId > 0L) activeThreadId = info.threadId
                if (info.rawAddress.isNotBlank()) activeRawAddress = info.rawAddress
                if (info.displayName.isNotBlank()) activeDisplayName = info.displayName
                bindHeaderTextAndActions()
                syncReplyControlsState()
            }
            val loaded = runCatching {
                callbacks?.loadSmsThreadHistory(
                    threadId = activeThreadId,
                    address = activeRawAddress,
                    fallbackItem = null,
                ).orEmpty()
            }.getOrDefault(emptyList())
            if (!showing || currentItem != null) return@launch
            val merged = mergeWithFallbackAndOptimistic(loaded, fallbackItem = null)
            bubbleAdapter.submitBubbles(merged, targetHighlightId = null)
            scrollToLatestMessage(smooth = false)
        }

        animateSheetEntryIfNeeded(wasAlreadyShowing)
        if (focusInputOnOpen) {
            focusReplyInput(showSoftInput = true)
        } else {
            requestFocus()
        }
    }

    fun close() {
        if (!showing) return
        showing = false
        loadJob?.cancel()
        loadJob = null
        isDraggingBack = false
        dragFromRightEdge = false
        recycleVelocityTracker()
        currentItem = null
        optimisticOutgoingBubbles.clear()

        lockAndHideIme()
        parent?.requestDisallowInterceptTouchEvent(false)

        if (activeRequiresFlagSecure) {
            activeRequiresFlagSecure = false
            callbacks?.onDetailSecurityStateChanged(false)
        }
        callbacks?.onClosed()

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
                        if (sheetAnimator === animation) {
                            sheetAnimator = null
                        }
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

    private fun animateSheetEntryIfNeeded(wasAlreadyShowing: Boolean) {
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
                            if (sheetAnimator === animation) {
                                sheetAnimator = null
                            }
                            if (showing) {
                                translationX = 0f
                            }
                        }
                    },
                )
                start()
            }
        } else {
            translationX = 0f
        }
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
                        if (sheetAnimator === animation) {
                            sheetAnimator = null
                        }
                        if (showing && !isDraggingBack) {
                            translationX = 0f
                        }
                    }
                },
            )
            start()
        }
    }

    override fun onDetachedFromWindow() {
        loadJob?.cancel()
        loadJob = null
        lockAndHideIme()
        if (activeRequiresFlagSecure || showing) {
            activeRequiresFlagSecure = false
            callbacks?.onDetailSecurityStateChanged(false)
        }
        uiScope.cancel()
        recycleVelocityTracker()
        sheetAnimator?.cancel()
        sheetAnimator = null
        super.onDetachedFromWindow()
    }

    private fun ensureUiScope() {
        if (uiScope.coroutineContext[Job]?.isCancelled == true) {
            uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
    }

    private fun lockAndHideIme() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        val inputToken = composeInput.windowToken ?: windowToken ?: rootView?.windowToken
        if (inputToken != null) {
            imm?.hideSoftInputFromWindow(inputToken, 0)
        }
        composeInput.clearFocus()
        composeInput.isFocusable = false
        composeInput.isFocusableInTouchMode = false
        composeBarContainer.setPadding(0, 0, 0, navBottomInsetPx)
    }

    private fun bindHeaderTextAndActions() {
        val title = activeDisplayName.ifBlank {
            activeRawAddress.ifBlank { context.getString(R.string.hub_unknown_sender) }
        }
        contactNameView.text = title

        val cleanRaw = activeRawAddress.trim()
        rawNumberView.text = when {
            cleanRaw.isNotEmpty() && !cleanRaw.equals(title, ignoreCase = true) -> cleanRaw
            cleanRaw.isNotEmpty() -> context.getString(R.string.hub_filter_sms) + " • " + cleanRaw
            else -> context.getString(R.string.hub_filter_sms)
        }

        val canCall = !activeWorkLocked && hasDialableSmsDigits()
        callBtn.visibility = if (canCall) VISIBLE else GONE
        xrayBtn.visibility = if (!activeWorkLocked && (cleanRaw.isNotEmpty() || currentItem != null)) {
            VISIBLE
        } else {
            GONE
        }
    }

    private fun hasDialableSmsDigits(): Boolean {
        return activeRawAddress.trim().any { it.isDigit() }
    }

    private fun canRemoteInputReply(): Boolean {
        val item = currentItem ?: return false
        return !activeWorkLocked && item.canInlineReply && !item.replySbnKey.isNullOrBlank()
    }

    private fun canReplyInConversation(): Boolean {
        if (activeWorkLocked) return false
        return hasDialableSmsDigits() || canRemoteInputReply()
    }

    private fun bindOtpBanner(item: HubItem) {
        val otp = item.otpCode
        if (!activeWorkLocked && !activeCopyBlocked && !otp.isNullOrEmpty()) {
            val copyRes = if (item.isPickupCode) {
                R.string.hub_context_copy_pickup
            } else {
                R.string.hub_context_copy_otp
            }
            otpBannerLabelView.text = context.getString(copyRes, otp)
            otpBannerBtn.visibility = VISIBLE
        } else {
            otpBannerBtn.visibility = GONE
        }
    }

    private fun syncFlagIcon(item: HubItem) {
        val tint = ContextCompat.getColor(
            context,
            if (item.isFlagged) R.color.bb10_splat_red else R.color.bb10_hub_header_icon,
        )
        flagBtn.setImageDrawable(HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.FLAG, tint))
    }

    private fun syncReplyControlsState() {
        val canReply = canReplyInConversation()
        composeInput.isEnabled = canReply
        composeInput.alpha = if (canReply) 1f else 0.52f
        if (!canReply) {
            if (composeInput.hasFocus() || composeInput.isFocusable) {
                lockAndHideIme()
            }
            sendBtn.isEnabled = false
            sendBtn.alpha = 0.42f
            return
        }
        sendBtn.isEnabled = true
        val hasText = !composeInput.text.isNullOrBlank()
        sendBtn.alpha = if (hasText) 1f else 0.52f
    }

    private fun dispatchSmsSend() {
        if (activeWorkLocked) return
        val dialable = hasDialableSmsDigits()
        val remoteCapable = canRemoteInputReply()
        if (!dialable && !remoteCapable) {
            Toast.makeText(context, R.string.hub_sms_no_recipient_toast, Toast.LENGTH_SHORT).show()
            return
        }
        val body = composeInput.text?.toString()?.trim().orEmpty()
        if (body.isEmpty()) return

        val targetItem = currentItem
        var sentViaRemoteInput = false
        val sent = if (!dialable && remoteCapable && targetItem != null) {
            sentViaRemoteInput = true
            callbacks?.onSendInlineReply(targetItem, body) == true
        } else {
            val directOk = callbacks?.onSendSmsDirect(activeRawAddress.trim(), body) == true
            if (directOk) {
                true
            } else if (remoteCapable && targetItem != null) {
                sentViaRemoteInput = true
                callbacks?.onSendInlineReply(targetItem, body) == true
            } else {
                false
            }
        }

        if (sent) {
            composeInput.setText("")
            syncReplyControlsState()
            if (!sentViaRemoteInput) {
                Toast.makeText(context, R.string.hub_sms_sent_toast, Toast.LENGTH_SHORT).show()
            }

            val nowMs = System.currentTimeMillis()
            val optimistic = SmsThreadBubble(
                id = -nowMs,
                body = body,
                timestampMs = nowMs,
                isIncoming = false,
            )
            optimisticOutgoingBubbles.add(optimistic)
            val updated = ArrayList(bubbleAdapter.currentBubbles).apply {
                add(optimistic)
            }
            bubbleAdapter.submitBubbles(updated, targetHighlightId = extractSmsRowId(currentItem))
            scrollToLatestMessage(smooth = true)
        } else if (!sentViaRemoteInput) {
            Toast.makeText(context, R.string.hub_sms_failed_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun synthesizeImmediateBubbles(item: HubItem): List<SmsThreadBubble> {
        val cleanBody = cleanDisplaySmsBody(item)
        val syntheticId = extractSmsRowId(item)
            ?: -(item.id.hashCode().toLong().and(0x7FFF_FFFFL).coerceAtLeast(1L))
        return listOf(
            SmsThreadBubble(
                id = syntheticId,
                body = cleanBody,
                timestampMs = item.timestampMs,
                isIncoming = item.isIncoming,
            ),
        )
    }

    private fun cleanDisplaySmsBody(item: HubItem): String {
        var raw = item.fullBody.ifBlank { item.body }.trim()
        if (!item.isIncoming && raw.isNotEmpty()) {
            val sampleSent = context.getString(R.string.hub_sent_prefix, "\u0000")
            val markerIdx = sampleSent.indexOf('\u0000')
            if (markerIdx > 0) {
                val prefix = sampleSent.substring(0, markerIdx)
                if (raw.startsWith(prefix)) {
                    raw = raw.substring(prefix.length).trim()
                }
            }
        }
        return raw.ifBlank {
            item.subText.takeIf { it.isNotBlank() && it != item.appName }
                ?: context.getString(R.string.hub_empty_message)
        }
    }

    private fun mergeWithFallbackAndOptimistic(
        loaded: List<SmsThreadBubble>,
        fallbackItem: HubItem?,
    ): List<SmsThreadBubble> {
        val base = ArrayList<SmsThreadBubble>(loaded.size + 4)
        for (b in loaded) {
            if (b.body.isNotBlank()) {
                base.add(b)
            }
        }

        if (base.isEmpty() && fallbackItem != null) {
            base.addAll(synthesizeImmediateBubbles(fallbackItem))
        } else if (fallbackItem != null) {
            val fallbackBody = cleanDisplaySmsBody(fallbackItem)
            val emptyPlaceholder = context.getString(R.string.hub_empty_message)
            if (fallbackBody.isNotBlank() && fallbackBody != emptyPlaceholder) {
                val targetId = extractSmsRowId(fallbackItem)
                val matched = base.any { b ->
                    (targetId != null && b.id == targetId) ||
                        (abs(b.timestampMs - fallbackItem.timestampMs) <= 90_000L &&
                            (b.body.equals(fallbackBody, ignoreCase = true) ||
                                b.body.contains(fallbackBody) ||
                                fallbackBody.contains(b.body)))
                }
                if (!matched) {
                    base.addAll(synthesizeImmediateBubbles(fallbackItem))
                }
            }
        }

        if (optimisticOutgoingBubbles.isNotEmpty()) {
            val now = System.currentTimeMillis()
            val iter = optimisticOutgoingBubbles.iterator()
            while (iter.hasNext()) {
                val opt = iter.next()
                val committedInProvider = base.any { b ->
                    !b.isIncoming &&
                        abs(b.timestampMs - opt.timestampMs) <= 20_000L &&
                        b.body.trim() == opt.body.trim()
                }
                if (committedInProvider || now - opt.timestampMs > 30_000L) {
                    iter.remove()
                } else {
                    base.add(opt)
                }
            }
        }

        base.sortBy { it.timestampMs }
        return base
    }

    private fun extractSmsRowId(item: HubItem?): Long? {
        val id = item?.id ?: return null
        return when {
            id.startsWith("sms:") -> id.removePrefix("sms:").toLongOrNull()
            id.startsWith("mms:") -> id.removePrefix("mms:").toLongOrNull()?.let { -it }
            else -> null
        }
    }

    private fun scrollToTargetOrLatest(
        bubbles: List<SmsThreadBubble>,
        item: HubItem,
        targetSmsId: Long?,
    ) {
        if (bubbles.isEmpty()) return
        val targetIdx = if (targetSmsId != null) {
            bubbles.indexOfLast { it.id == targetSmsId }
        } else {
            val targetBody = cleanDisplaySmsBody(item)
            bubbles.indexOfLast { b ->
                abs(b.timestampMs - item.timestampMs) <= 60_000L &&
                    b.body.equals(targetBody, ignoreCase = true)
            }
        }
        val scrollIdx = if (targetIdx >= 0) targetIdx else bubbles.lastIndex
        messagesRecyclerView.scrollToPosition(scrollIdx)
        messagesRecyclerView.post {
            if (showing && bubbleAdapter.itemCount > 0) {
                val clamped = scrollIdx.coerceIn(0, bubbleAdapter.itemCount - 1)
                messagesRecyclerView.scrollToPosition(clamped)
            }
        }
    }

    private fun scrollToLatestMessage(smooth: Boolean) {
        val count = bubbleAdapter.itemCount
        if (count <= 0) return
        val lastIdx = count - 1
        if (smooth) {
            messagesRecyclerView.smoothScrollToPosition(lastIdx)
        } else {
            messagesRecyclerView.scrollToPosition(lastIdx)
        }
        messagesRecyclerView.post {
            if (showing && bubbleAdapter.itemCount > 0) {
                messagesRecyclerView.scrollToPosition(bubbleAdapter.itemCount - 1)
            }
        }
    }

    private fun resolveOrSynthesizeCurrentHubItem(): HubItem? {
        currentItem?.let { return it }
        val addr = activeRawAddress.trim()
        if (addr.isEmpty()) return null
        return HubItem(
            id = "sms_direct:$addr",
            source = HubSource.SMS,
            category = HubCategory.SMS,
            packageName = "com.android.mms",
            appName = context.getString(R.string.hub_filter_sms),
            userId = activeUserId,
            title = activeDisplayName.ifBlank { addr },
            body = "",
            fullBody = "",
            subText = "",
            timestampMs = System.currentTimeMillis(),
            isRead = true,
            isActiveNotification = false,
            contactAddress = addr,
            threadId = activeThreadId,
        )
    }

    private inner class SmsBubbleAdapter : RecyclerView.Adapter<SmsBubbleViewHolder>() {
        var currentBubbles: List<SmsThreadBubble> = emptyList()
            private set
        private var highlightedBubbleId: Long? = null
        private var cachedLocale: Locale = Locale.getDefault()
        private var dayHeaderFormat: SimpleDateFormat = createDayFormat(cachedLocale)
        private val calA = Calendar.getInstance()
        private val calB = Calendar.getInstance()

        fun submitBubbles(bubbles: List<SmsThreadBubble>, targetHighlightId: Long?) {
            val activeLocale = context.resources.configuration.locales[0] ?: Locale.getDefault()
            if (activeLocale != cachedLocale) {
                cachedLocale = activeLocale
                dayHeaderFormat = createDayFormat(activeLocale)
            }
            currentBubbles = bubbles
            highlightedBubbleId = if (bubbles.size > 1) targetHighlightId else null
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = currentBubbles.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SmsBubbleViewHolder {
            val ctx = parent.context
            val outer = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            val dayPillWrap = FrameLayout(ctx).apply {
                visibility = GONE
                setPadding(dp(16f), dp(10f), dp(16f), dp(6f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            val dayPill = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_section_text))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 11f * d
                    setColor(ContextCompat.getColor(ctx, R.color.bb10_hub_section_bg))
                    setStroke(1, ContextCompat.getColor(ctx, R.color.bb10_hub_header_divider))
                }
                setPadding(dp(11f), dp(3f), dp(11f), dp(3f))
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                )
            }
            dayPillWrap.addView(dayPill)
            outer.addView(dayPillWrap)

            val bubbleRow = FrameLayout(ctx).apply {
                setPadding(dp(14f), dp(4f), dp(14f), dp(4f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                minimumWidth = dp(64f)
                setPadding(dp(13f), dp(9f), dp(13f), dp(8f))
                isClickable = true
                isLongClickable = true
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.START,
                )
            }

            val msgTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setLineSpacing(3f * d, 1f)
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                installSpanTapAndLongCopyDispatch(this)
            }

            val timeTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                includeFontPadding = false
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(4f)
                    gravity = Gravity.END
                }
            }

            card.addView(msgTv)
            card.addView(timeTv)
            bubbleRow.addView(card)
            outer.addView(bubbleRow)

            return SmsBubbleViewHolder(
                root = outer,
                dayPillWrap = dayPillWrap,
                dayPillView = dayPill,
                cardView = card,
                messageView = msgTv,
                timeView = timeTv,
            )
        }

        override fun onBindViewHolder(holder: SmsBubbleViewHolder, position: Int) {
            val bubble = currentBubbles[position]
            val showDayHeader = if (position == 0) {
                true
            } else {
                !isSameCalendarDay(currentBubbles[position - 1].timestampMs, bubble.timestampMs)
            }
            val dayLabel = if (showDayHeader) {
                dayHeaderFormat.format(Date(bubble.timestampMs))
            } else {
                null
            }
            val isHighlighted = highlightedBubbleId != null && bubble.id == highlightedBubbleId
            holder.bind(bubble, dayLabel, isHighlighted)
        }

        private fun isSameCalendarDay(tsA: Long, tsB: Long): Boolean {
            calA.timeInMillis = tsA
            calB.timeInMillis = tsB
            return calA.get(Calendar.YEAR) == calB.get(Calendar.YEAR) &&
                calA.get(Calendar.DAY_OF_YEAR) == calB.get(Calendar.DAY_OF_YEAR)
        }

        private fun createDayFormat(locale: Locale): SimpleDateFormat {
            val pattern = DateFormat.getBestDateTimePattern(locale, "yyyyMMMdEEEE")
            return SimpleDateFormat(pattern, locale)
        }
    }

    private inner class SmsBubbleViewHolder(
        root: View,
        private val dayPillWrap: FrameLayout,
        private val dayPillView: TextView,
        private val cardView: LinearLayout,
        private val messageView: TextView,
        private val timeView: TextView,
    ) : RecyclerView.ViewHolder(root) {

        private var boundBodyText: String = ""

        init {
            cardView.setOnLongClickListener {
                copyBubbleBodyIfAllowed()
                true
            }
        }

        fun copyBubbleBodyIfAllowed() {
            if (!activeWorkLocked && !activeCopyBlocked && boundBodyText.isNotBlank()) {
                cardView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                callbacks?.onCopyTextForUser(
                    activeUserId,
                    context.getString(R.string.hub_detail_copy_text),
                    boundBodyText,
                )
            }
        }

        fun bind(bubble: SmsThreadBubble, dayLabel: String?, isHighlighted: Boolean) {
            val ctx = itemView.context
            if (dayLabel != null) {
                dayPillView.text = dayLabel
                dayPillWrap.visibility = VISIBLE
            } else {
                dayPillWrap.visibility = GONE
            }

            val accentBlue = ContextCompat.getColor(ctx, R.color.bb10_accent)
            // Theme-aware surface & primary text colors ensure crisp contrast in BOTH light and dark mode!
            val incomingBg = ContextCompat.getColor(ctx, R.color.bb10_hub_section_bg)
            val incomingBorder = ContextCompat.getColor(ctx, R.color.bb10_hub_header_divider)
            val incomingText = ContextCompat.getColor(ctx, R.color.bb10_hub_text_primary)
            val incomingTime = ContextCompat.getColor(ctx, R.color.bb10_hub_text_tertiary)

            val r = 10f * d
            val sharp = 2.5f * d
            cardView.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = if (bubble.isIncoming) {
                    floatArrayOf(sharp, sharp, r, r, r, r, r, r)
                } else {
                    floatArrayOf(r, r, sharp, sharp, r, r, r, r)
                }
                if (bubble.isIncoming) {
                    setColor(incomingBg)
                    if (isHighlighted) {
                        setStroke(max(2, dp(1.5f)), accentBlue)
                    } else {
                        setStroke(1, incomingBorder)
                    }
                } else {
                    setColor(accentBlue)
                }
            }

            (cardView.layoutParams as? LayoutParams)?.let { lp ->
                val targetGrav = if (bubble.isIncoming) Gravity.START else Gravity.END
                if (lp.gravity != targetGrav) {
                    lp.gravity = targetGrav
                    cardView.layoutParams = lp
                }
            }

            val maxBubbleWidth = (currentSheetWidth() * 0.80f).roundToInt().coerceAtLeast(dp(200f))
            messageView.maxWidth = maxBubbleWidth

            val displayBody = bubble.body.ifBlank { ctx.getString(R.string.hub_empty_message) }
            boundBodyText = bubble.body

            if (bubble.isIncoming) {
                messageView.setTextColor(incomingText)
                messageView.setLinkTextColor(accentBlue)
                if (!activeWorkLocked && bubble.body.isNotBlank()) {
                    messageView.setText(
                        buildEntitySpannableBody(displayBody, accentBlue),
                        TextView.BufferType.SPANNABLE,
                    )
                } else {
                    messageView.setText(displayBody, TextView.BufferType.NORMAL)
                }
                timeView.setTextColor(incomingTime)
            } else {
                messageView.setTextColor(Color.WHITE)
                messageView.setLinkTextColor(Color.WHITE)
                if (!activeWorkLocked && bubble.body.isNotBlank()) {
                    messageView.setText(
                        buildEntitySpannableBody(displayBody, Color.WHITE),
                        TextView.BufferType.SPANNABLE,
                    )
                } else {
                    messageView.setText(displayBody, TextView.BufferType.NORMAL)
                }
                timeView.setTextColor(0xE0FFFFFF.toInt())
            }

            val timeFmt = DateFormat.getTimeFormat(ctx.applicationContext)
            timeView.text = if (DateUtils.isToday(bubble.timestampMs)) {
                timeFmt.format(Date(bubble.timestampMs))
            } else {
                DateUtils.formatDateTime(
                    ctx,
                    bubble.timestampMs,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME,
                )
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installSpanTapAndLongCopyDispatch(textView: TextView) {
        var tapDownX = 0f
        var tapDownY = 0f
        var tapDownTime = 0L
        var activeDownSpan: ClickableSpan? = null
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            longPressTriggered = true
            activeDownSpan = null
            val holder = messagesRecyclerView.findContainingViewHolder(textView) as? SmsBubbleViewHolder
            holder?.copyBubbleBodyIfAllowed()
        }

        textView.setOnTouchListener { view, event ->
            val tv = view as TextView
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tapDownX = event.x
                    tapDownY = event.y
                    tapDownTime = event.downTime
                    longPressTriggered = false
                    activeDownSpan = findClickableSpanAt(tv, event.x, event.y)
                    tv.removeCallbacks(longPressRunnable)
                    tv.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (hypot(event.x - tapDownX, event.y - tapDownY) > touchSlop) {
                        activeDownSpan = null
                        tv.removeCallbacks(longPressRunnable)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    tv.removeCallbacks(longPressRunnable)
                    val span = activeDownSpan
                    activeDownSpan = null
                    val elapsed = event.eventTime - tapDownTime
                    if (!longPressTriggered &&
                        span != null &&
                        elapsed < ViewConfiguration.getLongPressTimeout() &&
                        findClickableSpanAt(tv, event.x, event.y) === span
                    ) {
                        span.onClick(tv)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    tv.removeCallbacks(longPressRunnable)
                    activeDownSpan = null
                    false
                }
                else -> false
            }
        }
    }

    private fun findClickableSpanAt(tv: TextView, touchX: Float, touchY: Float): ClickableSpan? {
        val text = tv.text as? Spanned ?: return null
        val layout = tv.layout ?: return null
        val x = touchX - tv.totalPaddingLeft + tv.scrollX
        val y = touchY - tv.totalPaddingTop + tv.scrollY
        if (y < 0f || y > layout.height) return null
        val line = layout.getLineForVertical(y.toInt())
        if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return null

        val offset = layout.getOffsetForHorizontal(line, x)
        val spans = text.getSpans(offset, offset, ClickableSpan::class.java)
        for (span in spans) {
            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            if (offset in start until end) {
                return span
            }
            if (offset == end && end > start) {
                val prevH = layout.getPrimaryHorizontal(end - 1)
                val endH = layout.getPrimaryHorizontal(end)
                if (x in min(prevH, endH)..max(prevH, endH)) {
                    return span
                }
            }
        }
        return null
    }

    private fun buildEntitySpannableBody(
        resolvedBody: String,
        @ColorInt linkColor: Int,
    ): SpannableString {
        val spannable = SpannableString(resolvedBody)
        val bodyLen = resolvedBody.length
        if (bodyLen <= 0) return spannable

        val entities = BB10NativeCore.scanDetailEntities(resolvedBody)
        for (entity in entities) {
            val start = entity.startUtf16
            val end = entity.endUtf16
            val value = entity.actionValue
            if (start < 0 || end <= start || end > bodyLen || value.isEmpty()) continue
            val kind = entity.kind
            spannable.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        handleEntitySpanClick(widget, kind, value)
                    }

                    override fun updateDrawState(ds: TextPaint) {
                        ds.color = linkColor
                        ds.isUnderlineText = true
                    }
                },
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return spannable
    }

    private fun handleEntitySpanClick(
        widget: View,
        kind: DetectedEntityKind,
        value: String,
    ) {
        when (kind) {
            DetectedEntityKind.URL -> {
                widget.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                runCatching {
                    val normalizedUrl = if (value.startsWith("http://", ignoreCase = true) ||
                        value.startsWith("https://", ignoreCase = true)
                    ) {
                        value
                    } else {
                        "https://$value"
                    }
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
            }
            DetectedEntityKind.PHONE -> {
                widget.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks?.onCallNumber(value)
            }
            DetectedEntityKind.EMAIL -> {
                widget.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(value))).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
            }
            DetectedEntityKind.OTP_CODE -> {
                if (!activeCopyBlocked) {
                    widget.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    callbacks?.onCopyTextForUser(
                        activeUserId,
                        context.getString(R.string.hub_context_copy_otp, value),
                        value,
                    )
                }
            }
            DetectedEntityKind.PICKUP_CODE -> {
                if (!activeCopyBlocked) {
                    widget.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    callbacks?.onCopyTextForUser(
                        activeUserId,
                        context.getString(R.string.hub_context_copy_pickup, value),
                        value,
                    )
                }
            }
        }
    }

    private fun currentSheetWidth(): Int {
        return width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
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

    private fun createPrimaryAccentBackground(@ColorInt accentColor: Int): Drawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2.5f * d
            setColor(accentColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2.5f * d
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), base, mask)
    }

    private fun createBorderlessRipple(): Drawable {
        return RippleDrawable(ColorStateList.valueOf(0x22000000), null, null)
    }

    private fun dp(value: Float): Int = (value * d).roundToInt()

    companion object {
        private const val SLIDE_DURATION_MS = 180L
        private const val HORIZONTAL_SWIPE_DOMINANCE = 1.15f
        private const val DISMISS_DISTANCE_FRACTION = 0.24f
    }
}
