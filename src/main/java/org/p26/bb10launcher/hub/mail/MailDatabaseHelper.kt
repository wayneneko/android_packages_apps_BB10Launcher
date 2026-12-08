/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Dedicated WAL SQLite database (`bb10_hub_mail_v1.db`) for BB10 Hub Phase 2 Native Email:
 * - Stores mail accounts with secrets (passwords / app passwords / OAuth2 refresh tokens)
 *   encrypted at rest via Android Hardware `KeyStore` AES-256-GCM.
 * - Stores folders, cached messages, attachment metadata, and sender->folder filing frequencies
 *   powering BlackBerry 10 Smart Folder Filing predictions.
 */
class MailDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE mail_accounts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                email TEXT NOT NULL UNIQUE,
                display_name TEXT NOT NULL,
                color_argb INTEGER NOT NULL,
                protocol TEXT NOT NULL,
                host TEXT NOT NULL,
                port INTEGER NOT NULL,
                use_tls INTEGER NOT NULL,
                username TEXT NOT NULL,
                smtp_host TEXT NOT NULL,
                smtp_port INTEGER NOT NULL,
                smtp_tls INTEGER NOT NULL,
                jmap_session_url TEXT NOT NULL DEFAULT '',
                auth_type TEXT NOT NULL,
                oauth_client_id TEXT NOT NULL DEFAULT '',
                oauth_client_secret_enc TEXT NOT NULL DEFAULT '',
                oauth_token_endpoint TEXT NOT NULL DEFAULT '',
                encrypted_secret TEXT NOT NULL DEFAULT '',
                signature TEXT NOT NULL DEFAULT '',
                auto_bcc TEXT NOT NULL DEFAULT '',
                sync_interval_min INTEGER NOT NULL DEFAULT 15,
                idle_push_enabled INTEGER NOT NULL DEFAULT 1,
                smime_cert_alias TEXT NOT NULL DEFAULT '',
                jmap_ooo_enabled INTEGER NOT NULL DEFAULT 0,
                jmap_ooo_body TEXT NOT NULL DEFAULT '',
                created_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE mail_folders (
                account_id INTEGER NOT NULL,
                full_path TEXT NOT NULL,
                display_name TEXT NOT NULL,
                role TEXT NOT NULL,
                unread_count INTEGER NOT NULL DEFAULT 0,
                delimiter TEXT NOT NULL DEFAULT '/',
                remote_mailbox_id TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (account_id, full_path),
                FOREIGN KEY (account_id) REFERENCES mail_accounts(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE mail_messages (
                account_id INTEGER NOT NULL,
                folder_path TEXT NOT NULL,
                uid INTEGER NOT NULL,
                remote_jmap_id TEXT,
                message_id_hdr TEXT NOT NULL DEFAULT '',
                in_reply_to TEXT NOT NULL DEFAULT '',
                references_hdr TEXT NOT NULL DEFAULT '',
                from_name TEXT NOT NULL DEFAULT '',
                from_address TEXT NOT NULL DEFAULT '',
                to_json TEXT NOT NULL DEFAULT '[]',
                cc_json TEXT NOT NULL DEFAULT '[]',
                subject TEXT NOT NULL DEFAULT '',
                snippet TEXT NOT NULL DEFAULT '',
                plain_body TEXT NOT NULL DEFAULT '',
                html_body TEXT NOT NULL DEFAULT '',
                timestamp_ms INTEGER NOT NULL,
                is_read INTEGER NOT NULL DEFAULT 0,
                is_flagged INTEGER NOT NULL DEFAULT 0,
                is_unseen INTEGER NOT NULL DEFAULT 0,
                is_high_importance INTEGER NOT NULL DEFAULT 0,
                security_status TEXT NOT NULL DEFAULT 'NONE',
                attachments_json TEXT NOT NULL DEFAULT '[]',
                PRIMARY KEY (account_id, folder_path, uid),
                FOREIGN KEY (account_id) REFERENCES mail_accounts(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )

        db.execSQL(
            "CREATE INDEX idx_mail_messages_ts ON mail_messages(timestamp_ms DESC)",
        )
        db.execSQL(
            "CREATE INDEX idx_mail_messages_acc_folder ON mail_messages(account_id, folder_path, timestamp_ms DESC)",
        )

        db.execSQL(
            """
            CREATE TABLE mail_filing_history (
                account_id INTEGER NOT NULL,
                sender_address TEXT NOT NULL,
                target_folder TEXT NOT NULL,
                hit_count INTEGER NOT NULL DEFAULT 1,
                updated_ms INTEGER NOT NULL,
                PRIMARY KEY (account_id, sender_address, target_folder),
                FOREIGN KEY (account_id) REFERENCES mail_accounts(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 initial schema
    }

    @Synchronized
    fun upsertAccount(account: MailAccount, plainSecret: String?): Long {
        val db = writableDatabase
        val existingId = if (account.id > 0L) {
            account.id
        } else {
            queryAccountIdByEmail(db, account.email)
        }

        val values = ContentValues().apply {
            put("email", account.email.trim())
            put("display_name", account.displayName.trim().ifEmpty { account.email.trim() })
            put("color_argb", account.colorArgb)
            put("protocol", account.protocol.name)
            put("host", account.host.trim())
            put("port", account.port)
            put("use_tls", if (account.useTls) 1 else 0)
            put("username", account.username.trim().ifEmpty { account.email.trim() })
            put("smtp_host", account.smtpHost.trim())
            put("smtp_port", account.smtpPort)
            put("smtp_tls", if (account.smtpTls) 1 else 0)
            put("jmap_session_url", account.jmapSessionUrl.trim())
            put("auth_type", account.authType.name)
            put("oauth_client_id", account.oauthClientId.trim())
            if (account.oauthClientSecret.isNotEmpty()) {
                put("oauth_client_secret_enc", KeyStoreCipher.encrypt(account.oauthClientSecret))
            }
            put("oauth_token_endpoint", account.oauthTokenEndpoint.trim())
            if (!plainSecret.isNullOrEmpty()) {
                put("encrypted_secret", KeyStoreCipher.encrypt(plainSecret))
            }
            put("signature", account.signature)
            put("auto_bcc", account.autoBcc.trim())
            put("sync_interval_min", account.syncIntervalMin.coerceIn(5, 360))
            put("idle_push_enabled", if (account.idlePushEnabled) 1 else 0)
            put("smime_cert_alias", account.smimeCertAlias)
            put("jmap_ooo_enabled", if (account.jmapOutOfOfficeEnabled) 1 else 0)
            put("jmap_ooo_body", account.jmapOutOfOfficeBody)
        }

        return if (existingId != null && existingId > 0L) {
            db.update(
                "mail_accounts",
                values,
                "id = ?",
                arrayOf(existingId.toString()),
            )
            existingId
        } else {
            values.put("created_ms", System.currentTimeMillis())
            db.insertOrThrow("mail_accounts", null, values)
        }
    }

    private fun queryAccountIdByEmail(db: SQLiteDatabase, email: String): Long? {
        db.rawQuery(
            "SELECT id FROM mail_accounts WHERE LOWER(email) = LOWER(?) LIMIT 1",
            arrayOf(email.trim()),
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else null
        }
    }

    fun getAllAccounts(): List<MailAccount> {
        val out = ArrayList<MailAccount>()
        readableDatabase.rawQuery(
            "SELECT * FROM mail_accounts ORDER BY id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(readAccountRow(c))
            }
        }
        return out
    }

    fun getAccountById(accountId: Long): MailAccount? {
        readableDatabase.rawQuery(
            "SELECT * FROM mail_accounts WHERE id = ? LIMIT 1",
            arrayOf(accountId.toString()),
        ).use { c ->
            return if (c.moveToFirst()) readAccountRow(c) else null
        }
    }

    fun getDecryptedSecret(accountId: Long): String {
        readableDatabase.rawQuery(
            "SELECT encrypted_secret FROM mail_accounts WHERE id = ? LIMIT 1",
            arrayOf(accountId.toString()),
        ).use { c ->
            if (!c.moveToFirst()) return ""
            val enc = c.getString(0) ?: return ""
            return KeyStoreCipher.decrypt(enc)
        }
    }

    fun getDecryptedOAuthClientSecret(accountId: Long): String {
        if (accountId <= 0L) return ""
        readableDatabase.rawQuery(
            "SELECT oauth_client_secret_enc FROM mail_accounts WHERE id = ? LIMIT 1",
            arrayOf(accountId.toString()),
        ).use { c ->
            if (!c.moveToFirst()) return ""
            val enc = c.getString(0) ?: return ""
            return if (enc.isNotEmpty()) KeyStoreCipher.decrypt(enc) else ""
        }
    }

    @Synchronized
    fun deleteAccount(accountId: Long) {
        writableDatabase.delete("mail_accounts", "id = ?", arrayOf(accountId.toString()))
    }

    @Synchronized
    fun updateAccountOutOfOffice(accountId: Long, enabled: Boolean, body: String) {
        val values = ContentValues().apply {
            put("jmap_ooo_enabled", if (enabled) 1 else 0)
            put("jmap_ooo_body", body)
        }
        writableDatabase.update("mail_accounts", values, "id = ?", arrayOf(accountId.toString()))
    }

    @Synchronized
    fun replaceFolders(accountId: Long, folders: List<MailFolder>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("mail_folders", "account_id = ?", arrayOf(accountId.toString()))
            for (f in folders) {
                val cv = ContentValues().apply {
                    put("account_id", accountId)
                    put("full_path", f.fullPath)
                    put("display_name", f.displayName)
                    put("role", f.role.name)
                    put("unread_count", f.unreadCount)
                    put("delimiter", f.delimiter)
                    put("remote_mailbox_id", f.remoteMailboxId)
                }
                db.insertWithOnConflict("mail_folders", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getFolders(accountId: Long): List<MailFolder> {
        val out = ArrayList<MailFolder>()
        readableDatabase.rawQuery(
            "SELECT account_id, full_path, display_name, role, unread_count, delimiter, remote_mailbox_id " +
                "FROM mail_folders WHERE account_id = ? ORDER BY CASE role " +
                "WHEN 'INBOX' THEN 0 WHEN 'SENT' THEN 1 WHEN 'DRAFTS' THEN 2 " +
                "WHEN 'ARCHIVE' THEN 3 WHEN 'TRASH' THEN 4 ELSE 5 END, display_name COLLATE NOCASE ASC",
            arrayOf(accountId.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    MailFolder(
                        accountId = c.getLong(0),
                        fullPath = c.getString(1),
                        displayName = c.getString(2),
                        role = runCatching { MailFolderRole.valueOf(c.getString(3)) }
                            .getOrDefault(MailFolderRole.CUSTOM),
                        unreadCount = c.getInt(4),
                        delimiter = c.getString(5) ?: "/",
                        remoteMailboxId = c.getString(6) ?: "",
                    ),
                )
            }
        }
        return out
    }

    @Synchronized
    fun upsertMessages(
        accountId: Long,
        folderPath: String,
        messages: List<MailMessageRecord>,
        markNewUnreadAsUnseen: Boolean,
    ) {
        if (messages.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (msg in messages) {
                val existingState = queryExistingMessageFlags(db, accountId, folderPath, msg.uid)
                val isUnseen = when {
                    msg.isRead -> false
                    existingState != null -> existingState.isUnseen
                    else -> markNewUnreadAsUnseen
                }
                val mergedAttachments = if (existingState != null && existingState.attachments.isNotEmpty()) {
                    mergeAttachmentCachePaths(msg.attachments, existingState.attachments)
                } else {
                    msg.attachments
                }

                val cv = ContentValues().apply {
                    put("account_id", accountId)
                    put("folder_path", folderPath)
                    put("uid", msg.uid)
                    put("remote_jmap_id", msg.remoteJmapId)
                    put("message_id_hdr", msg.messageIdHeader)
                    put("in_reply_to", msg.inReplyTo)
                    put("references_hdr", msg.references)
                    put("from_name", msg.fromName)
                    put("from_address", msg.fromAddress)
                    put("to_json", encodeStringList(msg.toList))
                    put("cc_json", encodeStringList(msg.ccList))
                    put("subject", msg.subject)
                    put("snippet", msg.snippet)
                    if (msg.plainBody.isNotEmpty() || existingState == null) {
                        put("plain_body", msg.plainBody)
                    } else {
                        put("plain_body", existingState.plainBody)
                    }
                    if (msg.htmlBody.isNotEmpty() || existingState == null) {
                        put("html_body", msg.htmlBody)
                    } else {
                        put("html_body", existingState.htmlBody)
                    }
                    put("timestamp_ms", msg.timestampMs)
                    put("is_read", if (msg.isRead) 1 else 0)
                    put("is_flagged", if (msg.isFlagged) 1 else 0)
                    put("is_unseen", if (isUnseen) 1 else 0)
                    put("is_high_importance", if (msg.isHighImportance) 1 else 0)
                    put("security_status", msg.securityStatus.name)
                    put("attachments_json", encodeAttachments(mergedAttachments))
                }
                db.insertWithOnConflict("mail_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private data class ExistingMsgMeta(
        val isUnseen: Boolean,
        val plainBody: String,
        val htmlBody: String,
        val attachments: List<MailAttachmentMeta>,
    )

    private fun queryExistingMessageFlags(
        db: SQLiteDatabase,
        accountId: Long,
        folderPath: String,
        uid: Long,
    ): ExistingMsgMeta? {
        db.rawQuery(
            "SELECT is_unseen, plain_body, html_body, attachments_json FROM mail_messages " +
                "WHERE account_id = ? AND folder_path = ? AND uid = ? LIMIT 1",
            arrayOf(accountId.toString(), folderPath, uid.toString()),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return ExistingMsgMeta(
                isUnseen = c.getInt(0) != 0,
                plainBody = c.getString(1) ?: "",
                htmlBody = c.getString(2) ?: "",
                attachments = decodeAttachments(c.getString(3)),
            )
        }
    }

    private fun mergeAttachmentCachePaths(
        fresh: List<MailAttachmentMeta>,
        cached: List<MailAttachmentMeta>,
    ): List<MailAttachmentMeta> {
        if (fresh.isEmpty()) return cached
        val byKey = cached.associateBy { "${it.partId}|${it.fileName}" }
        return fresh.map { item ->
            val old = byKey["${item.partId}|${item.fileName}"]
            if (old != null && (item.localPath.isNullOrEmpty() || item.contentUri.isNullOrEmpty())) {
                item.copy(
                    localPath = item.localPath ?: old.localPath,
                    contentUri = item.contentUri ?: old.contentUri,
                )
            } else {
                item
            }
        }
    }

    fun queryTimelineMessages(limit: Int = 500): List<MailMessageRecord> {
        val out = ArrayList<MailMessageRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM mail_messages ORDER BY timestamp_ms DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(readMessageRow(c))
            }
        }
        return out
    }

    fun getMessage(accountId: Long, folderPath: String, uid: Long): MailMessageRecord? {
        readableDatabase.rawQuery(
            "SELECT * FROM mail_messages WHERE account_id = ? AND folder_path = ? AND uid = ? LIMIT 1",
            arrayOf(accountId.toString(), folderPath, uid.toString()),
        ).use { c ->
            return if (c.moveToFirst()) readMessageRow(c) else null
        }
    }

    fun queryMessagesWithAttachments(): List<MailMessageRecord> {
        val out = ArrayList<MailMessageRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM mail_messages WHERE attachments_json != '[]' AND attachments_json != '' " +
                "ORDER BY timestamp_ms DESC LIMIT 400",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val record = readMessageRow(c)
                if (record.attachments.isNotEmpty()) {
                    out.add(record)
                }
            }
        }
        return out
    }

    @Synchronized
    fun setMessageRead(accountId: Long, folderPath: String, uid: Long, read: Boolean) {
        val cv = ContentValues().apply {
            put("is_read", if (read) 1 else 0)
            if (read) put("is_unseen", 0)
        }
        writableDatabase.update(
            "mail_messages",
            cv,
            "account_id = ? AND folder_path = ? AND uid = ?",
            arrayOf(accountId.toString(), folderPath, uid.toString()),
        )
    }

    @Synchronized
    fun clearAllUnseen() {
        val cv = ContentValues().apply {
            put("is_unseen", 0)
        }
        writableDatabase.update("mail_messages", cv, "is_unseen != 0", null)
    }

    @Synchronized
    fun setMessageFlagged(accountId: Long, folderPath: String, uid: Long, flagged: Boolean) {
        val cv = ContentValues().apply {
            put("is_flagged", if (flagged) 1 else 0)
        }
        writableDatabase.update(
            "mail_messages",
            cv,
            "account_id = ? AND folder_path = ? AND uid = ?",
            arrayOf(accountId.toString(), folderPath, uid.toString()),
        )
    }

    @Synchronized
    fun deleteMessage(accountId: Long, folderPath: String, uid: Long) {
        writableDatabase.delete(
            "mail_messages",
            "account_id = ? AND folder_path = ? AND uid = ?",
            arrayOf(accountId.toString(), folderPath, uid.toString()),
        )
    }

    @Synchronized
    fun updateAttachmentCache(
        accountId: Long,
        folderPath: String,
        uid: Long,
        partId: String,
        localPath: String,
        contentUri: String?,
    ) {
        val msg = getMessage(accountId, folderPath, uid) ?: return
        val updated = msg.attachments.map { att ->
            if (att.partId == partId) {
                att.copy(localPath = localPath, contentUri = contentUri ?: att.contentUri)
            } else {
                att
            }
        }
        val cv = ContentValues().apply {
            put("attachments_json", encodeAttachments(updated))
        }
        writableDatabase.update(
            "mail_messages",
            cv,
            "account_id = ? AND folder_path = ? AND uid = ?",
            arrayOf(accountId.toString(), folderPath, uid.toString()),
        )
    }

    @Synchronized
    fun recordFolderFiling(accountId: Long, senderAddress: String, targetFolder: String) {
        val normSender = senderAddress.trim().lowercase(Locale.ROOT)
        if (normSender.isEmpty() || targetFolder.isBlank()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.execSQL(
            """
            INSERT INTO mail_filing_history (account_id, sender_address, target_folder, hit_count, updated_ms)
            VALUES (?, ?, ?, 1, ?)
            ON CONFLICT(account_id, sender_address, target_folder)
            DO UPDATE SET hit_count = hit_count + 1, updated_ms = excluded.updated_ms
            """.trimIndent(),
            arrayOf<Any>(accountId, normSender, targetFolder, now),
        )
    }

    fun querySuggestedFolderPaths(accountId: Long, senderAddress: String, limit: Int = 3): List<String> {
        val normSender = senderAddress.trim().lowercase(Locale.ROOT)
        val domain = normSender.substringAfter('@', "")
        val out = LinkedHashSet<String>()
        val db = readableDatabase

        if (normSender.isNotEmpty()) {
            db.rawQuery(
                "SELECT target_folder FROM mail_filing_history " +
                    "WHERE account_id = ? AND sender_address = ? " +
                    "ORDER BY hit_count DESC, updated_ms DESC LIMIT ?",
                arrayOf(accountId.toString(), normSender, limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(c.getString(0))
                }
            }
        }

        if (out.size < limit && domain.isNotEmpty()) {
            db.rawQuery(
                "SELECT target_folder, SUM(hit_count) AS total_hits FROM mail_filing_history " +
                    "WHERE account_id = ? AND sender_address LIKE ? " +
                    "GROUP BY target_folder ORDER BY total_hits DESC LIMIT ?",
                arrayOf(accountId.toString(), "%@$domain", limit.toString()),
            ).use { c ->
                while (c.moveToNext() && out.size < limit) {
                    out.add(c.getString(0))
                }
            }
        }

        if (out.size < limit) {
            db.rawQuery(
                "SELECT target_folder, SUM(hit_count) AS total_hits FROM mail_filing_history " +
                    "WHERE account_id = ? GROUP BY target_folder ORDER BY total_hits DESC LIMIT ?",
                arrayOf(accountId.toString(), limit.toString()),
            ).use { c ->
                while (c.moveToNext() && out.size < limit) {
                    out.add(c.getString(0))
                }
            }
        }

        return out.toList()
    }

    private fun readAccountRow(c: Cursor): MailAccount {
        // Do NOT decrypt oauth_client_secret_enc eagerly here; decrypt lazily on IO only when needed.
        return MailAccount(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            email = c.getString(c.getColumnIndexOrThrow("email")) ?: "",
            displayName = c.getString(c.getColumnIndexOrThrow("display_name")) ?: "",
            colorArgb = c.getInt(c.getColumnIndexOrThrow("color_argb")),
            protocol = runCatching {
                MailProtocol.valueOf(c.getString(c.getColumnIndexOrThrow("protocol")))
            }.getOrDefault(MailProtocol.IMAP),
            host = c.getString(c.getColumnIndexOrThrow("host")) ?: "",
            port = c.getInt(c.getColumnIndexOrThrow("port")),
            useTls = c.getInt(c.getColumnIndexOrThrow("use_tls")) != 0,
            username = c.getString(c.getColumnIndexOrThrow("username")) ?: "",
            smtpHost = c.getString(c.getColumnIndexOrThrow("smtp_host")) ?: "",
            smtpPort = c.getInt(c.getColumnIndexOrThrow("smtp_port")),
            smtpTls = c.getInt(c.getColumnIndexOrThrow("smtp_tls")) != 0,
            jmapSessionUrl = c.getString(c.getColumnIndexOrThrow("jmap_session_url")) ?: "",
            authType = runCatching {
                MailAuthType.valueOf(c.getString(c.getColumnIndexOrThrow("auth_type")))
            }.getOrDefault(MailAuthType.PASSWORD_OR_APP_PASS),
            oauthClientId = c.getString(c.getColumnIndexOrThrow("oauth_client_id")) ?: "",
            oauthClientSecret = "",
            oauthTokenEndpoint = c.getString(c.getColumnIndexOrThrow("oauth_token_endpoint")) ?: "",
            signature = c.getString(c.getColumnIndexOrThrow("signature")) ?: "",
            autoBcc = c.getString(c.getColumnIndexOrThrow("auto_bcc")) ?: "",
            syncIntervalMin = c.getInt(c.getColumnIndexOrThrow("sync_interval_min")),
            idlePushEnabled = c.getInt(c.getColumnIndexOrThrow("idle_push_enabled")) != 0,
            smimeCertAlias = c.getString(c.getColumnIndexOrThrow("smime_cert_alias")) ?: "",
            jmapOutOfOfficeEnabled = c.getInt(c.getColumnIndexOrThrow("jmap_ooo_enabled")) != 0,
            jmapOutOfOfficeBody = c.getString(c.getColumnIndexOrThrow("jmap_ooo_body")) ?: "",
        )
    }

    private fun readMessageRow(c: Cursor): MailMessageRecord {
        return MailMessageRecord(
            uid = c.getLong(c.getColumnIndexOrThrow("uid")),
            accountId = c.getLong(c.getColumnIndexOrThrow("account_id")),
            folderPath = c.getString(c.getColumnIndexOrThrow("folder_path")) ?: "INBOX",
            remoteJmapId = c.getString(c.getColumnIndexOrThrow("remote_jmap_id")),
            messageIdHeader = c.getString(c.getColumnIndexOrThrow("message_id_hdr")) ?: "",
            inReplyTo = c.getString(c.getColumnIndexOrThrow("in_reply_to")) ?: "",
            references = c.getString(c.getColumnIndexOrThrow("references_hdr")) ?: "",
            fromName = c.getString(c.getColumnIndexOrThrow("from_name")) ?: "",
            fromAddress = c.getString(c.getColumnIndexOrThrow("from_address")) ?: "",
            toList = decodeStringList(c.getString(c.getColumnIndexOrThrow("to_json"))),
            ccList = decodeStringList(c.getString(c.getColumnIndexOrThrow("cc_json"))),
            subject = c.getString(c.getColumnIndexOrThrow("subject")) ?: "",
            snippet = c.getString(c.getColumnIndexOrThrow("snippet")) ?: "",
            plainBody = c.getString(c.getColumnIndexOrThrow("plain_body")) ?: "",
            htmlBody = c.getString(c.getColumnIndexOrThrow("html_body")) ?: "",
            timestampMs = c.getLong(c.getColumnIndexOrThrow("timestamp_ms")),
            isRead = c.getInt(c.getColumnIndexOrThrow("is_read")) != 0,
            isFlagged = c.getInt(c.getColumnIndexOrThrow("is_flagged")) != 0,
            isUnseen = c.getInt(c.getColumnIndexOrThrow("is_unseen")) != 0,
            isHighImportance = c.getInt(c.getColumnIndexOrThrow("is_high_importance")) != 0,
            securityStatus = runCatching {
                MailSecurityStatus.valueOf(c.getString(c.getColumnIndexOrThrow("security_status")))
            }.getOrDefault(MailSecurityStatus.NONE),
            attachments = decodeAttachments(c.getString(c.getColumnIndexOrThrow("attachments_json"))),
        )
    }

    private fun encodeStringList(items: List<String>): String {
        val arr = JSONArray()
        for (s in items) arr.put(s)
        return arr.toString()
    }

    private fun decodeStringList(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            val list = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotBlank()) list.add(s)
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun encodeAttachments(list: List<MailAttachmentMeta>): String {
        if (list.isEmpty()) return "[]"
        val arr = JSONArray()
        for (att in list) {
            val obj = JSONObject().apply {
                put("partId", att.partId)
                put("fileName", att.fileName)
                put("mimeType", att.mimeType)
                put("sizeBytes", att.sizeBytes)
                put("contentId", att.contentId ?: "")
                put("encoding", att.encoding)
                put("localPath", att.localPath ?: "")
                put("contentUri", att.contentUri ?: "")
                put("remoteBlobId", att.remoteBlobId ?: "")
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeAttachments(json: String?): List<MailAttachmentMeta> {
        if (json.isNullOrBlank() || json == "[]") return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            val list = ArrayList<MailAttachmentMeta>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(
                    MailAttachmentMeta(
                        partId = obj.optString("partId", "${i + 1}"),
                        fileName = obj.optString("fileName", "attachment_${i + 1}"),
                        mimeType = obj.optString("mimeType", "application/octet-stream"),
                        sizeBytes = obj.optLong("sizeBytes", 0L),
                        contentId = obj.optString("contentId").takeIf { it.isNotEmpty() },
                        encoding = obj.optString("encoding", "BASE64"),
                        localPath = obj.optString("localPath").takeIf { it.isNotEmpty() },
                        contentUri = obj.optString("contentUri").takeIf { it.isNotEmpty() },
                        remoteBlobId = obj.optString("remoteBlobId").takeIf { it.isNotEmpty() },
                    ),
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    /**
     * Hardware-backed AndroidKeyStore AES-256-GCM credential cipher.
     */
    private object KeyStoreCipher {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "bb10_hub_mail_cred_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        @Synchronized
        private fun getOrCreateKey(forceRegenerate: Boolean = false): SecretKey {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (forceRegenerate) {
                runCatching { ks.deleteEntry(KEY_ALIAS) }
            } else {
                val existing = try {
                    ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
                } catch (e: UnrecoverableKeyException) {
                    Log.w(TAG, "KeyStore key unrecoverable; regenerating $KEY_ALIAS", e)
                    runCatching { ks.deleteEntry(KEY_ALIAS) }
                    null
                }
                if (existing != null) {
                    return existing.secretKey
                }
            }
            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            return keyGen.generateKey()
        }

        private fun encryptWithKey(plainText: String, key: SecretKey): String {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            return "$ivB64:$ctB64"
        }

        @Synchronized
        fun encrypt(plainText: String): String {
            if (plainText.isEmpty()) return ""
            return try {
                encryptWithKey(plainText, getOrCreateKey(forceRegenerate = false))
            } catch (invalidated: Throwable) {
                if (invalidated is KeyPermanentlyInvalidatedException ||
                    invalidated is UnrecoverableKeyException ||
                    invalidated is InvalidKeyException
                ) {
                    Log.w(TAG, "KeyStore key invalidated; deleting $KEY_ALIAS and retrying once", invalidated)
                    try {
                        encryptWithKey(plainText, getOrCreateKey(forceRegenerate = true))
                    } catch (retryErr: Throwable) {
                        Log.e(TAG, "KeyStore encrypt retry failed", retryErr)
                        throw GeneralSecurityException("KeyStore encryption failed after key regeneration", retryErr)
                    }
                } else {
                    Log.e(TAG, "KeyStore encrypt failed", invalidated)
                    throw GeneralSecurityException("KeyStore encryption failed", invalidated)
                }
            }
        }

        fun decrypt(blob: String): String {
            if (blob.isEmpty()) return ""
            val sep = blob.indexOf(':')
            if (sep <= 0 || sep >= blob.length - 1) return ""
            return try {
                val iv = Base64.decode(blob.substring(0, sep), Base64.NO_WRAP)
                val ct = Base64.decode(blob.substring(sep + 1), Base64.NO_WRAP)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(ct), StandardCharsets.UTF_8)
            } catch (t: Throwable) {
                Log.e(TAG, "KeyStore decrypt failed", t)
                ""
            }
        }
    }

    companion object {
        private const val TAG = "MailDatabaseHelper"
        private const val DB_NAME = "bb10_hub_mail_v1.db"
        private const val DB_VERSION = 1
    }
}
