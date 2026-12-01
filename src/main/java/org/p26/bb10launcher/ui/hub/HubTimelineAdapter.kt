/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubRowHighlight
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.nativecore.HighlightRange
import org.p26.bb10launcher.util.IconLoader
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

sealed class HubTimelineRow {
    abstract val stableId: String

    data class DateHeader(
        val dayKey: String,
        val label: String,
        val cutoffTimestampMs: Long,
    ) : HubTimelineRow() {
        override val stableId: String = "hdr:$dayKey"
    }

    data class Message(
        val item: HubItem,
        val highlight: HubRowHighlight? = null,
    ) : HubTimelineRow() {
        override val stableId: String = item.id
    }
}

/**
 * Authentic BlackBerry 10 OS 10.3 (Passport Screenshots 1, 4, 5 & Video) Hub timeline adapter:
 * - Full localized BB10 date headers (`yyyyMMMdEEEE`, e.g. `2026年11月24日星期二`) paired 1:1 with
 *   [HubStickyDateHeaderDecoration.HeaderProvider]
 * - Clean 2-line message rows (no left color strip, no 3rd-line app-name footer) with smooth
 *   `26dp` horizontal right-edge alpha fade on body previews and colored `● ` SMS/MMS dots
 * - Single-line vertically-centered Call rows with `1dp` × `26dp` vertical divider after handset
 * - Semantic BB10 category vector glyphs + full-color unread / desaturated `#808080` read app icons
 * - Triage Mode (`≡✓`) inline Quick Action (`46dp`) and Delete (`48dp`) columns
 * - Multi-select checkboxes and `#D8EEF8` row selection/long-press highlight
 */
