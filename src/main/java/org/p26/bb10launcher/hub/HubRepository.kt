/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.Manifest
import android.app.ActivityOptions
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.util.IconLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Single source of truth for the native built-in BlackBerry Hub.
 *
 * Serializes all SQLite mutations, active notification syncs, ContentProvider queries, and
 * cross-source deduplication onto a single-threaded IO dispatcher, coalescing rapid bursts
 * and pre-warming package icons off the main thread.
 */
class HubRepository(
    private val context: Context,
    private val prefs: LauncherPrefs,
    private val iconLoader: IconLoader,
    private val onUnreadPackagesChanged: (Set<String>) -> Unit,
) {
    private val serialIo = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serialIo)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val db = HubDatabaseHelper(context)
    private val providerSync = HubProviderSync(context)
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val launcherApps = context.getSystemService(LauncherApps::class.java)

    private val liveHandles = ConcurrentHashMap<String, LiveNotificationHandle>()
    private val recentSelfReplies = ConcurrentHashMap<String, Pair<String, Long>>()

    private val _uiState = MutableStateFlow(HubUiState())
    val uiState: StateFlow<HubUiState> = _uiState.asStateFlow()

    @Volatile
    var defaultSmsPackage: String = providerSync.getDefaultSmsPackage()
        private set

    @Volatile
    var defaultDialerPackage: String = providerSync.getDefaultDialerPackage()
        private set

    private var started = false
    private var listenerConnected = false
    private var activeFilter: HubFilter = HubFilter.All
    private var cachedCalendarEvents: List<HubCalendarEvent> = emptyList()

    private var providerSyncJob: Job? = null
    private var calendarSyncJob: Job? = null
    private var emitCoalesceJob: Job? = null

    private var lastUndoRecord: UndoDeleteRecord? = null
    private val recentDeletedFingerprints = ArrayList<DeletedNotifFingerprint>()

    private var smsObserverRegistered = false
    private var mmsObserverRegistered = false
    private var callObserverRegistered = false
    private var calendarObserverRegistered = false
    private var contactsObserverRegistered = false

    private data class UndoDeleteRecord(
        val rows: List<HubDatabaseHelper.RowReadMeta>,
    )

    private data class DeletedNotifFingerprint(
        val title: String,
        val body: String,
        val subText: String,
        val timestampMs: Long,
        val category: HubCategory,
        val deletedAtMs: Long,
    )

    private val smsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = scheduleProviderRefresh(350L)
    }
    private val mmsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = scheduleProviderRefresh(350L)
    }
    private val callObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = scheduleProviderRefresh(350L)
    }
    private val calendarObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = scheduleCalendarRefresh(350L)
    }
    private val contactsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            providerSync.clearContactCache()
            scheduleProviderRefresh(450L)
        }
    }

    fun start() {
        if (started) return
        started = true

        ensureDefaultListenerAccessOnce()
        syncObservers()

        scope.launch {
            refreshDefaultPackages()
            HubNotificationListenerService.getInstance()?.let { service ->
                listenerConnected = true
                syncLiveSnapshotsLocked(service.extractAllActiveSnapshots())
            }
            syncAllProvidersLocked()
            refreshCalendarLocked()
            pruneLocked()
            rebuildAndEmitLocked()
        }
    }

    fun onLauncherResumed() {
        syncObservers()
        scheduleProviderRefresh(120L)
        scheduleCalendarRefresh(180L)
    }

    fun onPrefsChanged() {
        syncObservers()
        scope.launch {
            if (!prefs.hubIncludeSms && activeFilter == HubFilter.Sms) {
                activeFilter = HubFilter.All
            }
            if (!prefs.hubIncludeCalls && activeFilter == HubFilter.Calls) {
                activeFilter = HubFilter.All
            }
            if (!prefs.hubIncludeCalendar) {
                cachedCalendarEvents = emptyList()
            } else {
                refreshCalendarLocked()
            }
            syncAllProvidersLocked()
            pruneLocked()
            rebuildAndEmitLocked()
        }
    }

    fun refreshNow() {
        syncObservers()
        scope.launch {
            refreshDefaultPackages()
            HubNotificationListenerService.getInstance()?.let { service ->
                listenerConnected = true
                syncLiveSnapshotsLocked(service.extractAllActiveSnapshots())
            }
            syncAllProvidersLocked()
            refreshCalendarLocked()
            pruneLocked()
            rebuildAndEmitLocked()
        }
    }

    fun onListenerConnected(snapshots: List<NotificationRecordSnapshot>) {
        scope.launch {
            listenerConnected = true
            refreshDefaultPackages()
            syncLiveSnapshotsLocked(snapshots)
            pruneLocked()
            rebuildAndEmitLocked()
        }
    }

    fun onListenerDisconnected() {
        scope.launch {
            listenerConnected = false
            liveHandles.clear()
            db.markAllNotificationsInactive()
            rebuildAndEmitLocked()
        }
    }

    fun onNotificationPosted(snapshot: NotificationRecordSnapshot) {
        scope.launch {
            listenerConnected = true
            liveHandles[snapshot.sbnKey] = snapshot.liveHandle

            val effectiveSnap = if (!snapshot.isSelfSent && isRecentSelfReplyEcho(snapshot)) {
                snapshot.copy(isSelfSent = true)
            } else {
                snapshot
            }
            db.upsertNotification(effectiveSnap)
            scheduleCoalescedEmitLocked()
        }
    }

    fun onNotificationRemoved(sbnKey: String, clickedByUser: Boolean) {
        scope.launch {
            liveHandles.remove(sbnKey)
            db.markNotificationInactive(sbnKey, alsoMarkRead = clickedByUser)
            scheduleCoalescedEmitLocked()
        }
    }

    fun setFilter(filter: HubFilter) {
        scope.launch {
            if (activeFilter != filter) {
                activeFilter = filter
                rebuildAndEmitLocked()
            }
        }
    }

    fun markRead(item: HubItem, read: Boolean) {
        scope.launch {
            val allKeys = item.allSbnKeys()
            val dbIds = LinkedHashSet<String>().apply {
                add(item.id)
                allKeys.forEach { add(HubDatabaseHelper.notificationId(it)) }
            }
            db.setReadState(dbIds, read)
            if (read) {
                cancelLiveNotifications(allKeys)
            }
            rebuildAndEmitLocked()
        }
    }

    fun markAllRead(currentFilterOnly: Boolean = false) {
        scope.launch {
            if (!currentFilterOnly) {
                // Direct SQL update covers ALL visible rows including items past UI cap (401..600)
                val activeKeys = db.markAllVisibleRead()
                cancelLiveNotifications(activeKeys)
                rebuildAndEmitLocked()
                return@launch
            }

            val targets = _uiState.value.items.filterNot { it.isRead }
            if (targets.isEmpty()) return@launch

            val dbIds = LinkedHashSet<String>()
            val sbnKeys = LinkedHashSet<String>()
            for (item in targets) {
                dbIds.add(item.id)
                val keys = item.allSbnKeys()
                sbnKeys.addAll(keys)
                keys.forEach { dbIds.add(HubDatabaseHelper.notificationId(it)) }
            }
            db.setReadState(dbIds, read = true)
            cancelLiveNotifications(sbnKeys)
            rebuildAndEmitLocked()
        }
    }

    fun deleteItem(item: HubItem) {
        scope.launch {
            val allKeys = item.allSbnKeys()
            val dbIds = LinkedHashSet<String>().apply {
                add(item.id)
                allKeys.forEach { add(HubDatabaseHelper.notificationId(it)) }
            }
            val prevMeta = db.getReadMetadata(dbIds)
            lastUndoRecord = UndoDeleteRecord(rows = prevMeta)

            // Record fingerprint when deleting an SMS/dialer notification so a late-arriving
            // ContentProvider row from the 350ms debounced observer is auto-tombstoned instead of resurrecting.
            if (item.source == HubSource.NOTIFICATION &&
                (item.category == HubCategory.SMS ||
                    item.category == HubCategory.MISSED_CALL ||
                    item.category == HubCategory.CALL ||
                    HubDeduplicator.isSmsPackage(item.packageName, defaultSmsPackage) ||
                    HubDeduplicator.isDialerPackage(item.packageName, defaultDialerPackage))
            ) {
                recentDeletedFingerprints.add(
                    DeletedNotifFingerprint(
                        title = item.title,
                        body = item.body,
                        subText = item.subText,
                        timestampMs = item.timestampMs,
                        category = item.category,
                        deletedAtMs = System.currentTimeMillis(),
                    ),
                )
            }

            db.softDelete(dbIds)
            cancelLiveNotifications(allKeys)
            rebuildAndEmitLocked()
        }
    }

    fun undoLastDelete() {
        scope.launch {
            val record = lastUndoRecord ?: return@launch
            lastUndoRecord = null
            db.restoreSoftDeleted(record.rows)
            rebuildAndEmitLocked()
        }
    }

    fun mutePackage(packageName: String) {
        prefs.addHubMutedPackage(packageName)
        scope.launch {
            if ((activeFilter as? HubFilter.ByPackage)?.packageName == packageName) {
                activeFilter = HubFilter.All
            }
            rebuildAndEmitLocked()
        }
    }

    fun unmutePackage(packageName: String) {
        prefs.removeHubMutedPackage(packageName)
        scope.launch {
            rebuildAndEmitLocked()
        }
    }

    fun clearHistory() {
        scope.launch {
            lastUndoRecord = null
            recentDeletedFingerprints.clear()
            prefs.hubClearedBeforeMs = System.currentTimeMillis()
            if (activeFilter is HubFilter.ByPackage) {
                activeFilter = HubFilter.All
            }
            db.clearAllHistory()
            HubNotificationListenerService.getInstance()?.let { service ->
                syncLiveSnapshotsLocked(service.extractAllActiveSnapshots())
            }
            rebuildAndEmitLocked()
        }
    }

    fun getQuickActions(item: HubItem): List<HubQuickAction> {
        val key = item.replySbnKey ?: item.sbnKey ?: return emptyList()
        return liveHandles[key]?.quickActions.orEmpty()
    }

    /**
     * Fires an inline RemoteInput reply directly from BlackBerry Hub without leaving the launcher.
     * Uses Android 16 BAL opt-in and avoids racing with the target app by NOT prematurely canceling
     * the notification (the target app updates/clears it via direct-reply lifecycle).
     */
    fun sendInlineReply(item: HubItem, replyText: String): Boolean {
        val trimmed = replyText.trim()
        if (trimmed.isEmpty()) return false
        val key = item.replySbnKey ?: item.sbnKey ?: return false
        val replyAction = liveHandles[key]?.replyAction ?: return false

        return try {
            val resultsBundle = Bundle()
            for (input in replyAction.remoteInputs) {
                resultsBundle.putCharSequence(input.resultKey, trimmed)
            }
            val fillInIntent = Intent()
            RemoteInput.addResultsToIntent(replyAction.remoteInputs, fillInIntent, resultsBundle)
            val balOpts = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE,
                )
                .toBundle()
            replyAction.pendingIntent.send(context, 0, fillInIntent, null, null, null, balOpts)

            recentSelfReplies[key] = trimmed to System.currentTimeMillis()
            markReadInDbOnly(item)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Inline RemoteInput reply failed for ${item.id}", e)
            false
        }
    }

    fun triggerQuickAction(item: HubItem, action: HubQuickAction): Boolean {
        return try {
            val balOpts = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE,
                )
                .toBundle()
            action.pendingIntent.send(context, 0, null, null, null, null, balOpts)
            // Mark read in Hub DB without forcefully dismissing status-bar notification
            // (preserves non-dismissing actions like "Copy OTP", "Like", "Star")
            markReadInDbOnly(item)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Quick action '${action.label}' failed for ${item.id}", e)
            false
        }
    }

    /**
     * Opens the underlying conversation, call dialer, or notification PendingIntent and marks
     * the Hub item as read.
     */
    fun openItem(activityContext: Context, item: HubItem): Boolean {
        markRead(item, read = true)

        val liveKey = item.sbnKey ?: item.linkedSbnKeys.firstOrNull()
        val pendingIntent = liveKey?.let { liveHandles[it]?.contentIntent }
        if (pendingIntent != null) {
            try {
                val balOpts = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE,
                    )
                    .toBundle()
                pendingIntent.send(activityContext, 0, null, null, null, null, balOpts)
                return true
            } catch (e: Exception) {
                Log.w(TAG, "PendingIntent failed for ${item.id}, falling back", e)
            }
        }

        when (item.source) {
            HubSource.SMS, HubSource.MMS -> {
                if (openSmsConversation(activityContext, item)) return true
            }
            HubSource.CALL -> {
                if (openCallNumber(activityContext, item.contactAddress)) return true
            }
            HubSource.NOTIFICATION -> Unit
        }

        return launchPackage(activityContext, item.packageName, item.userId)
    }

    fun openCallNumber(activityContext: Context, number: String?): Boolean {
        val clean = number?.trim().orEmpty()
        val intent = if (clean.isNotEmpty()) {
            Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", clean, null))
        } else {
            Intent(Intent.ACTION_DIAL)
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            activityContext.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openSmsCompose(activityContext: Context, number: String?): Boolean {
        val clean = number?.trim().orEmpty()
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(clean)}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            activityContext.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openCalendarEvent(activityContext: Context, event: HubCalendarEvent) {
        try {
            val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.eventId)
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.beginMs)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.endMs)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activityContext.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open calendar event ${event.eventId}", e)
        }
    }

    fun isNotificationListenerGranted(): Boolean {
        return try {
            val component = HubNotificationListenerService.componentName(context)
            notificationManager.isNotificationListenerAccessGranted(component)
        } catch (_: Exception) {
            false
        }
    }

    fun isNotificationListenerConnected(): Boolean {
        return HubNotificationListenerService.getInstance() != null
    }

    private fun markReadInDbOnly(item: HubItem) {
        scope.launch {
            val allKeys = item.allSbnKeys()
            val dbIds = LinkedHashSet<String>().apply {
                add(item.id)
                allKeys.forEach { add(HubDatabaseHelper.notificationId(it)) }
            }
            db.setReadState(dbIds, read = true)
            rebuildAndEmitLocked()
        }
    }

    private fun isRecentSelfReplyEcho(snapshot: NotificationRecordSnapshot): Boolean {
        val now = System.currentTimeMillis()
        // Prune expired entries
        recentSelfReplies.entries.removeIf { now - it.value.second > SELF_REPLY_ECHO_TTL_MS }
        val entry = recentSelfReplies[snapshot.sbnKey] ?: return false
        val sentText = entry.first
        return snapshot.body.contains(sentText, ignoreCase = true)
    }

    private fun ensureDefaultListenerAccessOnce() {
        try {
            val component = HubNotificationListenerService.componentName(context)
            if (!notificationManager.isNotificationListenerAccessGranted(component)) {
                notificationManager.setNotificationListenerAccessGranted(component, true, false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to auto-grant notification listener access (user can enable in Settings)", e)
        }
    }

    private fun openSmsConversation(activityContext: Context, item: HubItem): Boolean {
        val addr = item.contactAddress?.trim().orEmpty()
        if (addr.isNotEmpty()) {
            try {
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(addr)}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activityContext.startActivity(intent)
                return true
            } catch (_: Exception) {
                // Fall through to thread URI
            }
        }
        if (item.threadId > 0L) {
            try {
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("content://mms-sms/conversations/${item.threadId}"),
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activityContext.startActivity(intent)
                return true
            } catch (_: Exception) {
                // Fall through
            }
        }
        return false
    }

    private fun launchPackage(activityContext: Context, packageName: String, userId: Int): Boolean {
        return try {
            val user = UserHandle.of(userId)
            val cn = launcherApps.getActivityList(packageName, user).firstOrNull()?.componentName
            if (cn != null) {
                launcherApps.startMainActivity(cn, user, null, null)
                true
            } else if (userId == Process.myUserHandle().identifier) {
                val launch = activityContext.packageManager.getLaunchIntentForPackage(packageName)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    activityContext.startActivity(launch)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun cancelLiveNotifications(sbnKeys: Set<String>) {
        if (sbnKeys.isEmpty()) return
        val service = HubNotificationListenerService.getInstance()
        for (key in sbnKeys) {
            val handle = liveHandles.remove(key)
            if (handle == null || handle.isClearable) {
                service?.cancelKeySafely(key)
            }
            db.markNotificationInactive(key, alsoMarkRead = true)
        }
    }

    private fun syncObservers() {
        val resolver = context.contentResolver

        val wantSms = prefs.hubIncludeSms && providerSync.hasPermission(Manifest.permission.READ_SMS)
        if (wantSms && !smsObserverRegistered) {
            runCatching {
                resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, smsObserver)
                smsObserverRegistered = true
            }
        } else if (!wantSms && smsObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(smsObserver) }
            smsObserverRegistered = false
        }

        if (wantSms && !mmsObserverRegistered) {
            runCatching {
                resolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, mmsObserver)
                mmsObserverRegistered = true
            }
        } else if (!wantSms && mmsObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(mmsObserver) }
            mmsObserverRegistered = false
        }

        val wantCalls = prefs.hubIncludeCalls && providerSync.hasPermission(Manifest.permission.READ_CALL_LOG)
        if (wantCalls && !callObserverRegistered) {
            runCatching {
                resolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, callObserver)
                callObserverRegistered = true
            }
        } else if (!wantCalls && callObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(callObserver) }
            callObserverRegistered = false
        }

        val wantCalendar = prefs.hubIncludeCalendar && providerSync.hasPermission(Manifest.permission.READ_CALENDAR)
        if (wantCalendar && !calendarObserverRegistered) {
            runCatching {
                resolver.registerContentObserver(CalendarContract.Events.CONTENT_URI, true, calendarObserver)
                calendarObserverRegistered = true
            }
        } else if (!wantCalendar && calendarObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(calendarObserver) }
            calendarObserverRegistered = false
        }

        val wantContacts = (prefs.hubIncludeSms || prefs.hubIncludeCalls) &&
            providerSync.hasPermission(Manifest.permission.READ_CONTACTS)
        if (wantContacts && !contactsObserverRegistered) {
            runCatching {
                resolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, contactsObserver)
                contactsObserverRegistered = true
            }
        } else if (!wantContacts && contactsObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(contactsObserver) }
            contactsObserverRegistered = false
        }
    }

    private fun scheduleProviderRefresh(delayMs: Long) {
        providerSyncJob?.cancel()
        providerSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            refreshDefaultPackages()
            syncAllProvidersLocked()
            pruneLocked()
            rebuildAndEmitLocked()
        }
    }

    private fun scheduleCalendarRefresh(delayMs: Long) {
        calendarSyncJob?.cancel()
        calendarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            refreshCalendarLocked()
            rebuildAndEmitLocked()
        }
    }

    private fun scheduleCoalescedEmitLocked() {
        emitCoalesceJob?.cancel()
        emitCoalesceJob = scope.launch {
            delay(EMIT_COALESCE_MS)
            rebuildAndEmitLocked()
        }
    }

    private fun refreshDefaultPackages() {
        defaultSmsPackage = providerSync.getDefaultSmsPackage()
        defaultDialerPackage = providerSync.getDefaultDialerPackage()
    }

    /**
     * Reconciles active notification handles in-place (no `.clear()` gap visible to UI thread).
     */
    private fun syncLiveSnapshotsLocked(snapshots: List<NotificationRecordSnapshot>) {
        val nextKeys = HashSet<String>(snapshots.size)
        for (snap in snapshots) {
            nextKeys.add(snap.sbnKey)
            liveHandles[snap.sbnKey] = snap.liveHandle
        }
        liveHandles.keys.retainAll(nextKeys)
        db.syncActiveNotifications(snapshots)
    }

    private fun syncAllProvidersLocked() {
        val cutoffMs = retentionCutoffMs()
        val now = System.currentTimeMillis()
        recentDeletedFingerprints.removeAll { now - it.deletedAtMs > DELETED_FINGERPRINT_TTL_MS }

        if (prefs.hubIncludeSms) {
            val smsItems = providerSync.querySmsAndMms(cutoffMs)
            if (smsItems != null) {
                val autoTombstones = findMatchingDeletedIds(smsItems)
                db.upsertProviderItems(setOf(HubSource.SMS, HubSource.MMS), smsItems, autoTombstones)
            }
        }
        if (prefs.hubIncludeCalls) {
            val callItems = providerSync.queryCallLog(cutoffMs)
            if (callItems != null) {
                val autoTombstones = findMatchingDeletedIds(callItems)
                db.upsertProviderItems(setOf(HubSource.CALL), callItems, autoTombstones)
            }
        }
    }

    private fun findMatchingDeletedIds(providerItems: List<HubItem>): Set<String> {
        if (recentDeletedFingerprints.isEmpty()) return emptySet()
        val matched = HashSet<String>()
        for (item in providerItems) {
            val hit = recentDeletedFingerprints.any { fp ->
                HubDeduplicator.matchesDeletedFingerprint(
                    providerItem = item,
                    deletedTitle = fp.title,
                    deletedBody = fp.body,
                    deletedSubText = fp.subText,
                    deletedTimestampMs = fp.timestampMs,
                    deletedCategory = fp.category,
                )
            }
            if (hit) matched.add(item.id)
        }
        return matched
    }

    private fun refreshCalendarLocked() {
        cachedCalendarEvents = if (prefs.hubIncludeCalendar) {
            providerSync.queryUpcomingCalendarEvents()
        } else {
            emptyList()
        }
    }

    private fun pruneLocked() {
        db.prune(retentionCutoffMs())
    }

    private fun retentionCutoffMs(): Long {
        val days = prefs.hubRetentionDays.coerceIn(1, 30)
        val retentionCutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days.toLong())
        return maxOf(retentionCutoff, prefs.hubClearedBeforeMs)
    }

    private fun rebuildAndEmitLocked() {
        val raw = db.loadVisibleItems()
        val fusedAll = HubDeduplicator.fuseAndDeduplicate(
            rawItems = raw,
            liveHandles = liveHandles,
            mutedPackages = prefs.hubMutedPackages,
            includeSms = prefs.hubIncludeSms,
            includeCalls = prefs.hubIncludeCalls,
            defaultSmsPackage = defaultSmsPackage,
            defaultDialerPackage = defaultDialerPackage,
        )

        // Pre-warm package icon LRU cache on IO thread so RecyclerView bind() stays 60fps
        val warmedKeys = HashSet<String>()
        for (item in fusedAll) {
            val key = item.badgeKey
            if (warmedKeys.add(key)) {
                iconLoader.getPackageIcon(item.packageName, item.userId)
            }
        }

        val unreadItems = fusedAll.filterNot { it.isRead }
        val unreadNotifCount = unreadItems.count { it.source == HubSource.NOTIFICATION }
        val unreadSmsCount = unreadItems.count { it.source == HubSource.SMS || it.source == HubSource.MMS }
        val unreadCallCount = unreadItems.count { it.source == HubSource.CALL }

        // Group accounts by (packageName, userId) for full Work Profile separation
        val appSummaries = fusedAll
            .groupBy { it.packageName to it.userId }
            .map { (pkgUser, pkgItems) ->
                val newest = pkgItems.first()
                HubAppSummary(
                    packageName = pkgUser.first,
                    appName = newest.appName,
                    userId = pkgUser.second,
                    totalCount = pkgItems.size,
                    unreadCount = pkgItems.count { !it.isRead },
                    category = newest.category,
                )
            }
            .sortedWith(compareByDescending<HubAppSummary> { it.unreadCount > 0 }.thenByDescending { it.totalCount })

        val filtered = when (val f = activeFilter) {
            HubFilter.All -> fusedAll
            HubFilter.Unread -> unreadItems
            HubFilter.Notifications -> fusedAll.filter { it.source == HubSource.NOTIFICATION }
            HubFilter.Sms -> fusedAll.filter { it.source == HubSource.SMS || it.source == HubSource.MMS }
            HubFilter.Calls -> fusedAll.filter { it.source == HubSource.CALL }
            is HubFilter.ByPackage -> fusedAll.filter {
                it.packageName == f.packageName && it.userId == f.userId
            }
        }

        val visibleUnreadCount = filtered.count { !it.isRead }
        val missingPerms = computeMissingPermissions()
        val granted = isNotificationListenerGranted()

        // Emit profile-aware unread keys (`packageName#userId`) for App Grid & Folder splat badges
        val myUserId = Process.myUserHandle().identifier
        val unreadKeys = LinkedHashSet<String>()
        for (item in unreadItems) {
            unreadKeys.add(item.badgeKey)
            if (item.source == HubSource.SMS || item.source == HubSource.MMS) {
                unreadKeys.add(HubItem.makeBadgeKey(defaultSmsPackage, myUserId))
            } else if (item.source == HubSource.CALL) {
                unreadKeys.add(HubItem.makeBadgeKey(defaultDialerPackage, myUserId))
            }
        }
        onUnreadPackagesChanged(unreadKeys)

        val peekItems = fusedAll.take(30)

        _uiState.value = HubUiState(
            items = filtered,
            peekItems = peekItems,
            totalItemCount = fusedAll.size,
            totalUnreadCount = unreadItems.size,
            visibleUnreadCount = visibleUnreadCount,
            unreadNotificationCount = unreadNotifCount,
            unreadSmsCount = unreadSmsCount,
            unreadCallCount = unreadCallCount,
            appSummaries = appSummaries,
            upcomingEvents = cachedCalendarEvents,
            activeFilter = activeFilter,
            listenerConnected = listenerConnected && HubNotificationListenerService.getInstance() != null,
            listenerGranted = granted,
            missingPermissions = missingPerms,
            calendarEnabled = prefs.hubIncludeCalendar,
        )
    }

    private fun computeMissingPermissions(): List<String> {
        val missing = mutableListOf<String>()
        if (prefs.hubIncludeSms && !providerSync.hasPermission(Manifest.permission.READ_SMS)) {
            missing.add(Manifest.permission.READ_SMS)
        }
        if (prefs.hubIncludeCalls && !providerSync.hasPermission(Manifest.permission.READ_CALL_LOG)) {
            missing.add(Manifest.permission.READ_CALL_LOG)
        }
        if (prefs.hubIncludeCalendar && !providerSync.hasPermission(Manifest.permission.READ_CALENDAR)) {
            missing.add(Manifest.permission.READ_CALENDAR)
        }
        if ((prefs.hubIncludeSms || prefs.hubIncludeCalls) &&
            !providerSync.hasPermission(Manifest.permission.READ_CONTACTS)
        ) {
            missing.add(Manifest.permission.READ_CONTACTS)
        }
        return missing
    }

    companion object {
        private const val TAG = "HubRepository"
        private const val EMIT_COALESCE_MS = 50L
        private const val SELF_REPLY_ECHO_TTL_MS = 20_000L
        private const val DELETED_FINGERPRINT_TTL_MS = 10_000L
    }
}
