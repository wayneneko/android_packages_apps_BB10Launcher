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
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateFormat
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
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubChannel
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.hub.HubWorkProfileGuard
import org.p26.bb10launcher.hub.SmsThreadBubble
import org.p26.bb10launcher.hub.mail.MailAttachmentMeta
import org.p26.bb10launcher.hub.mail.MailCryptoHelper
import org.p26.bb10launcher.hub.mail.MailHubController
import org.p26.bb10launcher.hub.mail.MailMessageRecord
import org.p26.bb10launcher.hub.mail.MailSecurityStatus
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.nativecore.DetectedEntityKind
import org.p26.bb10launcher.util.IconLoader
import java.util.Date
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
        fun onReplyAll(item: HubItem) = onReply(item)
        fun onForward(item: HubItem) = Unit
        fun onFileToFolder(item: HubItem) = Unit
        fun onToggleFlag(item: HubItem) = Unit
        fun onOpenContactXRay(item: HubItem) = Unit
        fun onCopyTextForUser(userId: Int, label: String, text: String)
        fun onDetailSecurityStateChanged(disallowScreenshot: Boolean) = Unit
        suspend fun loadSmsThreadHistory(item: HubItem): List<SmsThreadBubble> = emptyList()
        fun onSendSmsDirect(address: String, body: String): Boolean = false
        fun onDelete(item: HubItem)
        fun onClosed()
    }

    var callbacks: Callbacks? = null

    private var showing: Boolean = false
    val isShowing: Boolean
        get() = showing

    val activeDetailItem: HubItem?
        get() = if (showing) currentItem else null

    val isSmsInputFocused: Boolean
        get() = showing && smsDirectInput.hasFocus()

    private val d = resources.displayMetrics.density
    private val decelerate = DecelerateInterpolator()
    private var uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var smsThreadLoadJob: Job? = null
    private var mailDetailLoadJob: Job? = null
    private var activeDetailRequiresFlagSecure: Boolean = false

    private val rootColumn: LinearLayout
    private val headerBar: LinearLayout
    private val backBtn: ImageButton
    private val headerTitleView: TextView
    private val flagBtn: ImageButton
    private val deleteBtn: ImageButton
    private val accentRule: View

    private val bodyScrollView: ScrollView
    private val senderIconView: ImageView
    private val itemTitleView: TextView
    private val itemMetaView: TextView
    private val contactXRayBtn: LinearLayout
    private val cryptoBannerRow: LinearLayout
    private val cryptoBannerText: TextView
    private val cryptoBannerActionBtn: TextView
    private val mailAttachmentsScroll: HorizontalScrollView
    private val mailAttachmentsRow: LinearLayout
    private val otpBannerBtn: LinearLayout
    private val otpBannerLabelView: TextView
    private val smsThreadSection: LinearLayout
    private val smsBubblesContainer: LinearLayout
    private val fullBodyView: TextView

    private val smsDirectBar: LinearLayout
    private val smsDirectInput: EditText
    private val smsDirectSendBtn: TextView

    private val bottomBarContainer: LinearLayout
    private val bottomButtonsRow: LinearLayout
    private val copyTextBtn: LinearLayout
    private val replyBtn: LinearLayout
    private val replyAllBtn: LinearLayout
    private val forwardBtn: LinearLayout
    private val fileFolderBtn: LinearLayout
    private val openExternalBtn: LinearLayout
    private val openExternalLabelView: TextView

    private var currentItem: HubItem? = null
    private var currentCanOpenExternal: Boolean = false
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var imeBottomInsetPx: Int = 0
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

        flagBtn = ImageButton(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.FLAG, headerIconTint),
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createBorderlessRipple()
            contentDescription = context.getString(R.string.hub_action_flag)
            val pad = dp(10f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(42f), dp(44f))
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
        headerBar.addView(flagBtn)
        headerBar.addView(deleteBtn)
        rootColumn.addView(
            headerBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        accentRule = View(context).apply {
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

        val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
        contactXRayBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * d
                setColor(ContextCompat.getColor(context, R.color.bb10_hub_reply_pill_bg))
                setStroke(1, accentColor)
            }
            setPadding(dp(9f), dp(5f), dp(10f), dp(5f))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(8f)
                topMargin = dp(2f)
            }
            setOnClickListener {
                val target = currentItem ?: return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                callbacks?.onOpenContactXRay(target)
            }
        }
        val xrayIcon = ImageView(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.CONTACT_XRAY, accentColor),
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(15f), dp(15f)).apply {
                marginEnd = dp(5f)
            }
        }
        val xrayLabel = TextView(context).apply {
            text = context.getString(R.string.hub_action_contact_xray)
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(accentColor)
            maxLines = 1
        }
        contactXRayBtn.addView(xrayIcon)
        contactXRayBtn.addView(xrayLabel)

        senderHeaderRow.addView(senderIconView)
        senderHeaderRow.addView(senderTextCol)
        senderHeaderRow.addView(contactXRayBtn)
        scrollContent.addView(
            senderHeaderRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Optional S/MIME / OpenPGP security status banner
        cryptoBannerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 3f * d
                setColor(ContextCompat.getColor(context, R.color.bb10_hub_banner_bg))
                setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
            }
            setPadding(dp(12f), dp(7f), dp(10f), dp(7f))
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(16f)
                marginEnd = dp(16f)
                bottomMargin = dp(10f)
            }
        }
        cryptoBannerText = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        cryptoBannerActionBtn = TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = createPrimaryAccentBackground(accentColor)
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            visibility = GONE
        }
        cryptoBannerRow.addView(cryptoBannerText)
        cryptoBannerRow.addView(cryptoBannerActionBtn)
        scrollContent.addView(cryptoBannerRow)

        // Optional Native Email Attachment Chips Row
        mailAttachmentsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(16f)
                marginEnd = dp(16f)
                bottomMargin = dp(10f)
            }
        }
        mailAttachmentsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        mailAttachmentsScroll.addView(mailAttachmentsRow)
        scrollContent.addView(mailAttachmentsScroll)

        // Optional prominent #0092CC OTP quick-copy banner button [复制验证码 XXXX]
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

        // Inline Multi-Bubble SMS Conversation History section (for SMS / MMS items)
        smsThreadSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = GONE
            setPadding(dp(14f), dp(12f), dp(14f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val smsThreadTitle = TextView(context).apply {
            text = context.getString(R.string.hub_sms_thread_header)
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            setPadding(dp(2f), 0, dp(2f), dp(8f))
        }
        smsBubblesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        smsThreadSection.addView(smsThreadTitle)
        smsThreadSection.addView(smsBubblesContainer)
        scrollContent.addView(smsThreadSection)

        bodyScrollView.addView(
            scrollContent,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        rootColumn.addView(
            bodyScrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // Embedded Direct-Send SMS Bar (100% in-Hub SMS reply via SmsManager without leaving Hub)
        smsDirectBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            visibility = GONE
        }
        val smsTopDiv = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_divider))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        }
        smsDirectBar.addView(smsTopDiv)
        val smsInputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
        }
        smsDirectInput = EditText(context).apply {
            hint = context.getString(R.string.hub_sms_input_hint)
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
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
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    dispatchDirectSmsReply()
                    true
                } else {
                    false
                }
            }
        }
        smsDirectSendBtn = TextView(context).apply {
            text = context.getString(R.string.hub_instant_reply_send)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = createPrimaryAccentBackground(accentColor)
            setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                dispatchDirectSmsReply()
            }
        }
        smsInputRow.addView(smsDirectInput)
        smsInputRow.addView(smsDirectSendBtn)
        smsDirectBar.addView(smsInputRow)
        rootColumn.addView(
            smsDirectBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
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
                callbacks?.onCopyTextForUser(
                    target.userId,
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

        replyAllBtn = buildSecondaryActionButton(
            glyph = HubCategoryIcons.Glyph.REPLY_ALL,
            label = context.getString(R.string.hub_action_reply_all),
            iconColor = secondaryIconColor,
            textColor = secondaryTextColor,
        ) {
            val target = currentItem ?: return@buildSecondaryActionButton
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            callbacks?.onReplyAll(target)
        }

        forwardBtn = buildSecondaryActionButton(
            glyph = HubCategoryIcons.Glyph.FORWARD_RIGHT,
            label = context.getString(R.string.hub_action_forward),
            iconColor = secondaryIconColor,
            textColor = secondaryTextColor,
        ) {
            val target = currentItem ?: return@buildSecondaryActionButton
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            callbacks?.onForward(target)
        }

        fileFolderBtn = buildSecondaryActionButton(
            glyph = HubCategoryIcons.Glyph.FOLDER,
            label = context.getString(R.string.hub_menu_file_folder),
            iconColor = secondaryIconColor,
            textColor = secondaryTextColor,
        ) {
            val target = currentItem ?: return@buildSecondaryActionButton
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            callbacks?.onFileToFolder(target)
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
        bottomButtonsRow.addView(replyAllBtn)
        bottomButtonsRow.addView(forwardBtn)
        bottomButtonsRow.addView(fileFolderBtn)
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

    fun applySystemInsets(topInset: Int, bottomInset: Int, imeBottomInset: Int = imeBottomInsetPx) {
        topInsetPx = topInset.coerceAtLeast(0)
        bottomInsetPx = bottomInset.coerceAtLeast(0)
        imeBottomInsetPx = imeBottomInset.coerceAtLeast(0)

        statusBarSpacer.layoutParams = statusBarSpacer.layoutParams.apply {
            height = topInsetPx
        }
        headerBar.setPadding(dp(4f), dp(6f), dp(4f), dp(6f))
        bottomBarContainer.setPadding(0, 0, 0, max(bottomInsetPx, imeBottomInsetPx))
    }

    fun scrollPage(up: Boolean) {
        if (!showing) return
        val viewport = bodyScrollView.height
        val step = if (viewport > 0) (viewport * 0.85f).roundToInt().coerceAtLeast(dp(120f)) else dp(280f)
        bodyScrollView.smoothScrollBy(0, if (up) -step else step)
    }

    fun updateActiveItemInPlace(updated: HubItem) {
        if (!showing || currentItem?.id != updated.id) return
        currentItem = updated
        syncFlagIcon(updated)
    }

    fun showItem(item: HubItem, canOpenExternal: Boolean, iconLoader: IconLoader) {
        ensureUiScope()
        smsThreadLoadJob?.cancel()
        smsThreadLoadJob = null
        mailDetailLoadJob?.cancel()
        mailDetailLoadJob = null
        sheetAnimator?.cancel()
        sheetAnimator = null

        val wasAlreadyShowing = showing
        val isSwitchingItem = currentItem?.id != item.id
        currentItem = item
        currentCanOpenExternal = canOpenExternal
        showing = true
        visibility = VISIBLE

        // Enforce Work Profile DLP: screenshot restriction, quiet/locked masking, & cross-profile copy guard
        val disallowScreenshot = HubWorkProfileGuard.shouldDisallowScreenshot(context, item.userId)
        activeDetailRequiresFlagSecure = disallowScreenshot
        callbacks?.onDetailSecurityStateChanged(disallowScreenshot)

        val workLockedOrQuiet = HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId)
        val copyBlocked = workLockedOrQuiet || HubWorkProfileGuard.isCrossProfileCopyBlocked(context, item.userId)

        headerTitleView.text = context.getString(
            if (isMessageStyleItem(item)) {
                R.string.hub_detail_title_msg
            } else {
                R.string.hub_detail_title_notif
            },
        )
        syncFlagIcon(item)

        val ruleColor = if (item.accountColorArgb != 0) {
            item.accountColorArgb
        } else {
            ContextCompat.getColor(context, R.color.bb10_accent)
        }
        accentRule.setBackgroundColor(ruleColor)

        bindSenderIcon(item, iconLoader)

        itemTitleView.text = item.title.ifBlank {
            item.appName.ifBlank { context.getString(R.string.hub_unknown_sender) }
        }
        itemMetaView.text = formatMetadataLine(item, null)
        contactXRayBtn.visibility = if (workLockedOrQuiet) GONE else VISIBLE

        if (workLockedOrQuiet) {
            cryptoBannerRow.visibility = GONE
            mailAttachmentsScroll.visibility = GONE
            otpBannerBtn.visibility = GONE
            smsThreadSection.visibility = GONE
            smsDirectBar.visibility = GONE
            fullBodyView.visibility = VISIBLE
            fullBodyView.setTextIsSelectable(false)
            fullBodyView.setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            fullBodyView.setText(
                context.getString(R.string.hub_work_profile_locked_mask),
                TextView.BufferType.NORMAL,
            )
            bindBottomActions(item, canOpenExternal = canOpenExternal, workLockedOrQuiet = true, copyBlocked = true)
        } else {
            cryptoBannerRow.visibility = GONE
            mailAttachmentsScroll.visibility = GONE

            val otp = item.otpCode
            if (!otp.isNullOrEmpty() && !copyBlocked) {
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

            fullBodyView.visibility = VISIBLE
            fullBodyView.setTextIsSelectable(!copyBlocked)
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

            if (item.isNativeMail) {
                val targetId = item.id
                mailDetailLoadJob = uiScope.launch {
                    val mailRecord = withContext(Dispatchers.IO) {
                        MailHubController.getInstance(context).getMessageByHubKey(targetId)
                    }
                    if (!showing || currentItem?.id != targetId || mailRecord == null) return@launch
                    itemMetaView.text = formatMetadataLine(item, mailRecord)
                    bindNativeMailExtras(item, mailRecord)
                    val fullMailBody = mailRecord.plainBody.ifBlank { item.fullBody }.ifBlank { item.body }
                    if (fullMailBody.isNotBlank()) {
                        val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
                        val spannable = buildEntitySpannableBody(fullMailBody, accentColor)
                        fullBodyView.setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
                        fullBodyView.setText(spannable, TextView.BufferType.SPANNABLE)
                    }
                }
            }

            val isSmsItem = item.channel == HubChannel.SMS ||
                item.source == HubSource.SMS ||
                item.source == HubSource.MMS
            if (isSmsItem) {
                if (isSwitchingItem) {
                    smsDirectInput.setText("")
                }
                smsDirectBar.visibility = if (!item.contactAddress.isNullOrBlank()) VISIBLE else GONE
                loadAndRenderInlineSmsThread(item, copyBlocked)
            } else {
                smsThreadSection.visibility = GONE
                smsDirectBar.visibility = GONE
            }

            bindBottomActions(
                item = item,
                canOpenExternal = canOpenExternal,
                workLockedOrQuiet = false,
                copyBlocked = copyBlocked,
            )
        }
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
        smsThreadLoadJob?.cancel()
        smsThreadLoadJob = null
        mailDetailLoadJob?.cancel()
        mailDetailLoadJob = null
        isDraggingBack = false
        dragFromRightEdge = false
        recycleVelocityTracker()
        currentItem = null
        hideSoftInput()
        parent?.requestDisallowInterceptTouchEvent(false)
        clearFocus()

        activeDetailRequiresFlagSecure = false
        callbacks?.onDetailSecurityStateChanged(false)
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
        smsThreadLoadJob?.cancel()
        smsThreadLoadJob = null
        mailDetailLoadJob?.cancel()
        mailDetailLoadJob = null
        if (activeDetailRequiresFlagSecure || showing) {
            activeDetailRequiresFlagSecure = false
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

    private fun hideSoftInput() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        val token = windowToken ?: rootView?.windowToken
        if (token != null) {
            imm?.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun syncFlagIcon(item: HubItem) {
        val tint = ContextCompat.getColor(
            context,
            if (item.isFlagged) R.color.bb10_splat_red else R.color.bb10_hub_header_icon,
        )
        flagBtn.setImageDrawable(HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.FLAG, tint))
    }

    private fun loadAndRenderInlineSmsThread(item: HubItem, copyBlocked: Boolean) {
        smsBubblesContainer.removeAllViews()
        smsThreadSection.visibility = GONE
        smsThreadLoadJob?.cancel()
        smsThreadLoadJob = uiScope.launch {
            val bubbles = callbacks?.loadSmsThreadHistory(item).orEmpty()
            if (!showing || currentItem?.id != item.id) return@launch
            if (bubbles.isEmpty()) {
                smsThreadSection.visibility = GONE
                fullBodyView.visibility = VISIBLE
                return@launch
            }
            fullBodyView.visibility = GONE
            smsThreadSection.visibility = VISIBLE
            renderSmsBubbles(bubbles, copyBlocked, item.userId)
            bodyScrollView.post {
                if (showing && currentItem?.id == item.id) {
                    bodyScrollView.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    private fun renderSmsBubbles(
        bubbles: List<SmsThreadBubble>,
        copyBlocked: Boolean,
        userId: Int,
    ) {
        smsBubblesContainer.removeAllViews()
        val timeFmt = DateFormat.getTimeFormat(context.applicationContext)
        val accentBlue = ContextCompat.getColor(context, R.color.bb10_accent)
        val primaryText = ContextCompat.getColor(context, R.color.bb10_hub_text_primary)
        val tertiaryText = ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary)
        val maxBubbleWidth = (resources.displayMetrics.widthPixels * 0.80f).roundToInt()

        for (bubble in bubbles) {
            val rowWrap = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(8f)
                }
            }

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    val r = 10f * d
                    cornerRadii = if (bubble.isIncoming) {
                        floatArrayOf(2f * d, 2f * d, r, r, r, r, r, r)
                    } else {
                        floatArrayOf(r, r, 2f * d, 2f * d, r, r, r, r)
                    }
                    if (bubble.isIncoming) {
                        setColor(0xFFF2F4F7.toInt())
                        setStroke(1, 0xFFDCE1E8.toInt())
                    } else {
                        setColor(accentBlue)
                    }
                }
                setPadding(dp(12f), dp(8f), dp(12f), dp(7f))
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    if (bubble.isIncoming) Gravity.START else Gravity.END,
                )
            }

            val msgTv = TextView(context).apply {
                textSize = 14f
                maxWidth = maxBubbleWidth
                setLineSpacing(2.5f * d, 1f)
                setTextColor(if (bubble.isIncoming) primaryText else Color.WHITE)
                setLinkTextColor(if (bubble.isIncoming) accentBlue else Color.WHITE)
                val bodyText = bubble.body.ifBlank { context.getString(R.string.hub_empty_message) }
                if (bubble.isIncoming) {
                    setText(buildEntitySpannableBody(bodyText, accentBlue), TextView.BufferType.SPANNABLE)
                } else {
                    text = bodyText
                }
                isLongClickable = true
                setOnLongClickListener {
                    if (!copyBlocked && bubble.body.isNotBlank()) {
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        callbacks?.onCopyTextForUser(
                            userId,
                            context.getString(R.string.hub_detail_copy_text),
                            bubble.body,
                        )
                    }
                    true
                }
            }

            val timeTv = TextView(context).apply {
                textSize = 10.5f
                setTextColor(if (bubble.isIncoming) tertiaryText else 0xD8FFFFFF.toInt())
                val sameDay = DateUtils.isToday(bubble.timestampMs)
                text = if (sameDay) {
                    timeFmt.format(Date(bubble.timestampMs))
                } else {
                    DateUtils.formatDateTime(
                        context,
                        bubble.timestampMs,
                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME,
                    )
                }
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(3f)
                    gravity = Gravity.END
                }
            }

            card.addView(msgTv)
            card.addView(timeTv)
            rowWrap.addView(card)
            smsBubblesContainer.addView(rowWrap)
        }
    }

    private fun dispatchDirectSmsReply() {
        val target = currentItem ?: return
        val addr = target.contactAddress?.trim().orEmpty()
        val body = smsDirectInput.text?.toString()?.trim().orEmpty()
        if (addr.isEmpty() || body.isEmpty()) return

        val ok = callbacks?.onSendSmsDirect(addr, body) == true
        if (ok) {
            smsDirectInput.setText("")
            Toast.makeText(context, R.string.hub_sms_sent_toast, Toast.LENGTH_SHORT).show()
            // Optimistically append outgoing bubble immediately & reload provider history shortly after
            val copyBlocked = HubWorkProfileGuard.isCrossProfileCopyBlocked(context, target.userId)
            val nowMs = System.currentTimeMillis()
            fullBodyView.visibility = GONE
            smsThreadSection.visibility = VISIBLE
            val existingCount = smsBubblesContainer.childCount
            val optimistic = SmsThreadBubble(
                id = -nowMs,
                body = body,
                timestampMs = nowMs,
                isIncoming = false,
            )
            if (existingCount == 0) {
                renderSmsBubbles(listOf(optimistic), copyBlocked, target.userId)
            } else {
                appendOptimisticOutgoingBubble(optimistic)
            }
            bodyScrollView.post { bodyScrollView.fullScroll(View.FOCUS_DOWN) }
            uiScope.launch {
                delay(550L)
                if (showing && currentItem?.id == target.id) {
                    val refreshed = callbacks?.loadSmsThreadHistory(target).orEmpty()
                    if (refreshed.isNotEmpty()) {
                        renderSmsBubbles(refreshed, copyBlocked, target.userId)
                        bodyScrollView.post { bodyScrollView.fullScroll(View.FOCUS_DOWN) }
                    }
                }
            }
        } else {
            Toast.makeText(context, R.string.hub_sms_failed_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun appendOptimisticOutgoingBubble(bubble: SmsThreadBubble) {
        val accentBlue = ContextCompat.getColor(context, R.color.bb10_accent)
        val timeFmt = DateFormat.getTimeFormat(context.applicationContext)
        val maxBubbleWidth = (resources.displayMetrics.widthPixels * 0.80f).roundToInt()

        val rowWrap = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                val r = 10f * d
                cornerRadii = floatArrayOf(r, r, 2f * d, 2f * d, r, r, r, r)
                setColor(accentBlue)
            }
            setPadding(dp(12f), dp(8f), dp(12f), dp(7f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END,
            )
        }
        val msgTv = TextView(context).apply {
            textSize = 14f
            maxWidth = maxBubbleWidth
            setTextColor(Color.WHITE)
            text = bubble.body
        }
        val timeTv = TextView(context).apply {
            textSize = 10.5f
            setTextColor(0xD8FFFFFF.toInt())
            text = timeFmt.format(Date(bubble.timestampMs))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(3f)
                gravity = Gravity.END
            }
        }
        card.addView(msgTv)
        card.addView(timeTv)
        rowWrap.addView(card)
        smsBubblesContainer.addView(rowWrap)
    }

    private fun bindNativeMailExtras(item: HubItem, record: MailMessageRecord?) {
        if (record == null) {
            cryptoBannerRow.visibility = GONE
            mailAttachmentsScroll.visibility = GONE
            return
        }

        // 1. S/MIME (unverified MIME signature notice) or OpenPGP security status banner
        when (record.securityStatus) {
            MailSecurityStatus.SMIME_SIGNED -> {
                cryptoBannerRow.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 3f * d
                    setColor(0x28382A10)
                    setStroke(1, 0x66D29922)
                }
                cryptoBannerText.setTextColor(0xFFD29922.toInt())
                cryptoBannerText.text = "⚠ " + context.getString(R.string.hub_detail_smime_verified)
                cryptoBannerActionBtn.visibility = GONE
                cryptoBannerRow.visibility = VISIBLE
            }
            MailSecurityStatus.OPENPGP_ARMORED -> {
                cryptoBannerRow.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 3f * d
                    setColor(ContextCompat.getColor(context, R.color.bb10_hub_banner_bg))
                    setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
                }
                cryptoBannerText.setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
                cryptoBannerText.text = "🔐 " + context.getString(R.string.hub_detail_openpgp_armored)
                val decryptIntent = MailCryptoHelper.buildOpenKeychainDecryptIntent(
                    context,
                    record.plainBody.ifBlank { item.fullBody },
                )
                if (decryptIntent != null) {
                    cryptoBannerActionBtn.text = context.getString(R.string.hub_detail_decrypt_openkeychain)
                    cryptoBannerActionBtn.visibility = VISIBLE
                    cryptoBannerActionBtn.setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        runCatching { context.startActivity(decryptIntent) }
                    }
                } else {
                    cryptoBannerActionBtn.visibility = GONE
                }
                cryptoBannerRow.visibility = VISIBLE
            }
            MailSecurityStatus.NONE -> {
                cryptoBannerRow.visibility = GONE
            }
        }

        // 2. Email attachments chips with 1-tap on-demand download & open
        mailAttachmentsRow.removeAllViews()
        if (record.attachments.isEmpty()) {
            mailAttachmentsScroll.visibility = GONE
        } else {
            val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
            for (att in record.attachments) {
                mailAttachmentsRow.addView(buildMailAttachmentChip(record, att, accentColor))
            }
            mailAttachmentsScroll.visibility = VISIBLE
        }
    }

    private fun buildMailAttachmentChip(
        record: MailMessageRecord,
        att: MailAttachmentMeta,
        @ColorInt accentColor: Int,
    ): View {
        val sizeKb = (att.sizeBytes / 1024L).coerceAtLeast(1L)
        val chip = TextView(context).apply {
            text = "📎 ${att.fileName} (${sizeKb}KB)"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(accentColor)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * d
                setColor(ContextCompat.getColor(context, R.color.bb10_hub_section_bg))
                setStroke(1, accentColor)
            }
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8f) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                uiScope.launch {
                    val res = MailHubController.getInstance(context).downloadMailAttachment(
                        accountId = record.accountId,
                        folderPath = record.folderPath,
                        uid = record.uid,
                        partId = att.partId,
                    )
                    res.onSuccess { uri ->
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, att.mimeType.ifBlank { "*/*" })
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                },
                            )
                        }
                    }.onFailure { err ->
                        Toast.makeText(
                            context,
                            err.message ?: "Download failed",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }
        return chip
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
                val uid = currentItem?.userId ?: 0
                callbacks?.onCopyTextForUser(
                    uid,
                    context.getString(R.string.hub_context_copy_otp, value),
                    value,
                )
            }
            DetectedEntityKind.PICKUP_CODE -> {
                widget.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                val uid = currentItem?.userId ?: 0
                callbacks?.onCopyTextForUser(
                    uid,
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

    private fun formatMetadataLine(item: HubItem, mailRecord: MailMessageRecord? = null): String {
        val fullDateTime = DateUtils.formatDateTime(
            context,
            item.timestampMs,
            DateUtils.FORMAT_SHOW_DATE or
                DateUtils.FORMAT_SHOW_YEAR or
                DateUtils.FORMAT_SHOW_TIME or
                DateUtils.FORMAT_SHOW_WEEKDAY,
        )
        val parts = ArrayList<String>(5)
        if (item.appName.isNotBlank()) {
            parts.add(item.appName)
        }
        if (item.folderName.isNotBlank()) {
            parts.add(item.folderName)
        }
        if (item.subText.isNotBlank() && item.subText != item.appName) {
            parts.add(item.subText)
        }
        parts.add(fullDateTime)
        val baseLine = parts.joinToString(" • ")
        if (mailRecord == null) return baseLine
        val extraLines = ArrayList<String>(2)
        if (mailRecord.toList.isNotEmpty()) {
            extraLines.add("To: ${mailRecord.toList.joinToString(", ")}")
        }
        if (mailRecord.ccList.isNotEmpty()) {
            extraLines.add("Cc: ${mailRecord.ccList.joinToString(", ")}")
        }
        return if (extraLines.isEmpty()) {
            baseLine
        } else {
            baseLine + "\n" + extraLines.joinToString("\n")
        }
    }

    private fun bindBottomActions(
        item: HubItem,
        canOpenExternal: Boolean,
        workLockedOrQuiet: Boolean = false,
        copyBlocked: Boolean = false,
    ) {
        if (workLockedOrQuiet) {
            copyTextBtn.visibility = GONE
            replyBtn.visibility = GONE
            replyAllBtn.visibility = GONE
            forwardBtn.visibility = GONE
            fileFolderBtn.visibility = GONE
            if (canOpenExternal) {
                openExternalBtn.visibility = VISIBLE
                openExternalLabelView.text = resolveOpenExternalLabel(item)
                openExternalBtn.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f)
            } else {
                openExternalBtn.visibility = GONE
            }
            return
        }

        val isMail = item.isNativeMail
        val isSms = item.channel == HubChannel.SMS ||
            item.source == HubSource.SMS ||
            item.source == HubSource.MMS

        copyTextBtn.visibility = if (copyBlocked) GONE else VISIBLE
        if (isMail) {
            replyBtn.visibility = VISIBLE
            replyAllBtn.visibility = VISIBLE
            forwardBtn.visibility = if (copyBlocked) GONE else VISIBLE
            fileFolderBtn.visibility = VISIBLE
            openExternalBtn.visibility = GONE

            val visibleBtns = listOf(copyTextBtn, replyBtn, replyAllBtn, forwardBtn, fileFolderBtn)
                .filter { it.visibility == VISIBLE }
            visibleBtns.forEachIndexed { index, btn ->
                btn.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f).apply {
                    marginEnd = if (index < visibleBtns.lastIndex) dp(5f) else 0
                }
            }
            return
        }

        replyAllBtn.visibility = GONE
        fileFolderBtn.visibility = GONE
        // When viewing SMS, direct send bar handles inline replies right above the bottom bar
        val showReply = !isSms && item.canInlineReply
        replyBtn.visibility = if (showReply) VISIBLE else GONE
        forwardBtn.visibility = if (copyBlocked) GONE else VISIBLE

        if (canOpenExternal) {
            openExternalBtn.visibility = VISIBLE
            openExternalLabelView.text = resolveOpenExternalLabel(item)

            copyTextBtn.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(40f),
            ).apply { marginEnd = dp(6f) }
            replyBtn.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(40f),
            ).apply { marginEnd = dp(6f) }
            forwardBtn.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(40f),
            ).apply { marginEnd = dp(6f) }
            openExternalBtn.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f)
        } else {
            openExternalBtn.visibility = GONE
            val visibleBtns = listOf(copyTextBtn, replyBtn, forwardBtn)
                .filter { it.visibility == VISIBLE }
            visibleBtns.forEachIndexed { index, btn ->
                btn.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f).apply {
                    marginEnd = if (index < visibleBtns.lastIndex) dp(8f) else 0
                }
            }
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
