/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub.mail

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.provider.ContactsContract
import android.provider.OpenableColumns
import android.text.Html
import android.text.InputType
import android.text.Spannable
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.MultiAutoCompleteTextView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.hub.mail.BB10AccountColors
import org.p26.bb10launcher.hub.mail.MailAccount
import org.p26.bb10launcher.hub.mail.MailHubController
import org.p26.bb10launcher.hub.mail.MailMessageRecord
import org.p26.bb10launcher.hub.mail.MimeParserAndBuilder
import org.p26.bb10launcher.hub.mail.OutgoingAttachment
import org.p26.bb10launcher.hub.mail.OutgoingMailDraft
import java.util.Locale

/**
 * Authentic BlackBerry 10 OS 10.3 Unified Rich Compose Overlay:
 * - Supports BOTH Native Email accounts (IMAP/POP3/JMAP + SMTP) AND Privileged Direct SMS!
 * - Dynamically tints the top header bar & Send button to the selected **Account's Color Code**
 *   so users never accidentally send from the wrong work/personal account.
 * - Live `ContactsContract` To/Cc/Bcc autocomplete, rich text formatting toolbar (**B**, *I*, <u>U</u>,
 *   Bullet List), URI attachment picker bridge, S/MIME signing toggle, signature auto-insertion,
 *   and Reply (`R`) / Reply-All (`L`) / Forward (`F`) prefill.
 */
class HubRichComposeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : BB10MailSheetBase(context, attrs, defStyleAttr) {

    enum class ComposeMode {
        NEW,
        REPLY,
        REPLY_ALL,
        FORWARD,
    }

    private sealed class SendChannel {
        data class Email(val account: MailAccount) : SendChannel()
        data object DirectSms : SendChannel()
    }

    /** Privileged direct SMS sender callback wired to `HubRepository.sendSmsDirect(address, body)`. */
    var onSendSms: ((address: String, body: String) -> Boolean)? = null

    /** Triggered when the user taps the attachment paperclip icon; Activity passes picked Uri to [addAttachmentFromUri]. */
    var onRequestPickAttachment: (() -> Unit)? = null

    /** Triggered when the user taps "Add Email Account" from the channel selector. */
    var onRequestAddMailAccount: (() -> Unit)? = null

    /** Triggered after an Email or SMS is successfully dispatched. */
    var onMessageSent: (() -> Unit)? = null

    private val controller = MailHubController.getInstance(context)
    private var uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var prefillLoadJob: Job? = null

