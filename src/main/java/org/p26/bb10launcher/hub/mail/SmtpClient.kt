/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import android.content.Context
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.net.ssl.SSLHandshakeException

/**
 * Self-contained RFC 5321 SMTP submission client supporting verified implicit TLS (`465`),
 * mandatory `STARTTLS` (`587`), `AUTH PLAIN` / `LOGIN` / `XOAUTH2`, `Auto-BCC`, multipart MIME,
 * S/MIME detached signing, and strict envelope address injection checks.
 */
class SmtpClient(
    private val account: MailAccount,
    private val storedSecret: String,
) : Closeable {

    private data class SmtpReply(
        val code: Int,
        val lines: List<String>,
    ) {
        val summary: String get() = "$code ${lines.joinToString(" | ")}"
    }

    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: BufferedOutputStream? = null
    private val ehloLines = ArrayList<String>()

    fun connectAndAuthenticate() {
        close()
        val host = account.smtpHost.ifBlank { account.host }
        val port = account.smtpPort.takeIf { it > 0 } ?: 465

        val rawSocket: Socket = if (account.smtpTls) {
            MailTlsHelper.connectVerifiedTls(
                host = host,
                port = port,
                connectTimeoutMs = 15_000,
                readTimeoutMs = 30_000,
            )
        } else {
            Socket().apply {
                connect(InetSocketAddress(host, port), 15_000)
                soTimeout = 30_000
            }
        }
        socket = rawSocket
        input = BufferedInputStream(rawSocket.getInputStream(), 16 * 1024)
        output = BufferedOutputStream(rawSocket.getOutputStream(), 32 * 1024)

        val greeting = readReply()
        if (greeting.code != 220) {
            close()
            throw IOException("SMTP greeting failed: ${greeting.summary}")
        }

        sendEhlo()

        if (!account.smtpTls) {
            if (!ehloSupports("STARTTLS")) {
                close()
                throw SSLHandshakeException(
                    "SMTP server $host omitted STARTTLS; refusing cleartext authentication",
                )
            }
            writeLine("STARTTLS")
            val tlsReply = readReply()
            if (tlsReply.code != 220) {
                close()
                throw SSLHandshakeException("SMTP STARTTLS rejected: ${tlsReply.summary}")
            }
            val upgraded = MailTlsHelper.upgradeToVerifiedTls(
                plainSocket = rawSocket,
                host = host,
                port = port,
                readTimeoutMs = 30_000,
            )
            socket = upgraded
            input = BufferedInputStream(upgraded.getInputStream(), 16 * 1024)
            output = BufferedOutputStream(upgraded.getOutputStream(), 32 * 1024)
            sendEhlo()
        }

        val loginUser = account.username.ifBlank { account.email }
            .replace("\r", "")
            .replace("\n", "")
            .replace("\u0000", "")
        val rawCredential = MailOAuth2Helper.resolveCredential(account, storedSecret)
            .replace("\r", "")
            .replace("\n", "")
            .replace("\u0000", "")

        if (account.authType == MailAuthType.XOAUTH2_CUSTOM_CLIENT) {
            val xoauth = MailOAuth2Helper.buildXoauth2Base64(loginUser, rawCredential)
            writeLine("AUTH XOAUTH2 $xoauth")
            var authReply = readReply()
            if (authReply.code == 334) {
                writeLine("")
                authReply = readReply()
            }
            if (authReply.code != 235) {
                throw IOException("SMTP XOAUTH2 failed: ${authReply.summary}")
            }
        } else {
            val cleanPass = if (host.contains("gmail.com", ignoreCase = true)) {
                rawCredential.replace(" ", "")
            } else {
                rawCredential
            }
            val plainPayload = Base64.encodeToString(
                "\u0000$loginUser\u0000$cleanPass".toByteArray(StandardCharsets.UTF_8),
                Base64.NO_WRAP,
            )
            writeLine("AUTH PLAIN $plainPayload")
            val plainReply = readReply()
            if (plainReply.code != 235) {
                writeLine("AUTH LOGIN")
                val uPrompt = readReply()
                if (uPrompt.code != 334) {
                    throw IOException("SMTP AUTH failed: ${plainReply.summary}")
                }
                writeLine(Base64.encodeToString(loginUser.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP))
                val pPrompt = readReply()
                if (pPrompt.code != 334) {
                    throw IOException("SMTP AUTH LOGIN user failed: ${pPrompt.summary}")
                }
                writeLine(Base64.encodeToString(cleanPass.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP))
                val loginReply = readReply()
                if (loginReply.code != 235) {
                    throw IOException("SMTP AUTH LOGIN password failed: ${loginReply.summary}")
                }
            }
        }
    }

    fun sendDraft(context: Context, draft: OutgoingMailDraft) {
        val allRecipients = LinkedHashSet<String>()
        for (addr in draft.toList + draft.ccList + draft.bccList) {
            extractPureEmail(addr)?.let { allRecipients.add(it) }
        }
        if (account.autoBcc.isNotBlank()) {
            for (bcc in MimeParserAndBuilder.parseAddressList(account.autoBcc)) {
                extractPureEmail(bcc)?.let { allRecipients.add(it) }
            }
        }
        if (allRecipients.isEmpty()) {
            throw IOException("No valid recipient email address")
        }

        val senderAddr = extractPureEmail(account.email)
            ?: throw IOException("Invalid sender email address: ${account.email}")

        val smimeSigner: ((ByteArray) -> ByteArray?)? =
            if (draft.signWithSmime && account.smimeCertAlias.isNotBlank()) {
                { innerBytes ->
                    MailCryptoHelper.signMimeDetachedPkcs7(
                        context = context,
                        alias = account.smimeCertAlias,
                        canonicalMimeBytes = innerBytes,
                    )
                }
            } else {
                null
            }

        val rfc5322Bytes = MimeParserAndBuilder.buildRfc5322Message(
            account = account,
            draft = draft,
            smimeSigner = smimeSigner,
        )

        writeLine("MAIL FROM:<$senderAddr>")
        val fromReply = readReply()
        if (fromReply.code !in 200..299) {
            throw IOException("SMTP MAIL FROM rejected: ${fromReply.summary}")
        }

        var acceptedCount = 0
        for (rcpt in allRecipients) {
            writeLine("RCPT TO:<$rcpt>")
            val rcptReply = readReply()
            if (rcptReply.code in 200..299) {
                acceptedCount++
            }
        }
        if (acceptedCount == 0) {
            throw IOException("SMTP rejected all recipients")
        }

        writeLine("DATA")
        val dataPrompt = readReply()
        if (dataPrompt.code != 354) {
            throw IOException("SMTP DATA rejected: ${dataPrompt.summary}")
        }

        writeDotStuffedData(rfc5322Bytes)
        val doneReply = readReply()
        if (doneReply.code !in 200..299) {
            throw IOException("SMTP message delivery rejected: ${doneReply.summary}")
        }
    }

    /**
     * Extracts and validates an RFC 5321 envelope address, rejecting `\r`, `\n`, `\u0000`,
     * `<`, `>`, and any whitespace to prevent SMTP `RCPT TO` / `MAIL FROM` injection.
     */
    private fun extractPureEmail(raw: String): String? {
        if (raw.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
        val (_, parsedAddr) = MimeParserAndBuilder.parseFirstAddress(raw)
        val candidate = parsedAddr.trim().removePrefix("<").removeSuffix(">")
        if (candidate.isEmpty()) return null
        if (candidate.any { ch ->
                ch == '\r' || ch == '\n' || ch == '\u0000' ||
                    ch == '<' || ch == '>' || ch.isWhitespace()
            }
        ) {
            return null
        }
        val atIdx = candidate.indexOf('@')
        if (atIdx <= 0 || atIdx >= candidate.length - 1 || candidate.lastIndexOf('@') != atIdx) {
            return null
        }
        return candidate
    }

    private fun sendEhlo() {
        ehloLines.clear()
        writeLine("EHLO p26.local")
        var reply = readReply()
        if (reply.code !in 200..299) {
            writeLine("HELO p26.local")
            reply = readReply()
        }
        if (reply.code !in 200..299) {
            throw IOException("SMTP EHLO failed: ${reply.summary}")
        }
        ehloLines.addAll(reply.lines)
    }

    private fun ehloSupports(keyword: String): Boolean {
        val upper = keyword.uppercase(Locale.ROOT)
        return ehloLines.any { it.uppercase(Locale.ROOT).contains(upper) }
    }

    private fun writeDotStuffedData(rawMessage: ByteArray) {
        val out = output ?: throw IOException("SMTP output closed")
        val normalized = String(rawMessage, StandardCharsets.ISO_8859_1)
            .replace("\r\n", "\n")
            .split('\n')
        for (line in normalized) {
            if (line.startsWith(".")) {
                out.write('.'.code)
            }
            out.write(line.toByteArray(StandardCharsets.ISO_8859_1))
            out.write('\r'.code)
            out.write('\n'.code)
        }
        out.write(".\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    private fun writeLine(line: String) {
        val safeLine = line.replace("\r", "").replace("\n", "").replace("\u0000", "")
        val out = output ?: throw IOException("SMTP output closed")
        out.write((safeLine + "\r\n").toByteArray(StandardCharsets.UTF_8))
        out.flush()
    }

    private fun readReply(): SmtpReply {
        val lines = ArrayList<String>()
        var code = 0
        while (true) {
            val line = readRawLine()
            if (line.length < 3) throw IOException("Malformed SMTP reply: $line")
            code = line.substring(0, 3).toIntOrNull() ?: 500
            val sep = if (line.length > 3) line[3] else ' '
            val msg = if (line.length > 4) line.substring(4) else ""
            lines.add(msg)
            if (sep != '-') break
        }
        return SmtpReply(code = code, lines = lines)
    }

    private fun readRawLine(): String {
        val ins = input ?: throw IOException("SMTP input closed")
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = ins.read()
            if (b < 0) throw EOFException("SMTP connection closed")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return String(buf.toByteArray(), StandardCharsets.UTF_8)
    }

    override fun close() {
        runCatching {
            if (socket?.isClosed == false && output != null) {
                socket?.soTimeout = 1_500
                writeLine("QUIT")
                readReply()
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
