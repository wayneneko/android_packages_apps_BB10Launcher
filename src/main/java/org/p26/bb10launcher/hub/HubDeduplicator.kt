/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.Notification
import android.provider.CallLog
import java.util.Locale
import kotlin.math.abs

/**
 * Pure, deterministic classification and cross-source deduplication engine for BlackBerry Hub.
 *
 * Eliminates duplicate entries when an incoming SMS or missed call produces BOTH a system
 * ContentProvider row (Telephony.Sms / CallLog.Calls) and a status-bar notification, while
 * carrying forward the live notification's `sbnKey` and `RemoteInput` quick-reply capability onto
 * the unified incoming provider row.
 */
object HubDeduplicator {

    private const val DEDUP_WINDOW_MS = 180_000L // 3 minutes
    private val PHONE_TOKEN_REGEX = Regex("\\+?[0-9][0-9\\s\\-().]{5,}[0-9]")

    private val KNOWN_SMS_PACKAGES = setOf(
        "com.android.messaging",
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.moez.QKSMS",
        "dev.octoshrimpy.quik",
        "com.simplemobiletools.smsmessenger",
        "org.fossify.messages",
        "com.samsung.android.messaging",
    )

    private val KNOWN_DIALER_PACKAGES = setOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.server.telecom",
        "com.android.phone",
        "com.android.incallui",
        "org.fossify.phone",
    )

    private val KNOWN_EMAIL_HINTS = listOf(
        "gmail", "email", "outlook", "k9", "thunderbird", "readdle.spark", "bluemail", "protonmail", "fairemail", "qqmail",
    )

    private val KNOWN_IM_PACKAGES = setOf(
        "com.tencent.mm",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.thoughtcrime.securesms",
        "com.discord",
        "com.Slack",
        "jp.naver.line.android",
        "com.facebook.orca",
        "com.tencent.mobileqq",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.microsoft.teams",
        "im.vector.app",
    )

    private val KNOWN_SOCIAL_HINTS = listOf(
        "twitter", "instagram", "reddit", "weibo", "zhihu", "xingin.xhs", "bilibili", "mastodon", "threads",
    )

    private val KNOWN_CALENDAR_HINTS = listOf(
        "calendar", "etar", "agenda",
    )

    fun classifyNotification(
        packageName: String,
        notificationCategory: String?,
        hasMessagingStyle: Boolean,
        title: String,
        body: String,
        defaultSmsPackage: String?,
        defaultDialerPackage: String?,
    ): HubCategory {
        val pkgLower = packageName.lowercase(Locale.ROOT)

        // Check Dialer / Call and SMS before generic substring heuristics (avoids voicemail -> email)
        if (notificationCategory == Notification.CATEGORY_MISSED_CALL) {
            return HubCategory.MISSED_CALL
        }

        if (isDialerPackage(packageName, defaultDialerPackage) ||
            notificationCategory == Notification.CATEGORY_CALL
        ) {
            val combined = "$title $body".lowercase(Locale.ROOT)
            return if (combined.contains("missed") || combined.contains("未接")) {
                HubCategory.MISSED_CALL
            } else {
                HubCategory.CALL
            }
        }

        if (isSmsPackage(packageName, defaultSmsPackage)) {
            return HubCategory.SMS
        }

        if (notificationCategory == Notification.CATEGORY_EMAIL ||
            KNOWN_EMAIL_HINTS.any { pkgLower.contains(it) }
        ) {
            return HubCategory.EMAIL
        }

        if (notificationCategory == Notification.CATEGORY_EVENT ||
            notificationCategory == Notification.CATEGORY_REMINDER ||
            KNOWN_CALENDAR_HINTS.any { pkgLower.contains(it) }
        ) {
            return HubCategory.CALENDAR
        }

        if (hasMessagingStyle ||
            notificationCategory == Notification.CATEGORY_MESSAGE ||
            packageName in KNOWN_IM_PACKAGES
        ) {
            return HubCategory.MESSAGE
        }

        if (notificationCategory == Notification.CATEGORY_SOCIAL ||
            KNOWN_SOCIAL_HINTS.any { pkgLower.contains(it) }
        ) {
            return HubCategory.SOCIAL
        }

        return HubCategory.SYSTEM
    }

    fun isSmsPackage(packageName: String, defaultSmsPackage: String?): Boolean {
        return (!defaultSmsPackage.isNullOrBlank() && packageName == defaultSmsPackage) ||
            packageName in KNOWN_SMS_PACKAGES
    }

    fun isDialerPackage(packageName: String, defaultDialerPackage: String?): Boolean {
        return (!defaultDialerPackage.isNullOrBlank() && packageName == defaultDialerPackage) ||
            packageName in KNOWN_DIALER_PACKAGES
    }

    /**
     * Normalizes a single phone number into its trailing digits (up to 10 digits).
     */
    fun normalizePhoneDigits(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val digits = buildString(raw.length) {
            for (ch in raw) {
                if (ch in '0'..'9') append(ch)
            }
        }
        return if (digits.length >= 10) digits.substring(digits.length - 10) else digits
    }

    /**
     * Extracts distinct normalized phone-number candidates from free text so OTP codes,
     * timestamps, or counts in other parts of a notification never shift phone digits.
     */
    fun extractPhoneCandidates(vararg fields: String?): Set<String> {
        val candidates = HashSet<String>()
        for (field in fields) {
            if (field.isNullOrBlank()) continue
            val direct = normalizePhoneDigits(field)
            if (direct.length in 7..10 && field.all { it in '0'..'9' || it in "+- ()\t" }) {
                candidates.add(direct)
            }
            for (match in PHONE_TOKEN_REGEX.findAll(field)) {
                val norm = normalizePhoneDigits(match.value)
                if (norm.length >= 7) {
                    candidates.add(norm)
                }
            }
        }
        return candidates
    }

    private fun normalizeSnippet(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return text.trim()
            .replace(Regex("\\s+"), " ")
            .lowercase(Locale.ROOT)
            .take(64)
    }

    private fun titlesMatch(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        // Require >= 4 chars before substring matching so "Al"/"Li" won't match "Alice"/"Lisa"
        if (a.length >= 4 && b.length >= 4) {
            return a.contains(b) || b.contains(a)
        }
        return false
    }

    /**
     * Tests whether a newly synced provider row matches a recently deleted SMS/dialer
     * notification fingerprint (closes the 350ms ContentObserver debounce resurrection race).
     */
    fun matchesDeletedFingerprint(
        providerItem: HubItem,
        deletedTitle: String,
        deletedBody: String,
        deletedSubText: String,
        deletedTimestampMs: Long,
        deletedCategory: HubCategory,
    ): Boolean {
        if (abs(providerItem.timestampMs - deletedTimestampMs) > DEDUP_WINDOW_MS) return false
        val fakeNotif = HubItem(
            id = "",
            source = HubSource.NOTIFICATION,
            category = deletedCategory,
            packageName = providerItem.packageName,
            appName = providerItem.appName,
            userId = providerItem.userId,
            title = deletedTitle,
            body = deletedBody,
            subText = deletedSubText,
            timestampMs = deletedTimestampMs,
            isRead = true,
            isActiveNotification = false,
        )
        return when (providerItem.source) {
            HubSource.SMS, HubSource.MMS -> {
                if (!providerItem.isIncoming) return false
                matchesSmsNotification(
                    normalizePhoneDigits(providerItem.contactAddress),
                    normalizeSnippet(providerItem.title),
                    normalizeSnippet(providerItem.body),
                    fakeNotif,
                )
            }
            HubSource.CALL -> {
                matchesCallNotificationSpecific(
                    normalizePhoneDigits(providerItem.contactAddress),
                    normalizeSnippet(providerItem.title),
                    fakeNotif,
                )
            }
            HubSource.NOTIFICATION -> false
        }
    }

    /**
     * Merges cross-source duplicates between Notifications and SMS/MMS/CallLog records,
     * filters disabled sources & muted packages, attaches live [LiveNotificationHandle] metadata,
     * and returns the unified timeline sorted newest-first.
     */
    fun fuseAndDeduplicate(
        rawItems: List<HubItem>,
        liveHandles: Map<String, LiveNotificationHandle>,
        mutedPackages: Set<String>,
        includeSms: Boolean,
        includeCalls: Boolean,
        defaultSmsPackage: String?,
        defaultDialerPackage: String?,
    ): List<HubItem> {
        val visible = rawItems.filter { item ->
            if (item.packageName in mutedPackages) return@filter false
            when (item.source) {
                HubSource.SMS, HubSource.MMS -> includeSms
                HubSource.CALL -> includeCalls
                HubSource.NOTIFICATION -> true
            }
        }

        val smsItems = mutableListOf<HubItem>()
        val callItems = mutableListOf<HubItem>()
        val notifItems = mutableListOf<HubItem>()

        for (item in visible) {
            when (item.source) {
                HubSource.SMS, HubSource.MMS -> smsItems.add(item)
                HubSource.CALL -> callItems.add(item)
                HubSource.NOTIFICATION -> notifItems.add(item)
            }
        }

        val consumedNotifIds = HashSet<String>()

        // 1. Fuse INCOMING SMS/MMS provider entries with matching SMS notifications
        val fusedSms = smsItems.map { sms ->
            if (!sms.isIncoming) return@map sms

            val smsDigits = normalizePhoneDigits(sms.contactAddress)
            val smsTitleNorm = normalizeSnippet(sms.title)
            val smsBodyNorm = normalizeSnippet(sms.body)

            val linkedKeys = LinkedHashSet<String>()
            var bestReplyKey: String? = null
            var bestActive = false

            for (notif in notifItems) {
                if (notif.id in consumedNotifIds) continue
                if (!isSmsPackage(notif.packageName, defaultSmsPackage) && notif.category != HubCategory.SMS) {
                    continue
                }
                if (abs(sms.timestampMs - notif.timestampMs) > DEDUP_WINDOW_MS) continue

                if (matchesSmsNotification(smsDigits, smsTitleNorm, smsBodyNorm, notif)) {
                    consumedNotifIds.add(notif.id)
                    notif.sbnKey?.let { key ->
                        linkedKeys.add(key)
                        val handle = liveHandles[key]
                        if (handle != null) {
                            bestActive = true
                            if (handle.replyAction != null && bestReplyKey == null) {
                                bestReplyKey = key
                            }
                        }
                    }
                    break
                }
            }

            if (linkedKeys.isEmpty()) {
                sms
            } else {
                sms.copy(
                    isActiveNotification = bestActive,
                    sbnKey = bestReplyKey ?: linkedKeys.firstOrNull(),
                    linkedSbnKeys = linkedKeys,
                    canInlineReply = bestReplyKey != null,
                    replySbnKey = bestReplyKey,
                )
            }
        }

        // 2. Fuse CallLog entries with matching Missed Call / Dialer notifications (2-pass: exact first, then generic summary)
        val callLinkedKeys = HashMap<String, LinkedHashSet<String>>()
        val callActiveFlags = HashMap<String, Boolean>()

        // Pass 2a: Exact phone number / caller name match (1 notification per call)
        for (call in callItems) {
            val callDigits = normalizePhoneDigits(call.contactAddress)
            val callTitleNorm = normalizeSnippet(call.title)
            for (notif in notifItems) {
                if (notif.id in consumedNotifIds) continue
                if (!isDialerNotification(notif, defaultDialerPackage)) continue
                if (abs(call.timestampMs - notif.timestampMs) > DEDUP_WINDOW_MS) continue

                if (matchesCallNotificationSpecific(callDigits, callTitleNorm, notif)) {
                    consumedNotifIds.add(notif.id)
                    notif.sbnKey?.let { key ->
                        callLinkedKeys.getOrPut(call.id) { LinkedHashSet() }.add(key)
                        if (liveHandles.containsKey(key)) callActiveFlags[call.id] = true
                    }
                    break
                }
            }
        }

        // Pass 2b: Generic multi-missed-call summary notification (no specific phone number) attached to newest missed call
        for (notif in notifItems) {
            if (notif.id in consumedNotifIds) continue
            if (notif.category != HubCategory.MISSED_CALL) continue
            if (!isDialerNotification(notif, defaultDialerPackage)) continue
            if (extractPhoneCandidates(notif.title, notif.body, notif.subText).isNotEmpty()) continue

            val matchedCall = callItems.firstOrNull { call ->
                call.callType == CallLog.Calls.MISSED_TYPE &&
                    abs(call.timestampMs - notif.timestampMs) <= DEDUP_WINDOW_MS
            }
            if (matchedCall != null) {
                consumedNotifIds.add(notif.id)
                notif.sbnKey?.let { key ->
                    callLinkedKeys.getOrPut(matchedCall.id) { LinkedHashSet() }.add(key)
                    if (liveHandles.containsKey(key)) callActiveFlags[matchedCall.id] = true
                }
            }
        }

        val fusedCalls = callItems.map { call ->
            val keys = callLinkedKeys[call.id]
            if (keys.isNullOrEmpty()) {
                call
            } else {
                call.copy(
                    isActiveNotification = callActiveFlags[call.id] == true,
                    sbnKey = keys.firstOrNull(),
                    linkedSbnKeys = keys,
                )
            }
        }

        // 3. Remaining non-deduplicated notifications enriched with live handle capabilities
        val remainingNotifs = notifItems.mapNotNull { notif ->
            if (notif.id in consumedNotifIds) return@mapNotNull null
            val key = notif.sbnKey
            val handle = if (key != null) liveHandles[key] else null
            notif.copy(
                isActiveNotification = handle != null,
                canInlineReply = handle?.replyAction != null,
                replySbnKey = if (handle?.replyAction != null) key else null,
            )
        }

        return (remainingNotifs + fusedSms + fusedCalls)
            .sortedByDescending { it.timestampMs }
    }

    private fun isDialerNotification(notif: HubItem, defaultDialerPackage: String?): Boolean {
        return isDialerPackage(notif.packageName, defaultDialerPackage) ||
            notif.category == HubCategory.MISSED_CALL ||
            notif.category == HubCategory.CALL
    }

    private fun matchesSmsNotification(
        smsDigits: String,
        smsTitleNorm: String,
        smsBodyNorm: String,
        notif: HubItem,
    ): Boolean {
        val notifTitleNorm = normalizeSnippet(notif.title)
        val notifBodyNorm = normalizeSnippet(notif.body)
        val notifPhoneCandidates = extractPhoneCandidates(notif.title, notif.subText, notif.body)

        if (smsDigits.length >= 7 && smsDigits in notifPhoneCandidates) {
            return true
        }
        if (smsBodyNorm.length >= 4 &&
            notifBodyNorm.isNotEmpty() &&
            (notifBodyNorm.contains(smsBodyNorm) || smsBodyNorm.contains(notifBodyNorm))
        ) {
            return true
        }
        if (titlesMatch(smsTitleNorm, notifTitleNorm)) {
            return true
        }
        return false
    }

    private fun matchesCallNotificationSpecific(
        callDigits: String,
        callTitleNorm: String,
        notif: HubItem,
    ): Boolean {
        val notifTitleNorm = normalizeSnippet(notif.title)
        val notifBodyNorm = normalizeSnippet(notif.body)
        val notifPhoneCandidates = extractPhoneCandidates(notif.title, notif.body, notif.subText)

        if (callDigits.length >= 7 && callDigits in notifPhoneCandidates) {
            return true
        }
        if (titlesMatch(callTitleNorm, notifTitleNorm) ||
            (callTitleNorm.length >= 4 && notifBodyNorm.contains(callTitleNorm))
        ) {
            return true
        }
        return false
    }
}
