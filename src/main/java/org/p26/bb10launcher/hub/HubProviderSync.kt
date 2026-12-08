/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.Manifest
import android.app.AppOpsManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.provider.VoicemailContract
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.util.Log
import android.util.LruCache
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import java.nio.charset.Charset
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Permission-safe reader & privileged writer for Android 17 communication & schedule providers:
 * - Telephony SMS & MMS (with `OP_WRITE_SMS` unlock, read/delete writeback, inline thread bubble
 *   history, and direct `SmsManager.sendMultipartTextMessage` dispatch)
 * - CallLog & `VoicemailContract.Voicemails` (call duration formatting & `IS_READ=1, NEW=0` writeback)
 * - CalendarContract.Instances + `ENTERPRISE_CONTENT_URI` (conflict detection, conference dial-in
 *   extraction, attendee emails, and inline RSVP status writeback)
 * - ContactsContract Phone + Email + Enterprise Lookup & BB10 Contact X-Ray cross-channel query
 */
class HubProviderSync(private val context: Context) {

    data class ResolvedContactInfo(
        val displayName: String,
        val photoUri: String? = null,
        val lookupKey: String? = null,
    )

    data class DirectSmsMmsRow(
        val rowId: Long,
        val isMms: Boolean,
        val threadId: Long,
        val address: String,
        val body: String,
        val timestampMs: Long,
        val isIncoming: Boolean,
    )

    private val phoneContactCache = object : LruCache<String, ResolvedContactInfo>(256) {}
    private val emailContactCache = object : LruCache<String, ResolvedContactInfo>(256) {}
    private val appLabelCache = object : LruCache<String, String>(48) {}

    fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Unlocks `AppOpsManager.OP_WRITE_SMS` for `BB10Launcher` (`system_ext/priv-app` holding
     * `UPDATE_APP_OPS_STATS`) so non-default-SMS writeback to `Telephony.Sms` / `Telephony.Mms`
     * succeeds on Android 17 without hijacking the user's `ROLE_SMS` default messaging app.
     */
    fun ensureWriteSmsAppOpAllowed() {
        try {
            val appOps = context.getSystemService(AppOpsManager::class.java) ?: return
            appOps.setMode(
                AppOpsManager.OP_WRITE_SMS,
                Process.myUid(),
                context.packageName,
                AppOpsManager.MODE_ALLOWED,
            )
        } catch (e: Exception) {
            Log.d(TAG, "OP_WRITE_SMS unlock skipped or unavailable", e)
        }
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
                "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.TYPE} IN (?, ?, ?, ?, ?)",
                arrayOf(
                    cutoffMs.toString(),
                    Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                    Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                    Telephony.Sms.MESSAGE_TYPE_OUTBOX.toString(),
                    Telephony.Sms.MESSAGE_TYPE_QUEUED.toString(),
                    Telephony.Sms.MESSAGE_TYPE_FAILED.toString(),
                ),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < MAX_SMS_ROWS) {
                    val rowId = cursor.getLong(0)
                    val threadId = cursor.getLong(1)
                    val rawAddress = HubDeduplicator.stripBidiMarks(cursor.getString(2))
                    val address = rawAddress.ifEmpty {
                        if (threadId > 0L) resolveAddressForThreadId(threadId) else ""
                    }
                    val body = cursor.getString(3).orEmpty().trim()
                    val dateMs = cursor.getLong(4)
                    val isReadFlag = cursor.getInt(5) != 0
                    val msgType = cursor.getInt(6)

                    val isIncoming = msgType == Telephony.Sms.MESSAGE_TYPE_INBOX
                    val contact = resolvePhoneContact(address)
                    val displayName = contact?.displayName?.takeIf { it.isNotEmpty() }
                        ?: address.ifEmpty { context.getString(R.string.hub_unknown_sender) }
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
                            fullBody = body.ifEmpty { formattedBody },
                            subText = if (displayName != address) address else "",
                            timestampMs = dateMs,
                            isRead = !isIncoming || isReadFlag,
                            isActiveNotification = false,
                            isIncoming = isIncoming,
                            contactAddress = address.ifEmpty { null },
                            threadId = threadId,
                            contentHash = "sms:$rowId:$dateMs:${body.hashCode()}",
                            contactPhotoUri = contact?.photoUri,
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
                "${Telephony.Mms.DATE} >= ? AND ${Telephony.Mms.MESSAGE_BOX} IN (?, ?, ?)",
                arrayOf(
                    cutoffSec.toString(),
                    Telephony.Mms.MESSAGE_BOX_INBOX.toString(),
                    Telephony.Mms.MESSAGE_BOX_SENT.toString(),
                    Telephony.Mms.MESSAGE_BOX_OUTBOX.toString(),
                ),
                "${Telephony.Mms.DATE} DESC",
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < MAX_MMS_ROWS) {
                    val rowId = cursor.getLong(0)
                    val threadId = cursor.getLong(1)
                    val rawSubject = cursor.getString(2).orEmpty().trim()
                    val subjectCharset = cursor.getInt(3)
                    val dateMs = normalizeMmsTimestampMs(cursor.getLong(4))
                    val isReadFlag = cursor.getInt(5) != 0
                    val msgBox = cursor.getInt(6)

                    val isIncoming = msgBox == Telephony.Mms.MESSAGE_BOX_INBOX
                    val address = queryMmsAddress(rowId, threadId, isIncoming)
                    val contact = resolvePhoneContact(address)
                    val displayName = contact?.displayName?.takeIf { it.isNotEmpty() }
                        ?: address.ifEmpty { context.getString(R.string.hub_unknown_sender) }
                    val decodedSubject = decodeMmsSubject(rawSubject, subjectCharset)
                    val (mmsText, hasMediaPart) = queryMmsTextAndMediaFlag(rowId)
                    val snippet = mmsText.ifEmpty { decodedSubject }
                        .ifEmpty { context.getString(R.string.hub_mms_attachment) }
                    val formattedBody = if (!isIncoming) {
                        context.getString(R.string.hub_sent_prefix, snippet)
                    } else {
                        snippet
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
                            fullBody = snippet,
                            subText = if (displayName != address) address else "",
                            timestampMs = dateMs,
                            isRead = !isIncoming || isReadFlag,
                            isActiveNotification = false,
                            isIncoming = isIncoming,
                            contactAddress = address.ifEmpty { null },
                            threadId = threadId,
                            contentHash = "mms:$rowId:$dateMs:${formattedBody.hashCode()}",
                            hasAttachments = hasMediaPart,
                            contactPhotoUri = contact?.photoUri,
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

    /**
     * Resolves `thread_id`, `address`, and decoded `body` directly from `Telephony.Sms` or
     * `Telephony.Mms` by `_id` when [itemId] starts with `"sms:"` or `"mms:"`.
     */
    fun querySmsOrMmsRowById(itemId: String): DirectSmsMmsRow? {
        if (!hasPermission(Manifest.permission.READ_SMS)) return null

        HubDatabaseHelper.parseSmsRowId(itemId)?.let { smsId ->
            try {
                context.contentResolver.query(
                    ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, smsId),
                    arrayOf(
                        Telephony.Sms._ID,
                        Telephony.Sms.THREAD_ID,
                        Telephony.Sms.ADDRESS,
                        Telephony.Sms.BODY,
                        Telephony.Sms.DATE,
                        Telephony.Sms.TYPE,
                    ),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val rowId = cursor.getLong(0)
                        val tid = cursor.getLong(1)
                        val rawAddr = HubDeduplicator.stripBidiMarks(cursor.getString(2))
                        val addr = rawAddr.ifEmpty {
                            if (tid > 0L) resolveAddressForThreadId(tid) else ""
                        }
                        val body = cursor.getString(3).orEmpty().trim()
                        val dateMs = cursor.getLong(4)
                        val type = cursor.getInt(5)
                        return DirectSmsMmsRow(
                            rowId = rowId,
                            isMms = false,
                            threadId = tid,
                            address = addr,
                            body = body,
                            timestampMs = dateMs,
                            isIncoming = type == Telephony.Sms.MESSAGE_TYPE_INBOX,
                        )
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Direct Telephony.Sms row lookup failed for $itemId", e)
            }
            return null
        }

        HubDatabaseHelper.parseMmsRowId(itemId)?.let { mmsId ->
            try {
                context.contentResolver.query(
                    ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, mmsId),
                    arrayOf(
                        Telephony.Mms._ID,
                        Telephony.Mms.THREAD_ID,
                        Telephony.Mms.SUBJECT,
                        Telephony.Mms.SUBJECT_CHARSET,
                        Telephony.Mms.DATE,
                        Telephony.Mms.MESSAGE_BOX,
                    ),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val rowId = cursor.getLong(0)
                        val tid = cursor.getLong(1)
                        val subj = decodeMmsSubject(cursor.getString(2).orEmpty().trim(), cursor.getInt(3))
                        val dateMs = normalizeMmsTimestampMs(cursor.getLong(4))
                        val msgBox = cursor.getInt(5)
                        val isIncoming = msgBox == Telephony.Mms.MESSAGE_BOX_INBOX
                        val addr = queryMmsAddress(rowId, tid, isIncoming)
                        val (textPart, _) = queryMmsTextAndMediaFlag(rowId)
                        val body = textPart.ifEmpty { subj }
                            .ifEmpty { context.getString(R.string.hub_mms_attachment) }
                        return DirectSmsMmsRow(
                            rowId = rowId,
                            isMms = true,
                            threadId = tid,
                            address = addr,
                            body = body,
                            timestampMs = dateMs,
                            isIncoming = isIncoming,
                        )
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Direct Telephony.Mms row lookup failed for $itemId", e)
            }
            return null
        }

        return null
    }

    /**
     * Loads chronological SMS/MMS bubble history for inline conversation rendering inside
     * `HubItemDetailView` (sorted oldest first -> newest last).
     */
    @JvmOverloads
    fun querySmsThreadHistory(
        threadId: Long,
        address: String?,
        fallbackItem: HubItem? = null,
        maxMessages: Int = MAX_THREAD_BUBBLES,
    ): List<SmsThreadBubble> {
        if (!hasPermission(Manifest.permission.READ_SMS)) return emptyList()

        var effectiveThreadId = threadId
        var effectiveAddress = HubDeduplicator.stripBidiMarks(address)
        val directRows = ArrayList<DirectSmsMmsRow>(2)

        // 1. If item id starts with "sms:" or "mms:" and threadId <= 0 (or address missing),
        //    resolve thread_id, address, and body directly from Telephony.Sms / Telephony.Mms by _id!
        if (fallbackItem != null) {
            val candidateIds = buildList {
                add(fallbackItem.id)
                for (gid in fallbackItem.groupedItemIds) {
                    if (gid != fallbackItem.id) add(gid)
                }
            }
            for (cid in candidateIds) {
                if (!cid.startsWith("sms:") && !cid.startsWith("mms:")) continue
                if (effectiveThreadId > 0L && effectiveAddress.isNotEmpty() && directRows.isNotEmpty()) {
                    break
                }
                val direct = querySmsOrMmsRowById(cid) ?: continue
                directRows.add(direct)
                if (effectiveThreadId <= 0L && direct.threadId > 0L) {
                    effectiveThreadId = direct.threadId
                }
                if (effectiveAddress.isEmpty() && direct.address.isNotEmpty()) {
                    effectiveAddress = direct.address
                }
            }
            if (effectiveAddress.isEmpty()) {
                effectiveAddress = HubDeduplicator.stripBidiMarks(fallbackItem.contactAddress)
            }
        }

        // 2. Collect candidate phone/shortcode addresses & resolve matching thread_ids when threadId <= 0
        val candidateAddresses = collectCandidateSmsAddresses(effectiveAddress, fallbackItem)
        val targetThreadIds = LinkedHashSet<Long>()
        if (effectiveThreadId > 0L) {
            targetThreadIds.add(effectiveThreadId)
        }
        if (targetThreadIds.isEmpty() && candidateAddresses.isNotEmpty()) {
            targetThreadIds.addAll(resolveSmsThreadIdsForAddresses(candidateAddresses))
        }

        if (targetThreadIds.isEmpty() && candidateAddresses.isEmpty() && directRows.isEmpty()) {
            return emptyList()
        }

        val bubblesById = LinkedHashMap<Long, SmsThreadBubble>(maxMessages)

        // 3. Query BOTH Telephony.Sms.CONTENT_URI AND Telephony.Mms.CONTENT_URI for resolved thread_id(s)
        if (targetThreadIds.isNotEmpty()) {
            val threadPlaceholders = targetThreadIds.joinToString(",") { "?" }
            val threadArgs = targetThreadIds.map { it.toString() }

            // 3a. SMS messages in thread(s)
            try {
                val smsArgs = (threadArgs + listOf(
                    Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                    Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                    Telephony.Sms.MESSAGE_TYPE_OUTBOX.toString(),
                    Telephony.Sms.MESSAGE_TYPE_QUEUED.toString(),
                    Telephony.Sms.MESSAGE_TYPE_FAILED.toString(),
                )).toTypedArray()

                context.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(
                        Telephony.Sms._ID,
                        Telephony.Sms.BODY,
                        Telephony.Sms.DATE,
                        Telephony.Sms.TYPE,
                    ),
                    "${Telephony.Sms.THREAD_ID} IN ($threadPlaceholders) AND ${Telephony.Sms.TYPE} IN (?, ?, ?, ?, ?)",
                    smsArgs,
                    "${Telephony.Sms.DATE} DESC",
                )?.use { cursor ->
                    while (cursor.moveToNext() && bubblesById.size < maxMessages) {
                        val rowId = cursor.getLong(0)
                        val body = cursor.getString(1).orEmpty().trim()
                            .ifEmpty { context.getString(R.string.hub_empty_message) }
                        val dateMs = cursor.getLong(2)
                        val type = cursor.getInt(3)
                        bubblesById[rowId] = SmsThreadBubble(
                            id = rowId,
                            body = body,
                            timestampMs = dateMs,
                            isIncoming = type == Telephony.Sms.MESSAGE_TYPE_INBOX,
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed querying SMS thread history (threads=$targetThreadIds)", e)
            }

            // 3b. MMS messages in same thread(s)
            try {
                val mmsLimit = minOf(maxMessages, 35)
                val mmsArgs = (threadArgs + listOf(
                    Telephony.Mms.MESSAGE_BOX_INBOX.toString(),
                    Telephony.Mms.MESSAGE_BOX_SENT.toString(),
                    Telephony.Mms.MESSAGE_BOX_OUTBOX.toString(),
                )).toTypedArray()

                context.contentResolver.query(
                    Telephony.Mms.CONTENT_URI,
                    arrayOf(
                        Telephony.Mms._ID,
                        Telephony.Mms.SUBJECT,
                        Telephony.Mms.SUBJECT_CHARSET,
                        Telephony.Mms.DATE,
                        Telephony.Mms.MESSAGE_BOX,
                    ),
                    "${Telephony.Mms.THREAD_ID} IN ($threadPlaceholders) AND ${Telephony.Mms.MESSAGE_BOX} IN (?, ?, ?)",
                    mmsArgs,
                    "${Telephony.Mms.DATE} DESC",
                )?.use { cursor ->
                    var count = 0
                    while (cursor.moveToNext() && count < mmsLimit) {
                        count++
                        val mmsId = cursor.getLong(0)
                        val subj = decodeMmsSubject(cursor.getString(1).orEmpty().trim(), cursor.getInt(2))
                        val dateMs = normalizeMmsTimestampMs(cursor.getLong(3))
                        val msgBox = cursor.getInt(4)
                        val (textPart, _) = queryMmsTextAndMediaFlag(mmsId)
                        val body = textPart.ifEmpty { subj }
                            .ifEmpty { context.getString(R.string.hub_mms_attachment) }
                        bubblesById[-mmsId] = SmsThreadBubble(
                            id = -mmsId,
                            body = body,
                            timestampMs = dateMs,
                            isIncoming = msgBox == Telephony.Mms.MESSAGE_BOX_INBOX,
                        )
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Failed merging MMS into thread history", e)
            }
        }

        // 4. Address-matched fallback query when threadId lookup yielded no provider rows
        //    (e.g., getOrCreateThreadId allocated an empty thread or provider rows had thread_id <= 0)
        if (bubblesById.isEmpty() && candidateAddresses.isNotEmpty()) {
            querySmsAndMmsByAddressMatch(candidateAddresses, maxMessages, bubblesById)
        }

        // 5. Guarantee any directly resolved _id rows are present in the returned thread bubbles
        for (direct in directRows) {
            val bubbleKey = if (direct.isMms) -direct.rowId else direct.rowId
            if (!bubblesById.containsKey(bubbleKey)) {
                bubblesById[bubbleKey] = SmsThreadBubble(
                    id = bubbleKey,
                    body = direct.body.ifBlank { context.getString(R.string.hub_empty_message) },
                    timestampMs = direct.timestampMs,
                    isIncoming = direct.isIncoming,
                )
            }
        }

        if (bubblesById.isEmpty()) return emptyList()

        return bubblesById.values
            .sortedByDescending { it.timestampMs }
            .take(maxMessages)
            .asReversed()
    }

    /**
     * Resolves canonical `(threadId, rawAddress, displayName, contactPhotoUri)` for Hub's built-in
     * SMS conversation page (`HubSmsConversationView`), handling `sms:<id>`/`mms:<id>` row lookup,
     * contact display-name reverse lookup, and phone-to-contact enrichment without ever overwriting
     * [SmsConversationHeaderInfo.rawAddress] with a display name.
     */
    fun resolveSmsConversationInfo(
        threadId: Long,
        address: String?,
        fallbackItem: HubItem? = null,
    ): SmsConversationHeaderInfo {
        var effectiveThreadId = threadId
        var effectiveAddress = HubDeduplicator.stripBidiMarks(address)
            .takeIf { HubDeduplicator.isRawAddressNotDisplayName(it) || it.any { ch -> ch.isDigit() } }
            .orEmpty()

        if (fallbackItem != null) {
            val candidateIds = buildList {
                add(fallbackItem.id)
                for (gid in fallbackItem.groupedItemIds) {
                    if (gid != fallbackItem.id) add(gid)
                }
            }
            for (cid in candidateIds) {
                if (!cid.startsWith("sms:") && !cid.startsWith("mms:")) continue
                if (effectiveThreadId > 0L && effectiveAddress.isNotEmpty()) break
                val direct = querySmsOrMmsRowById(cid) ?: continue
                if (effectiveThreadId <= 0L && direct.threadId > 0L) {
                    effectiveThreadId = direct.threadId
                }
                if (effectiveAddress.isEmpty() && direct.address.isNotEmpty()) {
                    effectiveAddress = direct.address
                }
            }
            if (effectiveAddress.isEmpty()) {
                val itemAddr = HubDeduplicator.stripBidiMarks(fallbackItem.contactAddress)
                if (itemAddr.isNotEmpty() &&
                    (HubDeduplicator.isRawAddressNotDisplayName(itemAddr) || itemAddr.any { it.isDigit() })
                ) {
                    effectiveAddress = itemAddr
                } else {
                    HubDeduplicator.extractStrictPhoneOrShortcodeAddress(fallbackItem.subText)?.let {
                        effectiveAddress = it
                    }
                    if (effectiveAddress.isEmpty()) {
                        HubDeduplicator.extractStrictPhoneOrShortcodeAddress(fallbackItem.title)?.let {
                            effectiveAddress = it
                        }
                    }
                }
            }
        }

        if (effectiveAddress.isEmpty() && effectiveThreadId > 0L && hasPermission(Manifest.permission.READ_SMS)) {
            effectiveAddress = resolveAddressForThreadId(effectiveThreadId)
        }

        val candidates = collectCandidateSmsAddresses(
            rawAddress = effectiveAddress.ifEmpty { HubDeduplicator.stripBidiMarks(address) },
            fallbackItem = fallbackItem,
        )
        if (effectiveAddress.isEmpty()) {
            effectiveAddress = candidates.firstOrNull { it.any { ch -> ch.isDigit() } }
                ?: candidates.firstOrNull().orEmpty()
        }
        if (effectiveThreadId <= 0L && candidates.isNotEmpty() && hasPermission(Manifest.permission.READ_SMS)) {
            effectiveThreadId = resolveSmsThreadIdsForAddresses(candidates).firstOrNull() ?: -1L
        }

        val contact = if (effectiveAddress.isNotEmpty()) resolvePhoneContact(effectiveAddress) else null
        val fallbackTitle = fallbackItem?.title?.let(HubDeduplicator::stripBidiMarks)
            ?.takeIf { it.isNotEmpty() && it != fallbackItem.appName }
        val displayName = contact?.displayName?.takeIf { it.isNotEmpty() }
            ?: fallbackTitle?.takeIf { it != effectiveAddress }
            ?: effectiveAddress.ifEmpty { context.getString(R.string.hub_unknown_sender) }

        return SmsConversationHeaderInfo(
            threadId = effectiveThreadId,
            rawAddress = effectiveAddress,
            displayName = displayName,
            contactPhotoUri = contact?.photoUri ?: fallbackItem?.contactPhotoUri,
        )
    }

    private fun collectCandidateSmsAddresses(
        rawAddress: String,
        fallbackItem: HubItem?,
    ): LinkedHashSet<String> {
        val candidates = LinkedHashSet<String>()

        fun addOrResolveAddress(raw: String?) {
            val cleaned = HubDeduplicator.stripBidiMarks(raw)
            if (cleaned.isEmpty()) return
            if (cleaned.any { it.isDigit() }) {
                candidates.add(cleaned)
                HubDeduplicator.extractStrictPhoneOrShortcodeAddress(cleaned)?.let { candidates.add(it) }
                return
            }
            // Alphanumeric shortcode without whitespace vs human contact display name
            val looksAlphanumericSender = !cleaned.contains(' ') &&
                cleaned.length in 3..16 &&
                cleaned.all { it.code < 128 && (it.isLetterOrDigit() || it in "-_.") }
            if (looksAlphanumericSender) {
                candidates.add(cleaned)
            }
            if (hasPermission(Manifest.permission.READ_CONTACTS)) {
                candidates.addAll(lookupContactPhonesByDisplayName(cleaned))
            }
        }

        addOrResolveAddress(rawAddress)
        if (candidates.isEmpty() && fallbackItem != null) {
            HubDeduplicator.extractStrictPhoneOrShortcodeAddress(fallbackItem.subText)?.let {
                candidates.add(it)
            }
            HubDeduplicator.extractStrictPhoneOrShortcodeAddress(fallbackItem.title)?.let {
                candidates.add(it)
            }
            if (candidates.isEmpty() &&
                fallbackItem.title.isNotBlank() &&
                fallbackItem.title != fallbackItem.appName
            ) {
                addOrResolveAddress(fallbackItem.title)
            }
        }
        return candidates
    }

    private fun lookupContactPhonesByDisplayName(displayName: String): List<String> {
        if (displayName.isBlank() || !hasPermission(Manifest.permission.READ_CONTACTS)) {
            return emptyList()
        }
        val phones = ArrayList<String>(4)
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} = ?",
                arrayOf(displayName.trim()),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val num = HubDeduplicator.stripBidiMarks(cursor.getString(0))
                    if (num.isNotEmpty()) phones.add(num)
                }
            }
        } catch (_: Exception) {
        }
        return phones
    }

    @Suppress("DEPRECATION")
    private fun smsAddressesMatch(a: String?, b: String?): Boolean {
        val cleanA = HubDeduplicator.stripBidiMarks(a)
        val cleanB = HubDeduplicator.stripBidiMarks(b)
        if (cleanA.isEmpty() || cleanB.isEmpty()) return false
        if (cleanA.equals(cleanB, ignoreCase = true)) return true
        if (runCatching { PhoneNumberUtils.compare(context, cleanA, cleanB) }.getOrDefault(false)) {
            return true
        }
        return HubDeduplicator.phoneAddressesMatch(cleanA, cleanB)
    }

    private fun buildAddressSqlPreFilter(candidates: Set<String>): Pair<String, Array<String>> {
        val clauses = ArrayList<String>(candidates.size * 2)
        val args = ArrayList<String>(candidates.size * 2)
        for (cand in candidates) {
            clauses.add("LOWER(${Telephony.Sms.ADDRESS}) = LOWER(?)")
            args.add(cand)
            val digits = cand.filter { it in '0'..'9' }
            if (digits.length >= 7) {
                val tail7 = digits.takeLast(7)
                clauses.add("${Telephony.Sms.ADDRESS} LIKE ?")
                args.add("%$tail7")
            } else if (digits.length in 3..6) {
                clauses.add("${Telephony.Sms.ADDRESS} LIKE ?")
                args.add("%$digits")
            }
        }
        return clauses.joinToString(" OR ") to args.toTypedArray()
    }

    private fun resolveSmsThreadIdsForAddresses(candidates: Set<String>): LinkedHashSet<Long> {
        val threadIds = LinkedHashSet<Long>()
        if (candidates.isEmpty()) return threadIds

        // First search existing SMS rows using SQL suffix/equality pre-filter + PhoneNumberUtils/trailing-digit verification
        try {
            val (whereSql, whereArgs) = buildAddressSqlPreFilter(candidates)
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS),
                whereSql,
                whereArgs,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                var scanned = 0
                while (cursor.moveToNext() && scanned < 500) {
                    scanned++
                    val tid = cursor.getLong(0)
                    if (tid <= 0L) continue
                    val rowAddr = cursor.getString(1)
                    if (candidates.any { cand -> smsAddressesMatch(rowAddr, cand) }) {
                        threadIds.add(tid)
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "SMS thread_id SQL lookup by address skipped", e)
        }

        // Next try Telephony.Threads.getOrCreateThreadId for genuine dialable/shortcode addresses
        if (threadIds.isEmpty()) {
            for (cand in candidates) {
                if (cand.count { it in '0'..'9' } >= 3) {
                    val tid = runCatching {
                        Telephony.Threads.getOrCreateThreadId(context, cand)
                    }.getOrDefault(-1L)
                    if (tid > 0L) {
                        threadIds.add(tid)
                    }
                }
            }
        }
        return threadIds
    }

    private fun querySmsAndMmsByAddressMatch(
        candidates: Set<String>,
        maxMessages: Int,
        outBubbles: MutableMap<Long, SmsThreadBubble>,
    ) {
        try {
            val (addrClause, addrArgs) = buildAddressSqlPreFilter(candidates)
            val selection = "($addrClause) AND ${Telephony.Sms.TYPE} IN (?, ?, ?, ?, ?)"
            val selectionArgs = (addrArgs.toList() + listOf(
                Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                Telephony.Sms.MESSAGE_TYPE_OUTBOX.toString(),
                Telephony.Sms.MESSAGE_TYPE_QUEUED.toString(),
                Telephony.Sms.MESSAGE_TYPE_FAILED.toString(),
            )).toTypedArray()

            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.ADDRESS,
                ),
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && outBubbles.size < maxMessages) {
                    val rowAddr = cursor.getString(4)
                    if (candidates.none { cand -> smsAddressesMatch(rowAddr, cand) }) continue
                    val rowId = cursor.getLong(0)
                    val body = cursor.getString(1).orEmpty().trim()
                        .ifEmpty { context.getString(R.string.hub_empty_message) }
                    val dateMs = cursor.getLong(2)
                    val type = cursor.getInt(3)
                    outBubbles[rowId] = SmsThreadBubble(
                        id = rowId,
                        body = body,
                        timestampMs = dateMs,
                        isIncoming = type == Telephony.Sms.MESSAGE_TYPE_INBOX,
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fallback SMS address-match query failed", e)
        }

        // Also scan recent MMS rows in case the thread only contains MMS messages
        val discoveredMmsThreadIds = LinkedHashSet<Long>()
        try {
            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI,
                arrayOf(
                    Telephony.Mms._ID,
                    Telephony.Mms.THREAD_ID,
                    Telephony.Mms.SUBJECT,
                    Telephony.Mms.SUBJECT_CHARSET,
                    Telephony.Mms.DATE,
                    Telephony.Mms.MESSAGE_BOX,
                ),
                "${Telephony.Mms.MESSAGE_BOX} IN (?, ?, ?)",
                arrayOf(
                    Telephony.Mms.MESSAGE_BOX_INBOX.toString(),
                    Telephony.Mms.MESSAGE_BOX_SENT.toString(),
                    Telephony.Mms.MESSAGE_BOX_OUTBOX.toString(),
                ),
                "${Telephony.Mms.DATE} DESC",
            )?.use { cursor ->
                var scanned = 0
                while (cursor.moveToNext() && scanned < MAX_MMS_ROWS) {
                    scanned++
                    val mmsId = cursor.getLong(0)
                    val mmsThreadId = cursor.getLong(1)
                    val msgBox = cursor.getInt(5)
                    val isIncoming = msgBox == Telephony.Mms.MESSAGE_BOX_INBOX
                    val mmsAddr = queryMmsAddress(mmsId, 0L, isIncoming)
                    if (mmsAddr.isEmpty() || candidates.none { cand -> smsAddressesMatch(mmsAddr, cand) }) {
                        continue
                    }
                    if (mmsThreadId > 0L) discoveredMmsThreadIds.add(mmsThreadId)
                    val subj = decodeMmsSubject(cursor.getString(2).orEmpty().trim(), cursor.getInt(3))
                    val dateMs = normalizeMmsTimestampMs(cursor.getLong(4))
                    val (textPart, _) = queryMmsTextAndMediaFlag(mmsId)
                    val body = textPart.ifEmpty { subj }
                        .ifEmpty { context.getString(R.string.hub_mms_attachment) }
                    outBubbles[-mmsId] = SmsThreadBubble(
                        id = -mmsId,
                        body = body,
                        timestampMs = dateMs,
                        isIncoming = isIncoming,
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Dispatches an outgoing SMS directly via privileged [SmsManager] without leaving BlackBerry Hub.
     */
    @Suppress("DEPRECATION")
    fun sendSmsDirect(address: String, body: String): Boolean {
        val cleanAddr = address.trim()
        val cleanBody = body.trim()
        if (cleanAddr.isEmpty() || cleanBody.isEmpty()) return false
        if (!hasPermission(Manifest.permission.SEND_SMS)) {
            Log.w(TAG, "SEND_SMS permission not granted; cannot send direct SMS")
            return false
        }

        ensureWriteSmsAppOpAllowed()
        return try {
            val smsManager = context.getSystemService(SmsManager::class.java)
                ?: SmsManager.getDefault()
            val parts = smsManager.divideMessage(cleanBody)
            if (parts != null && parts.size > 1) {
                smsManager.sendMultipartTextMessage(cleanAddr, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(cleanAddr, null, cleanBody, null, null)
            }

            // Android's SMSDispatcher automatically persists sent messages to Telephony.Sms.Sent
            // for non-default SMS apps; only insert manually if BB10Launcher itself holds ROLE_SMS.
            if (getDefaultSmsPackage() == context.packageName) {
                runCatching {
                    val cv = ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, cleanAddr)
                        put(Telephony.Sms.BODY, cleanBody)
                        put(Telephony.Sms.DATE, System.currentTimeMillis())
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.SEEN, 1)
                    }
                    context.contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, cv)
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Direct SmsManager send failed to $cleanAddr", e)
            false
        }
    }

    /**
     * Writes `READ = 1` (or `0`) back to `Telephony.Sms` and `Telephony.Mms` via `OP_WRITE_SMS`.
     */
    fun writeSmsMmsReadState(items: Collection<HubItem>, read: Boolean) {
        if (items.isEmpty() || !hasPermission(Manifest.permission.READ_SMS)) return
        val smsIds = LinkedHashSet<Long>()
        val mmsIds = LinkedHashSet<Long>()
        val smsThreadsToMarkRead = LinkedHashSet<Long>()

        for (item in items) {
            for (id in item.allItemIds()) {
                HubDatabaseHelper.parseSmsRowId(id)?.let { smsIds.add(it) }
                HubDatabaseHelper.parseMmsRowId(id)?.let { mmsIds.add(it) }
            }
            if (read && item.threadId > 0L && item.threadCount > 1 &&
                (item.source == HubSource.SMS || item.source == HubSource.MMS)
            ) {
                smsThreadsToMarkRead.add(item.threadId)
            }
        }
        if (smsIds.isEmpty() && mmsIds.isEmpty() && smsThreadsToMarkRead.isEmpty()) return

        ensureWriteSmsAppOpAllowed()
        val readFlag = if (read) 1 else 0

        if (smsIds.isNotEmpty()) {
            try {
                val cv = ContentValues().apply {
                    put(Telephony.Sms.READ, readFlag)
                    if (read) put(Telephony.Sms.SEEN, 1)
                }
                val placeholders = smsIds.joinToString(",") { "?" }
                val args = smsIds.map { it.toString() }.toTypedArray()
                context.contentResolver.update(
                    Telephony.Sms.CONTENT_URI,
                    cv,
                    "${Telephony.Sms._ID} IN ($placeholders)",
                    args,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed writing SMS READ=$readFlag to Telephony.Sms", e)
            }
        }

        if (smsThreadsToMarkRead.isNotEmpty()) {
            try {
                val cv = ContentValues().apply {
                    put(Telephony.Sms.READ, 1)
                    put(Telephony.Sms.SEEN, 1)
                }
                val placeholders = smsThreadsToMarkRead.joinToString(",") { "?" }
                val args = smsThreadsToMarkRead.map { it.toString() }.toTypedArray()
                context.contentResolver.update(
                    Telephony.Sms.CONTENT_URI,
                    cv,
                    "${Telephony.Sms.THREAD_ID} IN ($placeholders) AND ${Telephony.Sms.READ} = 0",
                    args,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed marking SMS threads read", e)
            }
        }

        if (mmsIds.isNotEmpty()) {
            try {
                val cv = ContentValues().apply {
                    put(Telephony.Mms.READ, readFlag)
                    if (read) put(Telephony.Mms.SEEN, 1)
                }
                val placeholders = mmsIds.joinToString(",") { "?" }
                val args = mmsIds.map { it.toString() }.toTypedArray()
                context.contentResolver.update(
                    Telephony.Mms.CONTENT_URI,
                    cv,
                    "${Telephony.Mms._ID} IN ($placeholders)",
                    args,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed writing MMS READ=$readFlag to Telephony.Mms", e)
            }
        }
    }

    /**
     * Deletes committed SMS/MMS rows from `Telephony.Sms` and `Telephony.Mms` via `OP_WRITE_SMS`.
     */
    fun deleteSmsMmsInProvider(items: Collection<HubItem>) {
        if (items.isEmpty() || !hasPermission(Manifest.permission.READ_SMS)) return
        val smsIds = LinkedHashSet<Long>()
        val mmsIds = LinkedHashSet<Long>()
        for (item in items) {
            for (id in item.allItemIds()) {
                HubDatabaseHelper.parseSmsRowId(id)?.let { smsIds.add(it) }
                HubDatabaseHelper.parseMmsRowId(id)?.let { mmsIds.add(it) }
            }
        }
        if (smsIds.isEmpty() && mmsIds.isEmpty()) return

        ensureWriteSmsAppOpAllowed()
        for (smsId in smsIds) {
            try {
                context.contentResolver.delete(
                    ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, smsId),
                    null,
                    null,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed deleting SMS row $smsId from Telephony.Sms", e)
            }
        }
        for (mmsId in mmsIds) {
            try {
                context.contentResolver.delete(
                    ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, mmsId),
                    null,
                    null,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed deleting MMS row $mmsId from Telephony.Mms", e)
            }
        }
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
                        callType == CallLog.Calls.REJECTED_TYPE ||
                        callType == CallLog.Calls.VOICEMAIL_TYPE
                    val contact = resolvePhoneContact(number)
                    val title = cachedName.ifEmpty { contact?.displayName.orEmpty() }
                        .ifEmpty { number.ifEmpty { context.getString(R.string.hub_unknown_caller) } }

                    val formattedDur = formatCallDurationOnly(callType, durationSec)
                    val body = formatCallSummary(callType, durationSec)
                    // Match AOSP Telecom missed-call unread predicate: NEW=1 AND IS_READ=0
                    val unreadMissed = (callType == CallLog.Calls.MISSED_TYPE ||
                        callType == CallLog.Calls.VOICEMAIL_TYPE) &&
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
                            fullBody = body,
                            subText = if (title != number) number else "",
                            timestampMs = dateMs,
                            isRead = !unreadMissed,
                            isActiveNotification = false,
                            isIncoming = callType != CallLog.Calls.OUTGOING_TYPE,
                            contactAddress = number.ifEmpty { null },
                            callType = callType,
                            callDurationSec = durationSec,
                            contentHash = "call:$rowId:$callType:$dateMs",
                            contactPhotoUri = contact?.photoUri,
                            formattedCallDuration = formattedDur,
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

        // Merge VoicemailContract.Voicemails safely
        val voicemails = queryVoicemails(cutoffMs, dialerPkg, dialerName, userId)
        if (voicemails.isNotEmpty()) {
            results.addAll(voicemails)
            results.sortByDescending { it.timestampMs }
        }

        return results
    }

    private fun queryVoicemails(
        cutoffMs: Long,
        dialerPkg: String,
        dialerName: String,
        userId: Int,
    ): List<HubItem> {
        val results = mutableListOf<HubItem>()
        try {
            val projection = arrayOf(
                VoicemailContract.Voicemails._ID,
                VoicemailContract.Voicemails.NUMBER,
                VoicemailContract.Voicemails.DATE,
                VoicemailContract.Voicemails.DURATION,
                VoicemailContract.Voicemails.IS_READ,
                VoicemailContract.Voicemails.TRANSCRIPTION,
                VoicemailContract.Voicemails.SOURCE_PACKAGE,
            )
            context.contentResolver.query(
                VoicemailContract.Voicemails.CONTENT_URI,
                projection,
                "${VoicemailContract.Voicemails.DELETED} = 0 AND ${VoicemailContract.Voicemails.DATE} >= ?",
                arrayOf(cutoffMs.toString()),
                "${VoicemailContract.Voicemails.DATE} DESC",
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < MAX_VOICEMAIL_ROWS) {
                    val rowId = cursor.getLong(0)
                    val number = cursor.getString(1).orEmpty().trim()
                    val dateMs = cursor.getLong(2)
                    val durationSec = cursor.getLong(3).coerceAtLeast(0L)
                    val isRead = cursor.getInt(4) != 0
                    val transcription = cursor.getString(5).orEmpty().trim()
                    val srcPkg = cursor.getString(6).orEmpty().trim().ifEmpty { dialerPkg }

                    val contact = resolvePhoneContact(number)
                    val title = contact?.displayName?.takeIf { it.isNotEmpty() }
                        ?: number.ifEmpty { context.getString(R.string.hub_unknown_caller) }
                    val durText = formatRawDuration(durationSec)
                    val vmHeader = if (durText.isNotEmpty()) "Voicemail • $durText" else "Voicemail"
                    val previewBody = if (transcription.isNotEmpty()) {
                        "$vmHeader — $transcription"
                    } else {
                        vmHeader
                    }
                    val fullText = if (transcription.isNotEmpty()) {
                        "$vmHeader\n\n$transcription"
                    } else {
                        vmHeader
                    }

                    results.add(
                        HubItem(
                            id = HubDatabaseHelper.voicemailId(rowId),
                            source = HubSource.CALL,
                            category = HubCategory.MISSED_CALL,
                            packageName = srcPkg,
                            appName = resolveAppLabel(srcPkg, dialerName),
                            userId = userId,
                            title = title,
                            body = previewBody,
                            fullBody = fullText,
                            subText = if (title != number) number else "",
                            timestampMs = dateMs,
                            isRead = isRead,
                            isPriority = true,
                            isActiveNotification = false,
                            isIncoming = true,
                            contactAddress = number.ifEmpty { null },
                            callType = CallLog.Calls.VOICEMAIL_TYPE,
                            callDurationSec = durationSec,
                            contentHash = "vm:$rowId:$dateMs:${transcription.hashCode()}",
                            contactPhotoUri = contact?.photoUri,
                            formattedCallDuration = durText,
                        ),
                    )
                    count++
                }
            }
        } catch (_: SecurityException) {
            // Ignore when READ_VOICEMAIL is not granted on current build
        } catch (e: Exception) {
            Log.d(TAG, "VoicemailContract query skipped", e)
        }
        return results
    }

    /**
     * Writes `CallLog.Calls.IS_READ = 1, NEW = 0` (and `Voicemails.IS_READ = 1`) when missed call
     * or voicemail items are marked read in Hub.
     */
    fun writeCallLogReadState(items: Collection<HubItem>, read: Boolean) {
        if (!read || items.isEmpty()) return
        val callIds = LinkedHashSet<Long>()
        val vmIds = LinkedHashSet<Long>()
        for (item in items) {
            for (id in item.allItemIds()) {
                HubDatabaseHelper.parseCallRowId(id)?.let { callIds.add(it) }
                HubDatabaseHelper.parseVoicemailRowId(id)?.let { vmIds.add(it) }
            }
        }

        if (callIds.isNotEmpty() && hasPermission(Manifest.permission.WRITE_CALL_LOG)) {
            try {
                val cv = ContentValues().apply {
                    put(CallLog.Calls.IS_READ, 1)
                    put(CallLog.Calls.NEW, 0)
                }
                val placeholders = callIds.joinToString(",") { "?" }
                val args = callIds.map { it.toString() }.toTypedArray()
                context.contentResolver.update(
                    CallLog.Calls.CONTENT_URI,
                    cv,
                    "${CallLog.Calls._ID} IN ($placeholders)",
                    args,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed writing IS_READ=1 to CallLog.Calls", e)
            }
        }

        if (vmIds.isNotEmpty()) {
            try {
                val cv = ContentValues().apply {
                    put(VoicemailContract.Voicemails.IS_READ, 1)
                }
                val placeholders = vmIds.joinToString(",") { "?" }
                val args = vmIds.map { it.toString() }.toTypedArray()
                context.contentResolver.update(
                    VoicemailContract.Voicemails.CONTENT_URI,
                    cv,
                    "${VoicemailContract.Voicemails._ID} IN ($placeholders)",
                    args,
                )
            } catch (e: Exception) {
                Log.d(TAG, "Failed writing IS_READ=1 to VoicemailContract", e)
            }
        }
    }

    fun queryUpcomingCalendarEvents(nowMs: Long = System.currentTimeMillis()): List<HubCalendarEvent> {
        if (!hasPermission(Manifest.permission.READ_CALENDAR)) return emptyList()

        // Query window starts 24h early so UTC-midnight all-day events in negative offsets are included
        val startMs = nowMs - TimeUnit.HOURS.toMillis(24)
        val endMs = nowMs + TimeUnit.DAYS.toMillis(7)
        val defaultColor = ContextCompat.getColor(context, R.color.bb10_hub_cat_calendar)
        val localTodayUtcMidnight = localTodayStartAsUtcMillis(nowMs)

        data class RawEvent(
            val eventId: Long,
            val title: String,
            val location: String,
            val description: String,
            val organizer: String,
            val beginMs: Long,
            val endMs: Long,
            val allDay: Boolean,
            val color: Int,
            val selfStatus: Int,
            val isEnterprise: Boolean,
        )

        val seenKeys = HashSet<String>()
        val rawEvents = ArrayList<RawEvent>()

        fun collectFromBaseUri(baseUri: Uri, isEnterpriseUri: Boolean) {
            val builder = baseUri.buildUpon()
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
                CalendarContract.Instances.DESCRIPTION,
                CalendarContract.Instances.ORGANIZER,
            )
            try {
                context.contentResolver.query(
                    builder.build(),
                    projection,
                    "${CalendarContract.Instances.VISIBLE} = 1",
                    null,
                    "${CalendarContract.Instances.BEGIN} ASC",
                )?.use { cursor ->
                    while (cursor.moveToNext() && rawEvents.size < MAX_CALENDAR_EVENTS * 2) {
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
                        val description = cursor.getString(8).orEmpty().trim()
                        val organizer = cursor.getString(9).orEmpty().trim()

                        if (allDay) {
                            if (end > 0L && end <= localTodayUtcMidnight) continue
                        } else {
                            if (end > 0L && end < nowMs) continue
                        }

                        // CalendarProvider2 offsets cross-profile work event IDs >= 1_000_000_000L
                        val effectiveEnterprise = isEnterpriseUri && eventId >= ENTERPRISE_ID_OFFSET
                        val dedupKey = "$eventId:$begin"
                        if (!seenKeys.add(dedupKey)) continue

                        rawEvents.add(
                            RawEvent(
                                eventId = eventId,
                                title = title,
                                location = location,
                                description = description,
                                organizer = organizer,
                                beginMs = begin,
                                endMs = end,
                                allDay = allDay,
                                color = color or 0xFF000000.toInt(),
                                selfStatus = attendeeStatus,
                                isEnterprise = effectiveEnterprise,
                            ),
                        )
                    }
                }
            } catch (e: SecurityException) {
                if (!isEnterpriseUri) Log.w(TAG, "READ_CALENDAR denied during query", e)
            } catch (e: Exception) {
                if (!isEnterpriseUri) {
                    Log.e(TAG, "Failed to query CalendarContract.Instances", e)
                } else {
                    Log.d(TAG, "Enterprise calendar instances unavailable", e)
                }
            }
        }

        // 1. Primary personal calendar instances
        collectFromBaseUri(CalendarContract.Instances.CONTENT_URI, isEnterpriseUri = false)
        // 2. Enterprise / Work Profile cross-profile calendar instances (if allowed by MDM policy)
        collectFromBaseUri(CalendarContract.Instances.ENTERPRISE_CONTENT_URI, isEnterpriseUri = true)

        if (rawEvents.isEmpty()) return emptyList()

        rawEvents.sortBy { it.beginMs }
        val trimmed = rawEvents.take(MAX_CALENDAR_EVENTS)

        // Batch-fetch attendee emails for primary-profile events
        val primaryIds = trimmed.filter { !it.isEnterprise && it.eventId > 0L }
            .map { it.eventId }
            .distinct()
        val attendeesByEvent = queryAttendeeEmailsForEvents(primaryIds)

        return trimmed.mapIndexed { idx, raw ->
            val durationMin = when {
                raw.endMs > raw.beginMs -> ((raw.endMs - raw.beginMs) / 60_000L).toInt()
                raw.allDay -> 24 * 60
                else -> 0
            }
            val hasConflict = !raw.allDay && raw.endMs > raw.beginMs && trimmed.indices.any { otherIdx ->
                if (otherIdx == idx) return@any false
                val other = trimmed[otherIdx]
                !other.allDay &&
                    other.endMs > other.beginMs &&
                    raw.beginMs < other.endMs &&
                    other.beginMs < raw.endMs
            }
            val dialIn = extractConferenceDialIn(raw.location, raw.description)
            val emails = buildList {
                attendeesByEvent[raw.eventId]?.let { addAll(it) }
                if (raw.organizer.contains('@') &&
                    none { it.equals(raw.organizer, ignoreCase = true) }
                ) {
                    add(raw.organizer)
                }
            }

            HubCalendarEvent(
                eventId = raw.eventId,
                title = raw.title,
                location = raw.location,
                beginMs = raw.beginMs,
                endMs = raw.endMs,
                allDay = raw.allDay,
                calendarColor = raw.color,
                endTimestampMs = raw.endMs,
                durationMinutes = durationMin,
                hasConflict = hasConflict,
                conferenceDialIn = dialIn,
                attendeeEmails = emails,
                selfAttendeeStatus = raw.selfStatus,
                organizerEmail = raw.organizer.takeIf { it.contains('@') },
                isEnterprise = raw.isEnterprise,
            )
        }
    }

    /**
     * Writes inline calendar RSVP status (`ATTENDEE_STATUS_ACCEPTED`, `ATTENDEE_STATUS_TENTATIVE`,
     * or `ATTENDEE_STATUS_DECLINED`) into `CalendarContract.Attendees` for [eventId].
     */
    fun respondToCalendarEvent(eventId: Long, status: Int): Boolean {
        if (eventId <= 0L || eventId >= ENTERPRISE_ID_OFFSET) return false
        if (!hasPermission(Manifest.permission.WRITE_CALENDAR)) return false

        return try {
            var ownerAccount = ""
            context.contentResolver.query(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
                arrayOf(CalendarContract.Events.ACCOUNT_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    ownerAccount = c.getString(0).orEmpty().trim()
                }
            }

            val cv = ContentValues().apply {
                put(CalendarContract.Attendees.ATTENDEE_STATUS, status)
            }
            var updated = 0
            if (ownerAccount.isNotEmpty()) {
                updated = context.contentResolver.update(
                    CalendarContract.Attendees.CONTENT_URI,
                    cv,
                    "${CalendarContract.Attendees.EVENT_ID} = ? AND ${CalendarContract.Attendees.ATTENDEE_EMAIL} = ?",
                    arrayOf(eventId.toString(), ownerAccount),
                )
            }
            if (updated == 0) {
                updated = context.contentResolver.update(
                    CalendarContract.Attendees.CONTENT_URI,
                    cv,
                    "${CalendarContract.Attendees.EVENT_ID} = ? AND ${CalendarContract.Attendees.ATTENDEE_RELATIONSHIP} = ?",
                    arrayOf(
                        eventId.toString(),
                        CalendarContract.Attendees.RELATIONSHIP_ATTENDEE.toString(),
                    ),
                )
            }
            updated > 0
        } catch (e: Exception) {
            Log.w(TAG, "Failed updating RSVP status for calendar event $eventId", e)
            false
        }
    }

    private fun queryAttendeeEmailsForEvents(eventIds: List<Long>): Map<Long, List<String>> {
        if (eventIds.isEmpty() || !hasPermission(Manifest.permission.READ_CALENDAR)) {
            return emptyMap()
        }
        val map = HashMap<Long, MutableList<String>>()
        try {
            val placeholders = eventIds.joinToString(",") { "?" }
            val args = eventIds.map { it.toString() }.toTypedArray()
            context.contentResolver.query(
                CalendarContract.Attendees.CONTENT_URI,
                arrayOf(
                    CalendarContract.Attendees.EVENT_ID,
                    CalendarContract.Attendees.ATTENDEE_EMAIL,
                ),
                "${CalendarContract.Attendees.EVENT_ID} IN ($placeholders)",
                args,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val evId = cursor.getLong(0)
                    val email = cursor.getString(1).orEmpty().trim()
                    if (email.contains('@')) {
                        val list = map.getOrPut(evId) { mutableListOf() }
                        if (list.none { it.equals(email, ignoreCase = true) }) {
                            list.add(email)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Failed querying calendar attendees", e)
        }
        return map
    }

    /**
     * Extracts a one-tap conference dial-in `tel:` URI (including pause commas + PIN/extension `#`
     * e.g. `tel:+16505550199,,123456#`) from meeting location & description text.
     */
    fun extractConferenceDialIn(location: String, description: String): String? {
        val combined = "$location\n$description".trim()
        if (combined.isEmpty()) return null

        // 1. Direct tel: URI already containing optional pauses/PIN
        DIRECT_TEL_URI_REGEX.find(combined)?.let { m ->
            val raw = m.groupValues[1].trim()
            if (raw.count { it.isDigit() } >= 7) {
                return "tel:$raw"
            }
        }

        // 2. Inline phone followed immediately by ,,1234# or ;1234#
        INLINE_PIN_PHONE_REGEX.find(combined)?.let { m ->
            val phone = sanitizeDialableNumber(m.groupValues[1])
            val pin = m.groupValues[2].filter { it.isDigit() || it == '#' || it == '*' }
            if (phone.count { it.isDigit() } >= 7 && pin.isNotEmpty()) {
                val suffix = if (pin.endsWith('#')) pin else "$pin#"
                return "tel:$phone,,$suffix"
            }
        }

        // 3. Conference keywords + phone number + optional PIN / Passcode / Meeting ID
        val hasConfHint = CONFERENCE_HINT_REGEX.containsMatchIn(combined)
        val phoneMatch = DIAL_PHONE_REGEX.find(combined) ?: return null
        val phone = sanitizeDialableNumber(phoneMatch.value)
        val digitCount = phone.count { it.isDigit() }
        if (digitCount < 7 || digitCount > 16) return null
        // Avoid treating plain street numbers as conference dial-in unless conference keywords or PIN exist
        val pinMatch = CONFERENCE_PIN_REGEX.find(combined)
        if (!hasConfHint && pinMatch == null && !location.startsWith("+") &&
            !location.all { it.isDigit() || it in "+- ()" }
        ) {
            return null
        }

        return if (pinMatch != null) {
            val pinDigits = pinMatch.groupValues[1].filter { it.isDigit() }
            if (pinDigits.length in 3..12) {
                "tel:$phone,,$pinDigits#"
            } else {
                "tel:$phone"
            }
        } else {
            "tel:$phone"
        }
    }

    private fun sanitizeDialableNumber(raw: String): String {
        return buildString(raw.length) {
            for (ch in raw.trim()) {
                if (ch.isDigit() || (ch == '+' && isEmpty())) {
                    append(ch)
                }
            }
        }
    }

    /**
     * Resolves contact display name, thumbnail photo URI, and lookupKey from either an email
     * address (`ContactsContract.CommonDataKinds.Email.CONTENT_LOOKUP_URI`) or phone number
     * (`ContactsContract.PhoneLookup`).
     */
    fun resolveContactByAddress(addressOrEmail: String?): ResolvedContactInfo? {
        val raw = addressOrEmail?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return if (raw.contains('@')) {
            resolveEmailContact(raw)
        } else {
            resolvePhoneContact(raw)
        }
    }

    fun resolveEmailContact(rawEmail: String): ResolvedContactInfo? {
        if (rawEmail.isBlank() || !hasPermission(Manifest.permission.READ_CONTACTS)) return null
        val email = extractCleanEmail(rawEmail)
        if (!email.contains('@')) return null

        emailContactCache.get(email)?.let { cached ->
            return if (cached.displayName == CACHE_MISS_SENTINEL) null else cached
        }

        val lookupBases = listOf(
            ContactsContract.CommonDataKinds.Email.ENTERPRISE_CONTENT_LOOKUP_URI,
            ContactsContract.CommonDataKinds.Email.CONTENT_LOOKUP_URI,
        )
        var resolved: ResolvedContactInfo? = null
        for (base in lookupBases) {
            try {
                val uri = Uri.withAppendedPath(base, Uri.encode(email))
                context.contentResolver.query(
                    uri,
                    arrayOf(
                        ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                        ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
                        ContactsContract.Contacts.LOOKUP_KEY,
                    ),
                    null,
                    null,
                    null,
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0).orEmpty().trim()
                        val photo = c.getString(1)?.takeIf { it.isNotBlank() }
                        val key = c.getString(2)?.takeIf { it.isNotBlank() }
                        if (name.isNotEmpty() || photo != null) {
                            resolved = ResolvedContactInfo(
                                displayName = name,
                                photoUri = photo,
                                lookupKey = key,
                            )
                        }
                    }
                }
                if (resolved != null) break
            } catch (_: Exception) {
            }
        }

        emailContactCache.put(email, resolved ?: MISS_CONTACT_INFO)
        return resolved
    }

    fun resolvePhoneContact(phoneNumber: String): ResolvedContactInfo? {
        if (phoneNumber.isBlank() || !hasPermission(Manifest.permission.READ_CONTACTS)) return null
        val key = HubDeduplicator.normalizePhoneDigits(phoneNumber).ifEmpty { phoneNumber }
        phoneContactCache.get(key)?.let { cached ->
            return if (cached.displayName == CACHE_MISS_SENTINEL) null else cached
        }

        val lookupBases = listOf(
            ContactsContract.PhoneLookup.ENTERPRISE_CONTENT_FILTER_URI,
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
        )
        var resolved: ResolvedContactInfo? = null
        for (base in lookupBases) {
            try {
                val lookupUri = Uri.withAppendedPath(base, Uri.encode(phoneNumber))
                context.contentResolver.query(
                    lookupUri,
                    arrayOf(
                        ContactsContract.PhoneLookup.DISPLAY_NAME,
                        ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI,
                        ContactsContract.PhoneLookup.LOOKUP_KEY,
                    ),
                    null,
                    null,
                    null,
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0).orEmpty().trim()
                        val photo = c.getString(1)?.takeIf { it.isNotBlank() }
                        val lookupKey = c.getString(2)?.takeIf { it.isNotBlank() }
                        if (name.isNotEmpty() || photo != null) {
                            resolved = ResolvedContactInfo(
                                displayName = name,
                                photoUri = photo,
                                lookupKey = lookupKey,
                            )
                        }
                    }
                }
                if (resolved != null) break
            } catch (_: Exception) {
            }
        }

        phoneContactCache.put(key, resolved ?: MISS_CONTACT_INFO)
        return resolved
    }

    /**
     * Builds the unified BB10 Contact X-Ray snapshot across Calls, SMS/MMS, Native Mail, IM/Social
     * notifications, and shared `CalendarContract.Attendees` meetings!
     */
    fun buildContactXRay(
        queryKeyOrAddress: String,
        fallbackDisplayName: String,
        allHubItems: List<HubItem>,
        upcomingEvents: List<HubCalendarEvent>,
    ): HubContactXRayResult {
        val trimmedQuery = queryKeyOrAddress.trim()
        var resolvedName = fallbackDisplayName.trim()
        var lookupKey: String? = null
        var photoUri: String? = null
        val phones = LinkedHashSet<String>()
        val emails = LinkedHashSet<String>()

        if (trimmedQuery.contains('@')) {
            emails.add(extractCleanEmail(trimmedQuery))
            resolveEmailContact(trimmedQuery)?.let { info ->
                if (info.displayName.isNotEmpty()) resolvedName = info.displayName
                if (photoUri == null) photoUri = info.photoUri
                if (lookupKey == null) lookupKey = info.lookupKey
            }
        } else if (HubDeduplicator.normalizePhoneDigits(trimmedQuery).length >= 7) {
            phones.add(trimmedQuery)
            resolvePhoneContact(trimmedQuery)?.let { info ->
                if (info.displayName.isNotEmpty()) resolvedName = info.displayName
                if (photoUri == null) photoUri = info.photoUri
                if (lookupKey == null) lookupKey = info.lookupKey
            }
        } else if (trimmedQuery.isNotEmpty()) {
            lookupKey = trimmedQuery
        }

        // Enrich all phone numbers & email addresses belonging to the matched Contact in ContactsContract
        if (hasPermission(Manifest.permission.READ_CONTACTS)) {
            var contactId = -1L
            try {
                if (!lookupKey.isNullOrBlank()) {
                    val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_LOOKUP_URI, lookupKey)
                    context.contentResolver.query(
                        uri,
                        arrayOf(
                            ContactsContract.Contacts._ID,
                            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                            ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
                            ContactsContract.Contacts.LOOKUP_KEY,
                        ),
                        null,
                        null,
                        null,
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            contactId = c.getLong(0)
                            val n = c.getString(1).orEmpty().trim()
                            if (n.isNotEmpty()) resolvedName = n
                            if (photoUri == null) photoUri = c.getString(2)?.takeIf { it.isNotBlank() }
                            lookupKey = c.getString(3)?.takeIf { it.isNotBlank() } ?: lookupKey
                        }
                    }
                } else if (resolvedName.isNotEmpty()) {
                    context.contentResolver.query(
                        ContactsContract.Contacts.CONTENT_URI,
                        arrayOf(
                            ContactsContract.Contacts._ID,
                            ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
                            ContactsContract.Contacts.LOOKUP_KEY,
                        ),
                        "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} = ?",
                        arrayOf(resolvedName),
                        null,
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            contactId = c.getLong(0)
                            if (photoUri == null) photoUri = c.getString(1)?.takeIf { it.isNotBlank() }
                            lookupKey = c.getString(2)?.takeIf { it.isNotBlank() }
                        }
                    }
                }

                if (contactId > 0L) {
                    context.contentResolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                        "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                        arrayOf(contactId.toString()),
                        null,
                    )?.use { c ->
                        while (c.moveToNext()) {
                            val num = c.getString(0).orEmpty().trim()
                            if (num.isNotEmpty()) phones.add(num)
                        }
                    }
                    context.contentResolver.query(
                        ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                        arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
                        "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
                        arrayOf(contactId.toString()),
                        null,
                    )?.use { c ->
                        while (c.moveToNext()) {
                            val em = extractCleanEmail(c.getString(0).orEmpty())
                            if (em.contains('@')) emails.add(em)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Contact X-Ray ContactsContract enrichment skipped", e)
            }
        }

        val normalizedPhoneSet = phones.mapNotNull {
            HubDeduplicator.normalizePhoneDigits(it).takeIf { d -> d.length >= 7 }
        }.toSet()
        val normalizedEmailSet = emails.map { it.lowercase(Locale.ROOT) }.toSet()
        val nameLower = resolvedName.trim().lowercase(Locale.ROOT)

        val matchedAll = allHubItems.filter { item ->
            val addr = item.contactAddress.orEmpty().trim()
            val itemDigits = HubDeduplicator.normalizePhoneDigits(addr)
            val itemEmail = if (addr.contains('@')) extractCleanEmail(addr) else ""
            val titleLower = item.title.trim().lowercase(Locale.ROOT)

            (itemDigits.length >= 7 && itemDigits in normalizedPhoneSet) ||
                (itemEmail.isNotEmpty() && itemEmail in normalizedEmailSet) ||
                (nameLower.isNotEmpty() && titleLower == nameLower)
        }.sortedByDescending { it.timestampMs }

        val callItems = matchedAll.filter {
            it.source == HubSource.CALL ||
                it.category == HubCategory.CALL ||
                it.category == HubCategory.MISSED_CALL
        }
        val smsItems = matchedAll.filter {
            it.source == HubSource.SMS ||
                it.source == HubSource.MMS ||
                (it.source == HubSource.NOTIFICATION && it.category == HubCategory.SMS)
        }
        val mailAndSocialItems = matchedAll.filterNot { item ->
            item in callItems || item in smsItems
        }

        // Match shared Calendar events via attendeeEmails or CalendarContract.Attendees
        val sharedEventIds = HashSet<Long>()
        if (hasPermission(Manifest.permission.READ_CALENDAR) &&
            (normalizedEmailSet.isNotEmpty() || nameLower.isNotEmpty())
        ) {
            try {
                if (normalizedEmailSet.isNotEmpty()) {
                    val placeholders = normalizedEmailSet.joinToString(",") { "?" }
                    context.contentResolver.query(
                        CalendarContract.Attendees.CONTENT_URI,
                        arrayOf(CalendarContract.Attendees.EVENT_ID),
                        "LOWER(${CalendarContract.Attendees.ATTENDEE_EMAIL}) IN ($placeholders)",
                        normalizedEmailSet.toTypedArray(),
                        null,
                    )?.use { c ->
                        while (c.moveToNext()) sharedEventIds.add(c.getLong(0))
                    }
                }
                if (nameLower.isNotEmpty()) {
                    context.contentResolver.query(
                        CalendarContract.Attendees.CONTENT_URI,
                        arrayOf(CalendarContract.Attendees.EVENT_ID),
                        "LOWER(${CalendarContract.Attendees.ATTENDEE_NAME}) = ?",
                        arrayOf(nameLower),
                        null,
                    )?.use { c ->
                        while (c.moveToNext()) sharedEventIds.add(c.getLong(0))
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Contact X-Ray Attendees lookup skipped", e)
            }
        }

        val sharedEvents = ArrayList<HubCalendarEvent>()
        val seenEvIds = HashSet<Long>()
        for (ev in upcomingEvents) {
            val emailMatch = ev.attendeeEmails.any { it.lowercase(Locale.ROOT) in normalizedEmailSet } ||
                (ev.organizerEmail?.lowercase(Locale.ROOT) in normalizedEmailSet)
            if ((ev.eventId in sharedEventIds || emailMatch) && seenEvIds.add(ev.eventId)) {
                sharedEvents.add(ev)
            }
        }
        // Also fetch up to 15 recent/future shared events from CalendarContract.Events if not in 7-day window
        val missingSharedIds = sharedEventIds.filterNot { it in seenEvIds }.take(15)
        if (missingSharedIds.isNotEmpty() && hasPermission(Manifest.permission.READ_CALENDAR)) {
            val defaultCalColor = ContextCompat.getColor(context, R.color.bb10_hub_cat_calendar)
            try {
                val placeholders = missingSharedIds.joinToString(",") { "?" }
                context.contentResolver.query(
                    CalendarContract.Events.CONTENT_URI,
                    arrayOf(
                        CalendarContract.Events._ID,
                        CalendarContract.Events.TITLE,
                        CalendarContract.Events.EVENT_LOCATION,
                        CalendarContract.Events.DTSTART,
                        CalendarContract.Events.DTEND,
                        CalendarContract.Events.ALL_DAY,
                        CalendarContract.Events.DISPLAY_COLOR,
                    ),
                    "${CalendarContract.Events._ID} IN ($placeholders) AND ${CalendarContract.Events.DELETED} = 0",
                    missingSharedIds.map { it.toString() }.toTypedArray(),
                    "${CalendarContract.Events.DTSTART} DESC",
                )?.use { c ->
                    while (c.moveToNext()) {
                        val evId = c.getLong(0)
                        val begin = c.getLong(3)
                        val end = c.getLong(4).let { if (it >= begin) it else begin }
                        sharedEvents.add(
                            HubCalendarEvent(
                                eventId = evId,
                                title = c.getString(1).orEmpty().trim()
                                    .ifEmpty { context.getString(R.string.hub_calendar_untitled) },
                                location = c.getString(2).orEmpty().trim(),
                                beginMs = begin,
                                endMs = end,
                                allDay = c.getInt(5) != 0,
                                calendarColor = (c.getInt(6).takeIf { it != 0 } ?: defaultCalColor) or
                                    0xFF000000.toInt(),
                            ),
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        sharedEvents.sortByDescending { it.beginMs }

        return HubContactXRayResult(
            displayName = resolvedName.ifEmpty { trimmedQuery },
            lookupKey = lookupKey,
            photoUri = photoUri,
            phoneNumbers = phones.toList(),
            emailAddresses = emails.toList(),
            allItems = matchedAll,
            callItems = callItems,
            smsItems = smsItems,
            mailAndSocialItems = mailAndSocialItems,
            sharedEvents = sharedEvents,
        )
    }

    private fun extractCleanEmail(raw: String): String {
        val lt = raw.indexOf('<')
        val gt = raw.indexOf('>', startIndex = (lt + 1).coerceAtLeast(0))
        val inner = if (lt >= 0 && gt > lt) raw.substring(lt + 1, gt) else raw
        return inner.trim().lowercase(Locale.ROOT)
    }

    private fun localTodayStartAsUtcMillis(nowMs: Long): Long {
        val local = Calendar.getInstance().apply { timeInMillis = nowMs }
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
        }
        return utc.timeInMillis
    }

    private fun normalizeMmsTimestampMs(rawDate: Long): Long {
        return if (rawDate in 1L..99_999_999_999L) rawDate * 1000L else rawDate
    }

    private fun resolveMmsCharset(charsetMibEnum: Int): Charset {
        return when (charsetMibEnum) {
            MIB_US_ASCII -> Charsets.US_ASCII
            MIB_UTF_8, 0 -> Charsets.UTF_8
            MIB_UTF_16 -> Charsets.UTF_16
            MIB_GBK, MIB_GB2312 -> runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)
            MIB_BIG5 -> runCatching { Charset.forName("Big5") }.getOrDefault(Charsets.UTF_8)
            else -> Charsets.UTF_8
        }
    }

    private fun decodeMmsSubject(rawSubject: String, charsetMibEnum: Int): String {
        if (rawSubject.isEmpty() || charsetMibEnum == 0 || charsetMibEnum == MIB_US_ASCII) {
            return rawSubject
        }
        val charset = resolveMmsCharset(charsetMibEnum)
        return try {
            String(rawSubject.toByteArray(Charsets.ISO_8859_1), charset).trim()
        } catch (_: Exception) {
            rawSubject
        }
    }

    private fun resolveAddressForThreadId(threadId: Long): String {
        if (threadId <= 0L) return ""
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS),
                "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.ADDRESS} IS NOT NULL",
                arrayOf(threadId.toString()),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val addr = HubDeduplicator.stripBidiMarks(cursor.getString(0))
                    if (addr.isNotEmpty()) return addr
                }
            }
        } catch (_: Exception) {
        }
        return ""
    }

    private fun queryMmsAddress(mmsId: Long, threadId: Long, isIncoming: Boolean): String {
        val uri = Uri.parse("content://mms/$mmsId/addr")
        val targetType = if (isIncoming) 137 else 151
        var fallbackAnyAddr = ""
        try {
            context.contentResolver.query(
                uri,
                arrayOf("address", "type"),
                null,
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val addr = HubDeduplicator.stripBidiMarks(c.getString(0))
                    if (addr.isEmpty() || addr.equals("insert-address-token", ignoreCase = true)) {
                        continue
                    }
                    val addrType = c.getInt(1)
                    if (addrType == targetType) {
                        return addr
                    }
                    if (fallbackAnyAddr.isEmpty()) {
                        fallbackAnyAddr = addr
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (fallbackAnyAddr.isNotEmpty()) return fallbackAnyAddr
        return if (threadId > 0L) resolveAddressForThreadId(threadId) else ""
    }

    private fun queryMmsTextAndMediaFlag(mmsId: Long): Pair<String, Boolean> {
        val uri = Uri.parse("content://mms/part")
        val textParts = ArrayList<String>(2)
        var hasMedia = false
        try {
            context.contentResolver.query(
                uri,
                arrayOf("_id", "ct", "_data", "text", "chset"),
                "mid = ?",
                arrayOf(mmsId.toString()),
                "_id ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val partId = c.getLong(0)
                    val ct = c.getString(1).orEmpty().trim().lowercase(Locale.ROOT)
                    if (ct.startsWith("text/plain")) {
                        val dataPath = c.getString(2)
                        val inlineText = c.getString(3).orEmpty().trim()
                        val chset = if (c.isNull(4)) MIB_UTF_8 else c.getInt(4)
                        val resolvedPartText = if (inlineText.isNotEmpty()) {
                            inlineText
                        } else if (!dataPath.isNullOrBlank() && partId > 0L) {
                            readMmsPartStreamText(partId, chset)
                        } else {
                            ""
                        }
                        if (resolvedPartText.isNotEmpty()) {
                            textParts.add(resolvedPartText)
                        }
                    } else if (ct.isNotEmpty() && !ct.startsWith("application/smil")) {
                        hasMedia = true
                    }
                }
            }
        } catch (_: Exception) {
        }
        return textParts.joinToString("\n").trim() to hasMedia
    }

    private fun readMmsPartStreamText(partId: Long, charsetMibEnum: Int): String {
        val partUri = Uri.parse("content://mms/part/$partId")
        return try {
            val bytes = context.contentResolver.openInputStream(partUri)?.use { it.readBytes() }
                ?: return ""
            if (bytes.isEmpty()) return ""
            String(bytes, resolveMmsCharset(charsetMibEnum)).trim()
        } catch (_: Exception) {
            ""
        }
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

    fun formatCallDurationOnly(callType: Int, durationSec: Long): String {
        if (durationSec <= 0L ||
            callType == CallLog.Calls.MISSED_TYPE ||
            callType == CallLog.Calls.REJECTED_TYPE ||
            callType == CallLog.Calls.BLOCKED_TYPE
        ) {
            return ""
        }
        return formatRawDuration(durationSec)
    }

    private fun formatRawDuration(durationSec: Long): String {
        if (durationSec <= 0L) return ""
        val min = durationSec / 60
        val sec = durationSec % 60
        return if (min > 0) {
            context.getString(R.string.hub_duration_min_sec, min, sec)
        } else {
            context.getString(R.string.hub_duration_sec, sec)
        }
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
        val dur = formatCallDurationOnly(callType, durationSec)
        return if (dur.isEmpty()) typeLabel else "$typeLabel • $dur"
    }

    fun clearContactCache() {
        phoneContactCache.evictAll()
        emailContactCache.evictAll()
    }

    companion object {
        private const val TAG = "HubProviderSync"
        private const val MAX_SMS_ROWS = 120
        private const val MAX_MMS_ROWS = 40
        private const val MAX_THREAD_BUBBLES = 80
        private const val MAX_CALL_ROWS = 100
        private const val MAX_VOICEMAIL_ROWS = 30
        private const val MAX_CALENDAR_EVENTS = 12
        const val ENTERPRISE_ID_OFFSET = 1_000_000_000L
        private const val CACHE_MISS_SENTINEL = "\u0000"
        private val MISS_CONTACT_INFO = ResolvedContactInfo(displayName = CACHE_MISS_SENTINEL)
        private const val FALLBACK_SMS_PACKAGE = "com.android.messaging"
        private const val FALLBACK_DIALER_PACKAGE = "com.android.dialer"

        private const val MIB_US_ASCII = 3
        private const val MIB_UTF_8 = 106
        private const val MIB_UTF_16 = 1015
        private const val MIB_GBK = 113
        private const val MIB_GB2312 = 2025
        private const val MIB_BIG5 = 2026

        private val DIRECT_TEL_URI_REGEX = Regex(
            "tel:([+0-9][0-9\\-.,;*#]{6,})",
            RegexOption.IGNORE_CASE,
        )
        private val INLINE_PIN_PHONE_REGEX = Regex(
            "(\\+?[0-9][0-9\\s\\-().]{6,}[0-9])\\s*[,;]{1,3}\\s*([0-9*#]{3,14})",
        )
        private val CONFERENCE_HINT_REGEX = Regex(
            "(dial[\\s-]*in|join\\s+by\\s+phone|conference|passcode|access\\s+code|meeting\\s+id|zoom|teams|webex|电话参会|拨号入会|会议号|参会密码)",
            RegexOption.IGNORE_CASE,
        )
        private val DIAL_PHONE_REGEX = Regex(
            "\\+?[0-9][0-9\\s\\-().]{6,}[0-9]",
        )
        private val CONFERENCE_PIN_REGEX = Regex(
            "(?:pin|passcode|access\\s*code|meeting\\s*id|code|ext\\.?|会议号|密码)\\s*[:#：]?\\s*([0-9\\s\\-]{3,14})#?",
            RegexOption.IGNORE_CASE,
        )
    }
}
