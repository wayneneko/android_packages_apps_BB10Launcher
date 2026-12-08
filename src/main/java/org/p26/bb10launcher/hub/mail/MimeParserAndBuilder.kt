/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import android.text.Html
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Self-contained RFC 5322 & MIME parser + multipart composer built purely on Android platform JDK
 * (`platform_apis: true`, zero external Maven dependencies).
 *
 * Supports:
 * - `multipart/alternative`, `multipart/mixed`, `multipart/related`, `multipart/signed`
 * - `Base64` and `Quoted-Printable` transfer encodings
 * - RFC 2047 encoded-word headers (`=?UTF-8?B?...?=`, `=?GBK?Q?...?=`) with adjacent-chunk merging
 * - RFC 2231 `filename*=UTF-8''...` attachment names
 * - `UTF-8`, `GB18030`, `GBK`, `GB2312`, `Big5`, `ISO-8859-1`, `Windows-1252` charsets
 * - `Importance: high` / `X-Priority: 1` priority header detection
 * - S/MIME (`pkcs7-signature`) & OpenPGP (`-----BEGIN PGP ...`) security status detection
 * - Clean HTML-to-readable text conversion
 */
object MimeParserAndBuilder {

    data class ParsedEmailContent(
        val messageId: String,
        val inReplyTo: String,
        val references: String,
        val fromName: String,
        val fromAddress: String,
        val toList: List<String>,
        val ccList: List<String>,
        val subject: String,
        val timestampMs: Long,
        val isHighImportance: Boolean,
        val securityStatus: MailSecurityStatus,
        val plainBody: String,
        val htmlBody: String,
        val snippet: String,
        val attachments: List<MailAttachmentMeta>,
        val extractedAttachmentBytes: Map<String, ByteArray> = emptyMap(),
    )

    private val ENCODED_WORD_REGEX =
        Regex("=\\?([^?\\s]+)\\?([BbQq])\\?([^?]*)\\?=")

    private val DATE_PATTERNS = arrayOf(
        "EEE, d MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "d MMM yyyy HH:mm:ss Z",
        "EEE, d MMM yyyy HH:mm Z",
        "EEE, d MMM yyyy HH:mm:ss z",
        "yyyy-MM-dd HH:mm:ss Z",
        "yyyy-MM-dd'T'HH:mm:ssX",
    )

    fun parseRawMessage(
        rawBytes: ByteArray,
        fallbackTimestampMs: Long = System.currentTimeMillis(),
        retainAttachmentBytes: Boolean = false,
    ): ParsedEmailContent {
        val (headerBlock, bodyBytes) = splitHeaderAndBody(rawBytes)
        val headers = parseHeaders(headerBlock)

        val messageId = headers["message-id"].orEmpty().trim()
        val inReplyTo = headers["in-reply-to"].orEmpty().trim()
        val references = headers["references"].orEmpty().trim()
        val subject = decodeHeaderText(headers["subject"].orEmpty()).trim()

        val fromHeader = decodeHeaderText(headers["from"].orEmpty())
        val (fromName, fromAddr) = parseFirstAddress(fromHeader)
        val toList = parseAddressList(decodeHeaderText(headers["to"].orEmpty()))
        val ccList = parseAddressList(decodeHeaderText(headers["cc"].orEmpty()))

        val dateHeader = headers["date"].orEmpty()
        val parsedTs = parseRfc5322Date(dateHeader) ?: fallbackTimestampMs

        val importance = headers["importance"].orEmpty().trim().lowercase(Locale.ROOT)
        val priority = headers["priority"].orEmpty().trim().lowercase(Locale.ROOT)
        val xPriority = headers["x-priority"].orEmpty().trim()
        val msPriority = headers["x-msmail-priority"].orEmpty().trim().lowercase(Locale.ROOT)
        val isHighImportance = importance == "high" ||
            priority == "urgent" ||
            msPriority == "high" ||
            xPriority.startsWith("1") ||
            xPriority.startsWith("2")

        val plainCollector = StringBuilder()
        val htmlCollector = StringBuilder()
        val attachments = ArrayList<MailAttachmentMeta>()
        val attachmentBytesMap = HashMap<String, ByteArray>()
        var detectedSecurity = detectTopLevelSecurity(headers["content-type"].orEmpty())

        parseMimeEntity(
            headers = headers,
            bodyBytes = bodyBytes,
            partPath = "1",
            plainCollector = plainCollector,
            htmlCollector = htmlCollector,
            attachments = attachments,
            attachmentBytesMap = attachmentBytesMap,
            retainAttachmentBytes = retainAttachmentBytes,
            onSecurityDetected = { sec ->
                if (detectedSecurity == MailSecurityStatus.NONE && sec != MailSecurityStatus.NONE) {
                    detectedSecurity = sec
                }
            },
        )

        val rawHtml = htmlCollector.toString().trim()
        var resolvedPlain = plainCollector.toString().trim()
        if (resolvedPlain.isEmpty() && rawHtml.isNotEmpty()) {
            resolvedPlain = htmlToReadableText(rawHtml)
        }

        val combinedSecurity = MailCryptoHelper.inspectMessageSecurity(
            rawContentType = headers["content-type"].orEmpty(),
            plainBody = resolvedPlain,
            htmlBody = rawHtml,
        )
        if (detectedSecurity == MailSecurityStatus.NONE && combinedSecurity != MailSecurityStatus.NONE) {
            detectedSecurity = combinedSecurity
        }

        val snippetSource = resolvedPlain.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith(">") }
            .joinToString(" ")
            .ifEmpty { resolvedPlain.replace(Regex("\\s+"), " ").trim() }
        val snippet = if (snippetSource.length > 180) {
            snippetSource.substring(0, 180).trimEnd() + "…"
        } else {
            snippetSource
        }

