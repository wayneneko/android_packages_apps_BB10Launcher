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
 * WAL-backed SQLite persistence store for BlackBerry Hub history (notifications, SMS/MMS, calls).
 *
 * Uses soft-delete tombstones (`deleted = 1`), `provider_read` change tracking, and content hashing so:
 * - Swiping away a notification in the Android shade does NOT erase its Hub record.
 * - Re-syncing active notifications, SMS, or CallLog NEVER resurrects items deleted in Hub.
 * - Re-connecting the NotificationListener NEVER resets read state on unchanged notifications.
 * - Self-sent direct replies never resurface as unread.
 * - Reading an SMS/missed call in the external system app (`provider_read` 0 -> 1) always syncs
 *   Hub to read even if the user had previously toggled unread or undone a delete.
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
                $COL_SUB_TEXT TEXT NOT NULL DEFAULT '',
                $COL_TIMESTAMP_MS INTEGER NOT NULL,
                $COL_IS_READ INTEGER NOT NULL DEFAULT 0,
                $COL_USER_READ_OVERRIDE INTEGER NOT NULL DEFAULT 0,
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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE $TABLE_ITEMS ADD COLUMN $COL_PROVIDER_READ INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_ITEMS ADD COLUMN $COL_IS_INCOMING INTEGER NOT NULL DEFAULT 1")
        }
    }

    fun upsertNotification(snapshot: NotificationRecordSnapshot, nowMs: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            upsertNotificationLocked(db, snapshot, nowMs)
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
                arrayOf(COL_ID, COL_SBN_KEY),
                "$COL_SOURCE = ? AND $COL_IS_ACTIVE = 1",
                arrayOf(HubSource.NOTIFICATION.name),
                null,
                null,
                null,
            ).use { cursor ->
                val toDeactivate = mutableListOf<String>()
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val key = cursor.getString(1)
                    if (key == null || key !in activeKeys) {
                        toDeactivate.add(id)
                    }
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
                upsertNotificationLocked(db, snap, nowMs)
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
        nowMs: Long,
    ) {
        val id = notificationId(snapshot.sbnKey)
        var existingHash: String? = null
        var existingRead = 0
        var existingOverride = 0
        var existingDeleted = 0
        var existingTimestamp = 0L

        db.query(
            TABLE_ITEMS,
            arrayOf(COL_CONTENT_HASH, COL_IS_READ, COL_USER_READ_OVERRIDE, COL_DELETED, COL_TIMESTAMP_MS),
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
                existingDeleted = cursor.getInt(3)
                existingTimestamp = cursor.getLong(4)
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
        val deleted = when {
            snapshot.isSelfSent -> existingDeleted
            contentChanged -> 0
            else -> existingDeleted
        }
        val effectiveTimestamp = if (contentChanged) {
            snapshot.timestampMs
        } else {
            maxOf(existingTimestamp, snapshot.timestampMs)
        }

        val cv = ContentValues().apply {
            put(COL_ID, id)
            put(COL_SOURCE, HubSource.NOTIFICATION.name)
            put(COL_CATEGORY, snapshot.category.name)
            put(COL_PACKAGE_NAME, snapshot.packageName)
            put(COL_APP_NAME, snapshot.appName)
            put(COL_USER_ID, snapshot.userId)
            put(COL_TITLE, snapshot.title)
            put(COL_BODY, snapshot.body)
            put(COL_SUB_TEXT, snapshot.subText)
            put(COL_TIMESTAMP_MS, effectiveTimestamp)
            put(COL_IS_READ, isRead)
            put(COL_USER_READ_OVERRIDE, userOverride)
            put(COL_PROVIDER_READ, 0)
            put(COL_IS_INCOMING, if (snapshot.isSelfSent) 0 else 1)
            put(COL_IS_ACTIVE, 1)
            put(COL_DELETED, deleted)
            put(COL_SBN_KEY, snapshot.sbnKey)
            put(COL_CONTENT_HASH, snapshot.contentHash)
            put(COL_UPDATED_AT_MS, nowMs)
        }
        db.insertWithOnConflict(TABLE_ITEMS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun markNotificationInactive(
        sbnKey: String,
        alsoMarkRead: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put(COL_IS_ACTIVE, 0)
            put(COL_UPDATED_AT_MS, nowMs)
            if (alsoMarkRead) {
                put(COL_IS_READ, 1)
                put(COL_USER_READ_OVERRIDE, 1)
            }
        }
        try {
            db.update(TABLE_ITEMS, cv, "$COL_SBN_KEY = ?", arrayOf(sbnKey))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark notification inactive: $sbnKey", e)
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

    /**
     * Merges freshly queried SMS/MMS or CallLog items into SQLite while preserving soft-delete
     * tombstones and respecting BOTH Hub-local read toggles AND external provider 0 -> 1 reads.
     */
    fun upsertProviderItems(
        sourceFilter: Set<HubSource>,
        items: List<HubItem>,
        autoTombstoneIds: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // id -> (isRead, userOverride, deleted, prevProviderRead)
            val existingState = HashMap<String, IntArray>()
            if (sourceFilter.isNotEmpty()) {
                val placeholders = sourceFilter.joinToString(",") { "?" }
                val args = sourceFilter.map { it.name }.toTypedArray()
                db.query(
                    TABLE_ITEMS,
                    arrayOf(COL_ID, COL_IS_READ, COL_USER_READ_OVERRIDE, COL_DELETED, COL_PROVIDER_READ),
                    "$COL_SOURCE IN ($placeholders)",
                    args,
                    null,
                    null,
                    null,
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        existingState[cursor.getString(0)] = intArrayOf(
                            cursor.getInt(1),
                            cursor.getInt(2),
                            cursor.getInt(3),
                            cursor.getInt(4),
                        )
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

                val providerTransitionedToRead = (prev != null && prevProviderRead == 0 && providerReadNow == 1)

                val effectiveRead: Int
                val effectiveOverride: Int
                when {
                    deleted == 1 -> {
                        effectiveRead = 1
                        effectiveOverride = 1
                    }
                    providerTransitionedToRead -> {
                        // External Messages/Dialer app marked this item read -> sync Hub cleanly
                        effectiveRead = 1
                        effectiveOverride = 0
                    }
                    prevOverride == 1 -> {
                        effectiveRead = prevRead
                        effectiveOverride = 1
                    }
                    providerReadNow == 1 -> {
                        effectiveRead = 1
                        effectiveOverride = 0
                    }
                    else -> {
                        effectiveRead = prevRead
                        effectiveOverride = 0
                    }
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
                    put(COL_SUB_TEXT, item.subText)
                    put(COL_TIMESTAMP_MS, item.timestampMs)
                    put(COL_IS_READ, effectiveRead)
                    put(COL_USER_READ_OVERRIDE, effectiveOverride)
                    put(COL_PROVIDER_READ, providerReadNow)
                    put(COL_IS_INCOMING, if (item.isIncoming) 1 else 0)
                    put(COL_IS_ACTIVE, 0)
                    put(COL_DELETED, deleted)
                    put(COL_SBN_KEY, item.sbnKey)
                    put(COL_CONTACT_ADDRESS, item.contactAddress)
                    put(COL_THREAD_ID, item.threadId)
                    put(COL_CALL_TYPE, item.callType)
                    put(COL_CALL_DURATION_SEC, item.callDurationSec)
                    put(COL_CONTENT_HASH, item.contentHash)
                    put(COL_UPDATED_AT_MS, nowMs)
                }
                db.insertWithOnConflict(TABLE_ITEMS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            // Remove non-tombstoned rows deleted externally in system provider; preserve tombstones
            // until retention prune() expires them so expanding retention never resurrects deleted items.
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
                arrayOf(COL_ID, COL_IS_READ, COL_USER_READ_OVERRIDE),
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
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query read metadata", e)
        }
        return result
    }

    fun setReadState(ids: Collection<String>, read: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put(COL_IS_READ, if (read) 1 else 0)
                put(COL_USER_READ_OVERRIDE, 1)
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

    /**
     * Marks EVERY visible unread row in SQLite as read (including rows beyond UI display cap).
     */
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

    fun prune(cutoffMs: Long, maxRows: Int = MAX_STORED_ITEMS) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                TABLE_ITEMS,
                "$COL_TIMESTAMP_MS < ? AND $COL_IS_ACTIVE = 0",
                arrayOf(cutoffMs.toString()),
            )
            db.execSQL(
                """
                DELETE FROM $TABLE_ITEMS
                WHERE $COL_IS_ACTIVE = 0 AND $COL_DELETED = 0 AND $COL_ID NOT IN (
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
        return HubItem(
            id = getString(0),
            source = source,
            category = category,
            packageName = getString(3),
            appName = getString(4),
            userId = getInt(5),
            title = getString(6),
            body = getString(7),
            subText = getString(8) ?: "",
            timestampMs = getLong(9),
            isRead = getInt(10) != 0,
            isActiveNotification = getInt(11) != 0,
            isIncoming = getInt(12) != 0,
            sbnKey = getString(13),
            contactAddress = getString(14),
            threadId = getLong(15),
            callType = getInt(16),
            callDurationSec = getLong(17),
            contentHash = getString(18) ?: "",
        )
    }

    companion object {
        private const val TAG = "HubDatabaseHelper"
        private const val DB_NAME = "bb10_hub_v1.db"
        private const val DB_VERSION = 2
        private const val TABLE_ITEMS = "hub_items"

        private const val COL_ID = "id"
        private const val COL_SOURCE = "source"
        private const val COL_CATEGORY = "category"
        private const val COL_PACKAGE_NAME = "package_name"
        private const val COL_APP_NAME = "app_name"
        private const val COL_USER_ID = "user_id"
        private const val COL_TITLE = "title"
        private const val COL_BODY = "body"
        private const val COL_SUB_TEXT = "sub_text"
        private const val COL_TIMESTAMP_MS = "timestamp_ms"
        private const val COL_IS_READ = "is_read"
        private const val COL_USER_READ_OVERRIDE = "user_read_override"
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
        private const val COL_UPDATED_AT_MS = "updated_at_ms"

        private const val MAX_STORED_ITEMS = 600
        private const val MAX_LOADED_ITEMS = 400

        private val ALL_COLUMNS = arrayOf(
            COL_ID,
            COL_SOURCE,
            COL_CATEGORY,
            COL_PACKAGE_NAME,
            COL_APP_NAME,
            COL_USER_ID,
            COL_TITLE,
            COL_BODY,
            COL_SUB_TEXT,
            COL_TIMESTAMP_MS,
            COL_IS_READ,
            COL_IS_ACTIVE,
            COL_IS_INCOMING,
            COL_SBN_KEY,
            COL_CONTACT_ADDRESS,
            COL_THREAD_ID,
            COL_CALL_TYPE,
            COL_CALL_DURATION_SEC,
            COL_CONTENT_HASH,
        )

        fun notificationId(sbnKey: String): String = "notif:$sbnKey"
        fun smsId(smsRowId: Long): String = "sms:$smsRowId"
        fun mmsId(mmsRowId: Long): String = "mms:$mmsRowId"
        fun callId(callRowId: Long): String = "call:$callRowId"
    }
}
