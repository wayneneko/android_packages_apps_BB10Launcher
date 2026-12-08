/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Locale
import java.util.zip.CRC32
import javax.net.ssl.SSLHandshakeException

/**
 * Self-contained RFC 8620 / RFC 8621 JMAP client built strictly on Android platform
 * `HttpURLConnection` & `org.json`:
 * - Session discovery (`/.well-known/jmap` or custom URL)
 * - `Mailbox/get`, `Email/query`, `Email/get`, `Email/set` (read, flag, folder move, delete)
 * - `Blob/upload` + `Email/import` + `EmailSubmission/set` outbound sending
 * - **`VacationResponse/get` & `VacationResponse/set`** for BB10 Out-of-Office auto-replies!
 */
class JmapClient(
    private val account: MailAccount,
    private val storedSecret: String,
) {
    data class JmapSession(
        val mailAccountId: String,
        val apiUrl: String,
        val uploadUrl: String,
        val downloadUrl: String,
        val capabilities: Set<String>,
        val authHeader: String,
    )

    data class VacationState(
        val supported: Boolean,
        val isEnabled: Boolean,
        val textBody: String,
    )

    @Volatile
    private var cachedSession: JmapSession? = null

    fun discoverSession(): JmapSession {
        cachedSession?.let { return it }
        val sessionEndpoint = account.jmapSessionUrl.ifBlank {
            val host = account.host.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
            val portPart = if (account.port > 0 && account.port != 443) ":${account.port}" else ""
            "https://$host$portPart/.well-known/jmap"
        }
        requireHttpsUrl(sessionEndpoint)

        val credential = MailOAuth2Helper.resolveCredential(account, storedSecret)
        val loginUser = account.username.ifBlank { account.email }

        val bearerHeader = "Bearer ${credential.trim()}"
        val basicHeader = "Basic " + Base64.encodeToString(
            "$loginUser:$credential".toByteArray(StandardCharsets.UTF_8),
            Base64.NO_WRAP,
        )

        val candidates = if (account.authType == MailAuthType.XOAUTH2_CUSTOM_CLIENT ||
            credential.startsWith("fmu1-", ignoreCase = true) ||
            credential.length >= 40 && !credential.contains(' ')
        ) {
            listOf(bearerHeader, basicHeader)
        } else {
            listOf(basicHeader, bearerHeader)
        }

        var lastError: Throwable? = null
        for (authHdr in candidates) {
            try {
                val respText = httpGet(sessionEndpoint, authHdr)
                val root = JSONObject(respText)
                val apiUrl = root.getString("apiUrl")
                requireHttpsUrl(apiUrl)
                val uploadUrl = root.optString("uploadUrl", "")
                if (uploadUrl.isNotBlank()) requireHttpsUrl(uploadUrl)
                val downloadUrl = root.optString("downloadUrl", "")
                if (downloadUrl.isNotBlank()) {
                    requireHttpsUrl(
                        downloadUrl
                            .replace("{accountId}", "a")
                            .replace("{blobId}", "b")
                            .replace("{name}", "n")
                            .replace("{type}", "t"),
                    )
                }
                val capsObj = root.optJSONObject("capabilities")
                val capSet = HashSet<String>()
                if (capsObj != null) {
                    val keys = capsObj.keys()
                    while (keys.hasNext()) capSet.add(keys.next())
                }
                val primaryAccounts = root.optJSONObject("primaryAccounts")
                var jmapAccId = primaryAccounts?.optString(CAP_MAIL, "").orEmpty()
                if (jmapAccId.isEmpty()) {
                    val accountsObj = root.optJSONObject("accounts")
                    val firstKey = accountsObj?.keys()?.takeIf { it.hasNext() }?.next().orEmpty()
                    jmapAccId = firstKey
                }
                if (jmapAccId.isEmpty()) {
                    throw IOException("JMAP session has no mail account capability")
                }
                val session = JmapSession(
                    mailAccountId = jmapAccId,
                    apiUrl = apiUrl,
                    uploadUrl = uploadUrl,
                    downloadUrl = downloadUrl,
                    capabilities = capSet,
                    authHeader = authHdr,
                )
                cachedSession = session
                return session
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IOException("JMAP session discovery failed: ${lastError?.message}", lastError)
    }

    fun listFolders(): List<MailFolder> {
        val s = discoverSession()
        val callArgs = JSONObject().put("accountId", s.mailAccountId)
        val resp = invokeJmap(
            s,
            usingCaps = listOf(CAP_CORE, CAP_MAIL),
            methodCalls = listOf(Triple("Mailbox/get", callArgs, "m0")),
        )
        val listArr = findResponseResult(resp, "m0")?.optJSONArray("list") ?: JSONArray()
        val folders = ArrayList<MailFolder>(listArr.length())
        for (i in 0 until listArr.length()) {
            val obj = listArr.optJSONObject(i) ?: continue
            val mboxId = obj.optString("id")
            val name = obj.optString("name", mboxId)
            val roleStr = obj.optString("role", "").lowercase(Locale.ROOT)
            val unread = obj.optInt("unreadEmails", 0)
            val role = when (roleStr) {
                "inbox" -> MailFolderRole.INBOX
                "sent" -> MailFolderRole.SENT
                "drafts" -> MailFolderRole.DRAFTS
                "trash" -> MailFolderRole.TRASH
                "archive" -> MailFolderRole.ARCHIVE
                else -> MailFolderRole.CUSTOM
            }
            val fullPath = if (role == MailFolderRole.INBOX) "INBOX" else name
            folders.add(
                MailFolder(
                    accountId = account.id,
                    fullPath = fullPath,
                    displayName = name,
                    role = role,
                    unreadCount = unread,
                    remoteMailboxId = mboxId,
                ),
            )
        }
        return folders
    }

    fun fetchMessages(
        folders: List<MailFolder>,
        targetFolder: MailFolder?,
        textQuery: String? = null,
        limit: Int = 40,
    ): List<MailMessageRecord> {
        val s = discoverSession()
        val filter = JSONObject()
        if (targetFolder != null && targetFolder.remoteMailboxId.isNotEmpty()) {
            filter.put("inMailbox", targetFolder.remoteMailboxId)
        }
        if (!textQuery.isNullOrBlank()) {
            filter.put("text", textQuery.trim())
        }

        val queryArgs = JSONObject()
            .put("accountId", s.mailAccountId)
            .put("filter", filter)
            .put(
                "sort",
                JSONArray().put(JSONObject().put("property", "receivedAt").put("isAscending", false)),
            )
            .put("limit", limit)

        val getArgs = JSONObject()
            .put("accountId", s.mailAccountId)
            .put(
                "#ids",
                JSONObject()
                    .put("resultOf", "q0")
                    .put("name", "Email/query")
                    .put("path", "/ids"),
            )
            .put(
                "properties",
                JSONArray(
                    listOf(
                        "id",
                        "mailboxIds",
                        "keywords",
                        "messageId",
                        "inReplyTo",
                        "references",
                        "from",
                        "to",
                        "cc",
                        "subject",
                        "receivedAt",
                        "preview",
                        "textBody",
                        "htmlBody",
                        "bodyValues",
                        "attachments",
                    ),
                ),
            )
            .put("fetchTextBodyValues", true)
            .put("fetchHTMLBodyValues", true)
            .put("maxBodyValueBytes", 262_144)

        val resp = invokeJmap(
            s,
            usingCaps = listOf(CAP_CORE, CAP_MAIL),
            methodCalls = listOf(
                Triple("Email/query", queryArgs, "q0"),
                Triple("Email/get", getArgs, "g0"),
            ),
        )

        val folderByMboxId = folders.associateBy { it.remoteMailboxId }
        val list = findResponseResult(resp, "g0")?.optJSONArray("list") ?: JSONArray()
        val results = ArrayList<MailMessageRecord>(list.length())

        for (i in 0 until list.length()) {
            val e = list.optJSONObject(i) ?: continue
            val jmapId = e.optString("id")
            if (jmapId.isEmpty()) continue
            val uid = stableUidFromJmapId(jmapId)

            val mboxIdsObj = e.optJSONObject("mailboxIds")
            var folderPath = targetFolder?.fullPath ?: "INBOX"
            if (mboxIdsObj != null) {
                val keys = mboxIdsObj.keys()
                while (keys.hasNext()) {
                    val mid = keys.next()
                    val matchedFolder = folderByMboxId[mid]
                    if (matchedFolder != null) {
                        folderPath = matchedFolder.fullPath
                        break
                    }
                }
            }

            val keywords = e.optJSONObject("keywords")
            val isRead = keywords?.optBoolean("\$seen", false) == true
            val isFlagged = keywords?.optBoolean("\$flagged", false) == true
            val isHighImportance = keywords?.optBoolean("\$important", false) == true

            val fromObj = e.optJSONArray("from")?.optJSONObject(0)
            val fromName = fromObj?.optString("name", "").orEmpty()
            val fromAddr = fromObj?.optString("email", "").orEmpty()

            val toList = extractJmapAddressList(e.optJSONArray("to"))
            val ccList = extractJmapAddressList(e.optJSONArray("cc"))
            val msgId = e.optJSONArray("messageId")?.optString(0)?.let { "<$it>" }.orEmpty()
            val inReplyTo = e.optJSONArray("inReplyTo")?.optString(0)?.let { "<$it>" }.orEmpty()
            val refsArr = e.optJSONArray("references")
            val refs = buildString {
                if (refsArr != null) {
                    for (r in 0 until refsArr.length()) {
                        if (isNotEmpty()) append(' ')
                        append('<').append(refsArr.optString(r)).append('>')
                    }
                }
            }

            val subject = e.optString("subject", "")
            val preview = e.optString("preview", "")
            val receivedIso = e.optString("receivedAt", "")
            val tsMs = runCatching { Instant.parse(receivedIso).toEpochMilli() }
                .getOrDefault(System.currentTimeMillis())

            val bodyValues = e.optJSONObject("bodyValues")
            val plainBody = collectJmapBodyParts(e.optJSONArray("textBody"), bodyValues)
            val htmlBody = collectJmapBodyParts(e.optJSONArray("htmlBody"), bodyValues)
            val resolvedPlain = plainBody.ifBlank {
                if (htmlBody.isNotBlank()) MimeParserAndBuilder.htmlToReadableText(htmlBody) else preview
            }

            val attArr = e.optJSONArray("attachments")
            val attachments = ArrayList<MailAttachmentMeta>()
            if (attArr != null) {
                for (aIdx in 0 until attArr.length()) {
                    val aObj = attArr.optJSONObject(aIdx) ?: continue
                    val blobId = aObj.optString("blobId", "")
                    val partId = aObj.optString("partId", "${aIdx + 1}").ifBlank { "${aIdx + 1}" }
                    val fileName = aObj.optString("name", "attachment_${aIdx + 1}")
                    val mimeType = aObj.optString("type", "application/octet-stream")
                    val size = aObj.optLong("size", 0L)
                    attachments.add(
                        MailAttachmentMeta(
                            partId = partId,
                            fileName = fileName,
                            mimeType = mimeType,
                            sizeBytes = size,
                            remoteBlobId = blobId,
                        ),
                    )
                }
            }

            results.add(
                MailMessageRecord(
                    uid = uid,
                    accountId = account.id,
                    folderPath = folderPath,
                    messageIdHeader = msgId,
                    inReplyTo = inReplyTo,
                    references = refs,
                    fromName = fromName.ifBlank { fromAddr.substringBefore('@') },
                    fromAddress = fromAddr,
                    toList = toList,
                    ccList = ccList,
                    subject = subject,
                    snippet = preview.ifBlank { resolvedPlain.take(160) },
                    plainBody = resolvedPlain,
                    htmlBody = htmlBody,
                    timestampMs = tsMs,
                    isRead = isRead,
                    isFlagged = isFlagged,
                    isHighImportance = isHighImportance,
                    securityStatus = MailCryptoHelper.inspectMessageSecurity("", resolvedPlain, htmlBody),
                    attachments = attachments,
                    remoteJmapId = jmapId,
                ),
            )
        }
        return results
    }

    fun setEmailKeyword(remoteJmapId: String, keyword: String, enabled: Boolean) {
        if (remoteJmapId.isBlank()) return
        val s = discoverSession()
        val patch = JSONObject().put("keywords/$keyword", if (enabled) true else JSONObject.NULL)
        val setArgs = JSONObject()
            .put("accountId", s.mailAccountId)
            .put("update", JSONObject().put(remoteJmapId, patch))
        invokeJmap(s, listOf(CAP_CORE, CAP_MAIL), listOf(Triple("Email/set", setArgs, "s0")))
    }

    fun moveEmailToMailbox(remoteJmapId: String, targetMailboxId: String) {
        if (remoteJmapId.isBlank() || targetMailboxId.isBlank()) return
        val s = discoverSession()
        val patch = JSONObject().put("mailboxIds", JSONObject().put(targetMailboxId, true))
        val setArgs = JSONObject()
            .put("accountId", s.mailAccountId)
            .put("update", JSONObject().put(remoteJmapId, patch))
        invokeJmap(s, listOf(CAP_CORE, CAP_MAIL), listOf(Triple("Email/set", setArgs, "m1")))
    }

    fun destroyEmail(remoteJmapId: String) {
        if (remoteJmapId.isBlank()) return
        val s = discoverSession()
        val setArgs = JSONObject()
            .put("accountId", s.mailAccountId)
            .put("destroy", JSONArray().put(remoteJmapId))
        invokeJmap(s, listOf(CAP_CORE, CAP_MAIL), listOf(Triple("Email/set", setArgs, "d0")))
    }

    fun downloadBlob(blobId: String, fileName: String, mimeType: String): ByteArray? {
        if (blobId.isBlank()) return null
        val s = discoverSession()
        if (s.downloadUrl.isBlank()) return null
        val expanded = s.downloadUrl
            .replace("{accountId}", URLEncoder.encode(s.mailAccountId, "UTF-8"))
            .replace("{blobId}", URLEncoder.encode(blobId, "UTF-8"))
            .replace("{name}", URLEncoder.encode(fileName.ifBlank { "attachment" }, "UTF-8"))
            .replace("{type}", URLEncoder.encode(mimeType.ifBlank { "application/octet-stream" }, "UTF-8"))

        val downloadTarget = requireHttpsUrl(expanded)
        val conn = (downloadTarget.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = false
            setRequestProperty("Authorization", s.authHeader)
        }
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    fun sendDraftViaJmapOrSmtp(context: Context, draft: OutgoingMailDraft, folders: List<MailFolder>) {
        val s = discoverSession()
        if (s.uploadUrl.isNotBlank() && s.capabilities.contains(CAP_SUBMISSION)) {
            val rfcBytes = MimeParserAndBuilder.buildRfc5322Message(account, draft)
            val uploadEndpoint = s.uploadUrl.replace(
                "{accountId}",
                URLEncoder.encode(s.mailAccountId, "UTF-8"),
            )
            val uploadJson = httpPostBytes(uploadEndpoint, s.authHeader, "message/rfc822", rfcBytes)
            val blobId = JSONObject(uploadJson).getString("blobId")
            val sentMailboxId = folders.firstOrNull { it.role == MailFolderRole.SENT }?.remoteMailboxId
                ?: folders.firstOrNull { it.role == MailFolderRole.INBOX }?.remoteMailboxId.orEmpty()

            val importItem = JSONObject()
                .put("blobId", blobId)
                .put("mailboxIds", JSONObject().put(sentMailboxId, true))
                .put("keywords", JSONObject().put("\$seen", true))

            val importArgs = JSONObject()
                .put("accountId", s.mailAccountId)
                .put("emails", JSONObject().put("newMsg", importItem))

            val importResp = invokeJmap(
                s,
                listOf(CAP_CORE, CAP_MAIL),
                listOf(Triple("Email/import", importArgs, "imp0")),
            )
            val createdEmailId = findResponseResult(importResp, "imp0")
                ?.optJSONObject("created")
                ?.optJSONObject("newMsg")
                ?.optString("id")
                .orEmpty()

            if (createdEmailId.isNotEmpty()) {
                val idGetArgs = JSONObject().put("accountId", s.mailAccountId)
                val idResp = invokeJmap(
                    s,
                    listOf(CAP_CORE, CAP_MAIL, CAP_SUBMISSION),
                    listOf(Triple("Identity/get", idGetArgs, "id0")),
                )
                val identityId = findResponseResult(idResp, "id0")
                    ?.optJSONArray("list")
                    ?.optJSONObject(0)
                    ?.optString("id")
                    .orEmpty()

                val subItem = JSONObject().put("emailId", createdEmailId)
                if (identityId.isNotEmpty()) subItem.put("identityId", identityId)
                val subArgs = JSONObject()
                    .put("accountId", s.mailAccountId)
                    .put("create", JSONObject().put("sub1", subItem))
                invokeJmap(
                    s,
                    listOf(CAP_CORE, CAP_MAIL, CAP_SUBMISSION),
                    listOf(Triple("EmailSubmission/set", subArgs, "sub0")),
                )
                return
            }
        }

        // Fallback to SMTP submission when server lacks JMAP EmailSubmission
        SmtpClient(account, storedSecret).use { smtp ->
            smtp.connectAndAuthenticate()
            smtp.sendDraft(context, draft)
        }
    }

    /**
     * Queries RFC 8621 `VacationResponse/get` for Out-of-Office status.
     */
    fun getVacationResponse(): VacationState {
        val s = discoverSession()
        if (!s.capabilities.contains(CAP_VACATION)) {
            return VacationState(supported = false, isEnabled = false, textBody = "")
        }
        val args = JSONObject()
            .put("accountId", s.mailAccountId)
            .put("ids", JSONArray().put("singleton"))
        val resp = invokeJmap(
            s,
            listOf(CAP_CORE, CAP_MAIL, CAP_VACATION),
            listOf(Triple("VacationResponse/get", args, "v0")),
        )
        val item = findResponseResult(resp, "v0")?.optJSONArray("list")?.optJSONObject(0)
            ?: return VacationState(supported = true, isEnabled = false, textBody = "")
        return VacationState(
            supported = true,
            isEnabled = item.optBoolean("isEnabled", false),
            textBody = item.optString("textBody", ""),
        )
    }

    /**
     * Updates RFC 8621 `VacationResponse/set` for Out-of-Office auto-reply.
     */
    fun setVacationResponse(enabled: Boolean, textBody: String) {
        val s = discoverSession()
        if (!s.capabilities.contains(CAP_VACATION)) {
            throw IOException("JMAP server does not advertise VacationResponse capability")
        }
        val patch = JSONObject()
            .put("isEnabled", enabled)
            .put("textBody", textBody)
        val setArgs = JSONObject()
            .put("accountId", s.mailAccountId)
            .put("update", JSONObject().put("singleton", patch))
        invokeJmap(
            s,
            listOf(CAP_CORE, CAP_MAIL, CAP_VACATION),
            listOf(Triple("VacationResponse/set", setArgs, "vs0")),
        )
    }

    private fun extractJmapAddressList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name", "").trim()
            val email = obj.optString("email", "").trim()
            if (email.isNotEmpty()) {
                out.add(if (name.isNotEmpty()) "$name <$email>" else email)
            }
        }
        return out
    }

    private fun collectJmapBodyParts(partRefs: JSONArray?, bodyValues: JSONObject?): String {
        if (partRefs == null || bodyValues == null) return ""
        val sb = StringBuilder()
        for (i in 0 until partRefs.length()) {
            val partId = partRefs.optJSONObject(i)?.optString("partId").orEmpty()
            if (partId.isEmpty()) continue
            val valStr = bodyValues.optJSONObject(partId)?.optString("value").orEmpty()
            if (valStr.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n")
                sb.append(valStr)
            }
        }
        return sb.toString()
    }

    private fun stableUidFromJmapId(jmapId: String): Long {
        val crc = CRC32().apply { update(jmapId.toByteArray(StandardCharsets.UTF_8)) }.value
        val hashHigh = (jmapId.hashCode().toLong() and 0x7FFFFFFFL) shl 31
        return ((hashHigh xor crc) and 0x7FFFFFFFFFFFFFFFL).coerceAtLeast(1L)
    }

    private fun invokeJmap(
        session: JmapSession,
        usingCaps: List<String>,
        methodCalls: List<Triple<String, JSONObject, String>>,
    ): JSONObject {
        val callsArr = JSONArray()
        for ((name, args, callId) in methodCalls) {
            callsArr.put(JSONArray().put(name).put(args).put(callId))
        }
        val reqBody = JSONObject()
            .put("using", JSONArray(usingCaps))
            .put("methodCalls", callsArr)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        val respStr = httpPostBytes(
            url = session.apiUrl,
            authHeader = session.authHeader,
            contentType = "application/json; charset=utf-8",
            body = reqBody,
        )
        return JSONObject(respStr)
    }

    private fun findResponseResult(respRoot: JSONObject, callId: String): JSONObject? {
        val responses = respRoot.optJSONArray("methodResponses") ?: return null
        for (i in 0 until responses.length()) {
            val tuple = responses.optJSONArray(i) ?: continue
            if (tuple.optString(2) == callId) {
                if (tuple.optString(0) == "error") {
                    throw IOException("JMAP error: ${tuple.optJSONObject(1)}")
                }
                return tuple.optJSONObject(1)
            }
        }
        return null
    }

    private fun requireHttpsUrl(rawUrl: String): URL {
        val parsed = URL(rawUrl.trim())
        if (!parsed.protocol.equals("https", ignoreCase = true) || parsed.host.isNullOrBlank()) {
            throw SSLHandshakeException("JMAP requires HTTPS URL; rejected: $rawUrl")
        }
        return parsed
    }

    private fun httpGet(url: String, authHeader: String): String {
        var currentUrl = requireHttpsUrl(url)
        val originHost = currentUrl.host
        for (hop in 0..3) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 25_000
                instanceFollowRedirects = false
                setRequestProperty("Authorization", authHeader)
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = conn.responseCode
                if (code in intArrayOf(301, 302, 307, 308)) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("JMAP redirect $code missing Location header")
                    val nextUrl = URL(currentUrl, location)
                    if (!nextUrl.protocol.equals("https", ignoreCase = true) ||
                        !nextUrl.host.equals(originHost, ignoreCase = true)
                    ) {
                        throw SSLHandshakeException(
                            "Refusing cross-origin or non-HTTPS JMAP redirect with Authorization to $nextUrl",
                        )
                    }
                    currentUrl = nextUrl
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("HTTP GET $code from $currentUrl")
                }
                return conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Too many JMAP session redirects from $url")
    }

    private fun httpPostBytes(
        url: String,
        authHeader: String,
        contentType: String,
        body: ByteArray,
    ): String {
        val targetUrl = requireHttpsUrl(url)
        val conn = (targetUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 35_000
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Authorization", authHeader)
            setRequestProperty("Content-Type", contentType)
            setRequestProperty("Accept", "application/json")
        }
        return try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching {
                    conn.errorStream?.bufferedReader()?.readText().orEmpty()
                }.getOrDefault("")
                throw IOException("HTTP POST $code: ${err.take(200)}")
            }
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val CAP_CORE = "urn:ietf:params:jmap:core"
        private const val CAP_MAIL = "urn:ietf:params:jmap:mail"
        private const val CAP_SUBMISSION = "urn:ietf:params:jmap:submission"
        private const val CAP_VACATION = "urn:ietf:params:jmap:vacationresponse"
    }
}
