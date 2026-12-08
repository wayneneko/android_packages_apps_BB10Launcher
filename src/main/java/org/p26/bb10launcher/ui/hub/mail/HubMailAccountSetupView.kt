/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub.mail

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.mail.BB10AccountColors
import org.p26.bb10launcher.hub.mail.MailAccount
import org.p26.bb10launcher.hub.mail.MailAuthType
import org.p26.bb10launcher.hub.mail.MailCryptoHelper
import org.p26.bb10launcher.hub.mail.MailHubController
import org.p26.bb10launcher.hub.mail.MailProtocol
import org.p26.bb10launcher.hub.mail.MailProviderPreset
import org.p26.bb10launcher.hub.mail.MailProviderPresets

/**
 * Authentic BlackBerry 10 OS 10.3 Email Account Manager & Setup Overlay:
 * - Manage existing IMAP / POP3 / JMAP accounts (Sync, Edit, Delete)
 * - Quick provider presets (Gmail with 16-char App Password guide + optional custom OAuth2 Client ID,
 *   Outlook/M365, iCloud, QQ Mail, NetEase 163, Fastmail JMAP, Enterprise IMAP)
 * - 8-swatch BB10 **Account Color Picker**
 * - Per-account Signature, Auto-BCC, `IMAP IDLE` push toggle, S/MIME `KeyChain` certificate picker,
 *   and JMAP Out-of-Office auto-reply toggle & message editor
 */
class HubMailAccountSetupView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : BB10MailSheetBase(context, attrs, defStyleAttr) {

    var hostActivityProvider: (() -> Activity?)? = null
    var onAccountsChanged: (() -> Unit)? = null

