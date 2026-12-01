/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.Manifest
import android.app.ActivityOptions
import android.app.DownloadManager
import android.app.NotificationManager
import android.app.PendingIntent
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
import android.provider.Settings
import android.provider.Telephony
import android.util.Log
import android.util.LruCache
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
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.nativecore.SearchHubDoc
import org.p26.bb10launcher.util.IconLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Single source of truth for the native built-in BlackBerry Hub.
 *
 * Implements the 4-layer BB10 × Android re-open chain so clicking a persisted item NEVER fails:
 * 1. Live or cached [PendingIntent] (`cachedContentIntents` survives Hub mark-read!)
 * 2. Deterministic system/provider URI (`smsto:`, `tel:`, `BluetoothOppTransferHistory`, `VIEW_DOWNLOADS`)
 * 3. Privileged `LauncherApps.startShortcut(packageName, conversationShortcutId, ...)`
 * 4. [HubOpenOutcome.ShowInHubDetail] — opens the native BB10 In-Hub Detail Viewer (`HubItemDetailView`).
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

    /**
     * Retains non-canceled [PendingIntent] tokens even after `markRead()` clears the status bar,
     * preventing premature destruction before the user opens a read Hub item.
     */
    private val cachedContentIntents = object : LruCache<String, PendingIntent>(256) {}

    private val recentSelfReplies = ConcurrentHashMap<String, Pair<String, Long>>()

    private val _uiState = MutableStateFlow(HubUiState())
    val uiState: StateFlow<HubUiState> = _uiState.asStateFlow()

    @Volatile
    var defaultSmsPackage: String = providerSync.getDefaultSmsPackage()
        private set

    @Volatile
    var defaultDialerPackage: String = providerSync.getDefaultDialerPackage()
        private set

    @Volatile
    private var modeEnabled = false
    private var started = false
    private var initialProviderSyncDone = false
    private var listenerConnected = false
    private var activeFilter: HubFilter = HubFilter.All
    private var searchQuery: String = ""
    private var cachedCalendarEvents: List<HubCalendarEvent> = emptyList()

    @Volatile
    private var cachedFusedAll: List<HubItem> = emptyList()

    @Volatile
    private var fusedDirty: Boolean = true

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
    private var bluetoothObserverRegistered = false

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
    private val bluetoothObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            scope.launch {
                if (!isBluetoothEnabledNow() && activeFilter == HubFilter.Bluetooth) {
                    val hasBtRows = cachedFusedAll.any { it.category == HubCategory.BLUETOOTH } ||
                        _uiState.value.items.any { it.category == HubCategory.BLUETOOTH }
                    if (!hasBtRows) activeFilter = HubFilter.All
                }
                rebuildAndEmitLocked()
            }
        }
    }

    fun start() {
        setModeEnabled(true)
    }

    fun setModeEnabled(enabled: Boolean) {
        if (enabled) {
            if (modeEnabled && started) return
            modeEnabled = true
            started = true

            ensureDefaultListenerAccessOnce()
            syncObservers()

            scope.launch {
                if (!modeEnabled) return@launch
                fusedDirty = true
                refreshDefaultPackages()
                HubNotificationListenerService.getInstance()?.let { service ->
                    listenerConnected = true
                    syncLiveSnapshotsLocked(service.extractAllActiveSnapshots())
                }
                syncAllProvidersLocked(markNewUnreadAsUnseen = initialProviderSyncDone)
                initialProviderSyncDone = true
                refreshCalendarLocked()
                pruneLocked()
                rebuildAndEmitLocked()
            }
        } else {
            hibernate()
        }
    }

    private fun hibernate() {
        modeEnabled = false
        started = false
        listenerConnected = false

        unregisterAllObservers()

        providerSyncJob?.cancel()
        providerSyncJob = null
        calendarSyncJob?.cancel()
        calendarSyncJob = null
        emitCoalesceJob?.cancel()
        emitCoalesceJob = null

        liveHandles.clear()
        recentSelfReplies.clear()
        HubPeekService.onModeDisabled()

        scope.launch {
            if (modeEnabled) return@launch
            runCatching { db.markAllNotificationsInactive() }
            onUnreadPackagesChanged(emptySet())
        }
    }

    fun onLauncherResumed() {
        if (!modeEnabled) return
        syncObservers()
        scheduleProviderRefresh(120L)
        scheduleCalendarRefresh(180L)
    }

    fun onPrefsChanged() {
        if (!modeEnabled) return
        syncObservers()
        scope.launch {
            if (!modeEnabled) return@launch
            fusedDirty = true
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
            syncAllProvidersLocked(markNewUnreadAsUnseen = false)
            pruneLocked()
            rebuildAndEmitLocked()
        }
    }

    fun refreshNow() {
        if (!modeEnabled) return
        syncObservers()
        scope.launch {
            if (!modeEnabled) return@launch
            fusedDirty = true
            refreshDefaultPackages()
            HubNotificationListenerService.getInstance()?.let { service ->
                listenerConnected = true
                syncLiveSnapshotsLocked(service.extractAllActiveSnapshots())
            }
            syncAllProvidersLocked(markNewUnreadAsUnseen = false)
            refreshCalendarLocked()
            pruneLocked()
            rebuildAndEmitLocked()
        }
    }

    fun onListenerConnected(snapshots: List<NotificationRecordSnapshot>) {
        if (!modeEnabled) return
        scope.launch {
            if (!modeEnabled) return@launch
            listenerConnected = true
            fusedDirty = true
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
            runCatching { db.markAllNotificationsInactive() }
            fusedDirty = true
            if (modeEnabled) {
                rebuildAndEmitLocked()
            }
        }
    }

    fun onNotificationPosted(snapshot: NotificationRecordSnapshot) {
        if (!modeEnabled) return
        scope.launch {
            if (!modeEnabled) return@launch
            listenerConnected = true
            liveHandles[snapshot.sbnKey] = snapshot.liveHandle
            snapshot.liveHandle.contentIntent?.let { pi ->
                cachedContentIntents.put(snapshot.sbnKey, pi)
            }

            val effectiveSnap = if (!snapshot.isSelfSent && isRecentSelfReplyEcho(snapshot)) {
                snapshot.copy(isSelfSent = true)
            } else {
                snapshot
            }
            db.upsertNotification(effectiveSnap, markNewAsUnseen = true)
            fusedDirty = true
            scheduleCoalescedEmitLocked()
        }
    }

    fun onNotificationRemoved(sbnKey: String, clickedOrAppHandled: Boolean, reason: Int) {
        scope.launch {
            liveHandles.remove(sbnKey)
            if (reason == android.service.notification.NotificationListenerService.REASON_APP_CANCEL ||
                reason == android.service.notification.NotificationListenerService.REASON_APP_CANCEL_ALL
            ) {
                // Target app explicitly dismissed its own notification -> drop stale PendingIntent
                cachedContentIntents.remove(sbnKey)
            }
            runCatching { db.onNotificationRemoved(sbnKey, alsoMarkRead = clickedOrAppHandled) }
            fusedDirty = true
            if (modeEnabled) {
                scheduleCoalescedEmitLocked()
            }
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

    fun setSearchQuery(query: String) {
        val cleaned = query.trim()
        scope.launch {
            if (searchQuery != cleaned) {
                searchQuery = cleaned
                rebuildAndEmitLocked()
            }
        }
    }

    fun findItemById(id: String): HubItem? {
        if (id.isEmpty()) return null
        return cachedFusedAll.firstOrNull { it.id == id }
            ?: _uiState.value.items.firstOrNull { it.id == id }
    }

    /**
     * Clears the unseen Red Splat (`*`) indicator on `☰` and Left Drawer category tabs when the
     * user opens the drawer or acknowledges new Hub items.
     */
    fun markAllSeen() {
        scope.launch {
            if (db.markAllSeen()) {
                fusedDirty = true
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
            db.setReadState(dbIds, read = read, explicitUserMarkUnread = !read)
            fusedDirty = true
            if (read) {
                cancelLiveStatusBarOnly(allKeys, evictCachedIntent = false)
            }
            rebuildAndEmitLocked()
        }
    }

    fun markItemsRead(items: Collection<HubItem>, read: Boolean) {
        if (items.isEmpty()) return
        scope.launch {
            val dbIds = LinkedHashSet<String>()
            val sbnKeys = LinkedHashSet<String>()
            for (item in items) {
                dbIds.add(item.id)
                val keys = item.allSbnKeys()
                sbnKeys.addAll(keys)
                keys.forEach { dbIds.add(HubDatabaseHelper.notificationId(it)) }
            }
            db.setReadState(dbIds, read = read, explicitUserMarkUnread = !read)
            fusedDirty = true
            if (read) {
                cancelLiveStatusBarOnly(sbnKeys, evictCachedIntent = false)
            }
            rebuildAndEmitLocked()
        }
    }

    fun markPriorRead(cutoffTimestampMs: Long) {
        scope.launch {
            val keys = db.markPriorRead(cutoffTimestampMs)
            fusedDirty = true
            cancelLiveStatusBarOnly(keys, evictCachedIntent = false)
            rebuildAndEmitLocked()
        }
    }

    fun markAllRead(currentFilterOnly: Boolean = false) {
        scope.launch {
            if (!currentFilterOnly) {
                val activeKeys = db.markAllVisibleRead()
                fusedDirty = true
                cancelLiveStatusBarOnly(activeKeys, evictCachedIntent = false)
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
            db.setReadState(dbIds, read = true, explicitUserMarkUnread = false)
            fusedDirty = true
            cancelLiveStatusBarOnly(sbnKeys, evictCachedIntent = false)
            rebuildAndEmitLocked()
        }
    }

    fun deleteItem(item: HubItem) {
        deleteItems(listOf(item))
    }

    fun deleteItems(items: Collection<HubItem>) {
        if (items.isEmpty()) return
        scope.launch {
            val dbIds = LinkedHashSet<String>()
            val allKeys = LinkedHashSet<String>()
            val now = System.currentTimeMillis()

            for (item in items) {
                val keys = item.allSbnKeys()
                allKeys.addAll(keys)
                dbIds.add(item.id)
                keys.forEach { dbIds.add(HubDatabaseHelper.notificationId(it)) }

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
                            deletedAtMs = now,
                        ),
                    )
                }
            }

            val prevMeta = db.getReadMetadata(dbIds)
            lastUndoRecord = UndoDeleteRecord(rows = prevMeta)

            db.softDelete(dbIds)
            fusedDirty = true
            cancelLiveStatusBarOnly(allKeys, evictCachedIntent = true)
            rebuildAndEmitLocked()
        }
    }

    fun undoLastDelete() {
        scope.launch {
            val record = lastUndoRecord ?: return@launch
            lastUndoRecord = null
            db.restoreSoftDeleted(record.rows)
            fusedDirty = true
            rebuildAndEmitLocked()
        }
    }

    fun mutePackage(packageName: String) {
        prefs.addHubMutedPackage(packageName)
        scope.launch {
            fusedDirty = true
            if ((activeFilter as? HubFilter.ByPackage)?.packageName == packageName) {
                activeFilter = HubFilter.All
            }
            rebuildAndEmitLocked()
        }
    }

    fun unmutePackage(packageName: String) {
        prefs.removeHubMutedPackage(packageName)
        scope.launch {
            fusedDirty = true
            rebuildAndEmitLocked()
        }
    }

    fun clearHistory() {
        scope.launch {
            lastUndoRecord = null
            recentDeletedFingerprints.clear()
            cachedContentIntents.evictAll()
            prefs.hubClearedBeforeMs = System.currentTimeMillis()
            if (activeFilter is HubFilter.ByPackage) {
                activeFilter = HubFilter.All
            }
            db.clearAllHistory()
            fusedDirty = true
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

    fun sendInlineReply(item: HubItem, replyText: String): Boolean {
        val trimmed = replyText.trim()
        if (trimmed.isEmpty()) return false
        val key = item.replySbnKey ?: item.sbnKey
        val replyAction = if (key != null) liveHandles[key]?.replyAction else null

        if (replyAction != null && key != null) {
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

        // For historical SMS items without an active RemoteInput notification, hand off pre-filled
        // SMS body cleanly to the default SMS composer!
        if ((item.source == HubSource.SMS || item.source == HubSource.MMS) &&
            !item.contactAddress.isNullOrBlank()
        ) {
            return try {
                val intent = Intent(
                    Intent.ACTION_SENDTO,
                    Uri.parse("smsto:${Uri.encode(item.contactAddress)}"),
                ).apply {
                    putExtra("sms_body", trimmed)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                markReadInDbOnly(item)
                true
            } catch (_: Exception) {
                false
            }
        }
        return false
    }

    fun triggerQuickAction(
        activityContext: Context,
        item: HubItem,
        action: HubQuickAction,
    ): Boolean {
        return try {
            val balOpts = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE,
                )
                .toBundle()
            action.pendingIntent.send(activityContext, 0, null, null, null, null, balOpts)
            markReadInDbOnly(item)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Quick action '${action.label}' failed for ${item.id}", e)
            false
        }
    }

    /**
     * Executes the 4-layer BB10 × Android re-open chain when a Hub row is tapped:
     * 1. Live or cached [PendingIntent] (if still valid)
     * 2. Deterministic system/provider URI (`SMS`, `CALL`, `BLUETOOTH` history, `DOWNLOADS`)
     * 3. Privileged `LauncherApps.startShortcut(packageName, conversationShortcutId, ...)`
     * 4. [HubOpenOutcome.ShowInHubDetail] — opens the native BB10 In-Hub Detail Viewer!
     */
    fun openItem(activityContext: Context, item: HubItem): HubOpenOutcome {
        val allKeys = item.allSbnKeys()

        // Capture live/cached PendingIntent synchronously BEFORE scheduling async read/cancel
        var liveHandle: LiveNotificationHandle? = null
        var matchedKey: String? = null
        var pendingIntent: PendingIntent? = null
        for (k in allKeys) {
            val h = liveHandles[k]
            if (h?.contentIntent != null) {
                liveHandle = h
                matchedKey = k
                pendingIntent = h.contentIntent
                break
            }
        }
        if (pendingIntent == null) {
            for (k in allKeys) {
                val cached = cachedContentIntents.get(k)
                if (cached != null) {
                    matchedKey = k
                    pendingIntent = cached
                    break
                }
            }
        }

        // Layer 1: Live or still-valid cached PendingIntent
        if (pendingIntent != null) {
            try {
                val balOpts = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE,
                    )
                    .toBundle()
                pendingIntent.send(activityContext, 0, null, null, null, null, balOpts)
                if (liveHandle?.autoCancelOnTap == true && matchedKey != null) {
                    cachedContentIntents.remove(matchedKey)
                }
                markRead(item, read = true)
                return HubOpenOutcome.LaunchedExternal
            } catch (e: PendingIntent.CanceledException) {
                matchedKey?.let { cachedContentIntents.remove(it) }
                Log.i(TAG, "PendingIntent already consumed for ${item.id}, falling through to BB10 chain")
            } catch (e: Exception) {
                matchedKey?.let { cachedContentIntents.remove(it) }
                Log.w(TAG, "PendingIntent failed for ${item.id}, falling through", e)
            }
        }

        markRead(item, read = true)

        // Layer 2: Deterministic Provider / System History Intents (work forever!)
        when (item.source) {
            HubSource.SMS, HubSource.MMS -> {
                if (openSmsConversation(activityContext, item)) {
                    return HubOpenOutcome.LaunchedExternal
                }
            }
            HubSource.CALL -> {
                if (openCallNumber(activityContext, item.contactAddress)) {
                    return HubOpenOutcome.LaunchedExternal
                }
            }
            HubSource.NOTIFICATION -> {
                if (item.category == HubCategory.BLUETOOTH && openBluetoothReceivedFiles(activityContext)) {
                    return HubOpenOutcome.LaunchedExternal
                }
                if (item.category == HubCategory.DOWNLOAD && openSystemDownloads(activityContext)) {
                    return HubOpenOutcome.LaunchedExternal
                }
            }
        }

        // Layer 3: Privileged Conversation Shortcut deep-link (Telegram, WhatsApp, Signal, Messages)
        val shortcutId = item.conversationShortcutId
        if (!shortcutId.isNullOrBlank()) {
            if (launchConversationShortcut(item.packageName, shortcutId, item.userId)) {
                return HubOpenOutcome.LaunchedExternal
            }
        }

        // Layer 4: Authentic BB10 In-Hub Detail Viewer (never a dead click or blind cold launch!)
        return HubOpenOutcome.ShowInHubDetail(item.copy(isRead = true, isUnseen = false))
    }

    fun canLaunchPackageExternally(item: HubItem): Boolean {
        if (item.category == HubCategory.BLUETOOTH || item.category == HubCategory.DOWNLOAD) {
            return true
        }
        if (!item.conversationShortcutId.isNullOrBlank()) return true
        return try {
            val user = UserHandle.of(item.userId)
            launcherApps.getActivityList(item.packageName, user).isNotEmpty() ||
                (item.userId == Process.myUserHandle().identifier &&
                    context.packageManager.getLaunchIntentForPackage(item.packageName) != null)
        } catch (_: Exception) {
            false
        }
    }

    fun launchItemTargetAppExplicitly(activityContext: Context, item: HubItem): Boolean {
        if (item.category == HubCategory.BLUETOOTH && openBluetoothReceivedFiles(activityContext)) {
            return true
        }
        if (item.category == HubCategory.DOWNLOAD && openSystemDownloads(activityContext)) {
            return true
        }
        val shortcutId = item.conversationShortcutId
        if (!shortcutId.isNullOrBlank() && launchConversationShortcut(item.packageName, shortcutId, item.userId)) {
            return true
        }
        return launchPackage(activityContext, item.packageName, item.userId)
    }

    fun launchConversationShortcut(packageName: String, shortcutId: String, userId: Int): Boolean {
        return try {
            launcherApps.startShortcut(
                packageName,
                shortcutId,
                null,
                null,
                UserHandle.of(userId),
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "startShortcut failed for $packageName/$shortcutId", e)
            false
        }
    }

    fun openBluetoothReceivedFiles(activityContext: Context): Boolean {
        val btPackages = listOf("com.android.bluetooth", "com.google.android.bluetooth")
        for (btPkg in btPackages) {
            try {
                val intent = Intent("android.btopp.intent.action.OPEN_INBOUND").apply {
                    setPackage(btPkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                activityContext.startActivity(intent)
                return true
            } catch (_: Exception) {
            }
            try {
                val intent = Intent().apply {
                    setClassName(btPkg, "com.android.bluetooth.opp.BluetoothOppTransferHistory")
                    action = "android.btopp.intent.action.OPEN_INBOUND"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                activityContext.startActivity(intent)
                return true
            } catch (_: Exception) {
            }
        }
        return try {
            activityContext.startActivity(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openSystemDownloads(activityContext: Context): Boolean {
        return try {
            activityContext.startActivity(
                Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            true
        } catch (_: Exception) {
            false
        }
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

    fun openSmsCompose(activityContext: Context, number: String? = null): Boolean {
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

    fun openAddOrViewContact(activityContext: Context, number: String?, viewExisting: Boolean): Boolean {
        val clean = number?.trim().orEmpty()
        if (clean.isEmpty()) return false
        if (viewExisting && providerSync.hasPermission(Manifest.permission.READ_CONTACTS)) {
            try {
                val lookupUri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(clean),
                )
                context.contentResolver.query(
                    lookupUri,
                    arrayOf(ContactsContract.PhoneLookup._ID, ContactsContract.PhoneLookup.LOOKUP_KEY),
                    null,
                    null,
                    null,
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val contactUri = ContactsContract.Contacts.getLookupUri(c.getLong(0), c.getString(1))
                        if (contactUri != null) {
                            activityContext.startActivity(
                                Intent(Intent.ACTION_VIEW, contactUri).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                },
                            )
                            return true
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return try {
            val intent = Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
                type = ContactsContract.Contacts.CONTENT_ITEM_TYPE
                putExtra(ContactsContract.Intents.Insert.PHONE, clean)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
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

    private fun isBluetoothEnabledNow(): Boolean {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BLUETOOTH_ON, 0) != 0
        } catch (_: Exception) {
            false
        }
    }

    fun recordSelfReply(sbnKey: String, replyText: String) {
        val trimmed = replyText.trim()
        if (sbnKey.isEmpty() || trimmed.isEmpty()) return
        recentSelfReplies[sbnKey] = trimmed to System.currentTimeMillis()
        markReadBySbnKeyInDbOnly(sbnKey)
    }

    fun hasRecentSelfReplyEcho(sbnKey: String, body: String): Boolean {
        if (sbnKey.isEmpty() || body.isEmpty()) return false
        val now = System.currentTimeMillis()
        recentSelfReplies.entries.removeIf { now - it.value.second > SELF_REPLY_ECHO_TTL_MS }
        val entry = recentSelfReplies[sbnKey] ?: return false
        return body.contains(entry.first, ignoreCase = true)
    }

    fun markReadBySbnKeyInDbOnly(sbnKey: String) {
        if (sbnKey.isEmpty()) return
        scope.launch {
            val dbIds = LinkedHashSet<String>().apply {
                add(HubDatabaseHelper.notificationId(sbnKey))
                cachedFusedAll.firstOrNull { sbnKey in it.allSbnKeys() }?.let { matched ->
                    add(matched.id)
                    matched.allSbnKeys().forEach { add(HubDatabaseHelper.notificationId(it)) }
                }
            }
            db.setReadState(dbIds, read = true, explicitUserMarkUnread = false)
            fusedDirty = true
            if (modeEnabled) {
                rebuildAndEmitLocked()
            }
        }
    }

    private fun markReadInDbOnly(item: HubItem) {
        scope.launch {
            val allKeys = item.allSbnKeys()
            val dbIds = LinkedHashSet<String>().apply {
                add(item.id)
                allKeys.forEach { add(HubDatabaseHelper.notificationId(it)) }
            }
            db.setReadState(dbIds, read = true, explicitUserMarkUnread = false)
            fusedDirty = true
            if (modeEnabled) {
                rebuildAndEmitLocked()
            }
        }
    }

    private fun isRecentSelfReplyEcho(snapshot: NotificationRecordSnapshot): Boolean {
        return hasRecentSelfReplyEcho(snapshot.sbnKey, snapshot.body)
    }

    private fun ensureDefaultListenerAccessOnce() {
        try {
            val component = HubNotificationListenerService.componentName(context)
            if (!notificationManager.isNotificationListenerAccessGranted(component)) {
                notificationManager.setNotificationListenerAccessGranted(component, true, false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to auto-grant notification listener access", e)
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
            }
        }
        return false
    }

    fun launchPackage(activityContext: Context, packageName: String, userId: Int): Boolean {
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

    private fun cancelLiveStatusBarOnly(sbnKeys: Set<String>, evictCachedIntent: Boolean) {
        if (sbnKeys.isEmpty()) return
        fusedDirty = true
        val service = HubNotificationListenerService.getInstance()
        for (key in sbnKeys) {
            val handle = liveHandles[key]
            if (evictCachedIntent) {
                cachedContentIntents.remove(key)
            }
            if (handle == null || handle.isClearable) {
                liveHandles.remove(key)
                service?.cancelKeySafely(key)
                db.onNotificationRemoved(key, alsoMarkRead = true)
            }
        }
    }

    private fun unregisterAllObservers() {
        val resolver = context.contentResolver
        if (smsObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(smsObserver) }
            smsObserverRegistered = false
        }
        if (mmsObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(mmsObserver) }
            mmsObserverRegistered = false
        }
        if (callObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(callObserver) }
            callObserverRegistered = false
        }
        if (calendarObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(calendarObserver) }
            calendarObserverRegistered = false
        }
        if (contactsObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(contactsObserver) }
            contactsObserverRegistered = false
        }
        if (bluetoothObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(bluetoothObserver) }
            bluetoothObserverRegistered = false
        }
    }

    private fun syncObservers() {
        if (!modeEnabled) return
        val resolver = context.contentResolver

        if (!bluetoothObserverRegistered) {
            runCatching {
                resolver.registerContentObserver(
                    Settings.Global.getUriFor(Settings.Global.BLUETOOTH_ON),
                    false,
                    bluetoothObserver,
                )
                bluetoothObserverRegistered = true
            }
        }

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
        if (!modeEnabled) return
        providerSyncJob?.cancel()
        providerSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (!modeEnabled) return@launch
            refreshDefaultPackages()
            syncAllProvidersLocked(markNewUnreadAsUnseen = initialProviderSyncDone)
            pruneLocked()
            rebuildAndEmitLocked()
        }
    }

    private fun scheduleCalendarRefresh(delayMs: Long) {
        if (!modeEnabled) return
        calendarSyncJob?.cancel()
        calendarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (!modeEnabled) return@launch
            refreshCalendarLocked()
            rebuildAndEmitLocked()
        }
    }

    private fun scheduleCoalescedEmitLocked(delayMs: Long = EMIT_COALESCE_MS) {
        if (!modeEnabled) return
        emitCoalesceJob?.cancel()
        emitCoalesceJob = scope.launch {
            delay(delayMs)
            if (!modeEnabled) return@launch
            rebuildAndEmitLocked()
        }
    }

    private fun refreshDefaultPackages() {
        defaultSmsPackage = providerSync.getDefaultSmsPackage()
        defaultDialerPackage = providerSync.getDefaultDialerPackage()
    }

    private fun syncLiveSnapshotsLocked(snapshots: List<NotificationRecordSnapshot>) {
        val nextKeys = HashSet<String>(snapshots.size)
        for (snap in snapshots) {
            nextKeys.add(snap.sbnKey)
            liveHandles[snap.sbnKey] = snap.liveHandle
            snap.liveHandle.contentIntent?.let { pi ->
                cachedContentIntents.put(snap.sbnKey, pi)
            }
        }
        liveHandles.keys.retainAll(nextKeys)
        db.syncActiveNotifications(snapshots)
        fusedDirty = true
    }

    private fun syncAllProvidersLocked(markNewUnreadAsUnseen: Boolean) {
        val cutoffMs = retentionCutoffMs()
        val now = System.currentTimeMillis()
        recentDeletedFingerprints.removeAll { now - it.deletedAtMs > DELETED_FINGERPRINT_TTL_MS }

        if (prefs.hubIncludeSms) {
            val smsItems = providerSync.querySmsAndMms(cutoffMs)
            if (smsItems != null) {
                val autoTombstones = findMatchingDeletedIds(smsItems)
                db.upsertProviderItems(
                    sourceFilter = setOf(HubSource.SMS, HubSource.MMS),
                    items = smsItems,
                    autoTombstoneIds = autoTombstones,
                    markNewUnreadAsUnseen = markNewUnreadAsUnseen,
                )
                fusedDirty = true
            }
        }
        if (prefs.hubIncludeCalls) {
            val callItems = providerSync.queryCallLog(cutoffMs)
            if (callItems != null) {
                val autoTombstones = findMatchingDeletedIds(callItems)
                db.upsertProviderItems(
                    sourceFilter = setOf(HubSource.CALL),
                    items = callItems,
                    autoTombstoneIds = autoTombstones,
                    markNewUnreadAsUnseen = markNewUnreadAsUnseen,
                )
                fusedDirty = true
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
        fusedDirty = true
    }

    private fun retentionCutoffMs(): Long {
        val days = prefs.hubRetentionDays.coerceIn(1, 30)
        val retentionCutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days.toLong())
        return maxOf(retentionCutoff, prefs.hubClearedBeforeMs)
    }

    private fun rebuildAndEmitLocked() {
        val fusedAll = if (fusedDirty) {
            val dbRows = db.loadVisibleItems()
            val computed = HubDeduplicator.fuseAndDeduplicate(
                rawItems = dbRows,
                liveHandles = liveHandles,
                mutedPackages = prefs.hubMutedPackages,
                includeSms = prefs.hubIncludeSms,
                includeCalls = prefs.hubIncludeCalls,
                defaultSmsPackage = defaultSmsPackage,
                defaultDialerPackage = defaultDialerPackage,
            )
            cachedFusedAll = computed
            fusedDirty = false

            val warmedKeys = HashSet<String>()
            val searchDocs = ArrayList<SearchHubDoc>(computed.size)
            for (item in computed) {
                val key = item.badgeKey
                if (warmedKeys.add(key)) {
                    iconLoader.getPackageIcon(item.packageName, item.userId)
                }
                searchDocs.add(
                    SearchHubDoc(
                        id = item.id,
                        categoryOrdinal = item.category.ordinal,
                        isRead = item.isRead,
                        isPriority = item.isPriority,
                        timestampMs = item.timestampMs,
                        title = item.title.ifBlank { item.appName },
                        body = collapseSingleLine(item.body),
                        appName = item.appName,
                        contactAddress = item.contactAddress.orEmpty(),
                        smartCode = item.otpCode.orEmpty(),
                    ),
                )
            }
            BB10NativeCore.syncHubDocs(searchDocs)
            computed
        } else {
            cachedFusedAll
        }

        val unreadItems = fusedAll.filterNot { it.isRead }
        val unreadPrioCount = unreadItems.count { it.isPriority }
        val unreadNotifCount = unreadItems.count {
            it.source == HubSource.NOTIFICATION && it.category != HubCategory.BLUETOOTH
        }
        val unreadSmsCount = unreadItems.count { it.source == HubSource.SMS || it.source == HubSource.MMS }
        val unreadCallCount = unreadItems.count { it.source == HubSource.CALL }
        val unreadBtCount = unreadItems.count { it.category == HubCategory.BLUETOOTH }

        val hasUnseenNotif = unreadItems.any {
            it.isUnseen && it.source == HubSource.NOTIFICATION && it.category != HubCategory.BLUETOOTH
        }
        val hasUnseenSms = unreadItems.any {
            it.isUnseen && (it.source == HubSource.SMS || it.source == HubSource.MMS)
        }
        val hasUnseenCall = unreadItems.any { it.isUnseen && it.source == HubSource.CALL }
        val hasUnseenBt = unreadItems.any { it.isUnseen && it.category == HubCategory.BLUETOOTH }
        val hasAnyUnseen = unreadItems.any { it.isUnseen }

        var peekGeneral = 0
        var peekEmail = 0
        var peekSms = 0
        var peekMessage = 0
        var peekMissedCall = 0
        for (item in unreadItems) {
            when {
                item.source == HubSource.CALL || item.category == HubCategory.MISSED_CALL -> peekMissedCall++
                item.source == HubSource.SMS || item.source == HubSource.MMS || item.category == HubCategory.SMS -> peekSms++
                item.category == HubCategory.EMAIL -> peekEmail++
                item.category == HubCategory.MESSAGE -> peekMessage++
                else -> peekGeneral++
            }
        }
        val peekCounts = HubPeekCounts(
            generalCount = peekGeneral,
            emailCount = peekEmail,
            smsCount = peekSms,
            messageCount = peekMessage,
            missedCallCount = peekMissedCall,
        )

        // Exclude SMS, Dialer, and Bluetooth from duplicate per-app account rows (they already
        // have dedicated native BB10 category tabs in the Left Drawer!)
        val appSummaries = fusedAll
            .filterNot {
                it.source == HubSource.SMS ||
                    it.source == HubSource.MMS ||
                    it.source == HubSource.CALL ||
                    it.category == HubCategory.BLUETOOTH ||
                    HubDeduplicator.isSmsPackage(it.packageName, defaultSmsPackage) ||
                    HubDeduplicator.isDialerPackage(it.packageName, defaultDialerPackage)
            }
            .groupBy { it.packageName to it.userId }
            .map { (pkgUser, pkgItems) ->
                val newest = pkgItems.first()
                HubAppSummary(
                    packageName = pkgUser.first,
                    appName = newest.appName,
                    userId = pkgUser.second,
                    totalCount = pkgItems.size,
                    unreadCount = pkgItems.count { !it.isRead },
                    hasUnseen = pkgItems.any { !it.isRead && it.isUnseen },
                    category = newest.category,
                )
            }
            .sortedWith(
                compareByDescending<HubAppSummary> { it.unreadCount > 0 }
                    .thenByDescending { it.totalCount },
            )

        val tabFiltered = when (val f = activeFilter) {
            HubFilter.All -> fusedAll
            HubFilter.Priority -> fusedAll.filter { it.isPriority || !it.isRead }
            HubFilter.Unread -> unreadItems
            HubFilter.Notifications -> fusedAll.filter {
                it.source == HubSource.NOTIFICATION && it.category != HubCategory.BLUETOOTH
            }
            HubFilter.Sms -> fusedAll.filter { it.source == HubSource.SMS || it.source == HubSource.MMS }
            HubFilter.Calls -> fusedAll.filter { it.source == HubSource.CALL }
            HubFilter.Bluetooth -> fusedAll.filter { it.category == HubCategory.BLUETOOTH }
            is HubFilter.ByPackage -> fusedAll.filter {
                it.packageName == f.packageName && it.userId == f.userId
            }
        }

        val filtered: List<HubItem>
        val searchHighlights: Map<String, HubRowHighlight>
        if (searchQuery.isEmpty()) {
            filtered = tabFiltered
            searchHighlights = emptyMap()
        } else {
            val hits = BB10NativeCore.searchHub(searchQuery, limit = 250)
            if (hits.isEmpty() || tabFiltered.isEmpty()) {
                filtered = emptyList()
                searchHighlights = emptyMap()
            } else {
                val tabById = HashMap<String, HubItem>(tabFiltered.size * 2)
                for (item in tabFiltered) {
                    tabById[item.id] = item
                }
                val matched = ArrayList<HubItem>(minOf(hits.size, tabFiltered.size))
                val highlights = HashMap<String, HubRowHighlight>(hits.size * 2)
                for (hit in hits) {
                    val item = tabById[hit.id] ?: continue
                    matched.add(item)
                    if (hit.titleSpans.isNotEmpty() || hit.bodySpans.isNotEmpty()) {
                        highlights[item.id] = HubRowHighlight(
                            titleRanges = hit.titleSpans,
                            bodyRanges = hit.bodySpans,
                        )
                    }
                }
                filtered = matched
                searchHighlights = highlights
            }
        }

        val showBtTab = isBluetoothEnabledNow() || fusedAll.any { it.category == HubCategory.BLUETOOTH }
        val visibleUnreadCount = filtered.count { !it.isRead }
        val missingPerms = computeMissingPermissions()
        val granted = isNotificationListenerGranted()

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
            unreadPriorityCount = unreadPrioCount,
            unreadNotificationCount = unreadNotifCount,
            unreadSmsCount = unreadSmsCount,
            unreadCallCount = unreadCallCount,
            unreadBluetoothCount = unreadBtCount,
            hasAnyUnseen = hasAnyUnseen,
            hasUnseenNotifications = hasUnseenNotif,
            hasUnseenSms = hasUnseenSms,
            hasUnseenCalls = hasUnseenCall,
            hasUnseenBluetooth = hasUnseenBt,
            showBluetoothTab = showBtTab,
            peekCounts = peekCounts,
            appSummaries = appSummaries,
            upcomingEvents = cachedCalendarEvents,
            activeFilter = activeFilter,
            searchQuery = searchQuery,
            searchHighlights = searchHighlights,
            listenerConnected = listenerConnected && HubNotificationListenerService.getInstance() != null,
            listenerGranted = granted,
            missingPermissions = missingPerms,
            calendarEnabled = prefs.hubIncludeCalendar,
        )
    }

    private fun collapseSingleLine(raw: String): String {
        if (raw.isEmpty()) return ""
        var hasNewlineOrTab = false
        for (ch in raw) {
            if (ch == '\n' || ch == '\r' || ch == '\t') {
                hasNewlineOrTab = true
                break
            }
        }
        val normalized = if (hasNewlineOrTab) {
            buildString(raw.length) {
                var prevSpace = false
                for (ch in raw) {
                    val isWs = ch == '\n' || ch == '\r' || ch == '\t' || ch == ' '
                    if (isWs) {
                        if (!prevSpace && isNotEmpty()) {
                            append(' ')
                            prevSpace = true
                        }
                    } else {
                        append(ch)
                        prevSpace = false
                    }
                }
            }
        } else {
            raw
        }
        return normalized.trim()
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
        private const val EMIT_COALESCE_MS = 45L
        private const val SELF_REPLY_ECHO_TTL_MS = 20_000L
        private const val DELETED_FINGERPRINT_TTL_MS = 10_000L
    }
}
