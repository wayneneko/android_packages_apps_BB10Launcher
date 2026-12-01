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
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.style.ClickableSpan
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
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.nativecore.DetectedEntityKind
import org.p26.bb10launcher.util.IconLoader
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Authentic BlackBerry 10 OS 10.3 In-Hub Notification & Message Detail Viewer.
 *
 * Solves Android's dismissed `FLAG_AUTO_CANCEL` second-click limitation so tapping a persisted
 * historical Hub record whose original `PendingIntent` has already been consumed or canceled
 * always opens a crisp, responsive BB10 reading sheet with full multi-line body text, selectable
 * copyable content, clickable links, one-tap OTP verification code copy, and an explicit target
 * app / conversation launcher button.
 */
class HubItemDetailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Callbacks {
        fun onOpenTargetApp(item: HubItem)
        fun onReply(item: HubItem)
        fun onCopyText(label: String, text: String)
        fun onDelete(item: HubItem)
        fun onClosed()
    }

    var callbacks: Callbacks? = null

    private var showing: Boolean = false
    val isShowing: Boolean
        get() = showing

    private val d = resources.displayMetrics.density
    private val decelerate = DecelerateInterpolator()

    private val rootColumn: LinearLayout
    private val headerBar: LinearLayout
    private val backBtn: ImageButton
    private val headerTitleView: TextView
    private val deleteBtn: ImageButton

    private val bodyScrollView: ScrollView
    private val senderIconView: ImageView
    private val itemTitleView: TextView
    private val itemMetaView: TextView
    private val otpBannerBtn: LinearLayout
    private val otpBannerLabelView: TextView
    private val fullBodyView: TextView

    private val bottomBarContainer: LinearLayout
    private val bottomButtonsRow: LinearLayout
    private val copyTextBtn: LinearLayout
    private val replyBtn: LinearLayout
    private val openExternalBtn: LinearLayout
    private val openExternalLabelView: TextView

    private var currentItem: HubItem? = null
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var sheetAnimator: ValueAnimator? = null
    private val statusBarSpacer: View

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

        // 1. Header bar (R.color.bb10_hub_header_bg + 4dp R.color.bb10_accent bottom rule)
        headerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            minimumHeight = dp(50f)
            setPadding(dp(4f), dp(6f), dp(4f), dp(6f))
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

        headerTitleView = TextView(context).apply {
            text = context.getString(R.string.hub_detail_title_notif)
            textSize = 17f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_header_text))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4f), 0, dp(4f), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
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
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f))
            setOnClickListener {
                val target = currentItem ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks?.onDelete(target)
                close()
            }
        }

        headerBar.addView(backBtn)
        headerBar.addView(headerTitleView)
        headerBar.addView(deleteBtn)
        rootColumn.addView(
            headerBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val accentRule = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_accent))
        }
        rootColumn.addView(
            accentRule,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(4, dp(4f)),
            ),
        )

        // 2. Scrollable body (R.color.bb10_hub_surface)
        bodyScrollView = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
        }

        val scrollContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(20f))
        }

        // Sender / Title card header: [36dp Icon] + [16.5sp Bold item.title] + [12sp app • date/time]
        val senderHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(16f), dp(16f), dp(16f), dp(12f))
        }

        senderIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply {
                marginEnd = dp(12f)
                topMargin = dp(2f)
            }
        }

        val senderTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        itemTitleView = TextView(context).apply {
            textSize = 16.5f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setLineSpacing(1.5f * d, 1f)
        }

        itemMetaView = TextView(context).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4f)
            }
        }

        senderTextCol.addView(itemTitleView)
        senderTextCol.addView(itemMetaView)
        senderHeaderRow.addView(senderIconView)
        senderHeaderRow.addView(senderTextCol)
        scrollContent.addView(
            senderHeaderRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Optional prominent #0092CC OTP quick-copy banner button [复制验证码 XXXX]
        val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
        otpBannerBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = createPrimaryAccentBackground(accentColor)
            minimumHeight = dp(40f)
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            isClickable = true
            isFocusable = true
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(16f)
                marginEnd = dp(16f)
                bottomMargin = dp(12f)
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
                callbacks?.onCopyText(
                    context.getString(copyRes, otp),
                    otp,
                )
            }
        }
        val otpCopyIcon = ImageView(context).apply {
            setImageDrawable(HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.COPY, Color.WHITE))
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(18f), dp(18f)).apply {
                marginEnd = dp(8f)
            }
        }
        otpBannerLabelView = TextView(context).apply {
            textSize = 13.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        otpBannerBtn.addView(otpCopyIcon)
        otpBannerBtn.addView(otpBannerLabelView)
        scrollContent.addView(otpBannerBtn)

        // 1px bb10_hub_divider
        val bodyDivider = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_divider))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1,
            ).apply {
                marginStart = dp(16f)
                marginEnd = dp(16f)
            }
        }
        scrollContent.addView(bodyDivider)

        // Full multi-line body TextView (14.5sp, lineSpacingExtra = 4dp, selectable + CJK native entities)
        fullBodyView = TextView(context).apply {
            textSize = 14.5f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setLinkTextColor(accentColor)
            setLineSpacing(4f * d, 1f)
            linksClickable = true
            setTextIsSelectable(true)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            installSelectableLinkTouchDispatch(this)
        }
        scrollContent.addView(fullBodyView)

        bodyScrollView.addView(
            scrollContent,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        rootColumn.addView(
            bodyScrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // 3. Bottom action bar (R.color.bb10_hub_bottom_bar_bg, padded with bottomInset)
        bottomBarContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_bg))
        }

        val bottomTopBorder = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_border))
        }
        bottomBarContainer.addView(
            bottomTopBorder,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1),
        )

        bottomButtonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }

        val secondaryIconColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_icon)
        val secondaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_text)

        copyTextBtn = buildSecondaryActionButton(
            glyph = HubCategoryIcons.Glyph.COPY,
            label = context.getString(R.string.hub_detail_copy_text),
            iconColor = secondaryIconColor,
            textColor = secondaryTextColor,
        ) {
            val target = currentItem ?: return@buildSecondaryActionButton
            val copyContent = target.fullBody.ifBlank { target.body }.ifBlank { target.title }
            if (copyContent.isNotBlank()) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks?.onCopyText(
                    context.getString(R.string.hub_detail_copy_text),
                    copyContent,
                )
            }
        }

        replyBtn = buildSecondaryActionButton(
            glyph = HubCategoryIcons.Glyph.REPLY_LEFT,
            label = context.getString(R.string.hub_reply_button),
            iconColor = secondaryIconColor,
            textColor = secondaryTextColor,
        ) {
            val target = currentItem ?: return@buildSecondaryActionButton
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            callbacks?.onReply(target)
        }

        val openPair = buildPrimaryOpenButton(accentColor) {
            val target = currentItem ?: return@buildPrimaryOpenButton
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            callbacks?.onOpenTargetApp(target)
        }
        openExternalBtn = openPair.first
        openExternalLabelView = openPair.second

        bottomButtonsRow.addView(copyTextBtn)
        bottomButtonsRow.addView(replyBtn)
        bottomButtonsRow.addView(openExternalBtn)

        bottomBarContainer.addView(
            bottomButtonsRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        rootColumn.addView(
            bottomBarContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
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
                if (fullBodyView.hasSelection()) return false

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
                    isDraggingBack = true
                    dragFromRightEdge = swipeLeftFromRightEdge
                    sheetAnimator?.cancel()
                    sheetAnimator = null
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

                if (!isDraggingBack && !fullBodyView.hasSelection()) {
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

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        topInsetPx = topInset.coerceAtLeast(0)
        bottomInsetPx = bottomInset.coerceAtLeast(0)

        statusBarSpacer.layoutParams = statusBarSpacer.layoutParams.apply {
            height = topInsetPx
        }
        headerBar.setPadding(dp(4f), dp(6f), dp(4f), dp(6f))
        bottomBarContainer.setPadding(0, 0, 0, bottomInsetPx)
    }

    fun showItem(item: HubItem, canOpenExternal: Boolean, iconLoader: IconLoader) {
        sheetAnimator?.cancel()
        sheetAnimator = null

        val wasAlreadyShowing = showing
        currentItem = item
        showing = true
        visibility = VISIBLE

        headerTitleView.text = context.getString(
            if (isMessageStyleItem(item)) {
                R.string.hub_detail_title_msg
            } else {
                R.string.hub_detail_title_notif
            },
        )

        bindSenderIcon(item, iconLoader)

        itemTitleView.text = item.title.ifBlank {
            item.appName.ifBlank { context.getString(R.string.hub_unknown_sender) }
        }
        itemMetaView.text = formatMetadataLine(item)

        val otp = item.otpCode
        if (!otp.isNullOrEmpty()) {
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

        val resolvedBody = item.fullBody.ifBlank { item.body }
        if (resolvedBody.isNotBlank()) {
            val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
            val spannable = buildEntitySpannableBody(resolvedBody, accentColor)
            fullBodyView.setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            fullBodyView.setText(spannable, TextView.BufferType.SPANNABLE)
        } else {
            fullBodyView.setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            fullBodyView.setText(
                context.getString(R.string.hub_empty_message),
                TextView.BufferType.NORMAL,
            )
        }

        bindBottomActions(item, canOpenExternal)
        bodyScrollView.scrollTo(0, 0)

        if (!wasAlreadyShowing || translationX > 0.5f) {
            val sheetWidth = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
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

        requestFocus()
    }

    fun close() {
        if (!showing) return
        showing = false
        isDraggingBack = false
        dragFromRightEdge = false
        recycleVelocityTracker()
        currentItem = null
        parent?.requestDisallowInterceptTouchEvent(false)
        clearFocus()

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

    override fun onDetachedFromWindow() {
        recycleVelocityTracker()
        sheetAnimator?.cancel()
        sheetAnimator = null
        super.onDetachedFromWindow()
    }

    private fun buildEntitySpannableBody(
        resolvedBody: String,
        @ColorInt accentColor: Int,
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
                        ds.color = accentColor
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
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", value, null)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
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
                widget.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks?.onCopyText(
                    context.getString(R.string.hub_context_copy_otp, value),
                    value,
                )
            }
            DetectedEntityKind.PICKUP_CODE -> {
                widget.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks?.onCopyText(
                    context.getString(R.string.hub_context_copy_pickup, value),
                    value,
                )
            }
        }
    }

    /**
     * Dispatches short single-taps on custom [ClickableSpan]s while preserving Android's native
     * `setTextIsSelectable(true)` long-press selection handles, copy toolbar, and scroll gestures.
     * (`TextView.onTouchEvent` suppresses `ClickableSpan` dispatch when `mAutoLinkMask == 0`.)
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun installSelectableLinkTouchDispatch(textView: TextView) {
        var tapDownX = 0f
        var tapDownY = 0f
        var tapDownTime = 0L
        var activeDownSpan: ClickableSpan? = null

        textView.setOnTouchListener { view, event ->
            val tv = view as TextView
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tapDownX = event.x
                    tapDownY = event.y
                    tapDownTime = event.downTime
                    activeDownSpan = if (tv.hasSelection()) {
                        null
                    } else {
                        findClickableSpanAt(tv, event.x, event.y)
                    }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activeDownSpan != null) {
                        if (tv.hasSelection() || hypot(event.x - tapDownX, event.y - tapDownY) > touchSlop) {
                            activeDownSpan = null
                        }
                    }
                    false
                }
                MotionEvent.ACTION_UP -> {
                    val candidate = activeDownSpan
                    activeDownSpan = null
                    val elapsed = event.eventTime - tapDownTime
                    if (candidate != null &&
                        !tv.hasSelection() &&
                        elapsed < ViewConfiguration.getLongPressTimeout() &&
                        findClickableSpanAt(tv, event.x, event.y) === candidate
                    ) {
                        candidate.onClick(tv)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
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

    private fun isMessageStyleItem(item: HubItem): Boolean {
        return item.source == HubSource.SMS ||
            item.source == HubSource.MMS ||
            item.category == HubCategory.SMS ||
            item.category == HubCategory.MESSAGE ||
            item.category == HubCategory.EMAIL
    }

    private fun bindSenderIcon(item: HubItem, iconLoader: IconLoader) {
        senderIconView.colorFilter = null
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
            senderIconView.setImageDrawable(HubCategoryIcons.createDrawable(glyph, tint))
        } else {
            senderIconView.setImageBitmap(iconLoader.getPackageIcon(item.packageName, item.userId))
        }
    }

    private fun formatMetadataLine(item: HubItem): String {
        val fullDateTime = DateUtils.formatDateTime(
            context,
            item.timestampMs,
            DateUtils.FORMAT_SHOW_DATE or
                DateUtils.FORMAT_SHOW_YEAR or
                DateUtils.FORMAT_SHOW_TIME or
                DateUtils.FORMAT_SHOW_WEEKDAY,
        )
        val parts = ArrayList<String>(3)
        if (item.appName.isNotBlank()) {
            parts.add(item.appName)
        }
        if (item.subText.isNotBlank() && item.subText != item.appName) {
            parts.add(item.subText)
        }
        parts.add(fullDateTime)
        return parts.joinToString(" • ")
    }

    private fun bindBottomActions(item: HubItem, canOpenExternal: Boolean) {
        val showReply = item.canInlineReply
        replyBtn.visibility = if (showReply) VISIBLE else GONE

        if (canOpenExternal) {
            openExternalBtn.visibility = VISIBLE
            openExternalLabelView.text = resolveOpenExternalLabel(item)

            // Secondary buttons wrap cleanly on the left; primary #0092CC action expands on right
            copyTextBtn.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(40f),
            ).apply {
                marginEnd = dp(8f)
            }
            replyBtn.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(40f),
            ).apply {
                marginEnd = dp(8f)
            }
            openExternalBtn.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f)
        } else {
            openExternalBtn.visibility = GONE
            copyTextBtn.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f).apply {
                marginEnd = if (showReply) dp(8f) else 0
            }
            replyBtn.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f)
        }
    }

    private fun resolveOpenExternalLabel(item: HubItem): String {
        return when {
            item.category == HubCategory.BLUETOOTH ->
                context.getString(R.string.hub_detail_open_bt_files)
            item.category == HubCategory.DOWNLOAD ->
                context.getString(R.string.hub_detail_open_downloads)
            !item.conversationShortcutId.isNullOrBlank() ->
                context.getString(R.string.hub_detail_open_chat)
            else ->
                context.getString(
                    R.string.hub_detail_open_app,
                    item.appName.ifBlank { item.packageName },
                )
        }
    }

    private fun buildSecondaryActionButton(
        glyph: HubCategoryIcons.Glyph,
        label: String,
        @ColorInt iconColor: Int,
        @ColorInt textColor: Int,
        onClick: () -> Unit,
    ): LinearLayout {
        val btn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = createSecondaryButtonBackground()
            setPadding(dp(12f), 0, dp(12f), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val iconView = ImageView(context).apply {
            setImageDrawable(HubCategoryIcons.createDrawable(glyph, iconColor))
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(16f), dp(16f)).apply {
                marginEnd = dp(6f)
            }
        }
        val labelView = TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(textColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        btn.addView(iconView)
        btn.addView(labelView)
        return btn
    }

    private fun buildPrimaryOpenButton(
        @ColorInt accentColor: Int,
        onClick: () -> Unit,
    ): Pair<LinearLayout, TextView> {
        val btn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = createPrimaryAccentBackground(accentColor)
            setPadding(dp(12f), 0, dp(12f), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val iconView = ImageView(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.OPEN_EXTERNAL, Color.WHITE),
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(16f), dp(16f)).apply {
                marginEnd = dp(6f)
            }
        }
        val labelView = TextView(context).apply {
            textSize = 13.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        btn.addView(iconView)
        btn.addView(labelView)
        return btn to labelView
    }

    private fun createSecondaryButtonBackground(): Drawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
            setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_border))
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x220092CC), base, mask)
    }

    private fun createPrimaryAccentBackground(@ColorInt accentColor: Int): Drawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(accentColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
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