    private val controller = MailHubController.getInstance(context)
    private var uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
    private val primaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_primary)
    private val secondaryTextColor = ContextCompat.getColor(context, R.color.bb10_hub_text_secondary)

    private val scrollView: ScrollView
    private val existingAccountsSection: LinearLayout
    private val existingAccountsList: LinearLayout
    private val formHeaderView: TextView
    private val presetChipsRow: LinearLayout
    private val presetGuideBanner: TextView

    private val colorSwatchesRow: LinearLayout
    private val protocolChipsRow: LinearLayout
    private val authChipsRow: LinearLayout

    private val emailInput: EditText
    private val displayNameInput: EditText
    private val secretInput: EditText
    private val oauthContainer: LinearLayout
    private val oauthClientIdInput: EditText
    private val oauthClientSecretInput: EditText
    private val oauthTokenUrlInput: EditText

    private val incomingServerBox: LinearLayout
    private val hostInput: EditText
    private val portInput: EditText
    private val useTlsCheck: CheckBox

    private val smtpServerBox: LinearLayout
    private val smtpHostInput: EditText
    private val smtpPortInput: EditText
    private val smtpTlsCheck: CheckBox

    private val jmapUrlBox: LinearLayout
    private val jmapSessionUrlInput: EditText
    private val jmapOooCheck: CheckBox
    private val jmapOooBodyInput: EditText

    private val idlePushCheck: CheckBox
    private val autoBccInput: EditText
    private val signatureInput: EditText
    private val smimeCertBtn: TextView
    private val statusBannerView: TextView

    private val testBtn: TextView
    private val saveBtn: TextView

    private var editingAccountId: Long = 0L
    private var selectedPresetId: String = "gmail"
    private var selectedColorArgb: Int = BB10AccountColors.CYAN
    private var selectedProtocol: MailProtocol = MailProtocol.IMAP
    private var selectedAuthType: MailAuthType = MailAuthType.PASSWORD_OR_APP_PASS
    private var selectedSmimeAlias: String = ""
    private var suppressEmailAutoPreset: Boolean = false

    init {
        headerTitleView.text = tr("邮件账户设置", "Email Accounts")

        scrollView = ScrollView(context).apply {
            isFillViewport = true
        }
        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24f))
        }

        // 1. Configured Accounts List
        existingAccountsSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        existingAccountsSection.addView(buildSectionHeader(tr("已配置邮箱账户", "Configured Accounts")))
        existingAccountsList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        existingAccountsSection.addView(existingAccountsList)
        contentCol.addView(existingAccountsSection)

        // 2. Add / Edit Form Section
        formHeaderView = buildSectionHeader(tr("添加新邮箱账户", "Add Email Account"))
        contentCol.addView(formHeaderView)

        val formBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(12f), dp(16f), dp(8f))
        }

        // Provider Preset Horizontal Chips
        formBody.addView(buildFieldLabel(tr("服务商快速预设", "Provider Presets")))
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        presetChipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        presetScroll.addView(presetChipsRow)
        formBody.addView(presetScroll)

        presetGuideBanner = TextView(context).apply {
            textSize = 12.5f
            setTextColor(primaryTextColor)
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_banner_bg))
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            setLineSpacing(2f * d, 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12f) }
        }
        formBody.addView(presetGuideBanner)

        // BB10 8-Color Account Picker
        formBody.addView(buildFieldLabel(tr("账户专属标识色 (BB10 防发错账户顶栏着色)", "Account Color Code (Tints Compose Header)")))
        colorSwatchesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12f) }
        }
        formBody.addView(colorSwatchesRow)

        // Protocol Selector (IMAP / POP3 / JMAP)
        formBody.addView(buildFieldLabel(tr("收信协议", "Mail Protocol")))
        protocolChipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10f) }
        }
        formBody.addView(protocolChipsRow)

        // Auth Type Selector
        formBody.addView(buildFieldLabel(tr("认证方式", "Authentication")))
        authChipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12f) }
        }
        formBody.addView(authChipsRow)

        // Email & Display Name
        formBody.addView(buildFieldLabel(tr("邮箱地址", "Email Address")))
        emailInput = buildInputField(
            hint = "name@example.com",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        )
        emailInput.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (suppressEmailAutoPreset || editingAccountId > 0L) return
                    val detected = MailProviderPresets.detectForEmail(s?.toString().orEmpty())
                    if (detected != null && detected.id != selectedPresetId) {
                        applyPreset(detected)
                    }
                }
            },
        )
        formBody.addView(emailInput)

        formBody.addView(buildFieldLabel(tr("账户显示名称 / 发件人姓名", "Account & Sender Display Name")))
        displayNameInput = buildInputField(
            hint = tr("例如：工作邮箱 / Wayne", "e.g. Work / Wayne"),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
        )
        formBody.addView(displayNameInput)

        // Password / App Password / Refresh Token
        formBody.addView(buildFieldLabel(tr("密码 / 16位应用专用密码 / Refresh Token (KeyStore 硬件加密)", "Password / App Password / Refresh Token (KeyStore AES-GCM)")))
        secretInput = buildInputField(
            hint = tr("输入密码或授权码", "Enter password or app password"),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        formBody.addView(secretInput)

        // Optional OAuth2 Custom Client container
        oauthContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = GONE
        }
        oauthContainer.addView(buildFieldLabel("OAuth2 Client ID"))
        oauthClientIdInput = buildInputField("xxxx.apps.googleusercontent.com / Azure App ID")
        oauthContainer.addView(oauthClientIdInput)

        oauthContainer.addView(buildFieldLabel(tr("OAuth2 Client Secret (可选)", "OAuth2 Client Secret (Optional)")))
        oauthClientSecretInput = buildInputField(
            hint = tr("公共客户端可留空", "Leave empty for public client"),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        oauthContainer.addView(oauthClientSecretInput)

        oauthContainer.addView(buildFieldLabel("OAuth2 Token Endpoint URL"))
        oauthTokenUrlInput = buildInputField("https://oauth2.googleapis.com/token")
        oauthContainer.addView(oauthTokenUrlInput)
        formBody.addView(oauthContainer)

        // Incoming IMAP / POP3 box
        incomingServerBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        incomingServerBox.addView(buildFieldLabel(tr("收件服务器 (Host & Port)", "Incoming Server (Host & Port)")))
        val inRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        hostInput = buildInputField("imap.example.com").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
                bottomMargin = dp(8f)
            }
        }
        portInput = buildInputField("993", InputType.TYPE_CLASS_NUMBER).apply {
            layoutParams = LinearLayout.LayoutParams(dp(86f), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8f)
            }
        }
        inRow.addView(hostInput)
        inRow.addView(portInput)
        incomingServerBox.addView(inRow)

        useTlsCheck = CheckBox(context).apply {
            text = tr("使用 SSL/TLS 加密连接 (否则尝试 STARTTLS)", "Use implicit SSL/TLS (unchecked = STARTTLS)")
            setTextColor(primaryTextColor)
            textSize = 13f
            isChecked = true
        }
        incomingServerBox.addView(useTlsCheck)
        formBody.addView(incomingServerBox)

        // Outgoing SMTP box
        smtpServerBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6f), 0, 0)
        }
        smtpServerBox.addView(buildFieldLabel(tr("发件服务器 SMTP (Host & Port)", "Outgoing SMTP Server (Host & Port)")))
        val smtpRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        smtpHostInput = buildInputField("smtp.example.com").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
                bottomMargin = dp(8f)
            }
        }
        smtpPortInput = buildInputField("465", InputType.TYPE_CLASS_NUMBER).apply {
            layoutParams = LinearLayout.LayoutParams(dp(86f), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8f)
            }
        }
        smtpRow.addView(smtpHostInput)
        smtpRow.addView(smtpPortInput)
        smtpServerBox.addView(smtpRow)

        smtpTlsCheck = CheckBox(context).apply {
            text = tr("SMTP 直接 SSL (465 勾选；587 STARTTLS 不勾选)", "SMTP implicit SSL (check for 465; uncheck for 587 STARTTLS)")
            setTextColor(primaryTextColor)
            textSize = 13f
            isChecked = true
        }
        smtpServerBox.addView(smtpTlsCheck)
        formBody.addView(smtpServerBox)

        // JMAP Session & Out-of-Office box
        jmapUrlBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = GONE
        }
        jmapUrlBox.addView(buildFieldLabel("JMAP Session URL"))
        jmapSessionUrlInput = buildInputField("https://api.fastmail.com/jmap/session")
        jmapUrlBox.addView(jmapSessionUrlInput)

        jmapOooCheck = CheckBox(context).apply {
            text = tr("开启外出自动回复 (JMAP Out-of-Office)", "Enable Out-of-Office Vacation Reply (JMAP)")
            setTextColor(primaryTextColor)
            textSize = 13.5f
        }
        jmapUrlBox.addView(jmapOooCheck)

        jmapOooBodyInput = buildInputField(
            hint = tr("外出自动回复内容…", "Out-of-Office auto-reply message…"),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
        ).apply {
            minLines = 2
        }
        jmapUrlBox.addView(jmapOooBodyInput)
        formBody.addView(jmapUrlBox)

        // Push, Auto-BCC, Signature, S/MIME Certificate
        idlePushCheck = CheckBox(context).apply {
            text = tr("开启 RFC 2177 IMAP IDLE 实时秒级推送", "Enable RFC 2177 IMAP IDLE Real-Time Push")
            setTextColor(primaryTextColor)
            textSize = 13.5f
            isChecked = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6f)
                bottomMargin = dp(6f)
            }
        }
        formBody.addView(idlePushCheck)

        formBody.addView(buildFieldLabel(tr("自动密送 (Auto-BCC)", "Auto-BCC Address")))
        autoBccInput = buildInputField(
            hint = tr("可选：每次发信自动密送归档邮箱", "Optional: archive@company.com"),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        )
        formBody.addView(autoBccInput)

        formBody.addView(buildFieldLabel(tr("黑莓个性邮件签名", "Email Signature")))
        signatureInput = buildInputField(
            hint = "Sent from my Zinwa P26 on BlackBerry 10 Hub",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
        ).apply {
            minLines = 2
            setText(tr("发自我的 Zinwa P26 BlackBerry Hub", "Sent from my Zinwa P26 on BlackBerry Hub"))
        }
        formBody.addView(signatureInput)

        formBody.addView(buildFieldLabel(tr("S/MIME 数字签名证书 (Android KeyChain)", "S/MIME Signing Certificate (Android KeyChain)")))
        smimeCertBtn = TextView(context).apply {
            background = createSecondaryButtonBg()
            setTextColor(primaryTextColor)
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10f) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                val act = hostActivityProvider?.invoke() ?: findHostActivity()
                if (act == null) {
                    showStatus(tr("无法打开系统凭据选择器", "Host Activity unavailable for KeyChain"), isError = true)
                    return@setOnClickListener
                }
                MailCryptoHelper.chooseCertificateAlias(act, selectedSmimeAlias) { alias ->
                    selectedSmimeAlias = alias.orEmpty()
                    updateSmimeButtonLabel()
                }
            }
        }
        formBody.addView(smimeCertBtn)

        statusBannerView = TextView(context).apply {
            textSize = 12.5f
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4f) }
        }
        formBody.addView(statusBannerView)

        contentCol.addView(formBody)
        scrollView.addView(contentCol)
        bodyHost.addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // Bottom Bar (Test Connection + Save Account)
        bottomBarHost.visibility = VISIBLE
        bottomBarHost.addView(buildDivider())
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }

        testBtn = TextView(context).apply {
            text = tr("测试连接", "Test Connection")
            textSize = 13.5f
            setTextColor(primaryTextColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = createSecondaryButtonBg()
            layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f).apply { marginEnd = dp(8f) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                runConnectionTest()
            }
        }

        saveBtn = TextView(context).apply {
            text = tr("保存账户", "Save Account")
            textSize = 13.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = createPrimaryButtonBg(accentColor)
            layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1.2f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                runSaveAccount()
            }
        }

        bottomRow.addView(testBtn)
        bottomRow.addView(saveBtn)
        bottomBarHost.addView(bottomRow)

        rebuildPresetChips()
        rebuildColorSwatches()
        rebuildProtocolAndAuthChips()
        updateSmimeButtonLabel()
        applyPreset(MailProviderPresets.ALL.first())
    }

    fun open(editAccountId: Long? = null) {
        if (uiScope.coroutineContext[kotlinx.coroutines.Job]?.isCancelled == true) {
            uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
        statusBannerView.visibility = GONE
        refreshExistingAccountsList()
        if (editAccountId != null && editAccountId > 0L) {
            val cached = controller.getCachedAccount(editAccountId)
            if (cached != null) {
                populateFormForEdit(cached)
            } else {
                resetFormForNew()
                uiScope.launch {
                    val loaded = controller.getAccountAsync(editAccountId)
                    if (loaded != null && isShowing) {
                        populateFormForEdit(loaded)
                    }
                }
            }
        } else {
            resetFormForNew()
        }
        scrollView.scrollTo(0, 0)
        openSheetAnimated()
    }

    override fun onDetachedFromWindow() {
        uiScope.cancel()
        super.onDetachedFromWindow()
    }

    private fun refreshExistingAccountsList() {
        existingAccountsList.removeAllViews()
        val accounts = controller.getAccounts()
        if (accounts.isEmpty()) {
            existingAccountsSection.visibility = GONE
            return
        }
        existingAccountsSection.visibility = VISIBLE
        for (acc in accounts) {
            existingAccountsList.addView(buildExistingAccountRow(acc))
            existingAccountsList.addView(buildDivider())
        }
    }

    private fun buildExistingAccountRow(acc: MailAccount): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), dp(10f), dp(12f), dp(10f))
        }

        val colorDot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(acc.colorArgb)
            }
            layoutParams = LinearLayout.LayoutParams(dp(14f), dp(14f)).apply { marginEnd = dp(12f) }
        }

        val infoCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameTv = TextView(context).apply {
            text = acc.displayName.ifBlank { acc.email }
            textSize = 14.5f
            setTextColor(primaryTextColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val protoSuffix = buildString {
            append(acc.protocol.name)
            if (acc.protocol == MailProtocol.IMAP && acc.idlePushEnabled) append(" • IDLE Push")
            if (acc.smimeCertAlias.isNotBlank()) append(" • S/MIME")
        }
        val subTv = TextView(context).apply {
            text = "${acc.email} ($protoSuffix)"
            textSize = 12f
            setTextColor(secondaryTextColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        infoCol.addView(nameTv)
        infoCol.addView(subTv)

        val syncBtn = buildMiniRowAction(tr("同步", "Sync"), accentColor) {
            showStatus(tr("正在同步 ${acc.email}…", "Syncing ${acc.email}…"), isError = false)
            uiScope.launch {
                controller.syncAccount(acc.id, markNewUnreadAsUnseen = true)
                showStatus(tr("已同步 ${acc.email}", "Synced ${acc.email}"), isError = false)
            }
        }
        val editBtn = buildMiniRowAction(tr("编辑", "Edit"), primaryTextColor) {
            populateFormForEdit(acc)
        }
        val delBtn = buildMiniRowAction(
            tr("删除", "Delete"),
            ContextCompat.getColor(context, R.color.bb10_splat_red),
        ) {
            uiScope.launch {
                controller.deleteAccount(acc.id)
                if (editingAccountId == acc.id) resetFormForNew()
                refreshExistingAccountsList()
                onAccountsChanged?.invoke()
                showStatus(tr("已删除账户 ${acc.email}", "Removed ${acc.email}"), isError = false)
            }
        }

        row.addView(colorDot)
        row.addView(infoCol)
        row.addView(syncBtn)
        row.addView(editBtn)
        row.addView(delBtn)
        return row
    }

    private fun buildMiniRowAction(label: String, @ColorInt color: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12.5f
            setTextColor(color)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = createBorderlessRipple()
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
    }

    private fun resetFormForNew() {
        editingAccountId = 0L
        formHeaderView.text = tr("添加新邮箱账户", "Add Email Account")
        saveBtn.text = tr("保存账户", "Save Account")
        suppressEmailAutoPreset = true
        emailInput.setText("")
        displayNameInput.setText("")
        secretInput.setText("")
        oauthClientIdInput.setText("")
        oauthClientSecretInput.setText("")
        oauthTokenUrlInput.setText("")
        autoBccInput.setText("")
        jmapOooCheck.isChecked = false
        jmapOooBodyInput.setText("")
        selectedSmimeAlias = ""
        selectedColorArgb = BB10AccountColors.defaultForIndex(controller.getAccounts().size)
        suppressEmailAutoPreset = false

        applyPreset(MailProviderPresets.ALL.first())
        rebuildColorSwatches()
        updateSmimeButtonLabel()
    }

    private fun populateFormForEdit(acc: MailAccount) {
        editingAccountId = acc.id
        formHeaderView.text = tr("编辑账户：${acc.email}", "Edit Account: ${acc.email}")
        saveBtn.text = tr("更新账户", "Update Account")
        suppressEmailAutoPreset = true

        emailInput.setText(acc.email)
        displayNameInput.setText(acc.displayName)
        secretInput.setText("")
        secretInput.hint = tr("留空保持原密码，或输入新密码", "Leave blank to keep existing password")
        selectedColorArgb = acc.colorArgb
        selectedProtocol = acc.protocol
        selectedAuthType = acc.authType
        oauthClientIdInput.setText(acc.oauthClientId)
        oauthClientSecretInput.setText(acc.oauthClientSecret)
        oauthTokenUrlInput.setText(acc.oauthTokenEndpoint)
        hostInput.setText(acc.host)
        portInput.setText(acc.port.toString())
        useTlsCheck.isChecked = acc.useTls
        smtpHostInput.setText(acc.smtpHost)
        smtpPortInput.setText(acc.smtpPort.toString())
        smtpTlsCheck.isChecked = acc.smtpTls
        jmapSessionUrlInput.setText(acc.jmapSessionUrl)
        jmapOooCheck.isChecked = acc.jmapOutOfOfficeEnabled
        jmapOooBodyInput.setText(acc.jmapOutOfOfficeBody)
        idlePushCheck.isChecked = acc.idlePushEnabled
        autoBccInput.setText(acc.autoBcc)
        signatureInput.setText(acc.signature)
        selectedSmimeAlias = acc.smimeCertAlias

        suppressEmailAutoPreset = false
        rebuildColorSwatches()
        rebuildProtocolAndAuthChips()
        syncProtocolVisibility()
        updateSmimeButtonLabel()
    }

    private fun applyPreset(preset: MailProviderPreset) {
        selectedPresetId = preset.id
        selectedProtocol = preset.protocol
        if (preset.incomingHost.isNotEmpty()) hostInput.setText(preset.incomingHost)
        portInput.setText(preset.incomingPort.toString())
        useTlsCheck.isChecked = preset.incomingTls
        if (preset.smtpHost.isNotEmpty()) smtpHostInput.setText(preset.smtpHost)
        smtpPortInput.setText(preset.smtpPort.toString())
        smtpTlsCheck.isChecked = preset.smtpTls
        if (preset.jmapSessionUrl.isNotEmpty()) {
            jmapSessionUrlInput.setText(preset.jmapSessionUrl)
        }
        if (preset.id == "gmail" && oauthTokenUrlInput.text.isNullOrBlank()) {
            oauthTokenUrlInput.setText("https://oauth2.googleapis.com/token")
        } else if (preset.id == "outlook" && oauthTokenUrlInput.text.isNullOrBlank()) {
            oauthTokenUrlInput.setText("https://login.microsoftonline.com/common/oauth2/v2.0/token")
        }

        val hint = tr(preset.hintZh, preset.hintEn)
        if (hint.isNotBlank()) {
            presetGuideBanner.text = hint
            presetGuideBanner.visibility = VISIBLE
        } else {
            presetGuideBanner.visibility = GONE
        }

        rebuildPresetChips()
        rebuildProtocolAndAuthChips()
        syncProtocolVisibility()
    }

    private fun rebuildPresetChips() {
        presetChipsRow.removeAllViews()
        for (preset in MailProviderPresets.ALL) {
            val active = preset.id == selectedPresetId
            val chip = TextView(context).apply {
                text = tr(preset.labelZh, preset.labelEn)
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
                    applyPreset(preset)
                }
            }
            presetChipsRow.addView(chip)
        }
    }

    private fun rebuildColorSwatches() {
        colorSwatchesRow.removeAllViews()
        for (color in BB10AccountColors.PALETTE) {
            val selected = color == selectedColorArgb
            val swatch = TextView(context).apply {
                text = if (selected) "✓" else ""
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    if (selected) {
                        setStroke(dp(2.5f), primaryTextColor)
                    }
                }
                layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f)).apply {
                    marginEnd = dp(8f)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    selectedColorArgb = color
                    rebuildColorSwatches()
                }
            }
            colorSwatchesRow.addView(swatch)
        }
    }

    private fun rebuildProtocolAndAuthChips() {
        protocolChipsRow.removeAllViews()
        for (proto in MailProtocol.entries) {
            val active = proto == selectedProtocol
            val chip = TextView(context).apply {
                text = when (proto) {
                    MailProtocol.IMAP -> "IMAP4rev1 + IDLE"
                    MailProtocol.POP3 -> "POP3"
                    MailProtocol.JMAP -> "JMAP (RFC 8621)"
                }
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (active) Color.WHITE else primaryTextColor)
                background = createChipBg(active, accentColor)
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8f) }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    selectedProtocol = proto
                    if (proto == MailProtocol.POP3 && portInput.text.toString() == "993") {
                        portInput.setText("995")
                    } else if (proto == MailProtocol.IMAP && portInput.text.toString() == "995") {
                        portInput.setText("993")
                    }
                    rebuildProtocolAndAuthChips()
                    syncProtocolVisibility()
                }
            }
            protocolChipsRow.addView(chip)
        }

        authChipsRow.removeAllViews()
        val authOptions = listOf(
            MailAuthType.PASSWORD_OR_APP_PASS to tr("密码 / 应用专用密码", "Password / App Password"),
            MailAuthType.XOAUTH2_CUSTOM_CLIENT to tr("自定义 OAuth2 Client", "Custom OAuth2 Client"),
        )
        for ((auth, label) in authOptions) {
            val active = auth == selectedAuthType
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
                ).apply { marginEnd = dp(8f) }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    selectedAuthType = auth
                    rebuildProtocolAndAuthChips()
                    syncProtocolVisibility()
                }
            }
            authChipsRow.addView(chip)
        }
    }

    private fun syncProtocolVisibility() {
        oauthContainer.visibility =
            if (selectedAuthType == MailAuthType.XOAUTH2_CUSTOM_CLIENT) VISIBLE else GONE
        val isJmap = selectedProtocol == MailProtocol.JMAP
        incomingServerBox.visibility = if (isJmap) GONE else VISIBLE
        jmapUrlBox.visibility = if (isJmap) VISIBLE else GONE
        idlePushCheck.visibility = if (selectedProtocol == MailProtocol.IMAP) VISIBLE else GONE
    }

    private fun updateSmimeButtonLabel() {
        if (selectedSmimeAlias.isBlank()) {
            smimeCertBtn.text = tr("未绑定 S/MIME 证书（点击从系统 KeyChain 选择）", "No S/MIME Certificate (Tap to select from KeyChain)")
        } else {
            smimeCertBtn.text = tr("已选证书：$selectedSmimeAlias（点击更换）", "Certificate: $selectedSmimeAlias (Tap to change)")
            uiScope.launch(Dispatchers.IO) {
                val summary = MailCryptoHelper.describeCertificateAlias(context, selectedSmimeAlias)
                launch(Dispatchers.Main) {
                    if (selectedSmimeAlias.isNotBlank()) {
                        smimeCertBtn.text = tr("已绑定 S/MIME：$summary", "S/MIME: $summary")
                    }
                }
            }
        }
    }

    private fun collectDraftAccount(): Pair<MailAccount, String>? {
        val email = emailInput.text?.toString()?.trim().orEmpty()
        if (email.isEmpty() || !email.contains('@')) {
            showStatus(tr("请输入有效的邮箱地址", "Please enter a valid email address"), isError = true)
            return null
        }
        val secret = secretInput.text?.toString().orEmpty()
        if (editingAccountId <= 0L && secret.isEmpty()) {
            showStatus(tr("请输入密码、应用专用密码或 Token", "Please enter your password or app password"), isError = true)
            return null
        }
        val host = if (selectedProtocol == MailProtocol.JMAP) {
            jmapSessionUrlInput.text?.toString()?.trim()?.removePrefix("https://")?.substringBefore('/').orEmpty()
                .ifBlank { "api.fastmail.com" }
        } else {
            hostInput.text?.toString()?.trim().orEmpty()
        }
        if (host.isEmpty()) {
            showStatus(tr("请输入收件服务器地址", "Incoming server host is required"), isError = true)
            return null
        }

        val port = portInput.text?.toString()?.trim()?.toIntOrNull()
            ?: if (selectedProtocol == MailProtocol.POP3) 995 else 993
        val smtpPort = smtpPortInput.text?.toString()?.trim()?.toIntOrNull() ?: 465

        val account = MailAccount(
            id = editingAccountId,
            email = email,
            displayName = displayNameInput.text?.toString()?.trim().orEmpty().ifBlank { email.substringBefore('@') },
            colorArgb = selectedColorArgb,
            protocol = selectedProtocol,
            host = host,
            port = port,
            useTls = useTlsCheck.isChecked,
            username = email,
            smtpHost = smtpHostInput.text?.toString()?.trim().orEmpty(),
            smtpPort = smtpPort,
            smtpTls = smtpTlsCheck.isChecked,
            jmapSessionUrl = jmapSessionUrlInput.text?.toString()?.trim().orEmpty(),
            authType = selectedAuthType,
            oauthClientId = oauthClientIdInput.text?.toString()?.trim().orEmpty(),
            oauthClientSecret = oauthClientSecretInput.text?.toString()?.trim().orEmpty(),
            oauthTokenEndpoint = oauthTokenUrlInput.text?.toString()?.trim().orEmpty(),
            signature = signatureInput.text?.toString().orEmpty(),
            autoBcc = autoBccInput.text?.toString()?.trim().orEmpty(),
            idlePushEnabled = selectedProtocol == MailProtocol.IMAP && idlePushCheck.isChecked,
            smimeCertAlias = selectedSmimeAlias,
            jmapOutOfOfficeEnabled = jmapOooCheck.isChecked,
            jmapOutOfOfficeBody = jmapOooBodyInput.text?.toString().orEmpty(),
        )
        return account to secret
    }

    private fun runConnectionTest() {
        val (account, secret) = collectDraftAccount() ?: return
        testBtn.isEnabled = false
        showStatus(tr("正在连接服务器验证登录与协议握手…", "Testing connection & authentication…"), isError = false)
        uiScope.launch {
            val res = controller.testAccountConnection(account, secret)
            testBtn.isEnabled = true
            res.onSuccess { msg ->
                showStatus("✓ $msg", isError = false)
            }.onFailure { err ->
                showStatus(tr("连接失败：${err.message}", "Connection failed: ${err.message}"), isError = true)
            }
        }
    }

    private fun runSaveAccount() {
        val (account, secret) = collectDraftAccount() ?: return
        saveBtn.isEnabled = false
        showStatus(tr("正在加密保存账户并启动同步…", "Saving encrypted credentials & starting sync…"), isError = false)
        uiScope.launch {
            val res = controller.saveAccount(account, secret.takeIf { it.isNotEmpty() })
            saveBtn.isEnabled = true
            res.onSuccess { saved ->
                refreshExistingAccountsList()
                resetFormForNew()
                onAccountsChanged?.invoke()
                showStatus(
                    tr("✓ 已保存 ${saved.email}，正在后台同步邮件", "✓ Saved ${saved.email}, syncing in background"),
                    isError = false,
                )
            }.onFailure { err ->
                showStatus(tr("保存失败：${err.message}", "Failed to save: ${err.message}"), isError = true)
            }
        }
    }

    private fun showStatus(message: String, isError: Boolean) {
        statusBannerView.text = message
        statusBannerView.setTextColor(
            if (isError) ContextCompat.getColor(context, R.color.bb10_splat_red) else primaryTextColor,
        )
        statusBannerView.setBackgroundColor(
            if (isError) 0x18DC2626 else ContextCompat.getColor(context, R.color.bb10_hub_banner_bg),
        )
        statusBannerView.visibility = VISIBLE
    }

    private fun buildFieldLabel(label: String): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(secondaryTextColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4f) }
        }
    }

    private fun buildInputField(
        hint: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
    ): EditText {
        return EditText(context).apply {
            this.hint = hint
            this.inputType = inputType
            textSize = 14f
            setTextColor(primaryTextColor)
            setHintTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            background = createInputFieldBg()
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10f) }
        }
    }
}
