/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException

/**
 * Shared OAuth2 Refresh-Token -> Access-Token resolver + RFC 7628 / XOAUTH2 SASL encoder.
 */
internal object MailOAuth2Helper {
    private data class CachedToken(val accessToken: String, val expiresAtMs: Long)

    private val tokenCache = ConcurrentHashMap<Long, CachedToken>()

    @Volatile
    var lazyOAuthClientSecretProvider: ((Long) -> String)? = null

    fun resolveCredential(account: MailAccount, storedSecret: String): String {
        if (account.authType != MailAuthType.XOAUTH2_CUSTOM_CLIENT) {
            return storedSecret
        }
        if (account.oauthTokenEndpoint.isBlank() || account.oauthClientId.isBlank()) {
            return storedSecret
        }
        val endpointUrl = URL(account.oauthTokenEndpoint.trim())
        if (!endpointUrl.protocol.equals("https", ignoreCase = true)) {
            throw SSLHandshakeException("Refusing non-HTTPS OAuth2 token endpoint: ${account.oauthTokenEndpoint}")
        }

        val now = System.currentTimeMillis()
        val cached = tokenCache[account.id]
        if (cached != null && cached.expiresAtMs > now + 60_000L) {
            return cached.accessToken
        }

        val effectiveClientSecret = account.oauthClientSecret.ifBlank {
            if (account.id > 0L) lazyOAuthClientSecretProvider?.invoke(account.id).orEmpty() else ""
        }

        val bodyParams = buildString {
            append("grant_type=refresh_token")
            append("&client_id=").append(urlEnc(account.oauthClientId))
            if (effectiveClientSecret.isNotBlank()) {
                append("&client_secret=").append(urlEnc(effectiveClientSecret))
            }
            append("&refresh_token=").append(urlEnc(storedSecret))
        }.toByteArray(StandardCharsets.UTF_8)

        val conn = (endpointUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            conn.outputStream.use { it.write(bodyParams) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errText = runCatching {
                    conn.errorStream?.bufferedReader()?.readText().orEmpty()
                }.getOrDefault("")
                throw IOException("OAuth2 token refresh HTTP $code: ${errText.take(180)}")
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val accessToken = json.getString("access_token")
            val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(120L)
            if (account.id > 0L) {
                tokenCache[account.id] = CachedToken(accessToken, now + expiresInSec * 1000L)
            }
            accessToken
        } finally {
            conn.disconnect()
        }
    }

    fun buildXoauth2Base64(userEmail: String, accessToken: String): String {
        val safeUser = userEmail.replace("\r", "").replace("\n", "").replace("\u0001", "")
        val safeTok = accessToken.replace("\r", "").replace("\n", "").replace("\u0001", "")
        val raw = "user=$safeUser\u0001auth=Bearer $safeTok\u0001\u0001"
        return Base64.encodeToString(raw.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
    }

    private fun urlEnc(s: String): String = URLEncoder.encode(s, "UTF-8")
}

/**
 * Self-contained IMAP4rev1 + RFC 2177 `IDLE` Push + `UID SEARCH` + `UID MOVE`/`COPY` protocol
 * client with verified TLS, mandatory STARTTLS, synchronizing literal framing, and bounded memory.
 */
class ImapClient(
    private val account: MailAccount,
    private val storedSecret: String,
) : Closeable {

    data class SelectInfo(
        val exists: Int,
        val uidValidity: Long,
        val uidNext: Long,
    )

    private sealed class ImapArg {
        data class Raw(val token: String) : ImapArg()
        data class Str(val value: String) : ImapArg()
    }

    private data class ImapLine(
        val text: String,
        val literals: List<ByteArray>,
    )

    private data class CommandResponse(
        val untagged: List<ImapLine>,
        val taggedLine: String,
        val status: String, // OK, NO, BAD
    )

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var input: BufferedInputStream? = null

    @Volatile
    private var output: BufferedOutputStream? = null

    private val tagCounter = AtomicInteger(1)
    private val capabilities = HashSet<String>()
    private var selectedFolder: String? = null

    fun connectAndAuthenticate() {
        close()
        val rawSocket: Socket = if (account.useTls) {
            MailTlsHelper.connectVerifiedTls(
                host = account.host,
                port = account.port,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
        } else {
            Socket().apply {
                connect(InetSocketAddress(account.host, account.port), CONNECT_TIMEOUT_MS)
                soTimeout = READ_TIMEOUT_MS
            }
        }
        socket = rawSocket
        input = BufferedInputStream(rawSocket.getInputStream(), 32 * 1024)
        output = BufferedOutputStream(rawSocket.getOutputStream(), 16 * 1024)

        val greeting = readImapLine()
        if (!greeting.text.startsWith("* OK", ignoreCase = true) &&
            !greeting.text.startsWith("* PREAUTH", ignoreCase = true)
        ) {
            close()
            throw IOException("Unexpected IMAP greeting: ${greeting.text}")
        }
        parseCapabilityTokens(greeting.text)
        refreshCapabilities()

        if (!account.useTls) {
            if (!capabilities.contains("STARTTLS")) {
                forceCloseSocket()
                throw SSLHandshakeException(
                    "IMAP server ${account.host} omitted STARTTLS capability; refusing cleartext login",
                )
            }
            val tlsResp = executeCommand("STARTTLS")
            if (tlsResp.status != "OK") {
                forceCloseSocket()
                throw SSLHandshakeException("IMAP STARTTLS rejected: ${tlsResp.taggedLine}")
            }
            val upgraded = MailTlsHelper.upgradeToVerifiedTls(
                plainSocket = rawSocket,
                host = account.host,
                port = account.port,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
            socket = upgraded
            input = BufferedInputStream(upgraded.getInputStream(), 32 * 1024)
            output = BufferedOutputStream(upgraded.getOutputStream(), 16 * 1024)
            capabilities.clear()
            refreshCapabilities()
        }

        val credential = MailOAuth2Helper.resolveCredential(account, storedSecret)
        val loginUser = account.username.ifBlank { account.email }

        if (account.authType == MailAuthType.XOAUTH2_CUSTOM_CLIENT) {
            val xoauth = MailOAuth2Helper.buildXoauth2Base64(loginUser, credential)
            val resp = executeAuthXoauth2(xoauth)
            if (resp.status != "OK") {
                throw IOException("IMAP XOAUTH2 auth failed: ${resp.taggedLine}")
            }
        } else {
            val cleanPass = if (account.host.contains("gmail.com", ignoreCase = true)) {
                credential.replace(" ", "")
            } else {
                credential
            }
            val resp = executeCommandWithArgs(
                "LOGIN",
                ImapArg.Str(loginUser),
                ImapArg.Str(cleanPass),
            )
            if (resp.status != "OK") {
                throw IOException("IMAP LOGIN failed: ${resp.taggedLine}")
            }
        }

        refreshCapabilities()

        // RFC 2971 IMAP ID handshake (required by NetEase 163/126/Yeah & certain enterprise servers)
        if (capabilities.contains("ID") ||
            account.host.contains("163.com", ignoreCase = true) ||
            account.host.contains("126.com", ignoreCase = true) ||
            account.host.contains("yeah.net", ignoreCase = true)
        ) {
            runCatching {
                executeCommand("ID (\"name\" \"BB10Hub\" \"version\" \"24.0\" \"vendor\" \"Zinwa\")")
            }
        }
    }

    private fun executeAuthXoauth2(xoauth2B64: String): CommandResponse {
        val tag = nextTag()
        writeLine("$tag AUTHENTICATE XOAUTH2 $xoauth2B64")
        val untagged = ArrayList<ImapLine>()
        while (true) {
            val line = readImapLine()
            if (line.text.startsWith("+")) {
                writeLine("")
                continue
            }
            if (line.text.startsWith("$tag ", ignoreCase = true)) {
                val status = parseTaggedStatus(tag, line.text)
                return CommandResponse(untagged, line.text, status)
            }
            untagged.add(line)
        }
    }

    private fun refreshCapabilities() {
        runCatching {
            val capResp = executeCommand("CAPABILITY")
            for (u in capResp.untagged) {
                parseCapabilityTokens(u.text)
            }
            parseCapabilityTokens(capResp.taggedLine)
        }
    }

    private fun parseCapabilityTokens(line: String) {
        val upper = line.uppercase(Locale.ROOT)
        val idx = upper.indexOf("CAPABILITY")
        if (idx < 0) return
        val tail = upper.substring(idx + "CAPABILITY".length).trim().trimEnd(']')
        for (tok in tail.split(' ')) {
            val clean = tok.trim()
            if (clean.isNotEmpty()) capabilities.add(clean)
        }
    }

    fun listFolders(): List<MailFolder> {
        val resp = executeCommand("LIST \"\" \"*\"")
        if (resp.status != "OK") {
            throw IOException("IMAP LIST failed: ${resp.taggedLine}")
        }
        val folders = ArrayList<MailFolder>()
        val listRegex = Regex("^\\*\\s+LIST\\s+\\(([^)]*)\\)\\s+(\"[^\"]*\"|NIL)\\s+(.*)$", RegexOption.IGNORE_CASE)

        for (line in resp.untagged) {
            val m = listRegex.find(line.text) ?: continue
            val attrsRaw = m.groupValues[1]
            if (attrsRaw.contains("\\Noselect", ignoreCase = true)) continue
            val delimRaw = m.groupValues[2].trim('"')
            val delimiter = if (delimRaw.equals("NIL", ignoreCase = true) || delimRaw.isEmpty()) "/" else delimRaw
            val rawNameToken = m.groupValues[3].trim()
            val fullPath = if (line.literals.isNotEmpty() && rawNameToken.startsWith("{")) {
                String(line.literals.first(), StandardCharsets.UTF_8)
            } else {
                unquoteImap(rawNameToken)
            }
            if (fullPath.isEmpty()) continue
            val displayPath = decodeModifiedUtf7(fullPath)
            val leafDisplay = displayPath.substringAfterLast(delimiter, displayPath)
            val role = classifyFolderRole(attrsRaw, fullPath, displayPath)
            folders.add(
                MailFolder(
                    accountId = account.id,
                    fullPath = fullPath,
                    displayName = if (role == MailFolderRole.INBOX) "Inbox" else leafDisplay,
                    role = role,
                    delimiter = delimiter,
                ),
            )
        }

        if (folders.none { it.role == MailFolderRole.INBOX }) {
            folders.add(
                0,
                MailFolder(
                    accountId = account.id,
                    fullPath = "INBOX",
                    displayName = "Inbox",
                    role = MailFolderRole.INBOX,
                ),
            )
        }
        return folders
    }

    private fun classifyFolderRole(attrs: String, fullPath: String, displayPath: String): MailFolderRole {
        val a = attrs.lowercase(Locale.ROOT)
        val p = fullPath.lowercase(Locale.ROOT)
        val d = displayPath.lowercase(Locale.ROOT)
        return when {
            p == "inbox" || a.contains("\\inbox") -> MailFolderRole.INBOX
            a.contains("\\sent") || d.contains("sent") || d.contains("已发送") -> MailFolderRole.SENT
            a.contains("\\drafts") || d.contains("draft") || d.contains("草稿") -> MailFolderRole.DRAFTS
            a.contains("\\trash") || d.contains("trash") || d.contains("deleted") || d.contains("已删除") ->
                MailFolderRole.TRASH
            a.contains("\\archive") || a.contains("\\all") || d.contains("archive") || d.contains("归档") || d.contains("all mail") ->
                MailFolderRole.ARCHIVE
            else -> MailFolderRole.CUSTOM
        }
    }

    fun selectFolder(folderPath: String): SelectInfo {
        val resp = executeCommandWithArgs("SELECT", ImapArg.Str(folderPath))
        if (resp.status != "OK") {
            throw IOException("IMAP SELECT $folderPath failed: ${resp.taggedLine}")
        }
        selectedFolder = folderPath
        var exists = 0
        var uidValidity = 0L
        var uidNext = 0L
        val existsRegex = Regex("^\\*\\s+(\\d+)\\s+EXISTS", RegexOption.IGNORE_CASE)
        val uidValRegex = Regex("UIDVALIDITY\\s+(\\d+)", RegexOption.IGNORE_CASE)
        val uidNextRegex = Regex("UIDNEXT\\s+(\\d+)", RegexOption.IGNORE_CASE)

        for (u in resp.untagged) {
            existsRegex.find(u.text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { exists = it }
            uidValRegex.find(u.text)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { uidValidity = it }
            uidNextRegex.find(u.text)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { uidNext = it }
        }
        return SelectInfo(exists = exists, uidValidity = uidValidity, uidNext = uidNext)
    }

    private fun ensureSelected(folderPath: String): SelectInfo? {
        if (selectedFolder == folderPath) return null
        return selectFolder(folderPath)
    }

    fun fetchRecentMessages(folderPath: String, limit: Int = 40): List<MailMessageRecord> {
        val sel = selectFolder(folderPath)
        if (sel.exists <= 0) return emptyList()
        val startSeq = (sel.exists - limit + 1).coerceAtLeast(1)
        val metaResp = executeCommand("FETCH $startSeq:${sel.exists} (UID FLAGS RFC822.SIZE)")
        if (metaResp.status != "OK") return emptyList()

        data class UidMeta(val uid: Long, val size: Long)
        val uidRegex = Regex("\\bUID\\s+(\\d+)", RegexOption.IGNORE_CASE)
        val sizeRegex = Regex("\\bRFC822\\.SIZE\\s+(\\d+)", RegexOption.IGNORE_CASE)

        val metas = ArrayList<UidMeta>()
        for (u in metaResp.untagged) {
            if (!u.text.contains("FETCH", ignoreCase = true)) continue
            val uid = uidRegex.find(u.text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: continue
            val size = sizeRegex.find(u.text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            metas.add(UidMeta(uid, size))
        }
        if (metas.isEmpty()) return emptyList()

        return fetchMessagesByUids(
            folderPath = folderPath,
            uids = metas.map { it.uid },
            knownSizes = metas.associate { it.uid to it.size },
        )
    }

    fun fetchMessagesByUids(
        folderPath: String,
        uids: List<Long>,
        knownSizes: Map<Long, Long> = emptyMap(),
    ): List<MailMessageRecord> {
        if (uids.isEmpty()) return emptyList()
        ensureSelected(folderPath)
        val results = ArrayList<MailMessageRecord>(uids.size)
        val uidRegex = Regex("\\bUID\\s+(\\d+)", RegexOption.IGNORE_CASE)
        val flagsRegex = Regex("\\bFLAGS\\s*\\(([^)]*)\\)", RegexOption.IGNORE_CASE)

        for (uid in uids.sortedDescending()) {
            if (uid <= 0L) continue
            val estSize = knownSizes[uid] ?: 0L
            val fetchSpec = if (estSize > MAX_INLINE_FETCH_BYTES) {
                "(UID FLAGS BODY.PEEK[]<0.$MAX_INLINE_FETCH_BYTES>)"
            } else {
                "(UID FLAGS BODY.PEEK[])"
            }
            val resp = runCatching { executeCommand("UID FETCH $uid $fetchSpec") }.getOrNull() ?: continue
            if (resp.status != "OK") continue

            for (u in resp.untagged) {
                if (!u.text.contains("FETCH", ignoreCase = true) || u.literals.isEmpty()) continue
                val fetchedUid = uidRegex.find(u.text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: uid
                val flags = flagsRegex.find(u.text)?.groupValues?.getOrNull(1).orEmpty()
                val rawBytes = u.literals.first()
                val parsed = MimeParserAndBuilder.parseRawMessage(rawBytes)
                val isRead = flags.contains("\\Seen", ignoreCase = true)
                val isFlagged = flags.contains("\\Flagged", ignoreCase = true)

                results.add(
                    MailMessageRecord(
                        uid = fetchedUid,
                        accountId = account.id,
                        folderPath = folderPath,
                        messageIdHeader = parsed.messageId,
                        inReplyTo = parsed.inReplyTo,
                        references = parsed.references,
                        fromName = parsed.fromName,
                        fromAddress = parsed.fromAddress,
                        toList = parsed.toList,
                        ccList = parsed.ccList,
                        subject = parsed.subject,
                        snippet = parsed.snippet,
                        plainBody = parsed.plainBody,
                        htmlBody = parsed.htmlBody,
                        timestampMs = parsed.timestampMs,
                        isRead = isRead,
                        isFlagged = isFlagged,
                        isHighImportance = parsed.isHighImportance,
                        securityStatus = parsed.securityStatus,
                        attachments = parsed.attachments,
                    ),
                )
            }
        }
        return results
    }

    fun downloadAttachmentBytes(folderPath: String, uid: Long, partId: String): ByteArray? {
        if (uid <= 0L) return null
        ensureSelected(folderPath)
        val prevTimeout = socket?.soTimeout ?: READ_TIMEOUT_MS
        socket?.soTimeout = ATTACHMENT_READ_TIMEOUT_MS
        try {
            val resp = executeCommand("UID FETCH $uid (UID BODY.PEEK[])")
            if (resp.status != "OK") return null
            val rawMsg = resp.untagged.firstOrNull { it.literals.isNotEmpty() }?.literals?.firstOrNull()
                ?: return null
            val parsed = MimeParserAndBuilder.parseRawMessage(
                rawBytes = rawMsg,
                retainAttachmentBytes = true,
            )
            return parsed.extractedAttachmentBytes[partId]
                ?: parsed.extractedAttachmentBytes.values.firstOrNull()
        } finally {
            runCatching { socket?.soTimeout = prevTimeout }
        }
    }

    fun setFlag(folderPath: String, uid: Long, systemFlag: String, enabled: Boolean) {
        if (uid <= 0L) return
        val safeFlag = systemFlag.replace(Regex("[^\\\\A-Za-z0-9_\$-]"), "")
        ensureSelected(folderPath)
        val op = if (enabled) "+FLAGS.SILENT" else "-FLAGS.SILENT"
        val resp = executeCommand("UID STORE $uid $op ($safeFlag)")
        if (resp.status != "OK") {
            throw IOException("IMAP UID STORE failed: ${resp.taggedLine}")
        }
    }

    fun deleteMessage(folderPath: String, uid: Long) {
        if (uid <= 0L) return
        ensureSelected(folderPath)
        executeCommand("UID STORE $uid +FLAGS.SILENT (\\Deleted)")
        if (capabilities.contains("UIDPLUS")) {
            executeCommand("UID EXPUNGE $uid")
        } else {
            executeCommand("EXPUNGE")
        }
    }

    fun moveMessage(sourceFolder: String, uid: Long, targetFolder: String) {
        if (uid <= 0L || sourceFolder == targetFolder) return
        ensureSelected(sourceFolder)
        if (capabilities.contains("MOVE")) {
            val moveResp = executeCommandWithArgs(
                "UID MOVE",
                ImapArg.Raw(uid.toString()),
                ImapArg.Str(targetFolder),
            )
            if (moveResp.status == "OK") return
        }
        val copyResp = executeCommandWithArgs(
            "UID COPY",
            ImapArg.Raw(uid.toString()),
            ImapArg.Str(targetFolder),
        )
        if (copyResp.status != "OK") {
            throw IOException("IMAP UID COPY to $targetFolder failed: ${copyResp.taggedLine}")
        }
        deleteMessage(sourceFolder, uid)
    }

    /**
     * Phase 2 Remote Server Search (`UID SEARCH`) using synchronizing literal framing for non-ASCII
     * and special-character queries.
     */
    fun searchRemote(folderPath: String, query: String, maxResults: Int = 30): List<MailMessageRecord> {
        val clean = query.replace("\u0000", "").replace("\r", " ").replace("\n", " ").trim()
        if (clean.isEmpty()) return emptyList()
        ensureSelected(folderPath)

        val asciiOnly = clean.all { it.code in 0x20..0x7E }
        var resp = runCatching {
            if (asciiOnly) {
                executeCommandWithArgs(
                    "UID SEARCH",
                    ImapArg.Raw("OR SUBJECT"),
                    ImapArg.Str(clean),
                    ImapArg.Raw("OR FROM"),
                    ImapArg.Str(clean),
                    ImapArg.Raw("BODY"),
                    ImapArg.Str(clean),
                )
            } else {
                executeCommandWithArgs(
                    "UID SEARCH",
                    ImapArg.Raw("CHARSET UTF-8 OR SUBJECT"),
                    ImapArg.Str(clean),
                    ImapArg.Raw("OR FROM"),
                    ImapArg.Str(clean),
                    ImapArg.Raw("BODY"),
                    ImapArg.Str(clean),
                )
            }
        }.getOrNull()

        if (resp == null || resp.status != "OK") {
            resp = runCatching {
                executeCommandWithArgs(
                    "UID SEARCH",
                    ImapArg.Raw("OR SUBJECT"),
                    ImapArg.Str(clean),
                    ImapArg.Raw("FROM"),
                    ImapArg.Str(clean),
                )
            }.getOrNull() ?: return emptyList()
        }
        if (resp.status != "OK") return emptyList()

        val matchedUids = ArrayList<Long>()
        for (u in resp.untagged) {
            val trimmed = u.text.trim()
            if (trimmed.startsWith("* SEARCH", ignoreCase = true)) {
                val tail = trimmed.substring("* SEARCH".length).trim()
                if (tail.isNotEmpty()) {
                    for (tok in tail.split(' ')) {
                        tok.toLongOrNull()?.let { matchedUids.add(it) }
                    }
                }
            }
        }
        if (matchedUids.isEmpty()) return emptyList()
        val topUids = matchedUids.sortedDescending().take(maxResults)
        return fetchMessagesByUids(folderPath, topUids)
    }

    /**
     * RFC 2177 `IDLE` real-time push loop on [folderPath].
     * Only sends `DONE` when no socket exception occurred in the wait loop, and propagates any
     * `IOException` from `DONE` directly so the caller reconnects cleanly.
     */
    suspend fun runIdlePushLoop(
        folderPath: String = "INBOX",
        shouldContinue: () -> Boolean,
        onServerChanged: suspend () -> Unit,
    ) {
        ensureSelected(folderPath)
        if (!capabilities.contains("IDLE")) {
            while (shouldContinue()) {
                delay(300_000L)
                if (!shouldContinue()) break
                val noop = executeCommand("NOOP")
                if (noop.untagged.any {
                        it.text.contains("EXISTS", ignoreCase = true) ||
                            it.text.contains("EXPUNGE", ignoreCase = true)
                    }
                ) {
                    onServerChanged()
                }
            }
            return
        }

        while (shouldContinue()) {
            val tag = nextTag()
            writeLine("$tag IDLE")
            val cont = readImapLine()
            if (!cont.text.startsWith("+")) {
                if (cont.text.startsWith("$tag ", ignoreCase = true)) {
                    throw IOException("Server rejected IDLE: ${cont.text}")
                }
            }

            val cycleDeadlineMs = System.currentTimeMillis() + IDLE_RECYCLE_MS
            var triggeredChange = false
            var socketExceptionOccurred = false
            val sock = socket ?: throw IOException("Socket closed before IDLE wait")
            sock.soTimeout = IDLE_SOCKET_POLL_MS

            try {
                while (shouldContinue() && System.currentTimeMillis() < cycleDeadlineMs) {
                    val pushLine = try {
                        readImapLine()
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    Log.d(TAG, "IMAP IDLE event (${account.email}): ${pushLine.text}")
                    if (pushLine.text.startsWith("* BYE", ignoreCase = true)) {
                        throw EOFException("Server sent BYE during IDLE")
                    }
                    if (pushLine.text.contains("EXISTS", ignoreCase = true) ||
                        pushLine.text.contains("EXPUNGE", ignoreCase = true) ||
                        pushLine.text.contains("FETCH", ignoreCase = true)
                    ) {
                        triggeredChange = true
                        break
                    }
                }
            } catch (t: Throwable) {
                socketExceptionOccurred = true
                throw t
            } finally {
                if (!socketExceptionOccurred) {
                    sock.soTimeout = READ_TIMEOUT_MS
                    writeLine("DONE")
                    while (true) {
                        val endLine = readImapLine()
                        if (endLine.text.startsWith("$tag ", ignoreCase = true)) break
                        if (endLine.text.startsWith("* BYE", ignoreCase = true)) {
                            throw EOFException("Server sent BYE while terminating IDLE")
                        }
                        if (endLine.text.contains("EXISTS", ignoreCase = true)) {
                            triggeredChange = true
                        }
                    }
                }
            }

            if (triggeredChange && shouldContinue()) {
                onServerChanged()
            }
        }
    }

    /**
     * Executes an IMAP command transmitting any argument containing `\r`, `\n`, `"`, `\`, or
     * non-ASCII characters (`> 0x7E` / `< 0x20`) via an RFC 3501 synchronizing literal `{byteLen}\r\n`.
     */
    private fun executeCommandWithArgs(commandVerb: String, vararg args: ImapArg): CommandResponse {
        val tag = nextTag()
        val out = output ?: throw IOException("IMAP output stream not connected")
        val untagged = ArrayList<ImapLine>()

        val currentSegment = StringBuilder()
        currentSegment.append(tag).append(' ').append(commandVerb)

        for (arg in args) {
            currentSegment.append(' ')
            when (arg) {
                is ImapArg.Raw -> {
                    val safeRaw = arg.token.replace("\r", "").replace("\n", "").replace("\u0000", "")
                    currentSegment.append(safeRaw)
                }
                is ImapArg.Str -> {
                    val cleanVal = arg.value.replace("\u0000", "")
                    if (needsLiteralEncoding(cleanVal)) {
                        val utf8Bytes = cleanVal.toByteArray(StandardCharsets.UTF_8)
                        currentSegment.append('{').append(utf8Bytes.size).append("}\r\n")
                        out.write(currentSegment.toString().toByteArray(StandardCharsets.US_ASCII))
                        out.flush()
                        currentSegment.setLength(0)

                        // Wait for server '+' continuation response before sending literal bytes
                        while (true) {
                            val cont = readImapLine()
                            if (cont.text.startsWith("+")) {
                                break
                            }
                            if (cont.text.startsWith("$tag ", ignoreCase = true)) {
                                val status = parseTaggedStatus(tag, cont.text)
                                return CommandResponse(untagged, cont.text, status)
                            }
                            if (cont.text.startsWith("* BYE", ignoreCase = true)) {
                                untagged.add(cont)
                                throw EOFException("IMAP server closed session during literal: ${cont.text}")
                            }
                            untagged.add(cont)
                        }
                        out.write(utf8Bytes)
                    } else {
                        currentSegment.append('"').append(cleanVal).append('"')
                    }
                }
            }
        }

        currentSegment.append("\r\n")
        out.write(currentSegment.toString().toByteArray(StandardCharsets.US_ASCII))
        out.flush()

        while (true) {
            val line = readImapLine()
            if (line.text.startsWith("$tag ", ignoreCase = true)) {
                val status = parseTaggedStatus(tag, line.text)
                return CommandResponse(untagged, line.text, status)
            }
            if (line.text.startsWith("* BYE", ignoreCase = true)) {
                untagged.add(line)
                throw EOFException("IMAP server closed session: ${line.text}")
            }
            untagged.add(line)
        }
    }

    private fun needsLiteralEncoding(value: String): Boolean {
        for (ch in value) {
            val code = ch.code
            if (ch == '\r' || ch == '\n' || ch == '"' || ch == '\\' || code < 0x20 || code > 0x7E) {
                return true
            }
        }
        return false
    }

    private fun executeCommand(cmd: String): CommandResponse {
        val safeCmd = cmd.replace("\r", "").replace("\n", "").replace("\u0000", "")
        val tag = nextTag()
        writeLine("$tag $safeCmd")
        val untagged = ArrayList<ImapLine>()
        while (true) {
            val line = readImapLine()
            if (line.text.startsWith("$tag ", ignoreCase = true)) {
                val status = parseTaggedStatus(tag, line.text)
                return CommandResponse(untagged, line.text, status)
            }
            if (line.text.startsWith("* BYE", ignoreCase = true)) {
                untagged.add(line)
                throw EOFException("IMAP server closed session: ${line.text}")
            }
            untagged.add(line)
        }
    }

    private fun parseTaggedStatus(tag: String, line: String): String {
        val rest = line.substring(tag.length).trimStart()
        val firstWord = rest.substringBefore(' ').uppercase(Locale.ROOT)
        return when (firstWord) {
            "OK", "NO", "BAD" -> firstWord
            else -> "BAD"
        }
    }

    private fun nextTag(): String = "B${tagCounter.getAndIncrement()}"

    private fun writeLine(line: String) {
        val safeLine = line.replace("\r", "").replace("\n", "").replace("\u0000", "")
        val out = output ?: throw IOException("IMAP output stream not connected")
        out.write((safeLine + "\r\n").toByteArray(StandardCharsets.UTF_8))
        out.flush()
    }

    /**
     * Reads one complete IMAP logical response line, enforcing [MAX_IMAP_LITERAL_BYTES] (32 MB)
     * before allocating any literal payload buffer.
     */
    private fun readImapLine(): ImapLine {
        val ins = input ?: throw IOException("IMAP input stream not connected")
        val lineBuilder = StringBuilder()
        val literals = ArrayList<ByteArray>()
        val literalSuffixRegex = Regex("\\{(-?\\d+)\\}$")

        while (true) {
            val segmentBytes = ByteArrayOutputStream(128)
            while (true) {
                val b = ins.read()
                if (b < 0) throw EOFException("IMAP connection closed by peer")
                if (b == '\n'.code) break
                if (b != '\r'.code) segmentBytes.write(b)
            }
            val segmentStr = String(segmentBytes.toByteArray(), StandardCharsets.UTF_8)
            lineBuilder.append(segmentStr)

            val litMatch = literalSuffixRegex.find(segmentStr)
            if (litMatch != null) {
                val literalLenLong = litMatch.groupValues[1].toLongOrNull() ?: -1L
                if (literalLenLong < 0L || literalLenLong > MAX_IMAP_LITERAL_BYTES) {
                    throw IOException("IMAP literal length out of bounds: $literalLenLong")
                }
                val literalLen = literalLenLong.toInt()
                val litData = ByteArray(literalLen)
                var readTotal = 0
                while (readTotal < literalLen) {
                    val r = ins.read(litData, readTotal, literalLen - readTotal)
                    if (r < 0) throw EOFException("Unexpected EOF inside IMAP literal ($readTotal/$literalLen)")
                    readTotal += r
                }
                literals.add(litData)
            } else {
                break
            }
        }
        return ImapLine(text = lineBuilder.toString(), literals = literals)
    }

    private fun unquoteImap(token: String): String {
        val t = token.trim()
        if (t.length >= 2 && t.first() == '"' && t.last() == '"') {
            return t.substring(1, t.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        }
        return t
    }

    /**
     * Thread-safe immediate socket close used by coroutine cancellation handlers to unblock
     * blocking `InputStream.read()` calls immediately without writing cross-thread `LOGOUT`.
     */
    fun forceCloseSocket() {
        runCatching { socket?.close() }
        runCatching { input?.close() }
        runCatching { output?.close() }
        input = null
        output = null
        socket = null
        selectedFolder = null
    }

    override fun close() {
        runCatching {
            val sock = socket
            if (sock != null && !sock.isClosed && output != null) {
                sock.soTimeout = 1_500
                writeLine("${nextTag()} LOGOUT")
            }
        }
        forceCloseSocket()
    }

    companion object {
        private const val TAG = "ImapClient"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 25_000
        private const val ATTACHMENT_READ_TIMEOUT_MS = 90_000
        private const val MAX_INLINE_FETCH_BYTES = 786_432L
        private const val MAX_IMAP_LITERAL_BYTES = 32L * 1024L * 1024L
        private const val IDLE_SOCKET_POLL_MS = 45_000
        private const val IDLE_RECYCLE_MS = 23L * 60L * 1000L

        /**
         * Decodes RFC 3501 Section 5.1.3 Modified UTF-7 mailbox names (e.g. `&XfJT0ZAB-` -> `已发送`).
         */
        fun decodeModifiedUtf7(mailbox: String): String {
            if (!mailbox.contains('&')) return mailbox
            val out = StringBuilder(mailbox.length)
            var i = 0
            while (i < mailbox.length) {
                val ch = mailbox[i]
                if (ch == '&') {
                    val dash = mailbox.indexOf('-', i + 1)
                    if (dash == i + 1) {
                        out.append('&')
                        i = dash + 1
                    } else if (dash > i + 1) {
                        val b64Mod = mailbox.substring(i + 1, dash).replace(',', '/')
                        val padLen = (4 - (b64Mod.length % 4)) % 4
                        val padded = b64Mod + "=".repeat(padLen)
                        val decoded = runCatching {
                            val bytes = Base64.decode(padded, Base64.DEFAULT)
                            String(bytes, StandardCharsets.UTF_16BE)
                        }.getOrNull()
                        if (decoded != null) {
                            out.append(decoded)
                        } else {
                            out.append(mailbox, i, dash + 1)
                        }
                        i = dash + 1
                    } else {
                        out.append(ch)
                        i++
                    }
                } else {
                    out.append(ch)
                    i++
                }
            }
            return out.toString()
        }
    }
}
