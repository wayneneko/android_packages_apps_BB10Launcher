/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import android.util.LruCache
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import java.nio.charset.Charset
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Permission-safe reader for Android system communication & schedule providers:
 * - Telephony SMS & MMS (with MMS subject charset decoding and direction tracking)
 * - CallLog (AOSP-consistent missed-call unread predicate)
 * - CalendarContract.Instances (timezone-correct UTC all-day handling)
 * - ContactsContract.PhoneLookup (cached display-name resolution with live invalidation)
 */
class HubProviderSync(private val context: Context) {

    private val contactNameCache = object : LruCache<String, String>(256) {}
    private val appLabelCache = object : LruCache<String, String>(32) {}

    fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    fun getDefaultSmsPackage(): String {
        return try {
            Telephony.Sms.getDefaultSmsPackage(context) ?: FALLBACK_SMS_PACKAGE
        } catch (_: Exception) {
            FALLBACK_SMS_PACKAGE
        }
    }

    fun getDefaultDialerPackage(): String {
        return try {
            val tm = context.getSystemService(TelecomManager::class.java)
            tm?.defaultDialerPackage ?: FALLBACK_DIALER_PACKAGE
        } catch (_: Exception) {
            FALLBACK_DIALER_PACKAGE
        }
    }

    fun querySmsAndMms(cutoffMs: Long): List<HubItem>? {
        if (!hasPermission(Manifest.permission.READ_SMS)) return null

        val smsPkg = getDefaultSmsPackage()
        val smsAppName = resolveAppLabel(smsPkg, context.getString(R.string.hub_filter_sms))
        val userId = Process.myUserHandle().identifier
        val results = mutableListOf<HubItem>()

        // 1. SMS messages
        try {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.READ,
                Telephony.Sms.TYPE,
            )
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.TYPE} IN (?, ?)",
                arrayOf(
                    cutoffMs.toString(),
                    Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                    Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                ),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < MAX_SMS_ROWS) {
                    val rowId = cursor.getLong(0)
                    val threadId = cursor.getLong(1)
                    val address = cursor.getString(2).orEmpty().trim()
                    val body = cursor.getString(3).orEmpty().trim()
                    val dateMs = cursor.getLong(4)
                    val isReadFlag = cursor.getInt(5) != 0
                    val msgType = cursor.getInt(6)

                    val isIncoming = msgType == Telephony.Sms.MESSAGE_TYPE_INBOX
                    val displayName = resolveContactName(address).ifEmpty {
                        address.ifEmpty { context.getString(R.string.hub_unknown_sender) }
                    }
                    val formattedBody = if (!isIncoming && body.isNotEmpty()) {
                        context.getString(R.string.hub_sent_prefix, body)
                    } else {
                        body.ifEmpty { context.getString(R.string.hub_empty_message) }
                    }

                    results.add(
                        HubItem(
                            id = HubDatabaseHelper.smsId(rowId),
                            source = HubSource.SMS,
                            category = HubCategory.SMS,
                            packageName = smsPkg,
                            appName = smsAppName,
                            userId = userId,
                            title = displayName,
                            body = formattedBody,
                            subText = if (displayName != address) address else "",
                            timestampMs = dateMs,
                            isRead = !isIncoming || isReadFlag,
                            isActiveNotification = false,
                            isIncoming = isIncoming,
                            contactAddress = address.ifEmpty { null },
                            threadId = threadId,
                            contentHash = "sms:$rowId:$dateMs:${body.hashCode()}",
                        ),
                    )
                    count++
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "READ_SMS denied during query", e)
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query SMS provider", e)
        }

        // 2. MMS messages (Telephony.Mms.DATE is stored in epoch seconds)
        try {
            val cutoffSec = cutoffMs / 1000L
            val projection = arrayOf(
                Telephony.Mms._ID,
                Telephony.Mms.THREAD_ID,
                Telephony.Mms.SUBJECT,
                Telephony.Mms.SUBJECT_CHARSET,
                Telephony.Mms.DATE,
                Telephony.Mms.READ,
                Telephony.Mms.MESSAGE_BOX,
            )
            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI,
                projection,
                "${Telephony.Mms.DATE} >= ? AND ${Telephony.Mms.MESSAGE_BOX} IN (?, ?)",
                arrayOf(
                    cutoffSec.toString(),
                    Telephony.Mms.MESSAGE_BOX_INBOX.toString(),
                    Telephony.Mms.MESSAGE_BOX_SENT.toString(),
                ),
                "${Telephony.Mms.DATE} DESC",
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < MAX_MMS_ROWS) {
                    val rowId = cursor.getLong(0)
                    val threadId = cursor.getLong(1)
                    val rawSubject = cursor.getString(2).orEmpty().trim()
                    val subjectCharset = cursor.getInt(3)
                    val dateMs = cursor.getLong(4) * 1000L
                    val isReadFlag = cursor.getInt(5) != 0
                    val msgBox = cursor.getInt(6)

                    val isIncoming = msgBox == Telephony.Mms.MESSAGE_BOX_INBOX
                    val address = queryMmsAddress(rowId, isIncoming)
                    val displayName = resolveContactName(address).ifEmpty {
                        address.ifEmpty { context.getString(R.string.hub_unknown_sender) }
                    }
                    val decodedSubject = decodeMmsSubject(rawSubject, subjectCharset)
                    val mmsText = queryMmsTextSnippet(rowId).ifEmpty { decodedSubject }
                        .ifEmpty { context.getString(R.string.hub_mms_attachment) }
                    val formattedBody = if (!isIncoming) {
                        context.getString(R.string.hub_sent_prefix, mmsText)
                    } else {
                        mmsText
                    }

                    results.add(
                        HubItem(
                            id = HubDatabaseHelper.mmsId(rowId),
                            source = HubSource.MMS,
                            category = HubCategory.SMS,
                            packageName = smsPkg,
                            appName = smsAppName,
                            userId = userId,
                            title = displayName,
                            body = formattedBody,
                            subText = if (displayName != address) address else "",
                            timestampMs = dateMs,
                            isRead = !isIncoming || isReadFlag,
                            isActiveNotification = false,
                            isIncoming = isIncoming,
                            contactAddress = address.ifEmpty { null },
                            threadId = threadId,
                            contentHash = "mms:$rowId:$dateMs:${formattedBody.hashCode()}",
                        ),
                    )
                    count++
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "READ_SMS denied during MMS query", e)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query MMS provider", e)
        }

        return results
    }

    fun queryCallLog(cutoffMs: Long): List<HubItem>? {
        if (!hasPermission(Manifest.permission.READ_CALL_LOG)) return null

        val dialerPkg = getDefaultDialerPackage()
        val dialerName = resolveAppLabel(dialerPkg, context.getString(R.string.cd_phone_shortcut))
        val userId = Process.myUserHandle().identifier
        val results = mutableListOf<HubItem>()

        try {
            val projection = arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION,
                CallLog.Calls.TYPE,
                CallLog.Calls.IS_READ,
                CallLog.Calls.NEW,
            )
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                "${CallLog.Calls.DATE} >= ?",
                arrayOf(cutoffMs.toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < MAX_CALL_ROWS) {
                    val rowId = cursor.getLong(0)
                    val number = cursor.getString(1).orEmpty().trim()
                    val cachedName = cursor.getString(2).orEmpty().trim()
                    val dateMs = cursor.getLong(3)
                    val durationSec = cursor.getLong(4).coerceAtLeast(0L)
                    val callType = cursor.getInt(5)
                    val isReadCol = cursor.getInt(6)
                    val isNewCol = cursor.getInt(7)

                    val isMissed = callType == CallLog.Calls.MISSED_TYPE ||
                        callType == CallLog.Calls.REJECTED_TYPE
                    val title = cachedName.ifEmpty { resolveContactName(number) }
                        .ifEmpty { number.ifEmpty { context.getString(R.string.hub_unknown_caller) } }

                    val body = formatCallSummary(callType, durationSec)
                    // Match AOSP Telecom missed-call unread predicate: NEW=1 AND IS_READ=0
                    val unreadMissed = callType == CallLog.Calls.MISSED_TYPE &&
                        isNewCol == 1 && isReadCol == 0

                    results.add(
                        HubItem(
                            id = HubDatabaseHelper.callId(rowId),
                            source = HubSource.CALL,
                            category = if (isMissed) HubCategory.MISSED_CALL else HubCategory.CALL,
                            packageName = dialerPkg,
                            appName = dialerName,
                            userId = userId,
                            title = title,
                            body = body,
                            subText = if (title != number) number else "",
                            timestampMs = dateMs,
                            isRead = !unreadMissed,
                            isActiveNotification = false,
                            isIncoming = callType != CallLog.Calls.OUTGOING_TYPE,
                            contactAddress = number.ifEmpty { null },
                            callType = callType,
                            callDurationSec = durationSec,
                            contentHash = "call:$rowId:$callType:$dateMs",
                        ),
                    )
                    count++
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "READ_CALL_LOG denied during query", e)
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query CallLog", e)
        }

        return results
    }

    fun queryUpcomingCalendarEvents(nowMs: Long = System.currentTimeMillis()): List<HubCalendarEvent> {
        if (!hasPermission(Manifest.permission.READ_CALENDAR)) return emptyList()

        // Query window starts 24h early so UTC-midnight all-day events in negative offsets are included
        val startMs = nowMs - TimeUnit.HOURS.toMillis(24)
        val endMs = nowMs + TimeUnit.DAYS.toMillis(7)
        val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(builder, startMs)
        ContentUris.appendId(builder, endMs)

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.DISPLAY_COLOR,
            CalendarContract.Instances.SELF_ATTENDEE_STATUS,
        )

        val defaultColor = ContextCompat.getColor(context, R.color.bb10_hub_cat_calendar)
        val localTodayUtcMidnight = localTodayStartAsUtcMillis(nowMs)
        val events = mutableListOf<HubCalendarEvent>()

        try {
            context.contentResolver.query(
                builder.build(),
                projection,
                "${CalendarContract.Instances.VISIBLE} = 1",
                null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < MAX_CALENDAR_EVENTS) {
                    val attendeeStatus = cursor.getInt(7)
                    if (attendeeStatus == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) {
                        continue
                    }
                    val eventId = cursor.getLong(0)
                    val title = cursor.getString(1).orEmpty().trim()
                        .ifEmpty { context.getString(R.string.hub_calendar_untitled) }
                    val location = cursor.getString(2).orEmpty().trim()
                    val begin = cursor.getLong(3)
                    val end = cursor.getLong(4)
                    val allDay = cursor.getInt(5) != 0
                    val color = cursor.getInt(6).takeIf { it != 0 } ?: defaultColor

                    if (allDay) {
                        // All-day events are stored as UTC midnight; drop those that ended on or before today 00:00 UTC
                        if (end > 0L && end <= localTodayUtcMidnight) continue
                    } else {
                        if (end > 0L && end < nowMs) continue
                    }

                    events.add(
                        HubCalendarEvent(
                            eventId = eventId,
                            title = title,
                            location = location,
                            beginMs = begin,
                            endMs = end,
                            allDay = allDay,
                            calendarColor = color or 0xFF000000.toInt(),
                        ),
                    )
                    count++
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "READ_CALENDAR denied during query", e)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query CalendarContract.Instances", e)
        }

        return events
    }

    private fun localTodayStartAsUtcMillis(nowMs: Long): Long {
        val local = Calendar.getInstance().apply { timeInMillis = nowMs }
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
        }
        return utc.timeInMillis
    }

    private fun decodeMmsSubject(rawSubject: String, charsetMibEnum: Int): String {
        if (rawSubject.isEmpty() || charsetMibEnum == 0 || charsetMibEnum == MIB_US_ASCII) {
            return rawSubject
        }
        val charset = when (charsetMibEnum) {
            MIB_UTF_8 -> Charsets.UTF_8
            MIB_UTF_16 -> Charsets.UTF_16
            MIB_GBK, MIB_GB2312 -> runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)
            MIB_BIG5 -> runCatching { Charset.forName("Big5") }.getOrDefault(Charsets.UTF_8)
            else -> Charsets.UTF_8
        }
        return try {
            String(rawSubject.toByteArray(Charsets.ISO_8859_1), charset).trim()
        } catch (_: Exception) {
            rawSubject
        }
    }

    private fun queryMmsAddress(mmsId: Long, isIncoming: Boolean): String {
        val uri = Uri.parse("content://mms/$mmsId/addr")
        val targetType = if (isIncoming) 137 else 151
        return try {
            context.contentResolver.query(
                uri,
                arrayOf("address", "type"),
                "type = ?",
                arrayOf(targetType.toString()),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val addr = c.getString(0).orEmpty().trim()
                    if (addr.isNotEmpty() && !addr.equals("insert-address-token", ignoreCase = true)) {
                        return addr
                    }
                }
                ""
            } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun queryMmsTextSnippet(mmsId: Long): String {
        val uri = Uri.parse("content://mms/part")
        return try {
            context.contentResolver.query(
                uri,
                arrayOf("ct", "text"),
                "mid = ? AND ct = 'text/plain'",
                arrayOf(mmsId.toString()),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val text = c.getString(1).orEmpty().trim()
                    if (text.isNotEmpty()) return text
                }
                ""
            } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun resolveContactName(phoneNumber: String): String {
        if (phoneNumber.isBlank() || !hasPermission(Manifest.permission.READ_CONTACTS)) return ""
        val key = HubDeduplicator.normalizePhoneDigits(phoneNumber).ifEmpty { phoneNumber }
        contactNameCache.get(key)?.let { cached ->
            return if (cached == CACHE_MISS_SENTINEL) "" else cached
        }

        val resolved = try {
            val lookupUri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber),
            )
            context.contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty().trim() else ""
            } ?: ""
        } catch (_: Exception) {
            ""
        }

        contactNameCache.put(key, resolved.ifEmpty { CACHE_MISS_SENTINEL })
        return resolved
    }

    private fun resolveAppLabel(packageName: String, fallback: String): String {
        appLabelCache.get(packageName)?.let { return it }
        val label = try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString().trim().ifEmpty { fallback }
        } catch (_: Exception) {
            fallback
        }
        appLabelCache.put(packageName, label)
        return label
    }

    private fun formatCallSummary(callType: Int, durationSec: Long): String {
        val typeLabel = when (callType) {
            CallLog.Calls.MISSED_TYPE -> context.getString(R.string.hub_call_missed)
            CallLog.Calls.INCOMING_TYPE -> context.getString(R.string.hub_call_incoming)
            CallLog.Calls.OUTGOING_TYPE -> context.getString(R.string.hub_call_outgoing)
            CallLog.Calls.REJECTED_TYPE -> context.getString(R.string.hub_call_rejected)
            CallLog.Calls.BLOCKED_TYPE -> context.getString(R.string.hub_call_blocked)
            else -> context.getString(R.string.hub_call_generic)
        }
        if (durationSec <= 0L || callType == CallLog.Calls.MISSED_TYPE || callType == CallLog.Calls.REJECTED_TYPE) {
            return typeLabel
        }
        val min = durationSec / 60
        val sec = durationSec % 60
        val dur = if (min > 0) {
            context.getString(R.string.hub_duration_min_sec, min, sec)
        } else {
            context.getString(R.string.hub_duration_sec, sec)
        }
        return "$typeLabel • $dur"
    }

    fun clearContactCache() {
        contactNameCache.evictAll()
    }

    companion object {
        private const val TAG = "HubProviderSync"
        private const val MAX_SMS_ROWS = 120
        private const val MAX_MMS_ROWS = 40
        private const val MAX_CALL_ROWS = 100
        private const val MAX_CALENDAR_EVENTS = 12
        private const val CACHE_MISS_SENTINEL = "\u0000"
        private const val FALLBACK_SMS_PACKAGE = "com.android.messaging"
        private const val FALLBACK_DIALER_PACKAGE = "com.android.dialer"

        private const val MIB_US_ASCII = 3
        private const val MIB_UTF_8 = 106
        private const val MIB_UTF_16 = 1015
        private const val MIB_GBK = 113
        private const val MIB_GB2312 = 2025
        private const val MIB_BIG5 = 2026
    }
}
