/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.util.IconLoader
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

sealed class HubTimelineRow {
    abstract val stableId: String

    data class DateHeader(
        val dayKey: String,
        val label: String,
    ) : HubTimelineRow() {
        override val stableId: String = "hdr:$dayKey"
    }

    data class Message(
        val item: HubItem,
    ) : HubTimelineRow() {
        override val stableId: String = item.id
    }
}

/**
 * High-contrast BlackBerry 10.3 Hub timeline adapter with:
 * - Locale-aware date section separators ("Today", "Yesterday", "Wed, Nov 18")
 * - Left-edge 4dp category color strip
 * - App icon, bold unread typography, BB10 red '*' splat indicator, smart timestamp
 * - Inline "Reply" pill for notifications exposing RemoteInput actions
 */
class HubTimelineAdapter(
    context: Context,
    private val iconLoader: IconLoader,
    private val listener: RowListener,
) : ListAdapter<HubTimelineRow, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    interface RowListener {
        fun onItemClicked(item: HubItem)
        fun onItemLongClicked(item: HubItem)
        fun onInlineReplyClicked(item: HubItem)
    }

    private val appContext = context.applicationContext
    private val timeFormat = DateFormat.getTimeFormat(appContext)
    private val headerDateFormat = SimpleDateFormat(
        DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEMMMd"),
        Locale.getDefault(),
    )
    private val olderTimestampFormat = SimpleDateFormat(
        DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMMdHm"),
        Locale.getDefault(),
    )
    private val reusableCal = Calendar.getInstance()
    private val reusableNowCal = Calendar.getInstance()
    private val reusableDate = Date()

    fun submitHubItems(context: Context, items: List<HubItem>) {
        if (items.isEmpty()) {
            submitList(emptyList())
            return
        }

        val rows = ArrayList<HubTimelineRow>(items.size + 6)
        val nowMs = System.currentTimeMillis()
        reusableNowCal.timeInMillis = nowMs
        val todayYear = reusableNowCal.get(Calendar.YEAR)
        val todayDay = reusableNowCal.get(Calendar.DAY_OF_YEAR)

        val yesterdayCal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            add(Calendar.DAY_OF_YEAR, -1)
        }
        val yesterdayYear = yesterdayCal.get(Calendar.YEAR)
        val yesterdayDay = yesterdayCal.get(Calendar.DAY_OF_YEAR)

        var lastDayKey: String? = null

        for (item in items) {
            reusableCal.timeInMillis = item.timestampMs
            val year = reusableCal.get(Calendar.YEAR)
            val dayOfYear = reusableCal.get(Calendar.DAY_OF_YEAR)
            val dayKey = "$year-$dayOfYear"

            if (dayKey != lastDayKey) {
                lastDayKey = dayKey
                val label = when {
                    year == todayYear && dayOfYear == todayDay ->
                        context.getString(R.string.hub_date_today)
                    year == yesterdayYear && dayOfYear == yesterdayDay ->
                        context.getString(R.string.hub_date_yesterday)
                    else -> {
                        reusableDate.time = item.timestampMs
                        headerDateFormat.format(reusableDate)
                    }
                }
                rows.add(HubTimelineRow.DateHeader(dayKey, label))
            }
            rows.add(HubTimelineRow.Message(item))
        }
        submitList(rows)
    }

    /**
     * Refreshes relative timestamps (e.g., "Now" -> "14:25") without disturbing layout.
     */
    fun refreshRelativeTimestamps() {
        val count = itemCount
        if (count > 0) {
            notifyItemRangeChanged(0, count, PAYLOAD_TIME_REFRESH)
        }
    }

    fun getMessageAt(adapterPosition: Int): HubItem? {
        if (adapterPosition !in 0 until itemCount) return null
        return (getItem(adapterPosition) as? HubTimelineRow.Message)?.item
    }

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is HubTimelineRow.DateHeader -> TYPE_HEADER
            is HubTimelineRow.Message -> TYPE_MESSAGE
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            TYPE_HEADER -> HeaderViewHolder(createHeaderView(parent.context))
            else -> MessageViewHolder(createMessageRowView(parent.context))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is HubTimelineRow.DateHeader -> (holder as HeaderViewHolder).bind(row)
            is HubTimelineRow.Message -> (holder as MessageViewHolder).bind(row.item)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_TIME_REFRESH }) {
            val row = getItem(position)
            if (row is HubTimelineRow.Message && holder is MessageViewHolder) {
                holder.bindTimeOnly(row.item)
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private fun createHeaderView(context: Context): TextView {
        val d = context.resources.displayMetrics.density
        return TextView(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            textSize = 11.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding((14 * d).toInt(), (5 * d).toInt(), (14 * d).toInt(), (5 * d).toInt())
        }
    }

    private fun createMessageRowView(context: Context): MessageRowViews {
        val d = context.resources.displayMetrics.density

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
            gravity = Gravity.TOP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        // Signature BB10 4dp vertical category color bar flush on left edge
        val categoryStrip = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                (4 * d).toInt(),
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rowContainer.addView(categoryStrip)

        val contentWrap = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding((10 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        val iconFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams((36 * d).toInt(), (36 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
                topMargin = (2 * d).toInt()
            }
            clipChildren = false
            clipToPadding = false
        }

        val appIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams((32 * d).toInt(), (32 * d).toInt(), Gravity.CENTER)
        }
        val splatBadge = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_splat)
            layoutParams = FrameLayout.LayoutParams((13 * d).toInt(), (13 * d).toInt(), Gravity.TOP or Gravity.END)
            visibility = View.GONE
        }
        iconFrame.addView(appIcon)
        iconFrame.addView(splatBadge)
        contentWrap.addView(iconFrame)

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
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
            textSize = 14.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * d).toInt()
            }
        }
        val timeView = TextView(context).apply {
            textSize = 11.5f
            maxLines = 1
        }
        topLine.addView(titleView)
        topLine.addView(timeView)
        textCol.addView(topLine)

        val bodyView = TextView(context).apply {
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(1.5f * d, 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (2 * d).toInt()
            }
        }
        textCol.addView(bodyView)

        val metaLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (4 * d).toInt()
            }
        }
        val metaView = TextView(context).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * d).toInt()
            }
        }
        val replyButton = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_hub_reply_pill)
            setPadding((8 * d).toInt(), (3 * d).toInt(), (10 * d).toInt(), (3 * d).toInt())
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        val replyIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_hub_reply)
            layoutParams = LinearLayout.LayoutParams((13 * d).toInt(), (13 * d).toInt()).apply {
                marginEnd = (4 * d).toInt()
            }
        }
        val replyLabel = TextView(context).apply {
            text = context.getString(R.string.hub_reply_button)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_accent))
            textSize = 11f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        replyButton.addView(replyIcon)
        replyButton.addView(replyLabel)

        metaLine.addView(metaView)
        metaLine.addView(replyButton)
        textCol.addView(metaLine)

        contentWrap.addView(textCol)
        rowContainer.addView(contentWrap)
        root.addView(rowContainer)

        val divider = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                maxOf(1, (0.75f * d).toInt()),
                Gravity.BOTTOM,
            ).apply {
                marginStart = (4 * d).toInt()
            }
        }
        root.addView(divider)

        return MessageRowViews(
            root = root,
            categoryStrip = categoryStrip,
            appIcon = appIcon,
            splatBadge = splatBadge,
            titleView = titleView,
            timeView = timeView,
            bodyView = bodyView,
            metaView = metaView,
            replyButton = replyButton,
            divider = divider,
        )
    }

    private class MessageRowViews(
        val root: FrameLayout,
        val categoryStrip: View,
        val appIcon: ImageView,
        val splatBadge: ImageView,
        val titleView: TextView,
        val timeView: TextView,
        val bodyView: TextView,
        val metaView: TextView,
        val replyButton: View,
        val divider: View,
    )

    private class HeaderViewHolder(private val textView: TextView) : RecyclerView.ViewHolder(textView) {
        fun bind(header: HubTimelineRow.DateHeader) {
            val ctx = textView.context
            textView.setBackgroundColor(ContextCompat.getColor(ctx, R.color.bb10_hub_section_bg))
            textView.setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_text_secondary))
            textView.text = header.label
        }
    }

    private inner class MessageViewHolder(
        private val views: MessageRowViews,
    ) : RecyclerView.ViewHolder(views.root) {

        fun bind(item: HubItem) {
            val ctx = views.root.context
            val unread = !item.isRead

            views.root.translationX = 0f
            views.root.setBackgroundColor(
                ContextCompat.getColor(
                    ctx,
                    if (unread) R.color.bb10_hub_surface_unread else R.color.bb10_hub_surface,
                ),
            )
            views.divider.setBackgroundColor(ContextCompat.getColor(ctx, R.color.bb10_hub_divider))
            views.categoryStrip.setBackgroundColor(
                ContextCompat.getColor(ctx, item.category.stripColorRes),
            )
            views.appIcon.setImageBitmap(iconLoader.getPackageIcon(item.packageName, item.userId))
            views.splatBadge.visibility = if (unread) View.VISIBLE else View.GONE

            views.titleView.text = item.title
            views.titleView.setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_text_primary))
            views.titleView.setTypeface(
                Typeface.DEFAULT,
                if (unread) Typeface.BOLD else Typeface.NORMAL,
            )

            bindTimeOnly(item)

            views.bodyView.text = item.body
            views.bodyView.visibility = if (item.body.isNotEmpty()) View.VISIBLE else View.GONE
            views.bodyView.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (unread) R.color.bb10_hub_text_primary else R.color.bb10_hub_text_secondary,
                ),
            )

            val metaText = if (item.subText.isNotEmpty() && item.subText != item.appName) {
                "${item.appName} • ${item.subText}"
            } else {
                item.appName
            }
            views.metaView.text = metaText
            views.metaView.setTextColor(ContextCompat.getColor(ctx, R.color.bb10_hub_text_tertiary))

            if (item.canInlineReply) {
                views.replyButton.visibility = View.VISIBLE
                views.replyButton.setOnClickListener { listener.onInlineReplyClicked(item) }
            } else {
                views.replyButton.visibility = View.GONE
                views.replyButton.setOnClickListener(null)
            }

            views.root.setOnClickListener { listener.onItemClicked(item) }
            views.root.setOnLongClickListener {
                listener.onItemLongClicked(item)
                true
            }
        }

        fun bindTimeOnly(item: HubItem) {
            val ctx = views.root.context
            val unread = !item.isRead
            views.timeView.text = formatSmartTimestamp(ctx, item.timestampMs)
            views.timeView.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (unread) R.color.bb10_accent else R.color.bb10_hub_text_tertiary,
                ),
            )
        }
    }

    private fun formatSmartTimestamp(context: Context, timestampMs: Long): String {
        val now = System.currentTimeMillis()
        val diff = now - timestampMs
        if (diff in 0..59_999L) {
            return context.getString(R.string.hub_time_now)
        }
        reusableCal.timeInMillis = timestampMs
        reusableNowCal.timeInMillis = now
        val sameDay = reusableCal.get(Calendar.YEAR) == reusableNowCal.get(Calendar.YEAR) &&
            reusableCal.get(Calendar.DAY_OF_YEAR) == reusableNowCal.get(Calendar.DAY_OF_YEAR)
        reusableDate.time = timestampMs
        return if (sameDay) {
            timeFormat.format(reusableDate)
        } else {
            olderTimestampFormat.format(reusableDate)
        }
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_MESSAGE = 1
        private const val PAYLOAD_TIME_REFRESH = "time_refresh"

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<HubTimelineRow>() {
            override fun areItemsTheSame(oldItem: HubTimelineRow, newItem: HubTimelineRow): Boolean {
                return oldItem.stableId == newItem.stableId
            }

            override fun areContentsTheSame(oldItem: HubTimelineRow, newItem: HubTimelineRow): Boolean {
                return oldItem == newItem
            }
        }
    }
}