        return ParsedEmailContent(
            messageId = messageId,
            inReplyTo = inReplyTo,
            references = references,
            fromName = fromName.ifBlank { fromAddr.substringBefore('@') },
            fromAddress = fromAddr,
            toList = toList,
            ccList = ccList,
            subject = subject,
            timestampMs = parsedTs,
            isHighImportance = isHighImportance,
            securityStatus = detectedSecurity,
            plainBody = resolvedPlain,
            htmlBody = rawHtml,
            snippet = snippet,
            attachments = attachments,
            extractedAttachmentBytes = attachmentBytesMap,
        )
    }

    private fun parseMimeEntity(
        headers: Map<String, String>,
        bodyBytes: ByteArray,
        partPath: String,
        plainCollector: StringBuilder,
        htmlCollector: StringBuilder,
        attachments: MutableList<MailAttachmentMeta>,
        attachmentBytesMap: MutableMap<String, ByteArray>,
        retainAttachmentBytes: Boolean,
        onSecurityDetected: (MailSecurityStatus) -> Unit,
    ) {
        val rawCt = headers["content-type"].orEmpty().ifBlank { "text/plain; charset=UTF-8" }
        val (mimeMain, ctParams) = parseHeaderWithParams(rawCt)
        val rawDisp = headers["content-disposition"].orEmpty()
        val (dispMain, dispParams) = parseHeaderWithParams(rawDisp)
        val transferEncoding = headers["content-transfer-encoding"].orEmpty().trim().lowercase(Locale.ROOT)
        val contentId = headers["content-id"]?.trim()?.trim('<', '>')

        val entitySec = detectTopLevelSecurity(rawCt)
        if (entitySec != MailSecurityStatus.NONE) {
            onSecurityDetected(entitySec)
        }

        if (mimeMain.startsWith("multipart/")) {
            val boundary = ctParams["boundary"]
            if (!boundary.isNullOrEmpty()) {
                val subParts = splitMultipartBody(bodyBytes, boundary)
                for ((idx, subPartBytes) in subParts.withIndex()) {
                    val (subHeaderBlock, subBody) = splitHeaderAndBody(subPartBytes)
                    val subHeaders = parseHeaders(subHeaderBlock)
                    val childPath = if (partPath == "1" && headers.containsKey("from")) {
                        "${idx + 1}"
                    } else {
                        "$partPath.${idx + 1}"
                    }
                    parseMimeEntity(
                        headers = subHeaders,
                        bodyBytes = subBody,
                        partPath = childPath,
                        plainCollector = plainCollector,
                        htmlCollector = htmlCollector,
                        attachments = attachments,
                        attachmentBytesMap = attachmentBytesMap,
                        retainAttachmentBytes = retainAttachmentBytes,
                        onSecurityDetected = onSecurityDetected,
                    )
                }
                return
            }
        }

        if (mimeMain == "application/pkcs7-signature" ||
            mimeMain == "application/x-pkcs7-signature"
        ) {
            onSecurityDetected(MailSecurityStatus.SMIME_SIGNED)
            return
        }
        if (mimeMain == "application/pgp-signature" ||
            mimeMain == "application/pgp-encrypted"
        ) {
            onSecurityDetected(MailSecurityStatus.OPENPGP_ARMORED)
            return
        }

        val fileName = resolveFileName(dispParams, ctParams)
        val isAttachment = dispMain == "attachment" ||
            (fileName.isNotEmpty() && mimeMain != "text/plain" && mimeMain != "text/html") ||
            (!mimeMain.startsWith("text/") && mimeMain != "message/rfc822" && bodyBytes.isNotEmpty())

        val decodedBytes = decodeTransferBytes(bodyBytes, transferEncoding)

        if (isAttachment) {
            val safeName = fileName.ifBlank {
                val ext = mimeMain.substringAfter('/', "bin").substringBefore('+').take(8)
                "attachment_${attachments.size + 1}.$ext"
            }
            attachments.add(
                MailAttachmentMeta(
                    partId = partPath,
                    fileName = safeName,
                    mimeType = mimeMain.ifBlank { "application/octet-stream" },
                    sizeBytes = decodedBytes.size.toLong(),
                    contentId = contentId,
                    encoding = transferEncoding.uppercase(Locale.ROOT).ifBlank { "BINARY" },
                ),
            )
            if (retainAttachmentBytes) {
                attachmentBytesMap[partPath] = decodedBytes
            }
            return
        }

        val charset = resolveCharset(ctParams["charset"])
        val textContent = String(decodedBytes, charset)
        if (mimeMain == "text/html") {
            if (htmlCollector.isNotEmpty()) htmlCollector.append("\n")
            htmlCollector.append(textContent)
        } else {
            if (plainCollector.isNotEmpty()) plainCollector.append("\n\n")
            plainCollector.append(textContent)
        }
    }

    private fun detectTopLevelSecurity(rawContentType: String): MailSecurityStatus {
        val lower = rawContentType.lowercase(Locale.ROOT)
        return when {
            lower.contains("pkcs7-signature") ||
                lower.contains("pkcs7-mime") ||
                lower.contains("x-pkcs7") -> MailSecurityStatus.SMIME_SIGNED
            lower.contains("pgp-signature") ||
                lower.contains("pgp-encrypted") -> MailSecurityStatus.OPENPGP_ARMORED
            else -> MailSecurityStatus.NONE
        }
    }

    fun decodeTransferBytes(raw: ByteArray, encoding: String): ByteArray {
        return when (encoding.trim().lowercase(Locale.ROOT)) {
            "base64" -> {
                val cleaned = ByteArrayOutputStream(raw.size)
                for (b in raw) {
                    val ch = b.toInt() and 0xFF
                    if (ch > 0x20) cleaned.write(ch)
                }
                val compact = cleaned.toByteArray()
                if (compact.isEmpty()) ByteArray(0)
                else runCatching { Base64.decode(compact, Base64.DEFAULT) }.getOrDefault(raw)
            }
            "quoted-printable" -> decodeQuotedPrintable(raw)
            else -> raw
        }
    }

    fun decodeQuotedPrintable(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(input.size)
        var i = 0
        val n = input.size
        while (i < n) {
            val b = input[i].toInt() and 0xFF
            if (b == '='.code) {
                if (i + 1 < n && input[i + 1].toInt() == '\r'.code) {
                    i += if (i + 2 < n && input[i + 2].toInt() == '\n'.code) 3 else 2
                    continue
                }
                if (i + 1 < n && input[i + 1].toInt() == '\n'.code) {
                    i += 2
                    continue
                }
                if (i + 2 < n) {
                    val hi = hexDigit(input[i + 1].toInt() and 0xFF)
                    val lo = hexDigit(input[i + 2].toInt() and 0xFF)
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
            }
            out.write(b)
            i++
        }
        return out.toByteArray()
    }

    private fun hexDigit(c: Int): Int = when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        else -> -1
    }

    fun decodeHeaderText(raw: String): String {
        if (raw.isEmpty() || !raw.contains("=?")) return raw
        val matches = ENCODED_WORD_REGEX.findAll(raw).toList()
        if (matches.isEmpty()) return raw

        val sb = StringBuilder(raw.length)
        var cursor = 0
        var idx = 0
        while (idx < matches.size) {
            val first = matches[idx]
            val gapBefore = raw.substring(cursor, first.range.first)
            sb.append(gapBefore)

            val charsetName = first.groupValues[1]
            val combinedBytes = ByteArrayOutputStream()
            var endPos = first.range.last + 1

            combinedBytes.write(decodeSingleEncodedPayload(first.groupValues[2], first.groupValues[3]))

            while (idx + 1 < matches.size) {
                val next = matches[idx + 1]
                val between = raw.substring(endPos, next.range.first)
                if (between.isBlank() && next.groupValues[1].equals(charsetName, ignoreCase = true)) {
                    idx++
                    combinedBytes.write(decodeSingleEncodedPayload(next.groupValues[2], next.groupValues[3]))
                    endPos = next.range.last + 1
                } else {
                    break
                }
            }

            val cs = resolveCharset(charsetName)
            sb.append(String(combinedBytes.toByteArray(), cs))
            cursor = endPos
            idx++
        }
        if (cursor < raw.length) {
            sb.append(raw.substring(cursor))
        }
        return sb.toString()
    }

    private fun decodeSingleEncodedPayload(mode: String, payload: String): ByteArray {
        return if (mode.equals("B", ignoreCase = true)) {
            runCatching { Base64.decode(payload, Base64.DEFAULT) }
                .getOrElse { payload.toByteArray(StandardCharsets.ISO_8859_1) }
        } else {
            val underscoreReplaced = payload.replace('_', ' ')
            decodeQuotedPrintable(underscoreReplaced.toByteArray(StandardCharsets.ISO_8859_1))
        }
    }

    fun resolveCharset(name: String?): Charset {
        val cleaned = name?.trim()?.trim('"', '\'')?.uppercase(Locale.ROOT).orEmpty()
        if (cleaned.isEmpty()) return StandardCharsets.UTF_8
        val mapped = when (cleaned) {
            "UTF8", "UTF-8" -> "UTF-8"
            "GB2312", "GBK", "CP936", "MS936" -> "GBK"
            "GB18030" -> "GB18030"
            "BIG5", "BIG-5" -> "Big5"
            "LATIN1", "ISO-8859-1", "ISO8859-1" -> "ISO-8859-1"
            "WINDOWS-1252", "CP1252" -> "windows-1252"
            "US-ASCII", "ASCII" -> "US-ASCII"
            else -> cleaned
        }
        return runCatching { Charset.forName(mapped) }.getOrDefault(StandardCharsets.UTF_8)
    }

    fun htmlToReadableText(html: String): String {
        if (html.isBlank()) return ""
        val preCleaned = html
            .replace(Regex("(?is)<style[^>]*>.*?</style>"), "")
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), "")
            .replace(Regex("(?is)<head[^>]*>.*?</head>"), "")
            .replace(Regex("(?i)<li[^>]*>"), "\n• ")
        val spanned = runCatching {
            Html.fromHtml(preCleaned, Html.FROM_HTML_MODE_LEGACY)
        }.getOrNull()
        val text = spanned?.toString() ?: preCleaned.replace(Regex("<[^>]+>"), " ")
        return text
            .replace('\u00A0', ' ')
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private fun splitHeaderAndBody(raw: ByteArray): Pair<String, ByteArray> {
        var i = 0
        val n = raw.size
        while (i < n - 1) {
            if (raw[i] == '\r'.code.toByte() &&
                raw[i + 1] == '\n'.code.toByte() &&
                i + 3 < n &&
                raw[i + 2] == '\r'.code.toByte() &&
                raw[i + 3] == '\n'.code.toByte()
            ) {
                val hdr = String(raw, 0, i, StandardCharsets.ISO_8859_1)
                val body = raw.copyOfRange(i + 4, n)
                return hdr to body
            }
            if (raw[i] == '\n'.code.toByte() && raw[i + 1] == '\n'.code.toByte()) {
                val hdr = String(raw, 0, i, StandardCharsets.ISO_8859_1)
                val body = raw.copyOfRange(i + 2, n)
                return hdr to body
            }
            i++
        }
        return String(raw, StandardCharsets.ISO_8859_1) to ByteArray(0)
    }

    private fun parseHeaders(headerBlock: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (headerBlock.isEmpty()) return map
        val lines = headerBlock.replace("\r\n", "\n").split('\n')
        var currentKey: String? = null
        val currentVal = StringBuilder()

        fun flush() {
            val k = currentKey ?: return
            val existing = map[k]
            val v = currentVal.toString().trim()
            map[k] = if (existing != null && (k == "to" || k == "cc")) "$existing, $v" else v
        }

        for (line in lines) {
            if (line.startsWith(' ') || line.startsWith('\t')) {
                if (currentKey != null) {
                    currentVal.append(' ').append(line.trim())
                }
            } else {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    flush()
                    currentKey = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    currentVal.setLength(0)
                    currentVal.append(line.substring(colon + 1).trim())
                }
            }
        }
        flush()
        return map
    }

    private fun parseHeaderWithParams(raw: String): Pair<String, Map<String, String>> {
        if (raw.isBlank()) return "" to emptyMap()
        val segments = splitSemicolonRespectingQuotes(raw)
        val main = segments.firstOrNull()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val params = LinkedHashMap<String, String>()
        for (idx in 1 until segments.size) {
            val seg = segments[idx].trim()
            val eq = seg.indexOf('=')
            if (eq > 0) {
                val key = seg.substring(0, eq).trim().lowercase(Locale.ROOT)
                val value = seg.substring(eq + 1).trim().trim('"')
                params[key] = value
            }
        }
        return main to params
    }

    private fun splitSemicolonRespectingQuotes(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var escaped = false
        for (ch in s) {
            when {
                escaped -> {
                    cur.append(ch)
                    escaped = false
                }
                ch == '\\' && inQuotes -> escaped = true
                ch == '"' -> {
                    inQuotes = !inQuotes
                    cur.append(ch)
                }
                ch == ';' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
        }
        out.add(cur.toString())
        return out
    }

    private fun resolveFileName(
        dispParams: Map<String, String>,
        ctParams: Map<String, String>,
    ): String {
        val rfc2231 = dispParams["filename*"] ?: ctParams["name*"]
        if (!rfc2231.isNullOrBlank()) {
            val firstQuote = rfc2231.indexOf('\'')
            val secondQuote = if (firstQuote >= 0) rfc2231.indexOf('\'', firstQuote + 1) else -1
            if (firstQuote > 0 && secondQuote > firstQuote) {
                val csName = rfc2231.substring(0, firstQuote)
                val encoded = rfc2231.substring(secondQuote + 1)
                val decoded = runCatching {
                    URLDecoder.decode(encoded, resolveCharset(csName).name())
                }.getOrDefault(encoded)
                if (decoded.isNotBlank()) return sanitizeFileName(decoded)
            }
        }
        val direct = dispParams["filename"] ?: ctParams["name"] ?: ""
        return sanitizeFileName(decodeHeaderText(direct))
    }

    private fun sanitizeFileName(name: String): String {
        return name.trim().replace('/', '_').replace('\\', '_').replace('\u0000', '_')
    }

    private fun splitMultipartBody(body: ByteArray, boundary: String): List<ByteArray> {
        val dashBoundary = "--$boundary".toByteArray(StandardCharsets.ISO_8859_1)
        val positions = ArrayList<Int>()
        var i = 0
        val maxStart = body.size - dashBoundary.size
        while (i <= maxStart) {
            val atLineStart = i == 0 || body[i - 1] == '\n'.code.toByte() || body[i - 1] == '\r'.code.toByte()
            if (atLineStart && matchesAt(body, i, dashBoundary)) {
                positions.add(i)
                i += dashBoundary.size
            } else {
                i++
            }
        }
        if (positions.isEmpty()) return emptyList()

        val parts = ArrayList<ByteArray>()
        for (pIdx in 0 until positions.size) {
            val bStart = positions[pIdx] + dashBoundary.size
            if (bStart + 1 < body.size &&
                body[bStart] == '-'.code.toByte() &&
                body[bStart + 1] == '-'.code.toByte()
            ) {
                break
            }
            var contentStart = bStart
            while (contentStart < body.size && (body[contentStart] == ' '.code.toByte() || body[contentStart] == '\t'.code.toByte())) {
                contentStart++
            }
            if (contentStart < body.size && body[contentStart] == '\r'.code.toByte()) contentStart++
            if (contentStart < body.size && body[contentStart] == '\n'.code.toByte()) contentStart++

            val nextBoundaryPos = if (pIdx + 1 < positions.size) positions[pIdx + 1] else body.size
            var contentEnd = nextBoundaryPos
            if (contentEnd > contentStart && body[contentEnd - 1] == '\n'.code.toByte()) contentEnd--
            if (contentEnd > contentStart && body[contentEnd - 1] == '\r'.code.toByte()) contentEnd--

            if (contentEnd > contentStart) {
                parts.add(body.copyOfRange(contentStart, contentEnd))
            }
        }
        return parts
    }

    private fun matchesAt(haystack: ByteArray, offset: Int, needle: ByteArray): Boolean {
        for (j in needle.indices) {
            if (haystack[offset + j] != needle[j]) return false
        }
        return true
    }

    fun parseFirstAddress(headerValue: String): Pair<String, String> {
        val trimmed = headerValue.trim()
        if (trimmed.isEmpty()) return "" to ""
        val first = splitAddresses(trimmed).firstOrNull().orEmpty()
        val lt = first.lastIndexOf('<')
        val gt = first.lastIndexOf('>')
        return if (lt >= 0 && gt > lt) {
            val name = first.substring(0, lt).trim().trim('"', '\'')
            val addr = first.substring(lt + 1, gt).trim()
            name to addr
        } else {
            val clean = first.trim().trim('"', '\'')
            "" to clean
        }
    }

    fun parseAddressList(headerValue: String): List<String> {
        if (headerValue.isBlank()) return emptyList()
        return splitAddresses(headerValue).mapNotNull { token ->
            val (_, addr) = parseFirstAddress(token)
            addr.takeIf { it.contains('@') } ?: token.trim().takeIf { it.isNotEmpty() }
        }
    }

    private fun splitAddresses(raw: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var angleDepth = 0
        for (ch in raw) {
            when {
                ch == '"' -> {
                    inQuotes = !inQuotes
                    cur.append(ch)
                }
                !inQuotes && ch == '<' -> {
                    angleDepth++
                    cur.append(ch)
                }
                !inQuotes && ch == '>' -> {
                    angleDepth = (angleDepth - 1).coerceAtLeast(0)
                    cur.append(ch)
                }
                !inQuotes && angleDepth == 0 && (ch == ',' || ch == ';') -> {
                    val item = cur.toString().trim()
                    if (item.isNotEmpty()) out.add(item)
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    private fun parseRfc5322Date(raw: String): Long? {
        if (raw.isBlank()) return null
        val cleaned = raw.replace(Regex("\\([^)]*\\)"), "").replace(Regex("\\s+"), " ").trim()
        for (pattern in DATE_PATTERNS) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).parse(cleaned)?.time
            }.getOrNull()
            if (parsed != null && parsed > 0L) return parsed
        }
        return null
    }

    // =========================================================================
    // Outgoing RFC 5322 / MIME Multipart Composer
    // =========================================================================

    fun buildRfc5322Message(
        account: MailAccount,
        draft: OutgoingMailDraft,
        smimeSigner: ((ByteArray) -> ByteArray?)? = null,
    ): ByteArray {
        val cleanAccountEmail = sanitizeHeaderToken(account.email).replace("<", "").replace(">", "")
        val domain = cleanAccountEmail.substringAfter('@', "p26.local")
            .replace(Regex("[^A-Za-z0-9.\\-]"), "")
            .ifBlank { "p26.local" }
        val msgId = "<${UUID.randomUUID()}@$domain>"
        val dateFormat = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
        val dateHdr = dateFormat.format(Date())

        val innerMimeBytes = buildInnerBodyEntity(draft)
        val finalEntityBytes = if (smimeSigner != null) {
            val sigDer = smimeSigner(innerMimeBytes)
            if (sigDer != null && sigDer.isNotEmpty()) {
                wrapMultipartSigned(innerMimeBytes, sigDer)
            } else {
                innerMimeBytes
            }
        } else {
            innerMimeBytes
        }

        val (entityHeaderStr, entityBodyBytes) = splitHeaderAndBody(finalEntityBytes)

        val cleanDisplayName = sanitizeHeaderToken(account.displayName)
        val topHeaders = StringBuilder()
        topHeaders.append("Date: ").append(dateHdr).append("\r\n")
        topHeaders.append("Message-ID: ").append(msgId).append("\r\n")
        val fromFormatted = if (cleanDisplayName.isNotBlank() && cleanDisplayName != cleanAccountEmail) {
            "${encodeHeaderWordIfNeeded(cleanDisplayName)} <$cleanAccountEmail>"
        } else {
            "<$cleanAccountEmail>"
        }
        topHeaders.append("From: ").append(fromFormatted).append("\r\n")
        topHeaders.append("To: ").append(draft.toList.mapNotNull { formatRecipientOrNull(it) }.joinToString(", ")).append("\r\n")
        val formattedCc = draft.ccList.mapNotNull { formatRecipientOrNull(it) }
        if (formattedCc.isNotEmpty()) {
            topHeaders.append("Cc: ").append(formattedCc.joinToString(", ")).append("\r\n")
        }
        topHeaders.append("Subject: ").append(encodeHeaderWordIfNeeded(sanitizeHeaderToken(draft.subject))).append("\r\n")
        val cleanReplyTo = draft.inReplyTo?.let { sanitizeHeaderToken(it) }.orEmpty()
        if (cleanReplyTo.isNotBlank()) {
            topHeaders.append("In-Reply-To: ").append(cleanReplyTo).append("\r\n")
        }
        val cleanRefs = draft.references?.let { sanitizeHeaderToken(it) }.orEmpty()
        if (cleanRefs.isNotBlank()) {
            topHeaders.append("References: ").append(cleanRefs).append("\r\n")
        }
        topHeaders.append("MIME-Version: 1.0\r\n")
        topHeaders.append("User-Agent: BlackBerry10Hub/24.0 (Zinwa P26)\r\n")
        topHeaders.append(entityHeaderStr).append("\r\n\r\n")

        val out = ByteArrayOutputStream(topHeaders.length + entityBodyBytes.size + 64)
        out.write(topHeaders.toString().toByteArray(StandardCharsets.US_ASCII))
        out.write(entityBodyBytes)
        return out.toByteArray()
    }

    private fun buildInnerBodyEntity(draft: OutgoingMailDraft): ByteArray {
        val textEntity = if (!draft.htmlBody.isNullOrBlank()) {
            val altBoundary = "=_BB10Alt_${UUID.randomUUID().toString().replace("-", "")}"
            val sb = StringBuilder()
            sb.append("Content-Type: multipart/alternative; boundary=\"$altBoundary\"\r\n\r\n")
            sb.append("--$altBoundary\r\n")
            sb.append("Content-Type: text/plain; charset=\"UTF-8\"\r\n")
            sb.append("Content-Transfer-Encoding: base64\r\n\r\n")
            sb.append(encodeBase64Lines(draft.plainBody.toByteArray(StandardCharsets.UTF_8)))
            sb.append("\r\n--$altBoundary\r\n")
            sb.append("Content-Type: text/html; charset=\"UTF-8\"\r\n")
            sb.append("Content-Transfer-Encoding: base64\r\n\r\n")
            sb.append(encodeBase64Lines(draft.htmlBody.toByteArray(StandardCharsets.UTF_8)))
            sb.append("\r\n--$altBoundary--\r\n")
            sb.toString().toByteArray(StandardCharsets.US_ASCII)
        } else {
            val sb = StringBuilder()
            sb.append("Content-Type: text/plain; charset=\"UTF-8\"\r\n")
            sb.append("Content-Transfer-Encoding: base64\r\n\r\n")
            sb.append(encodeBase64Lines(draft.plainBody.toByteArray(StandardCharsets.UTF_8)))
            sb.append("\r\n")
            sb.toString().toByteArray(StandardCharsets.US_ASCII)
        }

        if (draft.attachments.isEmpty()) {
            return textEntity
        }

        val mixedBoundary = "=_BB10Mix_${UUID.randomUUID().toString().replace("-", "")}"
        val out = ByteArrayOutputStream()
        out.write("Content-Type: multipart/mixed; boundary=\"$mixedBoundary\"\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.write("--$mixedBoundary\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.write(textEntity)
        if (!endsWithCrlf(textEntity)) {
            out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }

        for (att in draft.attachments) {
            val encodedName = encodeHeaderWordIfNeeded(sanitizeHeaderToken(att.fileName).replace("\"", "_"))
            val safeMime = sanitizeHeaderToken(att.mimeType)
                .replace(Regex("[\";\\r\\n\\u0000]"), "")
                .ifBlank { "application/octet-stream" }
            val partHdr = StringBuilder()
            partHdr.append("--$mixedBoundary\r\n")
            partHdr.append("Content-Type: $safeMime; name=\"$encodedName\"\r\n")
            partHdr.append("Content-Disposition: attachment; filename=\"$encodedName\"\r\n")
            partHdr.append("Content-Transfer-Encoding: base64\r\n\r\n")
            out.write(partHdr.toString().toByteArray(StandardCharsets.US_ASCII))
            out.write(encodeBase64Lines(att.bytes).toByteArray(StandardCharsets.US_ASCII))
            out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
        out.write("--$mixedBoundary--\r\n".toByteArray(StandardCharsets.US_ASCII))
        return out.toByteArray()
    }

    private fun wrapMultipartSigned(innerEntity: ByteArray, pkcs7SignatureDer: ByteArray): ByteArray {
        val sigBoundary = "=_BB10Sig_${UUID.randomUUID().toString().replace("-", "")}"
        val out = ByteArrayOutputStream()
        out.write(
            (
                "Content-Type: multipart/signed; protocol=\"application/pkcs7-signature\"; " +
                    "micalg=sha-256; boundary=\"$sigBoundary\"\r\n\r\n"
                ).toByteArray(StandardCharsets.US_ASCII),
        )
        out.write("--$sigBoundary\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.write(innerEntity)
        if (!endsWithCrlf(innerEntity)) {
            out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
        val sigHdr = "--$sigBoundary\r\n" +
            "Content-Type: application/pkcs7-signature; name=\"smime.p7s\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n" +
            "Content-Disposition: attachment; filename=\"smime.p7s\"\r\n\r\n"
        out.write(sigHdr.toByteArray(StandardCharsets.US_ASCII))
        out.write(encodeBase64Lines(pkcs7SignatureDer).toByteArray(StandardCharsets.US_ASCII))
        out.write("\r\n--$sigBoundary--\r\n".toByteArray(StandardCharsets.US_ASCII))
        return out.toByteArray()
    }

    private fun endsWithCrlf(bytes: ByteArray): Boolean {
        return bytes.size >= 2 &&
            bytes[bytes.size - 2] == '\r'.code.toByte() &&
            bytes[bytes.size - 1] == '\n'.code.toByte()
    }

    fun sanitizeHeaderToken(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch != '\r' && ch != '\n' && ch != '\u0000') {
                sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    private fun formatRecipientOrNull(raw: String): String? {
        val cleaned = sanitizeHeaderToken(raw)
        if (cleaned.isEmpty()) return null
        val (dispName, addr) = parseFirstAddress(cleaned)
        val pureAddr = sanitizeHeaderToken(addr).trim('<', '>')
        if (pureAddr.isEmpty() ||
            !pureAddr.contains('@') ||
            pureAddr.any { it.isWhitespace() || it == '<' || it == '>' || it == '\r' || it == '\n' || it == '\u0000' }
        ) {
            return null
        }
        return if (dispName.isNotBlank() && dispName != pureAddr) {
            "${encodeHeaderWordIfNeeded(dispName)} <$pureAddr>"
        } else {
            "<$pureAddr>"
        }
    }

    fun encodeHeaderWordIfNeeded(text: String): String {
        val sanitized = sanitizeHeaderToken(text)
        if (sanitized.isEmpty()) return ""
        val asciiOnly = sanitized.all { it.code in 0x20..0x7E && it != '"' && it != '\\' }
        if (asciiOnly) return sanitized
        val utf8 = sanitized.toByteArray(StandardCharsets.UTF_8)
        val out = StringBuilder()
        var offset = 0
        val chunkSize = 36
        while (offset < utf8.size) {
            var end = (offset + chunkSize).coerceAtMost(utf8.size)
            while (end < utf8.size && (utf8[end].toInt() and 0xC0) == 0x80) {
                end--
            }
            if (end <= offset) end = (offset + chunkSize).coerceAtMost(utf8.size)
            val b64 = Base64.encodeToString(utf8.copyOfRange(offset, end), Base64.NO_WRAP)
            if (out.isNotEmpty()) out.append("\r\n ")
            out.append("=?UTF-8?B?").append(b64).append("?=")
            offset = end
        }
        return out.toString()
    }

    fun encodeBase64Lines(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val rawB64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val sb = StringBuilder(rawB64.length + rawB64.length / 36 + 4)
        var i = 0
        while (i < rawB64.length) {
            val end = (i + 76).coerceAtMost(rawB64.length)
            if (i > 0) sb.append("\r\n")
            sb.append(rawB64, i, end)
            i = end
        }
        return sb.toString()
    }
}
