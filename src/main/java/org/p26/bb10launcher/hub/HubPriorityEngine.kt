/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log
import java.util.Locale

/**
 * Authentic BlackBerry 10 OS 10.3 Priority Hub heuristic & manual rule evaluator.
 *
 * Evaluates every Hub item in priority order:
 * 1. **Manual Sender Rule (`hub_priority_rules`)**: Explicit user "Add to / Remove from Priority"
 *    decision (`true` always promotes; `false` always demotes).
 * 2. **Same Surname as Device Owner (`ContactsContract.Profile`)**: Automatically prioritizes family
 *    members sharing the device owner's family/last name (supports both Western space-separated
 *    surnames and 2–4 character CJK personal names including compound surnames).
 * 3. **High-Frequency Contact (`>= 5` interactions)**: Contacts with at least 5 calls, SMS/MMS,
 *    emails, or direct messages in history.
 * 4. **User-Initiated or Replied Conversation**: Threads where the user sent an outgoing call,
 *    SMS/MMS, email, or `RemoteInput` inline reply.
 * 5. **High Importance Header / Urgent Flag**: Native emails carrying `Importance: high` /
 *    `X-Priority: 1`, missed calls / voicemails, flagged items, or actionable OTP/pickup codes.
 */
class HubPriorityEngine(private val context: Context) {

    private data class OwnerSurnameInfo(
        val westernLastNameLower: String?,
        val cjkSurname: String?,
    )

    @Volatile
    private var cachedOwnerSurname: OwnerSurnameInfo? = null

    @Volatile
    private var ownerProfileQueried: Boolean = false

    fun invalidateOwnerProfileCache() {
        ownerProfileQueried = false
        cachedOwnerSurname = null
    }

    /**
     * Builds a deterministic sender rule key for `hub_priority_rules`.
     */
    fun computeSenderKey(item: HubItem): String {
        val rawAddr = item.contactAddress?.trim().orEmpty()
        if (rawAddr.contains('@')) {
            return "email:${extractCleanEmail(rawAddr)}"
        }
        val phoneDigits = HubDeduplicator.normalizePhoneDigits(rawAddr)
        if (phoneDigits.length >= 7) {
            return "phone:$phoneDigits"
        }
        val titleEmail = if (item.title.contains('@')) extractCleanEmail(item.title) else ""
        if (titleEmail.contains('@')) {
            return "email:$titleEmail"
        }
        val titlePhone = HubDeduplicator.normalizePhoneDigits(item.title)
        if (titlePhone.length >= 7 && item.title.all { it in '0'..'9' || it in "+- ()\t" }) {
            return "phone:$titlePhone"
        }
        val normalizedTitle = item.title.trim().lowercase(Locale.ROOT)
        return "sender:${item.packageName}#${item.userId}:$normalizedTitle"
    }

    /**
     * Evaluates priority flags across the full fused Hub item list in O(N) time.
     */
    fun applyPriorityRules(
        items: List<HubItem>,
        manualRules: Map<String, Boolean>,
        hasContactsPermission: Boolean,
    ): List<HubItem> {
        if (items.isEmpty()) return items

        val ownerSurname = if (hasContactsPermission) resolveOwnerSurname() else null
        val senderCounts = HashMap<String, Int>(items.size)
        val titleCounts = HashMap<String, Int>(items.size)
        val userParticipatedSenders = HashSet<String>()
        val userParticipatedSmsThreads = HashSet<Long>()
        val userParticipatedTitles = HashSet<String>()

        for (item in items) {
            val sKey = computeSenderKey(item)
            senderCounts[sKey] = (senderCounts[sKey] ?: 0) + 1

            val cleanTitle = item.title.trim().lowercase(Locale.ROOT)
            if (cleanTitle.isNotEmpty() && isCommunicationItem(item)) {
                titleCounts[cleanTitle] = (titleCounts[cleanTitle] ?: 0) + 1
            }

            val userParticipated = !item.isIncoming || item.conversationContext.isNotBlank()
            if (userParticipated) {
                userParticipatedSenders.add(sKey)
                if (item.threadId > 0L && (item.source == HubSource.SMS || item.source == HubSource.MMS)) {
                    userParticipatedSmsThreads.add(item.threadId)
                }
                if (cleanTitle.isNotEmpty() && isCommunicationItem(item)) {
                    userParticipatedTitles.add(cleanTitle)
                }
            }
        }

        return items.map { item ->
            val evaluated = evaluateItemInternal(
                item = item,
                manualRules = manualRules,
                ownerSurname = ownerSurname,
                senderCounts = senderCounts,
                titleCounts = titleCounts,
                userParticipatedSenders = userParticipatedSenders,
                userParticipatedSmsThreads = userParticipatedSmsThreads,
                userParticipatedTitles = userParticipatedTitles,
            )
            if (evaluated == item.isPriority) item else item.copy(isPriority = evaluated)
        }
    }

