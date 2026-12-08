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
import android.view.animation.PathInterpolator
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
import org.p26.bb10launcher.hub.HubWorkProfileGuard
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
    private val showInstantActions: Boolean = true,
) : ListAdapter<HubTimelineRow, RecyclerView.ViewHolder>(DIFF_CALLBACK),
    HubStickyDateHeaderDecoration.HeaderProvider {

    interface RowListener {
        fun onItemClicked(item: HubItem)
        fun onItemLongPressStarted(item: HubItem, rawY: Float)
        fun onItemLongPressStarted(item: HubItem, rawX: Float, rawY: Float) {
            onItemLongPressStarted(item, rawY)
        }
        fun onInlineReplyOrOtpClicked(item: HubItem)
        fun onInlineDeleteClicked(item: HubItem)
        fun onLeftIconReadToggleClicked(item: HubItem) = Unit
        fun onInlineToggleFlagClicked(item: HubItem) = Unit
        fun onInlineFileFolderClicked(item: HubItem) = Unit
        fun onInlineCalendarRsvpClicked(item: HubItem) = Unit
        fun onDateHeaderLongPressed(cutoffTimestampMs: Long, label: String) = Unit
        fun onDateHeaderLongPressed(
            headerStableId: String,
            cutoffTimestampMs: Long,
            label: String,
            rawX: Float,
            rawY: Float,
        ) {
            onDateHeaderLongPressed(cutoffTimestampMs, label)
        }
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

    var activePostReturnItemId: String? = null
        private set

    private var exitingPostReturnItemId: String? = null
    private var pendingAnimateEnterItemId: String? = null
    private val postReturnEnterInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val postReturnExitInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    var previewLines: Int = 1
        private set

    var senderFirst: Boolean = true
        private set

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        return fnv1a64(getItem(position).stableId)
    }

    private fun fnv1a64(text: String): Long {
        var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325UL FNV-1a 64-bit offset basis
        for (i in 0 until text.length) {
            hash = hash xor text[i].code.toLong()
            hash *= 0x100000001b3L // FNV-1a 64-bit prime
        }
        return hash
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
        if (enabled && (activePostReturnItemId != null || exitingPostReturnItemId != null)) {
            activePostReturnItemId = null
            exitingPostReturnItemId = null
            pendingAnimateEnterItemId = null
        }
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

    /**
     * Activates the 3-second BB10 OS 10.3 Post-Return inline quick actions (360ms fluid enter
     * animation pushing the row's right-aligned timestamp leftward without covering it) strictly
     * on [itemId].
     */
    fun activatePostReturnActions(itemId: String): Boolean {
        if (!showInstantActions || multiSelectMode || itemId.isEmpty()) return false
        val targetPos = findAdapterPositionById(itemId)
        val normalizedId = if (targetPos != RecyclerView.NO_POSITION) {
            (getItem(targetPos) as? HubTimelineRow.Message)?.item?.id ?: itemId
        } else {
            itemId
        }

        val previousId = activePostReturnItemId
        if (previousId != null && previousId != normalizedId) {
            val prevPos = findAdapterPositionById(previousId)
            if (prevPos != RecyclerView.NO_POSITION && prevPos != targetPos) {
                notifyItemChanged(prevPos, PAYLOAD_POST_RETURN_CLEAR)
            }
        }
        val prevExitingId = exitingPostReturnItemId
        exitingPostReturnItemId = null
        if (prevExitingId != null && prevExitingId != normalizedId && prevExitingId != previousId) {
            val exitPos = findAdapterPositionById(prevExitingId)
            if (exitPos != RecyclerView.NO_POSITION && exitPos != targetPos) {
                notifyItemChanged(exitPos, PAYLOAD_POST_RETURN_CLEAR)
            }
        }

        activePostReturnItemId = normalizedId
        pendingAnimateEnterItemId = normalizedId
        if (targetPos != RecyclerView.NO_POSITION) {
            notifyItemChanged(targetPos, PAYLOAD_POST_RETURN_ENTER)
            return true
        }
        // Keep pendingAnimateEnterItemId so if submitList completes right after return, bind() animates it
        return true
    }

    /**
     * Dismisses any active Post-Return inline quick actions, either with the symmetric 360ms
     * collapse + slide-out animation (when the 3s hold expires) or immediately on user interaction.
     */
    fun clearPostReturnActions(animate: Boolean) {
        val prevActiveId = activePostReturnItemId
        val prevExitingId = exitingPostReturnItemId
        activePostReturnItemId = null
        pendingAnimateEnterItemId = null

        if (!animate) {
            exitingPostReturnItemId = null
            var clearedPos = RecyclerView.NO_POSITION
            if (prevActiveId != null) {
                val pos = findAdapterPositionById(prevActiveId)
                if (pos != RecyclerView.NO_POSITION) {
                    clearedPos = pos
                    notifyItemChanged(pos, PAYLOAD_POST_RETURN_CLEAR)
                }
            }
            if (prevExitingId != null && prevExitingId != prevActiveId) {
                val exitPos = findAdapterPositionById(prevExitingId)
                if (exitPos != RecyclerView.NO_POSITION && exitPos != clearedPos) {
                    notifyItemChanged(exitPos, PAYLOAD_POST_RETURN_CLEAR)
                }
            }
            return
        }

        if (prevActiveId != null) {
            val pos = findAdapterPositionById(prevActiveId)
            if (pos != RecyclerView.NO_POSITION) {
                val rowId = (getItem(pos) as? HubTimelineRow.Message)?.item?.id ?: prevActiveId
                exitingPostReturnItemId = rowId
                notifyItemChanged(pos, PAYLOAD_POST_RETURN_EXIT)
            } else {
                exitingPostReturnItemId = null
            }
        }
    }

    fun findAdapterPositionById(itemId: String): Int {
        val list = currentList
        for (i in list.indices) {
            val row = list[i]
            if (row is HubTimelineRow.Message && matchesPostReturnTarget(row.item, itemId)) {
                return i
            }
        }
        return RecyclerView.NO_POSITION
    }

    private fun matchesPostReturnTarget(item: HubItem, targetId: String?): Boolean {
        if (targetId.isNullOrEmpty()) return false
        return item.id == targetId || targetId in item.groupedItemIds
    }

    fun findDateHeaderStableId(cutoffTimestampMs: Long, label: String): String? {
        val list = currentList
        for (i in list.indices) {
            val row = list[i]
            if (row is HubTimelineRow.DateHeader &&
                (row.cutoffTimestampMs == cutoffTimestampMs || row.label == label)
            ) {
                return row.stableId
            }
        }
        return null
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
        previewLines: Int = this.previewLines,
        senderFirst: Boolean = this.senderFirst,
    ) {
        val clampedLines = previewLines.coerceIn(0, 3)
        val displayPrefsChanged = this.previewLines != clampedLines || this.senderFirst != senderFirst
        this.previewLines = clampedLines
        this.senderFirst = senderFirst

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
        submitList(rows) {
            if (displayPrefsChanged && itemCount > 0) {
                notifyItemRangeChanged(0, itemCount, PAYLOAD_CONTENT_UPDATE)
            }
        }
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

    fun findNextDateHeaderAdapterPosition(afterPosition: Int): Int {
        val count = itemCount
        if (count <= 0) return RecyclerView.NO_POSITION
        val start = (afterPosition + 1).coerceIn(0, count)
        for (i in start until count) {
            if (getItem(i) is HubTimelineRow.DateHeader) {
                return if (i + 1 < count && getItem(i + 1) is HubTimelineRow.Message) i + 1 else i
            }
        }
        return RecyclerView.NO_POSITION
    }

    fun findPreviousDateHeaderAdapterPosition(beforePosition: Int): Int {
        val count = itemCount
        if (count <= 0) return RecyclerView.NO_POSITION
        // Locate current group's header first, then step to the previous group's first message
        var curHeaderIdx = -1
        for (i in beforePosition.coerceIn(0, count - 1) downTo 0) {
            if (getItem(i) is HubTimelineRow.DateHeader) {
                curHeaderIdx = i
                break
            }
        }
        val searchFrom = if (curHeaderIdx > 0) curHeaderIdx - 1 else return RecyclerView.NO_POSITION
        for (i in searchFrom downTo 0) {
            if (getItem(i) is HubTimelineRow.DateHeader) {
                return if (i + 1 < count && getItem(i + 1) is HubTimelineRow.Message) i + 1 else i
            }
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
            if (row is HubTimelineRow.DateHeader &&
                holder is HeaderViewHolder &&
                payloads.all { it == PAYLOAD_STATE_UPDATE }
            ) {
                holder.bind(row)
                return
            }
            if (row is HubTimelineRow.Message && holder is MessageViewHolder) {
                val onlyKnownPayloads = payloads.all {
                    it == PAYLOAD_CONTENT_UPDATE ||
                        it == PAYLOAD_STATE_UPDATE ||
                        it == PAYLOAD_TIME_REFRESH ||
                        it == PAYLOAD_POST_RETURN_ENTER ||
                        it == PAYLOAD_POST_RETURN_EXIT ||
                        it == PAYLOAD_POST_RETURN_CLEAR
                }
                if (onlyKnownPayloads) {
                    val hasContentOrState = payloads.any {
                        it == PAYLOAD_CONTENT_UPDATE || it == PAYLOAD_STATE_UPDATE
                    }
                    if (hasContentOrState) {
                        holder.bind(row.item, row.highlight)
                    } else if (PAYLOAD_TIME_REFRESH in payloads) {
                        holder.bindTimeOnly(row.item)
                    }
                    when {
                        PAYLOAD_POST_RETURN_ENTER in payloads -> holder.animatePostReturnActionsIn(row.item)
                        PAYLOAD_POST_RETURN_CLEAR in payloads -> holder.clearPostReturnActionsImmediate()
                        PAYLOAD_POST_RETURN_EXIT in payloads -> holder.animatePostReturnActionsOut(row.item)
                    }
                    return
                }
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is MessageViewHolder) {
            holder.clearPostReturnActionsImmediate()
        }
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is MessageViewHolder) {
            holder.onDetachedFromWindow()
        }
        super.onViewDetachedFromWindow(holder)
    }

    private fun createHeaderViews(context: Context): HeaderViews {
        val d = context.resources.displayMetrics.density
        val bandHeightPx = (23f * d).roundToInt().coerceAtLeast(1)
        val bottomBorderPx = max(2, (1.5f * d).roundToInt())
        val padHPx = (10f * d).roundToInt()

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
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                Gravity.TOP,
            )
        }

        val labelView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isFallbackLineSpacing = false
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
                bottomBorderPx,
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
        val rowBodyHeightPx = dp(ROW_BODY_HEIGHT_DP)
        val dividerHeightPx = max(2, (0.77f * d).roundToInt())

        val root = FrameLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            clipChildren = true
            clipToPadding = true
            isClickable = true
            isLongClickable = true
            isFocusable = true
            foreground = ContextCompat.getDrawable(context, R.drawable.bg_icon_focus_selector)
        }

        val rowContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = rowBodyHeightPx
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                rowBodyHeightPx,
            ).apply {
                bottomMargin = dividerHeightPx
            }
        }

        val contentWrap = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), 0, dp(8f), 0)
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
            layoutParams = LinearLayout.LayoutParams(dp(33f), dp(33f)).apply {
                marginEnd = dp(11f)
            }
            clipChildren = false
            clipToPadding = false
            background = createSubtleRipple()
        }

        val appIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(33f), dp(33f), Gravity.CENTER)
        }
        val rowSplatBadge = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_splat)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(15f), dp(15f), Gravity.TOP or Gravity.END).apply {
                topMargin = -dp(2f)
                marginEnd = -dp(3f)
            }
        }
        iconFrame.addView(appIcon)
        iconFrame.addView(rowSplatBadge)
        contentWrap.addView(iconFrame)

        // Call-only 1px x 32.5dp (84px) #BFBFBF vertical divider between handset icon and phone number/name
        val callDivider = View(context).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                1,
                dp(32.5f),
            ).apply {
                marginEnd = dp(3.5f)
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
        val accountColorDot = View(context).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(7.5f), dp(7.5f)).apply {
                marginEnd = dp(5f)
            }
        }
        val titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isFallbackLineSpacing = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        }
        val threadCountPill = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 9f * d
                setColor(ContextCompat.getColor(context, R.color.bb10_hub_section_bg))
                setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
            }
            setPadding(dp(6f), dp(1f), dp(6f), dp(1f))
            includeFontPadding = false
            isFallbackLineSpacing = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(5f)
            }
        }
        val attachmentBadge = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(
                    HubCategoryIcons.Glyph.PAPERCLIP,
                    ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary),
                ),
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(15f), dp(15f)).apply {
                marginEnd = dp(4f)
            }
        }
        val flagBadge = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(
                    HubCategoryIcons.Glyph.FLAG,
                    ContextCompat.getColor(context, R.color.bb10_splat_red),
                ),
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(16f), dp(16f))
        }
        topLine.addView(accountColorDot)
        topLine.addView(titleView)
        topLine.addView(threadCountPill)
        topLine.addView(attachmentBadge)
        topLine.addView(flagBadge)
        textCol.addView(topLine)

        val bodyView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            isSingleLine = true
            ellipsize = null
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(19f))
            includeFontPadding = false
            isFallbackLineSpacing = false
            isClickable = false
            isLongClickable = false
            isFocusable = false
            movementMethod = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(1f)
            }
        }
        textCol.addView(bodyView)

        contentWrap.addView(textCol)
        rowContainer.addView(contentWrap)

        // Right-aligned timestamp sitting immediately to the left of inlineActionsSlot so when
        // Post-Return quick actions expand (0 -> targetW), timeView stays 100% visible (alpha=1f)
        // and glides smoothly leftward ahead of the incoming buttons without overlapping text.
        val timeView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            maxLines = 1
            includeFontPadding = false
            isFallbackLineSpacing = false
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            alpha = 1f
            visibility = View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP
                topMargin = dp(9.5f)
                marginEnd = dp(11.5f)
            }
        }
        rowContainer.addView(timeView)

        // Animated-width right slot (width = 0, GONE at rest) pushing timeView & contentWrap left
        val actionBtnWidthPx = dp(INLINE_ACTION_BTN_WIDTH_DP)
        val actionIconSizePx = dp(INLINE_ACTION_ICON_SIZE_DP)
        val actionSeparatorHeightPx = dp(32.5f)
        val inlineActionsSlot = FrameLayout(context).apply {
            visibility = View.GONE
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val inlineActionsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            alpha = 0f
            translationX = POST_RETURN_SLIDE_DP * d
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                actionBtnWidthPx * 2,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            )
        }

        // Instant Action Slot 1 (64.5dp / 168px wide: Reply / Copy OTP / Calendar RSVP / Flag)
        val quickActionCol = FrameLayout(context).apply {
            isClickable = true
            isLongClickable = true
            isFocusable = true
            background = createSubtleRipple()
            layoutParams = LinearLayout.LayoutParams(
                actionBtnWidthPx,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val quickActionDivider = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                1,
                actionSeparatorHeightPx,
                Gravity.START or Gravity.CENTER_VERTICAL,
            )
        }
        val quickActionIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(actionIconSizePx, actionIconSizePx, Gravity.CENTER)
        }
        quickActionCol.addView(quickActionDivider)
        quickActionCol.addView(quickActionIcon)
        inlineActionsContainer.addView(quickActionCol)

        // Instant Action Slot 2 (64.5dp / 168px wide: Delete / File / Flag on long-press)
        val deleteCol = FrameLayout(context).apply {
            isClickable = true
            isLongClickable = true
            isFocusable = true
            background = createSubtleRipple()
            contentDescription = context.getString(R.string.hub_action_delete)
            layoutParams = LinearLayout.LayoutParams(
                actionBtnWidthPx,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val deleteColDivider = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                1,
                actionSeparatorHeightPx,
                Gravity.START or Gravity.CENTER_VERTICAL,
            )
        }
        val deleteColIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(actionIconSizePx, actionIconSizePx, Gravity.CENTER)
        }
        deleteCol.addView(deleteColDivider)
        deleteCol.addView(deleteColIcon)
        inlineActionsContainer.addView(deleteCol)

        inlineActionsSlot.addView(inlineActionsContainer)
        rowContainer.addView(inlineActionsSlot)
        root.addView(rowContainer)

        val divider = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dividerHeightPx,
                Gravity.BOTTOM,
            )
        }
        root.addView(divider)

        return MessageRowViews(
            root = root,
            rowContainer = rowContainer,
            contentWrap = contentWrap,
            checkBox = checkBox,
            iconFrame = iconFrame,
            appIcon = appIcon,
            rowSplatBadge = rowSplatBadge,
            callDivider = callDivider,
            accountColorDot = accountColorDot,
            titleView = titleView,
            threadCountPill = threadCountPill,
            attachmentBadge = attachmentBadge,
            flagBadge = flagBadge,
            timeView = timeView,
            bodyView = bodyView,
            inlineActionsSlot = inlineActionsSlot,
            inlineActionsContainer = inlineActionsContainer,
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
        val iconFrame: FrameLayout,
        val appIcon: ImageView,
        val rowSplatBadge: ImageView,
        val callDivider: View,
        val accountColorDot: View,
        val titleView: TextView,
        val threadCountPill: TextView,
        val attachmentBadge: ImageView,
        val flagBadge: ImageView,
        val timeView: TextView,
        val bodyView: TextView,
        val inlineActionsSlot: FrameLayout,
        val inlineActionsContainer: LinearLayout,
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
        private var lastTouchRawX: Float = 0f
        private var lastTouchRawY: Float = 0f

        init {
            @SuppressLint("ClickableViewAccessibility")
            views.root.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN,
                    MotionEvent.ACTION_MOVE,
                    -> {
                        lastTouchRawX = event.rawX
                        lastTouchRawY = event.rawY
                    }
                }
                false
            }
        }

        fun bind(header: HubTimelineRow.DateHeader) {
            val ctx = views.root.context
            val isHighlighted = header.stableId == highlightedItemId
            views.root.setBackgroundColor(
                ContextCompat.getColor(
                    ctx,
                    if (isHighlighted) {
                        R.color.bb10_hub_surface_selected
                    } else {
                        R.color.bb10_hub_section_bg
                    },
                ),
            )
            views.topBorder.setBackgroundColor(
                ContextCompat.getColor(ctx, R.color.bb10_hub_section_border_top),
            )
            views.bottomBorder.setBackgroundColor(
                ContextCompat.getColor(ctx, R.color.bb10_hub_section_border_bottom),
            )
            views.labelView.setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_section_text))
            views.labelView.text = header.label
            views.root.contentDescription = header.label
            views.root.isLongClickable = true
            views.root.setOnClickListener(null)
            views.root.setOnLongClickListener {
                views.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                listener.onDateHeaderLongPressed(
                    header.stableId,
                    header.cutoffTimestampMs,
                    header.label,
                    lastTouchRawX,
                    lastTouchRawY,
                )
                true
            }
        }
    }

    private inner class MessageViewHolder(
        private val views: MessageRowViews,
    ) : RecyclerView.ViewHolder(views.root) {

        private var lastDownRawX: Float = 0f
        private var lastDownRawY: Float = 0f
        private var postReturnAnimator: ValueAnimator? = null
        private var currentPostReturnFraction: Float = 0f
        private var currentTargetWidthPx: Int = 0
        private var lockedRowHeightPx: Int = 0
        private var lockedBodyMaxLines: Int = 0
        private var lockedForItemId: String? = null
        private var lockedForPreviewLines: Int = -1
        private var animatingItemId: String? = null
        private var isAnimatingPostReturnIn: Boolean = false
        private var isAnimatingPostReturnOut: Boolean = false

        init {
            @SuppressLint("ClickableViewAccessibility")
            views.root.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN,
                    MotionEvent.ACTION_MOVE,
                    -> {
                        lastDownRawX = event.rawX
                        lastDownRawY = event.rawY
                    }
                }
                false
            }
        }

        fun bind(item: HubItem, highlight: HubRowHighlight? = null) {
            if ((lockedRowHeightPx > 0 || lockedBodyMaxLines > 0) &&
                (!matchesPostReturnTarget(item, lockedForItemId) || lockedForPreviewLines != previewLines)
            ) {
                releaseRowHeightLock()
            }
            val ctx = views.root.context
            val d = ctx.resources.displayMetrics.density
            val unread = !item.isRead
            val accentBlue = ContextCompat.getColor(ctx, R.color.bb10_accent)
            val isSelectedOrHighlighted =
                item.id == highlightedItemId || (multiSelectMode && item.id in mutableSelectedIds)

            val rowBgColor = ContextCompat.getColor(
                ctx,
                if (isSelectedOrHighlighted) {
                    R.color.bb10_hub_surface_selected
                } else {
                    R.color.bb10_hub_surface
                },
            )
            views.root.translationX = 0f
            views.root.setBackgroundColor(rowBgColor)
            views.inlineActionsSlot.setBackgroundColor(rowBgColor)
            views.inlineActionsContainer.setBackgroundColor(rowBgColor)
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

            // Row-level Unseen Splat shown strictly when explicitly marked unread by user
            views.rowSplatBadge.visibility = if (item.userMarkedUnread && unread) {
                View.VISIBLE
            } else {
                View.GONE
            }

            if (showInstantActions && !multiSelectMode) {
                views.iconFrame.isClickable = true
                views.iconFrame.setOnClickListener {
                    views.iconFrame.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    listener.onLeftIconReadToggleClicked(item)
                }
            } else {
                views.iconFrame.setOnClickListener(null)
                views.iconFrame.isClickable = false
            }

            // Account color dot (for Phase 2 color-coded email accounts)
            if (item.accountColorArgb != 0) {
                views.accountColorDot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(item.accountColorArgb)
                }
                views.accountColorDot.visibility = View.VISIBLE
            } else {
                views.accountColorDot.visibility = View.GONE
            }

            // Conversation thread count pill, attachment badge & red flag badge
            if (item.threadCount > 1) {
                views.threadCountPill.text = item.threadCount.toString()
                views.threadCountPill.visibility = View.VISIBLE
            } else {
                views.threadCountPill.visibility = View.GONE
            }
            views.attachmentBadge.visibility = if (item.hasAttachments) View.VISIBLE else View.GONE
            if (item.isFlagged) {
                views.flagBadge.visibility = View.VISIBLE
                if (showInstantActions && !multiSelectMode) {
                    views.flagBadge.isClickable = true
                    views.flagBadge.setOnClickListener {
                        views.flagBadge.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        listener.onInlineToggleFlagClicked(item)
                    }
                } else {
                    views.flagBadge.setOnClickListener(null)
                    views.flagBadge.isClickable = false
                }
            } else {
                views.flagBadge.visibility = View.GONE
                views.flagBadge.setOnClickListener(null)
            }

            val isCallRow = item.source == HubSource.CALL ||
                item.category == HubCategory.MISSED_CALL ||
                item.category == HubCategory.CALL

            val hasNonFallbackTitle = item.title.isNotBlank() || item.appName.isNotBlank()
            val senderName = item.title.ifBlank {
                item.appName.ifBlank {
                    ctx.getString(
                        if (isCallRow) R.string.hub_unknown_caller else R.string.hub_unknown_sender,
                    )
                }
            }
            val singleLineBodyRaw = collapseSingleLine(item.body)
            val displayTitle = if (senderFirst || isCallRow) {
                senderName
            } else {
                item.subText.takeIf { it.isNotBlank() && it != item.appName }
                    ?: singleLineBodyRaw.ifBlank { senderName }
            }
            val titleRanges = highlight?.titleRanges
            if (senderFirst && hasNonFallbackTitle && !titleRanges.isNullOrEmpty()) {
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

            val rowBodyHeightPx = (ROW_BODY_HEIGHT_DP * d).roundToInt()
            views.rowContainer.minimumHeight = rowBodyHeightPx

            val targetIconMarginEnd = if (isCallRow) (9f * d).roundToInt() else (11f * d).roundToInt()
            (views.iconFrame.layoutParams as? LinearLayout.LayoutParams)?.let { ilp ->
                if (ilp.marginEnd != targetIconMarginEnd) {
                    ilp.marginEnd = targetIconMarginEnd
                    views.iconFrame.layoutParams = ilp
                }
            }

            val isSingleHeightRow = isCallRow || previewLines <= 1
            val targetPadTop = if (isSingleHeightRow) 0 else (3.5f * d).roundToInt()
            val targetPadBottom = if (isSingleHeightRow) 0 else (3f * d).roundToInt()
            val padStart = (12f * d).roundToInt()
            val padEnd = (8f * d).roundToInt()
            if (views.contentWrap.paddingTop != targetPadTop ||
                views.contentWrap.paddingBottom != targetPadBottom
            ) {
                views.contentWrap.setPadding(padStart, targetPadTop, padEnd, targetPadBottom)
            }
            val desiredContainerHeight = if (isSingleHeightRow) {
                rowBodyHeightPx
            } else if (lockedRowHeightPx > 0 &&
                (matchesPostReturnTarget(item, lockedForItemId) ||
                    matchesPostReturnTarget(item, animatingItemId))
            ) {
                lockedRowHeightPx
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            if (views.rowContainer.layoutParams.height != desiredContainerHeight) {
                views.rowContainer.layoutParams.height = desiredContainerHeight
            }

            if (isCallRow) {
                views.callDivider.setBackgroundColor(
                    ContextCompat.getColor(ctx, R.color.bb10_hub_triage_divider),
                )
                views.callDivider.visibility = View.VISIBLE
                val callBodyRanges = highlight?.bodyRanges
                if (!callBodyRanges.isNullOrEmpty() && singleLineBodyRaw.isNotBlank() && previewLines > 0) {
                    views.bodyView.isSingleLine = true
                    views.bodyView.maxLines = 1
                    views.bodyView.ellipsize = TextUtils.TruncateAt.END
                    views.bodyView.isHorizontalFadingEdgeEnabled = false
                    views.bodyView.setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_text_secondary))
                    val spannedCall = SpannableString(singleLineBodyRaw)
                    applyHighlightRanges(spannedCall, callBodyRanges, offset = 0, color = accentBlue)
                    views.bodyView.setText(spannedCall, TextView.BufferType.SPANNABLE)
                    views.bodyView.visibility = View.VISIBLE
                } else {
                    views.bodyView.text = ""
                    views.bodyView.visibility = View.GONE
                }
            } else if (previewLines <= 0) {
                views.callDivider.visibility = View.GONE
                views.bodyView.text = ""
                views.bodyView.visibility = View.GONE
            } else {
                views.callDivider.visibility = View.GONE

                if (previewLines == 1) {
                    views.bodyView.isSingleLine = true
                    views.bodyView.maxLines = 1
                    views.bodyView.ellipsize = null
                    views.bodyView.isHorizontalFadingEdgeEnabled = true
                } else {
                    views.bodyView.isSingleLine = false
                    val effectiveMaxLines = if (lockedBodyMaxLines > 0 &&
                        (matchesPostReturnTarget(item, lockedForItemId) ||
                            matchesPostReturnTarget(item, animatingItemId))
                    ) {
                        lockedBodyMaxLines.coerceIn(1, previewLines)
                    } else {
                        previewLines
                    }
                    views.bodyView.maxLines = effectiveMaxLines
                    views.bodyView.ellipsize = TextUtils.TruncateAt.END
                    views.bodyView.isHorizontalFadingEdgeEnabled = false
                }

                val basePreviewText = if (previewLines == 1) {
                    singleLineBodyRaw
                } else {
                    item.fullBody.ifBlank { item.body }.trim()
                }
                val singleLineBody = if (!senderFirst && displayTitle != senderName) {
                    if (basePreviewText.isNotEmpty() && basePreviewText != displayTitle) {
                        "$senderName — $basePreviewText"
                    } else {
                        senderName
                    }
                } else {
                    basePreviewText
                }
                val bodyRanges = if (senderFirst && previewLines == 1) highlight?.bodyRanges else null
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
                        ContextCompat.getColor(ctx, R.color.bb10_hub_text_secondary),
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

            // Align timeView vertically: top-aligned (baseline ~60px) on 2-line rows AND 1-line
            // BB10 Call rows (Screenshot 1 Row 5), or centered on 0-preview non-call rows.
            (views.timeView.layoutParams as? LinearLayout.LayoutParams)?.let { tlp ->
                val topAlignTime = views.bodyView.visibility == View.VISIBLE || isCallRow
                val targetGravity = if (topAlignTime) Gravity.TOP else Gravity.CENTER_VERTICAL
                val targetTopMargin = if (topAlignTime) (9.5f * d).roundToInt() else 0
                if (tlp.gravity != targetGravity || tlp.topMargin != targetTopMargin) {
                    tlp.gravity = targetGravity
                    tlp.topMargin = targetTopMargin
                    views.timeView.layoutParams = tlp
                }
            }
            views.timeView.alpha = 1f
            views.timeView.visibility = View.VISIBLE

            // Post-Return 3-Second Inline Sub-Options: ONLY shown on the single row the user just
            // returned from viewing; expands inlineActionsSlot from right edge to push timeView
            // leftward without ever covering or fading timeView!
            val isPostReturnActiveRow = showInstantActions &&
                !multiSelectMode &&
                matchesPostReturnTarget(item, activePostReturnItemId)
            if (isPostReturnActiveRow) {
                activePostReturnItemId = item.id
                bindInlineActionControls(item)
                if (matchesPostReturnTarget(item, pendingAnimateEnterItemId)) {
                    pendingAnimateEnterItemId = null
                    startPostReturnEnterAnimation(item)
                } else if (isAnimatingPostReturnIn && matchesPostReturnTarget(item, animatingItemId)) {
                    animatingItemId = item.id
                    if (lockedForItemId != null) {
                        lockedForItemId = item.id
                    }
                } else {
                    cancelPostReturnAnimatorOnly()
                    isAnimatingPostReturnIn = false
                    isAnimatingPostReturnOut = false
                    animatingItemId = item.id
                    val targetW = computeInlineActionsTargetWidth()
                    currentTargetWidthPx = targetW
                    views.inlineActionsSlot.visibility = View.VISIBLE
                    views.inlineActionsContainer.visibility = View.VISIBLE
                    applyPostReturnFraction(1f, targetW)
                }
            } else if (!(matchesPostReturnTarget(item, exitingPostReturnItemId) &&
                    views.inlineActionsSlot.visibility == View.VISIBLE)
            ) {
                clearPostReturnActionsImmediate()
            }

            views.root.setOnClickListener {
                listener.onItemClicked(item)
            }
            views.root.setOnLongClickListener {
                views.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                listener.onItemLongPressStarted(item, lastDownRawX, lastDownRawY)
                true
            }
        }

        fun animatePostReturnActionsIn(item: HubItem) {
            if (!showInstantActions || multiSelectMode || !matchesPostReturnTarget(item, activePostReturnItemId)) {
                clearPostReturnActionsImmediate()
                return
            }
            activePostReturnItemId = item.id
            pendingAnimateEnterItemId = null
            val ctx = views.root.context
            val isSelectedOrHighlighted =
                item.id == highlightedItemId || (multiSelectMode && item.id in mutableSelectedIds)
            val rowBgColor = ContextCompat.getColor(
                ctx,
                if (isSelectedOrHighlighted) {
                    R.color.bb10_hub_surface_selected
                } else {
                    R.color.bb10_hub_surface
                },
            )
            views.inlineActionsSlot.setBackgroundColor(rowBgColor)
            views.inlineActionsContainer.setBackgroundColor(rowBgColor)
            bindInlineActionControls(item)
            if (isAnimatingPostReturnIn && matchesPostReturnTarget(item, animatingItemId)) {
                animatingItemId = item.id
                if (lockedForItemId != null) {
                    lockedForItemId = item.id
                }
                return
            }
            startPostReturnEnterAnimation(item)
        }

        fun animatePostReturnActionsOut(item: HubItem) {
            if (views.inlineActionsSlot.visibility != View.VISIBLE || currentPostReturnFraction <= 0.001f) {
                if (matchesPostReturnTarget(item, exitingPostReturnItemId)) {
                    exitingPostReturnItemId = null
                }
                clearPostReturnActionsImmediate()
                return
            }
            val targetId = item.id
            val startFraction = currentPostReturnFraction.coerceIn(0.01f, 1f)
            val targetW = currentTargetWidthPx.takeIf { it > 0 } ?: computeInlineActionsTargetWidth()
            currentTargetWidthPx = targetW
            exitingPostReturnItemId = targetId
            cancelPostReturnAnimatorOnly()
            animatingItemId = targetId
            isAnimatingPostReturnIn = false
            isAnimatingPostReturnOut = true

            val durationMs = (POST_RETURN_ANIM_DURATION_MS * startFraction)
                .roundToInt()
                .toLong()
                .coerceAtLeast(1L)
            val animator = ValueAnimator.ofFloat(startFraction, 0f).apply {
                duration = durationMs
                interpolator = postReturnExitInterpolator
                addUpdateListener { anim ->
                    applyPostReturnFraction(anim.animatedValue as Float, targetW)
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var ended = false

                        private fun finishExit() {
                            if (ended) return
                            ended = true
                            if (postReturnAnimator === this@apply) {
                                postReturnAnimator = null
                            }
                            if (exitingPostReturnItemId == targetId) {
                                exitingPostReturnItemId = null
                            }
                            if (animatingItemId == targetId &&
                                !matchesPostReturnTarget(item, activePostReturnItemId)
                            ) {
                                clearPostReturnActionsImmediate()
                            }
                        }

                        override fun onAnimationCancel(animation: Animator) {
                            finishExit()
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            finishExit()
                        }
                    },
                )
            }
            postReturnAnimator = animator
            animator.start()
        }

        fun clearPostReturnActionsImmediate() {
            val d = views.root.resources.displayMetrics.density
            val prevAnimId = animatingItemId
            cancelPostReturnAnimatorOnly()
            if (prevAnimId != null && exitingPostReturnItemId == prevAnimId) {
                exitingPostReturnItemId = null
            }
            animatingItemId = null
            isAnimatingPostReturnIn = false
            isAnimatingPostReturnOut = false
            currentPostReturnFraction = 0f
            currentTargetWidthPx = 0
            views.inlineActionsSlot.layoutParams.let { lp ->
                if (lp.width != 0) {
                    lp.width = 0
                }
            }
            views.inlineActionsSlot.visibility = View.GONE
            views.inlineActionsContainer.visibility = View.GONE
            views.inlineActionsContainer.alpha = 0f
            views.inlineActionsContainer.translationX = POST_RETURN_SLIDE_DP * d
            views.quickActionCol.setOnClickListener(null)
            views.quickActionCol.setOnLongClickListener(null)
            views.deleteCol.setOnClickListener(null)
            views.deleteCol.setOnLongClickListener(null)
            releaseRowHeightLock()
            views.timeView.alpha = 1f
            views.timeView.visibility = View.VISIBLE
        }

        fun onDetachedFromWindow() {
            if (postReturnAnimator != null) {
                val animId = animatingItemId
                if (animId != null && animId == activePostReturnItemId) {
                    cancelPostReturnAnimatorOnly()
                    isAnimatingPostReturnIn = false
                    isAnimatingPostReturnOut = false
                    val targetW = currentTargetWidthPx.takeIf { it > 0 } ?: computeInlineActionsTargetWidth()
                    currentTargetWidthPx = targetW
                    applyPostReturnFraction(1f, targetW)
                } else {
                    clearPostReturnActionsImmediate()
                }
            }
        }

        private fun startPostReturnEnterAnimation(item: HubItem) {
            val itemId = item.id
            val resumeFraction = if (matchesPostReturnTarget(item, animatingItemId) &&
                views.inlineActionsSlot.visibility == View.VISIBLE
            ) {
                currentPostReturnFraction.coerceIn(0f, 0.99f)
            } else {
                0f
            }
            if (resumeFraction == 0f) {
                lockRestingRowHeightIfNeeded(itemId)
            }
            cancelPostReturnAnimatorOnly()

            val targetW = computeInlineActionsTargetWidth()
            currentTargetWidthPx = targetW
            animatingItemId = itemId
            isAnimatingPostReturnIn = true
            isAnimatingPostReturnOut = false

            views.inlineActionsSlot.visibility = View.VISIBLE
            views.inlineActionsContainer.visibility = View.VISIBLE
            views.timeView.alpha = 1f
            views.timeView.visibility = View.VISIBLE
            applyPostReturnFraction(resumeFraction, targetW)

            val durationMs = (POST_RETURN_ANIM_DURATION_MS * (1f - resumeFraction))
                .roundToInt()
                .toLong()
                .coerceAtLeast(1L)
            val animator = ValueAnimator.ofFloat(resumeFraction, 1f).apply {
                duration = durationMs
                interpolator = postReturnEnterInterpolator
                addUpdateListener { anim ->
                    applyPostReturnFraction(anim.animatedValue as Float, targetW)
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                            if (postReturnAnimator === this@apply) {
                                postReturnAnimator = null
                                isAnimatingPostReturnIn = false
                            }
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (postReturnAnimator === this@apply) {
                                postReturnAnimator = null
                            }
                            if (!cancelled && isAnimatingPostReturnIn) {
                                isAnimatingPostReturnIn = false
                                val curAnimId = animatingItemId
                                if (curAnimId != null && curAnimId == activePostReturnItemId) {
                                    applyPostReturnFraction(1f, targetW)
                                }
                            }
                        }
                    },
                )
            }
            postReturnAnimator = animator
            animator.start()
        }

        private fun computeInlineActionsTargetWidth(): Int {
            val d = views.root.resources.displayMetrics.density
            val defaultBtnW = (INLINE_ACTION_BTN_WIDTH_DP * d).roundToInt()
            var explicitSum = 0
            for (i in 0 until views.inlineActionsContainer.childCount) {
                val child = views.inlineActionsContainer.getChildAt(i) ?: continue
                if (child.visibility == View.GONE) continue
                val lpW = child.layoutParams?.width ?: 0
                explicitSum += if (lpW > 0) lpW else defaultBtnW
            }
            if (explicitSum > 0) return explicitSum
            views.inlineActionsContainer.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            return views.inlineActionsContainer.measuredWidth.coerceAtLeast(defaultBtnW * 2)
        }

        private fun applyPostReturnFraction(fraction: Float, targetW: Int) {
            val f = fraction.coerceIn(0f, 1f)
            currentPostReturnFraction = f
            val d = views.root.resources.displayMetrics.density
            val slidePx = POST_RETURN_SLIDE_DP * d
            val slotW = (targetW * f).roundToInt().coerceIn(0, targetW)

            if (f > 0f) {
                if (views.inlineActionsSlot.visibility != View.VISIBLE) {
                    views.inlineActionsSlot.visibility = View.VISIBLE
                }
                if (views.inlineActionsContainer.visibility != View.VISIBLE) {
                    views.inlineActionsContainer.visibility = View.VISIBLE
                }
            }
            if (views.inlineActionsContainer.layoutParams.width != targetW) {
                views.inlineActionsContainer.layoutParams.width = targetW
            }
            val slotLp = views.inlineActionsSlot.layoutParams
            if (slotLp.width != slotW) {
                slotLp.width = slotW
                views.inlineActionsSlot.requestLayout()
            }
            views.inlineActionsContainer.alpha = f
            views.inlineActionsContainer.translationX = (1f - f) * slidePx
            views.timeView.alpha = 1f
            views.timeView.visibility = View.VISIBLE
        }

        private fun lockRestingRowHeightIfNeeded(itemId: String) {
            if (lockedRowHeightPx > 0) return
            if (!views.rowContainer.isAttachedToWindow || views.rowContainer.isLayoutRequested) {
                return
            }
            val measuredH = views.rowContainer.height
            if (measuredH > 0) {
                lockedRowHeightPx = measuredH
                lockedForItemId = itemId
                lockedForPreviewLines = previewLines
                views.rowContainer.layoutParams.height = measuredH
            }
            if (previewLines > 1 &&
                views.bodyView.visibility == View.VISIBLE &&
                !views.bodyView.isSingleLine &&
                views.bodyView.lineCount > 0
            ) {
                lockedBodyMaxLines = views.bodyView.lineCount.coerceIn(1, previewLines)
                lockedForItemId = itemId
                lockedForPreviewLines = previewLines
                views.bodyView.maxLines = lockedBodyMaxLines
            }
        }

        private fun releaseRowHeightLock() {
            val d = views.root.resources.displayMetrics.density
            val restingHeight = if (previewLines <= 1) {
                (ROW_BODY_HEIGHT_DP * d).roundToInt()
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            val needsRowRelease = lockedRowHeightPx > 0 ||
                views.rowContainer.layoutParams.height != restingHeight
            lockedRowHeightPx = 0
            lockedForItemId = null
            lockedForPreviewLines = -1
            if (needsRowRelease) {
                views.rowContainer.layoutParams.height = restingHeight
                views.rowContainer.requestLayout()
            }
            if (lockedBodyMaxLines > 0) {
                lockedBodyMaxLines = 0
                if (!views.bodyView.isSingleLine && previewLines > 1) {
                    views.bodyView.maxLines = previewLines
                }
            }
        }

        private fun cancelPostReturnAnimatorOnly() {
            postReturnAnimator?.let { anim ->
                postReturnAnimator = null
                anim.removeAllUpdateListeners()
                anim.removeAllListeners()
                anim.cancel()
            }
        }

        private fun bindInlineActionControls(item: HubItem) {
            val ctx = views.root.context
            val accentBlue = ContextCompat.getColor(ctx, R.color.bb10_accent)
            val triageDivColor = ContextCompat.getColor(ctx, R.color.bb10_hub_triage_divider)
            val triageIconTint = ContextCompat.getColor(ctx, R.color.bb10_hub_header_icon)
            val flagRed = ContextCompat.getColor(ctx, R.color.bb10_splat_red)

            val workLocked = HubWorkProfileGuard.isWorkProfileLockedOrQuiet(ctx, item.userId)
            val copyBlocked = workLocked ||
                HubWorkProfileGuard.isCrossProfileCopyBlocked(ctx, item.userId)
            val isCalendarRow = !workLocked && item.category == HubCategory.CALENDAR
            val hasOtp = !copyBlocked && !item.otpCode.isNullOrEmpty()
            val canReplyRow = !workLocked && (
                item.canInlineReply ||
                    item.isNativeMail ||
                    item.source == HubSource.SMS ||
                    item.source == HubSource.MMS ||
                    item.category == HubCategory.SMS
                )

            views.quickActionDivider.setBackgroundColor(triageDivColor)
            when {
                isCalendarRow -> {
                    views.quickActionIcon.setImageDrawable(
                        HubCategoryIcons.createDrawable(
                            HubCategoryIcons.Glyph.CALENDAR_CHECK,
                            accentBlue,
                        ),
                    )
                    views.quickActionCol.contentDescription =
                        ctx.getString(R.string.hub_calendar_rsvp_accept)
                    views.quickActionCol.setOnClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        listener.onInlineCalendarRsvpClicked(item)
                    }
                    views.quickActionCol.setOnLongClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        listener.onInlineToggleFlagClicked(item)
                        true
                    }
                }
                hasOtp -> {
                    views.quickActionIcon.setImageDrawable(
                        HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.COPY, triageIconTint),
                    )
                    val copyRes = if (item.isPickupCode) {
                        R.string.hub_context_copy_pickup
                    } else {
                        R.string.hub_context_copy_otp
                    }
                    views.quickActionCol.contentDescription =
                        ctx.getString(copyRes, item.otpCode.orEmpty())
                    views.quickActionCol.setOnClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        listener.onInlineReplyOrOtpClicked(item)
                    }
                    views.quickActionCol.setOnLongClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        listener.onInlineToggleFlagClicked(item)
                        true
                    }
                }
                canReplyRow -> {
                    views.quickActionIcon.setImageDrawable(
                        HubCategoryIcons.createDrawable(
                            HubCategoryIcons.Glyph.QUICK_REPLY_BADGE,
                            triageIconTint,
                        ),
                    )
                    views.quickActionCol.contentDescription =
                        ctx.getString(R.string.hub_reply_button)
                    views.quickActionCol.setOnClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        listener.onInlineReplyOrOtpClicked(item)
                    }
                    views.quickActionCol.setOnLongClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        if (item.isNativeMail) {
                            listener.onInlineFileFolderClicked(item)
                        } else {
                            listener.onInlineToggleFlagClicked(item)
                        }
                        true
                    }
                }
                else -> {
                    views.quickActionIcon.setImageDrawable(
                        HubCategoryIcons.createDrawable(
                            HubCategoryIcons.Glyph.FLAG,
                            if (item.isFlagged) flagRed else triageIconTint,
                        ),
                    )
                    views.quickActionCol.contentDescription =
                        ctx.getString(R.string.hub_action_flag)
                    views.quickActionCol.setOnClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        listener.onInlineToggleFlagClicked(item)
                    }
                    views.quickActionCol.setOnLongClickListener {
                        views.quickActionCol.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        listener.onInlineFileFolderClicked(item)
                        true
                    }
                }
            }

            views.deleteColDivider.setBackgroundColor(triageDivColor)
            views.deleteColIcon.setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.TRASH, triageIconTint),
            )
            views.deleteCol.setOnClickListener {
                views.deleteCol.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener.onInlineDeleteClicked(item)
            }
            views.deleteCol.setOnLongClickListener {
                views.deleteCol.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                if (item.isNativeMail) {
                    listener.onInlineFileFolderClicked(item)
                } else {
                    listener.onInlineToggleFlagClicked(item)
                }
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
        private const val PAYLOAD_POST_RETURN_ENTER = "post_return_enter"
        private const val PAYLOAD_POST_RETURN_EXIT = "post_return_exit"
        private const val PAYLOAD_POST_RETURN_CLEAR = "post_return_clear"

        private const val ROW_BODY_HEIGHT_DP = 50f
        private const val POST_RETURN_SLIDE_DP = 18f
        private const val INLINE_ACTION_BTN_WIDTH_DP = 64.5f
        private const val INLINE_ACTION_ICON_SIZE_DP = 23f
        const val POST_RETURN_ANIM_DURATION_MS = 360L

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
