/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.Notification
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.p26.bb10launcher.BB10LauncherApplication
import org.p26.bb10launcher.R
import java.util.concurrent.atomic.AtomicReference

/**
 * Privileged built-in NotificationListenerService powering BlackBerry Hub.
 *
 * Runs inside the BB10Launcher process for zero-IPC latency:
 * - Captures all alerting/conversation notifications, including MessagingStyle threads & RemoteInput
 *   inline quick-reply actions, with self-sent reply detection.
 * - Resolves cross-profile (Personal + Work Profile) app labels with an in-memory LRU cache.
 * - Filters out foreground-service noise, ongoing progress bars, group summaries, and media controls.
 * - Offloads initial active notification extraction off the main thread.
 */
class HubNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val appLabelCache = object : LruCache<String, String>(96) {}

    private val hubRepository: HubRepository?
        get() = (application as? BB10LauncherApplication)?.hubRepository

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance.set(this)
        Log.i(TAG, "HubNotificationListenerService connected")

        serviceScope.launch {
            val snapshots = extractAllActiveSnapshots()
            hubRepository?.onListenerConnected(snapshots)
        }
    }

    override fun onListenerDisconnected() {
        activeInstance.compareAndSet(this, null)
        Log.i(TAG, "HubNotificationListenerService disconnected")
        hubRepository?.onListenerDisconnected()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        activeInstance.compareAndSet(this, null)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        val statusBarNotif = sbn ?: return
        val snapshot = extractSnapshot(statusBarNotif) ?: return
        hubRepository?.onNotificationPosted(snapshot)
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int,
    ) {
        val statusBarNotif = sbn ?: return
        val clicked = reason == REASON_CLICK || reason == REASON_APP_CANCEL || reason == REASON_APP_CANCEL_ALL
        hubRepository?.onNotificationRemoved(statusBarNotif.key, clickedByUser = clicked)
    }

    fun extractAllActiveSnapshots(): List<NotificationRecordSnapshot> {
        val list = try {
            activeNotifications ?: emptyArray()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch activeNotifications", e)
            emptyArray()
        }
        return list.mapNotNull { extractSnapshot(it) }
    }

    fun cancelKeySafely(sbnKey: String) {
        try {
            cancelNotification(sbnKey)
        } catch (e: Exception) {
            Log.w(TAG, "cancelNotification failed for $sbnKey", e)
        }
    }

    private fun extractSnapshot(sbn: StatusBarNotification): NotificationRecordSnapshot? {
        return try {
            val pkg = sbn.packageName ?: return null
            if (pkg == packageName) return null

            val notif = sbn.notification ?: return null
            val flags = notif.flags

            if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return null
            if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return null
            if ((flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return null

            val extras: Bundle = notif.extras ?: Bundle.EMPTY

            // Skip active media transport controls
            if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return null

            // Skip live progress bars (e.g. file downloads, OTA transfers)
            val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            val progress = extras.getInt(Notification.EXTRA_PROGRESS, 0)
            val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
            if (indeterminate || (progressMax > 0 && progress < progressMax)) return null

            val extracted = extractTextContent(extras)
            if (extracted.title.isBlank() && extracted.body.isBlank()) return null

            val userHandle = sbn.user
            val userId = userHandle.identifier
            val appName = resolveAppLabel(pkg, userHandle)
            val repo = hubRepository
            val category = HubDeduplicator.classifyNotification(
                packageName = pkg,
                notificationCategory = notif.category,
                hasMessagingStyle = extracted.isMessagingStyle,
                title = extracted.title,
                body = extracted.body,
                defaultSmsPackage = repo?.defaultSmsPackage,
                defaultDialerPackage = repo?.defaultDialerPackage,
            )

            val title = extracted.title.ifBlank { appName }
            val body = extracted.body.ifBlank { extracted.subText }
            val subText = extracted.subText
            val timestamp = when {
                extracted.latestMessageTimestamp > 0L -> extracted.latestMessageTimestamp
                notif.`when` > 0L -> notif.`when`
                else -> sbn.postTime
            }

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
                } else if (actionLabel.isNotEmpty() && quickActions.size < 2) {
                    quickActions.add(HubQuickAction(actionLabel, actionIntent))
                }
            }

            val contentHash = "$pkg|$userId|$title|$body|$subText|${extracted.messageCount}".hashCode().toString(16)
            val liveHandle = LiveNotificationHandle(
                sbnKey = sbn.key,
                contentIntent = notif.contentIntent,
                replyAction = replyAction,
                quickActions = quickActions,
                isClearable = sbn.isClearable,
            )

            NotificationRecordSnapshot(
                sbnKey = sbn.key,
                packageName = pkg,
                appName = appName,
                userId = userId,
                title = title,
                body = body,
                subText = subText,
                timestampMs = timestamp,
                category = category,
                contentHash = contentHash,
                isSelfSent = extracted.isSelfSent,
                liveHandle = liveHandle,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Skipping malformed notification ${sbn.key}", e)
            null
        }
    }

    private data class ExtractedText(
        val title: String,
        val body: String,
        val subText: String,
        val isMessagingStyle: Boolean,
        val isSelfSent: Boolean,
        val latestMessageTimestamp: Long,
        val messageCount: Int,
    )

    @Suppress("DEPRECATION")
    private fun extractTextContent(extras: Bundle): ExtractedText {
        val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
            ?.toString()?.trim().orEmpty()

        // Prefer MessagingStyle messages when present (WhatsApp, Telegram, WeChat, Messages, Signal)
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

                val isSelfSent = latestPerson == null && latest.sender == null ||
                    (selfPerson != null && latestPerson != null && samePerson(selfPerson, latestPerson)) ||
                    (selfDisplayName.isNotEmpty() && sender.equals(selfDisplayName, ignoreCase = true))

                val fallbackIncomingSender = messages.lastOrNull { msg ->
                    val p = msg.senderPerson
                    val s = p?.name?.toString()?.trim() ?: msg.sender?.toString()?.trim().orEmpty()
                    val self = (p == null && msg.sender == null) ||
                        (selfPerson != null && p != null && samePerson(selfPerson, p)) ||
                        (selfDisplayName.isNotEmpty() && s.equals(selfDisplayName, ignoreCase = true))
                    !self && s.isNotEmpty()
                }?.let { it.senderPerson?.name?.toString()?.trim() ?: it.sender?.toString()?.trim() }.orEmpty()

                val title = when {
                    conversationTitle.isNotEmpty() -> conversationTitle
                    !isSelfSent && sender.isNotEmpty() -> sender
                    fallbackIncomingSender.isNotEmpty() -> fallbackIncomingSender
                    else -> extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                }
                val body = when {
                    isSelfSent && text.isNotEmpty() -> getString(R.string.hub_sent_prefix, text)
                    conversationTitle.isNotEmpty() && sender.isNotEmpty() && sender != conversationTitle ->
                        "$sender: $text"
                    else -> text
                }
                return ExtractedText(
                    title = title,
                    body = body,
                    subText = subText,
                    isMessagingStyle = true,
                    isSelfSent = isSelfSent,
                    latestMessageTimestamp = latest.timestamp,
                    messageCount = messages.size,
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

        val body = when {
            bigText.isNotEmpty() -> bigText
            plainText.isNotEmpty() -> plainText
            textLines.isNotEmpty() -> textLines.takeLast(2).joinToString(" • ")
            else -> ""
        }

        return ExtractedText(
            title = title,
            body = body,
            subText = subText.ifEmpty { conversationTitle },
            isMessagingStyle = false,
            isSelfSent = false,
            latestMessageTimestamp = 0L,
            messageCount = textLines.size,
        )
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

        fun getInstance(): HubNotificationListenerService? = activeInstance.get()

        fun componentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, HubNotificationListenerService::class.java)
        }
    }
}
