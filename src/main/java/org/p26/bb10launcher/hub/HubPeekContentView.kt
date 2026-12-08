/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.ui.hub.HubBottomActionBarView
import org.p26.bb10launcher.ui.hub.HubCategoryIcons
import org.p26.bb10launcher.ui.hub.HubStickyDateHeaderDecoration
import org.p26.bb10launcher.ui.hub.HubTimelineAdapter
import org.p26.bb10launcher.util.IconLoader
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lightweight, read-only BlackBerry Hub view pixel-aligned 1:1 with [org.p26.bb10launcher.ui.hub.HubPageView]
 * (including the `#000000` status bar spacer, `#F0F0F0` `BlackBerry Hub` top title bar, `4dp`
 * `#0092CC` cyan rule, sticky date headers, and 5-slot bottom action bar).
 *
 * Shared between:
 * 1. In-launcher bottom-bezel Flow Peek/Drawer (stationary underlay beneath `ViewPager2`), and
 * 2. In-app QuickStep Hub Peek (`HubPeekService` off-screen `SurfaceControlViewHost`).
 */
class HubPeekContentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val d = resources.displayMetrics.density

    private val contentColumn: LinearLayout
    private val statusBarSpacer: View
    private val header: LinearLayout
    private val titleText: TextView
    private val calendarIcon: ImageView
    private val headerActionDivider: View
    private val triageIcon: ImageView
    private val recyclerView: RecyclerView
    private val emptyStateView: LinearLayout
    private val bottomActionBar: HubBottomActionBarView

    private var adapter: HubTimelineAdapter? = null
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var dimVeilAlpha: Int = 0

    private val dimVeilPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    init {
        setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bg))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        addView(contentColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 0. Pure #000000 single-row status bar band matching HubPageView 1:1
        statusBarSpacer = View(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        contentColumn.addView(
            statusBarSpacer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(DEFAULT_STATUS_BAR_DP),
            ),
        )

        // 1. Authentic BB10 #F0F0F0 Top Header Bar ("BlackBerry Hub" + Calendar chevron + Triage icon)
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
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginEnd = dp(8f)
            }
        }

        val headerIconColor = ContextCompat.getColor(context, R.color.bb10_hub_header_icon)

        calendarIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(15.75f), dp(12.25f), dp(15.75f), dp(12.25f))
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.CHEVRON_DOWN, headerIconColor),
            )
            layoutParams = LinearLayout.LayoutParams(
                dp(55.5f),
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
        }

        headerActionDivider = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
            layoutParams = LinearLayout.LayoutParams(1, dp(32.5f))
        }

        triageIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(20.25f), dp(11.25f), dp(20.25f), dp(11.25f))
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.TRIAGE_TOGGLE, headerIconColor),
            )
            layoutParams = LinearLayout.LayoutParams(
                dp(66.5f),
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
        }

        header.addView(titleText)
        header.addView(calendarIcon)
        header.addView(headerActionDivider)
        header.addView(triageIcon)
        contentColumn.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48.5f),
            ),
        )

        // 2. Signature 4dp BB10 cerulean bottom rule matching HubPageView 1:1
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

        // 3. Timeline container
        val timelineContainer = FrameLayout(context)
        recyclerView = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            itemAnimator = null
            overScrollMode = OVER_SCROLL_NEVER
            clipToPadding = false
            isNestedScrollingEnabled = false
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
        val emptyTitle = TextView(context).apply {
            text = context.getString(R.string.hub_empty_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isFallbackLineSpacing = false
            gravity = Gravity.CENTER
        }
        val emptySub = TextView(context).apply {
            text = context.getString(R.string.hub_empty_subtitle)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            isFallbackLineSpacing = false
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
        }
        emptyStateView.addView(emptyIcon)
        emptyStateView.addView(emptyTitle)
        emptyStateView.addView(emptySub)
        timelineContainer.addView(
            emptyStateView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        contentColumn.addView(
            timelineContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // 4. Read-only 5-slot BB10 Bottom Action Bar matching HubPageView 1:1 on commit handoff
        bottomActionBar = HubBottomActionBarView(context).apply {
            isClickable = false
            isFocusable = false
        }
        addView(
            bottomActionBar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )
        syncBottomPadding()
    }

    fun configure(iconLoader: IconLoader) {
        if (adapter != null) return
        val readOnlyListener = object : HubTimelineAdapter.RowListener {
            override fun onItemClicked(item: HubItem) = Unit
            override fun onItemLongPressStarted(item: HubItem, rawY: Float) = Unit
            override fun onInlineReplyOrOtpClicked(item: HubItem) = Unit
            override fun onInlineDeleteClicked(item: HubItem) = Unit
        }
        val timelineAdapter = HubTimelineAdapter(
            context = context,
            iconLoader = iconLoader,
            listener = readOnlyListener,
            showInstantActions = false,
        )
        adapter = timelineAdapter
        recyclerView.adapter = timelineAdapter
        recyclerView.addItemDecoration(HubStickyDateHeaderDecoration(context, timelineAdapter))
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        topInsetPx = topInset.coerceAtLeast(0)
        bottomInsetPx = bottomInset.coerceAtLeast(0)
        val targetSpacerH = if (topInsetPx > 0) topInsetPx else dp(DEFAULT_STATUS_BAR_DP)
        val lp = statusBarSpacer.layoutParams
        if (lp != null && lp.height != targetSpacerH) {
            lp.height = targetSpacerH
            statusBarSpacer.layoutParams = lp
        }
        bottomActionBar.applyBottomInset(bottomInsetPx)
        syncBottomPadding()
    }

    fun bindState(state: HubUiState) {
        titleText.text = when (val f = state.activeFilter) {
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

        val calVis = if (state.calendarEnabled) VISIBLE else GONE
        calendarIcon.visibility = calVis
        headerActionDivider.visibility = calVis

        bottomActionBar.bindState(
            hasUnseenSplat = state.hasAnyUnseen,
            priorityActive = state.activeFilter == HubFilter.Priority,
        )

        val items = if (state.activeFilter == HubFilter.All && state.searchQuery.isEmpty()) {
            state.peekItems.ifEmpty { state.items.take(30) }
        } else {
            state.items.take(30)
        }
        adapter?.submitHubItems(
            context = context,
            items = items,
            previewLines = state.previewLines,
            senderFirst = state.senderFirst,
        )
        recyclerView.invalidateItemDecorations()
        if (items.isEmpty()) {
            emptyStateView.visibility = VISIBLE
            recyclerView.visibility = GONE
        } else {
            emptyStateView.visibility = GONE
            recyclerView.visibility = VISIBLE
        }
    }

    fun refreshIcons() {
        adapter?.refreshIcons()
    }

    /**
     * Applies progressive depth veil while uncovering Hub (e.g. 0.35 -> 0.0 as reveal grows).
     */
    fun setDimFraction(fraction: Float) {
        val next = (fraction.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        if (next != dimVeilAlpha) {
            dimVeilAlpha = next
            invalidate()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (dimVeilAlpha > 0) {
            dimVeilPaint.alpha = dimVeilAlpha
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimVeilPaint)
        }
    }

    private fun syncBottomPadding() {
        val listBottomPad = bottomActionBar.barStripHeightPx + bottomInsetPx + dp(18f)
        recyclerView.setPadding(0, 0, 0, listBottomPad)
        emptyStateView.setPadding(dp(32f), dp(32f), dp(32f), listBottomPad)
    }

    private fun dp(value: Float): Int = (value * d).roundToInt()

    companion object {
        private const val DEFAULT_STATUS_BAR_DP = 28f
    }
}
