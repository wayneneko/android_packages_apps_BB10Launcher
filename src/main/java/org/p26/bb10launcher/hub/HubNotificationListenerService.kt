/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.os.Bundle
import android.os.UserHandle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.util.LruCache
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.p26.bb10launcher.BB10LauncherApplication
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.notification.BB10NotificationRouter
import org.p26.bb10launcher.notification.BB10RuntimeNotificationManager

/**
 * Privileged built-in NotificationListenerService powering both the BB10 Runtime Notification
 * Engine (`Instant Preview`, `Persistent Progress Toast`, `System Prompt Dialog`) and
 * BlackBerry Hub through the unified [BB10NotificationRouter].
 *
 * When Native Android Mode is active (`!prefs.isBB10UiEnabled()`), immediately unbinds via
 * [requestUnbind] and ignores callbacks so zero notifications are intercepted in the background.
 */
class HubNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val appLabelCache = object : LruCache<String, String>(96) {}

    private val hubRepository: HubRepository?
        get() = (application as? BB10LauncherApplication)?.hubRepository

    private val prefs: LauncherPrefs
        get() = (application as? BB10LauncherApplication)?.prefs
            ?: LauncherPrefs(applicationContext)

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance.set(this)

        if (!prefs.isBB10UiEnabled()) {
            Log.i(TAG, "HubNotificationListenerService connected while BB10 mode disabled; unbinding")
            BB10RuntimeNotificationManager.getInstance(applicationContext).setModeEnabled(false)
            runCatching { requestUnbind() }
            return
        }

        Log.i(TAG, "HubNotificationListenerService connected")
        syncActiveStateInternal()
    }

    override fun onListenerDisconnected() {
        activeInstance.compareAndSet(this, null)
        Log.i(TAG, "HubNotificationListenerService disconnected")
        BB10RuntimeNotificationManager.getInstance(applicationContext).onListenerDisconnected()
        hubRepository?.onListenerDisconnected()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        activeInstance.compareAndSet(this, null)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onInterruptionFilterChanged(interruptionFilter: Int) {
        if (!prefs.isBB10UiEnabled()) return
        BB10RuntimeNotificationManager.getInstance(applicationContext)
            .onInterruptionFilterChanged(interruptionFilter)
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap?) {
        if (!prefs.isBB10UiEnabled()) return
        BB10RuntimeNotificationManager.getInstance(applicationContext)
            .onNotificationRankingUpdate(rankingMap)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        if (!prefs.isBB10UiEnabled()) return
        val statusBarNotif = sbn ?: return
        val effectiveRanking = rankingMap ?: fetchCurrentRankingSafe()
        val interruptionFilter = fetchInterruptionFilterSafe()

        BB10RuntimeNotificationManager.getInstance(applicationContext)
            .onNotificationPosted(statusBarNotif, effectiveRanking, interruptionFilter)

        val snapshot = extractSnapshot(statusBarNotif, effectiveRanking) ?: return
        hubRepository?.onNotificationPosted(snapshot)
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int,
    ) {
        if (!prefs.isBB10UiEnabled()) return
        val statusBarNotif = sbn ?: return
        val effectiveRanking = rankingMap ?: fetchCurrentRankingSafe()

        BB10RuntimeNotificationManager.getInstance(applicationContext)
            .onNotificationRemoved(statusBarNotif, effectiveRanking, reason)

        val clickedOrAppHandled = reason == REASON_CLICK ||
            reason == REASON_APP_CANCEL ||
            reason == REASON_APP_CANCEL_ALL
        hubRepository?.onNotificationRemoved(
            sbnKey = statusBarNotif.key,
            clickedOrAppHandled = clickedOrAppHandled,
            reason = reason,
        )
    }

    fun extractAllActiveSnapshots(): List<NotificationRecordSnapshot> {
        if (!prefs.isBB10UiEnabled()) return emptyList()
        val list = fetchActiveNotificationsSafe()
        val rankingMap = fetchCurrentRankingSafe()
        return list.mapNotNull { extractSnapshot(it, rankingMap) }
    }

    fun cancelKeySafely(sbnKey: String) {
        try {
            cancelNotification(sbnKey)
        } catch (e: Exception) {
            Log.w(TAG, "cancelNotification failed for $sbnKey", e)
        }
    }

    private fun syncActiveStateInternal() {
        val rawList = fetchActiveNotificationsSafe()
        val rankingMap = fetchCurrentRankingSafe()
        val interruptionFilter = fetchInterruptionFilterSafe()

        BB10RuntimeNotificationManager.getInstance(applicationContext).apply {
            setModeEnabled(true)
            onListenerConnected(rawList, rankingMap, interruptionFilter)
        }

        serviceScope.launch {
            if (!prefs.isBB10UiEnabled()) return@launch
            val snapshots = rawList.mapNotNull { extractSnapshot(it, rankingMap) }
            hubRepository?.onListenerConnected(snapshots)
        }
    }

    private fun fetchActiveNotificationsSafe(): Array<StatusBarNotification> {
        return try {
            activeNotifications ?: emptyArray()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch activeNotifications", e)
            emptyArray()
        }
    }

    private fun fetchCurrentRankingSafe(): RankingMap? {
        return try {
            currentRanking
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchInterruptionFilterSafe(): Int {
        return try {
            currentInterruptionFilter
        } catch (_: Exception) {
            INTERRUPTION_FILTER_ALL
        }
    }

    private fun extractSnapshot(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
    ): NotificationRecordSnapshot? {
        return try {
            val pkg = sbn.packageName ?: return null
            val notif = sbn.notification ?: return null
            val flags = notif.flags

            val ranking = Ranking()
            val hasRanking = rankingMap != null && rankingMap.getRanking(sbn.key, ranking)
            val shortcutId = (if (hasRanking) ranking.conversationShortcutInfo?.id else null)
                ?.takeIf { it.isNotBlank() }
                ?: notif.shortcutId?.takeIf { it.isNotBlank() }
            val isConversation = hasRanking && ranking.isConversation
            val importance = if (hasRanking) ranking.importance else NotificationManager.IMPORTANCE_DEFAULT

            val route = BB10NotificationRouter.classify(
                sbn = sbn,
                importance = importance,
                isConversation = isConversation,
            )
            if (!BB10NotificationRouter.shouldIngestIntoHub(sbn, route)) {
                return null
            }

            val extras: Bundle = notif.extras ?: Bundle.EMPTY
            val isOngoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0

            val defaultReplyLabel = getString(R.string.hub_reply_button)
            var replyAction: HubReplyAction? = null
            val quickActions = mutableListOf<HubQuickAction>()

            notif.actions?.forEach { action ->
                val actionIntent = action.actionIntent ?: return@forEach
                val actionLabel = action.title?.toString()?.trim().orEmpty()
                val freeFormInputs = action.remoteInputs?.filter { it.allowFreeFormInput }
                if (!freeFormInputs.isNullOrEmpty() && replyAction == null) {
                    replyAction = HubReplyAction(
                        label = actionLabel.ifEmpty { defaultReplyLabel },
                        remoteInputs = freeFormInputs.toTypedArray(),
                        pendingIntent = actionIntent,
                    )
                } else if (actionLabel.isNotEmpty() && quickActions.size < 3) {
                    quickActions.add(HubQuickAction(actionLabel, actionIntent))
                }
            }

            val extracted = extractTextContent(extras)
            if (extracted.title.isBlank() && extracted.previewBody.isBlank()) return null

            val userHandle = sbn.user
            val userId = userHandle.identifier
            val appName = resolveAppLabel(pkg, userHandle)
            val repo = hubRepository
            val category = HubDeduplicator.classifyNotification(
                packageName = pkg,
                notificationCategory = notif.category,
                hasMessagingStyle = extracted.isMessagingStyle,
                isConversation = isConversation,
                title = extracted.title,
                body = extracted.previewBody,
                defaultSmsPackage = repo?.defaultSmsPackage,
                defaultDialerPackage = repo?.defaultDialerPackage,
            )
            val persistenceTier = HubDeduplicator.classifyPersistenceTier(
                packageName = pkg,
                category = category,
                isOngoing = isOngoing,
                notificationCategory = notif.category,
            )

            val title = extracted.title.ifBlank { appName }
            val previewBody = extracted.previewBody.ifBlank { extracted.subText }
            val fullBody = extracted.fullBody.ifBlank { previewBody }
            val subText = if (extracted.previewBody.isBlank()) "" else extracted.subText

            val timestamp = when {
                extracted.latestMessageTimestamp > 0L -> extracted.latestMessageTimestamp
                notif.`when` > 0L -> notif.`when`
                else -> sbn.postTime
            }

            val hasHighImp = (isConversation && importance >= NotificationManager.IMPORTANCE_HIGH) ||
                HIGH_IMPORTANCE_MARKER_REGEX.containsMatchIn("$title $previewBody")
            val isPriority = hasHighImp ||
                isConversation ||
                category == HubCategory.SMS ||
                category == HubCategory.MISSED_CALL

            val contactAddr = extracted.senderAddress
                ?: EMAIL_EXTRACT_REGEX.find("$title $subText")?.value

            val contentHash = "$pkg|$userId|$title|$previewBody|$subText|${extracted.messageCount}"
                .hashCode()
                .toString(16)
            val autoCancel = (flags and Notification.FLAG_AUTO_CANCEL) != 0

            val liveHandle = LiveNotificationHandle(
                sbnKey = sbn.key,
                contentIntent = notif.contentIntent,
                replyAction = replyAction,
                quickActions = quickActions,
                isClearable = sbn.isClearable && !isOngoing,
                autoCancelOnTap = autoCancel,
                isOngoing = isOngoing,
            )

            NotificationRecordSnapshot(
                sbnKey = sbn.key,
                packageName = pkg,
                appName = appName,
                userId = userId,
                title = title,
                body = previewBody,
                fullBody = fullBody,
                subText = subText,
                timestampMs = timestamp,
                category = category,
                persistenceTier = persistenceTier,
                conversationShortcutId = shortcutId,
                isPriority = isPriority,
                contentHash = contentHash,
                isSelfSent = extracted.isSelfSent,
                liveHandle = liveHandle,
                hasHighImportanceHeader = hasHighImp,
                contactAddress = contactAddr,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Skipping malformed notification ${sbn.key}", e)
            null
        }
    }

    private data class ExtractedText(
        val title: String,
        val previewBody: String,
        val fullBody: String,
        val subText: String,
        val isMessagingStyle: Boolean,
        val isSelfSent: Boolean,
        val latestMessageTimestamp: Long,
        val messageCount: Int,
        val senderAddress: String? = null,
    )

    @Suppress("DEPRECATION")
    private fun extractTextContent(extras: Bundle): ExtractedText {
        val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
            ?.toString()?.trim().orEmpty()

        val rawMessages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (!rawMessages.isNullOrEmpty()) {
            val messages = Notification.MessagingStyle.Message.getMessagesFromBundleArray(rawMessages)
            if (!messages.isNullOrEmpty()) {
                val latest = messages.last()
                val selfPerson = extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
                val selfDisplayName = extras.getCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME)
                    ?.toString()?.trim().orEmpty()

                val latestPerson = latest.senderPerson
                val sender = latestPerson?.name?.toString()?.trim()
                    ?: latest.sender?.toString()?.trim().orEmpty()
                val text = latest.text?.toString()?.trim().orEmpty()
                val senderAddr = extractPersonAddress(latestPerson)

                val isSelfSent = (latestPerson == null && latest.sender == null) ||
                    (selfPerson != null && latestPerson != null && samePerson(selfPerson, latestPerson)) ||
                    (selfDisplayName.isNotEmpty() && sender.equals(selfDisplayName, ignoreCase = true))

                val fallbackIncomingMsg = messages.lastOrNull { msg ->
                    val p = msg.senderPerson
                    val s = p?.name?.toString()?.trim() ?: msg.sender?.toString()?.trim().orEmpty()
                    val self = (p == null && msg.sender == null) ||
                        (selfPerson != null && p != null && samePerson(selfPerson, p)) ||
                        (selfDisplayName.isNotEmpty() && s.equals(selfDisplayName, ignoreCase = true))
                    !self && s.isNotEmpty()
                }
                val fallbackIncomingSender = fallbackIncomingMsg?.let {
                    it.senderPerson?.name?.toString()?.trim() ?: it.sender?.toString()?.trim()
                }.orEmpty()
                val fallbackAddr = extractPersonAddress(fallbackIncomingMsg?.senderPerson)

                val title = when {
                    conversationTitle.isNotEmpty() -> conversationTitle
                    !isSelfSent && sender.isNotEmpty() -> sender
                    fallbackIncomingSender.isNotEmpty() -> fallbackIncomingSender
                    else -> extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                }
                val preview = when {
                    isSelfSent && text.isNotEmpty() -> getString(R.string.hub_sent_prefix, text)
                    conversationTitle.isNotEmpty() && sender.isNotEmpty() && sender != conversationTitle ->
                        "$sender: $text"
                    else -> text
                }.replace('\n', ' ')

                val fullTranscript = messages.takeLast(8).joinToString("\n\n") { msg ->
                    val p = msg.senderPerson
                    val s = p?.name?.toString()?.trim() ?: msg.sender?.toString()?.trim().orEmpty()
                    val t = msg.text?.toString()?.trim().orEmpty()
                    if (s.isNotEmpty() && s != title) "$s: $t" else t
                }.ifEmpty { preview }

                return ExtractedText(
                    title = title,
                    previewBody = preview,
                    fullBody = fullTranscript,
                    subText = subText,
                    isMessagingStyle = true,
                    isSelfSent = isSelfSent,
                    latestMessageTimestamp = latest.timestamp,
                    messageCount = messages.size,
                    senderAddress = senderAddr ?: fallbackAddr,
                )
            }
        }

        val title = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val plainText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf { line -> line.isNotEmpty() } }
            .orEmpty()

        val preview = when {
            plainText.isNotEmpty() -> plainText
            bigText.isNotEmpty() -> bigText
            textLines.isNotEmpty() -> textLines.last()
            else -> ""
        }.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()

        val full = when {
            bigText.isNotEmpty() -> bigText
            textLines.isNotEmpty() -> textLines.joinToString("\n")
            else -> plainText
        }

        val peopleList = extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)
        val personAddr = peopleList?.firstNotNullOfOrNull { extractPersonAddress(it) }

        return ExtractedText(
            title = title,
            previewBody = preview,
            fullBody = full,
            subText = subText.ifEmpty { conversationTitle },
            isMessagingStyle = false,
            isSelfSent = false,
            latestMessageTimestamp = 0L,
            messageCount = textLines.size,
            senderAddress = personAddr,
        )
    }

    private fun extractPersonAddress(person: Person?): String? {
        val uri = person?.uri?.trim().orEmpty()
        if (uri.isEmpty()) return null
        return when {
            uri.startsWith("mailto:", ignoreCase = true) -> uri.substring(7).trim().takeIf { it.isNotEmpty() }
            uri.startsWith("tel:", ignoreCase = true) -> uri.substring(4).trim().takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    private fun samePerson(a: Person, b: Person): Boolean {
        if (!a.key.isNullOrEmpty() && a.key == b.key) return true
        if (!a.uri.isNullOrEmpty() && a.uri == b.uri) return true
        val nameA = a.name?.toString()?.trim().orEmpty()
        val nameB = b.name?.toString()?.trim().orEmpty()
        return nameA.isNotEmpty() && nameA.equals(nameB, ignoreCase = true)
    }

    private fun resolveAppLabel(pkg: String, user: UserHandle): String {
        val cacheKey = "$pkg#${user.identifier}"
        appLabelCache.get(cacheKey)?.let { return it }

        val label = try {
            val launcherApps = getSystemService(LauncherApps::class.java)
            val info = launcherApps.getApplicationInfo(pkg, 0, user)
            packageManager.getApplicationLabel(info).toString().trim().ifEmpty { pkg }
        } catch (_: Exception) {
            try {
                val info = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(info).toString().trim().ifEmpty { pkg }
            } catch (_: Exception) {
                pkg
            }
        }
        appLabelCache.put(cacheKey, label)
        return label
    }

    companion object {
        private const val TAG = "HubNotifListener"
        private val activeInstance = AtomicReference<HubNotificationListenerService?>(null)
        private val EMAIL_EXTRACT_REGEX = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,12}")
        private val HIGH_IMPORTANCE_MARKER_REGEX = Regex(
            "(\\[urgent\\]|\\[high\\s*importance\\]|\\[重要\\]|\\[紧急\\]|❗)",
            RegexOption.IGNORE_CASE,
        )

        fun getInstance(): HubNotificationListenerService? = activeInstance.get()

        fun componentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, HubNotificationListenerService::class.java)
        }

        fun setModeEnabled(context: Context, enabled: Boolean) {
            val appCtx = context.applicationContext
            if (enabled) {
                ensureListenerAccessGranted(appCtx)
                try {
                    requestRebind(ComponentName(appCtx, HubNotificationListenerService::class.java))
                } catch (e: Exception) {
                    Log.w(TAG, "requestRebind failed for HubNotificationListenerService", e)
                }
                activeInstance.get()?.syncActiveStateInternal()
            } else {
                BB10RuntimeNotificationManager.getInstance(appCtx).setModeEnabled(false)
                activeInstance.get()?.let { svc ->
                    try {
                        svc.requestUnbind()
                    } catch (e: Exception) {
                        Log.w(TAG, "requestUnbind failed for HubNotificationListenerService", e)
                    }
                }
            }
        }

        private fun ensureListenerAccessGranted(context: Context) {
            try {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val cn = componentName(context)
                if (!nm.isNotificationListenerAccessGranted(cn)) {
                    nm.setNotificationListenerAccessGranted(cn, true, false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to auto-grant notification listener access", e)
            }
        }
    }
}
