/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log

/**
 * WAL-backed SQLite persistence store for BlackBerry Hub history (v4).
 *
 * Supports:
 * - Multi-line `full_body` storage + local `conversation_context` (persisted outgoing `RemoteInput`
 *   inline replies) for the BB10 In-Hub Detail Viewer (`HubItemDetailView`).
 * - Persisted Android Conversation `shortcut_id` for post-dismissal `LauncherApps.startShortcut()`.
 * - Four-tier `persistence_tier` (`EPHEMERAL_AUTO_REMOVE` items self-clean upon click/dismissal).
 * - Separate `is_unseen` (drives `☰`, Left Drawer, App Grid Red Splat `*`, & P26 GPIO LED) vs
 *   `user_marked_unread` (drives explicit row-level Red Splat `*`).
 * - Persistent `is_flagged`, `is_filed`, `has_high_importance`, and `hub_priority_rules` table.
 */
class HubDatabaseHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION,
) {

    data class RowReadMeta(
        val id: String,
        val isRead: Boolean,
        val userReadOverride: Boolean,
        val userMarkedUnread: Boolean,
        val isUnseen: Boolean,
        val isFlagged: Boolean = false,
        val isFiled: Boolean = false,
    )

    data class StoredPackageSummary(
        val packageName: String,
        val userId: Int,
        val appLabel: String,
        val itemCount: Int,
    )

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_ITEMS (
                $COL_ID TEXT PRIMARY KEY,
                $COL_SOURCE TEXT NOT NULL,
                $COL_CATEGORY TEXT NOT NULL,
                $COL_PACKAGE_NAME TEXT NOT NULL,
                $COL_APP_NAME TEXT NOT NULL,
                $COL_USER_ID INTEGER NOT NULL DEFAULT 0,
                $COL_TITLE TEXT NOT NULL,
                $COL_BODY TEXT NOT NULL,
                $COL_FULL_BODY TEXT NOT NULL DEFAULT '',
                $COL_SUB_TEXT TEXT NOT NULL DEFAULT '',
                $COL_TIMESTAMP_MS INTEGER NOT NULL,
                $COL_IS_READ INTEGER NOT NULL DEFAULT 0,
                $COL_USER_READ_OVERRIDE INTEGER NOT NULL DEFAULT 0,
                $COL_USER_MARKED_UNREAD INTEGER NOT NULL DEFAULT 0,
                $COL_IS_UNSEEN INTEGER NOT NULL DEFAULT 0,
                $COL_IS_PRIORITY INTEGER NOT NULL DEFAULT 0,
                $COL_PERSISTENCE_TIER TEXT NOT NULL DEFAULT 'PERSIST_CONTENT',
                $COL_SHORTCUT_ID TEXT,
                $COL_PROVIDER_READ INTEGER NOT NULL DEFAULT 0,
                $COL_IS_INCOMING INTEGER NOT NULL DEFAULT 1,
                $COL_IS_ACTIVE INTEGER NOT NULL DEFAULT 0,
                $COL_DELETED INTEGER NOT NULL DEFAULT 0,
                $COL_SBN_KEY TEXT,
                $COL_CONTACT_ADDRESS TEXT,
                $COL_THREAD_ID INTEGER NOT NULL DEFAULT -1,
                $COL_CALL_TYPE INTEGER NOT NULL DEFAULT 0,
                $COL_CALL_DURATION_SEC INTEGER NOT NULL DEFAULT 0,
                $COL_CONTENT_HASH TEXT NOT NULL DEFAULT '',
                $COL_IS_FLAGGED INTEGER NOT NULL DEFAULT 0,
                $COL_IS_FILED INTEGER NOT NULL DEFAULT 0,
                $COL_CONVERSATION_CONTEXT TEXT NOT NULL DEFAULT '',
                $COL_HAS_HIGH_IMPORTANCE INTEGER NOT NULL DEFAULT 0,
                $COL_UPDATED_AT_MS INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX idx_hub_visible_time ON $TABLE_ITEMS ($COL_DELETED, $COL_TIMESTAMP_MS DESC)",
        )
        db.execSQL(
            "CREATE INDEX idx_hub_sbn_key ON $TABLE_ITEMS ($COL_SBN_KEY)",
        )
        db.execSQL(
            "CREATE INDEX idx_hub_pkg_unread ON $TABLE_ITEMS ($COL_PACKAGE_NAME, $COL_DELETED, $COL_IS_READ)",
        )
        createPriorityRulesTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            addColumnIfMissing(db, TABLE_ITEMS, COL_PROVIDER_READ, "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, TABLE_ITEMS, COL_IS_INCOMING, "INTEGER NOT NULL DEFAULT 1")
        }
        if (oldVersion < 3) {
            addColumnIfMissing(db, TABLE_ITEMS, COL_FULL_BODY, "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, TABLE_ITEMS, COL_USER_MARKED_UNREAD, "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, TABLE_ITEMS, COL_IS_UNSEEN, "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, TABLE_ITEMS, COL_IS_PRIORITY, "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(
                db,
                TABLE_ITEMS,
                COL_PERSISTENCE_TIER,
                "TEXT NOT NULL DEFAULT 'PERSIST_CONTENT'",
            )
            addColumnIfMissing(db, TABLE_ITEMS, COL_SHORTCUT_ID, "TEXT")
        }
        if (oldVersion < 4) {
            addColumnIfMissing(db, TABLE_ITEMS, COL_IS_FLAGGED, "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, TABLE_ITEMS, COL_IS_FILED, "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, TABLE_ITEMS, COL_CONVERSATION_CONTEXT, "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, TABLE_ITEMS, COL_HAS_HIGH_IMPORTANCE, "INTEGER NOT NULL DEFAULT 0")
            createPriorityRulesTable(db)
        }
    }

    private fun createPriorityRulesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_PRIORITY_RULES (
                $COL_RULE_SENDER_KEY TEXT PRIMARY KEY,
                $COL_RULE_IS_PRIORITY INTEGER NOT NULL,
                $COL_RULE_UPDATED_MS INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun addColumnIfMissing(
        db: SQLiteDatabase,
        table: String,
        column: String,
        definition: String,
    ) {
        var exists = false
        try {
            db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIdx >= 0 && column.equals(cursor.getString(nameIdx), ignoreCase = true)) {
                        exists = true
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking table_info for $table.$column", e)
        }
        if (!exists) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
        }
    }

    fun upsertNotification(
        snapshot: NotificationRecordSnapshot,
        markNewAsUnseen: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            upsertNotificationLocked(db, snapshot, markNewAsUnseen, nowMs)
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upsert notification ${snapshot.sbnKey}", e)
        } finally {
            db.endTransaction()
        }
    }

    fun syncActiveNotifications(
        snapshots: List<NotificationRecordSnapshot>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val activeKeys = snapshots.map { it.sbnKey }.toSet()

            db.query(
                TABLE_ITEMS,
                arrayOf(COL_ID, COL_SBN_KEY, COL_PERSISTENCE_TIER),
                "$COL_SOURCE = ? AND $COL_IS_ACTIVE = 1",
                arrayOf(HubSource.NOTIFICATION.name),
                null,
                null,
                null,
            ).use { cursor ->
                val toDeactivate = mutableListOf<String>()
                val toDeleteEphemeral = mutableListOf<String>()
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val key = cursor.getString(1)
                    val tier = cursor.getString(2)
                    if (key == null || key !in activeKeys) {
                        if (tier == HubPersistenceTier.EPHEMERAL_AUTO_REMOVE.name) {
                            toDeleteEphemeral.add(id)
                        } else {
                            toDeactivate.add(id)
                        }
                    }
                }
                for (id in toDeleteEphemeral) {
                    db.delete(TABLE_ITEMS, "$COL_ID = ?", arrayOf(id))
                }
                if (toDeactivate.isNotEmpty()) {
                    val cv = ContentValues().apply {
                        put(COL_IS_ACTIVE, 0)
                        put(COL_UPDATED_AT_MS, nowMs)
                    }
                    for (id in toDeactivate) {
                        db.update(TABLE_ITEMS, cv, "$COL_ID = ?", arrayOf(id))
                    }
                }
            }

            for (snap in snapshots) {
                upsertNotificationLocked(db, snap, markNewAsUnseen = false, nowMs = nowMs)
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync active notifications", e)
        } finally {
            db.endTransaction()
        }
    }

    private fun upsertNotificationLocked(
        db: SQLiteDatabase,
        snapshot: NotificationRecordSnapshot,
        markNewAsUnseen: Boolean,
        nowMs: Long,
    ) {
        val id = notificationId(snapshot.sbnKey)
        var existingHash: String? = null
        var existingRead = 0
        var existingOverride = 0
        var existingUserMarkedUnread = 0
        var existingUnseen = 0
        var existingDeleted = 0
        var existingTimestamp = 0L
        var existingShortcut: String? = null
        var existingFlagged = 0
        var existingFiled = 0
        var existingContext = ""
        var existingContactAddr: String? = null
        var existingFullBody: String? = null
        var existingThreadId = -1L

        db.query(
            TABLE_ITEMS,
            arrayOf(
                COL_CONTENT_HASH,
                COL_IS_READ,
                COL_USER_READ_OVERRIDE,
                COL_USER_MARKED_UNREAD,
                COL_IS_UNSEEN,
                COL_DELETED,
                COL_TIMESTAMP_MS,
                COL_SHORTCUT_ID,
                COL_IS_FLAGGED,
                COL_IS_FILED,
                COL_CONVERSATION_CONTEXT,
                COL_CONTACT_ADDRESS,
                COL_FULL_BODY,
                COL_THREAD_ID,
            ),
            "$COL_ID = ?",
            arrayOf(id),
            null,
            null,
            null,
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                existingHash = cursor.getString(0)
                existingRead = cursor.getInt(1)
                existingOverride = cursor.getInt(2)
                existingUserMarkedUnread = cursor.getInt(3)
                existingUnseen = cursor.getInt(4)
                existingDeleted = cursor.getInt(5)
                existingTimestamp = cursor.getLong(6)
                existingShortcut = cursor.getString(7)
                existingFlagged = cursor.getInt(8)
                existingFiled = cursor.getInt(9)
                existingContext = cursor.getString(10) ?: ""
                existingContactAddr = cursor.getString(11)
                existingFullBody = cursor.getString(12)
                existingThreadId = cursor.getLong(13)
            }
        }

        val contentChanged = existingHash == null || existingHash != snapshot.contentHash
        val isRead = when {
            snapshot.isSelfSent -> if (existingHash != null) existingRead else 1
            contentChanged -> 0
            else -> existingRead
        }
        val userOverride = when {
            snapshot.isSelfSent -> existingOverride
            contentChanged -> 0
            else -> existingOverride
        }
        val userMarkedUnread = when {
            snapshot.isSelfSent -> existingUserMarkedUnread
            contentChanged -> 0
            else -> existingUserMarkedUnread
        }
        val isUnseen = when {
            snapshot.isSelfSent || isRead == 1 -> 0
            contentChanged -> if (markNewAsUnseen) 1 else existingUnseen
            else -> existingUnseen
        }
        val deleted = when {
            snapshot.isSelfSent -> existingDeleted
            contentChanged -> 0
            else -> existingDeleted
        }
        val filed = when {
            !snapshot.isSelfSent && contentChanged -> 0
            else -> existingFiled
        }
        val effectiveTimestamp = if (contentChanged) {
            snapshot.timestampMs
        } else {
            maxOf(existingTimestamp, snapshot.timestampMs)
        }
        val effectiveShortcut = snapshot.conversationShortcutId ?: existingShortcut
        val effectiveContactAddr = snapshot.contactAddress?.trim()?.takeIf { it.isNotEmpty() }
            ?: existingContactAddr?.trim()?.takeIf { it.isNotEmpty() }
        val effectiveFullBody = snapshot.fullBody.takeIf { it.isNotBlank() }
            ?: existingFullBody?.takeIf { !contentChanged && it.isNotBlank() }
            ?: snapshot.body
        val effectiveThreadId = if (existingThreadId > 0L) existingThreadId else -1L

        val cv = ContentValues().apply {
            put(COL_ID, id)
            put(COL_SOURCE, HubSource.NOTIFICATION.name)
            put(COL_CATEGORY, snapshot.category.name)
            put(COL_PACKAGE_NAME, snapshot.packageName)
            put(COL_APP_NAME, snapshot.appName)
            put(COL_USER_ID, snapshot.userId)
            put(COL_TITLE, snapshot.title)
            put(COL_BODY, snapshot.body)
            put(COL_FULL_BODY, effectiveFullBody)
            put(COL_SUB_TEXT, snapshot.subText)
            put(COL_TIMESTAMP_MS, effectiveTimestamp)
            put(COL_IS_READ, isRead)
            put(COL_USER_READ_OVERRIDE, userOverride)
            put(COL_USER_MARKED_UNREAD, userMarkedUnread)
            put(COL_IS_UNSEEN, isUnseen)
            put(COL_IS_PRIORITY, if (snapshot.isPriority) 1 else 0)
            put(COL_PERSISTENCE_TIER, snapshot.persistenceTier.name)
            put(COL_SHORTCUT_ID, effectiveShortcut)
            put(COL_PROVIDER_READ, 0)
            put(COL_IS_INCOMING, if (snapshot.isSelfSent) 0 else 1)
            put(COL_IS_ACTIVE, 1)
            put(COL_DELETED, deleted)
            put(COL_SBN_KEY, snapshot.sbnKey)
            put(COL_CONTACT_ADDRESS, effectiveContactAddr)
            put(COL_THREAD_ID, effectiveThreadId)
            put(COL_CONTENT_HASH, snapshot.contentHash)
            put(COL_IS_FLAGGED, existingFlagged)
            put(COL_IS_FILED, filed)
            put(COL_CONVERSATION_CONTEXT, existingContext)
            put(COL_HAS_HIGH_IMPORTANCE, if (snapshot.hasHighImportanceHeader) 1 else 0)
            put(COL_UPDATED_AT_MS, nowMs)
        }
        db.insertWithOnConflict(TABLE_ITEMS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Persists an outgoing `RemoteInput` inline reply locally into [COL_CONVERSATION_CONTEXT]
     * so IM reply history stays readable inside `HubItemDetailView` even after app notification
     * dismissal or silent consumption.
     */
    fun appendConversationReply(
        id: String,
        sbnKey: String?,
        replyLine: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val cleaned = replyLine.trim()
        if (cleaned.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val targetIds = LinkedHashSet<String>().apply {
                if (id.isNotEmpty()) add(id)
                if (!sbnKey.isNullOrEmpty()) add(notificationId(sbnKey))
            }
            for (targetId in targetIds) {
                var existingContext = ""
                db.query(
                    TABLE_ITEMS,
                    arrayOf(COL_CONVERSATION_CONTEXT),
                    "$COL_ID = ?",
                    arrayOf(targetId),
                    null,
                    null,
                    null,
                ).use { c ->
                    if (c.moveToFirst()) {
                        existingContext = c.getString(0) ?: ""
                    }
                }
                val combinedLines = (existingContext.lines().filter { it.isNotBlank() } + cleaned)
                    .takeLast(MAX_CONVERSATION_CONTEXT_LINES)
                val updatedContext = combinedLines.joinToString("\n")
                    .takeLast(MAX_CONVERSATION_CONTEXT_CHARS)

                val cv = ContentValues().apply {
                    put(COL_CONVERSATION_CONTEXT, updatedContext)
                    put(COL_UPDATED_AT_MS, nowMs)
                }
                db.update(TABLE_ITEMS, cv, "$COL_ID = ?", arrayOf(targetId))
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed appending conversation reply context for $id", e)
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Handles notification removal:
     * - Tier-1 `EPHEMERAL_AUTO_REMOVE` notifications are deleted immediately so dead system prompts
     *   never linger in Hub.
     * - Tier-2/3 persisted notifications are marked `is_active = 0` (and read if clicked/handled).
     */
    fun onNotificationRemoved(
        sbnKey: String,
        alsoMarkRead: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var tier: String? = null
            db.query(
                TABLE_ITEMS,
                arrayOf(COL_PERSISTENCE_TIER),
                "$COL_SBN_KEY = ?",
                arrayOf(sbnKey),
                null,
                null,
                null,
            ).use { c ->
                if (c.moveToFirst()) tier = c.getString(0)
            }

            if (tier == HubPersistenceTier.EPHEMERAL_AUTO_REMOVE.name) {
                db.delete(TABLE_ITEMS, "$COL_SBN_KEY = ?", arrayOf(sbnKey))
            } else {
                val cv = ContentValues().apply {
                    put(COL_IS_ACTIVE, 0)
                    put(COL_UPDATED_AT_MS, nowMs)
                    if (alsoMarkRead) {
                        put(COL_IS_READ, 1)
                        put(COL_IS_UNSEEN, 0)
                        put(COL_USER_MARKED_UNREAD, 0)
                        put(COL_USER_READ_OVERRIDE, 1)
                    }
                }
                db.update(TABLE_ITEMS, cv, "$COL_SBN_KEY = ?", arrayOf(sbnKey))
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update removed notification: $sbnKey", e)
        } finally {
            db.endTransaction()
        }
    }

    fun markAllNotificationsInactive(nowMs: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put(COL_IS_ACTIVE, 0)
            put(COL_UPDATED_AT_MS, nowMs)
        }
        try {
            db.update(
                TABLE_ITEMS,
                cv,
                "$COL_SOURCE = ? AND $COL_IS_ACTIVE = 1",
                arrayOf(HubSource.NOTIFICATION.name),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark all notifications inactive", e)
        }
    }

    fun upsertProviderItems(
        sourceFilter: Set<HubSource>,
        items: List<HubItem>,
        autoTombstoneIds: Set<String> = emptySet(),
        markNewUnreadAsUnseen: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // id -> (isRead, userOverride, deleted, prevProviderRead, userMarkedUnread, isUnseen, isFlagged, isFiled)
            val existingState = HashMap<String, IntArray>()
            val existingContextMap = HashMap<String, String>()
            val existingAddrMap = HashMap<String, String>()
            val existingThreadIdMap = HashMap<String, Long>()
            if (sourceFilter.isNotEmpty()) {
                val placeholders = sourceFilter.joinToString(",") { "?" }
                val args = sourceFilter.map { it.name }.toTypedArray()
                db.query(
                    TABLE_ITEMS,
                    arrayOf(
                        COL_ID,
                        COL_IS_READ,
                        COL_USER_READ_OVERRIDE,
                        COL_DELETED,
                        COL_PROVIDER_READ,
                        COL_USER_MARKED_UNREAD,
                        COL_IS_UNSEEN,
                        COL_IS_FLAGGED,
                        COL_IS_FILED,
                        COL_CONVERSATION_CONTEXT,
                        COL_CONTACT_ADDRESS,
                        COL_THREAD_ID,
                    ),
                    "$COL_SOURCE IN ($placeholders)",
                    args,
                    null,
                    null,
                    null,
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val rowId = cursor.getString(0)
                        existingState[rowId] = intArrayOf(
                            cursor.getInt(1),
                            cursor.getInt(2),
                            cursor.getInt(3),
                            cursor.getInt(4),
                            cursor.getInt(5),
                            cursor.getInt(6),
                            cursor.getInt(7),
                            cursor.getInt(8),
                        )
                        val ctx = cursor.getString(9) ?: ""
                        if (ctx.isNotEmpty()) {
                            existingContextMap[rowId] = ctx
                        }
                        val prevAddr = cursor.getString(10)?.trim().orEmpty()
                        if (prevAddr.isNotEmpty()) {
                            existingAddrMap[rowId] = prevAddr
                        }
                        val prevTid = cursor.getLong(11)
                        if (prevTid > 0L) {
                            existingThreadIdMap[rowId] = prevTid
                        }
                    }
                }
            }

            val seenIds = HashSet<String>(items.size)
            for (item in items) {
                seenIds.add(item.id)
                val prev = existingState[item.id]
                val providerReadNow = if (item.isRead) 1 else 0
                val deleted = if (item.id in autoTombstoneIds) 1 else (prev?.get(2) ?: 0)

                val prevRead = prev?.get(0) ?: providerReadNow
                val prevOverride = prev?.get(1) ?: 0
                val prevProviderRead = prev?.get(3) ?: 0
                val prevUserMarkedUnread = prev?.get(4) ?: 0
                val prevUnseen = prev?.get(5) ?: if (markNewUnreadAsUnseen && providerReadNow == 0) 1 else 0
                val prevFlagged = prev?.get(6) ?: if (item.isFlagged) 1 else 0
                val prevFiled = prev?.get(7) ?: if (item.isFiled) 1 else 0
                val prevContext = existingContextMap[item.id].orEmpty()

                val providerTransitionedToRead = (prev != null && prevProviderRead == 0 && providerReadNow == 1)

                val effectiveRead: Int
                val effectiveOverride: Int
                val effectiveMarkedUnread: Int
                val effectiveUnseen: Int
                when {
                    deleted == 1 -> {
                        effectiveRead = 1
                        effectiveOverride = 1
                        effectiveMarkedUnread = 0
                        effectiveUnseen = 0
                    }
                    providerTransitionedToRead -> {
                        effectiveRead = 1
                        effectiveOverride = 0
                        effectiveMarkedUnread = 0
                        effectiveUnseen = 0
                    }
                    prevOverride == 1 -> {
                        effectiveRead = prevRead
                        effectiveOverride = 1
                        effectiveMarkedUnread = if (prevRead == 0) prevUserMarkedUnread else 0
                        effectiveUnseen = if (prevRead == 0) prevUnseen else 0
                    }
                    providerReadNow == 1 -> {
                        effectiveRead = 1
                        effectiveOverride = 0
                        effectiveMarkedUnread = 0
                        effectiveUnseen = 0
                    }
                    else -> {
                        effectiveRead = prevRead
                        effectiveOverride = 0
                        effectiveMarkedUnread = prevUserMarkedUnread
                        effectiveUnseen = prevUnseen
                    }
                }

                val isPrio = item.source == HubSource.SMS ||
                    item.source == HubSource.MMS ||
                    item.category == HubCategory.MISSED_CALL

                val effectiveAddr = item.contactAddress?.trim()?.takeIf { it.isNotEmpty() }
                    ?: existingAddrMap[item.id]
                val effectiveThreadId = if (item.threadId > 0L) {
                    item.threadId
                } else {
                    existingThreadIdMap[item.id] ?: item.threadId
                }

                val cv = ContentValues().apply {
                    put(COL_ID, item.id)
                    put(COL_SOURCE, item.source.name)
                    put(COL_CATEGORY, item.category.name)
                    put(COL_PACKAGE_NAME, item.packageName)
                    put(COL_APP_NAME, item.appName)
                    put(COL_USER_ID, item.userId)
                    put(COL_TITLE, item.title)
                    put(COL_BODY, item.body)
                    put(COL_FULL_BODY, item.fullBody.ifBlank { item.body })
                    put(COL_SUB_TEXT, item.subText)
                    put(COL_TIMESTAMP_MS, item.timestampMs)
                    put(COL_IS_READ, effectiveRead)
                    put(COL_USER_READ_OVERRIDE, effectiveOverride)
                    put(COL_USER_MARKED_UNREAD, effectiveMarkedUnread)
                    put(COL_IS_UNSEEN, effectiveUnseen)
                    put(COL_IS_PRIORITY, if (isPrio) 1 else 0)
                    put(COL_PERSISTENCE_TIER, HubPersistenceTier.PERSIST_CONVERSATION.name)
                    put(COL_PROVIDER_READ, providerReadNow)
                    put(COL_IS_INCOMING, if (item.isIncoming) 1 else 0)
                    put(COL_IS_ACTIVE, 0)
                    put(COL_DELETED, deleted)
                    put(COL_SBN_KEY, item.sbnKey)
                    put(COL_CONTACT_ADDRESS, effectiveAddr)
                    put(COL_THREAD_ID, effectiveThreadId)
                    put(COL_CALL_TYPE, item.callType)
                    put(COL_CALL_DURATION_SEC, item.callDurationSec)
                    put(COL_CONTENT_HASH, item.contentHash)
                    put(COL_IS_FLAGGED, prevFlagged)
                    put(COL_IS_FILED, prevFiled)
                    put(COL_CONVERSATION_CONTEXT, prevContext)
                    put(COL_HAS_HIGH_IMPORTANCE, if (item.hasHighImportanceHeader) 1 else 0)
                    put(COL_UPDATED_AT_MS, nowMs)
                }
                db.insertWithOnConflict(TABLE_ITEMS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            for ((staleId, state) in existingState) {
                if (staleId !in seenIds && state[2] == 0) {
                    db.delete(TABLE_ITEMS, "$COL_ID = ?", arrayOf(staleId))
                }
            }

            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upsert provider items for $sourceFilter", e)
        } finally {
            db.endTransaction()
        }
    }

    fun getReadMetadata(ids: Collection<String>): List<RowReadMeta> {
        if (ids.isEmpty()) return emptyList()
        val db = readableDatabase
        val result = mutableListOf<RowReadMeta>()
        val placeholders = ids.joinToString(",") { "?" }
        val args = ids.toTypedArray()
        try {
            db.query(
                TABLE_ITEMS,
                arrayOf(
                    COL_ID,
                    COL_IS_READ,
                    COL_USER_READ_OVERRIDE,
                    COL_USER_MARKED_UNREAD,
                    COL_IS_UNSEEN,
                    COL_IS_FLAGGED,
                    COL_IS_FILED,
                ),
                "$COL_ID IN ($placeholders)",
                args,
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(
                        RowReadMeta(
                            id = cursor.getString(0),
                            isRead = cursor.getInt(1) != 0,
                            userReadOverride = cursor.getInt(2) != 0,
                            userMarkedUnread = cursor.getInt(3) != 0,
                            isUnseen = cursor.getInt(4) != 0,
                            isFlagged = cursor.getInt(5) != 0,
                            isFiled = cursor.getInt(6) != 0,
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query read metadata", e)
        }
        return result
    }

    fun setReadState(
        ids: Collection<String>,
        read: Boolean,
        explicitUserMarkUnread: Boolean = !read,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put(COL_IS_READ, if (read) 1 else 0)
                put(COL_USER_READ_OVERRIDE, 1)
                put(COL_USER_MARKED_UNREAD, if (!read && explicitUserMarkUnread) 1 else 0)
                if (read) {
                    put(COL_IS_UNSEEN, 0)
                }
                put(COL_UPDATED_AT_MS, nowMs)
            }
            for (id in ids) {
                db.update(TABLE_ITEMS, cv, "$COL_ID = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update read state", e)
        } finally {
            db.endTransaction()
        }
    }

    fun setFlaggedState(
        ids: Collection<String>,
        flagged: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put(COL_IS_FLAGGED, if (flagged) 1 else 0)
                put(COL_UPDATED_AT_MS, nowMs)
            }
            for (id in ids) {
                db.update(TABLE_ITEMS, cv, "$COL_ID = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update flagged state", e)
        } finally {
            db.endTransaction()
        }
    }

    fun setFiledState(
        ids: Collection<String>,
        filed: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put(COL_IS_FILED, if (filed) 1 else 0)
                put(COL_UPDATED_AT_MS, nowMs)
            }
            for (id in ids) {
                db.update(TABLE_ITEMS, cv, "$COL_ID = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update filed state", e)
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Clears the unseen Red Splat (`*`) flag when the user views Hub or opens the Left Drawer (`☰`).
     */
    fun markAllSeen(nowMs: Long = System.currentTimeMillis()): Boolean {
        val db = writableDatabase
        return try {
            val cv = ContentValues().apply {
                put(COL_IS_UNSEEN, 0)
                put(COL_UPDATED_AT_MS, nowMs)
            }
            db.update(TABLE_ITEMS, cv, "$COL_IS_UNSEEN = 1", null) > 0
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark items seen", e)
            false
        }
    }

    fun getItemsAtOrBefore(cutoffTimestampMs: Long, unreadOnly: Boolean = false): List<HubItem> {
        val db = readableDatabase
        val results = mutableListOf<HubItem>()
        val selection = if (unreadOnly) {
            "$COL_DELETED = 0 AND $COL_IS_READ = 0 AND $COL_TIMESTAMP_MS <= ?"
        } else {
            "$COL_DELETED = 0 AND $COL_TIMESTAMP_MS <= ?"
        }
        try {
            db.query(
                TABLE_ITEMS,
                ALL_COLUMNS,
                selection,
                arrayOf(cutoffTimestampMs.toString()),
                null,
                null,
                "$COL_TIMESTAMP_MS DESC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    results.add(cursor.toHubItem())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed querying items at or before $cutoffTimestampMs", e)
        }
        return results
    }

    /**
     * Authentic BB10 "Mark Prior Read": marks all unread items at or before [cutoffTimestampMs]
     * as read and returns their active status-bar `sbnKey`s.
     */
    fun markPriorRead(
        cutoffTimestampMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Set<String> {
        val db = writableDatabase
        val activeKeys = LinkedHashSet<String>()
        db.beginTransaction()
        try {
            db.query(
                TABLE_ITEMS,
                arrayOf(COL_SBN_KEY),
                "$COL_DELETED = 0 AND $COL_IS_READ = 0 AND $COL_TIMESTAMP_MS <= ? AND $COL_SBN_KEY IS NOT NULL",
                arrayOf(cutoffTimestampMs.toString()),
                null,
                null,
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.let { activeKeys.add(it) }
                }
            }

            val cv = ContentValues().apply {
                put(COL_IS_READ, 1)
                put(COL_IS_UNSEEN, 0)
                put(COL_USER_MARKED_UNREAD, 0)
                put(COL_USER_READ_OVERRIDE, 1)
                put(COL_UPDATED_AT_MS, nowMs)
            }
            db.update(
                TABLE_ITEMS,
                cv,
                "$COL_DELETED = 0 AND $COL_IS_READ = 0 AND $COL_TIMESTAMP_MS <= ?",
                arrayOf(cutoffTimestampMs.toString()),
            )
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark prior items read", e)
        } finally {
            db.endTransaction()
        }
        return activeKeys
    }

    /**
     * Authentic BB10 "Delete Prior": soft-deletes all non-deleted items at or before
     * [cutoffTimestampMs], returning `(undoMetas, activeSbnKeys)` for full Undo support.
     */
    fun softDeletePrior(
        cutoffTimestampMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<List<RowReadMeta>, Set<String>> {
        val db = writableDatabase
        val undoMetas = mutableListOf<RowReadMeta>()
        val activeKeys = LinkedHashSet<String>()
        db.beginTransaction()
        try {
            db.query(
                TABLE_ITEMS,
                arrayOf(
                    COL_ID,
                    COL_IS_READ,
                    COL_USER_READ_OVERRIDE,
                    COL_USER_MARKED_UNREAD,
                    COL_IS_UNSEEN,
                    COL_IS_FLAGGED,
                    COL_IS_FILED,
                    COL_SBN_KEY,
                ),
                "$COL_DELETED = 0 AND $COL_TIMESTAMP_MS <= ?",
                arrayOf(cutoffTimestampMs.toString()),
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    undoMetas.add(
                        RowReadMeta(
                            id = cursor.getString(0),
                            isRead = cursor.getInt(1) != 0,
                            userReadOverride = cursor.getInt(2) != 0,
                            userMarkedUnread = cursor.getInt(3) != 0,
                            isUnseen = cursor.getInt(4) != 0,
                            isFlagged = cursor.getInt(5) != 0,
                            isFiled = cursor.getInt(6) != 0,
                        ),
                    )
                    cursor.getString(7)?.let { activeKeys.add(it) }
                }
            }

            if (undoMetas.isNotEmpty()) {
                val cv = ContentValues().apply {
                    put(COL_DELETED, 1)
                    put(COL_IS_READ, 1)
                    put(COL_IS_UNSEEN, 0)
                    put(COL_USER_MARKED_UNREAD, 0)
                    put(COL_USER_READ_OVERRIDE, 1)
                    put(COL_UPDATED_AT_MS, nowMs)
                }
                db.update(
                    TABLE_ITEMS,
                    cv,
                    "$COL_DELETED = 0 AND $COL_TIMESTAMP_MS <= ?",
                    arrayOf(cutoffTimestampMs.toString()),
                )
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to soft-delete prior items", e)
        } finally {
            db.endTransaction()
        }
        return undoMetas to activeKeys
    }

    fun markAllVisibleRead(nowMs: Long = System.currentTimeMillis()): Set<String> {
        val db = writableDatabase
        val activeKeys = LinkedHashSet<String>()
        db.beginTransaction()
        try {
            db.query(
                TABLE_ITEMS,
                arrayOf(COL_SBN_KEY),
                "$COL_DELETED = 0 AND $COL_IS_READ = 0 AND $COL_SBN_KEY IS NOT NULL",
                null,
                null,
                null,
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.let { activeKeys.add(it) }
                }
            }

            val cv = ContentValues().apply {
                put(COL_IS_READ, 1)
                put(COL_IS_UNSEEN, 0)
                put(COL_USER_MARKED_UNREAD, 0)
                put(COL_USER_READ_OVERRIDE, 1)
                put(COL_UPDATED_AT_MS, nowMs)
            }
            db.update(TABLE_ITEMS, cv, "$COL_DELETED = 0 AND $COL_IS_READ = 0", null)
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark all visible items read", e)
        } finally {
            db.endTransaction()
        }
        return activeKeys
    }

    fun softDelete(ids: Collection<String>, nowMs: Long = System.currentTimeMillis()) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put(COL_DELETED, 1)
                put(COL_IS_READ, 1)
                put(COL_IS_UNSEEN, 0)
                put(COL_USER_MARKED_UNREAD, 0)
                put(COL_USER_READ_OVERRIDE, 1)
                put(COL_UPDATED_AT_MS, nowMs)
            }
            for (id in ids) {
                db.update(TABLE_ITEMS, cv, "$COL_ID = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to soft delete items", e)
        } finally {
            db.endTransaction()
        }
    }

    fun restoreSoftDeleted(
        records: List<RowReadMeta>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (records.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (meta in records) {
                val cv = ContentValues().apply {
                    put(COL_DELETED, 0)
                    put(COL_IS_READ, if (meta.isRead) 1 else 0)
                    put(COL_USER_READ_OVERRIDE, if (meta.userReadOverride) 1 else 0)
                    put(COL_USER_MARKED_UNREAD, if (meta.userMarkedUnread) 1 else 0)
                    put(COL_IS_UNSEEN, if (meta.isUnseen) 1 else 0)
                    put(COL_IS_FLAGGED, if (meta.isFlagged) 1 else 0)
                    put(COL_IS_FILED, if (meta.isFiled) 1 else 0)
                    put(COL_UPDATED_AT_MS, nowMs)
                }
                db.update(TABLE_ITEMS, cv, "$COL_ID = ?", arrayOf(meta.id))
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore items", e)
        } finally {
            db.endTransaction()
        }
    }

    fun loadVisibleItems(maxItems: Int = MAX_LOADED_ITEMS): List<HubItem> {
        val db = readableDatabase
        val results = mutableListOf<HubItem>()
        try {
            db.query(
                TABLE_ITEMS,
                ALL_COLUMNS,
                "$COL_DELETED = 0",
                null,
                null,
                null,
                "$COL_TIMESTAMP_MS DESC",
                maxItems.toString(),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    results.add(cursor.toHubItem())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load Hub items", e)
        }
        return results
    }

    fun loadPriorityRules(): Map<String, Boolean> {
        val db = readableDatabase
        val rules = HashMap<String, Boolean>()
        try {
            db.query(
                TABLE_PRIORITY_RULES,
                arrayOf(COL_RULE_SENDER_KEY, COL_RULE_IS_PRIORITY),
                null,
                null,
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val key = cursor.getString(0) ?: continue
                    rules[key] = cursor.getInt(1) != 0
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed loading priority rules", e)
        }
        return rules
    }

    fun upsertPriorityRule(
        senderKey: String,
        isPriority: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (senderKey.isBlank()) return
        val db = writableDatabase
        try {
            val cv = ContentValues().apply {
                put(COL_RULE_SENDER_KEY, senderKey)
                put(COL_RULE_IS_PRIORITY, if (isPriority) 1 else 0)
                put(COL_RULE_UPDATED_MS, nowMs)
            }
            db.insertWithOnConflict(TABLE_PRIORITY_RULES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (e: Exception) {
            Log.e(TAG, "Failed upserting priority rule for $senderKey", e)
        }
    }

    fun removePriorityRule(senderKey: String) {
        if (senderKey.isBlank()) return
        val db = writableDatabase
        try {
            db.delete(TABLE_PRIORITY_RULES, "$COL_RULE_SENDER_KEY = ?", arrayOf(senderKey))
        } catch (e: Exception) {
            Log.e(TAG, "Failed removing priority rule for $senderKey", e)
        }
    }

    fun prune(cutoffMs: Long, maxRows: Int = MAX_STORED_ITEMS) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // Never auto-prune flagged items or active notifications
            db.delete(
                TABLE_ITEMS,
                "$COL_TIMESTAMP_MS < ? AND $COL_IS_ACTIVE = 0 AND $COL_IS_FLAGGED = 0",
                arrayOf(cutoffMs.toString()),
            )
            db.execSQL(
                """
                DELETE FROM $TABLE_ITEMS
                WHERE $COL_IS_ACTIVE = 0 AND $COL_IS_FLAGGED = 0 AND $COL_DELETED = 0 AND $COL_ID NOT IN (
                    SELECT $COL_ID FROM $TABLE_ITEMS
                    WHERE $COL_DELETED = 0
                    ORDER BY $COL_TIMESTAMP_MS DESC
                    LIMIT ?
                )
                """.trimIndent(),
                arrayOf(maxRows),
            )
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prune Hub history", e)
        } finally {
            db.endTransaction()
        }
    }

    fun findItemById(id: String): HubItem? {
        if (id.isEmpty()) return null
        val db = readableDatabase
        return try {
            db.query(
                TABLE_ITEMS,
                ALL_COLUMNS,
                "$COL_ID = ? AND $COL_DELETED = 0",
                arrayOf(id),
                null,
                null,
                null,
                "1",
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.toHubItem() else null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query Hub item by id $id", e)
            null
        }
    }

    /**
     * Queries distinct `(packageName, userId, appLabel, itemCount)` summaries across visible
     * notification Hub items in `bb10_hub_v1.db` for uninstalled-app legacy content reconciliation.
     */
    fun queryDistinctPackageSummaries(): List<StoredPackageSummary> {
        val db = readableDatabase
        data class MutablePkgAgg(
            val packageName: String,
            val userId: Int,
            var appLabel: String,
            var totalCount: Int,
        )
        val merged = LinkedHashMap<String, MutablePkgAgg>()
        try {
            db.rawQuery(
                """
                SELECT $COL_PACKAGE_NAME, $COL_USER_ID, $COL_APP_NAME, COUNT(*) AS cnt, MAX($COL_TIMESTAMP_MS) AS max_ts
                FROM $TABLE_ITEMS
                WHERE $COL_DELETED = 0 AND $COL_SOURCE = ?
                GROUP BY $COL_PACKAGE_NAME, $COL_USER_ID, $COL_APP_NAME
                ORDER BY max_ts DESC
                """.trimIndent(),
                arrayOf(HubSource.NOTIFICATION.name),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val pkg = cursor.getString(0)?.trim().orEmpty()
                    if (pkg.isEmpty()) continue
                    val uid = cursor.getInt(1)
                    val label = cursor.getString(2)?.trim().orEmpty()
                    val cnt = cursor.getInt(3)
                    if (cnt <= 0) continue

                    val key = "$pkg#$uid"
                    val existing = merged[key]
                    if (existing == null) {
                        merged[key] = MutablePkgAgg(
                            packageName = pkg,
                            userId = uid,
                            appLabel = label.ifEmpty { pkg },
                            totalCount = cnt,
                        )
                    } else {
                        existing.totalCount += cnt
                        if ((existing.appLabel.isBlank() || existing.appLabel == pkg) &&
                            label.isNotBlank() && label != pkg
                        ) {
                            existing.appLabel = label
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed querying distinct package summaries", e)
        }
        return merged.values.map {
            StoredPackageSummary(
                packageName = it.packageName,
                userId = it.userId,
                appLabel = it.appLabel.ifBlank { it.packageName },
                itemCount = it.totalCount,
            )
        }
    }

    /**
     * Hard-deletes all notification rows for `(packageName, userId)` from `bb10_hub_v1.db` (never
     * touching native `Telephony.Sms`/`Mms`/`CallLog` provider rows) and returns any associated
     * status-bar `sbnKey`s.
     */
    fun deleteItemsByPackage(packageName: String, userId: Int): Set<String> {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return emptySet()
        val db = writableDatabase
        val removedSbnKeys = LinkedHashSet<String>()
        val notifSource = HubSource.NOTIFICATION.name
        db.beginTransaction()
        try {
            db.query(
                TABLE_ITEMS,
                arrayOf(COL_SBN_KEY),
                "$COL_PACKAGE_NAME = ? AND $COL_USER_ID = ? AND $COL_SOURCE = ? AND $COL_SBN_KEY IS NOT NULL",
                arrayOf(cleanPkg, userId.toString(), notifSource),
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.takeIf { it.isNotEmpty() }?.let { removedSbnKeys.add(it) }
                }
            }
            db.delete(
                TABLE_ITEMS,
                "$COL_PACKAGE_NAME = ? AND $COL_USER_ID = ? AND $COL_SOURCE = ?",
                arrayOf(cleanPkg, userId.toString(), notifSource),
            )
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.e(TAG, "Failed deleting Hub items for package $cleanPkg#$userId", e)
        } finally {
            db.endTransaction()
        }
        return removedSbnKeys
    }

    fun clearAllHistory() {
        val db = writableDatabase
        try {
            db.delete(TABLE_ITEMS, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear Hub history", e)
        }
    }

    private fun Cursor.toHubItem(): HubItem {
        val source = runCatching { HubSource.valueOf(getString(1)) }.getOrDefault(HubSource.NOTIFICATION)
        val category = runCatching { HubCategory.valueOf(getString(2)) }.getOrDefault(HubCategory.SYSTEM)
        val body = getString(7) ?: ""
        val rawFullBody = getString(8)?.takeIf { it.isNotBlank() } ?: body
        val tier = runCatching { HubPersistenceTier.valueOf(getString(15)) }
            .getOrDefault(HubPersistenceTier.PERSIST_CONTENT)
        val convContext = getString(27) ?: ""
        val mergedFullBody = if (convContext.isNotBlank() && !rawFullBody.contains(convContext)) {
            "$rawFullBody\n\n$convContext"
        } else {
            rawFullBody
        }

        return HubItem(
            id = getString(0),
            source = source,
            category = category,
            packageName = getString(3),
            appName = getString(4),
            userId = getInt(5),
            title = getString(6),
            body = body,
            fullBody = mergedFullBody,
            subText = getString(9) ?: "",
            timestampMs = getLong(10),
            isRead = getInt(11) != 0,
            isUnseen = getInt(12) != 0,
            userMarkedUnread = getInt(13) != 0,
            isPriority = getInt(14) != 0,
            persistenceTier = tier,
            conversationShortcutId = getString(16)?.takeIf { it.isNotBlank() },
            isActiveNotification = getInt(17) != 0,
            isIncoming = getInt(18) != 0,
            sbnKey = getString(19),
            contactAddress = getString(20)?.trim()?.takeIf { it.isNotEmpty() },
            threadId = getLong(21),
            callType = getInt(22),
            callDurationSec = getLong(23),
            contentHash = getString(24) ?: "",
            isFlagged = getInt(25) != 0,
            isFiled = getInt(26) != 0,
            conversationContext = convContext,
            hasHighImportanceHeader = getInt(28) != 0,
        )
    }

    companion object {
        private const val TAG = "HubDatabaseHelper"
        private const val DB_NAME = "bb10_hub_v1.db"
        private const val DB_VERSION = 4
        private const val TABLE_ITEMS = "hub_items"
        private const val TABLE_PRIORITY_RULES = "hub_priority_rules"

        private const val COL_ID = "id"
        private const val COL_SOURCE = "source"
        private const val COL_CATEGORY = "category"
        private const val COL_PACKAGE_NAME = "package_name"
        private const val COL_APP_NAME = "app_name"
        private const val COL_USER_ID = "user_id"
        private const val COL_TITLE = "title"
        private const val COL_BODY = "body"
        private const val COL_FULL_BODY = "full_body"
        private const val COL_SUB_TEXT = "sub_text"
        private const val COL_TIMESTAMP_MS = "timestamp_ms"
        private const val COL_IS_READ = "is_read"
        private const val COL_USER_READ_OVERRIDE = "user_read_override"
        private const val COL_USER_MARKED_UNREAD = "user_marked_unread"
        private const val COL_IS_UNSEEN = "is_unseen"
        private const val COL_IS_PRIORITY = "is_priority"
        private const val COL_PERSISTENCE_TIER = "persistence_tier"
        private const val COL_SHORTCUT_ID = "shortcut_id"
        private const val COL_PROVIDER_READ = "provider_read"
        private const val COL_IS_INCOMING = "is_incoming"
        private const val COL_IS_ACTIVE = "is_active"
        private const val COL_DELETED = "deleted"
        private const val COL_SBN_KEY = "sbn_key"
        private const val COL_CONTACT_ADDRESS = "contact_address"
        private const val COL_THREAD_ID = "thread_id"
        private const val COL_CALL_TYPE = "call_type"
        private const val COL_CALL_DURATION_SEC = "call_duration_sec"
        private const val COL_CONTENT_HASH = "content_hash"
        private const val COL_IS_FLAGGED = "is_flagged"
        private const val COL_IS_FILED = "is_filed"
        private const val COL_CONVERSATION_CONTEXT = "conversation_context"
        private const val COL_HAS_HIGH_IMPORTANCE = "has_high_importance"
        private const val COL_UPDATED_AT_MS = "updated_at_ms"

        private const val COL_RULE_SENDER_KEY = "sender_key"
        private const val COL_RULE_IS_PRIORITY = "is_priority"
        private const val COL_RULE_UPDATED_MS = "updated_ms"

        private const val MAX_STORED_ITEMS = 600
        private const val MAX_LOADED_ITEMS = 400
        private const val MAX_CONVERSATION_CONTEXT_LINES = 16
        private const val MAX_CONVERSATION_CONTEXT_CHARS = 4000

        private val ALL_COLUMNS = arrayOf(
            COL_ID,                     // 0
            COL_SOURCE,                 // 1
            COL_CATEGORY,               // 2
            COL_PACKAGE_NAME,           // 3
            COL_APP_NAME,               // 4
            COL_USER_ID,                // 5
            COL_TITLE,                  // 6
            COL_BODY,                   // 7
            COL_FULL_BODY,              // 8
            COL_SUB_TEXT,               // 9
            COL_TIMESTAMP_MS,           // 10
            COL_IS_READ,                // 11
            COL_IS_UNSEEN,              // 12
            COL_USER_MARKED_UNREAD,     // 13
            COL_IS_PRIORITY,            // 14
            COL_PERSISTENCE_TIER,       // 15
            COL_SHORTCUT_ID,            // 16
            COL_IS_ACTIVE,              // 17
            COL_IS_INCOMING,            // 18
            COL_SBN_KEY,                // 19
            COL_CONTACT_ADDRESS,        // 20
            COL_THREAD_ID,              // 21
            COL_CALL_TYPE,              // 22
            COL_CALL_DURATION_SEC,      // 23
            COL_CONTENT_HASH,           // 24
            COL_IS_FLAGGED,             // 25
            COL_IS_FILED,               // 26
            COL_CONVERSATION_CONTEXT,   // 27
            COL_HAS_HIGH_IMPORTANCE,    // 28
        )

        fun notificationId(sbnKey: String): String = "notif:$sbnKey"
        fun smsId(smsRowId: Long): String = "sms:$smsRowId"
        fun mmsId(mmsRowId: Long): String = "mms:$mmsRowId"
        fun callId(callRowId: Long): String = "call:$callRowId"
        fun voicemailId(voicemailRowId: Long): String = "voicemail:$voicemailRowId"

        fun parseSmsRowId(id: String): Long? =
            if (id.startsWith("sms:")) id.substring(4).toLongOrNull() else null

        fun parseMmsRowId(id: String): Long? =
            if (id.startsWith("mms:")) id.substring(4).toLongOrNull() else null

        fun parseCallRowId(id: String): Long? =
            if (id.startsWith("call:")) id.substring(5).toLongOrNull() else null

        fun parseVoicemailRowId(id: String): Long? =
            if (id.startsWith("voicemail:")) id.substring(10).toLongOrNull() else null
    }
}