    /**
     * Fast single-item priority check for newly arriving notifications (used to decide Level 1
     * DND-bypass alerts before or right after DB insertion).
     */
    fun evaluateSingleIncoming(
        item: HubItem,
        manualRules: Map<String, Boolean>,
        recentHistory: List<HubItem>,
        hasContactsPermission: Boolean,
    ): Boolean {
        val sKey = computeSenderKey(item)
        manualRules[sKey]?.let { return it }

        val ownerSurname = if (hasContactsPermission) resolveOwnerSurname() else null
        if (ownerSurname != null && matchesOwnerSurname(item.title, ownerSurname)) {
            return true
        }

        val cleanTitle = item.title.trim().lowercase(Locale.ROOT)
        var count = 0
        var participated = !item.isIncoming || item.conversationContext.isNotBlank()
        for (hist in recentHistory) {
            val hKey = computeSenderKey(hist)
            val sameSender = hKey == sKey ||
                (cleanTitle.isNotEmpty() &&
                    isCommunicationItem(item) &&
                    isCommunicationItem(hist) &&
                    hist.title.trim().lowercase(Locale.ROOT) == cleanTitle)
            if (sameSender) {
                count++
                if (!hist.isIncoming || hist.conversationContext.isNotBlank()) {
                    participated = true
                }
            }
            if (!participated &&
                item.threadId > 0L &&
                hist.threadId == item.threadId &&
                !hist.isIncoming
            ) {
                participated = true
            }
        }

        if (count >= HIGH_FREQUENCY_THRESHOLD) return true
        if (participated) return true

        return hasHighImportanceSignal(item)
    }

    private fun evaluateItemInternal(
        item: HubItem,
        manualRules: Map<String, Boolean>,
        ownerSurname: OwnerSurnameInfo?,
        senderCounts: Map<String, Int>,
        titleCounts: Map<String, Int>,
        userParticipatedSenders: Set<String>,
        userParticipatedSmsThreads: Set<Long>,
        userParticipatedTitles: Set<String>,
    ): Boolean {
        val sKey = computeSenderKey(item)
        // 1. Explicit manual rule override
        manualRules[sKey]?.let { return it }

        // 2. Same surname as device owner
        if (ownerSurname != null && isCommunicationItem(item) && matchesOwnerSurname(item.title, ownerSurname)) {
            return true
        }

        // 3. High-frequency contact (>= 5 interactions)
        val cleanTitle = item.title.trim().lowercase(Locale.ROOT)
        val freq = maxOf(
            senderCounts[sKey] ?: 0,
            if (isCommunicationItem(item)) (titleCounts[cleanTitle] ?: 0) else 0,
        )
        if (freq >= HIGH_FREQUENCY_THRESHOLD) {
            return true
        }

        // 4. Conversation initiated or replied to by user
        if (sKey in userParticipatedSenders) return true
        if (item.threadId > 0L && item.threadId in userParticipatedSmsThreads) return true
        if (cleanTitle.isNotEmpty() && isCommunicationItem(item) && cleanTitle in userParticipatedTitles) {
            return true
        }

        // 5. High importance header / urgent communication signal
        return hasHighImportanceSignal(item)
    }

    private fun hasHighImportanceSignal(item: HubItem): Boolean {
        if (item.hasHighImportanceHeader) return true
        if (item.isFlagged) return true
        if (item.category == HubCategory.MISSED_CALL) return true
        if (item.otpCode != null) return true
        return false
    }

    private fun isCommunicationItem(item: HubItem): Boolean {
        return item.source == HubSource.SMS ||
            item.source == HubSource.MMS ||
            item.source == HubSource.CALL ||
            item.category == HubCategory.EMAIL ||
            item.category == HubCategory.MESSAGE ||
            item.category == HubCategory.SMS ||
            item.category == HubCategory.CALL ||
            item.category == HubCategory.MISSED_CALL
    }

