/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import javax.net.ssl.SSLHandshakeException

/**
 * Self-contained POP3 (`SSL` 995 / mandatory `STLS` 110) protocol client with verified TLS
 * hostname checking and CRLF command-injection protection.
 */
class Pop3Client(
    private val account: MailAccount,
    private val storedSecret: String,
) : Closeable {

    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: BufferedOutputStream? = null

    fun connectAndAuthenticate() {
        close()
        val rawSocket: Socket = if (account.useTls) {
            MailTlsHelper.connectVerifiedTls(
                host = account.host,
                port = account.port,
                connectTimeoutMs = 15_000,
                readTimeoutMs = 25_000,
            )
        } else {
            Socket().apply {
                connect(InetSocketAddress(account.host, account.port), 15_000)
                soTimeout = 25_000
            }
        }

        socket = rawSocket
        input = BufferedInputStream(rawSocket.getInputStream(), 16 * 1024)
        output = BufferedOutputStream(rawSocket.getOutputStream(), 8 * 1024)

        val greeting = readLine()
        if (!greeting.startsWith("+OK")) {
            close()
            throw IOException("POP3 greeting failed: $greeting")
        }

        if (!account.useTls) {
            writeLine("STLS")
            val stlsResp = readLine()
            if (!stlsResp.startsWith("+OK")) {
                close()
                throw SSLHandshakeException(
                    "POP3 server ${account.host} rejected STLS ($stlsResp); refusing cleartext login",
                )
            }
            val upgraded = MailTlsHelper.upgradeToVerifiedTls(
                plainSocket = rawSocket,
                host = account.host,
                port = account.port,
                readTimeoutMs = 25_000,
            )
            socket = upgraded
            input = BufferedInputStream(upgraded.getInputStream(), 16 * 1024)
            output = BufferedOutputStream(upgraded.getOutputStream(), 8 * 1024)
        }

        val loginUser = sanitizeToken(account.username.ifBlank { account.email })
        val credential = sanitizeToken(MailOAuth2Helper.resolveCredential(account, storedSecret))

        if (account.authType == MailAuthType.XOAUTH2_CUSTOM_CLIENT) {
            val xoauth = MailOAuth2Helper.buildXoauth2Base64(loginUser, credential)
            writeLine("AUTH XOAUTH2")
            val ch = readLine()
            if (ch.startsWith("+")) {
                writeLine(xoauth)
            }
            val authResp = if (ch.startsWith("+OK")) ch else readLine()
            if (!authResp.startsWith("+OK")) {
                throw IOException("POP3 XOAUTH2 failed: $authResp")
            }
        } else {
            writeLine("USER $loginUser")
            val uResp = readLine()
            if (!uResp.startsWith("+OK")) {
                throw IOException("POP3 USER rejected: $uResp")
            }
            writeLine("PASS $credential")
            val pResp = readLine()
            if (!pResp.startsWith("+OK")) {
                throw IOException("POP3 PASS rejected: $pResp")
            }
        }
    }

    fun fetchRecentMessages(limit: Int = 35): List<MailMessageRecord> {
        val uidlEntries = listUidls()
        if (uidlEntries.isEmpty()) return emptyList()
        val recent = uidlEntries.takeLast(limit).asReversed()
        val out = ArrayList<MailMessageRecord>(recent.size)

        for ((msgNum, uidlStr) in recent) {
            val rawBytes = retrieveMessageBytes(msgNum, maxTopLines = -1) ?: continue
            val parsed = MimeParserAndBuilder.parseRawMessage(rawBytes)
            val stableUid = stableUidFromUidl(uidlStr)
            out.add(
                MailMessageRecord(
                    uid = stableUid,
                    accountId = account.id,
                    folderPath = "INBOX",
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
                    isRead = false,
                    isFlagged = false,
                    isHighImportance = parsed.isHighImportance,
                    securityStatus = parsed.securityStatus,
                    attachments = parsed.attachments,
                ),
            )
        }
        return out
    }

    fun downloadAttachmentBytes(targetUid: Long, partId: String): ByteArray? {
        val uidls = listUidls()
        val match = uidls.firstOrNull { (_, uidl) -> stableUidFromUidl(uidl) == targetUid } ?: return null
        val raw = retrieveMessageBytes(match.first, maxTopLines = -1) ?: return null
        val parsed = MimeParserAndBuilder.parseRawMessage(raw, retainAttachmentBytes = true)
        return parsed.extractedAttachmentBytes[partId]
            ?: parsed.extractedAttachmentBytes.values.firstOrNull()
    }

    fun deleteMessageByUid(targetUid: Long) {
        val uidls = listUidls()
        val match = uidls.firstOrNull { (_, uidl) -> stableUidFromUidl(uidl) == targetUid } ?: return
        writeLine("DELE ${match.first}")
        readLine()
    }

    private fun listUidls(): List<Pair<Int, String>> {
        writeLine("UIDL")
        val status = readLine()
        if (!status.startsWith("+OK")) {
            writeLine("LIST")
            val listStatus = readLine()
            if (!listStatus.startsWith("+OK")) return emptyList()
            val fallback = ArrayList<Pair<Int, String>>()
            for (line in readMultilineLines()) {
                val num = line.substringBefore(' ').toIntOrNull() ?: continue
                fallback.add(num to "seq_$num")
            }
            return fallback
        }
        val out = ArrayList<Pair<Int, String>>()
        for (line in readMultilineLines()) {
            val space = line.indexOf(' ')
            if (space <= 0) continue
            val num = line.substring(0, space).trim().toIntOrNull() ?: continue
            val uidl = line.substring(space + 1).trim()
            if (uidl.isNotEmpty()) out.add(num to uidl)
        }
        return out
    }

    private fun retrieveMessageBytes(msgNum: Int, maxTopLines: Int): ByteArray? {
        if (msgNum <= 0) return null
        if (maxTopLines >= 0) {
            writeLine("TOP $msgNum $maxTopLines")
        } else {
            writeLine("RETR $msgNum")
        }
        val status = readLine()
        if (!status.startsWith("+OK")) return null
        return readMultilineBytes()
    }

    private fun stableUidFromUidl(uidl: String): Long {
        val directNum = uidl.toLongOrNull()
        if (directNum != null && directNum > 0L) return directNum
        val crc = CRC32().apply { update(uidl.toByteArray(StandardCharsets.UTF_8)) }.value
        val hashHigh = (uidl.hashCode().toLong() and 0x7FFFFFFFL) shl 31
        return ((hashHigh xor crc) and 0x7FFFFFFFFFFFFFFFL).coerceAtLeast(1L)
    }

    private fun sanitizeToken(raw: String): String {
        return raw.replace("\r", "").replace("\n", "").replace("\u0000", "")
    }

    private fun writeLine(cmd: String) {
        val safeCmd = sanitizeToken(cmd)
        val out = output ?: throw IOException("POP3 output closed")
        out.write((safeCmd + "\r\n").toByteArray(StandardCharsets.UTF_8))
        out.flush()
    }

    private fun readLine(): String {
        val ins = input ?: throw IOException("POP3 input closed")
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = ins.read()
            if (b < 0) throw EOFException("POP3 EOF")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return String(buf.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun readMultilineLines(): List<String> {
        val lines = ArrayList<String>()
        while (true) {
            val line = readLine()
            if (line == ".") break
            lines.add(if (line.startsWith("..")) line.substring(1) else line)
        }
        return lines
    }

    private fun readMultilineBytes(): ByteArray {
        val ins = input ?: throw IOException("POP3 input closed")
        val out = ByteArrayOutputStream(8192)
        val lineBuf = ByteArrayOutputStream(256)
        while (true) {
            lineBuf.reset()
            while (true) {
                val b = ins.read()
                if (b < 0) throw EOFException("POP3 multiline EOF")
                if (b == '\n'.code) break
                if (b != '\r'.code) lineBuf.write(b)
            }
            val arr = lineBuf.toByteArray()
            if (arr.size == 1 && arr[0] == '.'.code.toByte()) {
                break
            }
            if (arr.size >= 2 && arr[0] == '.'.code.toByte() && arr[1] == '.'.code.toByte()) {
                out.write(arr, 1, arr.size - 1)
            } else {
                out.write(arr)
            }
            out.write('\r'.code)
            out.write('\n'.code)
        }
        return out.toByteArray()
    }

    override fun close() {
        runCatching {
            if (socket?.isClosed == false && output != null) {
                socket?.soTimeout = 1_500
                writeLine("QUIT")
                readLine()
            }
        }
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }
}
