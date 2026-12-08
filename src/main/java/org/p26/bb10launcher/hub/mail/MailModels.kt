/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import androidx.annotation.ColorInt
import java.util.Locale

enum class MailProtocol {
    IMAP,
    POP3,
    JMAP,
}

enum class MailAuthType {
    PASSWORD_OR_APP_PASS,
    XOAUTH2_CUSTOM_CLIENT,
}

enum class MailFolderRole {
    INBOX,
    SENT,
    DRAFTS,
    TRASH,
    ARCHIVE,
    CUSTOM,
}

enum class MailSecurityStatus {
    NONE,
    SMIME_SIGNED,
    OPENPGP_ARMORED,
}

enum class HubAttachmentCategory {
    DOCUMENT,
    SPREADSHEET,
    PDF,
    IMAGE,
    ARCHIVE,
    AUDIO_OTHER,
}

enum class HubAttachmentSource {
    MAIL,
    MMS,
    DOWNLOAD,
    BLUETOOTH,
}

/**
 * Eight signature BlackBerry 10 OS 10.3 account color codes used to tint compose headers
 * and account indicators so users never send from the wrong work/personal account.
 */
object BB10AccountColors {
    const val CYAN: Int = 0xFF0092CC.toInt()
    const val EMERALD: Int = 0xFF15803D.toInt()
    const val PURPLE: Int = 0xFF6D28D9.toInt()
    const val AMBER: Int = 0xFFD97706.toInt()
    const val CRIMSON: Int = 0xFFDC2626.toInt()
    const val TEAL: Int = 0xFF0F766E.toInt()
    const val COBALT: Int = 0xFF1D4ED8.toInt()
    const val MAGENTA: Int = 0xFFBE185D.toInt()

    val PALETTE: IntArray = intArrayOf(
        CYAN,
        EMERALD,
        PURPLE,
        AMBER,
        CRIMSON,
        TEAL,
        COBALT,
        MAGENTA,
    )

    fun defaultForIndex(index: Int): Int = PALETTE[(index.coerceAtLeast(0)) % PALETTE.size]
}

data class MailProviderPreset(
    val id: String,
    val labelZh: String,
    val labelEn: String,
    val domainSuffixes: List<String>,
    val protocol: MailProtocol,
    val incomingHost: String,
    val incomingPort: Int,
    val incomingTls: Boolean,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpTls: Boolean,
    val jmapSessionUrl: String = "",
    val requiresAppPasswordHint: Boolean = false,
    val hintZh: String = "",
    val hintEn: String = "",
)

