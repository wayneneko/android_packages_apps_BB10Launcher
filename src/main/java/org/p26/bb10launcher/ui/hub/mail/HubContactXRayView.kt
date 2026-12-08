/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub.mail

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.ContactsContract
import android.text.TextUtils
import android.text.format.DateUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCalendarEvent
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubContactXRayResult
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.hub.HubWorkProfileGuard
import org.p26.bb10launcher.ui.hub.HubCategoryIcons
import java.util.Locale

/**
 * BlackBerry 10 OS 10.3 Phase 2 Contact X-Ray (`透视往来`) Overlay:
 * - Displays contact avatar (photo or monogram), display name, clickable phone/email chips,
 *   and quick **Call / SMS / Email** buttons.
 * - Five unified cross-channel history tabs: `全部往来`, `通话`, `短信`, `邮件/社交`, `共同日程`.
 */
class HubContactXRayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : BB10MailSheetBase(context, attrs, defStyleAttr) {

    enum class XRayTab {
        ALL,
        CALLS,
        SMS,
        MAIL_SOCIAL,
        SHARED_CALENDAR,
    }

    private sealed class XRayRow {
        data class ItemRow(val item: HubItem) : XRayRow()
        data class EventRow(val event: HubCalendarEvent) : XRayRow()
    }

    var onCallNumber: ((String) -> Unit)? = null
    var onComposeSms: ((String) -> Unit)? = null
    var onComposeEmail: ((String) -> Unit)? = null
    var onHubItemClicked: ((HubItem) -> Unit)? = null
    var onCalendarEventClicked: ((HubCalendarEvent) -> Unit)? = null