    private fun resolveOwnerSurname(): OwnerSurnameInfo? {
        if (ownerProfileQueried) return cachedOwnerSurname
        ownerProfileQueried = true

        var familyName = ""
        var displayName = ""

        // 1. Try ContactsContract.Profile structured data for explicit FAMILY_NAME
        try {
            val dataUri = Uri.withAppendedPath(
                ContactsContract.Profile.CONTENT_URI,
                ContactsContract.Contacts.Data.CONTENT_DIRECTORY,
            )
            context.contentResolver.query(
                dataUri,
                arrayOf(
                    ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME,
                    ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                ),
                "${ContactsContract.Data.MIMETYPE} = ?",
                arrayOf(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE),
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    familyName = c.getString(0).orEmpty().trim()
                    displayName = c.getString(1).orEmpty().trim()
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Profile StructuredName query unavailable", e)
        }

        // 2. Fallback to ContactsContract.Profile DISPLAY_NAME_PRIMARY
        if (familyName.isEmpty() && displayName.isEmpty()) {
            try {
                context.contentResolver.query(
                    ContactsContract.Profile.CONTENT_URI,
                    arrayOf(ContactsContract.Profile.DISPLAY_NAME_PRIMARY),
                    null,
                    null,
                    null,
                )?.use { c ->
                    if (c.moveToFirst()) {
                        displayName = c.getString(0).orEmpty().trim()
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Profile CONTENT_URI query unavailable", e)
            }
        }

        val parsed = parseSurnameFromName(familyName.ifEmpty { displayName }, explicitFamily = familyName.isNotEmpty())
        cachedOwnerSurname = parsed
        return parsed
    }

    private fun parseSurnameFromName(rawName: String, explicitFamily: Boolean): OwnerSurnameInfo? {
        val cleaned = rawName.trim()
        if (cleaned.isEmpty()) return null

        if (isPureCjkName(cleaned)) {
            val cjk = when {
                explicitFamily -> cleaned
                cleaned.length >= 3 && COMPOUND_CJK_SURNAMES.any { cleaned.startsWith(it) } ->
                    cleaned.substring(0, 2)
                cleaned.length in 2..4 -> cleaned.substring(0, 1)
                else -> ""
            }
            return if (cjk.isNotEmpty()) OwnerSurnameInfo(null, cjk) else null
        }

        val tokens = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
        val lastToken = (if (explicitFamily) tokens.firstOrNull() else tokens.lastOrNull())
            ?.trim { !it.isLetter() }
            ?.lowercase(Locale.ROOT)
            .orEmpty()
        return if (lastToken.length >= 2) {
            OwnerSurnameInfo(westernLastNameLower = lastToken, cjkSurname = null)
        } else {
            null
        }
    }

    private fun matchesOwnerSurname(senderTitle: String, owner: OwnerSurnameInfo): Boolean {
        val cleaned = senderTitle.trim()
        if (cleaned.isEmpty()) return false

        owner.cjkSurname?.let { surname ->
            if (isPureCjkName(cleaned) && cleaned.length in 2..4 && cleaned.startsWith(surname)) {
                return true
            }
        }

        owner.westernLastNameLower?.let { last ->
            val tokens = cleaned.split(Regex("\\s+"))
            if (tokens.size >= 2) {
                val senderLast = tokens.last().trim { !it.isLetter() }.lowercase(Locale.ROOT)
                if (senderLast == last) return true
            }
        }
        return false
    }

    private fun isPureCjkName(text: String): Boolean {
        if (text.isEmpty()) return false
        for (ch in text) {
            val block = Character.UnicodeBlock.of(ch)
            if (block != Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS &&
                block != Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A &&
                block != Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B
            ) {
                return false
            }
        }
        return true
    }

    private fun extractCleanEmail(raw: String): String {
        val lt = raw.indexOf('<')
        val gt = raw.indexOf('>', startIndex = (lt + 1).coerceAtLeast(0))
        val candidate = if (lt >= 0 && gt > lt) {
            raw.substring(lt + 1, gt)
        } else {
            raw
        }
        return candidate.trim().lowercase(Locale.ROOT)
    }

    companion object {
        private const val TAG = "HubPriorityEngine"
        const val HIGH_FREQUENCY_THRESHOLD = 5

        private val COMPOUND_CJK_SURNAMES = setOf(
            "欧阳", "司马", "上官", "诸葛", "司徒", "司空", "皇甫", "慕容",
            "宇文", "长孙", "轩辕", "令狐", "端木", "公孙", "南宫", "独孤",
        )
    }
}
