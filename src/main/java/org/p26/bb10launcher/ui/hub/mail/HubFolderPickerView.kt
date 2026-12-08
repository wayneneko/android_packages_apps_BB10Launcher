/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub.mail

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.mail.MailFolder
import org.p26.bb10launcher.hub.mail.MailFolderRole
import org.p26.bb10launcher.hub.mail.MailHubController
import org.p26.bb10launcher.hub.mail.MailKeyCodec
import java.util.Locale

/**
 * BlackBerry 10 OS 10.3 Smart Folder Filing Overlay (triggered via Instant Action or physical `I` key):
 * - Displays top **"Suggested Folders" (`智能推荐归档`)** learned from historical `sender -> folder`
 *   filing patterns in `bb10_hub_mail_v1.db`.
 * - Live incremental folder search bar + full IMAP / JMAP server folder hierarchy.
 */
class HubFolderPickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : BB10MailSheetBase(context, attrs, defStyleAttr) {

    var onFolderFiled: ((mailKey: String, targetFolder: String) -> Unit)? = null

    private val controller = MailHubController.getInstance(context)
    private var uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var folderLoadJob: Job? = null

    private val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
    private val primaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_primary)
    private val secondaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_secondary)

    private val targetMsgSummaryView: TextView
    private val searchInput: EditText
    private val suggestedHeaderView: TextView
    private val suggestedContainer: LinearLayout
    private val allFoldersHeaderView: TextView
    private val allFoldersContainer: LinearLayout
    private val loadingStatusView: TextView

    private var activeMailKey: String = ""
    private var activeAccountId: Long = -1L
    private var currentFolderPath: String = ""
    private var activeSenderAddress: String = ""
    private var allFolders: List<MailFolder> = emptyList()
    private var suggestedFolders: List<MailFolder> = emptyList()

    init {
        headerTitleView.text = tr("归档至文件夹 (I)", "File to Folder (I)")

        val rootCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        targetMsgSummaryView = TextView(context).apply {
            textSize = 13f
            setTextColor(secondaryTextColor)
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_banner_bg))
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        rootCol.addView(targetMsgSummaryView)

        val searchBoxWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
        }
        searchInput = EditText(context).apply {
            hint = tr("搜索服务器文件夹…", "Search folders…")
            textSize = 14f
            setTextColor(primaryTextColor)
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            background = createInputFieldBg()
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        renderFolderLists(s?.toString().orEmpty())
                    }
                },
            )
        }
        searchBoxWrap.addView(searchInput)
        rootCol.addView(searchBoxWrap)

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(20f))
        }

        suggestedHeaderView = buildSectionHeader(tr("★ 智能推荐文件夹 (按往来习惯)", "★ Suggested Folders"))
        suggestedContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        allFoldersHeaderView = buildSectionHeader(tr("全部文件夹", "All Folders"))
        allFoldersContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        loadingStatusView = TextView(context).apply {
            textSize = 13.5f
            setTextColor(secondaryTextColor)
            gravity = Gravity.CENTER
            setPadding(dp(16f), dp(24f), dp(16f), dp(24f))
            visibility = GONE
        }

        listCol.addView(suggestedHeaderView)
        listCol.addView(suggestedContainer)
        listCol.addView(allFoldersHeaderView)
        listCol.addView(allFoldersContainer)
        listCol.addView(loadingStatusView)
        scroll.addView(listCol)
        rootCol.addView(scroll)

        bodyHost.addView(rootCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun close() {
        folderLoadJob?.cancel()
        folderLoadJob = null
        super.close()
    }

    override fun onDetachedFromWindow() {
        folderLoadJob?.cancel()
        folderLoadJob = null
        uiScope.cancel()
        super.onDetachedFromWindow()
    }

    fun openForHubItem(item: HubItem) {
        if (!item.isNativeMail) {
            Toast.makeText(
                context,
                tr("仅原生邮箱消息支持服务器文件夹归档", "Server folder filing applies to native email items"),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        openForMailKey(item.id)
    }

    fun openForMailKey(mailKey: String) {
        val parsed = MailKeyCodec.decode(mailKey) ?: return
        if (uiScope.coroutineContext[Job]?.isCancelled == true) {
            uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
        folderLoadJob?.cancel()

        activeMailKey = mailKey
        activeAccountId = parsed.accountId
        currentFolderPath = parsed.folderPath
        activeSenderAddress = ""

        controller.getCachedAccount(parsed.accountId)?.let { cachedAcc ->
            setHeaderAppearance(
                bgColor = ContextCompat.getColor(context, R.color.bb10_hub_header_bg),
                bottomRuleColor = cachedAcc.colorArgb,
                lightContentOnDarkBg = false,
            )
        }

        targetMsgSummaryView.text = tr("正在读取邮件信息…", "Loading message…")
        searchInput.setText("")

        allFolders = emptyList()
        suggestedFolders = emptyList()
        loadingStatusView.text = tr("正在加载文件夹列表…", "Loading folders…")
        loadingStatusView.visibility = VISIBLE
        renderFolderLists("")
        openSheetAnimated()

        folderLoadJob = uiScope.launch {
            val (msg, acc, foldersAndSuggested) = withContext(Dispatchers.IO) {
                val loadedMsg = controller.getMessageByHubKey(mailKey)
                val loadedAcc = controller.getAccount(parsed.accountId)
                val sender = loadedMsg?.fromAddress.orEmpty()
                val loadedFolders = controller.getFoldersForAccount(parsed.accountId, forceRefresh = false)
                    .ifEmpty { controller.getFoldersForAccount(parsed.accountId, forceRefresh = true) }
                    .filter { it.fullPath != currentFolderPath }
                val suggested = controller.getSuggestedFolders(
                    accountId = parsed.accountId,
                    fromAddress = sender,
                    limit = 3,
                ).filter { it.fullPath != currentFolderPath }
                Triple(loadedMsg, loadedAcc, loadedFolders to suggested)
            }

            if (!isShowing || activeMailKey != mailKey) return@launch
            activeSenderAddress = msg?.fromAddress.orEmpty()
            if (acc != null) {
                setHeaderAppearance(
                    bgColor = ContextCompat.getColor(context, R.color.bb10_hub_header_bg),
                    bottomRuleColor = acc.colorArgb,
                    lightContentOnDarkBg = false,
                )
            }
            targetMsgSummaryView.text = if (msg != null) {
                "${msg.fromName.ifBlank { msg.fromAddress }} — ${msg.subject.ifBlank { "(No Subject)" }}"
            } else {
                mailKey
            }

            allFolders = foldersAndSuggested.first
            suggestedFolders = foldersAndSuggested.second
            loadingStatusView.visibility = if (allFolders.isEmpty()) VISIBLE else GONE
            if (allFolders.isEmpty()) {
                loadingStatusView.text = tr("未找到可归档的目标文件夹", "No destination folders available")
            }
            renderFolderLists(searchInput.text?.toString().orEmpty())
        }
    }

    private fun renderFolderLists(query: String) {
        val q = query.trim().lowercase(Locale.ROOT)
        suggestedContainer.removeAllViews()
        allFoldersContainer.removeAllViews()

        val showSuggested = q.isEmpty() && suggestedFolders.isNotEmpty()
        suggestedHeaderView.visibility = if (showSuggested) VISIBLE else GONE
        suggestedContainer.visibility = if (showSuggested) VISIBLE else GONE
        if (showSuggested) {
            for (folder in suggestedFolders) {
                suggestedContainer.addView(buildFolderRow(folder, isSuggested = true))
                suggestedContainer.addView(buildDivider())
            }
        }

        val filtered = if (q.isEmpty()) {
            allFolders
        } else {
            allFolders.filter {
                it.displayName.lowercase(Locale.ROOT).contains(q) ||
                    it.fullPath.lowercase(Locale.ROOT).contains(q)
            }
        }

        allFoldersHeaderView.visibility = if (filtered.isNotEmpty()) VISIBLE else GONE
        for (folder in filtered) {
            allFoldersContainer.addView(buildFolderRow(folder, isSuggested = false))
            allFoldersContainer.addView(buildDivider())
        }
    }

    private fun buildFolderRow(folder: MailFolder, isSuggested: Boolean): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = createBorderlessRipple()
            minimumHeight = dp(48f)
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                executeMoveToFolder(folder)
            }
        }

        val badgeIcon = TextView(context).apply {
            text = when (folder.role) {
                MailFolderRole.INBOX -> "📥"
                MailFolderRole.ARCHIVE -> "🗄"
                MailFolderRole.SENT -> "📤"
                MailFolderRole.DRAFTS -> "📝"
                MailFolderRole.TRASH -> "🗑"
                MailFolderRole.CUSTOM -> if (isSuggested) "★" else "📁"
            }
            textSize = 15f
            setTextColor(if (isSuggested) accentColor else primaryTextColor)
            layoutParams = LinearLayout.LayoutParams(dp(28f), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(context).apply {
            text = folder.displayName
            textSize = 14.5f
            setTextColor(if (isSuggested) accentColor else primaryTextColor)
            typeface = Typeface.create(
                "sans-serif-medium",
                if (isSuggested) Typeface.BOLD else Typeface.NORMAL,
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(titleTv)
        if (folder.fullPath != folder.displayName) {
            val pathTv = TextView(context).apply {
                text = folder.fullPath
                textSize = 11.5f
                setTextColor(secondaryTextColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            textCol.addView(pathTv)
        }

        row.addView(badgeIcon)
        row.addView(textCol)

        if (folder.unreadCount > 0) {
            val countPill = TextView(context).apply {
                text = folder.unreadCount.toString()
                textSize = 11.5f
                setTextColor(Color.WHITE)
                background = createPrimaryButtonBg(accentColor)
                setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            }
            row.addView(countPill)
        }
        return row
    }

    private fun executeMoveToFolder(folder: MailFolder) {
        val key = activeMailKey
        if (key.isEmpty()) return
        loadingStatusView.text = tr(
            "正在移动至「${folder.displayName}」…",
            "Moving to ${folder.displayName}…",
        )
        loadingStatusView.visibility = VISIBLE
        uiScope.launch {
            val res = controller.moveMessageToFolder(key, folder.fullPath)
            res.onSuccess {
                Toast.makeText(
                    context,
                    tr("已归档至 ${folder.displayName}", "Filed to ${folder.displayName}"),
                    Toast.LENGTH_SHORT,
                ).show()
                onFolderFiled?.invoke(key, folder.fullPath)
                close()
            }.onFailure { err ->
                loadingStatusView.text = tr("归档失败：${err.message}", "Move failed: ${err.message}")
            }
        }
    }
}