    private var uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
    private val primaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_primary)
    private val secondaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_secondary)

    private val avatarMonogramView: TextView
    private val avatarPhotoView: ImageView
    private val contactNameView: TextView
    private val chipsRow: LinearLayout
    private val callBtn: TextView
    private val smsBtn: TextView
    private val emailBtn: TextView
    private val tabsRow: LinearLayout
    private val recyclerView: RecyclerView
    private val emptyView: TextView
    private val adapter = XRayAdapter()

    private var currentResult: HubContactXRayResult? = null
    private var activeTab: XRayTab = XRayTab.ALL

    init {
        headerTitleView.text = tr("联系人往来透视", "Contact X-Ray")

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. Contact Profile Card Header
        val profileCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
            setPadding(dp(16f), dp(14f), dp(16f), dp(12f))
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val avatarFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(52f), dp(52f)).apply { marginEnd = dp(14f) }
        }
        avatarMonogramView = TextView(context).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentColor)
            }
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        avatarPhotoView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = GONE
            clipToOutline = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.LTGRAY)
            }
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        avatarFrame.addView(avatarMonogramView)
        avatarFrame.addView(avatarPhotoView)

        val identityCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        contactNameView = TextView(context).apply {
            textSize = 18f
            setTextColor(primaryTextColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val chipsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4f) }
        }
        chipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        chipsScroll.addView(chipsRow)
        identityCol.addView(contactNameView)
        identityCol.addView(chipsScroll)

        topRow.addView(avatarFrame)
        topRow.addView(identityCol)
        profileCard.addView(topRow)

        // Quick Actions Row: Call / SMS / Email
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12f) }
        }
        callBtn = buildQuickActionBtn(tr("📞 拨号", "📞 Call")) {
            val phone = currentResult?.phoneNumbers?.firstOrNull() ?: return@buildQuickActionBtn
            if (onCallNumber != null) {
                onCallNumber?.invoke(phone)
            } else {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", phone, null)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
            }
        }
        smsBtn = buildQuickActionBtn(tr("💬 发短信", "💬 SMS")) {
            val phone = currentResult?.phoneNumbers?.firstOrNull() ?: return@buildQuickActionBtn
            if (onComposeSms != null) {
                onComposeSms?.invoke(phone)
            } else {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", phone, null)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
            }
        }
        emailBtn = buildQuickActionBtn(tr("✉ 发邮件", "✉ Email")) {
            val email = currentResult?.emailAddresses?.firstOrNull() ?: return@buildQuickActionBtn
            if (onComposeEmail != null) {
                onComposeEmail?.invoke(email)
            } else {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", email, null)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
            }
        }
        actionsRow.addView(callBtn)
        actionsRow.addView(smsBtn)
        actionsRow.addView(emailBtn)
        profileCard.addView(actionsRow)
        col.addView(profileCard)
        col.addView(buildDivider())

        // 2. Five Cross-Channel History Tabs
        val tabsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_section_bg))
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }
        tabsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabsScroll.addView(tabsRow)
        col.addView(tabsScroll)
        col.addView(buildDivider())

        // 3. History List
        val listFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        recyclerView = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@HubContactXRayView.adapter
            clipToPadding = false
            setPadding(0, 0, 0, dp(24f))
        }
        emptyView = TextView(context).apply {
            textSize = 14f
            setTextColor(secondaryTextColor)
            gravity = Gravity.CENTER
            setPadding(dp(24f), dp(32f), dp(24f), dp(32f))
            visibility = GONE
        }
        listFrame.addView(recyclerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        listFrame.addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        col.addView(listFrame)

        bodyHost.addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onDetachedFromWindow() {
        uiScope.cancel()
        super.onDetachedFromWindow()
    }

    /**
     * Renders a pre-queried [HubContactXRayResult] from `HubRepository.queryContactXRay(...)`.
     */
    fun showXRayResult(result: HubContactXRayResult) {
        if (uiScope.coroutineContext[Job]?.isCancelled == true) {
            uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
        currentResult = result
        activeTab = XRayTab.ALL
        bindProfileHeader(result)
        rebuildTabs()
        refreshVisibleRows()
        openSheetAnimated()
    }

    /**
     * Convenience entry point building [HubContactXRayResult] from a contact name, address/phone,
     * and candidate Hub items / calendar events (with async `ContactsContract` enrichment).
     */
    fun showContact(
        displayName: String,
        primaryAddress: String?,
        matchingItems: List<HubItem>,
        sharedEvents: List<HubCalendarEvent> = emptyList(),
    ) {
        val phones = LinkedHashSet<String>()
        val emails = LinkedHashSet<String>()
        if (!primaryAddress.isNullOrBlank()) {
            if (primaryAddress.contains('@')) emails.add(primaryAddress.trim())
            else phones.add(primaryAddress.trim())
        }
        for (item in matchingItems) {
            val addr = item.contactAddress?.trim().orEmpty()
            if (addr.isNotEmpty()) {
                if (addr.contains('@')) emails.add(addr) else phones.add(addr)
            }
        }
        val calls = matchingItems.filter {
            it.source == HubSource.CALL || it.category == HubCategory.CALL || it.category == HubCategory.MISSED_CALL
        }
        val sms = matchingItems.filter {
            it.source == HubSource.SMS || it.source == HubSource.MMS || it.category == HubCategory.SMS
        }
        val mailSocial = matchingItems.filter { it !in calls && it !in sms }

        val initial = HubContactXRayResult(
            displayName = displayName.ifBlank { primaryAddress ?: context.getString(R.string.hub_unknown_sender) },
            phoneNumbers = phones.toList(),
            emailAddresses = emails.toList(),
            allItems = matchingItems.sortedByDescending { it.timestampMs },
            callItems = calls.sortedByDescending { it.timestampMs },
            smsItems = sms.sortedByDescending { it.timestampMs },
            mailAndSocialItems = mailSocial.sortedByDescending { it.timestampMs },
            sharedEvents = sharedEvents.sortedBy { it.beginMs },
        )
        showXRayResult(initial)
        enrichFromContactsProviderAsync(initial)
    }

    private fun enrichFromContactsProviderAsync(base: HubContactXRayResult) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        uiScope.launch {
            val enriched = withContext(Dispatchers.IO) {
                val phones = LinkedHashSet(base.phoneNumbers)
                val emails = LinkedHashSet(base.emailAddresses)
                var photoUri: String? = base.photoUri
                val nameArg = base.displayName.trim()
                if (nameArg.isNotEmpty()) {
                    runCatching {
                        context.contentResolver.query(
                            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                            arrayOf(
                                ContactsContract.CommonDataKinds.Phone.NUMBER,
                                ContactsContract.CommonDataKinds.Phone.PHOTO_URI,
                            ),
                            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} = ?",
                            arrayOf(nameArg),
                            null,
                        )?.use { c ->
                            while (c.moveToNext()) {
                                c.getString(0)?.trim()?.takeIf { it.isNotEmpty() }?.let { phones.add(it) }
                                if (photoUri == null) photoUri = c.getString(1)
                            }
                        }
                    }
                    runCatching {
                        context.contentResolver.query(
                            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                            arrayOf(
                                ContactsContract.CommonDataKinds.Email.ADDRESS,
                                ContactsContract.CommonDataKinds.Email.PHOTO_URI,
                            ),
                            "${ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY} = ?",
                            arrayOf(nameArg),
                            null,
                        )?.use { c ->
                            while (c.moveToNext()) {
                                c.getString(0)?.trim()?.takeIf { it.contains('@') }?.let { emails.add(it) }
                                if (photoUri == null) photoUri = c.getString(1)
                            }
                        }
                    }
                }
                base.copy(
                    photoUri = photoUri,
                    phoneNumbers = phones.toList(),
                    emailAddresses = emails.toList(),
                )
            }
            if (currentResult?.displayName == base.displayName) {
                currentResult = enriched
                bindProfileHeader(enriched)
            }
        }
    }

    private fun bindProfileHeader(res: HubContactXRayResult) {
        contactNameView.text = res.displayName
        val firstChar = res.displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        avatarMonogramView.text = firstChar
        avatarPhotoView.visibility = GONE

        val photoStr = res.photoUri
        if (!photoStr.isNullOrBlank()) {
            uiScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(Uri.parse(photoStr))?.use {
                            BitmapFactory.decodeStream(it)
                        }
                    }.getOrNull()
                }
                if (bmp != null) {
                    avatarPhotoView.setImageBitmap(bmp)
                    avatarPhotoView.visibility = VISIBLE
                }
            }
        }

        chipsRow.removeAllViews()
        for (phone in res.phoneNumbers) {
            chipsRow.addView(buildAddressChip("📞 $phone") { onCallNumber?.invoke(phone) })
        }
        for (email in res.emailAddresses) {
            chipsRow.addView(buildAddressChip("✉ $email") { onComposeEmail?.invoke(email) })
        }

        callBtn.isEnabled = res.phoneNumbers.isNotEmpty()
        callBtn.alpha = if (res.phoneNumbers.isNotEmpty()) 1f else 0.45f
        smsBtn.isEnabled = res.phoneNumbers.isNotEmpty()
        smsBtn.alpha = if (res.phoneNumbers.isNotEmpty()) 1f else 0.45f
        emailBtn.isEnabled = res.emailAddresses.isNotEmpty()
        emailBtn.alpha = if (res.emailAddresses.isNotEmpty()) 1f else 0.45f
    }

    private fun buildAddressChip(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 11.5f
            setTextColor(secondaryTextColor)
            background = createSecondaryButtonBg()
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6f) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
    }

    private fun buildQuickActionBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(primaryTextColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = createSecondaryButtonBg()
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f).apply { marginEnd = dp(6f) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
    }

    private fun rebuildTabs() {
        tabsRow.removeAllViews()
        val res = currentResult
        val specs = listOf(
            XRayTab.ALL to tr(
                "全部往来 (${(res?.allItems?.size ?: 0) + (res?.sharedEvents?.size ?: 0)})",
                "All (${(res?.allItems?.size ?: 0) + (res?.sharedEvents?.size ?: 0)})",
            ),
            XRayTab.CALLS to tr("通话 (${res?.callItems?.size ?: 0})", "Calls (${res?.callItems?.size ?: 0})"),
            XRayTab.SMS to tr("短信 (${res?.smsItems?.size ?: 0})", "SMS (${res?.smsItems?.size ?: 0})"),
            XRayTab.MAIL_SOCIAL to tr(
                "邮件/社交 (${res?.mailAndSocialItems?.size ?: 0})",
                "Mail/Social (${res?.mailAndSocialItems?.size ?: 0})",
            ),
            XRayTab.SHARED_CALENDAR to tr(
                "共同日程 (${res?.sharedEvents?.size ?: 0})",
                "Shared Events (${res?.sharedEvents?.size ?: 0})",
            ),
        )
        for ((tab, label) in specs) {
            val active = tab == activeTab
            val chip = TextView(context).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (active) Color.WHITE else primaryTextColor)
                background = createChipBg(active, accentColor)
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6f) }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    activeTab = tab
                    rebuildTabs()
                    refreshVisibleRows()
                }
            }
            tabsRow.addView(chip)
        }
    }

    private fun refreshVisibleRows() {
        val res = currentResult
        val rows = ArrayList<XRayRow>()
        if (res != null) {
            when (activeTab) {
                XRayTab.ALL -> {
                    for (ev in res.sharedEvents) rows.add(XRayRow.EventRow(ev))
                    for (it in res.allItems) rows.add(XRayRow.ItemRow(it))
                }
                XRayTab.CALLS -> res.callItems.forEach { rows.add(XRayRow.ItemRow(it)) }
                XRayTab.SMS -> res.smsItems.forEach { rows.add(XRayRow.ItemRow(it)) }
                XRayTab.MAIL_SOCIAL -> res.mailAndSocialItems.forEach { rows.add(XRayRow.ItemRow(it)) }
                XRayTab.SHARED_CALENDAR -> res.sharedEvents.forEach { rows.add(XRayRow.EventRow(it)) }
            }
        }
        adapter.submit(rows)
        if (rows.isEmpty()) {
            emptyView.text = tr("暂无该渠道的历史往来记录", "No communication history in this tab")
            emptyView.visibility = VISIBLE
        } else {
            emptyView.visibility = GONE
        }
    }

    private inner class XRayAdapter : RecyclerView.Adapter<XRayViewHolder>() {
        private var rows: List<XRayRow> = emptyList()

        fun submit(newRows: List<XRayRow>) {
            rows = newRows
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): XRayViewHolder {
            val wrap = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = createBorderlessRipple()
                setPadding(dp(16f), dp(11f), dp(16f), dp(11f))
            }
            val icon = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { marginEnd = dp(12f) }
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8f)
                }
            }
            val titleTv = TextView(context).apply {
                textSize = 14f
                setTextColor(primaryTextColor)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val bodyTv = TextView(context).apply {
                textSize = 13f
                setTextColor(secondaryTextColor)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(titleTv)
            textCol.addView(bodyTv)

            val timeTv = TextView(context).apply {
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_time_text))
            }

            row.addView(icon)
            row.addView(textCol)
            row.addView(timeTv)
            wrap.addView(row)
            wrap.addView(buildDivider())
            return XRayViewHolder(wrap, row, icon, titleTv, bodyTv, timeTv)
        }

        override fun onBindViewHolder(holder: XRayViewHolder, position: Int) {
            holder.bind(rows[position])
        }

        override fun getItemCount(): Int = rows.size
    }

    private inner class XRayViewHolder(
        root: View,
        private val clickRow: View,
        private val iconView: ImageView,
        private val titleView: TextView,
        private val bodyView: TextView,
        private val timeView: TextView,
    ) : RecyclerView.ViewHolder(root) {

        fun bind(entry: XRayRow) {
            when (entry) {
                is XRayRow.ItemRow -> {
                    val item = entry.item
                    val unreadGold = ContextCompat.getColor(context, R.color.bb10_hub_icon_unread_gold)
                    val (glyph, tint) = HubCategoryIcons.resolveRowGlyphAndColor(
                        item = item,
                        unreadGold = unreadGold,
                        readGray = ContextCompat.getColor(context, R.color.bb10_hub_icon_read_gray),
                        missedRed = ContextCompat.getColor(context, R.color.bb10_hub_call_missed),
                        answeredTeal = ContextCompat.getColor(context, R.color.bb10_hub_call_answered),
                        accentBlue = accentColor,
                    )
                    iconView.setImageDrawable(HubCategoryIcons.createDrawable(glyph, tint))
                    titleView.text = item.appName.ifBlank { item.title }
                    val workLocked = HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId)
                    if (workLocked) {
                        bodyView.text = context.getString(R.string.hub_work_profile_locked_mask)
                    } else {
                        val durSuffix = if (item.formattedCallDuration.isNotBlank()) {
                            " (${item.formattedCallDuration})"
                        } else if (item.callDurationSec > 0L) {
                            String.format(Locale.US, " (%dm %ds)", item.callDurationSec / 60, item.callDurationSec % 60)
                        } else {
                            ""
                        }
                        bodyView.text = item.body + durSuffix
                    }
                    timeView.text = DateUtils.formatDateTime(
                        context,
                        item.timestampMs,
                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME,
                    )
                    clickRow.setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onHubItemClicked?.invoke(item)
                    }
                }
                is XRayRow.EventRow -> {
                    val ev = entry.event
                    val calOrange = ContextCompat.getColor(context, R.color.bb10_hub_cat_calendar)
                    iconView.setImageDrawable(
                        HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.BELL, calOrange),
                    )
                    titleView.text = "📅 ${ev.title}"
                    val range = DateUtils.formatDateRange(
                        context,
                        ev.beginMs,
                        ev.endMs,
                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
                    )
                    bodyView.text = if (ev.location.isNotBlank()) "$range • ${ev.location}" else range
                    timeView.text = if (ev.durationMinutes > 0) "${ev.durationMinutes}m" else ""
                    clickRow.setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onCalendarEventClicked?.invoke(ev)
                    }
                }
            }
        }
    }
}