object MailProviderPresets {
    val ALL: List<MailProviderPreset> = listOf(
        MailProviderPreset(
            id = "gmail",
            labelZh = "Gmail",
            labelEn = "Gmail",
            domainSuffixes = listOf("gmail.com", "googlemail.com"),
            protocol = MailProtocol.IMAP,
            incomingHost = "imap.gmail.com",
            incomingPort = 993,
            incomingTls = true,
            smtpHost = "smtp.gmail.com",
            smtpPort = 465,
            smtpTls = true,
            requiresAppPasswordHint = true,
            hintZh = "Google 账户需开启两步验证并生成 16 位「应用专用密码」（无需空格），或填写您自建的 Google Cloud OAuth2 Client ID 与 Refresh Token。",
            hintEn = "Enable 2-Step Verification on your Google Account and enter a 16-char App Password, or configure your own OAuth2 Client ID & Refresh Token.",
        ),
        MailProviderPreset(
            id = "outlook",
            labelZh = "Outlook / M365",
            labelEn = "Outlook / M365",
            domainSuffixes = listOf("outlook.com", "hotmail.com", "live.com", "office365.com"),
            protocol = MailProtocol.IMAP,
            incomingHost = "outlook.office365.com",
            incomingPort = 993,
            incomingTls = true,
            smtpHost = "smtp.office365.com",
            smtpPort = 587,
            smtpTls = false, // STARTTLS on 587
            requiresAppPasswordHint = true,
            hintZh = "Microsoft 账户若启用双重验证，可使用自定义 Azure AD OAuth2 Client ID（XOAUTH2）或组织允许的应用密码；SMTP 587 使用 STARTTLS。",
            hintEn = "Use custom Azure AD OAuth2 Client ID (XOAUTH2) or an app password if permitted by tenant; SMTP 587 uses STARTTLS.",
        ),
        MailProviderPreset(
            id = "icloud",
            labelZh = "iCloud",
            labelEn = "iCloud",
            domainSuffixes = listOf("icloud.com", "me.com", "mac.com"),
            protocol = MailProtocol.IMAP,
            incomingHost = "imap.mail.me.com",
            incomingPort = 993,
            incomingTls = true,
            smtpHost = "smtp.mail.me.com",
            smtpPort = 587,
            smtpTls = false,
            requiresAppPasswordHint = true,
            hintZh = "请在 appleid.apple.com 生成 Apple ID 应用专用密码（xxxx-xxxx-xxxx-xxxx）。",
            hintEn = "Generate an app-specific password at appleid.apple.com (xxxx-xxxx-xxxx-xxxx).",
        ),
        MailProviderPreset(
            id = "qq",
            labelZh = "QQ 邮箱",
            labelEn = "QQ Mail",
            domainSuffixes = listOf("qq.com", "foxmail.com", "vip.qq.com"),
            protocol = MailProtocol.IMAP,
            incomingHost = "imap.qq.com",
            incomingPort = 993,
            incomingTls = true,
            smtpHost = "smtp.qq.com",
            smtpPort = 465,
            smtpTls = true,
            requiresAppPasswordHint = true,
            hintZh = "请在 QQ 邮箱网页版「设置 → 账户」开启 IMAP/SMTP 服务并获取 16 位授权码填入密码栏。",
            hintEn = "Enable IMAP/SMTP in QQ Mail Settings -> Account and enter the 16-char authorization code.",
        ),
        MailProviderPreset(
            id = "netease163",
            labelZh = "网易 163/126",
            labelEn = "NetEase 163",
            domainSuffixes = listOf("163.com", "126.com", "yeah.net"),
            protocol = MailProtocol.IMAP,
            incomingHost = "imap.163.com",
            incomingPort = 993,
            incomingTls = true,
            smtpHost = "smtp.163.com",
            smtpPort = 465,
            smtpTls = true,
            requiresAppPasswordHint = true,
            hintZh = "请在网易邮箱开启 IMAP/SMTP 并填入客户端授权密码（系统会自动发送 IMAP ID 握手以通过网易服务器校验）。",
            hintEn = "Enable IMAP/SMTP in NetEase Mail and enter your client authorization password (IMAP ID handshake is sent automatically).",
        ),
        MailProviderPreset(
            id = "fastmail_jmap",
            labelZh = "Fastmail (JMAP)",
            labelEn = "Fastmail (JMAP)",
            domainSuffixes = listOf("fastmail.com", "fastmail.fm"),
            protocol = MailProtocol.JMAP,
            incomingHost = "api.fastmail.com",
            incomingPort = 443,
            incomingTls = true,
            smtpHost = "smtp.fastmail.com",
            smtpPort = 465,
            smtpTls = true,
            jmapSessionUrl = "https://api.fastmail.com/jmap/session",
            requiresAppPasswordHint = true,
            hintZh = "JMAP 原生支持高速同步与自动回复（Out-of-Office）：请在 Fastmail 生成含 JMAP 权限的 API Token 或 App Password。",
            hintEn = "JMAP supports fast sync & Out-of-Office: generate a Fastmail API Token or App Password with JMAP scope.",
        ),
        MailProviderPreset(
            id = "enterprise_imap",
            labelZh = "企业/自建 IMAP",
            labelEn = "Enterprise IMAP",
            domainSuffixes = emptyList(),
            protocol = MailProtocol.IMAP,
            incomingHost = "",
            incomingPort = 993,
            incomingTls = true,
            smtpHost = "",
            smtpPort = 465,
            smtpTls = true,
            requiresAppPasswordHint = false,
            hintZh = "支持标准 IMAP4rev1 (SSL 993 / STARTTLS 143)、POP3、JMAP (Stalwart/Cyrus) 及 S/MIME 证书签名。",
            hintEn = "Supports standard IMAP4rev1 (SSL 993 / STARTTLS 143), POP3, JMAP (Stalwart/Cyrus), and S/MIME certificate signing.",
        ),
    )

    fun detectForEmail(email: String): MailProviderPreset? {
        val domain = email.substringAfter('@', "").trim().lowercase(Locale.ROOT)
        if (domain.isEmpty()) return null
        return ALL.firstOrNull { preset ->
            preset.domainSuffixes.any { suffix -> domain == suffix || domain.endsWith(".$suffix") }
        }
    }
}

data class MailAccount(
    val id: Long = 0L,
    val email: String,
    val displayName: String,
    @param:ColorInt val colorArgb: Int = BB10AccountColors.CYAN,
    val protocol: MailProtocol = MailProtocol.IMAP,
    val host: String,
    val port: Int = 993,
    val useTls: Boolean = true,
    val username: String = email,
    val smtpHost: String = "",
    val smtpPort: Int = 465,
    val smtpTls: Boolean = true,
    val jmapSessionUrl: String = "",
    val authType: MailAuthType = MailAuthType.PASSWORD_OR_APP_PASS,
    val oauthClientId: String = "",
    val oauthClientSecret: String = "",
    val oauthTokenEndpoint: String = "",
    val signature: String = "",
    val autoBcc: String = "",
    val syncIntervalMin: Int = 15,
    val idlePushEnabled: Boolean = true,
    val smimeCertAlias: String = "",
    val jmapOutOfOfficeEnabled: Boolean = false,
    val jmapOutOfOfficeBody: String = "",
)

