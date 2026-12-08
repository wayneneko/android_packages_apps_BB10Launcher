/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub.mail

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.mail.HubAttachmentCategory
import org.p26.bb10launcher.hub.mail.HubAttachmentEntry
import org.p26.bb10launcher.hub.mail.HubAttachmentSource
import org.p26.bb10launcher.hub.mail.MailHubController
import java.util.Locale

/**
 * BlackBerry 10 OS 10.3 Phase 2 Global Attachment View (`Attachment View`, physical shortcut `A`):
 * - Unified cross-channel attachment browser covering Native Email accounts, MMS media parts,
 *   System Downloads, and Bluetooth received files.
 * - Five category tabs: `全部`, `PDF/文档`, `表格`, `图片`, `压缩包/其他`
 * - Instant search bar, file size / date / color-coded source account pill, one-tap on-demand
 *   IMAP/POP3/JMAP attachment download, and safe `MediaStore` `content://` system viewer launch.
 */
class HubAttachmentBrowserView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : BB10MailSheetBase(context, attrs, defStyleAttr) {

    private data class TabSpec(
        val key: String,
        val labelZh: String,
        val labelEn: String,
    )

    private val controller = MailHubController.getInstance(context)
    private var uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var queryJob: Job? = null

    private val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
    private val primaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_primary)
    private val secondaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_secondary)

    private val tabsRow: LinearLayout
    private val searchInput: EditText
    private val recyclerView: RecyclerView
    private val emptyStateView: TextView
    private val adapter = AttachmentListAdapter()

    private val downloadingIds = HashSet<String>()
    private var activeCategoryKey: String = "ALL"

    private val tabs = listOf(
        TabSpec("ALL", "全部", "All"),
        TabSpec("PDF_DOC", "PDF/文档", "PDF & Docs"),
        TabSpec("SPREADSHEET", "表格", "Sheets"),
        TabSpec("IMAGE", "图片", "Images"),
        TabSpec("ARCHIVE_OTHER", "压缩包/其他", "Archives & Other"),
    )

    init {
        headerTitleView.text = tr("全局附件中心 (A)", "Attachment View (A)")

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. Filter Tabs Bar
        val tabScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_section_bg))
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }
        tabsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabScroll.addView(tabsRow)
        col.addView(tabScroll)
        col.addView(buildDivider())

        // 2. Search Input Bar
        val searchWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }
        searchInput = EditText(context).apply {
            hint = tr("搜索附件名称、发件人或来源账户…", "Search filename, sender, or source…")
            textSize = 14f
            setTextColor(primaryTextColor)
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            background = createInputFieldBg()
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        scheduleReload(120L)
                    }
                },
            )
        }
        searchWrap.addView(searchInput)
        col.addView(searchWrap)
        col.addView(buildDivider())

        // 3. List + Empty State
        val listFrame = android.widget.FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        recyclerView = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@HubAttachmentBrowserView.adapter
            clipToPadding = false
            setPadding(0, 0, 0, dp(24f))
        }
        emptyStateView = TextView(context).apply {
            textSize = 14f
            setTextColor(secondaryTextColor)
            gravity = Gravity.CENTER
            setPadding(dp(24f), dp(32f), dp(24f), dp(32f))
            visibility = GONE
        }
        listFrame.addView(recyclerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        listFrame.addView(emptyStateView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        col.addView(listFrame)

        bodyHost.addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        rebuildTabs()
    }

    override fun onDetachedFromWindow() {
        uiScope.cancel()
        super.onDetachedFromWindow()
    }

    fun open(initialQuery: String = "", initialCategoryKey: String = "ALL") {
        if (uiScope.coroutineContext[Job]?.isCancelled == true) {
            uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
        activeCategoryKey = initialCategoryKey
        rebuildTabs()
        if (searchInput.text?.toString() != initialQuery) {
            searchInput.setText(initialQuery)
        }
        scheduleReload(0L)
        openSheetAnimated()
    }

    fun refreshList() {
        scheduleReload(0L)
    }

    private fun rebuildTabs() {
        tabsRow.removeAllViews()
        for (spec in tabs) {
            val active = spec.key == activeCategoryKey
            val chip = TextView(context).apply {
                text = tr(spec.labelZh, spec.labelEn)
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
                    activeCategoryKey = spec.key
                    rebuildTabs()
                    scheduleReload(0L)
                }
            }
            tabsRow.addView(chip)
        }
    }

    private fun scheduleReload(delayMs: Long) {
        queryJob?.cancel()
        queryJob = uiScope.launch {
            if (delayMs > 0L) delay(delayMs)
            val q = searchInput.text?.toString().orEmpty()
            val results = controller.queryGlobalAttachments(
                category = activeCategoryKey,
                query = q,
            )
            adapter.submit(results)
            if (results.isEmpty()) {
                emptyStateView.text = tr(
                    "暂无匹配的附件（支持原生邮箱、彩信、系统下载及蓝牙接收文件）",
                    "No matching attachments across Email, MMS, Downloads, or Bluetooth",
                )
                emptyStateView.visibility = VISIBLE
            } else {
                emptyStateView.visibility = GONE
            }
        }
    }

    private fun onAttachmentClicked(entry: HubAttachmentEntry) {
        if (entry.source == HubAttachmentSource.MAIL &&
            (!entry.isDownloaded || entry.contentUri.isNullOrBlank())
        ) {
            if (downloadingIds.contains(entry.id)) return
            downloadingIds.add(entry.id)
            adapter.notifyDataSetChanged()
            uiScope.launch {
                val res = controller.downloadMailAttachment(
                    accountId = entry.mailAccountId,
                    folderPath = entry.mailFolderPath ?: "INBOX",
                    uid = entry.mailUid,
                    partId = entry.mailPartId ?: "1",
                )
                downloadingIds.remove(entry.id)
                res.onSuccess { uri ->
                    scheduleReload(0L)
                    openSystemViewer(uri, entry.mimeType, entry.fileName)
                }.onFailure { err ->
                    adapter.notifyDataSetChanged()
                    Toast.makeText(
                        context,
                        tr("附件下载失败：${err.message}", "Download failed: ${err.message}"),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            return
        }

        val uriStr = entry.contentUri
        if (!uriStr.isNullOrBlank()) {
            openSystemViewer(Uri.parse(uriStr), entry.mimeType, entry.fileName)
        } else {
            Toast.makeText(context, tr("文件不可用", "File URI unavailable"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun openSystemViewer(uri: Uri, mimeType: String, fileName: String) {
        val resolvedMime = mimeType.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: guessMimeFromName(fileName)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, resolvedMime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val launched = runCatching {
            context.startActivity(viewIntent)
            true
        }.getOrElse {
            runCatching {
                val wildcard = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "*/*")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(wildcard)
                true
            }.getOrDefault(false)
        }
        if (!launched) {
            Toast.makeText(
                context,
                tr("未安装可打开此格式 ($resolvedMime) 的应用", "No app found to open $resolvedMime"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun guessMimeFromName(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "txt", "log", "md", "csv" -> "text/plain"
            "html", "htm" -> "text/html"
            "doc", "docx" -> "application/msword"
            "xls", "xlsx" -> "application/vnd.ms-excel"
            "ppt", "pptx" -> "application/vnd.ms-powerpoint"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> "*/*"
        }
    }

    private inner class AttachmentListAdapter : RecyclerView.Adapter<AttachmentViewHolder>() {
        private var items: List<HubAttachmentEntry> = emptyList()

        fun submit(newItems: List<HubAttachmentEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AttachmentViewHolder {
            val rowWrap = LinearLayout(context).apply {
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
                setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
            }
            val badge = TextView(context).apply {
                textSize = 11f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { marginEnd = dp(12f) }
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8f)
                }
            }
            val nameTv = TextView(context).apply {
                textSize = 14.5f
                setTextColor(primaryTextColor)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val metaTv = TextView(context).apply {
                textSize = 12f
                setTextColor(secondaryTextColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val sourcePill = TextView(context).apply {
                textSize = 11f
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(6f), dp(1.5f), dp(6f), dp(1.5f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(3f) }
            }
            textCol.addView(nameTv)
            textCol.addView(metaTv)
            textCol.addView(sourcePill)

            val actionBtn = TextView(context).apply {
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            }

            row.addView(badge)
            row.addView(textCol)
            row.addView(actionBtn)
            rowWrap.addView(row)
            rowWrap.addView(buildDivider())
            return AttachmentViewHolder(rowWrap, row, badge, nameTv, metaTv, sourcePill, actionBtn)
        }

        override fun onBindViewHolder(holder: AttachmentViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size
    }

    private inner class AttachmentViewHolder(
        root: View,
        private val clickRow: View,
        private val badgeView: TextView,
        private val nameView: TextView,
        private val metaView: TextView,
        private val sourcePillView: TextView,
        private val actionBtn: TextView,
    ) : RecyclerView.ViewHolder(root) {

        fun bind(entry: HubAttachmentEntry) {
            val (badgeText, badgeColor) = when (entry.category) {
                HubAttachmentCategory.PDF -> "PDF" to 0xFFDC2626.toInt()
                HubAttachmentCategory.DOCUMENT -> "DOC" to 0xFF1D4ED8.toInt()
                HubAttachmentCategory.SPREADSHEET -> "XLS" to 0xFF15803D.toInt()
                HubAttachmentCategory.IMAGE -> "IMG" to 0xFF7C3AED.toInt()
                HubAttachmentCategory.ARCHIVE -> "ZIP" to 0xFFD97706.toInt()
                HubAttachmentCategory.AUDIO_OTHER -> "FILE" to accentColor
            }
            badgeView.text = badgeText
            badgeView.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 6f * d
                setColor(badgeColor)
            }

            nameView.text = entry.fileName
            val dateStr = DateUtils.formatDateTime(
                context,
                entry.timestampMs,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH,
            )
            val sizeStr = formatFileSize(entry.sizeBytes)
            metaView.text = if (entry.senderOrOwner.isNotBlank()) {
                "$sizeStr • $dateStr • ${entry.senderOrOwner}"
            } else {
                "$sizeStr • $dateStr"
            }

            sourcePillView.text = entry.sourceLabel
            sourcePillView.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 3f * d
                setColor(entry.accountColorArgb)
            }

            val isDownloading = downloadingIds.contains(entry.id)
            val needsDownload = entry.source == HubAttachmentSource.MAIL &&
                (!entry.isDownloaded || entry.contentUri.isNullOrBlank())

            when {
                isDownloading -> {
                    actionBtn.text = tr("下载中…", "Loading…")
                    actionBtn.setTextColor(secondaryTextColor)
                    actionBtn.background = createSecondaryButtonBg()
                }
                needsDownload -> {
                    actionBtn.text = tr("下载", "Download")
                    actionBtn.setTextColor(Color.WHITE)
                    actionBtn.background = createPrimaryButtonBg(accentColor)
                }
                else -> {
                    actionBtn.text = tr("打开", "Open")
                    actionBtn.setTextColor(primaryTextColor)
                    actionBtn.background = createSecondaryButtonBg()
                }
            }

            val trigger = View.OnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onAttachmentClicked(entry)
            }
            clickRow.setOnClickListener(trigger)
            actionBtn.setOnClickListener(trigger)
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "—"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        return String.format(Locale.US, "%.1f MB", kb / 1024.0)
    }
}
