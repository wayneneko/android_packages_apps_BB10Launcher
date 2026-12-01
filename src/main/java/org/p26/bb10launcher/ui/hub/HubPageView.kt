/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCalendarEvent
import org.p26.bb10launcher.hub.HubFilter
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubUiState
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
        fun onDeleteItem(item: HubItem)
        fun onDeleteItems(items: List<HubItem>)
        fun onUndoDelete()
        fun onMarkAllRead(currentFilterOnly: Boolean)
        fun onMarkPriorRead(cutoffTimestampMs: Long)
        fun onDrawerOpenedSeen()
        fun onSearchQueryChanged(query: String)
        fun onComposeClicked()
        fun onSendInlineReply(item: HubItem, replyText: String): Boolean
        fun onCallNumber(number: String?)
        fun onSendSms(number: String?)
        fun onContactAction(item: HubItem, viewExisting: Boolean)
        fun onMutePackage(packageName: String, appName: String)
        fun onCopyText(label: String, text: String)
        fun onCalendarEventClicked(event: HubCalendarEvent)
        fun onEnableNotificationAccess()
        fun onRequestMissingPermissions(permissions: List<String>)
        fun onSyncNow()
        fun onOpenHubSettings()
        fun onBackTargetStateChanged() = Unit
    }

    private val d = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())

    private val contentColumn: LinearLayout
    private val statusBarSpacer: View
    private val header: LinearLayout
    private val titleText: TextView
    private val calendarBtn: ImageButton
    private val headerActionDivider: View
    private val triageBtn: ImageButton

    private val searchBar: LinearLayout
    private val searchInput: AppCompatEditText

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
    private val pushDimView: View

    private val filterDrawer: HubFilterDrawerView
    private val overflowDrawer: HubOverflowDrawerView
    private val contextStrip: HubContextActionStripView
    private val itemDetailView: HubItemDetailView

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

    // Preserves live RemoteInput handle while Instant Reply is open, persisting read state on close
    private var pendingMarkReadOnReplyClose: HubItem? = null
    private val locallyReadOverlayIds = HashSet<String>()

    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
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
            minimumHeight = dp(48f)
            setPadding(dp(14f), dp(8f), dp(6f), dp(8f))
        }

        titleText = TextView(context).apply {
            text = context.getString(R.string.page_hub_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_header_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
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
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(9f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f))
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
            layoutParams = LinearLayout.LayoutParams(max(1, dp(1f)), dp(22f)).apply {
                marginStart = dp(2f)
                marginEnd = dp(2f)
            }
        }

        triageBtn = ImageButton(context).apply {
            contentDescription = context.getString(R.string.cd_hub_triage)
            background = createBorderlessRipple()
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(9f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(42f), dp(40f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                setTriageModeEnabled(!triageMode)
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
                LinearLayout.LayoutParams.WRAP_CONTENT,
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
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
        }
        val searchCloseBtn = TextView(context).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }
        bannerActionBtn = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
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
                if (latestState.activeFilter != HubFilter.Unread) {
                    callbacks?.onFilterChanged(HubFilter.Unread)
                    Toast.makeText(
                        context,
                        R.string.hub_toast_pinch_unread,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            onPinchToAll = {
                if (latestState.activeFilter != HubFilter.All) {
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
            onStickyHeaderTapped = { cutoffTs, _ ->
                callbacks?.onMarkPriorRead(cutoffTs)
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
                    override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        emptySubtitleView = TextView(context).apply {
            text = context.getString(R.string.hub_empty_subtitle)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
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
                    if (instantReplyOverlay.isShowing) instantReplyOverlay.close()
                    if (overflowDrawer.isOpen) overflowDrawer.close()
                    if (contextStrip.isOpen) contextStrip.close()
                    if (filterDrawer.isOpen) filterDrawer.close() else filterDrawer.open()
                }

                override fun onPriorityClicked() {
                    val nextFilter = if (latestState.activeFilter == HubFilter.Priority) {
                        HubFilter.All
                    } else {
                        HubFilter.Priority
                    }
                    callbacks?.onFilterChanged(nextFilter)
                }

                override fun onComposeClicked() {
                    callbacks?.onComposeClicked()
                }

                override fun onSearchClicked() {
                    if (isSearchOpen) closeSearchBar() else openSearchBar()
                }

                override fun onOverflowClicked() {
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
                exitMultiSelectMode()
                callbacks?.onFilterChanged(filter)
            }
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

        // 12. Right-Edge Press-and-Hold Continuous Slide-to-Peek Context Strip (Video 00:34-00:58)
        contextStrip = HubContextActionStripView(context).apply {
            onDismissed = {
                adapter?.setHighlightedItemId(null)
                notifyBackTargetStateChanged()
            }
            onActionTriggered = { item, action ->
                handleContextStripAction(item, action)
            }
        }
        addView(contextStrip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 13. Full-Screen Slide-In BB10 Notification & Message Detail Viewer
        itemDetailView = HubItemDetailView(context).apply {
            callbacks = object : HubItemDetailView.Callbacks {
                override fun onOpenTargetApp(item: HubItem) {
                    this@HubPageView.callbacks?.onOpenTargetAppExplicitly(item)
                }

                override fun onReply(item: HubItem) {
                    close()
                    openInstantReply(item)
                }

                override fun onCopyText(label: String, text: String) {
                    this@HubPageView.callbacks?.onCopyText(label, text)
                }

                override fun onDelete(item: HubItem) {
                    this@HubPageView.callbacks?.onDeleteItem(item)
                    showUndoDeleteBar()
                }

                override fun onClosed() {
                    notifyBackTargetStateChanged()
                }
            }
        }
        addView(itemDetailView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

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
                        if (multiSelectMode) {
                            toggleItemMultiSelected(item.id)
                        } else {
                            callbacks?.onItemClicked(item)
                        }
                    }

                    override fun onItemLongPressStarted(item: HubItem, rawY: Float) {
                        if (multiSelectMode) {
                            toggleItemMultiSelected(item.id)
                            return
                        }
                        if (!recyclerView.isTouchCurrentlyDown) {
                            return
                        }
                        closeTransientPopupsExcept(keepDrawer = false)
                        adapter?.setHighlightedItemId(item.id)
                        contextStrip.showForItem(item, rawY)
                        contextStrip.requestFocus()
                        recyclerView.engagePressHoldContextMode()
                        notifyBackTargetStateChanged()
                    }

                    override fun onInlineReplyOrOtpClicked(item: HubItem) {
                        if (item.canInlineReply) {
                            openInstantReply(item)
                        } else {
                            val otp = item.otpCode?.takeIf { it.isNotEmpty() } ?: return
                            val copyRes = if (item.isPickupCode) {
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

                    override fun onInlineDeleteClicked(item: HubItem) {
                        callbacks?.onDeleteItem(item)
                        showUndoDeleteBar()
                    }

                    override fun onDateHeaderClicked(cutoffTimestampMs: Long, label: String) {
                        if (!multiSelectMode && cutoffTimestampMs > 0L) {
                            callbacks?.onMarkPriorRead(cutoffTimestampMs)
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
        adapter?.refreshRelativeTimestamps()
        notifyBackTargetStateChanged()
    }

    fun refreshIcons() {
        adapter?.refreshIcons()
        iconLoader?.let { filterDrawer.bind(latestState, it) }
    }

    fun onHubPageHidden() {
        if (instantReplyOverlay.isShowing) instantReplyOverlay.close()
        if (itemDetailView.isShowing) itemDetailView.close()
        if (contextStrip.isOpen) contextStrip.close()
        if (overflowDrawer.isOpen) overflowDrawer.close()
        if (filterDrawer.isOpen) filterDrawer.close()
        if (isSearchOpen) closeSearchBar()
        if (multiSelectMode) exitMultiSelectMode()
        notifyBackTargetStateChanged()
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
        closeTransientPopupsExcept(keepDrawer = false)
        itemDetailView.showItem(item, canOpenExternal, loader)
        notifyBackTargetStateChanged()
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

    val isFilterDrawerOpen: Boolean
        get() = filterDrawer.isOpen

    val isContextStripOpen: Boolean
        get() = contextStrip.isOpen

    val hasOpenOverlayOrDrawer: Boolean
        get() = instantReplyOverlay.isShowing ||
            itemDetailView.isShowing ||
            contextStrip.isOpen ||
            overflowDrawer.isOpen ||
            filterDrawer.isOpen ||
            filterDrawer.currentOpenFraction > 0.001f ||
            isSearchOpen ||
            multiSelectMode

    val hasActiveBackTarget: Boolean
        get() = instantReplyOverlay.isShowing ||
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
        // Prepare active secondary sheet for live edge-back progression if applicable
    }

    fun onPredictiveBackProgressed(
        progress: Float,
        @Suppress("UNUSED_PARAMETER") swipeEdge: Int,
    ) {
        when {
            instantReplyOverlay.isShowing -> instantReplyOverlay.onPredictiveBackProgressed(progress)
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
            instantReplyOverlay.isShowing -> instantReplyOverlay.onPredictiveBackCancelled()
            itemDetailView.isShowing -> itemDetailView.onPredictiveBackCancelled()
            contextStrip.isOpen -> contextStrip.onPredictiveBackCancelled()
            overflowDrawer.isOpen -> overflowDrawer.onPredictiveBackCancelled()
            filterDrawer.isOpen -> filterDrawer.open()
        }
    }

    /**
     * Handles Zinwa P26 physical QWERTY single-key shortcuts on BlackBerry Hub when no [EditText]
     * has active input focus (`Esc` always closes the top-most open Hub layer).
     */
    fun handleKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false

        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            return closeTopMostLayer(includeCalendarPeek = true)
        }

        val focused = rootView?.findFocus() ?: findFocus()
        if (focused is EditText || instantReplyOverlay.isShowing) {
            return false
        }
        if (itemDetailView.isShowing || contextStrip.isOpen) {
            return false
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_T -> {
                if (overflowDrawer.isOpen) overflowDrawer.close()
                if (filterDrawer.isOpen) filterDrawer.close()
                scrollToTop()
                true
            }
            KeyEvent.KEYCODE_B -> {
                if (overflowDrawer.isOpen) overflowDrawer.close()
                if (filterDrawer.isOpen) filterDrawer.close()
                scrollToBottom()
                true
            }
            KeyEvent.KEYCODE_U -> {
                if (overflowDrawer.isOpen) overflowDrawer.close()
                if (filterDrawer.isOpen) filterDrawer.close()
                scrollToNextUnread()
                true
            }
            KeyEvent.KEYCODE_R -> {
                if (overflowDrawer.isOpen) overflowDrawer.close()
                if (filterDrawer.isOpen) filterDrawer.close()
                val focusedItem = resolveFocusedMessageItem()
                if (focusedItem != null && !focusedItem.isRead) {
                    callbacks?.onMarkItemsRead(listOf(focusedItem), true)
                } else {
                    callbacks?.onMarkAllRead(
                        currentFilterOnly = latestState.activeFilter != HubFilter.All,
                    )
                }
                true
            }
            KeyEvent.KEYCODE_C -> {
                if (overflowDrawer.isOpen) overflowDrawer.close()
                if (filterDrawer.isOpen) filterDrawer.close()
                callbacks?.onComposeClicked()
                true
            }
            KeyEvent.KEYCODE_S -> {
                if (overflowDrawer.isOpen) overflowDrawer.close()
                if (filterDrawer.isOpen) filterDrawer.close()
                openSearchBar()
                true
            }
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_FORWARD_DEL,
            -> {
                val (focusedPos, focusedItem) = resolveFocusedPositionAndItem() ?: return false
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
            else -> false
        }
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int, imeBottomInset: Int = imeBottomInsetPx) {
        topInsetPx = topInset.coerceAtLeast(0)
        bottomInsetPx = bottomInset.coerceAtLeast(0)
        imeBottomInsetPx = imeBottomInset.coerceAtLeast(0)

        statusBarSpacer.layoutParams = statusBarSpacer.layoutParams.apply {
            height = topInsetPx
        }
        header.setPadding(dp(14f), dp(8f), dp(6f), dp(8f))

        val effectiveBottom = max(bottomInsetPx, imeBottomInsetPx)
        bottomActionBar.applyBottomInset(effectiveBottom)
        filterDrawer.applySystemInsets(topInsetPx, bottomInsetPx)
        overflowDrawer.applySystemInsets(topInsetPx, bottomInsetPx)
        contextStrip.applySystemInsets(topInsetPx, effectiveBottom)
        instantReplyOverlay.applySystemInsets(topInsetPx, bottomInsetPx, imeBottomInsetPx)
        itemDetailView.applySystemInsets(topInsetPx, bottomInsetPx)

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
        super.onDetachedFromWindow()
    }

    private fun closeTopMostLayer(includeCalendarPeek: Boolean): Boolean {
        if (instantReplyOverlay.isShowing) {
            instantReplyOverlay.close()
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
            HubContextActionStripView.ContextAction.InlineReply -> {
                openInstantReply(item)
            }
            is HubContextActionStripView.ContextAction.CopyOtp -> {
                val copyRes = if (item.isPickupCode) {
                    R.string.hub_context_copy_pickup
                } else {
                    R.string.hub_context_copy_otp
                }
                callbacks?.onCopyText(
                    context.getString(copyRes, action.code),
                    action.code,
                )
            }
            HubContextActionStripView.ContextAction.CallNumber -> {
                callbacks?.onCallNumber(item.contactAddress)
            }
            HubContextActionStripView.ContextAction.SendSms -> {
                callbacks?.onSendSms(item.contactAddress)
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
        adapter?.submitHubItems(context, items, latestState.searchHighlights)
        recyclerView.invalidateItemDecorations()
    }

    private fun setTriageModeEnabled(enabled: Boolean) {
        if (triageMode == enabled) return
        triageMode = enabled
        syncTriageIcon()
        adapter?.setTriageMode(enabled)
    }

    private fun enterMultiSelectMode(preselectedItem: HubItem?) {
        multiSelectMode = true
        selectedIds.clear()
        if (preselectedItem != null) {
            selectedIds.add(preselectedItem.id)
        }
        adapter?.setMultiSelectState(true, selectedIds)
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
        syncHeaderTitle()
        syncBottomBarState()
        notifyBackTargetStateChanged()
    }

    private fun openSearchBar() {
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
                HubFilter.Notifications -> context.getString(R.string.hub_filter_notifications)
                HubFilter.Sms -> context.getString(R.string.hub_filter_sms)
                HubFilter.Calls -> context.getString(R.string.hub_filter_calls)
                HubFilter.Bluetooth -> context.getString(R.string.hub_filter_bluetooth)
                is HubFilter.ByPackage -> f.appName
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
            if (triageMode) R.color.bb10_accent else R.color.bb10_hub_header_icon,
        )
        triageBtn.setImageDrawable(
            HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.TRIAGE_TOGGLE, tint),
        )
    }

    private fun syncBottomBarState() {
        val compact = imeBottomInsetPx > 0 || instantReplyOverlay.isShowing || isSearchOpen
        bottomActionBar.setMultiSelectMode(multiSelectMode, selectedIds.size)
        bottomActionBar.setCompactMode(compact)

        val effectiveBottom = max(bottomInsetPx, imeBottomInsetPx)
        val listBottomPad = if (compact && !multiSelectMode) {
            effectiveBottom + dp(50f)
        } else {
            bottomActionBar.barStripHeightPx + effectiveBottom + dp(18f)
        }
        recyclerView.setPadding(0, 0, 0, listBottomPad)
        emptyStateView.setPadding(dp(32f), dp(32f), dp(32f), listBottomPad)
        updateUndoBarBottomMargin()
    }

    private fun updateUndoBarBottomMargin() {
        val effectiveBottom = max(bottomInsetPx, imeBottomInsetPx)
        val compact = imeBottomInsetPx > 0 || instantReplyOverlay.isShowing || isSearchOpen
        val barTopClearance = when {
            multiSelectMode -> bottomActionBar.barStripHeightPx + effectiveBottom + dp(8f)
            compact -> effectiveBottom + dp(48f)
            else -> bottomActionBar.barStripHeightPx + bottomActionBar.topOverhangPx + effectiveBottom + dp(6f)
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
        var onStickyHeaderTapped: ((Long, String) -> Unit)? = null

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
        private var drawerDragOriginRawX = 0f
        private var gestureMode = MODE_UNDECIDED
        private var currentPullPx = 0f
        private var needsSuperCancelForHold = false
        private var stickyTapCandidate: Pair<Long, String>? = null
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
            stickyTapCandidate = null
            gestureMode = MODE_CONTEXT_HOLD
            needsSuperCancelForHold = true
            parent?.requestDisallowInterceptTouchEvent(true)
        }

        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            val action = e.actionMasked

            // 1. Active Press-and-Hold continuous slide-to-peek forwarding (Video 00:34-00:58)
            if (gestureMode == MODE_CONTEXT_HOLD) {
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
                    drawerDragOriginRawX = e.rawX
                    gestureMode = MODE_UNDECIDED
                    currentPullPx = 0f
                    needsSuperCancelForHold = false
                    stickyTapCandidate = findStickyHeaderHit?.invoke(e.x, e.y)
                    resetRawVelocityTracker(e)
                    scaleDetector.onTouchEvent(e)
                    parent?.requestDisallowInterceptTouchEvent(true)
                }

                MotionEvent.ACTION_MOVE -> {
                    trackRawVelocity(e)
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    val adx = abs(dx)
                    val ady = abs(dy)

                    if (stickyTapCandidate != null && (adx > touchSlop || ady > touchSlop)) {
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
                    isTouchCurrentlyDown = false
                    trackRawVelocity(e)
                    val hitSticky = stickyTapCandidate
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
                    if (hitSticky != null && gestureMode == MODE_UNDECIDED) {
                        recycleRawVelocityTracker()
                        cancelSuperTouchStream(e)
                        parent?.requestDisallowInterceptTouchEvent(false)
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onStickyHeaderTapped?.invoke(hitSticky.first, hitSticky.second)
                        return true
                    }

                    recycleRawVelocityTracker()
                    parent?.requestDisallowInterceptTouchEvent(false)
                }

                MotionEvent.ACTION_CANCEL -> {
                    isTouchCurrentlyDown = false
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
        private const val COLOR_UNDO_BAR_BG = 0xFF262626.toInt()
        private const val COLOR_UNDO_BAR_BORDER = 0xFF3A3A3A.toInt()
        private const val COLOR_UNDO_BAR_DIVIDER = 0xFF444444.toInt()
    }
}
