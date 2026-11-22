/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCalendarEvent
import org.p26.bb10launcher.hub.HubFilter
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubUiState
import org.p26.bb10launcher.util.IconLoader
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Page 0 (left of Active Frames): Full native BlackBerry 10 Hub surface.
 *
 * Features:
 * - Authentic BB10 header bar with slide-in left Accounts & Views drawer, filter-scoped unread pill,
 *   calendar peek button, mark-all-read action, and overflow menu.
 * - Quick filter chip strip (All / Unread / Notifications / SMS / Calls / Active App).
 * - Signature BB10 pull-down upcoming calendar schedule peek at the top of the list.
 * - Direction-locked timeline RecyclerView (`dispatchTouchEvent` early disambiguation):
 *     * Left swipe seamlessly hands off to ViewPager2 to glide back to Active Frames.
 *     * Right swipe stays claimed for ItemTouchHelper two-stage BB10 row action (Cerulean = Toggle
 *       Read, Deep Crimson = Delete with Undo bar), tracked cleanly per ViewHolder.
 * - Inline RemoteInput quick-reply bar supporting both P26 hardware keyboard & touch IME.
 * - Preserves the BB10 Flow curtain-reveal depth veil & leftward peel shadow cast by Home.
 */
class HubPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Callbacks {
        fun onFilterChanged(filter: HubFilter)
        fun onItemClicked(item: HubItem)
        fun onItemLongClicked(item: HubItem)
        fun onToggleRead(item: HubItem)
        fun onDeleteItem(item: HubItem)
        fun onUndoDelete()
        fun onMarkAllRead(currentFilterOnly: Boolean)
        fun onSendInlineReply(item: HubItem, replyText: String): Boolean
        fun onCalendarEventClicked(event: HubCalendarEvent)
        fun onEnableNotificationAccess()
        fun onRequestMissingPermissions(permissions: List<String>)
        fun onSyncNow()
        fun onOpenHubSettings()
    }

    private val d = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())

    private val contentColumn: LinearLayout
    private val header: LinearLayout
    private val titleText: TextView
    private val headerUnreadPill: TextView
    private val calendarBtn: ImageButton
    private val markAllReadBtn: ImageButton
    private val moreBtn: ImageButton

    private val statusBanner: LinearLayout
    private val bannerText: TextView
    private val bannerActionBtn: TextView

    private val chipScroll: HorizontalScrollView
    private val chipContainer: LinearLayout
    private val calendarPeekView: HubCalendarPeekView
    private val timelineContainer: FrameLayout
    private val recyclerView: HubTimelineRecyclerView
    private val emptyStateView: LinearLayout
    private val emptyTitleView: TextView
    private val emptySubtitleView: TextView

    private val replyOverlayBar: LinearLayout
    private val replyTargetLabel: TextView
    private val replyInput: EditText
    private val replySendBtn: ImageButton

    private val undoBar: LinearLayout
    private val undoBtn: TextView

    private val filterDrawer: HubFilterDrawerView

    private var iconLoader: IconLoader? = null
    private var callbacks: Callbacks? = null
    private var adapter: HubTimelineAdapter? = null
    private var latestState: HubUiState = HubUiState()
    private var lastChipSignature: String = ""
    private var activeReplyItem: HubItem? = null
    private var cachedPullMaxHeight: Int = 0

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

        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        addView(contentColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 1. Header bar
        header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            setPadding((6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt())
        }

        val drawerBtn = makeHeaderIconButton(R.drawable.ic_hub_menu, R.string.cd_hub_drawer) {
            filterDrawer.open()
        }
        val hubIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_hub_large)
            layoutParams = LinearLayout.LayoutParams((22 * d).toInt(), (22 * d).toInt()).apply {
                marginStart = (2 * d).toInt()
                marginEnd = (8 * d).toInt()
            }
        }
        titleText = TextView(context).apply {
            text = context.getString(R.string.page_hub_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            textSize = 17f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { filterDrawer.open() }
        }
        headerUnreadPill = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_hub_unread_badge)
            setPadding((7 * d).toInt(), (1.5f * d).toInt(), (7 * d).toInt(), (1.5f * d).toInt())
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = (4 * d).toInt()
            }
        }
        calendarBtn = makeHeaderIconButton(R.drawable.ic_hub_calendar, R.string.cd_hub_calendar) {
            if (latestState.calendarEnabled) {
                calendarPeekView.toggle(width)
            }
        }
        markAllReadBtn = makeHeaderIconButton(R.drawable.ic_hub_mark_all_read, R.string.cd_hub_mark_all_read) {
            callbacks?.onMarkAllRead(currentFilterOnly = latestState.activeFilter != HubFilter.All)
        }
        moreBtn = makeHeaderIconButton(R.drawable.ic_hub_more, R.string.cd_hub_more) {
            showOverflowMenu(it)
        }

        header.addView(drawerBtn)
        header.addView(hubIcon)
        header.addView(titleText)
        header.addView(headerUnreadPill)
        header.addView(calendarBtn)
        header.addView(markAllReadBtn)
        header.addView(moreBtn)
        contentColumn.addView(
            header,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        // 2. Signature 2dp BB10 cerulean hairline
        val accentLine = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_accent))
        }
        contentColumn.addView(
            accentLine,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (2 * d).toInt()),
        )

        // 3. Optional permission / notification-access banner (hidden when healthy)
        statusBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_hub_banner)
            setPadding((12 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            visibility = GONE
        }
        bannerText = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * d).toInt()
            }
        }
        bannerActionBtn = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_hub_chip_active)
            setPadding((12 * d).toInt(), (5 * d).toInt(), (12 * d).toInt(), (5 * d).toInt())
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
                setMargins((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (2 * d).toInt())
            },
        )

        // 4. Quick filter chip strip
        chipScroll = DirectionSafeHorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
        }
        chipContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * d).toInt(), (7 * d).toInt(), (10 * d).toInt(), (7 * d).toInt())
        }
        chipScroll.addView(
            chipContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        contentColumn.addView(
            chipScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        val chipDivider = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_divider))
        }
        contentColumn.addView(
            chipDivider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, d.toInt())),
        )

        // 5. Signature BB10 pull-down calendar peek panel
        calendarPeekView = HubCalendarPeekView(context).apply {
            onEventClicked = { event -> callbacks?.onCalendarEventClicked(event) }
        }
        contentColumn.addView(
            calendarPeekView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0),
        )

        // 6. Main Hub timeline RecyclerView + empty state
        timelineContainer = FrameLayout(context)
        recyclerView = HubTimelineRecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            clipToPadding = false
            overScrollMode = OVER_SCROLL_NEVER
            itemAnimator = DefaultItemAnimator().apply {
                supportsChangeAnimations = false
            }
            canPullCalendar = { latestState.calendarEnabled && !calendarPeekView.isExpanded }
            onPullDownCalendarStart = {
                cachedPullMaxHeight = calendarPeekView.measureTargetHeight(width).coerceAtLeast((72 * d).toInt())
            }
            onPullDownCalendar = { pullPx -> handleCalendarPullMove(pullPx) }
            onPullDownCalendarRelease = { pullPx -> handleCalendarPullRelease(pullPx) }
        }
        timelineContainer.addView(
            recyclerView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        emptyStateView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((32 * d).toInt(), (32 * d).toInt(), (32 * d).toInt(), (32 * d).toInt())
            visibility = GONE
        }
        val emptyIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_hub_large)
            alpha = 0.55f
            layoutParams = LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()).apply {
                bottomMargin = (12 * d).toInt()
            }
        }
        emptyTitleView = TextView(context).apply {
            text = context.getString(R.string.hub_empty_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        emptySubtitleView = TextView(context).apply {
            text = context.getString(R.string.hub_empty_subtitle)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, (6 * d).toInt(), 0, 0)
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

        // 7. Inline Quick Reply Bar (bottom docked, IME-aware)
        replyOverlayBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            elevation = 8f * d
            visibility = GONE
            isClickable = true
        }
        val replyTopBorder = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_accent))
        }
        replyOverlayBar.addView(
            replyTopBorder,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (2 * d).toInt()),
        )

        val replyHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (2 * d).toInt())
        }
        replyTargetLabel = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.bb10_accent))
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val replyCancelBtn = TextView(context).apply {
            text = context.getString(R.string.action_cancel)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            textSize = 12f
            setPadding((10 * d).toInt(), (4 * d).toInt(), (6 * d).toInt(), (4 * d).toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener { closeInlineReply() }
        }
        replyHeaderRow.addView(replyTargetLabel)
        replyHeaderRow.addView(replyCancelBtn)
        replyOverlayBar.addView(replyHeaderRow)

        val replyInputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * d).toInt(), (2 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
        }
        replyInput = EditText(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            textSize = 14f
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * d).toInt()
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitInlineReply()
                    true
                } else {
                    false
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ENTER &&
                    event.action == KeyEvent.ACTION_DOWN &&
                    !event.isShiftPressed
                ) {
                    submitInlineReply()
                    true
                } else {
                    false
                }
            }
        }
        replySendBtn = ImageButton(context).apply {
            setImageResource(R.drawable.ic_hub_send)
            setBackgroundResource(R.drawable.bg_hub_chip_active)
            contentDescription = context.getString(R.string.cd_hub_send_reply)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = (9 * d).toInt()
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams((40 * d).toInt(), (40 * d).toInt())
            setOnClickListener { submitInlineReply() }
        }
        replyInputRow.addView(replyInput)
        replyInputRow.addView(replySendBtn)
        replyOverlayBar.addView(replyInputRow)

        addView(
            replyOverlayBar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )

        // 8. Undo bar (clickable so taps never leak through to rows behind it)
        undoBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_hub_undo_bar)
            setPadding((14 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            elevation = 6f * d
            isClickable = true
            isFocusable = true
            visibility = GONE
        }
        val undoText = TextView(context).apply {
            text = context.getString(R.string.hub_deleted_toast)
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        undoBtn = TextView(context).apply {
            text = context.getString(R.string.hub_action_undo)
            setTextColor(0xFF4DD0FF.toInt())
            textSize = 13.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding((10 * d).toInt(), (4 * d).toInt(), (6 * d).toInt(), (4 * d).toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hideUndoBar()
                callbacks?.onUndoDelete()
            }
        }
        undoBar.addView(undoText)
        undoBar.addView(undoBtn)
        addView(
            undoBar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                setMargins((14 * d).toInt(), 0, (14 * d).toInt(), (14 * d).toInt())
            },
        )

        // 9. Slide-in Left Accounts & Filter Drawer
        filterDrawer = HubFilterDrawerView(context).apply {
            onFilterSelected = { filter -> callbacks?.onFilterChanged(filter) }
            onOpenSettingsClicked = { callbacks?.onOpenHubSettings() }
        }
        addView(filterDrawer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        attachSwipeActions()
    }

    fun configure(loader: IconLoader, cb: Callbacks) {
        iconLoader = loader
        callbacks = cb
        if (adapter == null) {
            adapter = HubTimelineAdapter(
                context = context,
                iconLoader = loader,
                listener = object : HubTimelineAdapter.RowListener {
                    override fun onItemClicked(item: HubItem) {
                        callbacks?.onItemClicked(item)
                    }

                    override fun onItemLongClicked(item: HubItem) {
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        callbacks?.onItemLongClicked(item)
                    }

                    override fun onInlineReplyClicked(item: HubItem) {
                        openInlineReply(item)
                    }
                },
            )
            recyclerView.adapter = adapter
        }
        bindState(latestState)
    }

    fun onHubPageVisible() {
        adapter?.refreshRelativeTimestamps()
    }

    fun bindState(state: HubUiState) {
        latestState = state

        titleText.text = when (val f = state.activeFilter) {
            HubFilter.All -> context.getString(R.string.page_hub_title)
            HubFilter.Unread -> context.getString(R.string.hub_filter_unread)
            HubFilter.Notifications -> context.getString(R.string.hub_filter_notifications)
            HubFilter.Sms -> context.getString(R.string.hub_filter_sms)
            HubFilter.Calls -> context.getString(R.string.hub_filter_calls)
            is HubFilter.ByPackage -> f.appName
        }

        val headerUnread = if (state.activeFilter == HubFilter.All) {
            state.totalUnreadCount
        } else {
            state.visibleUnreadCount
        }
        if (headerUnread > 0) {
            headerUnreadPill.visibility = VISIBLE
            headerUnreadPill.text = if (headerUnread > 99) "99+" else headerUnread.toString()
        } else {
            headerUnreadPill.visibility = GONE
        }

        calendarBtn.visibility = if (state.calendarEnabled) VISIBLE else GONE
        markAllReadBtn.alpha = if (headerUnread > 0) 1f else 0.4f
        markAllReadBtn.isEnabled = headerUnread > 0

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

        rebuildFilterChipsIfChanged(state)
        calendarPeekView.submitEvents(state.upcomingEvents)
        if (!state.calendarEnabled && calendarPeekView.isExpanded) {
            calendarPeekView.collapse()
        }

        adapter?.submitHubItems(context, state.items)

        if (state.items.isEmpty()) {
            emptyStateView.visibility = VISIBLE
            emptyTitleView.text = context.getString(R.string.hub_empty_title)
            emptySubtitleView.text = if (state.activeFilter == HubFilter.All) {
                context.getString(R.string.hub_empty_subtitle)
            } else {
                context.getString(R.string.hub_empty_filtered)
            }
        } else {
            emptyStateView.visibility = GONE
        }

        iconLoader?.let { filterDrawer.bind(state, it) }
    }

    fun openInlineReply(item: HubItem) {
        hideUndoBar()
        activeReplyItem = item
        replyTargetLabel.text = context.getString(R.string.hub_reply_hint, item.title)
        replyInput.hint = context.getString(R.string.hub_reply_hint, item.title)
        replyInput.setText("")
        replyOverlayBar.visibility = VISIBLE
        replyInput.requestFocus()
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.showSoftInput(replyInput, 0)
    }

    fun closeInlineReply() {
        if (replyOverlayBar.visibility != VISIBLE) return
        activeReplyItem = null
        replyOverlayBar.visibility = GONE
        replyInput.clearFocus()
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(replyInput.windowToken, 0)
    }

    fun closeFilterDrawer() {
        filterDrawer.close()
    }

    fun showUndoDeleteBar() {
        mainHandler.removeCallbacks(hideUndoRunnable)
        undoBar.visibility = VISIBLE
        mainHandler.postDelayed(hideUndoRunnable, UNDO_BAR_DURATION_MS)
    }

    private fun hideUndoBar() {
        mainHandler.removeCallbacks(hideUndoRunnable)
        undoBar.visibility = GONE
    }

    val isFilterDrawerOpen: Boolean
        get() = filterDrawer.isOpen

    fun handleBackPress(): Boolean {
        if (replyOverlayBar.visibility == VISIBLE) {
            closeInlineReply()
            return true
        }
        if (filterDrawer.isOpen) {
            filterDrawer.close()
            return true
        }
        if (calendarPeekView.isExpanded) {
            calendarPeekView.collapse()
            return true
        }
        return false
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int, imeBottomInset: Int = imeBottomInsetPx) {
        topInsetPx = topInset
        bottomInsetPx = bottomInset
        imeBottomInsetPx = imeBottomInset

        header.setPadding((6 * d).toInt(), topInset + (8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt())
        recyclerView.setPadding(0, 0, 0, bottomInset + (18 * d).toInt())
        filterDrawer.applySystemInsets(topInset, bottomInset)

        val effectiveBottom = maxOf(bottomInset, imeBottomInset)
        replyOverlayBar.setPadding(0, 0, 0, effectiveBottom)

        (undoBar.layoutParams as? LayoutParams)?.let { lp ->
            lp.bottomMargin = effectiveBottom + (14 * d).toInt()
            undoBar.layoutParams = lp
        }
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

    private fun submitInlineReply() {
        val item = activeReplyItem ?: return
        val text = replyInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val sent = callbacks?.onSendInlineReply(item, text) ?: false
        if (sent) {
            closeInlineReply()
        }
    }

    private fun rebuildFilterChipsIfChanged(state: HubUiState) {
        val sig = "${state.activeFilter}|${state.totalUnreadCount}"
        if (sig == lastChipSignature && chipContainer.childCount > 0) return
        lastChipSignature = sig

        val savedScrollX = chipScroll.scrollX
        chipContainer.removeAllViews()

        val unreadSuffix = if (state.totalUnreadCount > 0) " (${state.totalUnreadCount})" else ""
        val chips = mutableListOf<Pair<String, HubFilter>>(
            context.getString(R.string.hub_filter_all) to HubFilter.All,
            (context.getString(R.string.hub_filter_unread) + unreadSuffix) to HubFilter.Unread,
            context.getString(R.string.hub_filter_notifications) to HubFilter.Notifications,
            context.getString(R.string.hub_filter_sms) to HubFilter.Sms,
            context.getString(R.string.hub_filter_calls) to HubFilter.Calls,
        )

        val current = state.activeFilter
        if (current is HubFilter.ByPackage) {
            chips.add(0, "${current.appName} ×" to HubFilter.All)
        }

        for ((label, filter) in chips) {
            val isActive = if (current is HubFilter.ByPackage && label.endsWith(" ×")) {
                true
            } else {
                current == filter
            }
            val chip = TextView(context).apply {
                text = label
                textSize = 12f
                typeface = Typeface.create(Typeface.DEFAULT, if (isActive) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(
                    if (isActive) Color.WHITE
                    else ContextCompat.getColor(context, R.color.bb10_hub_text_primary),
                )
                setBackgroundResource(
                    if (isActive) R.drawable.bg_hub_chip_active else R.drawable.bg_hub_chip_inactive,
                )
                setPadding((12 * d).toInt(), (5 * d).toInt(), (12 * d).toInt(), (5 * d).toInt())
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = (6 * d).toInt()
                }
                setOnClickListener { callbacks?.onFilterChanged(filter) }
            }
            chipContainer.addView(chip)
        }
        chipScroll.post { chipScroll.scrollTo(savedScrollX, 0) }
    }

    private fun handleCalendarPullMove(pullPx: Float) {
        if (!latestState.calendarEnabled || calendarPeekView.isExpanded) return
        val maxH = cachedPullMaxHeight.coerceAtLeast((72 * d).toInt())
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
    }

    private data class SwipeState(
        var activeRatio: Float = 0f,
        var readDetentCrossed: Boolean = false,
        var deepDetentCrossed: Boolean = false,
        var readActionFired: Boolean = false,
    )

    private fun attachSwipeActions() {
        val swipeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val swipeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * d
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        val callback = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.RIGHT) {
            private val holderStates = WeakHashMap<RecyclerView.ViewHolder, SwipeState>()

            override fun getSwipeDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ): Int {
                val pos = viewHolder.bindingAdapterPosition
                return if (adapter?.getMessageAt(pos) != null) ItemTouchHelper.RIGHT else 0
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean = false

            // Only deliberate deep swipes (>= 58%) commit to full row dismissal (Delete).
            // Shorter right swipes (24%..57%) toggle Read/Unread on release and smoothly spring
            // back to x = 0 via ItemTouchHelper's native recovery animation (never stuck off-screen).
            override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder): Float = DEEP_DELETE_SWIPE_RATIO

            override fun getSwipeEscapeVelocity(defaultValue: Float): Float = Float.MAX_VALUE

            override fun getSwipeVelocityThreshold(defaultValue: Float): Float = Float.MAX_VALUE

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean,
            ) {
                val itemView = viewHolder.itemView
                val widthF = itemView.width.coerceAtLeast(1).toFloat()
                val state = holderStates.getOrPut(viewHolder) { SwipeState() }

                if (isCurrentlyActive) {
                    state.activeRatio = (dX / widthF).coerceAtLeast(0f)
                    val crossedRead = state.activeRatio >= READ_SWIPE_RATIO
                    if (crossedRead != state.readDetentCrossed) {
                        state.readDetentCrossed = crossedRead
                        if (crossedRead) {
                            itemView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    val crossedDeep = state.activeRatio >= DEEP_DELETE_SWIPE_RATIO
                    if (crossedDeep != state.deepDetentCrossed) {
                        state.deepDetentCrossed = crossedDeep
                        if (crossedDeep) {
                            itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        }
                    }
                } else if (!state.readActionFired &&
                    state.activeRatio >= READ_SWIPE_RATIO &&
                    state.activeRatio < DEEP_DELETE_SWIPE_RATIO
                ) {
                    state.readActionFired = true
                    val pos = viewHolder.bindingAdapterPosition
                    val item = adapter?.getMessageAt(pos)
                    if (item != null) {
                        callbacks?.onToggleRead(item)
                    }
                }

                if (dX > 1f) {
                    val pos = viewHolder.bindingAdapterPosition
                    val item = adapter?.getMessageAt(pos)
                    val isDeleteStage = state.activeRatio >= DEEP_DELETE_SWIPE_RATIO

                    swipeBgPaint.color = ContextCompat.getColor(
                        context,
                        if (isDeleteStage) R.color.bb10_splat_red else R.color.bb10_accent,
                    )
                    c.drawRect(
                        itemView.left.toFloat(),
                        itemView.top.toFloat(),
                        itemView.left + dX,
                        itemView.bottom.toFloat(),
                        swipeBgPaint,
                    )

                    val label = when {
                        isDeleteStage -> context.getString(R.string.hub_swipe_delete)
                        item?.isRead == true -> context.getString(R.string.hub_swipe_mark_unread)
                        else -> context.getString(R.string.hub_swipe_mark_read)
                    }
                    val fm = swipeTextPaint.fontMetrics
                    val textY = (itemView.top + itemView.bottom) / 2f - (fm.ascent + fm.descent) / 2f
                    c.drawText(label, itemView.left + 16f * d, textY, swipeTextPaint)
                }

                super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                holderStates.remove(viewHolder)
                viewHolder.itemView.translationX = 0f
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                holderStates.remove(viewHolder)
                val pos = viewHolder.bindingAdapterPosition
                val item = adapter?.getMessageAt(pos) ?: return
                callbacks?.onDeleteItem(item)
                showUndoDeleteBar()
            }
        }

        ItemTouchHelper(callback).attachToRecyclerView(recyclerView)
    }

    private fun showOverflowMenu(anchor: View) {
        val popup = PopupMenu(context, anchor)
        popup.menu.add(0, MENU_MARK_ALL_READ, 0, R.string.hub_action_mark_all_read)
        popup.menu.add(0, MENU_SYNC_NOW, 1, R.string.hub_action_sync_now)
        popup.menu.add(0, MENU_NOTIF_ACCESS, 2, R.string.hub_action_notif_access)
        popup.menu.add(0, MENU_SETTINGS, 3, R.string.hub_drawer_settings)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_MARK_ALL_READ -> callbacks?.onMarkAllRead(currentFilterOnly = false)
                MENU_SYNC_NOW -> callbacks?.onSyncNow()
                MENU_NOTIF_ACCESS -> callbacks?.onEnableNotificationAccess()
                MENU_SETTINGS -> callbacks?.onOpenHubSettings()
            }
            true
        }
        popup.show()
    }

    private fun makeHeaderIconButton(iconRes: Int, cdRes: Int, onClick: (View) -> Unit): ImageButton {
        return ImageButton(context).apply {
            setImageResource(iconRes)
            contentDescription = context.getString(cdRes)
            setBackgroundResource(R.drawable.bg_icon_focus_selector)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams((38 * d).toInt(), (38 * d).toInt())
            setOnClickListener(onClick)
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(hideUndoRunnable)
        super.onDetachedFromWindow()
    }

    /**
     * Prevents horizontal chip bar scrolling from triggering ViewPager2 page flips only when
     * the chip bar can actually scroll in the swipe direction.
     */
    private class DirectionSafeHorizontalScrollView(context: Context) : HorizontalScrollView(context) {
        private var downX = 0f

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    val scrollable = canScrollHorizontally(-1) || canScrollHorizontally(1)
                    if (scrollable) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - downX
                    val canScrollInDir = if (dx < 0f) canScrollHorizontally(1) else canScrollHorizontally(-1)
                    parent?.requestDisallowInterceptTouchEvent(canScrollInDir)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    /**
     * Direction-locked Hub RecyclerView using proactive `dispatchTouchEvent()` early disambiguation:
     * - Claims `requestDisallowInterceptTouchEvent(true)` on `ACTION_DOWN` so ViewPager2 cannot
     *   steal rightward row swipes on Page 0 before `ItemTouchHelper` sees them.
     * - Releases `requestDisallowInterceptTouchEvent(false)` as soon as a clear leftward swipe
     *   (`dx < 0 && adx >= ady * 1.1f`) is detected so BB10 Flow glides effortlessly back to Home.
     * - Intercepts downward pulls at top (`!canScrollVertically(-1) && canPullCalendar()`) for
     *   the BB10 pull-down calendar schedule peek.
     */
    private class HubTimelineRecyclerView(context: Context) : RecyclerView(context) {
        var canPullCalendar: () -> Boolean = { true }
        var onPullDownCalendarStart: (() -> Unit)? = null
        var onPullDownCalendar: ((Float) -> Unit)? = null
        var onPullDownCalendarRelease: ((Float) -> Unit)? = null

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val earlySlop = (touchSlop * 0.45f).coerceAtLeast(4f)
        private var downX = 0f
        private var downY = 0f
        private var gestureMode = MODE_UNDECIDED
        private var currentPullPx = 0f

        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    gestureMode = MODE_UNDECIDED
                    currentPullPx = 0f
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.x - downX
                    val dy = e.y - downY
                    val adx = abs(dx)
                    val ady = abs(dy)

                    if (gestureMode == MODE_UNDECIDED && (adx > earlySlop || ady > earlySlop)) {
                        when {
                            dx < 0f && adx >= ady * 1.1f -> {
                                // Leftward swipe -> release immediately to ViewPager2 (return to Active Frames)
                                gestureMode = MODE_PAGER_LEFT
                                parent?.requestDisallowInterceptTouchEvent(false)
                            }
                            dx > 0f && adx >= ady * 1.1f -> {
                                // Rightward swipe -> keep claimed for ItemTouchHelper row Read/Delete
                                gestureMode = MODE_ROW_SWIPE_RIGHT
                                parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            dy > 0f && !canScrollVertically(-1) && canPullCalendar() -> {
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
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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
                        currentPullPx = (e.y - downY).coerceAtLeast(0f)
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

        companion object {
            private const val MODE_UNDECIDED = 0
            private const val MODE_PAGER_LEFT = 1
            private const val MODE_ROW_SWIPE_RIGHT = 2
            private const val MODE_VERTICAL_SCROLL = 3
            private const val MODE_PULL_CALENDAR = 4
        }
    }

    companion object {
        private const val READ_SWIPE_RATIO = 0.24f
        private const val DEEP_DELETE_SWIPE_RATIO = 0.58f
        private const val UNDO_BAR_DURATION_MS = 4500L
        private const val MENU_MARK_ALL_READ = 1
        private const val MENU_SYNC_NOW = 2
        private const val MENU_NOTIF_ACCESS = 3
        private const val MENU_SETTINGS = 4
    }
}
