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

    /**
     * Strips invisible Unicode Bidi directional formatting marks (`LRM`, `RLM`, `LRE..PDF`,
     * `LRI..PDI`, `BOM`) commonly wrapped around phone numbers by Android `BidiFormatter`.
     */
    fun stripBidiMarks(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return buildString(raw.length) {
            for (ch in raw) {
                when (ch) {
                    '\u200E', '\u200F',
                    '\u202A', '\u202B', '\u202C', '\u202D', '\u202E',
                    '\u2066', '\u2067', '\u2068', '\u2069',
                    '\uFEFF',
                    -> Unit
                    else -> append(ch)
                }
            }
        }.trim()
    }

    /**
     * Extracts a dialable phone number or numeric carrier/service shortcode (`10086`, `95555`,
     * `1069...`, `+86 138...`) ONLY when [raw] consists strictly of digits and phone formatting
     * characters — NEVER matches a contact display name (`张三`, `Alice`, `Bank Alert`).
     */
    fun extractStrictPhoneOrShortcodeAddress(raw: String?): String? {
        val cleaned = stripBidiMarks(raw)
        if (cleaned.isEmpty() || cleaned.contains('@')) return null
        var hasLeadingPlus = false
        val digits = StringBuilder(cleaned.length)
        for (i in cleaned.indices) {
            val ch = cleaned[i]
            when {
                ch in '0'..'9' -> digits.append(ch)
                ch == '+' && i == 0 && digits.isEmpty() -> hasLeadingPlus = true
                ch == ' ' || ch == '-' || ch == '(' || ch == ')' || ch == '.' ||
                    ch == '\t' || ch == '\u00A0' -> Unit
                else -> return null
            }
        }
        if (digits.length !in 3..20) return null
        return if (hasLeadingPlus) "+$digits" else digits.toString()
    }

    /**
     * True iff [raw] is a raw phone number, numeric/alphanumeric sender shortcode, or email
     * address — NEVER a human contact display name.
     */
    fun isRawAddressNotDisplayName(raw: String?): Boolean {
        val cleaned = stripBidiMarks(raw)
        if (cleaned.isEmpty()) return false
        if (cleaned.contains('@') && !cleaned.contains(' ')) return true
        if (extractStrictPhoneOrShortcodeAddress(cleaned) != null) return true
        return false
    }

    private fun stripCountryPrefixDigits(cleanRaw: String, digits: String): String {
        if ((cleanRaw.startsWith("+86") || cleanRaw.startsWith("0086")) &&
            digits.startsWith("86") &&
            digits.length >= 7
        ) {
            return digits.substring(2)
        }
        if (digits.startsWith("86") && digits.length == 13 && digits[2] == '1') {
            return digits.substring(2)
        }
        if ((cleanRaw.startsWith("+1") || cleanRaw.startsWith("001")) &&
            digits.startsWith("1") &&
            digits.length == 11
        ) {
            return digits.substring(1)
        }
        return digits
    }

    fun normalizePhoneKey(raw: String?): String {
        val cleaned = stripBidiMarks(raw)
        if (cleaned.isEmpty()) return ""
        val digits = cleaned.filter { it in '0'..'9' }
        if (digits.isEmpty()) return cleaned.lowercase(Locale.ROOT)
        val core = stripCountryPrefixDigits(cleaned, digits)
        if (core.startsWith("106") && core.length >= 7) {
            return core
        }
        return if (core.length >= 10) core.substring(core.length - 10) else core
    }

    /**
     * Compares two phone/shortcode/sender addresses across international prefixes (`+86` vs local),
     * formatting spaces/hyphens, 3..6 digit carrier shortcodes (`10086`), and `1069...` gateways.
     */
    fun phoneAddressesMatch(a: String?, b: String?): Boolean {
        val cleanA = stripBidiMarks(a)
        val cleanB = stripBidiMarks(b)
        if (cleanA.isEmpty() || cleanB.isEmpty()) return false
        if (cleanA.equals(cleanB, ignoreCase = true)) return true

        val digitsA = cleanA.filter { it in '0'..'9' }
        val digitsB = cleanB.filter { it in '0'..'9' }
        if (digitsA.isEmpty() || digitsB.isEmpty()) return false

        val coreA = stripCountryPrefixDigits(cleanA, digitsA)
        val coreB = stripCountryPrefixDigits(cleanB, digitsB)
        if (coreA == coreB && coreA.length >= 3) {
            if (coreA.length < 7 && (cleanA.any { it.isLetter() } || cleanB.any { it.isLetter() })) {
                return false
            }
            return true
        }
        if (coreA.length >= 7 && coreB.length >= 7) {
            // Distinct 106* service gateway codes belong to different senders unless identical
            if (coreA.startsWith("106") && coreB.startsWith("106")) {
                return coreA == coreB
            }
            val cmpLen = minOf(coreA.length, coreB.length).coerceIn(7, 10)
            return coreA.takeLast(cmpLen) == coreB.takeLast(cmpLen)
        }
        return false
    }

    fun extractPhoneCandidates(vararg fields: String?): Set<String> {
        val cleanedFields = fields.map { stripBidiMarks(it).takeIf { s -> s.isNotEmpty() } }
        val candidates = if (BB10NativeCore.isAvailable) {
            BB10NativeCore.extractPhoneCandidates(cleanedFields).toHashSet()
        } else {
            HashSet<String>().also { set ->
                for (field in cleanedFields) {
                    if (field.isNullOrBlank()) continue
                    val direct = normalizePhoneDigits(field)
                    if (direct.length in 7..10 && field.all { it in '0'..'9' || it in "+- ()\t" }) {
                        set.add(direct)
                    }
                    for (match in PHONE_TOKEN_REGEX.findAll(field)) {
                        val norm = normalizePhoneDigits(match.value)
                        if (norm.length >= 7) {
                            set.add(norm)
                        }
                    }
                }
            }
        }
        for (field in cleanedFields) {
            val strict = extractStrictPhoneOrShortcodeAddress(field) ?: continue
            val normKey = normalizePhoneKey(strict)
            if (normKey.length >= 3) {
                candidates.add(normKey)
            }
            val normDigits = normalizePhoneDigits(strict)
            if (normDigits.length >= 3) {
                candidates.add(normDigits)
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
                    providerItem.contactAddress,
                    normalizePhoneDigits(providerItem.contactAddress),
                    normalizeSnippet(providerItem.title),
                    normalizeSnippet(providerItem.fullBody.ifBlank { providerItem.body }),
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
            val cleanedSmsAddr = stripBidiMarks(sms.contactAddress).takeIf { it.isNotEmpty() }
            val ensuredFullBody = sms.fullBody.ifBlank { sms.body }
            val smart = if (sms.otpCode != null) {
                SmartCodeResult(
                    kind = if (sms.isPickupCode) SmartCodeKind.PICKUP_CODE else SmartCodeKind.OTP,
                    code = sms.otpCode,
                )
            } else {
                extractSmartCode(sms.title, ensuredFullBody)
            }
            val otp = smart?.code
            val isPickup = smart?.kind == SmartCodeKind.PICKUP_CODE
            if (!sms.isIncoming) {
                val canDirectSms = !cleanedSmsAddr.isNullOrBlank()
                return@map if (otp != sms.otpCode ||
                    isPickup != sms.isPickupCode ||
                    sms.canInlineReply != canDirectSms ||
                    cleanedSmsAddr != sms.contactAddress ||
                    ensuredFullBody != sms.fullBody
                ) {
                    sms.copy(
                        fullBody = ensuredFullBody,
                        contactAddress = cleanedSmsAddr,
                        canInlineReply = canDirectSms,
                        otpCode = otp,
                        isPickupCode = isPickup,
                    )
                } else {
                    sms
                }
            }

            val smsDigits = normalizePhoneDigits(cleanedSmsAddr)
            val smsTitleNorm = normalizeSnippet(sms.title)
            val smsBodyNorm = normalizeSnippet(ensuredFullBody)

            val linkedKeys = LinkedHashSet<String>()
            var bestReplyKey: String? = null
            var bestActive = false
            var matchedUnseen = false
            var matchedShortcut: String? = sms.conversationShortcutId
            var mergedAddr: String? = cleanedSmsAddr
            var mergedThreadId: Long = sms.threadId
            var mergedBody: String = sms.body
            var mergedFullBody: String = ensuredFullBody
            var mergedContext: String = sms.conversationContext

            for (notif in notifItems) {
                if (notif.id in consumedNotifIds) continue
                if (notif.isNativeMail) continue
                if (!isSmsPackage(notif.packageName, defaultSmsPackage) && notif.category != HubCategory.SMS) {
                    continue
                }
                if (abs(sms.timestampMs - notif.timestampMs) > DEDUP_WINDOW_MS) continue

                if (matchesSmsNotification(cleanedSmsAddr, smsDigits, smsTitleNorm, smsBodyNorm, notif)) {
                    consumedNotifIds.add(notif.id)
                    if (notif.isUnseen) matchedUnseen = true
                    if (matchedShortcut.isNullOrEmpty() && !notif.conversationShortcutId.isNullOrEmpty()) {
                        matchedShortcut = notif.conversationShortcutId
                    }
                    if (mergedAddr.isNullOrBlank()) {
                        mergedAddr = extractRawSmsAddressFromNotif(notif)
                    }
                    if (mergedThreadId <= 0L && notif.threadId > 0L) {
                        mergedThreadId = notif.threadId
                    }
                    val notifFull = notif.fullBody.ifBlank { notif.body }
                    if (mergedFullBody.isBlank() && notifFull.isNotBlank()) {
                        mergedFullBody = notifFull
                    }
                    if (mergedBody.isBlank() && notif.body.isNotBlank()) {
                        mergedBody = notif.body
                    }
                    if (mergedContext.isBlank() && notif.conversationContext.isNotBlank()) {
                        mergedContext = notif.conversationContext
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

            val refreshedSmart = if (otp != null) {
                SmartCodeResult(
                    kind = if (isPickup) SmartCodeKind.PICKUP_CODE else SmartCodeKind.OTP,
                    code = otp,
                )
            } else if (mergedFullBody != ensuredFullBody) {
                extractSmartCode(sms.title, mergedFullBody)
            } else {
                null
            }

            sms.copy(
                body = mergedBody,
                fullBody = mergedFullBody.ifBlank { mergedBody },
                isActiveNotification = bestActive,
                isUnseen = sms.isUnseen || matchedUnseen,
                conversationShortcutId = matchedShortcut,
                sbnKey = bestReplyKey ?: linkedKeys.firstOrNull() ?: sms.sbnKey,
                linkedSbnKeys = linkedKeys,
                contactAddress = mergedAddr,
                threadId = mergedThreadId,
                conversationContext = mergedContext,
                canInlineReply = bestReplyKey != null || !mergedAddr.isNullOrBlank(),
                replySbnKey = bestReplyKey,
                otpCode = refreshedSmart?.code,
                isPickupCode = refreshedSmart?.kind == SmartCodeKind.PICKUP_CODE,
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

            val isSmsNotif = notif.category == HubCategory.SMS ||
                isSmsPackage(notif.packageName, defaultSmsPackage)
            var resolvedContactAddr = notif.contactAddress?.let(::stripBidiMarks)?.takeIf {
                if (isSmsNotif) isRawAddressNotDisplayName(it) else it.isNotEmpty()
            }
            var resolvedThreadId = notif.threadId
            if (isSmsNotif) {
                if (resolvedContactAddr.isNullOrBlank()) {
                    resolvedContactAddr = extractRawSmsAddressFromNotif(notif)
                }
                if (resolvedThreadId <= 0L || resolvedContactAddr.isNullOrBlank()) {
                    val peerSms = findConversationPeerSms(notif, resolvedContactAddr, fusedSms)
                    if (peerSms != null) {
                        if (resolvedThreadId <= 0L && peerSms.threadId > 0L) {
                            resolvedThreadId = peerSms.threadId
                        }
                        if (resolvedContactAddr.isNullOrBlank() && !peerSms.contactAddress.isNullOrBlank()) {
                            resolvedContactAddr = peerSms.contactAddress
                        }
                    }
                }
            }
            val resolvedFullBody = notif.fullBody.ifBlank { notif.body }

            notif.copy(
                fullBody = resolvedFullBody,
                isActiveNotification = handle != null,
                contactAddress = resolvedContactAddr,
                threadId = resolvedThreadId,
                canInlineReply = handle?.replyAction != null ||
                    (notif.category == HubCategory.SMS && !resolvedContactAddr.isNullOrBlank()),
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
            var bestThreadId: Long = newest.threadId
            var bestContactAddr: String? = newest.contactAddress?.takeIf { it.isNotBlank() }

            for (member in group) {
                mergedItemIds.add(member.id)
                mergedSbnKeys.addAll(member.allSbnKeys())
                if (member.isActiveNotification) anyActive = true
                if (bestReplyKey == null && member.replySbnKey != null) {
                    bestReplyKey = member.replySbnKey
                }
                if (bestThreadId <= 0L && member.threadId > 0L) {
                    bestThreadId = member.threadId
                }
                if (bestContactAddr.isNullOrBlank() && !member.contactAddress.isNullOrBlank()) {
                    bestContactAddr = member.contactAddress
                }
            }

            val isSmsFamily = newest.source == HubSource.SMS ||
                newest.source == HubSource.MMS ||
                newest.category == HubCategory.SMS

            collapsed.add(
                newest.copy(
                    fullBody = newest.fullBody.ifBlank { newest.body },
                    isRead = allRead,
                    isUnseen = anyUnseen,
                    userMarkedUnread = anyMarkedUnread,
                    isFlagged = anyFlagged,
                    isPriority = anyPriority,
                    isFiled = allFiled,
                    hasAttachments = anyAttachments,
                    isActiveNotification = anyActive,
                    linkedSbnKeys = mergedSbnKeys,
                    contactAddress = bestContactAddr,
                    threadId = bestThreadId,
                    replySbnKey = bestReplyKey,
                    canInlineReply = newest.canInlineReply ||
                        bestReplyKey != null ||
                        (isSmsFamily && !bestContactAddr.isNullOrBlank()),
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
                    val phoneKey = normalizePhoneKey(item.contactAddress)
                    if (phoneKey.length >= 3) "sms_p:$phoneKey" else "single:${item.id}"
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
                } else if (item.category == HubCategory.SMS && item.threadId > 0L) {
                    "sms_t:${item.threadId}"
                } else if (item.category == HubCategory.SMS && normalizePhoneKey(item.contactAddress).length >= 3) {
                    "sms_p:${normalizePhoneKey(item.contactAddress)}"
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

    private fun extractRawSmsAddressFromNotif(notif: HubItem): String? {
        notif.contactAddress?.let(::stripBidiMarks)?.takeIf(::isRawAddressNotDisplayName)?.let { return it }
        extractStrictPhoneOrShortcodeAddress(notif.subText)?.let { return it }
        extractStrictPhoneOrShortcodeAddress(notif.title)?.let { return it }
        return null
    }

    private fun findConversationPeerSms(
        notif: HubItem,
        resolvedNotifAddr: String?,
        smsList: List<HubItem>,
    ): HubItem? {
        if (smsList.isEmpty()) return null
        if (!resolvedNotifAddr.isNullOrBlank()) {
            smsList.firstOrNull { sms ->
                !sms.contactAddress.isNullOrBlank() && phoneAddressesMatch(sms.contactAddress, resolvedNotifAddr)
            }?.let { return it }
        }
        val sc = notif.conversationShortcutId?.takeIf { it.isNotBlank() }
        if (sc != null) {
            smsList.firstOrNull { sms -> sms.conversationShortcutId == sc }?.let { return it }
        }
        val notifTitle = stripBidiMarks(notif.title)
        if (notifTitle.isNotEmpty() && notifTitle != notif.appName) {
            smsList.firstOrNull { sms ->
                val smsTitle = stripBidiMarks(sms.title)
                smsTitle.isNotEmpty() && smsTitle.equals(notifTitle, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    private fun matchesSmsNotification(
        smsRawAddr: String?,
        smsDigits: String,
        smsTitleNorm: String,
        smsBodyNorm: String,
        notif: HubItem,
    ): Boolean {
        val notifTitleNorm = normalizeSnippet(notif.title)
        val notifBodyNorm = normalizeSnippet(notif.fullBody.ifBlank { notif.body })
        val notifPhoneCandidates = extractPhoneCandidates(notif.contactAddress, notif.title, notif.subText, notif.body)

        val notifRawAddr = extractRawSmsAddressFromNotif(notif)
        if (!smsRawAddr.isNullOrBlank() && !notifRawAddr.isNullOrBlank() &&
            phoneAddressesMatch(smsRawAddr, notifRawAddr)
        ) {
            return true
        }
        val smsPhoneKey = normalizePhoneKey(smsRawAddr)
        if (smsDigits.length >= 7 && smsDigits in notifPhoneCandidates) {
            return true
        }
        if (smsPhoneKey.length in 3..6 && smsPhoneKey in notifPhoneCandidates) {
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