class HubTimelineAdapter(
    context: Context,
    private val iconLoader: IconLoader,
    private val listener: RowListener,
) : ListAdapter<HubTimelineRow, RecyclerView.ViewHolder>(DIFF_CALLBACK),
    HubStickyDateHeaderDecoration.HeaderProvider {

    interface RowListener {
        fun onItemClicked(item: HubItem)
        fun onItemLongPressStarted(item: HubItem, rawY: Float)
        fun onInlineReplyOrOtpClicked(item: HubItem)
        fun onInlineDeleteClicked(item: HubItem)
        fun onDateHeaderClicked(cutoffTimestampMs: Long, label: String) = Unit
    }

    private val appContext = context.applicationContext
    private var timeFormat = DateFormat.getTimeFormat(appContext)
    private var cachedLocale: Locale = Locale.getDefault()
    private var headerDateFormat = createFullHeaderDateFormat(cachedLocale)

    private val reusableCal = Calendar.getInstance()
    private val reusableEndOfDayCal = Calendar.getInstance()
    private val reusableDate = Date()

    var triageMode: Boolean = false
        private set

    var multiSelectMode: Boolean = false
        private set

    private val mutableSelectedIds = LinkedHashSet<String>()
    val selectedIds: Set<String>
        get() = mutableSelectedIds

    var highlightedItemId: String? = null
        private set

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        return getItem(position).stableId.hashCode().toLong()
    }

    fun setTriageMode(enabled: Boolean) {
        if (triageMode == enabled) return
        triageMode = enabled
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE_UPDATE)
        }
    }

    fun setMultiSelectState(enabled: Boolean, selected: Set<String>) {
        val modeChanged = multiSelectMode != enabled
        val selectionChanged = mutableSelectedIds != selected
        if (!modeChanged && !selectionChanged) return
        multiSelectMode = enabled
        mutableSelectedIds.clear()
        if (enabled) {
            mutableSelectedIds.addAll(selected)
        }
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE_UPDATE)
        }
    }

    fun setHighlightedItemId(itemId: String?) {
        if (highlightedItemId == itemId) return
        highlightedItemId = itemId
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE_UPDATE)
        }
    }

    fun submitHubItems(
        context: Context,
        items: List<HubItem>,
        searchHighlights: Map<String, HubRowHighlight> = emptyMap(),
    ) {
        if (items.isEmpty()) {
            submitList(emptyList())
            return
        }

        val activeLocale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        if (activeLocale != cachedLocale) {
            cachedLocale = activeLocale
            headerDateFormat = createFullHeaderDateFormat(activeLocale)
        }
        timeFormat = DateFormat.getTimeFormat(context.applicationContext)

        val rows = ArrayList<HubTimelineRow>(items.size + 8)
        val dayOccurrences = HashMap<String, Int>()
        var lastDayKey: String? = null

        for (item in items) {
            reusableCal.timeInMillis = item.timestampMs
            val year = reusableCal.get(Calendar.YEAR)
            val dayOfYear = reusableCal.get(Calendar.DAY_OF_YEAR)
            val dayKey = "$year-$dayOfYear"

            if (dayKey != lastDayKey) {
                lastDayKey = dayKey
                val occurrence = (dayOccurrences[dayKey] ?: 0) + 1
                dayOccurrences[dayKey] = occurrence
                val uniqueDayKey = if (occurrence == 1) dayKey else "$dayKey#$occurrence"

                reusableDate.time = item.timestampMs
                val label = headerDateFormat.format(reusableDate)

                reusableEndOfDayCal.timeInMillis = item.timestampMs
                reusableEndOfDayCal.set(Calendar.HOUR_OF_DAY, 23)
                reusableEndOfDayCal.set(Calendar.MINUTE, 59)
                reusableEndOfDayCal.set(Calendar.SECOND, 59)
                reusableEndOfDayCal.set(Calendar.MILLISECOND, 999)
                val cutoffMs = max(item.timestampMs, reusableEndOfDayCal.timeInMillis)

                rows.add(
                    HubTimelineRow.DateHeader(
                        dayKey = uniqueDayKey,
                        label = label,
                        cutoffTimestampMs = cutoffMs,
                    ),
                )
            }
            rows.add(
                HubTimelineRow.Message(
                    item = item,
                    highlight = searchHighlights[item.id],
                ),
            )
        }
        submitList(rows)
    }

    /**
     * Refreshes timestamps without disturbing scroll position or row animations.
     */
    fun refreshRelativeTimestamps() {
        timeFormat = DateFormat.getTimeFormat(appContext)
        val count = itemCount
        if (count > 0) {
            notifyItemRangeChanged(0, count, PAYLOAD_TIME_REFRESH)
        }
    }

    /**
     * Rebinds visible Hub rows in-place when the active Icon Pack or calendar day changes.
     */
    fun refreshIcons() {
        val count = itemCount
        if (count > 0) {
            notifyItemRangeChanged(0, count, PAYLOAD_CONTENT_UPDATE)
        }
    }

    fun getMessageAt(adapterPosition: Int): HubItem? {
        if (adapterPosition !in 0 until itemCount) return null
        return (getItem(adapterPosition) as? HubTimelineRow.Message)?.item
    }

    fun findNextUnreadAdapterPosition(afterPosition: Int): Int {
        val count = itemCount
        if (count <= 0) return RecyclerView.NO_POSITION
        val start = (afterPosition + 1).coerceIn(0, count)
        for (i in start until count) {
            val msg = getItem(i) as? HubTimelineRow.Message ?: continue
            if (!msg.item.isRead) return i
        }
        for (i in 0 until start.coerceAtMost(count)) {
            val msg = getItem(i) as? HubTimelineRow.Message ?: continue
            if (!msg.item.isRead) return i
        }
        return RecyclerView.NO_POSITION
    }

    // region HubStickyDateHeaderDecoration.HeaderProvider

    override fun isHeader(position: Int): Boolean {
        if (position !in 0 until itemCount) return false
        return getItem(position) is HubTimelineRow.DateHeader
    }

    override fun getHeaderLabelForPosition(position: Int): String? {
        val list = currentList
        if (list.isEmpty()) return null
        val start = position.coerceIn(0, list.lastIndex)
        for (p in start downTo 0) {
            val row = list[p]
            if (row is HubTimelineRow.DateHeader) {
                return row.label
            }
        }
        return null
    }

    override fun getHeaderCutoffTimestampForPosition(position: Int): Long {
        val list = currentList
        if (list.isEmpty()) return 0L
        val start = position.coerceIn(0, list.lastIndex)
        for (p in start downTo 0) {
            val row = list[p]
            if (row is HubTimelineRow.DateHeader) {
                return row.cutoffTimestampMs
            }
        }
        return 0L
    }

    // endregion

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is HubTimelineRow.DateHeader -> TYPE_HEADER
            is HubTimelineRow.Message -> TYPE_MESSAGE
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            TYPE_HEADER -> HeaderViewHolder(createHeaderViews(parent.context))
            else -> MessageViewHolder(createMessageRowView(parent.context))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is HubTimelineRow.DateHeader -> (holder as HeaderViewHolder).bind(row)
            is HubTimelineRow.Message -> (holder as MessageViewHolder).bind(row.item, row.highlight)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.isNotEmpty()) {
            val row = getItem(position)
            if (row is HubTimelineRow.Message && holder is MessageViewHolder) {
                if (payloads.all { it == PAYLOAD_TIME_REFRESH }) {
                    holder.bindTimeOnly(row.item)
                    return
                }
                if (payloads.all {
                        it == PAYLOAD_CONTENT_UPDATE ||
                            it == PAYLOAD_STATE_UPDATE ||
                            it == PAYLOAD_TIME_REFRESH
                    }
                ) {
                    holder.bind(row.item, row.highlight)
                    return
                }
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private fun createHeaderViews(context: Context): HeaderViews {
        val d = context.resources.displayMetrics.density
        val bandHeightPx = (28f * d).roundToInt().coerceAtLeast(1)
        val padHPx = (14f * d).roundToInt()

        val root = FrameLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                bandHeightPx,
            )
            isClickable = true
            isFocusable = true
            foreground = createSubtleRipple()
        }

        val topBorder = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1,
                Gravity.TOP,
            )
        }

        val labelView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(padHPx, 0, padHPx, 0)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val bottomBorder = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                2,
                Gravity.BOTTOM,
            )
        }

        root.addView(labelView)
        root.addView(topBorder)
        root.addView(bottomBorder)

        return HeaderViews(
            root = root,
            topBorder = topBorder,
            labelView = labelView,
            bottomBorder = bottomBorder,
        )
    }

    private fun createMessageRowView(context: Context): MessageRowViews {
        val d = context.resources.displayMetrics.density
        val dp = { v: Float -> (v * d).roundToInt() }

        val root = FrameLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            isClickable = true
            isLongClickable = true
            isFocusable = true
            foreground = ContextCompat.getDrawable(context, R.drawable.bg_icon_focus_selector)
        }

        val rowContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56f)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val contentWrap = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        val checkBox = AppCompatCheckBox(context).apply {
            buttonTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.bb10_accent))
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(8f)
            }
        }
        contentWrap.addView(checkBox)

        val iconFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                marginEnd = dp(11f)
            }
            clipChildren = false
            clipToPadding = false
        }

        val appIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(34f), dp(34f), Gravity.CENTER)
        }
        iconFrame.addView(appIcon)
        contentWrap.addView(iconFrame)

        // Call-only 1dp x 26dp vertical divider between handset icon and phone number/name
        val callDivider = View(context).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                max(1, dp(1f)),
                dp(26f),
            ).apply {
                marginEnd = dp(11f)
            }
        }
        contentWrap.addView(callDivider)

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val topLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }
        val timeView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            includeFontPadding = false
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        topLine.addView(titleView)
        topLine.addView(timeView)
        textCol.addView(topLine)

        val bodyView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isSingleLine = true
            ellipsize = null
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength((26 * d).toInt())
            includeFontPadding = false
            isClickable = false
            isLongClickable = false
            isFocusable = false
            movementMethod = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(3f)
            }
        }
        textCol.addView(bodyView)

        contentWrap.addView(textCol)
        rowContainer.addView(contentWrap)

        // Triage Mode inner-right 46dp Quick Action column (QUICK_REPLY_BADGE or COPY)
        val quickActionCol = FrameLayout(context).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            background = createSubtleRipple()
            layoutParams = LinearLayout.LayoutParams(
                dp(46f),
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val quickActionDivider = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                1,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            )
        }
        val quickActionIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.CENTER)
        }
        quickActionCol.addView(quickActionDivider)
        quickActionCol.addView(quickActionIcon)
        rowContainer.addView(quickActionCol)

        // Triage Mode far-right 48dp Delete column (TRASH)
        val deleteCol = FrameLayout(context).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            background = createSubtleRipple()
            contentDescription = context.getString(R.string.hub_action_delete)
            layoutParams = LinearLayout.LayoutParams(
                dp(48f),
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val deleteColDivider = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                1,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            )
        }
        val deleteColIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.CENTER)
        }
        deleteCol.addView(deleteColDivider)
        deleteCol.addView(deleteColIcon)
        rowContainer.addView(deleteCol)

        root.addView(rowContainer)

        val divider = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1,
                Gravity.BOTTOM,
            )
        }
        root.addView(divider)

        return MessageRowViews(
            root = root,
            rowContainer = rowContainer,
            contentWrap = contentWrap,
            checkBox = checkBox,
            appIcon = appIcon,
            callDivider = callDivider,
            titleView = titleView,
            timeView = timeView,
            bodyView = bodyView,
            quickActionCol = quickActionCol,
            quickActionDivider = quickActionDivider,
            quickActionIcon = quickActionIcon,
            deleteCol = deleteCol,
            deleteColDivider = deleteColDivider,
            deleteColIcon = deleteColIcon,
            divider = divider,
        )
    }

    private class HeaderViews(
        val root: FrameLayout,
        val topBorder: View,
        val labelView: TextView,
        val bottomBorder: View,
    )

    private class MessageRowViews(
        val root: FrameLayout,
        val rowContainer: LinearLayout,
        val contentWrap: LinearLayout,
        val checkBox: AppCompatCheckBox,
        val appIcon: ImageView,
        val callDivider: View,
        val titleView: TextView,
        val timeView: TextView,
        val bodyView: TextView,
        val quickActionCol: FrameLayout,
        val quickActionDivider: View,
        val quickActionIcon: ImageView,
        val deleteCol: FrameLayout,
        val deleteColDivider: View,
        val deleteColIcon: ImageView,
        val divider: View,
    )

    private inner class HeaderViewHolder(
        private val views: HeaderViews,
    ) : RecyclerView.ViewHolder(views.root) {
        fun bind(header: HubTimelineRow.DateHeader) {
            val ctx = views.root.context
            views.root.setBackgroundColor(ContextCompat.getColor(ctx, R.color.bb10_hub_section_bg))
            views.topBorder.setBackgroundColor(
                ContextCompat.getColor(ctx, R.color.bb10_hub_section_border_top),
            )
            views.bottomBorder.setBackgroundColor(
                ContextCompat.getColor(ctx, R.color.bb10_hub_section_border_bottom),
            )
            views.labelView.setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_section_text))
            views.labelView.text = header.label
            views.root.contentDescription = header.label
            views.root.setOnClickListener {
                views.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener.onDateHeaderClicked(header.cutoffTimestampMs, header.label)
            }
        }
    }

    private inner class MessageViewHolder(
        private val views: MessageRowViews,
    ) : RecyclerView.ViewHolder(views.root) {

        private var lastDownRawY: Float = 0f

        init {
            @SuppressLint("ClickableViewAccessibility")
            views.root.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN,
                    MotionEvent.ACTION_MOVE,
                    -> {
                        lastDownRawY = event.rawY
                    }
                }
                false
            }
        }

        fun bind(item: HubItem, highlight: HubRowHighlight? = null) {
            val ctx = views.root.context
            val d = ctx.resources.displayMetrics.density
            val unread = !item.isRead
            val accentBlue = ContextCompat.getColor(ctx, R.color.bb10_accent)
            val isSelectedOrHighlighted =
                item.id == highlightedItemId || (multiSelectMode && item.id in mutableSelectedIds)

            views.root.translationX = 0f
            views.root.setBackgroundColor(
                ContextCompat.getColor(
                    ctx,
                    if (isSelectedOrHighlighted) {
                        R.color.bb10_hub_surface_selected
                    } else {
                        R.color.bb10_hub_surface
                    },
                ),
            )
            views.divider.setBackgroundColor(ContextCompat.getColor(ctx, R.color.bb10_hub_divider))

            if (multiSelectMode) {
                views.checkBox.visibility = View.VISIBLE
                views.checkBox.isChecked = item.id in mutableSelectedIds
            } else {
                views.checkBox.visibility = View.GONE
            }

            // Left 34dp semantic glyph or app icon
            if (HubCategoryIcons.usesNativeCategoryGlyph(item)) {
                val (glyph, color) = HubCategoryIcons.resolveRowGlyphAndColor(
                    item = item,
                    unreadGold = ContextCompat.getColor(ctx, R.color.bb10_hub_icon_unread_gold),
                    readGray = ContextCompat.getColor(ctx, R.color.bb10_hub_icon_read_gray),
                    missedRed = ContextCompat.getColor(ctx, R.color.bb10_hub_call_missed),
                    answeredTeal = ContextCompat.getColor(ctx, R.color.bb10_hub_call_answered),
                    accentBlue = accentBlue,
                )
                views.appIcon.colorFilter = null
                views.appIcon.setImageDrawable(HubCategoryIcons.createDrawable(glyph, color))
            } else {
                views.appIcon.setImageBitmap(iconLoader.getPackageIcon(item.packageName, item.userId))
                views.appIcon.colorFilter = if (item.isRead) {
                    HubCategoryIcons.READ_APP_ICON_COLOR_FILTER
                } else {
                    null
                }
            }

            val isCallRow = item.source == HubSource.CALL ||
                item.category == HubCategory.MISSED_CALL ||
                item.category == HubCategory.CALL

            val hasNonFallbackTitle = item.title.isNotBlank() || item.appName.isNotBlank()
            val displayTitle = item.title.ifBlank {
                item.appName.ifBlank {
                    ctx.getString(
                        if (isCallRow) R.string.hub_unknown_caller else R.string.hub_unknown_sender,
                    )
                }
            }
            val titleRanges = highlight?.titleRanges
            if (hasNonFallbackTitle && !titleRanges.isNullOrEmpty()) {
                val spannedTitle = SpannableString(displayTitle)
                applyHighlightRanges(spannedTitle, titleRanges, offset = 0, color = accentBlue)
                views.titleView.setText(spannedTitle, TextView.BufferType.SPANNABLE)
            } else {
                views.titleView.text = displayTitle
            }
            views.titleView.setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_text_primary))
            views.titleView.setTypeface(
                Typeface.DEFAULT,
                if (unread) Typeface.BOLD else Typeface.NORMAL,
            )

            bindTimeOnly(item)

            if (isCallRow) {
                views.rowContainer.minimumHeight = (52f * d).roundToInt()
                views.callDivider.setBackgroundColor(
                    ContextCompat.getColor(ctx, R.color.bb10_hub_divider),
                )
                views.callDivider.visibility = View.VISIBLE
                views.bodyView.visibility = View.GONE
            } else {
                views.rowContainer.minimumHeight = (58f * d).roundToInt()
                views.callDivider.visibility = View.GONE

                val singleLineBody = collapseSingleLine(item.body)
                val bodyRanges = highlight?.bodyRanges
                val isSmsRow = item.source == HubSource.SMS ||
                    item.source == HubSource.MMS ||
                    item.category == HubCategory.SMS

                if (singleLineBody.isEmpty() && !isSmsRow) {
                    views.bodyView.text = ""
                    views.bodyView.visibility = View.GONE
                } else {
                    views.bodyView.visibility = View.VISIBLE
                    views.bodyView.scrollTo(0, 0)
                    views.bodyView.setTextColor(
                        ContextCompat.getColor(
                            ctx,
                            if (unread) R.color.bb10_hub_text_primary else R.color.bb10_hub_text_secondary,
                        ),
                    )
                    if (isSmsRow) {
                        val effectiveBody = singleLineBody.ifEmpty {
                            ctx.getString(R.string.hub_empty_message)
                        }
                        val dotColor = ContextCompat.getColor(
                            ctx,
                            if (unread) {
                                R.color.bb10_hub_sms_dot_unread
                            } else {
                                R.color.bb10_hub_sms_dot_read
                            },
                        )
                        val spanned = SpannableString("● $effectiveBody").apply {
                            setSpan(
                                ForegroundColorSpan(dotColor),
                                0,
                                1,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                        if (singleLineBody.isNotEmpty() && !bodyRanges.isNullOrEmpty()) {
                            applyHighlightRanges(spanned, bodyRanges, offset = 2, color = accentBlue)
                        }
                        views.bodyView.setText(spanned, TextView.BufferType.SPANNABLE)
                    } else if (!bodyRanges.isNullOrEmpty()) {
                        val spannedBody = SpannableString(singleLineBody)
                        applyHighlightRanges(spannedBody, bodyRanges, offset = 0, color = accentBlue)
                        views.bodyView.setText(spannedBody, TextView.BufferType.SPANNABLE)
                    } else {
                        views.bodyView.text = singleLineBody
                    }
                }
            }

            // Inline Instant Actions (Triage Mode, Screenshot 4 + Video 00:13-00:31)
            if (triageMode) {
                val triageDivColor = ContextCompat.getColor(ctx, R.color.bb10_hub_triage_divider)
                val triageIconTint = ContextCompat.getColor(ctx, R.color.bb10_hub_header_icon)

                val hasOtp = !item.otpCode.isNullOrEmpty()
                val showQuickCol = item.canInlineReply || hasOtp
                if (showQuickCol) {
                    views.quickActionDivider.setBackgroundColor(triageDivColor)
                    val quickGlyph = if (item.canInlineReply) {
                        HubCategoryIcons.Glyph.QUICK_REPLY_BADGE
                    } else {
                        HubCategoryIcons.Glyph.COPY
                    }
                    views.quickActionIcon.setImageDrawable(
                        HubCategoryIcons.createDrawable(quickGlyph, triageIconTint),
                    )
                    val copyRes = if (item.isPickupCode) {
                        R.string.hub_context_copy_pickup
                    } else {
                        R.string.hub_context_copy_otp
                    }
                    views.quickActionCol.contentDescription = if (item.canInlineReply) {
                        ctx.getString(R.string.hub_reply_button)
                    } else {
                        ctx.getString(copyRes, item.otpCode.orEmpty())
                    }
                    views.quickActionCol.visibility = View.VISIBLE
                    views.quickActionCol.setOnClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        listener.onInlineReplyOrOtpClicked(item)
                    }
                } else {
                    views.quickActionCol.visibility = View.GONE
                    views.quickActionCol.setOnClickListener(null)
                }

                views.deleteColDivider.setBackgroundColor(triageDivColor)
                views.deleteColIcon.setImageDrawable(
                    HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.TRASH, triageIconTint),
                )
                views.deleteCol.visibility = View.VISIBLE
                views.deleteCol.setOnClickListener {
                    views.deleteCol.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    listener.onInlineDeleteClicked(item)
                }
            } else {
                views.quickActionCol.visibility = View.GONE
                views.quickActionCol.setOnClickListener(null)
                views.deleteCol.visibility = View.GONE
                views.deleteCol.setOnClickListener(null)
            }

            views.root.setOnClickListener {
                listener.onItemClicked(item)
            }
            views.root.setOnLongClickListener {
                views.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                listener.onItemLongPressStarted(item, lastDownRawY)
                true
            }
        }

        fun bindTimeOnly(item: HubItem) {
            val ctx = views.root.context
            views.timeView.text = formatRowTimestamp(ctx, item.timestampMs)
            views.timeView.setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_time_text))
        }
    }

    private fun applyHighlightRanges(
        spannable: SpannableString,
        ranges: List<HighlightRange>,
        offset: Int,
        color: Int,
    ) {
        val len = spannable.length
        if (len <= 0) return
        for (range in ranges) {
            val start = (range.startUtf16 + offset).coerceIn(0, len)
            val end = (range.endUtf16 + offset).coerceIn(0, len)
            if (end > start) {
                spannable.setSpan(
                    ForegroundColorSpan(color),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
    }

    private fun formatRowTimestamp(context: Context, timestampMs: Long): String {
        val now = System.currentTimeMillis()
        val diff = now - timestampMs
        if (diff in 0..44_999L) {
            return context.getString(R.string.hub_time_now)
        }
        reusableDate.time = timestampMs
        return timeFormat.format(reusableDate)
    }

    private fun collapseSingleLine(raw: String): String {
        if (raw.isEmpty()) return ""
        var hasNewlineOrTab = false
        for (ch in raw) {
            if (ch == '\n' || ch == '\r' || ch == '\t') {
                hasNewlineOrTab = true
                break
            }
        }
        val normalized = if (hasNewlineOrTab) {
            buildString(raw.length) {
                var prevSpace = false
                for (ch in raw) {
                    val isWs = ch == '\n' || ch == '\r' || ch == '\t' || ch == ' '
                    if (isWs) {
                        if (!prevSpace && isNotEmpty()) {
                            append(' ')
                            prevSpace = true
                        }
                    } else {
                        append(ch)
                        prevSpace = false
                    }
                }
            }
        } else {
            raw
        }
        return normalized.trim()
    }

    private fun createSubtleRipple(): Drawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x220092CC), null, mask)
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_MESSAGE = 1
        private const val PAYLOAD_TIME_REFRESH = "time_refresh"
        private const val PAYLOAD_CONTENT_UPDATE = "content_update"
        private const val PAYLOAD_STATE_UPDATE = "state_update"

        private fun createFullHeaderDateFormat(locale: Locale): SimpleDateFormat {
            val pattern = DateFormat.getBestDateTimePattern(locale, "yyyyMMMdEEEE")
            return SimpleDateFormat(pattern, locale)
        }

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<HubTimelineRow>() {
            override fun areItemsTheSame(oldItem: HubTimelineRow, newItem: HubTimelineRow): Boolean {
                return oldItem.stableId == newItem.stableId
            }

            override fun areContentsTheSame(oldItem: HubTimelineRow, newItem: HubTimelineRow): Boolean {
                return oldItem == newItem
            }

            override fun getChangePayload(oldItem: HubTimelineRow, newItem: HubTimelineRow): Any? {
                if (oldItem is HubTimelineRow.Message && newItem is HubTimelineRow.Message) {
                    return PAYLOAD_CONTENT_UPDATE
                }
                return null
            }
        }
    }
}