    private val primaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_primary)
    private val secondaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_secondary)

    private val channelChipsRow: LinearLayout
    private val toInput: MultiAutoCompleteTextView
    private val toggleCcBccBtn: TextView
    private val ccBccContainer: LinearLayout
    private val ccInput: MultiAutoCompleteTextView
    private val bccInput: MultiAutoCompleteTextView
    private val subjectRow: LinearLayout
    private val subjectInput: EditText
    private val formatToolbar: LinearLayout
    private val smimeSignCheck: CheckBox
    private val attachmentsContainer: LinearLayout
    private val bodyInput: EditText
    private val statusText: TextView
    private val sendBtn: TextView

    private var channels: List<SendChannel> = emptyList()
    private var activeChannel: SendChannel = SendChannel.DirectSms
    private var inReplyToHeader: String? = null
    private var referencesHeader: String? = null
    private var currentSignatureBlock: String = ""
    private val pendingAttachments = ArrayList<OutgoingAttachment>()

    private var emailSuggestions: List<String> = emptyList()
    private var phoneSuggestions: List<String> = emptyList()

    init {
        headerTitleView.text = tr("编写消息", "Compose")
        headerSubtitleView.visibility = VISIBLE

        val scroll = ScrollView(context).apply {
            isFillViewport = true
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(10f), dp(14f), dp(20f))
        }

        // 1. Account / SMS Channel Selector Strip
        val channelScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10f) }
        }
        channelChipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        channelScroll.addView(channelChipsRow)
        col.addView(channelScroll)

        // 2. To + [Cc/Bcc] Row
        val toRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        toInput = buildRecipientField(tr("收件人 (姓名、邮箱或号码)…", "To (name, email, or phone)…")).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        toggleCcBccBtn = TextView(context).apply {
            text = "Cc/Bcc"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_accent))
            background = createSecondaryButtonBg()
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6f) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                ccBccContainer.visibility = if (ccBccContainer.visibility == VISIBLE) GONE else VISIBLE
            }
        }
        toRow.addView(toInput)
        toRow.addView(toggleCcBccBtn)
        col.addView(toRow)

        // 3. Collapsible Cc / Bcc
        ccBccContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = GONE
        }
        ccInput = buildRecipientField(tr("抄送 Cc…", "Cc…")).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        bccInput = buildRecipientField(tr("密送 Bcc…", "Bcc…")).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        ccBccContainer.addView(ccInput)
        ccBccContainer.addView(bccInput)
        col.addView(ccBccContainer)

        // 4. Subject Field (Email only)
        subjectRow = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        subjectInput = EditText(context).apply {
            hint = tr("主题 Subject", "Subject")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(primaryTextColor)
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            background = createInputFieldBg()
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
        }
        subjectRow.addView(subjectInput)
        col.addView(subjectRow)

        // 5. Formatting & Attachment Toolbar (Email mode)
        formatToolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        formatToolbar.addView(
            buildFormatButton("B", Typeface.BOLD) { applySpanToSelection(StyleSpan(Typeface.BOLD)) },
        )
        formatToolbar.addView(
            buildFormatButton("I", Typeface.ITALIC) { applySpanToSelection(StyleSpan(Typeface.ITALIC)) },
        )
        formatToolbar.addView(
            buildFormatButton("U", Typeface.NORMAL, underline = true) { applySpanToSelection(UnderlineSpan()) },
        )
        formatToolbar.addView(
            buildFormatButton("• List", Typeface.NORMAL) { insertBulletAtCursor() },
        )
        formatToolbar.addView(
            buildFormatButton(tr("📎 添加附件", "📎 Attach"), Typeface.BOLD) {
                if (onRequestPickAttachment != null) {
                    onRequestPickAttachment?.invoke()
                } else {
                    Toast.makeText(context, tr("附件选择器未就绪", "File picker unavailable"), Toast.LENGTH_SHORT).show()
                }
            },
        )
        smimeSignCheck = CheckBox(context).apply {
            text = "S/MIME"
            textSize = 12f
            setTextColor(primaryTextColor)
            visibility = GONE
        }
        formatToolbar.addView(smimeSignCheck)
        col.addView(formatToolbar)

        // 6. Attached Files List
        attachmentsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        col.addView(attachmentsContainer)

        // 7. Rich Multi-line Body Editor
        bodyInput = EditText(context).apply {
            hint = tr("输入正文内容…", "Write your message…")
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            gravity = Gravity.TOP or Gravity.START
            minLines = 9
            textSize = 15f
            setLineSpacing(3.5f * d, 1f)
            setTextColor(primaryTextColor)
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            background = createInputFieldBg()
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        col.addView(bodyInput)

        statusText = TextView(context).apply {
            textSize = 12.5f
            visibility = GONE
            setPadding(dp(4f), dp(6f), dp(4f), dp(2f))
        }
        col.addView(statusText)

        scroll.addView(col)
        bodyHost.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // Bottom Bar (Cancel + Color-Coded Send)
        bottomBarHost.visibility = VISIBLE
        bottomBarHost.addView(buildDivider())
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }
        val cancelBtn = TextView(context).apply {
            text = context.getString(R.string.action_cancel)
            textSize = 13.5f
            setTextColor(primaryTextColor)
            gravity = Gravity.CENTER
            background = createSecondaryButtonBg()
            layoutParams = LinearLayout.LayoutParams(dp(96f), dp(42f)).apply { marginEnd = dp(8f) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close()
            }
        }
        sendBtn = TextView(context).apply {
            text = context.getString(R.string.hub_instant_reply_send)
            textSize = 14f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = createPrimaryButtonBg(BB10AccountColors.CYAN)
            layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                dispatchSend()
            }
        }
        bottomRow.addView(cancelBtn)
        bottomRow.addView(sendBtn)
        bottomBarHost.addView(bottomRow)
    }

    override fun close() {
        prefillLoadJob?.cancel()
        prefillLoadJob = null
        super.close()
    }

    override fun onDetachedFromWindow() {
        prefillLoadJob?.cancel()
        prefillLoadJob = null
        uiScope.cancel()
        super.onDetachedFromWindow()
    }

    private fun ensureScope() {
        if (uiScope.coroutineContext[Job]?.isCancelled == true) {
            uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
    }

    /**
     * Opens a blank or prefilled unified compose sheet.
     */
    fun openNewCompose(
        defaultTo: String? = null,
        defaultSubject: String? = null,
        defaultBody: String? = null,
        preferSms: Boolean = false,
        preferredAccountId: Long? = null,
    ) {
        ensureScope()
        resetDraftFields()
        reloadChannels(preferSms = preferSms, preferredAccountId = preferredAccountId)

        headerTitleView.text = tr("编写消息", "Compose")
        if (!defaultTo.isNullOrBlank()) {
            toInput.setText("$defaultTo, ")
        }
        if (!defaultSubject.isNullOrBlank()) {
            subjectInput.setText(defaultSubject)
        }
        val initialText = buildInitialBodyWithSignature(defaultBody.orEmpty(), quotedBlock = "")
        bodyInput.setText(initialText)
        bodyInput.setSelection(defaultBody?.length ?: 0)

        loadContactAutocompleteAsync()
        openSheetAnimated()
    }

    /**
     * Opens Reply (`R`), Reply-All (`L`), or Forward (`F`) directly from any [HubItem] without
     * running SQLite queries on the UI thread.
     */
    fun openFromHubItem(item: HubItem, mode: ComposeMode = ComposeMode.REPLY) {
        ensureScope()
        prefillLoadJob?.cancel()
        if (item.isNativeMail) {
            prefillLoadJob = uiScope.launch {
                val record = controller.getMessageByHubKeyAsync(item.id)
                if (record != null) {
                    when (mode) {
                        ComposeMode.NEW -> openNewCompose(preferredAccountId = record.accountId)
                        ComposeMode.REPLY -> openReply(record, replyAll = false)
                        ComposeMode.REPLY_ALL -> openReply(record, replyAll = true)
                        ComposeMode.FORWARD -> openForward(record)
                    }
                } else {
                    openNonNativeFromHubItem(item, mode)
                }
            }
            return
        }
        openNonNativeFromHubItem(item, mode)
    }

    private fun openNonNativeFromHubItem(item: HubItem, mode: ComposeMode) {
        val isSmsItem = item.source == HubSource.SMS ||
            item.source == HubSource.MMS ||
            item.category == HubCategory.SMS
        if (mode == ComposeMode.FORWARD) {
            val fwdBody = "\n\n---------- Forwarded Message ----------\n" +
                "From: ${item.title}\n" +
                "${item.fullBody.ifBlank { item.body }}"
            openNewCompose(
                defaultSubject = "Fwd: ${item.title}",
                defaultBody = fwdBody,
                preferSms = isSmsItem && controller.getAccounts().isEmpty(),
            )
        } else {
            val addr = item.contactAddress.orEmpty()
            openNewCompose(
                defaultTo = addr,
                preferSms = isSmsItem || !addr.contains('@'),
            )
        }
    }

    fun openReply(record: MailMessageRecord, replyAll: Boolean = false) {
        ensureScope()
        resetDraftFields()
        reloadChannels(preferSms = false, preferredAccountId = record.accountId)

        headerTitleView.text = if (replyAll) tr("全部回复", "Reply All") else tr("回复邮件", "Reply")
        val myEmail = (activeChannel as? SendChannel.Email)?.account?.email.orEmpty()

        val replyToAddr = if (record.fromAddress.equals(myEmail, ignoreCase = true) && record.toList.isNotEmpty()) {
            record.toList.first()
        } else {
            record.fromAddress
        }
        if (replyToAddr.isNotBlank()) {
            toInput.setText("$replyToAddr, ")
        }

        if (replyAll) {
            val extraRecipients = (record.toList + record.ccList)
                .filter { addr ->
                    val pure = MimeParserAndBuilder.parseFirstAddress(addr).second.ifBlank { addr }
                    !pure.equals(myEmail, ignoreCase = true) &&
                        !pure.equals(replyToAddr, ignoreCase = true)
                }
                .distinct()
            if (extraRecipients.isNotEmpty()) {
                ccBccContainer.visibility = VISIBLE
                ccInput.setText(extraRecipients.joinToString(", ") + ", ")
            }
        }

        val subj = if (record.subject.startsWith("Re:", ignoreCase = true)) {
            record.subject
        } else {
            "Re: ${record.subject}"
        }
        subjectInput.setText(subj)
        inReplyToHeader = record.messageIdHeader.takeIf { it.isNotBlank() }
        referencesHeader = listOf(record.references, record.messageIdHeader)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .takeIf { it.isNotBlank() }

        val dateStr = DateUtils.formatDateTime(
            context,
            record.timestampMs,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR,
        )
        val quoted = buildString {
            append("\n\nOn $dateStr, ${record.fromName.ifBlank { record.fromAddress }} wrote:\n")
            for (line in record.plainBody.lines().take(60)) {
                append("> ").append(line).append('\n')
            }
        }
        bodyInput.setText(buildInitialBodyWithSignature("", quoted))
        bodyInput.setSelection(0)

        loadContactAutocompleteAsync()
        openSheetAnimated()
    }

    fun openForward(record: MailMessageRecord) {
        ensureScope()
        resetDraftFields()
        reloadChannels(preferSms = false, preferredAccountId = record.accountId)

        headerTitleView.text = tr("转发邮件", "Forward")
        val subj = if (record.subject.startsWith("Fwd:", ignoreCase = true)) {
            record.subject
        } else {
            "Fwd: ${record.subject}"
        }
        subjectInput.setText(subj)

        val dateStr = DateUtils.formatDateTime(
            context,
            record.timestampMs,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR,
        )
        val quoted = buildString {
            append("\n\n---------- Forwarded message ----------\n")
            append("From: ${record.fromName} <${record.fromAddress}>\n")
            append("Date: $dateStr\n")
            append("Subject: ${record.subject}\n")
            if (record.toList.isNotEmpty()) {
                append("To: ${record.toList.joinToString(", ")}\n")
            }
            append("\n")
            append(record.plainBody)
        }
        bodyInput.setText(buildInitialBodyWithSignature("", quoted))
        toInput.requestFocus()

        loadContactAutocompleteAsync()
        openSheetAnimated()
    }

    /**
     * Bridges an Android `ActivityResult` document/media picker [Uri] into the outgoing draft.
     */
    fun addAttachmentFromUri(uri: Uri) {
        ensureScope()
        uiScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val cr = context.contentResolver
                    var displayName = "attachment"
                    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            displayName = c.getString(0)?.takeIf { it.isNotBlank() } ?: displayName
                        }
                    }
                    val mime = cr.getType(uri) ?: "application/octet-stream"
                    val bytes = cr.openInputStream(uri)?.use { stream ->
                        val data = stream.readBytes()
                        if (data.size > MAX_ATTACHMENT_BYTES) {
                            throw IllegalArgumentException("Attachment exceeds 20 MB limit")
                        }
                        data
                    } ?: throw IllegalArgumentException("Cannot read selected file")
                    OutgoingAttachment(fileName = displayName, mimeType = mime, bytes = bytes)
                }
            }
            loaded.onSuccess { att ->
                pendingAttachments.add(att)
                refreshAttachmentsStrip()
            }.onFailure { err ->
                showComposeStatus(err.message ?: "Attachment error", isError = true)
            }
        }
    }

    private fun resetDraftFields() {
        toInput.setText("")
        ccInput.setText("")
        bccInput.setText("")
        ccBccContainer.visibility = GONE
        subjectInput.setText("")
        bodyInput.setText("")
        inReplyToHeader = null
        referencesHeader = null
        currentSignatureBlock = ""
        pendingAttachments.clear()
        refreshAttachmentsStrip()
        statusText.visibility = GONE
        sendBtn.isEnabled = true
    }

    private fun reloadChannels(preferSms: Boolean, preferredAccountId: Long?) {
        val mailAccounts = controller.getAccounts()
        val list = ArrayList<SendChannel>(mailAccounts.size + 1)
        for (acc in mailAccounts) {
            list.add(SendChannel.Email(acc))
        }
        list.add(SendChannel.DirectSms)
        channels = list

        val chosen = when {
            preferSms -> SendChannel.DirectSms
            preferredAccountId != null ->
                list.firstOrNull { (it as? SendChannel.Email)?.account?.id == preferredAccountId }
                    ?: list.first()
            mailAccounts.isNotEmpty() -> SendChannel.Email(mailAccounts.first())
            else -> SendChannel.DirectSms
        }
        selectChannel(chosen, updateSignatureInBody = false)
    }

    private fun selectChannel(channel: SendChannel, updateSignatureInBody: Boolean) {
        val oldSig = currentSignatureBlock
        activeChannel = channel

        when (channel) {
            is SendChannel.Email -> {
                val acc = channel.account
                val headerColor = acc.colorArgb
                val darkRule = darkenColor(headerColor, 0.76f)
                setHeaderAppearance(
                    bgColor = headerColor,
                    bottomRuleColor = darkRule,
                    lightContentOnDarkBg = true,
                )
                headerSubtitleView.text = "${acc.displayName.ifBlank { acc.email }} <${acc.email}>"
                sendBtn.background = createPrimaryButtonBg(headerColor)
                sendBtn.text = tr("发送邮件", "Send Email")

                toggleCcBccBtn.visibility = VISIBLE
                subjectRow.visibility = VISIBLE
                formatToolbar.visibility = VISIBLE
                if (acc.smimeCertAlias.isNotBlank()) {
                    smimeSignCheck.visibility = VISIBLE
                    smimeSignCheck.isChecked = true
                } else {
                    smimeSignCheck.visibility = GONE
                    smimeSignCheck.isChecked = false
                }
                currentSignatureBlock = if (acc.signature.isNotBlank()) "\n\n-- \n${acc.signature}" else ""
            }
            SendChannel.DirectSms -> {
                val smsGold = 0xFFC58B08.toInt()
                setHeaderAppearance(
                    bgColor = smsGold,
                    bottomRuleColor = darkenColor(smsGold, 0.76f),
                    lightContentOnDarkBg = true,
                )
                headerSubtitleView.text = tr("系统特权直发短信 (SmsManager)", "Direct SMS (SmsManager)")
                sendBtn.background = createPrimaryButtonBg(smsGold)
                sendBtn.text = tr("发送短信", "Send SMS")

                toggleCcBccBtn.visibility = GONE
                ccBccContainer.visibility = GONE
                subjectRow.visibility = GONE
                formatToolbar.visibility = GONE
                attachmentsContainer.visibility = GONE
                currentSignatureBlock = ""
            }
        }

        if (updateSignatureInBody) {
            val curText = bodyInput.text?.toString().orEmpty()
            val stripped = if (oldSig.isNotEmpty() && curText.contains(oldSig)) {
                curText.replaceFirst(oldSig, currentSignatureBlock)
            } else if (oldSig.isEmpty() && currentSignatureBlock.isNotEmpty() && !curText.contains("-- \n")) {
                curText + currentSignatureBlock
            } else {
                curText
            }
            if (stripped != curText) {
                bodyInput.setText(stripped)
            }
        }

        rebuildChannelChips()
        bindRecipientAutocompleteAdapter()
    }

    private fun buildInitialBodyWithSignature(leadText: String, quotedBlock: String): String {
        val sig = currentSignatureBlock
        return buildString {
            append(leadText)
            if (sig.isNotEmpty()) append(sig)
            if (quotedBlock.isNotEmpty()) append(quotedBlock)
        }
    }

    private fun rebuildChannelChips() {
        channelChipsRow.removeAllViews()
        for (ch in channels) {
            val isSelected = when {
                ch is SendChannel.Email && activeChannel is SendChannel.Email ->
                    ch.account.id == (activeChannel as SendChannel.Email).account.id
                ch is SendChannel.DirectSms && activeChannel is SendChannel.DirectSms -> true
                else -> false
            }
            val chipColor = when (ch) {
                is SendChannel.Email -> ch.account.colorArgb
                SendChannel.DirectSms -> 0xFFC58B08.toInt()
            }
            val label = when (ch) {
                is SendChannel.Email -> "✉ ${ch.account.displayName.ifBlank { ch.account.email }}"
                SendChannel.DirectSms -> tr("💬 短信 (SMS)", "💬 Direct SMS")
            }
            val chip = TextView(context).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (isSelected) Color.WHITE else primaryTextColor)
                background = createChipBg(isSelected, chipColor)
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6f) }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    selectChannel(ch, updateSignatureInBody = true)
                }
            }
            channelChipsRow.addView(chip)
        }

        val addAccChip = TextView(context).apply {
            text = tr("+ 添加邮箱", "+ Add Email")
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.bb10_accent))
            background = createSecondaryButtonBg()
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onRequestAddMailAccount?.invoke()
            }
        }
        channelChipsRow.addView(addAccChip)
    }

    private fun refreshAttachmentsStrip() {
        attachmentsContainer.removeAllViews()
        if (pendingAttachments.isEmpty() || activeChannel is SendChannel.DirectSms) {
            attachmentsContainer.visibility = GONE
            return
        }
        attachmentsContainer.visibility = VISIBLE
        for ((index, att) in pendingAttachments.withIndex()) {
            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = createSecondaryButtonBg()
                setPadding(dp(10f), dp(6f), dp(8f), dp(6f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(4f) }
            }
            val sizeKb = String.format(Locale.US, "%.1f KB", att.bytes.size / 1024.0)
            val nameTv = TextView(context).apply {
                text = "📎 ${att.fileName} ($sizeKb)"
                textSize = 12.5f
                setTextColor(primaryTextColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val removeBtn = TextView(context).apply {
                text = "✕"
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.bb10_splat_red))
                setPadding(dp(8f), dp(2f), dp(6f), dp(2f))
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (index in pendingAttachments.indices) {
                        pendingAttachments.removeAt(index)
                        refreshAttachmentsStrip()
                    }
                }
            }
            pill.addView(nameTv)
            pill.addView(removeBtn)
            attachmentsContainer.addView(pill)
        }
    }

    private fun applySpanToSelection(span: Any) {
        val editable = bodyInput.text ?: return
        val start = bodyInput.selectionStart.coerceAtLeast(0)
        val end = bodyInput.selectionEnd.coerceAtLeast(0)
        val lo = minOf(start, end)
        val hi = maxOf(start, end)
        if (hi > lo) {
            editable.setSpan(span, lo, hi, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            Toast.makeText(
                context,
                tr("请先选中需要设置格式的文字", "Select text first to apply style"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun insertBulletAtCursor() {
        val editable = bodyInput.text ?: return
        val pos = bodyInput.selectionStart.coerceAtLeast(0)
        val prefix = if (pos == 0 || editable.getOrNull(pos - 1) == '\n') "• " else "\n• "
        editable.insert(pos, prefix)
    }

    private fun dispatchSend() {
        val rawTo = toInput.text?.toString()?.trim().orEmpty().trimEnd(',', ';', ' ')
        if (rawTo.isEmpty()) {
            showComposeStatus(tr("请填写收件人", "Recipient is required"), isError = true)
            return
        }
        val plainBody = bodyInput.text?.toString().orEmpty()

        when (val ch = activeChannel) {
            SendChannel.DirectSms -> {
                if (plainBody.isBlank()) {
                    showComposeStatus(tr("请输入短信内容", "SMS text cannot be empty"), isError = true)
                    return
                }
                val senderFn = onSendSms
                if (senderFn == null) {
                    showComposeStatus(tr("直发短信通道未绑定", "Direct SMS bridge unavailable"), isError = true)
                    return
                }
                val targets = rawTo.split(',', ';')
                    .map { extractPhoneNumber(it) }
                    .filter { it.isNotEmpty() }
                if (targets.isEmpty()) {
                    showComposeStatus(tr("请输入有效的电话号码", "Enter a valid phone number"), isError = true)
                    return
                }
                var allOk = true
                for (num in targets) {
                    if (!senderFn.invoke(num, plainBody)) {
                        allOk = false
                    }
                }
                if (allOk) {
                    Toast.makeText(context, context.getString(R.string.hub_reply_sent), Toast.LENGTH_SHORT).show()
                    onMessageSent?.invoke()
                    close()
                } else {
                    showComposeStatus(context.getString(R.string.hub_reply_failed), isError = true)
                }
            }

            is SendChannel.Email -> {
                val toList = MimeParserAndBuilder.parseAddressList(rawTo)
                if (toList.isEmpty()) {
                    showComposeStatus(tr("请输入有效的收件人邮箱", "Enter at least one valid email"), isError = true)
                    return
                }
                val ccList = MimeParserAndBuilder.parseAddressList(ccInput.text?.toString().orEmpty())
                val bccList = MimeParserAndBuilder.parseAddressList(bccInput.text?.toString().orEmpty())
                val subject = subjectInput.text?.toString()?.trim().orEmpty()

                val spannable = bodyInput.text
                val hasFormatting = spannable != null && (
                    spannable.getSpans(0, spannable.length, StyleSpan::class.java).isNotEmpty() ||
                        spannable.getSpans(0, spannable.length, UnderlineSpan::class.java).isNotEmpty()
                    )
                val htmlBody = if (hasFormatting && spannable != null) {
                    "<html><body style=\"font-family:sans-serif;font-size:14px;\">" +
                        Html.toHtml(spannable, Html.TO_HTML_PARAGRAPH_LINES_CONSECUTIVE) +
                        "</body></html>"
                } else {
                    null
                }

                val draft = OutgoingMailDraft(
                    accountId = ch.account.id,
                    toList = toList,
                    ccList = ccList,
                    bccList = bccList,
                    subject = subject,
                    plainBody = plainBody,
                    htmlBody = htmlBody,
                    inReplyTo = inReplyToHeader,
                    references = referencesHeader,
                    attachments = pendingAttachments.toList(),
                    signWithSmime = smimeSignCheck.visibility == VISIBLE && smimeSignCheck.isChecked,
                )

                sendBtn.isEnabled = false
                showComposeStatus(tr("正在通过 ${ch.account.email} 发送…", "Sending via ${ch.account.email}…"), isError = false)
                uiScope.launch {
                    val result = controller.sendMail(draft)
                    sendBtn.isEnabled = true
                    result.onSuccess {
                        Toast.makeText(context, tr("邮件已发送", "Email sent"), Toast.LENGTH_SHORT).show()
                        onMessageSent?.invoke()
                        close()
                    }.onFailure { err ->
                        showComposeStatus(
                            tr("发送失败：${err.message}", "Send failed: ${err.message}"),
                            isError = true,
                        )
                    }
                }
            }
        }
    }

    private fun extractPhoneNumber(token: String): String {
        val lt = token.lastIndexOf('<')
        val gt = token.lastIndexOf('>')
        val raw = if (lt >= 0 && gt > lt) token.substring(lt + 1, gt) else token
        return raw.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
    }

    private fun loadContactAutocompleteAsync() {
        if (emailSuggestions.isNotEmpty() || phoneSuggestions.isNotEmpty()) {
            bindRecipientAutocompleteAdapter()
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        uiScope.launch {
            val (emails, phones) = withContext(Dispatchers.IO) {
                val emailSet = LinkedHashSet<String>()
                val phoneSet = LinkedHashSet<String>()
                runCatching {
                    context.contentResolver.query(
                        ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                        arrayOf(
                            ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY,
                            ContactsContract.CommonDataKinds.Email.ADDRESS,
                        ),
                        null,
                        null,
                        "${ContactsContract.CommonDataKinds.Email.TIMES_CONTACTED} DESC",
                    )?.use { c ->
                        while (c.moveToNext() && emailSet.size < 400) {
                            val name = c.getString(0)?.trim().orEmpty()
                            val addr = c.getString(1)?.trim().orEmpty()
                            if (addr.contains('@')) {
                                emailSet.add(if (name.isNotEmpty() && name != addr) "$name <$addr>" else addr)
                            }
                        }
                    }
                }
                runCatching {
                    context.contentResolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                            ContactsContract.CommonDataKinds.Phone.NUMBER,
                        ),
                        null,
                        null,
                        "${ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED} DESC",
                    )?.use { c ->
                        while (c.moveToNext() && phoneSet.size < 400) {
                            val name = c.getString(0)?.trim().orEmpty()
                            val num = c.getString(1)?.trim().orEmpty()
                            if (num.isNotEmpty()) {
                                phoneSet.add(if (name.isNotEmpty()) "$name <$num>" else num)
                            }
                        }
                    }
                }
                emailSet.toList() to phoneSet.toList()
            }
            emailSuggestions = emails
            phoneSuggestions = phones
            bindRecipientAutocompleteAdapter()
        }
    }

    private fun bindRecipientAutocompleteAdapter() {
        val items = if (activeChannel is SendChannel.DirectSms) phoneSuggestions else emailSuggestions
        if (items.isEmpty()) return
        val adapter = ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, items)
        toInput.setAdapter(adapter)
        ccInput.setAdapter(adapter)
        bccInput.setAdapter(adapter)
    }

    private fun buildRecipientField(hint: String): MultiAutoCompleteTextView {
        return MultiAutoCompleteTextView(context).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            textSize = 14f
            setTextColor(primaryTextColor)
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            background = createInputFieldBg()
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            threshold = 1
            setTokenizer(MultiAutoCompleteTextView.CommaTokenizer())
        }
    }

    private fun buildFormatButton(
        label: String,
        style: Int,
        underline: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12.5f
            setTextColor(primaryTextColor)
            typeface = Typeface.create("sans-serif-medium", style)
            paint.isUnderlineText = underline
            background = createSecondaryButtonBg()
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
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

    private fun showComposeStatus(msg: String, isError: Boolean) {
        statusText.text = msg
        statusText.setTextColor(
            if (isError) ContextCompat.getColor(context, R.color.bb10_splat_red) else secondaryTextColor,
        )
        statusText.visibility = VISIBLE
    }

    @ColorInt
    private fun darkenColor(@ColorInt color: Int, factor: Float): Int {
        val r = ((Color.red(color) * factor).toInt()).coerceIn(0, 255)
        val g = ((Color.green(color) * factor).toInt()).coerceIn(0, 255)
        val b = ((Color.blue(color) * factor).toInt()).coerceIn(0, 255)
        return Color.argb(255, r, g, b)
    }

    companion object {
        private const val MAX_ATTACHMENT_BYTES = 20 * 1024 * 1024
    }
}
