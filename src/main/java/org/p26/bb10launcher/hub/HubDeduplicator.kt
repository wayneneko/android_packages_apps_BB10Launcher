/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.Notification
import android.provider.CallLog
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.nativecore.SmartCodeKind
import org.p26.bb10launcher.nativecore.SmartCodeResult
import org.p26.bb10launcher.notification.BB10NotificationRouter
import java.util.Locale
import kotlin.math.abs

/**
 * Pure, deterministic classification, cross-source deduplication, and BB10 Conversation View
 * thread-collapsing engine for BlackBerry Hub.
 */
object HubDeduplicator {

    private const val DEDUP_WINDOW_MS = 180_000L // 3 minutes
    private val PHONE_TOKEN_REGEX = Regex("\\+?[0-9][0-9\\s\\-().]{5,}[0-9]")
    private val SUBJECT_PREFIX_REGEX = Regex(
        "^(?:(?:re|fw|fwd|答复|回复|转发)\\s*[:：]\\s*)+",
        RegexOption.IGNORE_CASE,
    )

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

    private val KNOWN_DOWNLOAD_PACKAGES = setOf(
        "com.android.providers.downloads",
        "com.android.providers.downloads.ui",
    )

    private val KNOWN_TRANSIENT_SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.inputmethod.latin",
        "com.android.captiveportallogin",
        "com.google.android.captiveportallogin",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.nfc",
        "com.android.mtp",
    )

    private val KNOWN_EMAIL_HINTS = listOf(
        "gmail", "email", "outlook", "k9", "thunderbird", "readdle.spark", "bluemail",
        "protonmail", "fairemail", "qqmail", "netease.mobimail", "netease.mail",
        "alimail", "foxmail", "mail189", "cj.peacock", "zoho.mail", "fastmail", "tutanota",
    )

    private val KNOWN_IM_PACKAGES_LOWER = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.tencent.wework",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "tw.nekomimi.nekogram",
        "uz.unnarsx.cherrygram",
        "org.aka.messenger",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.thoughtcrime.securesms",
        "com.discord",
        "com.slack",
        "jp.naver.line.android",
        "com.facebook.orca",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.larksuite.suite",
        "com.microsoft.teams",
        "im.vector.app",
        "chat.simplex.app",
        "network.loki.messenger",
    )

    private val KNOWN_SOCIAL_HINTS = listOf(
        "twitter", "instagram", "reddit", "weibo", "zhihu", "xingin.xhs", "bilibili", "mastodon", "threads",
    )

    private val KNOWN_CALENDAR_HINTS = listOf(
        "calendar", "etar", "agenda",
    )

    fun isBluetoothPackage(packageName: String): Boolean {
        return BB10NotificationRouter.isBluetoothPackage(packageName)
    }

    fun isDownloadPackage(packageName: String): Boolean {
        return packageName in KNOWN_DOWNLOAD_PACKAGES
    }

    fun classifyNotification(
        packageName: String,
        notificationCategory: String?,
        hasMessagingStyle: Boolean,
        isConversation: Boolean,
        title: String,
        body: String,
        defaultSmsPackage: String?,
        defaultDialerPackage: String?,
    ): HubCategory {
        val pkgLower = packageName.lowercase(Locale.ROOT)
        val combinedLower = "$title $body".lowercase(Locale.ROOT)

        if (isBluetoothPackage(packageName)) {
            return HubCategory.BLUETOOTH
        }

        if (isDownloadPackage(packageName) ||
            combinedLower.contains("下载完成") ||
            combinedLower.contains("download complete")
        ) {
            return HubCategory.DOWNLOAD
        }

        if (notificationCategory == Notification.CATEGORY_MISSED_CALL) {
            return HubCategory.MISSED_CALL
        }

        if (isDialerPackage(packageName, defaultDialerPackage) ||
            notificationCategory == Notification.CATEGORY_CALL
        ) {
            return if (combinedLower.contains("missed") || combinedLower.contains("未接")) {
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
            isConversation ||
            notificationCategory == Notification.CATEGORY_MESSAGE ||
            pkgLower in KNOWN_IM_PACKAGES_LOWER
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

    fun classifyPersistenceTier(
        packageName: String,
        category: HubCategory,
        isOngoing: Boolean,
        notificationCategory: String?,
    ): HubPersistenceTier {
        if (category == HubCategory.BLUETOOTH || category == HubCategory.DOWNLOAD) {
            return HubPersistenceTier.PERSIST_CONTENT
        }
        if (category == HubCategory.SMS ||
            category == HubCategory.MISSED_CALL ||
            category == HubCategory.CALL ||
            category == HubCategory.MESSAGE ||
            category == HubCategory.EMAIL
        ) {
            return HubPersistenceTier.PERSIST_CONVERSATION
        }
        if (packageName in KNOWN_TRANSIENT_SYSTEM_PACKAGES ||
            isOngoing ||
            notificationCategory == Notification.CATEGORY_STATUS ||
            notificationCategory == Notification.CATEGORY_SYSTEM
        ) {
            return HubPersistenceTier.EPHEMERAL_AUTO_REMOVE
        }
        return HubPersistenceTier.PERSIST_CONTENT
    }

    fun extractSmartCode(title: String, body: String): SmartCodeResult? {
        return BB10NotificationRouter.extractSmartCode(title, body)
    }

    fun extractOtpCode(title: String, body: String): String? {
        return BB10NotificationRouter.extractOtpCode(title, body)
    }

    fun isSmsPackage(packageName: String, defaultSmsPackage: String?): Boolean {
        return (!defaultSmsPackage.isNullOrBlank() && packageName == defaultSmsPackage) ||
            packageName in KNOWN_SMS_PACKAGES
    }

    fun isDialerPackage(packageName: String, defaultDialerPackage: String?): Boolean {
        return (!defaultDialerPackage.isNullOrBlank() && packageName == defaultDialerPackage) ||
            packageName in KNOWN_DIALER_PACKAGES
    }

    fun normalizePhoneDigits(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val digits = buildString(raw.length) {
            for (ch in raw) {
                if (ch in '0'..'9') append(ch)
            }
        }
        return if (digits.length >= 10) digits.substring(digits.length - 10) else digits
    }

    fun extractPhoneCandidates(vararg fields: String?): Set<String> {
        if (BB10NativeCore.isAvailable) {
            return BB10NativeCore.extractPhoneCandidates(fields.asList()).toHashSet()
        }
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
        val sb = StringBuilder(minOf(text.length, 64))
        var count = 0
        var started = false
        var pendingSpace = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                if (started) pendingSpace = true
                continue
            }
            if (pendingSpace) {
                if (count >= 64) break
                sb.append(' ')
                count++
                pendingSpace = false
            }
            if (count >= 64) break
            started = true
            sb.append(ch.lowercaseChar())
            count++
        }
        return sb.toString()
    }

    private fun titlesMatch(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        if (a.length >= 4 && b.length >= 4) {
            return a.contains(b) || b.contains(a)
        }
        return false
    }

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
            if (!item.isNativeMail && item.packageName in mutedPackages) return@filter false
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
            val smart = if (sms.otpCode != null) {
                SmartCodeResult(
                    kind = if (sms.isPickupCode) SmartCodeKind.PICKUP_CODE else SmartCodeKind.OTP,
                    code = sms.otpCode,
                )
            } else {
                extractSmartCode(sms.title, sms.fullBody.ifBlank { sms.body })
            }
            val otp = smart?.code
            val isPickup = smart?.kind == SmartCodeKind.PICKUP_CODE
            if (!sms.isIncoming) {
                val canDirectSms = sms.contactAddress?.isNotBlank() == true
                return@map if (otp != sms.otpCode || isPickup != sms.isPickupCode || sms.canInlineReply != canDirectSms) {
                    sms.copy(
                        canInlineReply = canDirectSms,
                        otpCode = otp,
                        isPickupCode = isPickup,
                    )
                } else {
                    sms
                }
            }

            val smsDigits = normalizePhoneDigits(sms.contactAddress)
            val smsTitleNorm = normalizeSnippet(sms.title)
            val smsBodyNorm = normalizeSnippet(sms.body)

            val linkedKeys = LinkedHashSet<String>()
            var bestReplyKey: String? = null
            var bestActive = false
            var matchedUnseen = false
            var matchedShortcut: String? = sms.conversationShortcutId

            for (notif in notifItems) {
                if (notif.id in consumedNotifIds) continue
                if (notif.isNativeMail) continue
                if (!isSmsPackage(notif.packageName, defaultSmsPackage) && notif.category != HubCategory.SMS) {
                    continue
                }
                if (abs(sms.timestampMs - notif.timestampMs) > DEDUP_WINDOW_MS) continue

                if (matchesSmsNotification(smsDigits, smsTitleNorm, smsBodyNorm, notif)) {
                    consumedNotifIds.add(notif.id)
                    if (notif.isUnseen) matchedUnseen = true
                    if (matchedShortcut.isNullOrEmpty() && !notif.conversationShortcutId.isNullOrEmpty()) {
                        matchedShortcut = notif.conversationShortcutId
                    }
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

            sms.copy(
                isActiveNotification = bestActive,
                isUnseen = sms.isUnseen || matchedUnseen,
                conversationShortcutId = matchedShortcut,
                sbnKey = bestReplyKey ?: linkedKeys.firstOrNull() ?: sms.sbnKey,
                linkedSbnKeys = linkedKeys,
                canInlineReply = bestReplyKey != null || sms.contactAddress?.isNotBlank() == true,
                replySbnKey = bestReplyKey,
                otpCode = otp,
                isPickupCode = isPickup,
            )
        }

        // 2. Fuse CallLog entries with matching Missed Call / Dialer notifications
        val callLinkedKeys = HashMap<String, LinkedHashSet<String>>()
        val callActiveFlags = HashMap<String, Boolean>()
        val callUnseenFlags = HashMap<String, Boolean>()

        for (call in callItems) {
            val callDigits = normalizePhoneDigits(call.contactAddress)
            val callTitleNorm = normalizeSnippet(call.title)
            for (notif in notifItems) {
                if (notif.id in consumedNotifIds || notif.isNativeMail) continue
                if (!isDialerNotification(notif, defaultDialerPackage)) continue
                if (abs(call.timestampMs - notif.timestampMs) > DEDUP_WINDOW_MS) continue

                if (matchesCallNotificationSpecific(callDigits, callTitleNorm, notif)) {
                    consumedNotifIds.add(notif.id)
                    if (notif.isUnseen) callUnseenFlags[call.id] = true
                    notif.sbnKey?.let { key ->
                        callLinkedKeys.getOrPut(call.id) { LinkedHashSet() }.add(key)
                        if (liveHandles.containsKey(key)) callActiveFlags[call.id] = true
                    }
                    break
                }
            }
        }

        for (notif in notifItems) {
            if (notif.id in consumedNotifIds || notif.isNativeMail) continue
            if (notif.category != HubCategory.MISSED_CALL) continue
            if (!isDialerNotification(notif, defaultDialerPackage)) continue
            if (extractPhoneCandidates(notif.title, notif.body, notif.subText).isNotEmpty()) continue

            val matchedCall = callItems.firstOrNull { call ->
                call.callType == CallLog.Calls.MISSED_TYPE &&
                    abs(call.timestampMs - notif.timestampMs) <= DEDUP_WINDOW_MS
            }
            if (matchedCall != null) {
                consumedNotifIds.add(notif.id)
                if (notif.isUnseen) callUnseenFlags[matchedCall.id] = true
                notif.sbnKey?.let { key ->
                    callLinkedKeys.getOrPut(matchedCall.id) { LinkedHashSet() }.add(key)
                    if (liveHandles.containsKey(key)) callActiveFlags[matchedCall.id] = true
                }
            }
        }

        val fusedCalls = callItems.map { call ->
            val keys = callLinkedKeys[call.id]
            val isMissed = call.callType == CallLog.Calls.MISSED_TYPE || call.isVoicemail
            if (keys.isNullOrEmpty()) {
                call.copy(isPriority = call.isPriority || isMissed)
            } else {
                call.copy(
                    isActiveNotification = callActiveFlags[call.id] == true,
                    isUnseen = call.isUnseen || callUnseenFlags[call.id] == true,
                    isPriority = call.isPriority || isMissed,
                    sbnKey = keys.firstOrNull(),
                    linkedSbnKeys = keys,
                )
            }
        }

        // 3. Remaining non-deduplicated notifications & native mail items
        val remainingNotifs = notifItems.mapNotNull { notif ->
            if (notif.id in consumedNotifIds) return@mapNotNull null
            if (notif.isNativeMail) {
                val smart = if (notif.otpCode != null) {
                    SmartCodeResult(
                        kind = if (notif.isPickupCode) SmartCodeKind.PICKUP_CODE else SmartCodeKind.OTP,
                        code = notif.otpCode,
                    )
                } else {
                    extractSmartCode(notif.title, notif.fullBody.ifBlank { notif.body })
                }
                return@mapNotNull notif.copy(
                    hasAttachments = notif.hasAttachments,
                    otpCode = smart?.code,
                    isPickupCode = smart?.kind == SmartCodeKind.PICKUP_CODE,
                )
            }
            val key = notif.sbnKey
            val handle = if (key != null) liveHandles[key] else null
            // Drop stale Tier-1 ephemeral system notifications whose live handle already disappeared
            if (notif.persistenceTier == HubPersistenceTier.EPHEMERAL_AUTO_REMOVE && handle == null) {
                return@mapNotNull null
            }
            val smart = if (notif.otpCode != null) {
                SmartCodeResult(
                    kind = if (notif.isPickupCode) SmartCodeKind.PICKUP_CODE else SmartCodeKind.OTP,
                    code = notif.otpCode,
                )
            } else {
                extractSmartCode(notif.title, notif.fullBody.ifBlank { notif.body })
            }
            val otp = smart?.code
            val isPickup = smart?.kind == SmartCodeKind.PICKUP_CODE
            val hasBtOrDlAttachment = notif.category == HubCategory.BLUETOOTH ||
                notif.category == HubCategory.DOWNLOAD
            notif.copy(
                isActiveNotification = handle != null,
                canInlineReply = handle?.replyAction != null,
                replySbnKey = if (handle?.replyAction != null) key else null,
                quickActions = handle?.quickActions ?: emptyList(),
                otpCode = otp,
                isPickupCode = isPickup,
                hasAttachments = notif.hasAttachments || hasBtOrDlAttachment,
            )
        }

        return (remainingNotifs + fusedSms + fusedCalls)
            .sortedByDescending { it.timestampMs }
    }

    /**
     * Collapses multi-message threads into a single representative newest row with [HubItem.threadCount]
     * and [HubItem.groupedItemIds] when BB10 Conversation View (`hubConversationView`) is enabled.
     */
    fun collapseConversations(items: List<HubItem>): List<HubItem> {
        if (items.size <= 1) return items

        val groups = LinkedHashMap<String, MutableList<HubItem>>(items.size)
        for (item in items) {
            val key = computeConversationThreadKey(item)
            groups.getOrPut(key) { ArrayList(2) }.add(item)
        }

        val collapsed = ArrayList<HubItem>(groups.size)
        for ((threadKey, group) in groups) {
            if (group.size == 1) {
                val single = group[0]
                collapsed.add(
                    if (single.threadKey.isEmpty()) single.copy(threadKey = threadKey) else single,
                )
                continue
            }
            // Items are already sorted newest-first
            val newest = group[0]
            val allRead = group.all { it.isRead }
            val anyUnseen = group.any { !it.isRead && it.isUnseen }
            val anyMarkedUnread = group.any { !it.isRead && it.userMarkedUnread }
            val anyFlagged = group.any { it.isFlagged }
            val anyPriority = group.any { it.isPriority }
            val anyAttachments = group.any { it.hasAttachments }
            val allFiled = group.all { it.isFiled }
            val mergedSbnKeys = LinkedHashSet<String>()
            val mergedItemIds = ArrayList<String>(group.size)
            var bestReplyKey: String? = newest.replySbnKey
            var anyActive = false

            for (member in group) {
                mergedItemIds.add(member.id)
                mergedSbnKeys.addAll(member.allSbnKeys())
                if (member.isActiveNotification) anyActive = true
                if (bestReplyKey == null && member.replySbnKey != null) {
                    bestReplyKey = member.replySbnKey
                }
            }

            collapsed.add(
                newest.copy(
                    isRead = allRead,
                    isUnseen = anyUnseen,
                    userMarkedUnread = anyMarkedUnread,
                    isFlagged = anyFlagged,
                    isPriority = anyPriority,
                    isFiled = allFiled,
                    hasAttachments = anyAttachments,
                    isActiveNotification = anyActive,
                    linkedSbnKeys = mergedSbnKeys,
                    replySbnKey = bestReplyKey,
                    canInlineReply = newest.canInlineReply || bestReplyKey != null,
                    threadCount = group.size,
                    threadKey = threadKey,
                    groupedItemIds = mergedItemIds,
                ),
            )
        }
        return collapsed
    }

    private fun computeConversationThreadKey(item: HubItem): String {
        if (item.threadKey.isNotBlank()) return item.threadKey

        return when (item.source) {
            HubSource.SMS, HubSource.MMS -> {
                if (item.threadId > 0L) {
                    "sms_t:${item.threadId}"
                } else {
                    val digits = normalizePhoneDigits(item.contactAddress)
                    if (digits.length >= 7) "sms_p:$digits" else "single:${item.id}"
                }
            }
            HubSource.CALL -> "single:${item.id}"
            HubSource.NOTIFICATION -> {
                if (item.isNativeMail) {
                    val accountPart = extractMailAccountId(item.id)
                    val subjectCandidate = item.fullBody.lineSequence().firstOrNull()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() && !it.equals("(No Subject)", ignoreCase = true) }
                        ?: item.body.substringBefore(" — ").trim()
                    val normSubject = normalizeMailSubject(subjectCandidate)
                    if (normSubject.length >= 3) {
                        "mail_t:$accountPart:$normSubject"
                    } else {
                        "single:${item.id}"
                    }
                } else if (item.persistenceTier == HubPersistenceTier.PERSIST_CONVERSATION &&
                    (item.category == HubCategory.MESSAGE ||
                        item.category == HubCategory.EMAIL ||
                        item.category == HubCategory.SMS)
                ) {
                    val sc = item.conversationShortcutId
                    if (!sc.isNullOrBlank()) {
                        "notif_sc:${item.packageName}#${item.userId}:$sc"
                    } else {
                        val normTitle = item.title.trim().lowercase(Locale.ROOT)
                        if (normTitle.isNotEmpty()) {
                            "notif_c:${item.packageName}#${item.userId}:$normTitle"
                        } else {
                            "single:${item.id}"
                        }
                    }
                } else {
                    "single:${item.id}"
                }
            }
        }
    }

    private fun extractMailAccountId(id: String): String {
        if (!id.startsWith("mail:")) return "0"
        val rest = id.substring(5)
        val colon = rest.indexOf(':')
        return if (colon > 0) rest.substring(0, colon) else "0"
    }

    private fun normalizeMailSubject(raw: String): String {
        return raw.trim()
            .replace(SUBJECT_PREFIX_REGEX, "")
            .trim()
            .lowercase(Locale.ROOT)
            .take(72)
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