data class MailFolder(
    val accountId: Long,
    val fullPath: String,
    val displayName: String,
    val role: MailFolderRole = MailFolderRole.CUSTOM,
    val unreadCount: Int = 0,
    val delimiter: String = "/",
    val remoteMailboxId: String = "",
)

data class MailAttachmentMeta(
    val partId: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val contentId: String? = null,
    val encoding: String = "BASE64",
    val localPath: String? = null,
    val contentUri: String? = null,
    val remoteBlobId: String? = null,
)

data class MailMessageRecord(
    val uid: Long,
    val accountId: Long,
    val folderPath: String,
    val messageIdHeader: String,
    val inReplyTo: String,
    val references: String,
    val fromName: String,
    val fromAddress: String,
    val toList: List<String>,
    val ccList: List<String>,
    val subject: String,
    val snippet: String,
    val plainBody: String,
    val htmlBody: String,
    val timestampMs: Long,
    val isRead: Boolean,
    val isFlagged: Boolean,
    val isHighImportance: Boolean,
    val securityStatus: MailSecurityStatus = MailSecurityStatus.NONE,
    val attachments: List<MailAttachmentMeta> = emptyList(),
    val isUnseen: Boolean = false,
    val remoteJmapId: String? = null,
) {
    val hubKey: String
        get() = MailKeyCodec.encode(accountId, folderPath, uid)
}

data class OutgoingAttachment(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
)

data class OutgoingMailDraft(
    val accountId: Long,
    val toList: List<String>,
    val ccList: List<String> = emptyList(),
    val bccList: List<String> = emptyList(),
    val subject: String,
    val plainBody: String,
    val htmlBody: String? = null,
    val inReplyTo: String? = null,
    val references: String? = null,
    val attachments: List<OutgoingAttachment> = emptyList(),
    val signWithSmime: Boolean = false,
)

/**
 * Unified attachment entry for the BB10 Phase 2 Global Attachment View (`Attachment View`),
 * merging native Email attachments, MMS media parts, system Downloads, and Bluetooth transfers.
 */
data class HubAttachmentEntry(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val timestampMs: Long,
    val category: HubAttachmentCategory,
    val source: HubAttachmentSource,
    val sourceLabel: String,
    val senderOrOwner: String,
    @param:ColorInt val accountColorArgb: Int,
    val contentUri: String? = null,
    val localFilePath: String? = null,
    val mailAccountId: Long = -1L,
    val mailFolderPath: String? = null,
    val mailUid: Long = -1L,
    val mailPartId: String? = null,
    val isDownloaded: Boolean = true,
)

data class ParsedMailKey(
    val accountId: Long,
    val folderPath: String,
    val uid: Long,
)

object MailKeyCodec {
    const val PREFIX = "mail:"

    fun isMailKey(key: String): Boolean = key.startsWith(PREFIX)

    fun encode(accountId: Long, folderPath: String, uid: Long): String {
        return "$PREFIX$accountId:$folderPath:$uid"
    }

    fun decode(key: String): ParsedMailKey? {
        if (!key.startsWith(PREFIX)) return null
        val rest = key.substring(PREFIX.length)
        val firstColon = rest.indexOf(':')
        val lastColon = rest.lastIndexOf(':')
        if (firstColon <= 0 || lastColon <= firstColon || lastColon >= rest.length - 1) {
            return null
        }
        val accountId = rest.substring(0, firstColon).toLongOrNull() ?: return null
        val uid = rest.substring(lastColon + 1).toLongOrNull() ?: return null
        val folderPath = rest.substring(firstColon + 1, lastColon)
        if (folderPath.isEmpty()) return null
        return ParsedMailKey(accountId = accountId, folderPath = folderPath, uid = uid)
    }
}

object AttachmentCategorizer {
    fun categorize(fileName: String, mimeType: String): HubAttachmentCategory {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = mimeType.lowercase(Locale.ROOT)

        return when {
            mime == "application/pdf" || ext == "pdf" ->
                HubAttachmentCategory.PDF

            mime.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "svg") ->
                HubAttachmentCategory.IMAGE

            ext in setOf("xls", "xlsx", "csv", "ods", "numbers", "tsv") ||
                mime.contains("spreadsheet") ||
                mime.contains("ms-excel") ||
                mime == "text/csv" ->
                HubAttachmentCategory.SPREADSHEET

            ext in setOf("doc", "docx", "ppt", "pptx", "txt", "md", "rtf", "odt", "odp", "pages", "key", "html", "ics") ||
                mime.contains("msword") ||
                mime.contains("wordprocessingml") ||
                mime.contains("presentation") ||
                mime.contains("powerpoint") ||
                mime.startsWith("text/") ->
                HubAttachmentCategory.DOCUMENT

            ext in setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "apk") ||
                mime.contains("zip") ||
                mime.contains("compressed") ||
                mime.contains("tar") ||
                mime.contains("rar") ||
                mime.contains("package-archive") ->
                HubAttachmentCategory.ARCHIVE

            else -> HubAttachmentCategory.AUDIO_OTHER
        }
    }
}
