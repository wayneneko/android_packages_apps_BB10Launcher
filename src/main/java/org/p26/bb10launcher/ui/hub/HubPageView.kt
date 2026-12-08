/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.CalendarContract
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCalendarEvent
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubContactXRayResult
import org.p26.bb10launcher.hub.HubFilter
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.hub.HubUiState
import org.p26.bb10launcher.hub.HubWorkProfileGuard
import org.p26.bb10launcher.hub.SmsConversationHeaderInfo
import org.p26.bb10launcher.hub.SmsThreadBubble
import org.p26.bb10launcher.hub.mail.MailHubController
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.ui.hub.mail.HubAttachmentBrowserView
import org.p26.bb10launcher.ui.hub.mail.HubContactXRayView
import org.p26.bb10launcher.ui.hub.mail.HubFolderPickerView
import org.p26.bb10launcher.ui.hub.mail.HubMailAccountSetupView
import org.p26.bb10launcher.ui.hub.mail.HubRichComposeView
import org.p26.bb10launcher.util.IconLoader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Page 0 (left of Active Frames): Full native BlackBerry 10 OS 10.3 Hub surface.
 *
 * Calibrated 1:1 to Passport 10.3 Screenshots 1–5 & Video:
 * - Crisp `#F0F0F0` top header with `4dp` `#0092CC` cyan bottom rule, bold `18sp` filter title,
 *   Calendar Peek chevron (`⌄`/`⌃`), `1dp` divider, and `≡✓` Triage Mode toggle.
 * - Optional collapsible in-Hub Search bar right beneath the `4dp` cyan rule.
 * - Pinned [HubStickyDateHeaderDecoration] (tapping marks prior items read) + auto-collapsing
 *   [HubCalendarPeekView] on downward scroll (`dy > 4`).
 * - Multi-gesture [HubTimelineRecyclerView]:
 *     * Two-finger Pinch-to-Filter (`ScaleGestureDetector`) locking out accidental drawer/pager moves
 *     * Single-gesture Press-and-Hold -> Continuous Slide-to-Peek [HubContextActionStripView]
 *     * Interactive single-finger Swipe Right -> Push-Transition [HubFilterDrawerView] (`0..20%` dim)
 *     * Single-finger Swipe Left -> closes open drawer or hands off seamlessly to `ViewPager2` Home
 * - Signature [HubBottomActionBarView] (`☰` + Red Splat, `Priority`, protruding `#0092CC` `编写`,
 *   `搜索`, `⋮`), dark `#262626` Undo bar (`信息已删除 [↶]`), [HubOverflowDrawerView],
 *   [HubInstantReplyOverlayView], [HubItemDetailView], and P26 physical QWERTY shortcuts.
 */
class HubPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Callbacks {
        fun onFilterChanged(filter: HubFilter)
        fun onItemClicked(item: HubItem)
        fun onOpenTargetAppExplicitly(item: HubItem)
        fun onToggleRead(item: HubItem)
        fun onMarkItemsRead(items: List<HubItem>, read: Boolean)
        fun onToggleFlag(item: HubItem) = Unit
        fun onSetItemsFlagged(items: List<HubItem>, flagged: Boolean) = Unit
        fun onDeleteItem(item: HubItem)
        fun onDeleteItems(items: List<HubItem>)
        fun onDeletePrior(cutoffTimestampMs: Long) = Unit
        fun onUndoDelete()
        fun onMarkAllRead(currentFilterOnly: Boolean)
        fun onMarkPriorRead(cutoffTimestampMs: Long)
        fun onDrawerOpenedSeen()
        fun onSearchQueryChanged(query: String)
        fun onComposeClicked()
        fun onSendInlineReply(item: HubItem, replyText: String): Boolean
        fun onSendSmsDirect(address: String, body: String): Boolean = false
        suspend fun resolveSmsConversationInfo(item: HubItem): SmsConversationHeaderInfo =
            SmsConversationHeaderInfo(
                threadId = item.smsThreadId,
                rawAddress = item.replyAddress.ifBlank { item.senderAddress },
                displayName = item.title,
            )
        suspend fun resolveSmsConversationInfoByAddress(address: String): SmsConversationHeaderInfo =
            SmsConversationHeaderInfo(
                threadId = -1L,
                rawAddress = address,
                displayName = address,
            )
        suspend fun loadSmsThreadHistory(item: HubItem): List<SmsThreadBubble> = emptyList()
        suspend fun loadSmsThreadHistory(
            threadId: Long,
            address: String?,
            fallbackItem: HubItem?,
        ): List<SmsThreadBubble> = if (fallbackItem != null) loadSmsThreadHistory(fallbackItem) else emptyList()
        suspend fun queryContactXRay(queryKeyOrAddress: String, displayName: String): HubContactXRayResult =
            HubContactXRayResult(displayName = displayName)
        fun canLaunchPackageExternally(item: HubItem): Boolean = false
        fun onArchiveOrFileFallback(item: HubItem): Boolean = false
        fun getSenderPriorityRule(item: HubItem): Boolean? = null
        fun onSetSenderPriorityRule(item: HubItem, isPriority: Boolean?) = Unit
        fun onCallNumber(number: String?)
        fun onSendSms(number: String?)
        fun onContactAction(item: HubItem, viewExisting: Boolean)
        fun onMutePackage(packageName: String, appName: String)
        fun onDeleteItemsByPackage(packageName: String, userId: Int, appName: String) = Unit
        fun onCopyText(label: String, text: String) =
            onCopyTextForUser(Process.myUserHandle().identifier, label, text)
        fun onCopyTextForUser(userId: Int, label: String, text: String) = Unit
        fun onDetailSecurityStateChanged(disallowScreenshot: Boolean) = Unit
        fun onCalendarEventClicked(event: HubCalendarEvent)
        fun onCalendarRsvp(eventId: Long, status: Int): Boolean = false
        fun onCalendarLateEmail(event: HubCalendarEvent) = Unit
        fun onEnableNotificationAccess()
        fun onRequestMissingPermissions(permissions: List<String>)
        fun onSyncNow()
        fun onOpenHubSettings()
        fun onRequestPickAttachment() = Unit
        fun getHostActivity(): Activity? = null
        suspend fun onResetAndReloadHub() = Unit
        fun onBackTargetStateChanged() = Unit
    }

    private val d = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private var uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val contentColumn: LinearLayout
    private val statusBarSpacer: View
    private val header: LinearLayout
    private val titleText: TextView
    private val calendarBtn: ImageButton
    private val headerActionDivider: View
    private val triageBtn: ImageButton

    private val searchBar: LinearLayout
    private val searchInput: AppCompatEditText
    private val remoteSearchBtn: TextView

    private val statusBanner: LinearLayout
    private val bannerText: TextView
    private val bannerActionBtn: TextView

    private val calendarPeekView: HubCalendarPeekView
    private val timelineContainer: FrameLayout
    private val recyclerView: HubTimelineRecyclerView
    private val emptyStateView: LinearLayout
    private val emptyTitleView: TextView
    private val emptySubtitleView: TextView

    private val instantReplyOverlay: HubInstantReplyOverlayView
    private val undoBar: LinearLayout
    private val undoBtn: ImageButton
    private val bottomActionBar: HubBottomActionBarView
    private val multiSelectBatchBar: LinearLayout
    private val multiSelectDeleteLabel: TextView
    private val pushDimView: View

    private val filterDrawer: HubFilterDrawerView
    private val overflowDrawer: HubOverflowDrawerView
    private val contextStrip: HubContextActionStripView
    private val itemDetailView: HubItemDetailView
    private val smsConversationView: HubSmsConversationView
    private val contactXRayView: HubContactXRayView
    private val folderPickerView: HubFolderPickerView
    private val attachmentBrowserView: HubAttachmentBrowserView
    private val richComposeView: HubRichComposeView
    private val mailAccountSetupView: HubMailAccountSetupView
    private val preparingResetOverlay: LinearLayout

    private var iconLoader: IconLoader? = null
    private var callbacks: Callbacks? = null
    private var adapter: HubTimelineAdapter? = null
    private var stickyHeaderDecoration: HubStickyDateHeaderDecoration? = null
    private var latestState: HubUiState = HubUiState()

    private var triageMode: Boolean = false
    private var isSearchOpen: Boolean = false
    private var suppressSearchWatcher: Boolean = false
    private var multiSelectMode: Boolean = false
    private val selectedIds = LinkedHashSet<String>()
    private var lastRenderedCalendarExpanded: Boolean = false
    private var lastReportedBackTarget: Boolean = false
    private var cachedPullMaxHeight: Int = 0
    private var currentPushOffsetPx: Float = 0f

    // Top-Right 5x Diagonal Swipe "Reset Hub" gesture state (within 3s rolling window)
    private var resetSwipeCandidateActive: Boolean = false
    private var resetSwipeDownX: Float = 0f
    private var resetSwipeDownY: Float = 0f
    private var resetSwipeDownTimeMs: Long = 0L
    private val resetSwipeTimestamps = ArrayDeque<Long>(6)
    private var isResetHubRunning: Boolean = false

    // Preserves live RemoteInput handle while Instant Reply is open, persisting read state on close
    private var pendingMarkReadOnReplyClose: HubItem? = null
    private val locallyReadOverlayIds = HashSet<String>()

    // BB10 10.3 Post-Detail / Post-External-Launch 3-Second Animated Inline Row Triage State
    private var lastOpenedDetailItemId: String? = null
    private var suppressPostReturnOnSheetSwap: Boolean = false
    private var pendingExternalReturnItemId: String? = null
    private var hasHostPausedSinceExternalOpen: Boolean = false
    private var activeHubDialog: AlertDialog? = null
    private val postReturnTimeoutRunnable = Runnable {
        dismissPostReturnRowActions(animate = true)
    }
    private val clearStaleExternalOpenRunnable = Runnable {
        if (!hasHostPausedSinceExternalOpen) {
            pendingExternalReturnItemId = null
        }
    }

    private var topInsetPx: Int = 0
    private var navBarBottomInsetPx: Int = 0
    private var imeBottomInsetPx: Int = 0

    // BB10 Flow curtain-reveal overlay state (driven by BB10FlowPageTransformer)
    private var revealProgress: Float = 1f
    private var seamLocalX: Float = -1f
    private val shadowWidthPx = 22f * d
    private var cachedShadowSeamX = Float.NaN

    private val dimVeilPaint = Paint().apply {
        color = 0xFF000000.toInt()
        style = Paint.Style.FILL
    }
    private val seamShadowPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    private val hideUndoRunnable = Runnable {
        undoBar.visibility = GONE
    }

    init {
        setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bg))
        clipChildren = false
        clipToPadding = false

        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        addView(contentColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 0. Pure #000000 black status bar band matching Passport 10.3 Screenshot 1 (`y = 0..52px`)
        statusBarSpacer = View(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        contentColumn.addView(
            statusBarSpacer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0),
        )

        // 1. Top Header Bar (R.color.bb10_hub_header_bg + 4dp R.color.bb10_accent cyan rule)
        header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            minimumHeight = dp(48.5f)
            setPadding(dp(11f), 0, 0, 0)
        }

        titleText = TextView(context).apply {
            text = context.getString(R.string.page_hub_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_header_text))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 21.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isFallbackLineSpacing = false
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (multiSelectMode) {
                    exitMultiSelectMode()
                } else if (filterDrawer.isOpen) {
                    filterDrawer.close()
                } else {
                    closeTransientPopupsExcept(keepDrawer = true)
                    filterDrawer.open()
                }
            }
        }

        calendarBtn = ImageButton(context).apply {
            contentDescription = context.getString(R.string.cd_hub_calendar)
            background = createBorderlessRipple()
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(15.75f), dp(12.25f), dp(15.75f), dp(12.25f))
            layoutParams = LinearLayout.LayoutParams(
                dp(55.5f),
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
            setOnClickListener {
                if (latestState.calendarEnabled) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    calendarPeekView.toggle(width)
                    syncCalendarChevronIcon()
                }
            }
        }

        headerActionDivider = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
            layoutParams = LinearLayout.LayoutParams(1, dp(32.5f))
        }

        triageBtn = ImageButton(context).apply {
            contentDescription = context.getString(R.string.hub_menu_select_more)
            background = createBorderlessRipple()
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(20.25f), dp(11.25f), dp(20.25f), dp(11.25f))
            layoutParams = LinearLayout.LayoutParams(
                dp(66.5f),
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (multiSelectMode) {
                    exitMultiSelectMode()
                } else {
                    enterMultiSelectMode(preselectedItem = null)
                }
            }
        }

        header.addView(titleText)
        header.addView(calendarBtn)
        header.addView(headerActionDivider)
        header.addView(triageBtn)
        contentColumn.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48.5f),
            ),
        )

        // Signature 4dp BB10 cerulean bottom rule
        val accentLine = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_accent))
        }
        contentColumn.addView(
            accentLine,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                max(4, dp(4f)),
            ),
        )

        // 2. Collapsible Search Bar right under the 4dp cyan line
        searchBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            visibility = GONE
        }
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44f)
            setPadding(dp(12f), dp(4f), dp(6f), dp(4f))
        }
        val searchGlyphView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(
                    HubCategoryIcons.Glyph.SEARCH,
                    ContextCompat.getColor(context, R.color.bb10_hub_text_secondary),
                ),
            )
            layoutParams = LinearLayout.LayoutParams(dp(18f), dp(18f)).apply {
                marginEnd = dp(8f)
            }
        }
        searchInput = AppCompatEditText(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 2f * d
                setColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
                setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_divider))
            }
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            hint = context.getString(R.string.hub_search_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            includeFontPadding = false
            isFallbackLineSpacing = false
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            applyCeruleanCursor(this)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4f)
            }
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        if (!suppressSearchWatcher) {
                            callbacks?.onSearchQueryChanged(s?.toString().orEmpty())
                        }
                    }
                },
            )
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboardFrom(this)
                    true
                } else {
                    false
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN) {
                    closeSearchBar()
                    true
                } else {
                    false
                }
            }
            setOnFocusChangeListener { _, _ ->
                syncBottomBarState()
            }
        }
        remoteSearchBtn = TextView(context).apply {
            text = context.getString(R.string.hub_search_remote_btn)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
            isFallbackLineSpacing = false
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 3f * d
                setColor(ContextCompat.getColor(context, R.color.bb10_accent))
            }
            setPadding(dp(9f), dp(6f), dp(9f), dp(6f))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(4f)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                triggerRemoteServerSearch()
            }
        }
        val searchCloseBtn = TextView(context).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            includeFontPadding = false
            isFallbackLineSpacing = false
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            gravity = Gravity.CENTER
            contentDescription = context.getString(R.string.action_cancel)
            background = createBorderlessRipple()
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                closeSearchBar()
            }
        }
        searchRow.addView(searchGlyphView)
        searchRow.addView(searchInput)
        searchRow.addView(remoteSearchBtn)
        searchRow.addView(searchCloseBtn)
        searchBar.addView(
            searchRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        val searchBottomRule = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_divider))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        }
        searchBar.addView(searchBottomRule)
        contentColumn.addView(
            searchBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 3. Optional permission / notification-access banner (hidden when healthy)
        statusBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_hub_banner)
            setPadding(dp(12f), dp(8f), dp(10f), dp(8f))
            visibility = GONE
        }
        bannerText = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }
        bannerActionBtn = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_hub_chip_active)
            setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
            isClickable = true
            isFocusable = true
        }
        statusBanner.addView(bannerText)
        statusBanner.addView(bannerActionBtn)
        contentColumn.addView(
            statusBanner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(dp(10f), dp(8f), dp(10f), dp(2f))
            },
        )

        // 4. Signature BB10 pull-down calendar peek panel
        calendarPeekView = HubCalendarPeekView(context).apply {
            onEventClicked = { event -> callbacks?.onCalendarEventClicked(event) }
            onDialInClicked = { dialUri -> callbacks?.onCallNumber(dialUri) }
            onRsvpClicked = { event, status ->
                if (!event.isEnterprise && callbacks?.onCalendarRsvp(event.eventId, status) == true) {
                    Toast.makeText(context, R.string.hub_toast_rsvp_updated, Toast.LENGTH_SHORT).show()
                }
            }
            onLateEmailClicked = { event ->
                val recipients = LinkedHashSet<String>().apply {
                    event.attendeeEmails.forEach { if (it.contains('@')) add(it.trim()) }
                    event.organizerEmail?.takeIf { it.contains('@') }?.let { add(it.trim()) }
                }
                if (MailHubController.getInstance(context).getAccounts().isNotEmpty()) {
                    richComposeView.openNewCompose(
                        defaultTo = recipients.joinToString(", "),
                        defaultSubject = "Running late: ${event.title}",
                        defaultBody = "Hi,\n\nI'm running a few minutes late for \"${event.title}\". Please start without me and I'll join shortly.",
                        preferSms = false,
                    )
                    notifyBackTargetStateChanged()
                } else {
                    callbacks?.onCalendarLateEmail(event)
                }
            }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (isExpanded != lastRenderedCalendarExpanded) {
                    syncCalendarChevronIcon()
                }
            }
        }
        contentColumn.addView(
            calendarPeekView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0),
        )

        // 5. Main Hub timeline RecyclerView + empty state
        timelineContainer = FrameLayout(context)
        recyclerView = HubTimelineRecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            clipToPadding = false
            overScrollMode = OVER_SCROLL_NEVER
            itemAnimator = DefaultItemAnimator().apply {
                supportsChangeAnimations = false
            }
            canOpenLeftDrawer = { !multiSelectMode && !contextStrip.isOpen }
            isMultiSelectActive = { multiSelectMode }
            onExitMultiSelect = { exitMultiSelectMode() }
            isSystemEdgeBackEnabled = { hasActiveBackTarget }
            isLeftDrawerOpen = { filterDrawer.isOpen }
            getDrawerWidthPx = { filterDrawer.drawerPanelWidth().coerceAtLeast(1) }
            onInteractiveDrawerDrag = { fraction ->
                filterDrawer.setInteractiveDragFraction(fraction)
            }
            onInteractiveDrawerRelease = { vx ->
                filterDrawer.settleInteractiveDrag(vx)
            }
            onCancelInteractiveDrawer = {
                filterDrawer.close()
            }
            onCloseOpenLeftDrawer = {
                filterDrawer.close()
            }
            onPinchToUnread = {
                val (targetFilter, toastRes) = resolvePinchTargetFilterAndToast()
                if (latestState.activeFilter != targetFilter) {
                    dismissPostReturnRowActions(animate = false)
                    callbacks?.onFilterChanged(targetFilter)
                    Toast.makeText(context, toastRes, Toast.LENGTH_SHORT).show()
                }
            }
            onPinchToAll = {
                if (latestState.activeFilter != HubFilter.All) {
                    dismissPostReturnRowActions(animate = false)
                    callbacks?.onFilterChanged(HubFilter.All)
                }
            }
            isContextStripOpen = { contextStrip.isOpen }
            onForwardContextGesture = { rawX, rawY, actionMasked ->
                contextStrip.handleContinuousGesture(rawX, rawY, actionMasked)
            }
            findStickyHeaderHit = { localX, localY ->
                if (multiSelectMode || contextStrip.isOpen) {
                    null
                } else {
                    stickyHeaderDecoration?.findTappedStickyCutoff(localX, localY, this)
                }
            }
            onStickyHeaderLongPressed = { cutoffTs, label, rawX, rawY ->
                openDateHeaderContextMenu(
                    cutoffTimestampMs = cutoffTs,
                    label = label,
                    headerStableId = null,
                    rawX = rawX,
                    rawY = rawY,
                )
            }
            canPullCalendar = { latestState.calendarEnabled && !calendarPeekView.isExpanded }
            onPullDownCalendarStart = {
                cachedPullMaxHeight =
                    calendarPeekView.measureTargetHeight(width).coerceAtLeast(dp(72f))
            }
            onPullDownCalendar = { pullPx -> handleCalendarPullMove(pullPx) }
            onPullDownCalendarRelease = { pullPx -> handleCalendarPullRelease(pullPx) }

            addOnScrollListener(
                object : RecyclerView.OnScrollListener() {
                    override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                        if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                            dismissPostReturnRowActions(animate = false)
                        }
                    }

                    override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                        if (abs(dy) > 4 && this@HubPageView.adapter?.activePostReturnItemId != null) {
                            dismissPostReturnRowActions(animate = false)
                        }
                        if (dy > 4 && calendarPeekView.isExpanded) {
                            calendarPeekView.collapse()
                            syncCalendarChevronIcon()
                        }
                    }
                },
            )
        }
        timelineContainer.addView(
            recyclerView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        emptyStateView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32f), dp(32f), dp(32f), dp(72f))
            visibility = GONE
        }
        val emptyIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_hub_large)
            alpha = 0.55f
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f)).apply {
                bottomMargin = dp(12f)
            }
        }
        emptyTitleView = TextView(context).apply {
            text = context.getString(R.string.hub_empty_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isFallbackLineSpacing = false
            gravity = Gravity.CENTER
        }
        emptySubtitleView = TextView(context).apply {
            text = context.getString(R.string.hub_empty_subtitle)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            isFallbackLineSpacing = false
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
        }
        emptyStateView.addView(emptyIcon)
        emptyStateView.addView(emptyTitleView)
        emptyStateView.addView(emptySubtitleView)
        timelineContainer.addView(
            emptyStateView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        contentColumn.addView(
            timelineContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // 6. Top-Docked Instant Reply Overlay (#FAFAFA + 25% modal scrim, Screenshot 5)
        instantReplyOverlay = HubInstantReplyOverlayView(context).apply {
            callbacks = object : HubInstantReplyOverlayView.Callbacks {
                override fun onOpenedMarkRead(item: HubItem) {
                    handleInstantReplyOpenedMarkRead(item)
                }

                override fun onSendReply(item: HubItem, text: String): Boolean {
                    val sent = this@HubPageView.callbacks?.onSendInlineReply(item, text) ?: false
                    if (sent) {
                        pendingMarkReadOnReplyClose = null
                        locallyReadOverlayIds.remove(item.id)
                    }
                    return sent
                }

                override fun onClosed() {
                    val deferred = pendingMarkReadOnReplyClose
                    pendingMarkReadOnReplyClose = null
                    locallyReadOverlayIds.clear()
                    if (deferred != null) {
                        this@HubPageView.callbacks?.onMarkItemsRead(listOf(deferred), true)
                    } else {
                        rebindAdapterItems()
                    }
                    syncBottomBarState()
                    notifyBackTargetStateChanged()
                }
            }
        }
        addView(
            instantReplyOverlay,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        // 7. Dark Floating Undo Bar (#262626: "信息已删除" on left + UNDO_ARROW on right, Video 00:29)
        undoBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 2f * d
                setColor(COLOR_UNDO_BAR_BG)
                setStroke(1, COLOR_UNDO_BAR_BORDER)
            }
            minimumHeight = dp(42f)
            setPadding(dp(14f), dp(4f), dp(4f), dp(4f))
            isClickable = true
            isFocusable = true
            visibility = GONE
        }
        val undoText = TextView(context).apply {
            text = context.getString(R.string.hub_deleted_toast)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }
        val undoDivider = View(context).apply {
            setBackgroundColor(COLOR_UNDO_BAR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(1, dp(22f)).apply {
                marginEnd = dp(2f)
            }
        }
        undoBtn = ImageButton(context).apply {
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.UNDO_ARROW, Color.WHITE),
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createLightBorderlessRipple()
            contentDescription = context.getString(R.string.hub_action_undo)
            val pad = dp(9f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(42f), dp(38f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                hideUndoBar()
                callbacks?.onUndoDelete()
            }
        }
        undoBar.addView(undoText)
        undoBar.addView(undoDivider)
        undoBar.addView(undoBtn)
        addView(
            undoBar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                marginStart = dp(12f)
                marginEnd = dp(12f)
            },
        )

        // 8. Signature BB10 5-Slot Bottom Action Bar
        bottomActionBar = HubBottomActionBarView(context).apply {
            listener = object : HubBottomActionBarView.Listener {
                override fun onDrawerClicked() {
                    dismissPostReturnRowActions(animate = false)
                    if (instantReplyOverlay.isShowing) instantReplyOverlay.close()
                    if (overflowDrawer.isOpen) overflowDrawer.close()
                    if (contextStrip.isOpen) contextStrip.close()
                    if (filterDrawer.isOpen) filterDrawer.close() else filterDrawer.open()
                }

                override fun onPriorityClicked() {
                    dismissPostReturnRowActions(animate = false)
                    val nextFilter = if (latestState.activeFilter == HubFilter.Priority) {
                        HubFilter.All
                    } else {
                        HubFilter.Priority
                    }
                    callbacks?.onFilterChanged(nextFilter)
                }

                override fun onComposeClicked() {
                    dismissPostReturnRowActions(animate = false)
                    callbacks?.onComposeClicked()
                }

                override fun onSearchClicked() {
                    dismissPostReturnRowActions(animate = false)
                    if (isSearchOpen) closeSearchBar() else openSearchBar()
                }

                override fun onOverflowClicked() {
                    dismissPostReturnRowActions(animate = false)
                    if (instantReplyOverlay.isShowing) instantReplyOverlay.close()
                    if (filterDrawer.isOpen) filterDrawer.close()
                    if (contextStrip.isOpen) contextStrip.close()
                    if (overflowDrawer.isOpen) overflowDrawer.close() else overflowDrawer.open()
                }

                override fun onMultiSelectMarkRead() {
                    val selectedItems = latestState.items.filter { it.id in selectedIds }
                    exitMultiSelectMode()
                    if (selectedItems.isNotEmpty()) {
                        callbacks?.onMarkItemsRead(selectedItems, true)
                    }
                }

                override fun onMultiSelectDelete() {
                    val selectedItems = latestState.items.filter { it.id in selectedIds }
                    exitMultiSelectMode()
                    if (selectedItems.isNotEmpty()) {
                        callbacks?.onDeleteItems(selectedItems)
                        showUndoDeleteBar()
                    }
                }

                override fun onMultiSelectCancel() {
                    exitMultiSelectMode()
                }
            }
        }
        addView(
            bottomActionBar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )

        // 8b. Full 4-Action BB10 Multi-Select Batch Strip (Mark Read, Mark Unread, Flag, Delete)
        val batchPair = buildMultiSelectBatchBar()
        multiSelectBatchBar = batchPair.first
        multiSelectDeleteLabel = batchPair.second
        addView(
            multiSelectBatchBar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )

        // 9. 0..20% Black Dim Overlay pushed synchronously alongside contentColumn & bottomActionBar
        pushDimView = View(context).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
            visibility = GONE
            isClickable = false
            isFocusable = false
        }
        addView(
            pushDimView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        // 10. Left Push-Transition Account & Category Drawer (Screenshot 2)
        filterDrawer = HubFilterDrawerView(context).apply {
            onFilterSelected = { filter ->
                dismissPostReturnRowActions(animate = false)
                exitMultiSelectMode()
                callbacks?.onFilterChanged(filter)
            }
            onAppPackageLongPressed = { packageName, userId, appName ->
                showCleanAppPackageRecordsDialog(packageName, userId, appName)
            }
            onOpenAttachmentsClicked = { openAttachmentBrowser() }
            onOpenMailAccountsClicked = { openMailAccountSetup() }
            onOpenSettingsClicked = { callbacks?.onOpenHubSettings() }
            onDrawerOpenedSeen = { callbacks?.onDrawerOpenedSeen() }
            onDrawerProgressChanged = { openFraction, pushOffsetPx ->
                applyDrawerPushProgress(openFraction, pushOffsetPx)
            }
        }
        addView(filterDrawer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 11. Right Non-Pushing Overflow Shortcut Menu Drawer (Screenshot 3)
        overflowDrawer = HubOverflowDrawerView(context).apply {
            onActionSelected = { action -> handleOverflowAction(action) }
            onOpenStateChanged = { notifyBackTargetStateChanged() }
        }
        addView(overflowDrawer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 12. Right-Edge Dual-Mode BB10 Context Menu (PEEK_STRIP -> SCRUB_ITEM / EXPANDED_FULL_MENU)
        contextStrip = HubContextActionStripView(context).apply {
            priorityRuleLookup = { item -> callbacks?.getSenderPriorityRule(item) }
            onDismissed = {
                adapter?.setHighlightedItemId(null)
                notifyBackTargetStateChanged()
            }
            onActionTriggered = { item, action ->
                handleContextStripAction(item, action)
            }
            onDateHeaderActionTriggered = { cutoffTs, action ->
                handleDateHeaderContextAction(cutoffTs, action)
            }
        }
        addView(contextStrip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 13. Full-Screen Slide-In BB10 Notification & Email Single-Message Reader (zero-EditText)
        itemDetailView = HubItemDetailView(context).apply {
            callbacks = object : HubItemDetailView.Callbacks {
                override fun onOpenTargetApp(item: HubItem) {
                    this@HubPageView.callbacks?.onOpenTargetAppExplicitly(item)
                }

                override fun onReply(item: HubItem) {
                    openReplyForItem(item, replyAll = false, closeDetailIfInstantOverlay = true)
                }

                override fun onReplyAll(item: HubItem) {
                    openReplyForItem(item, replyAll = true, closeDetailIfInstantOverlay = true)
                }

                override fun onForward(item: HubItem) {
                    openForwardForItem(item)
                }

                override fun onFileToFolder(item: HubItem) {
                    openFileActionForItem(item)
                }

                override fun onToggleFlag(item: HubItem) {
                    this@HubPageView.callbacks?.onToggleFlag(item)
                }

                override fun onOpenContactXRay(item: HubItem) {
                    openContactXRayForItem(item)
                }

                override fun onCopyTextForUser(userId: Int, label: String, text: String) {
                    this@HubPageView.callbacks?.onCopyTextForUser(userId, label, text)
                }

                override fun onDetailSecurityStateChanged(disallowScreenshot: Boolean) {
                    this@HubPageView.callbacks?.onDetailSecurityStateChanged(disallowScreenshot)
                }

                override fun onDelete(item: HubItem) {
                    if (lastOpenedDetailItemId == item.id) {
                        lastOpenedDetailItemId = null
                    }
                    this@HubPageView.callbacks?.onDeleteItem(item)
                    showUndoDeleteBar()
                }

                override fun onClosed() {
                    handleDetailOrSmsSheetClosed()
                }
            }
        }
        addView(itemDetailView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 13b. Built-In BB10 SMS / MMS Conversation Client Page
        smsConversationView = HubSmsConversationView(context).apply {
            callbacks = object : HubSmsConversationView.Callbacks {
                override suspend fun resolveSmsConversationInfo(item: HubItem): SmsConversationHeaderInfo {
                    return this@HubPageView.callbacks?.resolveSmsConversationInfo(item)
                        ?: SmsConversationHeaderInfo(
                            threadId = item.smsThreadId,
                            rawAddress = item.replyAddress.ifBlank { item.senderAddress },
                            displayName = item.title,
                        )
                }

                override suspend fun resolveSmsConversationInfoByAddress(address: String): SmsConversationHeaderInfo {
                    return this@HubPageView.callbacks?.resolveSmsConversationInfoByAddress(address)
                        ?: SmsConversationHeaderInfo(
                            threadId = -1L,
                            rawAddress = address,
                            displayName = address,
                        )
                }

                override suspend fun loadSmsThreadHistory(
                    threadId: Long,
                    address: String?,
                    fallbackItem: HubItem?,
                ): List<SmsThreadBubble> {
                    return this@HubPageView.callbacks
                        ?.loadSmsThreadHistory(threadId, address, fallbackItem)
                        .orEmpty()
                }

                override fun onSendSmsDirect(address: String, body: String): Boolean {
                    return this@HubPageView.callbacks?.onSendSmsDirect(address, body) ?: false
                }

                override fun onSendInlineReply(item: HubItem, replyText: String): Boolean {
                    return this@HubPageView.callbacks?.onSendInlineReply(item, replyText) ?: false
                }

                override fun onCallNumber(number: String?) {
                    this@HubPageView.callbacks?.onCallNumber(number)
                }

                override fun onOpenContactXRay(item: HubItem) {
                    openContactXRayForItem(item)
                }

                override fun onToggleFlag(item: HubItem) {
                    this@HubPageView.callbacks?.onToggleFlag(item)
                }

                override fun onDelete(item: HubItem) {
                    if (lastOpenedDetailItemId == item.id) {
                        lastOpenedDetailItemId = null
                    }
                    this@HubPageView.callbacks?.onDeleteItem(item)
                    showUndoDeleteBar()
                }

                override fun onCopyTextForUser(userId: Int, label: String, text: String) {
                    this@HubPageView.callbacks?.onCopyTextForUser(userId, label, text)
                }

                override fun onDetailSecurityStateChanged(disallowScreenshot: Boolean) {
                    this@HubPageView.callbacks?.onDetailSecurityStateChanged(disallowScreenshot)
                }

                override fun onClosed() {
                    handleDetailOrSmsSheetClosed()
                }
            }
        }
        addView(smsConversationView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 14. Phase 2 Contact X-Ray Overlay (透视往来)
        contactXRayView = HubContactXRayView(context).apply {
            onClosed = {
                syncBottomBarState()
                notifyBackTargetStateChanged()
            }
            onCallNumber = { phone -> callbacks?.onCallNumber(phone) }
            onComposeSms = { phone ->
                close()
                openDirectSmsConversation(rawAddress = phone, displayName = null, focusInputOnOpen = true)
            }
            onComposeEmail = { email ->
                if (MailHubController.getInstance(context).getAccounts().isNotEmpty()) {
                    openRichComposeNew(defaultTo = email, preferSms = false)
                } else {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(email)}")).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            },
                        )
                    }
                }
            }
            onHubItemClicked = { item ->
                close()
                callbacks?.onItemClicked(item)
            }
            onCalendarEventClicked = { ev ->
                close()
                callbacks?.onCalendarEventClicked(ev)
            }
        }
        addView(contactXRayView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 15. Phase 2 Smart Folder Filing Overlay (I)
        folderPickerView = HubFolderPickerView(context).apply {
            onClosed = {
                syncBottomBarState()
                notifyBackTargetStateChanged()
            }
            onFolderFiled = { _, _ ->
                if (itemDetailView.isShowing) {
                    itemDetailView.close()
                }
            }
        }
        addView(folderPickerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 16. Phase 2 Global Attachment Browser Overlay (A)
        attachmentBrowserView = HubAttachmentBrowserView(context).apply {
            onClosed = {
                syncBottomBarState()
                notifyBackTargetStateChanged()
            }
        }
        addView(attachmentBrowserView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 17. Phase 2 Unified Rich Compose Overlay (Account Color-Coded Email + Direct SMS)
        richComposeView = HubRichComposeView(context).apply {
            onClosed = {
                syncBottomBarState()
                notifyBackTargetStateChanged()
            }
            onSendSms = { address, body ->
                callbacks?.onSendSmsDirect(address, body) ?: false
            }
            onRequestPickAttachment = {
                callbacks?.onRequestPickAttachment()
            }
            onRequestAddMailAccount = {
                openMailAccountSetup()
            }
            onMessageSent = {
                callbacks?.onSyncNow()
            }
        }
        addView(richComposeView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 18. Phase 2 Native Email Account Setup & Crypto Manager Overlay
        mailAccountSetupView = HubMailAccountSetupView(context).apply {
            hostActivityProvider = { callbacks?.getHostActivity() }
            onClosed = {
                filterDrawer.refreshDynamicEntries()
                syncBottomBarState()
                notifyBackTargetStateChanged()
            }
            onAccountsChanged = {
                filterDrawer.refreshDynamicEntries()
                callbacks?.onSyncNow()
            }
        }
        addView(mailAccountSetupView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 19. 5x Top-Right Diagonal Swipe "Preparing BlackBerry Hub..." Reset Overlay
        preparingResetOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xEB111317.toInt())
            elevation = 24f * d
            isClickable = true
            isFocusable = true
            visibility = GONE
            val spinner = ProgressBar(context).apply {
                indeterminateTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(context, R.color.bb10_accent),
                )
            }
            val label = TextView(context).apply {
                text = context.getString(R.string.hub_reset_overlay_preparing)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(24f), dp(16f), dp(24f), 0)
            }
            addView(spinner, LinearLayout.LayoutParams(dp(42f), dp(42f)))
            addView(label)
        }
        addView(preparingResetOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        syncCalendarChevronIcon()
        syncTriageIcon()
        syncBottomBarState()
    }

    fun configure(loader: IconLoader, cb: Callbacks) {
        iconLoader = loader
        callbacks = cb
        if (adapter == null) {
            val timelineAdapter = HubTimelineAdapter(
                context = context,
                iconLoader = loader,
                listener = object : HubTimelineAdapter.RowListener {
                    override fun onItemClicked(item: HubItem) {
                        dismissPostReturnRowActions(animate = false)
                        if (multiSelectMode) {
                            toggleItemMultiSelected(item.id)
                        } else {
                            callbacks?.onItemClicked(item)
                        }
                    }

                    override fun onItemLongPressStarted(item: HubItem, rawY: Float) {
                        onItemLongPressStarted(item, recyclerView.lastTouchRawX, rawY)
                    }

                    override fun onItemLongPressStarted(item: HubItem, rawX: Float, rawY: Float) {
                        dismissPostReturnRowActions(animate = false)
                        if (multiSelectMode) {
                            toggleItemMultiSelected(item.id)
                            return
                        }
                        if (!recyclerView.isTouchCurrentlyDown || contextStrip.isOpen) {
                            return
                        }
                        val stickyHit = recyclerView.activeStickyHeaderCandidate
                        if (stickyHit != null) {
                            openDateHeaderContextMenu(
                                cutoffTimestampMs = stickyHit.first,
                                label = stickyHit.second,
                                headerStableId = null,
                                rawX = rawX,
                                rawY = rawY,
                            )
                            return
                        }
                        closeTransientPopupsExcept(keepDrawer = false)
                        adapter?.setHighlightedItemId(item.id)
                        val effectiveRawX = if (rawX > 0f) rawX else recyclerView.lastTouchRawX
                        val effectiveRawY = if (rawY > 0f) rawY else recyclerView.lastTouchRawY
                        contextStrip.showForItem(item, effectiveRawX, effectiveRawY)
                        contextStrip.requestFocus()
                        recyclerView.engagePressHoldContextMode()
                        notifyBackTargetStateChanged()
                    }

                    override fun onInlineReplyOrOtpClicked(item: HubItem) {
                        dismissPostReturnRowActions(animate = false)
                        val otp = item.otpCode?.takeIf { it.isNotEmpty() }
                        if (otp != null) {
                            if (HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId) ||
                                HubWorkProfileGuard.isCrossProfileCopyBlocked(context, item.userId)
                            ) {
                                Toast.makeText(
                                    context,
                                    R.string.hub_work_copy_blocked_toast,
                                    Toast.LENGTH_SHORT,
                                ).show()
                                return
                            }
                            val copyRes = if (item.isPickupCode) {
                                R.string.hub_context_copy_pickup
                            } else {
                                R.string.hub_context_copy_otp
                            }
                            callbacks?.onCopyTextForUser(
                                item.userId,
                                context.getString(copyRes, otp),
                                otp,
                            )
                        } else {
                            openReplyForItem(item, replyAll = false, closeDetailIfInstantOverlay = false)
                        }
                    }

                    override fun onInlineDeleteClicked(item: HubItem) {
                        dismissPostReturnRowActions(animate = false)
                        callbacks?.onDeleteItem(item)
                        showUndoDeleteBar()
                    }

                    override fun onLeftIconReadToggleClicked(item: HubItem) {
                        callbacks?.onToggleRead(item)
                    }

                    override fun onInlineToggleFlagClicked(item: HubItem) {
                        dismissPostReturnRowActions(animate = false)
                        callbacks?.onToggleFlag(item)
                    }

                    override fun onInlineFileFolderClicked(item: HubItem) {
                        dismissPostReturnRowActions(animate = false)
                        openFileActionForItem(item)
                    }

                    override fun onInlineCalendarRsvpClicked(item: HubItem) {
                        dismissPostReturnRowActions(animate = false)
                        showInlineCalendarRsvpPopup(item)
                    }

                    override fun onDateHeaderLongPressed(
                        headerStableId: String,
                        cutoffTimestampMs: Long,
                        label: String,
                        rawX: Float,
                        rawY: Float,
                    ) {
                        val stickyHit = recyclerView.activeStickyHeaderCandidate
                        if (stickyHit != null) {
                            openDateHeaderContextMenu(
                                cutoffTimestampMs = stickyHit.first,
                                label = stickyHit.second,
                                headerStableId = null,
                                rawX = rawX,
                                rawY = rawY,
                            )
                        } else {
                            openDateHeaderContextMenu(
                                cutoffTimestampMs = cutoffTimestampMs,
                                label = label,
                                headerStableId = headerStableId,
                                rawX = rawX,
                                rawY = rawY,
                            )
                        }
                    }
                },
            )
            adapter = timelineAdapter
            val stickyDeco = HubStickyDateHeaderDecoration(context, timelineAdapter)
            stickyHeaderDecoration = stickyDeco
            recyclerView.adapter = timelineAdapter
            recyclerView.addItemDecoration(stickyDeco)
        }
        bindState(latestState)
    }

    fun onHubPageVisible() {
        ensureUiScope()
        adapter?.refreshRelativeTimestamps()
        callbacks?.onDrawerOpenedSeen()
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    fun onHostPaused() {
        mainHandler.removeCallbacks(clearStaleExternalOpenRunnable)
        if (pendingExternalReturnItemId != null) {
            hasHostPausedSinceExternalOpen = true
        }
    }

    fun onHostResumedOnHub() {
        mainHandler.removeCallbacks(clearStaleExternalOpenRunnable)
        syncBottomBarState()
        val extId = pendingExternalReturnItemId
        if (extId != null && hasHostPausedSinceExternalOpen) {
            pendingExternalReturnItemId = null
            hasHostPausedSinceExternalOpen = false
            if (!multiSelectMode && !hasOpenOverlayOrDrawer && isAttachedToWindow) {
                activatePostReturnRowActions(extId)
            }
        }
    }

    fun recordExternalItemOpened(itemId: String) {
        if (itemId.isEmpty()) return
        mainHandler.removeCallbacks(clearStaleExternalOpenRunnable)
        dismissPostReturnRowActions(animate = false)
        pendingExternalReturnItemId = itemId
        hasHostPausedSinceExternalOpen = false
        mainHandler.postDelayed(clearStaleExternalOpenRunnable, EXTERNAL_OPEN_PAUSE_TIMEOUT_MS)
    }

    fun onSmsProviderChanged() {
        if (smsConversationView.isShowing) {
            smsConversationView.onSmsProviderChanged()
        }
    }

    fun refreshIcons() {
        adapter?.refreshIcons()
        iconLoader?.let { filterDrawer.bind(latestState, it) }
    }

    fun onHubPageHidden() {
        callbacks?.onDrawerOpenedSeen()
        mainHandler.removeCallbacks(clearStaleExternalOpenRunnable)
        dismissActiveHubDialog()
        lastOpenedDetailItemId = null
        pendingExternalReturnItemId = null
        hasHostPausedSinceExternalOpen = false
        dismissPostReturnRowActions(animate = false)
        if (mailAccountSetupView.isShowing) mailAccountSetupView.close()
        if (richComposeView.isShowing) richComposeView.close()
        if (attachmentBrowserView.isShowing) attachmentBrowserView.close()
        if (folderPickerView.isShowing) folderPickerView.close()
        if (contactXRayView.isShowing) contactXRayView.close()
        if (instantReplyOverlay.isShowing) instantReplyOverlay.close()
        if (smsConversationView.isShowing) smsConversationView.close()
        if (itemDetailView.isShowing) itemDetailView.close()
        if (contextStrip.isOpen) contextStrip.close()
        if (overflowDrawer.isOpen) overflowDrawer.close()
        if (filterDrawer.isOpen) filterDrawer.close()
        if (isSearchOpen) closeSearchBar()
        if (multiSelectMode) exitMultiSelectMode()
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    fun onIdleResetIfNeeded() {
        onHubPageHidden()
        scrollToTop()
    }

    fun bindState(state: HubUiState) {
        latestState = state

        if (multiSelectMode) {
            val validIds = state.items.asSequence().map { it.id }.toHashSet()
            selectedIds.retainAll(validIds)
        }

        syncHeaderTitle()

        val calVis = if (state.calendarEnabled) VISIBLE else GONE
        calendarBtn.visibility = calVis
        headerActionDivider.visibility = calVis
        syncCalendarChevronIcon()

        when {
            !state.listenerGranted -> {
                statusBanner.visibility = VISIBLE
                bannerText.text = context.getString(R.string.hub_banner_listener_missing)
                bannerActionBtn.text = context.getString(R.string.hub_banner_action_enable)
                bannerActionBtn.setOnClickListener { callbacks?.onEnableNotificationAccess() }
            }
            state.missingPermissions.isNotEmpty() -> {
                statusBanner.visibility = VISIBLE
                bannerText.text = context.getString(R.string.hub_banner_permissions_missing)
                bannerActionBtn.text = context.getString(R.string.hub_banner_action_grant)
                bannerActionBtn.setOnClickListener {
                    callbacks?.onRequestMissingPermissions(state.missingPermissions)
                }
            }
            else -> {
                statusBanner.visibility = GONE
            }
        }

        if (state.searchQuery.isNotEmpty() && !isSearchOpen) {
            isSearchOpen = true
            searchBar.visibility = VISIBLE
            if (searchInput.text?.toString() != state.searchQuery) {
                suppressSearchWatcher = true
                searchInput.setText(state.searchQuery)
                searchInput.setSelection(state.searchQuery.length)
                suppressSearchWatcher = false
            }
        }

        calendarPeekView.submitEvents(state.upcomingEvents)
        if (!state.calendarEnabled && calendarPeekView.isExpanded) {
            calendarPeekView.collapse()
            syncCalendarChevronIcon()
        }

        rebindAdapterItems()

        if (itemDetailView.isShowing) {
            val activeDetail = itemDetailView.activeDetailItem
            if (activeDetail != null) {
                state.items.firstOrNull { it.id == activeDetail.id }?.let { fresh ->
                    itemDetailView.updateActiveItemInPlace(fresh)
                }
            }
        }
        if (smsConversationView.isShowing) {
            val activeSms = smsConversationView.activeConversationItem
            if (activeSms != null) {
                state.items.firstOrNull { it.id == activeSms.id }?.let { fresh ->
                    smsConversationView.updateActiveItemInPlace(fresh)
                }
            }
        }

        if (state.items.isEmpty()) {
            emptyStateView.visibility = VISIBLE
            emptyTitleView.text = context.getString(R.string.hub_empty_title)
            emptySubtitleView.text = if (state.activeFilter == HubFilter.All && state.searchQuery.isEmpty()) {
                context.getString(R.string.hub_empty_subtitle)
            } else {
                context.getString(R.string.hub_empty_filtered)
            }
        } else {
            emptyStateView.visibility = GONE
        }

        bottomActionBar.bindState(
            hasUnseenSplat = state.hasAnyUnseen,
            priorityActive = state.activeFilter == HubFilter.Priority,
        )
        syncBottomBarState()

        iconLoader?.let { filterDrawer.bind(state, it) }
        notifyBackTargetStateChanged()
    }

    fun openItemDetail(item: HubItem, canOpenExternal: Boolean) {
        val loader = iconLoader ?: return
        mainHandler.removeCallbacks(clearStaleExternalOpenRunnable)
        dismissPostReturnRowActions(animate = false)
        pendingExternalReturnItemId = null
        hasHostPausedSinceExternalOpen = false
        closeTransientPopupsExcept(keepDrawer = false)
        lastOpenedDetailItemId = item.id

        if (isSmsConversationItem(item)) {
            if (itemDetailView.isShowing) {
                suppressPostReturnOnSheetSwap = true
                itemDetailView.close()
                suppressPostReturnOnSheetSwap = false
            }
            smsConversationView.showConversation(item)
        } else {
            if (smsConversationView.isShowing) {
                suppressPostReturnOnSheetSwap = true
                smsConversationView.close()
                suppressPostReturnOnSheetSwap = false
            }
            itemDetailView.showItem(item, canOpenExternal, loader)
        }
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    fun openDirectSmsConversation(
        rawAddress: String,
        displayName: String? = null,
        focusInputOnOpen: Boolean = true,
    ) {
        val cleanAddr = rawAddress.trim()
        if (cleanAddr.isEmpty()) return
        dismissPostReturnRowActions(animate = false)
        closeTransientPopupsExcept(keepDrawer = false)
        if (itemDetailView.isShowing) {
            suppressPostReturnOnSheetSwap = true
            itemDetailView.close()
            suppressPostReturnOnSheetSwap = false
        }
        smsConversationView.openDirectCompose(
            rawAddress = cleanAddr,
            displayName = displayName,
            focusInputOnOpen = focusInputOnOpen,
        )
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    private fun isSmsConversationItem(item: HubItem): Boolean {
        if (item.userId != Process.myUserHandle().identifier) return false
        return item.category == HubCategory.SMS ||
            item.source == HubSource.SMS ||
            item.source == HubSource.MMS
    }

    private fun handleDetailOrSmsSheetClosed() {
        syncBottomBarState()
        notifyBackTargetStateChanged()
        if (suppressPostReturnOnSheetSwap) return
        if (itemDetailView.isShowing || smsConversationView.isShowing) return
        val returnedId = lastOpenedDetailItemId
        lastOpenedDetailItemId = null
        if (returnedId != null && !multiSelectMode && isAttachedToWindow && !hasOpenOverlayOrDrawer) {
            activatePostReturnRowActions(returnedId)
        }
    }

    private fun activatePostReturnRowActions(itemId: String) {
        mainHandler.removeCallbacks(postReturnTimeoutRunnable)
        if (adapter?.activatePostReturnActions(itemId) == true) {
            mainHandler.postDelayed(
                postReturnTimeoutRunnable,
                POST_RETURN_ACTIONS_HOLD_MS + HubTimelineAdapter.POST_RETURN_ANIM_DURATION_MS,
            )
        }
    }

    private fun dismissPostReturnRowActions(animate: Boolean) {
        mainHandler.removeCallbacks(postReturnTimeoutRunnable)
        adapter?.clearPostReturnActions(animate = animate)
    }

    fun openInstantReply(item: HubItem) {
        val loader = iconLoader ?: return
        hideUndoBar()
        if (filterDrawer.isOpen) filterDrawer.close()
        if (overflowDrawer.isOpen) overflowDrawer.close()
        if (contextStrip.isOpen) contextStrip.close()
        instantReplyOverlay.openForItem(item, loader)
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    fun openInlineReply(item: HubItem) {
        openInstantReply(item)
    }

    fun closeInlineReply() {
        if (instantReplyOverlay.isShowing) {
            instantReplyOverlay.close()
        }
    }

    fun closeFilterDrawer() {
        filterDrawer.close()
    }

    fun showUndoDeleteBar() {
        mainHandler.removeCallbacks(hideUndoRunnable)
        updateUndoBarBottomMargin()
        undoBar.visibility = VISIBLE
        mainHandler.postDelayed(hideUndoRunnable, UNDO_BAR_DURATION_MS)
    }

    private fun hideUndoBar() {
        mainHandler.removeCallbacks(hideUndoRunnable)
        undoBar.visibility = GONE
    }

    fun openMailAccountSetup(editAccountId: Long? = null) {
        closeTransientPopupsExcept(keepDrawer = false)
        mailAccountSetupView.open(editAccountId)
        notifyBackTargetStateChanged()
    }

    fun openRichComposeNew(
        defaultTo: String? = null,
        defaultSubject: String? = null,
        defaultBody: String? = null,
        preferSms: Boolean = false,
    ) {
        closeTransientPopupsExcept(keepDrawer = false)
        val activeMailAccId = (latestState.activeFilter as? HubFilter.MailAccount)?.accountId
        richComposeView.openNewCompose(
            defaultTo = defaultTo,
            defaultSubject = defaultSubject,
            defaultBody = defaultBody,
            preferSms = preferSms || latestState.activeFilter == HubFilter.Sms,
            preferredAccountId = activeMailAccId,
        )
        notifyBackTargetStateChanged()
    }

    fun openAttachmentBrowser() {
        closeTransientPopupsExcept(keepDrawer = false)
        attachmentBrowserView.open()
        notifyBackTargetStateChanged()
    }

    fun onAttachmentUriPicked(uri: Uri) {
        if (richComposeView.isShowing) {
            richComposeView.addAttachmentFromUri(uri)
        }
    }

    val isFilterDrawerOpen: Boolean
        get() = filterDrawer.isOpen

    val isContextStripOpen: Boolean
        get() = contextStrip.isOpen

    val hasOpenOverlayOrDrawer: Boolean
        get() = mailAccountSetupView.isShowing ||
            richComposeView.isShowing ||
            attachmentBrowserView.isShowing ||
            folderPickerView.isShowing ||
            contactXRayView.isShowing ||
            instantReplyOverlay.isShowing ||
            smsConversationView.isShowing ||
            itemDetailView.isShowing ||
            contextStrip.isOpen ||
            overflowDrawer.isOpen ||
            filterDrawer.isOpen ||
            filterDrawer.currentOpenFraction > 0.001f ||
            isSearchOpen ||
            multiSelectMode

    val hasActiveBackTarget: Boolean
        get() = mailAccountSetupView.isShowing ||
            richComposeView.isShowing ||
            attachmentBrowserView.isShowing ||
            folderPickerView.isShowing ||
            contactXRayView.isShowing ||
            instantReplyOverlay.isShowing ||
            smsConversationView.isShowing ||
            itemDetailView.isShowing ||
            contextStrip.isOpen ||
            overflowDrawer.isOpen ||
            filterDrawer.isOpen ||
            multiSelectMode ||
            isSearchOpen ||
            calendarPeekView.isExpanded ||
            latestState.activeFilter != HubFilter.All

    private fun notifyBackTargetStateChanged() {
        val active = hasActiveBackTarget
        if (active != lastReportedBackTarget) {
            lastReportedBackTarget = active
            callbacks?.onBackTargetStateChanged()
        }
    }

    fun handleBackPress(): Boolean {
        return closeTopMostLayer(includeCalendarPeek = true)
    }

    fun onPredictiveBackStarted(@Suppress("UNUSED_PARAMETER") swipeEdge: Int) {
        if (smsConversationView.isShowing) {
            smsConversationView.onPredictiveBackStarted()
        }
    }

    fun onPredictiveBackProgressed(
        progress: Float,
        @Suppress("UNUSED_PARAMETER") swipeEdge: Int,
    ) {
        when {
            mailAccountSetupView.isShowing -> mailAccountSetupView.onPredictiveBackProgressed(progress)
            richComposeView.isShowing -> richComposeView.onPredictiveBackProgressed(progress)
            attachmentBrowserView.isShowing -> attachmentBrowserView.onPredictiveBackProgressed(progress)
            folderPickerView.isShowing -> folderPickerView.onPredictiveBackProgressed(progress)
            contactXRayView.isShowing -> contactXRayView.onPredictiveBackProgressed(progress)
            instantReplyOverlay.isShowing -> instantReplyOverlay.onPredictiveBackProgressed(progress)
            smsConversationView.isShowing -> smsConversationView.onPredictiveBackProgressed(progress)
            itemDetailView.isShowing -> itemDetailView.onPredictiveBackProgressed(progress)
            contextStrip.isOpen -> contextStrip.onPredictiveBackProgressed(progress)
            overflowDrawer.isOpen -> overflowDrawer.onPredictiveBackProgressed(progress)
            filterDrawer.isOpen -> {
                val targetFraction = (1f - progress.coerceIn(0f, 1f) * 0.45f).coerceIn(0f, 1f)
                filterDrawer.setInteractiveDragFraction(targetFraction)
            }
        }
    }

    fun onPredictiveBackCancelled() {
        when {
            mailAccountSetupView.isShowing -> mailAccountSetupView.onPredictiveBackCancelled()
            richComposeView.isShowing -> richComposeView.onPredictiveBackCancelled()
            attachmentBrowserView.isShowing -> attachmentBrowserView.onPredictiveBackCancelled()
            folderPickerView.isShowing -> folderPickerView.onPredictiveBackCancelled()
            contactXRayView.isShowing -> contactXRayView.onPredictiveBackCancelled()
            instantReplyOverlay.isShowing -> instantReplyOverlay.onPredictiveBackCancelled()
            smsConversationView.isShowing -> smsConversationView.onPredictiveBackCancelled()
            itemDetailView.isShowing -> itemDetailView.onPredictiveBackCancelled()
            contextStrip.isOpen -> contextStrip.onPredictiveBackCancelled()
            overflowDrawer.isOpen -> overflowDrawer.onPredictiveBackCancelled()
            filterDrawer.isOpen -> filterDrawer.open()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        trackDiagonalResetHubGesture(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (contextStrip.isOpen && !contextStrip.hasFocus()) {
            contextStrip.requestFocus()
            return contextStrip.dispatchKeyEvent(event)
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Handles Zinwa P26 physical QWERTY single-key shortcuts across both the main BlackBerry Hub
     * timeline AND [HubItemDetailView] (including `ALT_LEFT + Space` / `Shift + Space` Page Up!).
     */
    fun handleKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (isResetHubRunning) return true

        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            return closeTopMostLayer(includeCalendarPeek = true)
        }

        val focused = rootView?.findFocus() ?: findFocus()
        if (focused is EditText ||
            smsConversationView.isComposeInputFocused ||
            instantReplyOverlay.isShowing ||
            richComposeView.isShowing ||
            mailAccountSetupView.isShowing ||
            folderPickerView.isShowing ||
            attachmentBrowserView.isShowing ||
            contactXRayView.isShowing ||
            contextStrip.isOpen
        ) {
            return false
        }

        // Handle Space (Page Down) & ALT_LEFT + Space / Shift + Space (Page Up on P26 30-key kbd!)
        if (keyCode == KeyEvent.KEYCODE_SPACE && !event.isCtrlPressed && !event.isMetaPressed) {
            val pageUp = event.isAltPressed || event.isShiftPressed
            when {
                smsConversationView.isShowing -> smsConversationView.scrollPage(up = pageUp)
                itemDetailView.isShowing -> itemDetailView.scrollPage(up = pageUp)
                else -> {
                    if (overflowDrawer.isOpen) overflowDrawer.close()
                    if (filterDrawer.isOpen) filterDrawer.close()
                    scrollTimelinePage(up = pageUp)
                }
            }
            return true
        }

        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false

        val smsShowing = smsConversationView.isShowing
        val detailShowing = itemDetailView.isShowing || smsShowing
        val detailItem = if (smsShowing) {
            smsConversationView.activeConversationItem
        } else {
            itemDetailView.activeDetailItem
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_T -> {
                if (detailShowing) return false
                closeDrawersIfOpen()
                scrollToTop()
                true
            }
            KeyEvent.KEYCODE_B -> {
                if (detailShowing) return false
                closeDrawersIfOpen()
                scrollToBottom()
                true
            }
            KeyEvent.KEYCODE_U -> {
                if (detailShowing) return false
                closeDrawersIfOpen()
                scrollToNextUnread()
                true
            }
            KeyEvent.KEYCODE_M -> {
                closeDrawersIfOpen()
                if (detailShowing && detailItem != null) {
                    val nextRead = !detailItem.isRead
                    callbacks?.onToggleRead(detailItem)
                    val updated = detailItem.copy(
                        isRead = nextRead,
                        isUnseen = false,
                        userMarkedUnread = !nextRead,
                    )
                    if (smsShowing) {
                        smsConversationView.updateActiveItemInPlace(updated)
                    } else {
                        itemDetailView.updateActiveItemInPlace(updated)
                    }
                } else {
                    val focusedItem = resolveFocusedMessageItem()
                    if (focusedItem != null) {
                        callbacks?.onToggleRead(focusedItem)
                    } else {
                        callbacks?.onMarkAllRead(
                            currentFilterOnly = latestState.activeFilter != HubFilter.All,
                        )
                    }
                }
                true
            }
            KeyEvent.KEYCODE_R -> {
                closeDrawersIfOpen()
                if (smsShowing) {
                    return smsConversationView.focusReplyInput(showSoftInput = true)
                }
                val target = if (detailShowing) detailItem else resolveFocusedOrTopVisibleItem()
                if (target != null) {
                    openReplyForItem(target, replyAll = false, closeDetailIfInstantOverlay = true)
                    true
                } else {
                    false
                }
            }
            KeyEvent.KEYCODE_L -> {
                closeDrawersIfOpen()
                if (smsShowing) {
                    return smsConversationView.focusReplyInput(showSoftInput = true)
                }
                val target = if (detailShowing) detailItem else resolveFocusedOrTopVisibleItem()
                if (target != null) {
                    openReplyForItem(target, replyAll = true, closeDetailIfInstantOverlay = true)
                    true
                } else {
                    false
                }
            }
            KeyEvent.KEYCODE_F -> {
                closeDrawersIfOpen()
                val target = if (detailShowing) detailItem else resolveFocusedOrTopVisibleItem()
                if (target != null) {
                    openForwardForItem(target)
                    true
                } else {
                    false
                }
            }
            KeyEvent.KEYCODE_W -> {
                closeDrawersIfOpen()
                val target = if (detailShowing) detailItem else resolveFocusedOrTopVisibleItem()
                if (target != null) {
                    callbacks?.onToggleFlag(target)
                    val next = target.copy(isFlagged = !target.isFlagged)
                    if (smsShowing) {
                        smsConversationView.updateActiveItemInPlace(next)
                    } else if (itemDetailView.isShowing) {
                        itemDetailView.updateActiveItemInPlace(next)
                    }
                    true
                } else {
                    false
                }
            }
            KeyEvent.KEYCODE_I -> {
                closeDrawersIfOpen()
                val target = if (detailShowing) detailItem else resolveFocusedOrTopVisibleItem()
                if (target != null) {
                    openFileActionForItem(target)
                    true
                } else {
                    false
                }
            }
            KeyEvent.KEYCODE_A -> {
                closeDrawersIfOpen()
                openAttachmentBrowser()
                true
            }
            KeyEvent.KEYCODE_N -> {
                closeDrawersIfOpen()
                if (detailShowing) {
                    navigateDetailRelative(delta = 1)
                } else {
                    jumpDateGroup(next = true)
                }
                true
            }
            KeyEvent.KEYCODE_P -> {
                closeDrawersIfOpen()
                if (detailShowing) {
                    navigateDetailRelative(delta = -1)
                } else {
                    jumpDateGroup(next = false)
                }
                true
            }
            KeyEvent.KEYCODE_C -> {
                closeDrawersIfOpen()
                callbacks?.onComposeClicked()
                true
            }
            KeyEvent.KEYCODE_S -> {
                if (smsConversationView.isShowing) smsConversationView.close()
                if (itemDetailView.isShowing) itemDetailView.close()
                closeDrawersIfOpen()
                openSearchBar()
                true
            }
            KeyEvent.KEYCODE_D,
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_FORWARD_DEL,
            -> {
                if (detailShowing && detailItem != null) {
                    if (lastOpenedDetailItemId == detailItem.id) {
                        lastOpenedDetailItemId = null
                    }
                    callbacks?.onDeleteItem(detailItem)
                    showUndoDeleteBar()
                    if (smsShowing) {
                        smsConversationView.close()
                    } else {
                        itemDetailView.close()
                    }
                    true
                } else {
                    val (focusedPos, focusedItem) = resolveFocusedPositionAndItem() ?: return false
                    dismissPostReturnRowActions(animate = false)
                    callbacks?.onDeleteItem(focusedItem)
                    showUndoDeleteBar()
                    recyclerView.post {
                        val count = adapter?.itemCount ?: 0
                        if (count > 0) {
                            val nextPos = focusedPos.coerceIn(0, count - 1)
                            recyclerView.findViewHolderForAdapterPosition(nextPos)?.itemView?.requestFocus()
                        }
                    }
                    true
                }
            }
            else -> false
        }
    }

    fun applySystemInsets(
        topInset: Int,
        navBottomInset: Int,
        imeBottomInset: Int = imeBottomInsetPx,
    ) {
        topInsetPx = topInset.coerceAtLeast(0)
        navBarBottomInsetPx = navBottomInset.coerceAtLeast(0)
        imeBottomInsetPx = imeBottomInset.coerceAtLeast(0)

        statusBarSpacer.layoutParams = statusBarSpacer.layoutParams.apply {
            height = topInsetPx
        }
        header.setPadding(dp(11f), 0, 0, 0)

        // Strictly isolate HubBottomActionBarView & Multi-Select strip to navigationBars() bottom
        // inset (NEVER imeBottomInsetPx!) so SMS/overlay keyboards can never leave the bar elevated!
        bottomActionBar.applyBottomInset(navBarBottomInsetPx)
        multiSelectBatchBar.setPadding(0, 0, 0, navBarBottomInsetPx)
        filterDrawer.applySystemInsets(topInsetPx, navBarBottomInsetPx)
        overflowDrawer.applySystemInsets(topInsetPx, navBarBottomInsetPx)
        contextStrip.applySystemInsets(topInsetPx, navBarBottomInsetPx)
        instantReplyOverlay.applySystemInsets(topInsetPx, navBarBottomInsetPx, imeBottomInsetPx)
        smsConversationView.applySystemInsets(topInsetPx, navBarBottomInsetPx, imeBottomInsetPx)
        itemDetailView.applySystemInsets(topInsetPx, navBarBottomInsetPx, imeBottomInsetPx)
        contactXRayView.applySystemInsets(topInsetPx, navBarBottomInsetPx)
        val composeEffectiveBottom = max(navBarBottomInsetPx, imeBottomInsetPx)
        folderPickerView.applySystemInsets(topInsetPx, composeEffectiveBottom)
        attachmentBrowserView.applySystemInsets(topInsetPx, composeEffectiveBottom)
        richComposeView.applySystemInsets(topInsetPx, composeEffectiveBottom)
        mailAccountSetupView.applySystemInsets(topInsetPx, composeEffectiveBottom)

        syncBottomBarState()
    }

    fun setRevealOverlay(progress: Float, localSeamX: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        if (clamped != revealProgress || localSeamX != seamLocalX) {
            revealProgress = clamped
            seamLocalX = localSeamX
            invalidate()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)

        if (revealProgress < 0.999f && revealProgress > 0.001f) {
            val dimAlpha = ((1f - revealProgress) * 0.22f * 255f).toInt().coerceIn(0, 255)
            if (dimAlpha > 0) {
                dimVeilPaint.alpha = dimAlpha
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimVeilPaint)
            }

            if (seamLocalX > 0f) {
                val right = seamLocalX
                val left = right - shadowWidthPx
                if (cachedShadowSeamX != right) {
                    cachedShadowSeamX = right
                    seamShadowPaint.shader = LinearGradient(
                        left,
                        0f,
                        right,
                        0f,
                        intArrayOf(0x00000000, 0x26000000, 0x70000000),
                        floatArrayOf(0f, 0.65f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawRect(left, 0f, right, height.toFloat(), seamShadowPaint)
            }
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(hideUndoRunnable)
        mainHandler.removeCallbacks(postReturnTimeoutRunnable)
        mainHandler.removeCallbacks(clearStaleExternalOpenRunnable)
        dismissActiveHubDialog()
        if (contextStrip.isOpen) {
            contextStrip.close()
        }
        adapter?.setHighlightedItemId(null)
        adapter?.clearPostReturnActions(animate = false)
        uiScope.cancel()
        super.onDetachedFromWindow()
    }

    private fun ensureUiScope() {
        if (uiScope.coroutineContext[Job]?.isCancelled == true) {
            uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
    }

    private fun closeTopMostLayer(includeCalendarPeek: Boolean): Boolean {
        if (mailAccountSetupView.isShowing) {
            mailAccountSetupView.close()
            return true
        }
        if (richComposeView.isShowing) {
            richComposeView.close()
            return true
        }
        if (attachmentBrowserView.isShowing) {
            attachmentBrowserView.close()
            return true
        }
        if (folderPickerView.isShowing) {
            folderPickerView.close()
            return true
        }
        if (contactXRayView.isShowing) {
            contactXRayView.close()
            return true
        }
        if (instantReplyOverlay.isShowing) {
            instantReplyOverlay.close()
            return true
        }
        if (smsConversationView.isShowing) {
            smsConversationView.close()
            return true
        }
        if (itemDetailView.isShowing) {
            itemDetailView.close()
            return true
        }
        if (contextStrip.isOpen) {
            contextStrip.close()
            return true
        }
        if (overflowDrawer.isOpen) {
            overflowDrawer.close()
            return true
        }
        if (filterDrawer.isOpen) {
            filterDrawer.close()
            return true
        }
        if (multiSelectMode) {
            exitMultiSelectMode()
            return true
        }
        if (isSearchOpen) {
            closeSearchBar()
            return true
        }
        if (includeCalendarPeek && calendarPeekView.isExpanded) {
            calendarPeekView.collapse()
            syncCalendarChevronIcon()
            return true
        }
        if (latestState.activeFilter != HubFilter.All) {
            dismissPostReturnRowActions(animate = false)
            callbacks?.onFilterChanged(HubFilter.All)
            return true
        }
        return false
    }

    private fun closeTransientPopupsExcept(keepDrawer: Boolean) {
        if (instantReplyOverlay.isShowing) instantReplyOverlay.close()
        if (overflowDrawer.isOpen) overflowDrawer.close()
        if (contextStrip.isOpen) contextStrip.close()
        if (!keepDrawer && filterDrawer.isOpen) filterDrawer.close()
    }

    private fun applyDrawerPushProgress(openFraction: Float, pushOffsetPx: Float) {
        currentPushOffsetPx = pushOffsetPx
        contentColumn.translationX = pushOffsetPx
        undoBar.translationX = pushOffsetPx
        bottomActionBar.translationX = pushOffsetPx
        multiSelectBatchBar.translationX = pushOffsetPx
        pushDimView.translationX = pushOffsetPx

        val dimAlpha = (openFraction * 0.20f).coerceIn(0f, 0.20f)
        pushDimView.alpha = dimAlpha
        pushDimView.visibility = if (openFraction > 0.001f) VISIBLE else GONE
        notifyBackTargetStateChanged()
    }

    private fun handleOverflowAction(action: HubOverflowDrawerView.Action) {
        when (action) {
            HubOverflowDrawerView.Action.GO_TOP -> scrollToTop()
            HubOverflowDrawerView.Action.GO_BOTTOM -> scrollToBottom()
            HubOverflowDrawerView.Action.MARK_ALL_READ -> {
                callbacks?.onMarkAllRead(
                    currentFilterOnly = latestState.activeFilter != HubFilter.All,
                )
            }
            HubOverflowDrawerView.Action.COMPOSE -> callbacks?.onComposeClicked()
            HubOverflowDrawerView.Action.SEARCH -> openSearchBar()
            HubOverflowDrawerView.Action.ATTACHMENTS -> openAttachmentBrowser()
            HubOverflowDrawerView.Action.EMAIL_ACCOUNTS -> openMailAccountSetup()
            HubOverflowDrawerView.Action.SETTINGS -> callbacks?.onOpenHubSettings()
            HubOverflowDrawerView.Action.REFRESH -> callbacks?.onSyncNow()
            HubOverflowDrawerView.Action.SELECT_MORE -> enterMultiSelectMode(preselectedItem = null)
        }
    }

    private fun handleContextStripAction(
        item: HubItem,
        action: HubContextActionStripView.ContextAction,
    ) {
        when (action) {
            HubContextActionStripView.ContextAction.ToggleRead -> {
                callbacks?.onToggleRead(item)
            }
            HubContextActionStripView.ContextAction.ToggleFlag -> {
                callbacks?.onToggleFlag(item)
            }
            HubContextActionStripView.ContextAction.InlineReply -> {
                openReplyForItem(item, replyAll = false, closeDetailIfInstantOverlay = false)
            }
            HubContextActionStripView.ContextAction.Forward -> {
                openForwardForItem(item)
            }
            HubContextActionStripView.ContextAction.FileToFolder -> {
                openFileActionForItem(item)
            }
            HubContextActionStripView.ContextAction.ContactXRay -> {
                openContactXRayForItem(item)
            }
            is HubContextActionStripView.ContextAction.SetPriorityRule -> {
                callbacks?.onSetSenderPriorityRule(item, action.makePriority)
                val toastRes = when (action.makePriority) {
                    true -> R.string.hub_toast_priority_added
                    false -> R.string.hub_toast_priority_excluded
                    null -> R.string.hub_toast_priority_reset
                }
                Toast.makeText(context, toastRes, Toast.LENGTH_SHORT).show()
            }
            is HubContextActionStripView.ContextAction.CopyOtp -> {
                if (HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId) ||
                    HubWorkProfileGuard.isCrossProfileCopyBlocked(context, item.userId)
                ) {
                    Toast.makeText(
                        context,
                        R.string.hub_work_copy_blocked_toast,
                        Toast.LENGTH_SHORT,
                    ).show()
                    return
                }
                val copyRes = if (item.isPickupCode) {
                    R.string.hub_context_copy_pickup
                } else {
                    R.string.hub_context_copy_otp
                }
                callbacks?.onCopyTextForUser(
                    item.userId,
                    context.getString(copyRes, action.code),
                    action.code,
                )
            }
            HubContextActionStripView.ContextAction.CallNumber -> {
                callbacks?.onCallNumber(item.contactAddress)
            }
            HubContextActionStripView.ContextAction.SendSms -> {
                val addr = item.contactAddress?.trim().orEmpty()
                if (addr.isNotEmpty() &&
                    item.userId == Process.myUserHandle().identifier &&
                    addr.any { it.isDigit() }
                ) {
                    openDirectSmsConversation(
                        rawAddress = addr,
                        displayName = item.title,
                        focusInputOnOpen = true,
                    )
                } else {
                    callbacks?.onSendSms(item.contactAddress)
                }
            }
            HubContextActionStripView.ContextAction.AddContact -> {
                callbacks?.onContactAction(item, viewExisting = false)
            }
            HubContextActionStripView.ContextAction.ViewContact -> {
                callbacks?.onContactAction(item, viewExisting = true)
            }
            HubContextActionStripView.ContextAction.MuteApp -> {
                callbacks?.onMutePackage(
                    item.packageName,
                    item.appName.ifBlank { item.packageName },
                )
            }
            HubContextActionStripView.ContextAction.SelectMore -> {
                enterMultiSelectMode(preselectedItem = item)
            }
            HubContextActionStripView.ContextAction.Delete -> {
                callbacks?.onDeleteItem(item)
                showUndoDeleteBar()
            }
            is HubContextActionStripView.ContextAction.MarkPriorRead -> {
                handleDateHeaderContextAction(action.cutoffTimestampMs, action)
            }
            is HubContextActionStripView.ContextAction.DeletePrior -> {
                handleDateHeaderContextAction(action.cutoffTimestampMs, action)
            }
        }
    }

    private fun handleDateHeaderContextAction(
        cutoffTimestampMs: Long,
        action: HubContextActionStripView.ContextAction,
    ) {
        if (cutoffTimestampMs <= 0L) return
        when (action) {
            is HubContextActionStripView.ContextAction.MarkPriorRead -> {
                callbacks?.onMarkPriorRead(action.cutoffTimestampMs)
            }
            is HubContextActionStripView.ContextAction.DeletePrior -> {
                callbacks?.onDeletePrior(action.cutoffTimestampMs)
                showUndoDeleteBar()
                Toast.makeText(
                    context,
                    R.string.hub_toast_prior_deleted,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            else -> Unit
        }
    }

    private fun handleInstantReplyOpenedMarkRead(item: HubItem) {
        if (item.isRead && !item.isUnseen && !item.userMarkedUnread) return
        if (item.replySbnKey == null) {
            pendingMarkReadOnReplyClose = null
            callbacks?.onMarkItemsRead(listOf(item), true)
        } else {
            // Visually mark read immediately (Video 00:21) while preserving the live RemoteInput
            // handle in HubRepository until the user sends or dismisses the reply overlay.
            pendingMarkReadOnReplyClose = item
            locallyReadOverlayIds.add(item.id)
            rebindAdapterItems()
        }
    }

    private fun rebindAdapterItems() {
        val items = if (locallyReadOverlayIds.isEmpty()) {
            latestState.items
        } else {
            latestState.items.map { item ->
                if (item.id in locallyReadOverlayIds) {
                    item.copy(isRead = true, isUnseen = false, userMarkedUnread = false)
                } else {
                    item
                }
            }
        }
        adapter?.submitHubItems(
            context = context,
            items = items,
            searchHighlights = latestState.searchHighlights,
            previewLines = latestState.previewLines,
            senderFirst = latestState.senderFirst,
        )
        recyclerView.invalidateItemDecorations()
    }

    private fun enterMultiSelectMode(preselectedItem: HubItem?) {
        dismissPostReturnRowActions(animate = false)
        closeTransientPopupsExcept(keepDrawer = false)
        multiSelectMode = true
        selectedIds.clear()
        if (preselectedItem != null) {
            selectedIds.add(preselectedItem.id)
        }
        adapter?.setMultiSelectState(true, selectedIds)
        syncTriageIcon()
        syncHeaderTitle()
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    private fun toggleItemMultiSelected(itemId: String) {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (!selectedIds.remove(itemId)) {
            selectedIds.add(itemId)
        }
        adapter?.setMultiSelectState(true, selectedIds)
        syncHeaderTitle()
        syncBottomBarState()
    }

    private fun exitMultiSelectMode() {
        if (!multiSelectMode && selectedIds.isEmpty()) return
        multiSelectMode = false
        selectedIds.clear()
        adapter?.setMultiSelectState(false, emptySet())
        syncTriageIcon()
        syncHeaderTitle()
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    private fun openSearchBar() {
        dismissPostReturnRowActions(animate = false)
        closeTransientPopupsExcept(keepDrawer = false)
        if (!isSearchOpen) {
            isSearchOpen = true
            searchBar.visibility = VISIBLE
            syncBottomBarState()
            notifyBackTargetStateChanged()
        }
        searchInput.requestFocus()
        searchInput.post {
            if (isSearchOpen && isAttachedToWindow) {
                searchInput.requestFocus()
                val imm = context.getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(searchInput, 0)
            }
        }
    }

    private fun closeSearchBar() {
        if (!isSearchOpen && searchBar.visibility != VISIBLE) return
        isSearchOpen = false
        if (!searchInput.text.isNullOrEmpty()) {
            searchInput.setText("")
        } else {
            callbacks?.onSearchQueryChanged("")
        }
        hideKeyboardFrom(searchInput)
        searchInput.clearFocus()
        searchBar.visibility = GONE
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    private fun syncHeaderTitle() {
        titleText.text = if (multiSelectMode) {
            context.getString(R.string.hub_multiselect_selected, selectedIds.size)
        } else {
            when (val f = latestState.activeFilter) {
                HubFilter.All -> context.getString(R.string.page_hub_title)
                HubFilter.Priority -> context.getString(R.string.hub_filter_priority)
                HubFilter.Unread -> context.getString(R.string.hub_filter_unread)
                HubFilter.Flagged -> context.getString(R.string.hub_filter_flagged)
                HubFilter.Sent -> context.getString(R.string.hub_filter_sent)
                HubFilter.Attachments -> context.getString(R.string.hub_filter_attachments)
                HubFilter.Notifications -> context.getString(R.string.hub_filter_notifications)
                HubFilter.Sms -> context.getString(R.string.hub_filter_sms)
                HubFilter.Calls -> context.getString(R.string.hub_filter_calls)
                HubFilter.Bluetooth -> context.getString(R.string.hub_filter_bluetooth)
                is HubFilter.ByPackage -> f.appName
                is HubFilter.MailAccount -> f.displayName
            }
        }
    }

    private fun syncCalendarChevronIcon() {
        val expanded = calendarPeekView.isExpanded
        lastRenderedCalendarExpanded = expanded
        val glyph = if (expanded) {
            HubCategoryIcons.Glyph.CHEVRON_UP
        } else {
            HubCategoryIcons.Glyph.CHEVRON_DOWN
        }
        val iconColor = ContextCompat.getColor(context, R.color.bb10_hub_header_icon)
        calendarBtn.setImageDrawable(HubCategoryIcons.createDrawable(glyph, iconColor))
        notifyBackTargetStateChanged()
    }

    private fun syncTriageIcon() {
        val tint = ContextCompat.getColor(
            context,
            if (multiSelectMode) R.color.bb10_accent else R.color.bb10_hub_header_icon,
        )
        triageBtn.setImageDrawable(
            HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.TRIAGE_TOGGLE, tint),
        )
    }

    private fun isAnySecondarySheetShowing(): Boolean {
        return smsConversationView.isShowing ||
            itemDetailView.isShowing ||
            mailAccountSetupView.isShowing ||
            richComposeView.isShowing ||
            attachmentBrowserView.isShowing ||
            folderPickerView.isShowing ||
            contactXRayView.isShowing
    }

    private fun syncBottomBarState() {
        val secondarySheetOpen = isAnySecondarySheetShowing()
        val mainTimelineSearchImeOpen = !secondarySheetOpen &&
            isSearchOpen &&
            searchInput.hasFocus() &&
            imeBottomInsetPx > navBarBottomInsetPx
        val mainTimelineReplyOpen = !secondarySheetOpen && instantReplyOverlay.isShowing
        val mainTimelineReplyImeOpen = mainTimelineReplyOpen && imeBottomInsetPx > navBarBottomInsetPx
        val compact = !secondarySheetOpen && (mainTimelineReplyOpen || mainTimelineSearchImeOpen)

        bottomActionBar.applyBottomInset(navBarBottomInsetPx)
        bottomActionBar.setMultiSelectMode(multiSelectMode, selectedIds.size)
        bottomActionBar.setCompactMode(compact)
        if ((mainTimelineSearchImeOpen || mainTimelineReplyImeOpen) && !multiSelectMode) {
            bottomActionBar.translationY =
                -(imeBottomInsetPx - navBarBottomInsetPx).coerceAtLeast(0).toFloat()
        } else {
            bottomActionBar.resetRestingPosition()
        }
        syncMultiSelectBatchBarState()

        val timelineBottomInset = if (mainTimelineSearchImeOpen || mainTimelineReplyOpen) {
            max(navBarBottomInsetPx, imeBottomInsetPx)
        } else {
            navBarBottomInsetPx
        }
        val listBottomPad = if (compact && !multiSelectMode) {
            timelineBottomInset + dp(52f)
        } else {
            bottomActionBar.barStripHeightPx + navBarBottomInsetPx + dp(18f)
        }
        recyclerView.setPadding(0, 0, 0, listBottomPad)
        emptyStateView.setPadding(dp(32f), dp(32f), dp(32f), listBottomPad)
        updateUndoBarBottomMargin()
    }

    private fun updateUndoBarBottomMargin() {
        val secondarySheetOpen = isAnySecondarySheetShowing()
        val mainTimelineSearchImeOpen = !secondarySheetOpen &&
            isSearchOpen &&
            searchInput.hasFocus() &&
            imeBottomInsetPx > navBarBottomInsetPx
        val mainTimelineReplyOpen = !secondarySheetOpen && instantReplyOverlay.isShowing
        val compact = !secondarySheetOpen && (mainTimelineReplyOpen || mainTimelineSearchImeOpen)
        val effectiveBottom = if (mainTimelineSearchImeOpen || mainTimelineReplyOpen) {
            max(navBarBottomInsetPx, imeBottomInsetPx)
        } else {
            navBarBottomInsetPx
        }
        val barTopClearance = when {
            multiSelectMode -> bottomActionBar.barStripHeightPx + navBarBottomInsetPx + dp(8f)
            compact -> effectiveBottom + dp(52f)
            else -> bottomActionBar.barStripHeightPx + bottomActionBar.topOverhangPx + navBarBottomInsetPx + dp(6f)
        }
        (undoBar.layoutParams as? LayoutParams)?.let { lp ->
            if (lp.bottomMargin != barTopClearance) {
                lp.bottomMargin = barTopClearance
                undoBar.layoutParams = lp
            }
        }
    }

    private fun scrollToTop() {
        val count = adapter?.itemCount ?: 0
        if (count <= 0) return
        recyclerView.stopScroll()
        (recyclerView.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            ?: recyclerView.scrollToPosition(0)
        recyclerView.post {
            val firstMsgPos = if (adapter?.isHeader(0) == true && count > 1) 1 else 0
            recyclerView.findViewHolderForAdapterPosition(firstMsgPos)?.itemView?.requestFocus()
        }
    }

    private fun scrollToBottom() {
        val count = adapter?.itemCount ?: 0
        if (count <= 0) return
        val lastIdx = count - 1
        recyclerView.stopScroll()
        recyclerView.scrollToPosition(lastIdx)
        recyclerView.post {
            recyclerView.findViewHolderForAdapterPosition(lastIdx)?.itemView?.requestFocus()
        }
    }

    private fun scrollToNextUnread() {
        val timelineAdapter = adapter ?: return
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val anchorPos = resolveFocusedPositionAndItem()?.first
            ?: lm.findFirstVisibleItemPosition().coerceAtLeast(-1)
        val nextPos = timelineAdapter.findNextUnreadAdapterPosition(anchorPos)
        if (nextPos == RecyclerView.NO_POSITION) return

        val stickyOffset = stickyHeaderDecoration?.stickyHeaderHeightPx ?: 0
        recyclerView.stopScroll()
        lm.scrollToPositionWithOffset(nextPos, stickyOffset)
        recyclerView.post {
            recyclerView.findViewHolderForAdapterPosition(nextPos)?.itemView?.requestFocus()
        }
    }

    private fun resolveFocusedMessageItem(): HubItem? {
        return resolveFocusedPositionAndItem()?.second
    }

    private fun resolveFocusedOrTopVisibleItem(): HubItem? {
        resolveFocusedMessageItem()?.let { return it }
        val timelineAdapter = adapter ?: return null
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return null
        val firstVis = lm.findFirstVisibleItemPosition()
        val lastVis = lm.findLastVisibleItemPosition()
        if (firstVis == RecyclerView.NO_POSITION) return null
        for (p in firstVis..lastVis) {
            timelineAdapter.getMessageAt(p)?.let { return it }
        }
        return null
    }

    private fun closeDrawersIfOpen() {
        if (overflowDrawer.isOpen) overflowDrawer.close()
        if (filterDrawer.isOpen) filterDrawer.close()
    }

    private fun scrollTimelinePage(up: Boolean) {
        val viewport = recyclerView.height - recyclerView.paddingBottom
        val step = if (viewport > 0) (viewport * 0.85f).roundToInt().coerceAtLeast(dp(120f)) else dp(280f)
        recyclerView.smoothScrollBy(0, if (up) -step else step)
    }

    private fun jumpDateGroup(next: Boolean) {
        val timelineAdapter = adapter ?: return
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val anchorPos = resolveFocusedPositionAndItem()?.first
            ?: lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        val targetPos = if (next) {
            timelineAdapter.findNextDateHeaderAdapterPosition(anchorPos)
        } else {
            timelineAdapter.findPreviousDateHeaderAdapterPosition(anchorPos)
        }
        if (targetPos == RecyclerView.NO_POSITION) return
        val stickyOffset = stickyHeaderDecoration?.stickyHeaderHeightPx ?: 0
        recyclerView.stopScroll()
        lm.scrollToPositionWithOffset(targetPos, stickyOffset)
        recyclerView.post {
            recyclerView.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
        }
    }

    private fun navigateDetailRelative(delta: Int) {
        val active = if (smsConversationView.isShowing) {
            smsConversationView.activeConversationItem
        } else {
            itemDetailView.activeDetailItem
        } ?: return
        val items = latestState.items
        val idx = items.indexOfFirst { it.id == active.id }
        if (idx < 0) return
        val targetIdx = idx + delta
        if (targetIdx !in items.indices) return
        val nextItem = items[targetIdx]
        if (!nextItem.isRead) {
            callbacks?.onMarkItemsRead(listOf(nextItem), true)
        }
        openItemDetail(
            nextItem.copy(isRead = true, isUnseen = false),
            callbacks?.canLaunchPackageExternally(nextItem) == true,
        )
    }

    private fun openReplyForItem(
        item: HubItem,
        replyAll: Boolean,
        closeDetailIfInstantOverlay: Boolean,
    ) {
        if (HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId)) {
            Toast.makeText(context, R.string.hub_work_profile_locked_mask, Toast.LENGTH_SHORT).show()
            return
        }
        if (item.isNativeMail) {
            val mode = if (replyAll) {
                HubRichComposeView.ComposeMode.REPLY_ALL
            } else {
                HubRichComposeView.ComposeMode.REPLY
            }
            richComposeView.openFromHubItem(item, mode)
            notifyBackTargetStateChanged()
            return
        }
        if (isSmsConversationItem(item)) {
            if (!smsConversationView.isShowing || smsConversationView.activeConversationItem?.id != item.id) {
                openItemDetail(item, callbacks?.canLaunchPackageExternally(item) == true)
            }
            smsConversationView.focusReplyInput(showSoftInput = true)
            return
        }
        if (item.canInlineReply && !replyAll) {
            if (closeDetailIfInstantOverlay && itemDetailView.isShowing) {
                itemDetailView.close()
            }
            openInstantReply(item)
            return
        }
        if (item.canInlineReply) {
            if (closeDetailIfInstantOverlay && itemDetailView.isShowing) {
                itemDetailView.close()
            }
            openInstantReply(item)
            return
        }
        if (!item.contactAddress.isNullOrBlank()) {
            val addr = item.contactAddress.trim()
            if (!addr.contains('@') &&
                item.userId == Process.myUserHandle().identifier &&
                addr.any { it.isDigit() }
            ) {
                openDirectSmsConversation(
                    rawAddress = addr,
                    displayName = item.title,
                    focusInputOnOpen = true,
                )
            } else if (addr.contains('@')) {
                richComposeView.openFromHubItem(item, HubRichComposeView.ComposeMode.REPLY)
                notifyBackTargetStateChanged()
            }
        }
    }

    private fun openForwardForItem(item: HubItem) {
        if (HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId) ||
            HubWorkProfileGuard.isCrossProfileCopyBlocked(context, item.userId)
        ) {
            Toast.makeText(context, R.string.hub_work_copy_blocked_toast, Toast.LENGTH_SHORT).show()
            return
        }
        if (item.isNativeMail || MailHubController.getInstance(context).getAccounts().isNotEmpty()) {
            richComposeView.openFromHubItem(item, HubRichComposeView.ComposeMode.FORWARD)
            notifyBackTargetStateChanged()
            return
        }
        val text = item.fullBody.ifBlank { item.body }.ifBlank { item.title }
        if (text.isBlank()) return
        runCatching {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, item.title)
                putExtra(Intent.EXTRA_TEXT, text)
            }
            context.startActivity(
                Intent.createChooser(share, context.getString(R.string.hub_action_forward)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }

    private fun openFileActionForItem(item: HubItem) {
        if (item.isNativeMail) {
            folderPickerView.openForHubItem(item)
            notifyBackTargetStateChanged()
            return
        }
        val handled = callbacks?.onArchiveOrFileFallback(item) == true
        if (handled) {
            Toast.makeText(context, R.string.hub_toast_filed, Toast.LENGTH_SHORT).show()
            if (itemDetailView.isShowing && itemDetailView.activeDetailItem?.id == item.id) {
                itemDetailView.close()
            }
        }
    }

    private fun openContactXRayForItem(item: HubItem) {
        if (HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId)) {
            Toast.makeText(context, R.string.hub_work_profile_locked_mask, Toast.LENGTH_SHORT).show()
            return
        }
        ensureUiScope()
        val queryAddr = item.contactAddress?.takeIf { it.isNotBlank() } ?: item.title
        val displayName = item.title.ifBlank { item.appName }
        uiScope.launch {
            val result = callbacks?.queryContactXRay(queryAddr, displayName)
                ?: HubContactXRayResult(displayName = displayName)
            contactXRayView.showXRayResult(result)
            notifyBackTargetStateChanged()
        }
    }

    private fun resolvePinchTargetFilterAndToast(): Pair<HubFilter, Int> {
        return when (latestState.pinchFilterMode) {
            LauncherPrefs.PINCH_MODE_FLAGGED -> HubFilter.Flagged to R.string.hub_toast_pinch_flagged
            LauncherPrefs.PINCH_MODE_PRIORITY -> HubFilter.Priority to R.string.hub_toast_pinch_priority
            LauncherPrefs.PINCH_MODE_SENT -> HubFilter.Sent to R.string.hub_toast_pinch_sent
            else -> HubFilter.Unread to R.string.hub_toast_pinch_unread
        }
    }

    private fun dismissActiveHubDialog() {
        activeHubDialog?.takeIf { it.isShowing }?.dismiss()
        activeHubDialog = null
    }

    private fun showTrackedHubDialog(builder: AlertDialog.Builder) {
        dismissActiveHubDialog()
        val dialog = builder.create()
        dialog.setOnDismissListener {
            if (activeHubDialog === dialog) {
                activeHubDialog = null
            }
        }
        activeHubDialog = dialog
        dialog.show()
    }

    private fun showCleanAppPackageRecordsDialog(
        packageName: String,
        userId: Int,
        appName: String,
    ) {
        val displayApp = appName.ifBlank { packageName }
        val options = arrayOf(
            context.getString(R.string.hub_drawer_clean_app_records),
        )
        showTrackedHubDialog(
            AlertDialog.Builder(context)
                .setTitle(displayApp)
                .setItems(options) { _, which ->
                    if (which == 0) {
                        showTrackedHubDialog(
                            AlertDialog.Builder(context)
                                .setTitle(displayApp)
                                .setMessage(
                                    context.getString(R.string.hub_drawer_clean_app_confirm, displayApp),
                                )
                                .setPositiveButton(R.string.hub_uninstall_prompt_clean) { _, _ ->
                                    filterDrawer.close()
                                    callbacks?.onDeleteItemsByPackage(packageName, userId, displayApp)
                                }
                                .setNegativeButton(R.string.action_cancel, null),
                        )
                    }
                }
                .setNegativeButton(R.string.action_cancel, null),
        )
    }

    private fun openDateHeaderContextMenu(
        cutoffTimestampMs: Long,
        label: String,
        headerStableId: String?,
        rawX: Float,
        rawY: Float,
    ) {
        dismissPostReturnRowActions(animate = false)
        if (multiSelectMode || cutoffTimestampMs <= 0L) return
        if (!recyclerView.isTouchCurrentlyDown || contextStrip.isOpen) return
        closeTransientPopupsExcept(keepDrawer = false)
        val resolvedHighlightId = headerStableId
            ?: adapter?.findDateHeaderStableId(cutoffTimestampMs, label)
        adapter?.setHighlightedItemId(resolvedHighlightId)
        val effectiveRawX = if (rawX > 0f) rawX else recyclerView.lastTouchRawX
        val effectiveRawY = if (rawY > 0f) rawY else recyclerView.lastTouchRawY
        contextStrip.showForDateHeader(
            cutoffTimestampMs = cutoffTimestampMs,
            label = label,
            highlightId = resolvedHighlightId,
            initialRawX = effectiveRawX,
            initialRawY = effectiveRawY,
        )
        contextStrip.requestFocus()
        recyclerView.engagePressHoldContextMode()
        notifyBackTargetStateChanged()
    }

    private fun showInlineCalendarRsvpPopup(item: HubItem) {
        val matchedEvent = latestState.upcomingEvents.firstOrNull {
            it.title.equals(item.title, ignoreCase = true) ||
                item.body.contains(it.title, ignoreCase = true)
        } ?: latestState.upcomingEvents.firstOrNull()

        if (matchedEvent == null || matchedEvent.isEnterprise) {
            callbacks?.onItemClicked(item)
            return
        }

        val options = arrayOf(
            "✓ " + context.getString(R.string.hub_calendar_rsvp_accept),
            "? " + context.getString(R.string.hub_calendar_rsvp_tentative),
            "✕ " + context.getString(R.string.hub_calendar_rsvp_decline),
        )
        showTrackedHubDialog(
            AlertDialog.Builder(context)
                .setTitle(matchedEvent.title.ifBlank { item.title })
                .setItems(options) { _, which ->
                    val status = when (which) {
                        0 -> CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED
                        1 -> CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE
                        else -> CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED
                    }
                    val updated = callbacks?.onCalendarRsvp(matchedEvent.eventId, status) == true
                    callbacks?.onMarkItemsRead(listOf(item), true)
                    if (updated) {
                        Toast.makeText(
                            context,
                            R.string.hub_toast_rsvp_updated,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
        )
    }

    private fun triggerRemoteServerSearch() {
        ensureUiScope()
        val q = searchInput.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) {
            searchInput.requestFocus()
            return
        }
        val controller = MailHubController.getInstance(context)
        if (controller.getAccounts().isEmpty()) {
            openMailAccountSetup()
            return
        }
        hideKeyboardFrom(searchInput)
        Toast.makeText(context, R.string.hub_search_remote_searching, Toast.LENGTH_SHORT).show()
        remoteSearchBtn.isEnabled = false
        remoteSearchBtn.alpha = 0.55f
        val scopedAccountId = (latestState.activeFilter as? HubFilter.MailAccount)?.accountId
        uiScope.launch {
            val found = runCatching {
                controller.searchRemoteServer(q, scopedAccountId)
            }.getOrDefault(emptyList())
            remoteSearchBtn.isEnabled = true
            remoteSearchBtn.alpha = 1f
            val msg = if (found.isNotEmpty()) {
                context.getString(R.string.hub_search_remote_found, found.size)
            } else {
                context.getString(R.string.hub_search_remote_none)
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun trackDiagonalResetHubGesture(ev: MotionEvent) {
        if (isResetHubRunning || hasOpenOverlayOrDrawer) return
        if (ev.device?.name?.contains("touch_kbd", ignoreCase = true) == true) return
        val w = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (ev.pointerCount == 1 &&
                    ev.x >= w * 0.58f &&
                    ev.y <= topInsetPx + dp(155f)
                ) {
                    resetSwipeCandidateActive = true
                    resetSwipeDownX = ev.x
                    resetSwipeDownY = ev.y
                    resetSwipeDownTimeMs = SystemClock.uptimeMillis()
                } else {
                    resetSwipeCandidateActive = false
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                resetSwipeCandidateActive = false
            }
            MotionEvent.ACTION_UP -> {
                if (!resetSwipeCandidateActive) return
                resetSwipeCandidateActive = false
                val now = SystemClock.uptimeMillis()
                val dx = ev.x - resetSwipeDownX
                val dy = ev.y - resetSwipeDownY
                if (now - resetSwipeDownTimeMs <= 750L &&
                    dx <= -dp(44f) &&
                    dy >= dp(28f)
                ) {
                    while (resetSwipeTimestamps.isNotEmpty() &&
                        now - resetSwipeTimestamps.first() > 3_000L
                    ) {
                        resetSwipeTimestamps.removeFirst()
                    }
                    resetSwipeTimestamps.addLast(now)
                    if (resetSwipeTimestamps.size >= 5) {
                        resetSwipeTimestamps.clear()
                        triggerFiveDiagonalResetHub()
                    }
                }
            }
        }
    }

    private fun triggerFiveDiagonalResetHub() {
        if (isResetHubRunning) return
        ensureUiScope()
        isResetHubRunning = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        preparingResetOverlay.visibility = VISIBLE
        preparingResetOverlay.bringToFront()
        uiScope.launch {
            try {
                callbacks?.onResetAndReloadHub()
            } finally {
                preparingResetOverlay.visibility = GONE
                isResetHubRunning = false
                Toast.makeText(context, R.string.hub_toast_reset_complete, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildMultiSelectBatchBar(): Pair<LinearLayout, TextView> {
        val barBg = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_bg)
        val borderColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_border)
        val textColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_text)
        val iconColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_icon)
        val redColor = ContextCompat.getColor(context, R.color.bb10_splat_red)

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(barBg)
            elevation = 6f * d
            isClickable = true
            visibility = GONE
        }
        val topLine = View(context).apply {
            setBackgroundColor(borderColor)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        }
        outer.addView(topLine)

        val batchBarHeightPx = dp(55.5f)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = batchBarHeightPx
        }

        fun addBatchCell(
            glyph: HubCategoryIcons.Glyph?,
            labelText: String,
            tint: Int,
            weight: Float = 1f,
            onClick: () -> Unit,
        ): TextView {
            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = createBorderlessRipple()
                setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, batchBarHeightPx, weight)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    onClick()
                }
            }
            if (glyph != null) {
                val iv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageDrawable(HubCategoryIcons.createDrawable(glyph, tint))
                    layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f)).apply {
                        bottomMargin = dp(2.5f)
                    }
                }
                cell.addView(iv)
            }
            val tv = TextView(context).apply {
                text = labelText
                setTextColor(tint)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                includeFontPadding = false
                isFallbackLineSpacing = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            cell.addView(tv)
            row.addView(cell)
            return tv
        }

        fun addVertDiv() {
            row.addView(
                View(context).apply {
                    setBackgroundColor(borderColor)
                    layoutParams = LinearLayout.LayoutParams(1, dp(32.5f))
                },
            )
        }

        addBatchCell(null, context.getString(R.string.action_cancel), textColor, 0.8f) {
            exitMultiSelectMode()
        }
        addVertDiv()
        addBatchCell(
            HubCategoryIcons.Glyph.MARK_READ,
            context.getString(R.string.hub_swipe_mark_read),
            iconColor,
        ) {
            val selectedItems = latestState.items.filter { it.id in selectedIds }
            exitMultiSelectMode()
            if (selectedItems.isNotEmpty()) {
                callbacks?.onMarkItemsRead(selectedItems, true)
            }
        }
        addVertDiv()
        addBatchCell(
            HubCategoryIcons.Glyph.MARK_UNREAD,
            context.getString(R.string.hub_swipe_mark_unread),
            iconColor,
        ) {
            val selectedItems = latestState.items.filter { it.id in selectedIds }
            exitMultiSelectMode()
            if (selectedItems.isNotEmpty()) {
                callbacks?.onMarkItemsRead(selectedItems, false)
            }
        }
        addVertDiv()
        addBatchCell(
            HubCategoryIcons.Glyph.FLAG,
            context.getString(R.string.hub_action_flag),
            redColor,
        ) {
            val selectedItems = latestState.items.filter { it.id in selectedIds }
            exitMultiSelectMode()
            if (selectedItems.isNotEmpty()) {
                val shouldFlag = selectedItems.any { !it.isFlagged }
                callbacks?.onSetItemsFlagged(selectedItems, shouldFlag)
            }
        }
        addVertDiv()
        val delTv = addBatchCell(
            HubCategoryIcons.Glyph.TRASH,
            context.getString(R.string.hub_action_delete),
            redColor,
            1.15f,
        ) {
            val selectedItems = latestState.items.filter { it.id in selectedIds }
            exitMultiSelectMode()
            if (selectedItems.isNotEmpty()) {
                callbacks?.onDeleteItems(selectedItems)
                showUndoDeleteBar()
            }
        }

        outer.addView(
            row,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, batchBarHeightPx),
        )
        return outer to delTv
    }

    private fun syncMultiSelectBatchBarState() {
        if (!multiSelectMode) {
            multiSelectBatchBar.visibility = GONE
            return
        }
        multiSelectBatchBar.visibility = VISIBLE
        val count = selectedIds.size
        val baseDel = context.getString(R.string.hub_action_delete)
        multiSelectDeleteLabel.text = if (count > 0) "$baseDel ($count)" else baseDel
    }

    private fun resolveFocusedPositionAndItem(): Pair<Int, HubItem>? {
        val focusedChild = recyclerView.focusedChild ?: return null
        val holder = recyclerView.findContainingViewHolder(focusedChild) ?: return null
        val pos = holder.bindingAdapterPosition
        val item = adapter?.getMessageAt(pos) ?: return null
        return pos to item
    }

    private fun handleCalendarPullMove(pullPx: Float) {
        if (!latestState.calendarEnabled || calendarPeekView.isExpanded) return
        val maxH = cachedPullMaxHeight.coerceAtLeast(dp(72f))
        val damped = (pullPx * 0.55f).toInt().coerceIn(0, maxH)
        calendarPeekView.setInteractiveHeight(damped)
    }

    private fun handleCalendarPullRelease(pullPx: Float) {
        if (!latestState.calendarEnabled || calendarPeekView.isExpanded) return
        val threshold = 64f * d
        if (pullPx >= threshold) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            calendarPeekView.expand(width)
        } else {
            calendarPeekView.collapse()
        }
        syncCalendarChevronIcon()
    }

    private fun hideKeyboardFrom(view: View) {
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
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

    private fun createBorderlessRipple(): Drawable {
        return RippleDrawable(ColorStateList.valueOf(0x22000000), null, null)
    }

    private fun createLightBorderlessRipple(): Drawable {
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, null)
    }

    private fun dp(value: Float): Int = (value * d).roundToInt()

    /**
     * Multi-gesture Hub timeline [RecyclerView] with deterministic gesture arbitration:
     * - Two-finger Pinch-to-Filter (`ScaleGestureDetector`) locks `MODE_PINCH` as soon as
     *   `pointerCount >= 2`, never opening `filterDrawer` or paging `ViewPager2` (Video `00:22–00:27`).
     * - Continuous Press-and-Hold forwards `ACTION_MOVE` / `ACTION_UP` / `ACTION_CANCEL` raw screen
     *   coordinates straight to [HubContextActionStripView.handleContinuousGesture] (`00:34–00:58`).
     * - Single-finger Swipe Right (`dx > 0 && adx >= ady * 1.15f`) interactively pushes open
     *   [HubFilterDrawerView] using screen `rawX` (immune to `contentColumn.translationX` shifts!).
     * - Single-finger Swipe Left (`dx < 0 && adx >= ady * 1.15f`) closes `filterDrawer` if open,
     *   otherwise releases `requestDisallowInterceptTouchEvent(false)` to `ViewPager2` Home.
     * - Sticky date header tap detection cleanly cancels child row clicks and marks prior items read.
     */
    private class HubTimelineRecyclerView(context: Context) : RecyclerView(context) {
        var canOpenLeftDrawer: () -> Boolean = { true }
        var isMultiSelectActive: () -> Boolean = { false }
        var onExitMultiSelect: (() -> Unit)? = null
        var isSystemEdgeBackEnabled: () -> Boolean = { false }
        var isLeftDrawerOpen: () -> Boolean = { false }
        var getDrawerWidthPx: () -> Int = { 1 }
        var onInteractiveDrawerDrag: ((Float) -> Unit)? = null
        var onInteractiveDrawerRelease: ((Float) -> Unit)? = null
        var onCancelInteractiveDrawer: (() -> Unit)? = null
        var onCloseOpenLeftDrawer: (() -> Unit)? = null

        var onPinchToUnread: (() -> Unit)? = null
        var onPinchToAll: (() -> Unit)? = null

        var isContextStripOpen: () -> Boolean = { false }
        var onForwardContextGesture: ((Float, Float, Int) -> Boolean)? = null

        var findStickyHeaderHit: ((Float, Float) -> Pair<Long, String>?)? = null
        var onStickyHeaderLongPressed: ((Long, String, Float, Float) -> Unit)? = null

        var canPullCalendar: () -> Boolean = { true }
        var onPullDownCalendarStart: (() -> Unit)? = null
        var onPullDownCalendar: ((Float) -> Unit)? = null
        var onPullDownCalendarRelease: ((Float) -> Unit)? = null

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val earlySlop = (touchSlop * 0.45f).coerceAtLeast(4f)
        private val edgeBackGuardPx = 30f * resources.displayMetrics.density

        private var downLocalX = 0f
        private var downLocalY = 0f
        private var downRawX = 0f
        private var downRawY = 0f
        var lastTouchRawX: Float = 0f
            private set
        var lastTouchRawY: Float = 0f
            private set
        private var drawerDragOriginRawX = 0f
        private var gestureMode = MODE_UNDECIDED
        private var currentPullPx = 0f
        private var needsSuperCancelForHold = false
        private var stickyTapCandidate: Pair<Long, String>? = null
        val activeStickyHeaderCandidate: Pair<Long, String>?
            get() = stickyTapCandidate
        private val stickyLongPressHandler = Handler(Looper.getMainLooper())
        private val stickyLongPressRunnable = Runnable {
            val hit = stickyTapCandidate ?: return@Runnable
            if ((gestureMode == MODE_UNDECIDED || gestureMode == MODE_VERTICAL_SCROLL) &&
                isTouchCurrentlyDown
            ) {
                stickyTapCandidate = null
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onStickyHeaderLongPressed?.invoke(
                    hit.first,
                    hit.second,
                    lastTouchRawX,
                    lastTouchRawY,
                )
            }
        }
        var isTouchCurrentlyDown: Boolean = false
            private set

        private var rawVelocityTracker: VelocityTracker? = null
        private var cumulativePinchScale = 1f
        private var pinchActionFired = false

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    cumulativePinchScale = 1f
                    pinchActionFired = false
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    cumulativePinchScale *= detector.scaleFactor
                    if (!pinchActionFired) {
                        if (cumulativePinchScale < PINCH_IN_UNREAD_SCALE) {
                            pinchActionFired = true
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            onPinchToUnread?.invoke()
                        } else if (cumulativePinchScale > PINCH_OUT_ALL_SCALE) {
                            pinchActionFired = true
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            onPinchToAll?.invoke()
                        }
                    }
                    return true
                }
            },
        )

        fun engagePressHoldContextMode() {
            cancelStickyLongPressTimer()
            stickyTapCandidate = null
            gestureMode = MODE_CONTEXT_HOLD
            needsSuperCancelForHold = true
            parent?.requestDisallowInterceptTouchEvent(true)
        }

        private fun cancelStickyLongPressTimer() {
            stickyLongPressHandler.removeCallbacks(stickyLongPressRunnable)
        }

        private fun isFromCapacitiveTouchKeyboard(e: MotionEvent): Boolean {
            return e.device?.name?.contains("touch_kbd", ignoreCase = true) == true
        }

        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            val action = e.actionMasked

            // 1. Active Press-and-Hold continuous slide-to-peek forwarding (protected from P26 touch_kbd)
            if (gestureMode == MODE_CONTEXT_HOLD && !isFromCapacitiveTouchKeyboard(e)) {
                lastTouchRawX = e.rawX
                lastTouchRawY = e.rawY
                parent?.requestDisallowInterceptTouchEvent(true)
                if (needsSuperCancelForHold) {
                    needsSuperCancelForHold = false
                    cancelSuperTouchStream(e)
                }
                if (isContextStripOpen()) {
                    onForwardContextGesture?.invoke(e.rawX, e.rawY, action)
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    isTouchCurrentlyDown = false
                    gestureMode = MODE_UNDECIDED
                    recycleRawVelocityTracker()
                    if (!isContextStripOpen()) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                return true
            }

            // Guard Zinwa P26 capacitive keyboard scroll ("touch_kbd") so diagonal finger flicks
            // across physical keys scroll the vertical list cleanly without pulling horizontal drawers
            // or clobbering an active touchscreen MODE_CONTEXT_HOLD / open context menu!
            if (isFromCapacitiveTouchKeyboard(e)) {
                if (gestureMode == MODE_CONTEXT_HOLD || isContextStripOpen()) {
                    return true
                }
                cancelStickyLongPressTimer()
                stickyTapCandidate = null
                gestureMode = MODE_VERTICAL_SCROLL
                parent?.requestDisallowInterceptTouchEvent(true)
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    isTouchCurrentlyDown = false
                    gestureMode = MODE_UNDECIDED
                }
                return super.dispatchTouchEvent(e)
            }

            // 2. Two-Finger Pinch-to-Filter immediately locks MODE_PINCH (fixing Video 00:22-00:27)
            if (e.pointerCount >= 2 || gestureMode == MODE_PINCH) {
                if (gestureMode != MODE_PINCH) {
                    if (gestureMode == MODE_DRAWER_RIGHT) {
                        onCancelInteractiveDrawer?.invoke()
                    } else if (gestureMode == MODE_PULL_CALENDAR) {
                        currentPullPx = 0f
                        onPullDownCalendarRelease?.invoke(0f)
                    }
                    stickyTapCandidate = null
                    cancelStickyLongPressTimer()
                    gestureMode = MODE_PINCH
                    cumulativePinchScale = 1f
                    pinchActionFired = false
                    cancelSuperTouchStream(e)
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                scaleDetector.onTouchEvent(e)
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    isTouchCurrentlyDown = false
                    gestureMode = MODE_UNDECIDED
                    recycleRawVelocityTracker()
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                return true
            }

            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    isTouchCurrentlyDown = true
                    downLocalX = e.x
                    downLocalY = e.y
                    downRawX = e.rawX
                    downRawY = e.rawY
                    lastTouchRawX = e.rawX
                    lastTouchRawY = e.rawY
                    drawerDragOriginRawX = e.rawX
                    gestureMode = MODE_UNDECIDED
                    currentPullPx = 0f
                    needsSuperCancelForHold = false
                    cancelStickyLongPressTimer()
                    stickyTapCandidate = findStickyHeaderHit?.invoke(e.x, e.y)
                    if (stickyTapCandidate != null) {
                        stickyLongPressHandler.postDelayed(
                            stickyLongPressRunnable,
                            ViewConfiguration.getLongPressTimeout().toLong(),
                        )
                    }
                    resetRawVelocityTracker(e)
                    scaleDetector.onTouchEvent(e)
                    parent?.requestDisallowInterceptTouchEvent(true)
                }

                MotionEvent.ACTION_MOVE -> {
                    lastTouchRawX = e.rawX
                    lastTouchRawY = e.rawY
                    trackRawVelocity(e)
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    val adx = abs(dx)
                    val ady = abs(dy)

                    if (stickyTapCandidate != null && (adx > touchSlop || ady > touchSlop)) {
                        cancelStickyLongPressTimer()
                        stickyTapCandidate = null
                    }

                    if (gestureMode == MODE_UNDECIDED && (adx > earlySlop || ady > earlySlop)) {
                        val screenW = resources.displayMetrics.widthPixels.toFloat()
                        val startedInSystemBackBezel = isSystemEdgeBackEnabled() &&
                            (downRawX <= edgeBackGuardPx || downRawX >= screenW - edgeBackGuardPx)
                        when {
                            startedInSystemBackBezel && adx >= ady * HORIZONTAL_DOMINANCE_RATIO -> {
                                // Yield bezel horizontal swipes cleanly to SystemUI EdgeBackGestureHandler
                                // so neither filterDrawer nor ViewPager2 twitches before pointer pilfering.
                                stickyTapCandidate = null
                                gestureMode = MODE_VERTICAL_SCROLL
                                parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            dx > 0f && adx >= ady * HORIZONTAL_DOMINANCE_RATIO && isMultiSelectActive() -> {
                                stickyTapCandidate = null
                                gestureMode = MODE_MULTISELECT_BACK
                                parent?.requestDisallowInterceptTouchEvent(true)
                                cancelSuperTouchStream(e)
                            }
                            dx > 0f && adx >= ady * HORIZONTAL_DOMINANCE_RATIO && canOpenLeftDrawer() -> {
                                stickyTapCandidate = null
                                gestureMode = MODE_DRAWER_RIGHT
                                drawerDragOriginRawX = e.rawX
                                parent?.requestDisallowInterceptTouchEvent(true)
                                cancelSuperTouchStream(e)
                            }
                            dx < 0f && adx >= ady * HORIZONTAL_DOMINANCE_RATIO -> {
                                stickyTapCandidate = null
                                if (isLeftDrawerOpen()) {
                                    gestureMode = MODE_CLOSE_DRAWER_LEFT
                                    parent?.requestDisallowInterceptTouchEvent(true)
                                    cancelSuperTouchStream(e)
                                    onCloseOpenLeftDrawer?.invoke()
                                } else if (isMultiSelectActive()) {
                                    // Keep touch inside Hub while in Multi-Select so stray left
                                    // drags never page away to Home; edge-back or swipe-right exits.
                                    gestureMode = MODE_VERTICAL_SCROLL
                                    parent?.requestDisallowInterceptTouchEvent(true)
                                } else {
                                    gestureMode = MODE_PAGER_LEFT
                                    parent?.requestDisallowInterceptTouchEvent(false)
                                }
                            }
                            dy > 0f && !canScrollVertically(-1) && canPullCalendar() -> {
                                stickyTapCandidate = null
                                gestureMode = MODE_PULL_CALENDAR
                                parent?.requestDisallowInterceptTouchEvent(true)
                                onPullDownCalendarStart?.invoke()
                            }
                            else -> {
                                gestureMode = MODE_VERTICAL_SCROLL
                                parent?.requestDisallowInterceptTouchEvent(true)
                            }
                        }
                    }

                    if (gestureMode == MODE_DRAWER_RIGHT) {
                        val drawerW = getDrawerWidthPx().coerceAtLeast(1).toFloat()
                        val dragPx = (e.rawX - drawerDragOriginRawX).coerceAtLeast(0f)
                        onInteractiveDrawerDrag?.invoke((dragPx / drawerW).coerceIn(0f, 1f))
                        return true
                    }
                    if (gestureMode == MODE_CLOSE_DRAWER_LEFT || gestureMode == MODE_MULTISELECT_BACK) {
                        return true
                    }
                }

                MotionEvent.ACTION_UP -> {
                    lastTouchRawX = e.rawX
                    lastTouchRawY = e.rawY
                    isTouchCurrentlyDown = false
                    cancelStickyLongPressTimer()
                    trackRawVelocity(e)
                    stickyTapCandidate = null

                    if (gestureMode == MODE_MULTISELECT_BACK) {
                        rawVelocityTracker?.computeCurrentVelocity(1000)
                        val vx = rawVelocityTracker?.xVelocity ?: 0f
                        val totalDx = e.rawX - downRawX
                        recycleRawVelocityTracker()
                        gestureMode = MODE_UNDECIDED
                        parent?.requestDisallowInterceptTouchEvent(false)
                        if (totalDx > 48f * resources.displayMetrics.density ||
                            vx > 480f * resources.displayMetrics.density
                        ) {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            onExitMultiSelect?.invoke()
                        }
                        return true
                    }
                    if (gestureMode == MODE_DRAWER_RIGHT) {
                        rawVelocityTracker?.computeCurrentVelocity(1000)
                        val vx = rawVelocityTracker?.xVelocity ?: 0f
                        recycleRawVelocityTracker()
                        gestureMode = MODE_UNDECIDED
                        onInteractiveDrawerRelease?.invoke(vx)
                        return true
                    }
                    if (gestureMode == MODE_CLOSE_DRAWER_LEFT) {
                        recycleRawVelocityTracker()
                        gestureMode = MODE_UNDECIDED
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return true
                    }

                    recycleRawVelocityTracker()
                    parent?.requestDisallowInterceptTouchEvent(false)
                }

                MotionEvent.ACTION_CANCEL -> {
                    isTouchCurrentlyDown = false
                    cancelStickyLongPressTimer()
                    stickyTapCandidate = null
                    recycleRawVelocityTracker()
                    if (gestureMode == MODE_DRAWER_RIGHT) {
                        gestureMode = MODE_UNDECIDED
                        onInteractiveDrawerRelease?.invoke(0f)
                        return true
                    }
                    if (gestureMode == MODE_CLOSE_DRAWER_LEFT || gestureMode == MODE_MULTISELECT_BACK) {
                        gestureMode = MODE_UNDECIDED
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return true
                    }
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.dispatchTouchEvent(e)
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            if (gestureMode == MODE_PAGER_LEFT) {
                return false
            }
            if (gestureMode == MODE_PULL_CALENDAR) {
                return true
            }
            return super.onInterceptTouchEvent(e)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (gestureMode == MODE_PAGER_LEFT) {
                return false
            }
            if (gestureMode == MODE_PULL_CALENDAR) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        currentPullPx = (e.rawY - downRawY).coerceAtLeast(0f)
                        onPullDownCalendar?.invoke(currentPullPx)
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val released = currentPullPx
                        gestureMode = MODE_UNDECIDED
                        currentPullPx = 0f
                        parent?.requestDisallowInterceptTouchEvent(false)
                        onPullDownCalendarRelease?.invoke(released)
                        return true
                    }
                }
            }
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                gestureMode = MODE_UNDECIDED
            }
            return super.onTouchEvent(e)
        }

        private fun cancelSuperTouchStream(source: MotionEvent) {
            val now = SystemClock.uptimeMillis()
            val cancelEv = MotionEvent.obtain(
                source.downTime,
                now,
                MotionEvent.ACTION_CANCEL,
                downLocalX,
                downLocalY,
                0,
            )
            super.dispatchTouchEvent(cancelEv)
            cancelEv.recycle()
        }

        private fun resetRawVelocityTracker(ev: MotionEvent) {
            rawVelocityTracker?.clear() ?: run {
                rawVelocityTracker = VelocityTracker.obtain()
            }
            trackRawVelocity(ev)
        }

        private fun trackRawVelocity(ev: MotionEvent) {
            val tracker = rawVelocityTracker ?: return
            val rawEv = MotionEvent.obtain(
                ev.downTime,
                ev.eventTime,
                ev.actionMasked,
                ev.rawX,
                ev.rawY,
                ev.metaState,
            )
            tracker.addMovement(rawEv)
            rawEv.recycle()
        }

        private fun recycleRawVelocityTracker() {
            rawVelocityTracker?.recycle()
            rawVelocityTracker = null
        }

        companion object {
            private const val MODE_UNDECIDED = 0
            private const val MODE_PAGER_LEFT = 1
            private const val MODE_DRAWER_RIGHT = 2
            private const val MODE_CLOSE_DRAWER_LEFT = 3
            private const val MODE_VERTICAL_SCROLL = 4
            private const val MODE_PULL_CALENDAR = 5
            private const val MODE_PINCH = 6
            private const val MODE_CONTEXT_HOLD = 7
            private const val MODE_MULTISELECT_BACK = 8

            private const val HORIZONTAL_DOMINANCE_RATIO = 1.15f
            private const val PINCH_IN_UNREAD_SCALE = 0.82f
            private const val PINCH_OUT_ALL_SCALE = 1.20f
        }
    }

    companion object {
        private const val UNDO_BAR_DURATION_MS = 4500L
        private const val POST_RETURN_ACTIONS_HOLD_MS = 3000L
        private const val EXTERNAL_OPEN_PAUSE_TIMEOUT_MS = 2500L
        private const val COLOR_UNDO_BAR_BG = 0xFF262626.toInt()
        private const val COLOR_UNDO_BAR_BORDER = 0xFF3A3A3A.toInt()
        private const val COLOR_UNDO_BAR_DIVIDER = 0xFF444444.toInt()
    }
}
