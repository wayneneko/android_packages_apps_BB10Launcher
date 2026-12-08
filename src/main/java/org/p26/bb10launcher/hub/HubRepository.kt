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
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import android.provider.VoicemailContract
import android.service.notification.NotificationListenerService
import android.text.format.DateFormat
import android.util.Log
import android.util.LruCache
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.nativecore.SearchHubDoc
import org.p26.bb10launcher.util.IconLoader
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Single source of truth for the native built-in BlackBerry Hub (Phase 1 + Phase 2).
 *
 * Implements:
 * - 4-layer BB10 × Android re-open chain (`PendingIntent` -> deterministic provider/system URI ->
 *   privileged `LauncherApps.startShortcut` -> In-Hub Detail Viewer `ShowInHubDetail`).
 * - Android 17 `OP_WRITE_SMS` writeback (`Telephony.Sms` / `Mms` read/delete), inline SMS thread
 *   history, direct `SmsManager` dispatch, and local `RemoteInput` conversation reply archiving.
 * - `CallLog` / `VoicemailContract` sync, `IS_READ=1, NEW=0` writeback, and direct `ACTION_CALL`.
 * - Enterprise Calendar merge, conflict detection, conference dial-in, RSVP writeback, & "I'll be late".
 * - Flags, `deletePrior` with Undo, `Display & Actions` preferences (Conversation View thread
 *   collapsing, `hubHideSent`, `hubHideFiled`), and 5× diagonal swipe `resetAndReloadHub()`.
 * - BB10 Priority Hub 4 heuristic rules + manual sender training ([HubPriorityEngine]).
 * - Zinwa P26 physical 7-color GPIO LED `hasAnyUnseen` binding & Level 1 DND-bypass alerts
 *   ([HubLedAndAlertController]).
 * - Phase 2 [ExternalMailBridge] integration merging native IMAP/POP3/JMAP mail seamlessly.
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
    val providerSync = HubProviderSync(context)
    val priorityEngine = HubPriorityEngine(context)
    val ledAndAlertController = HubLedAndAlertController(context, prefs)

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

    private val _pendingUninstallPrompts =
        MutableStateFlow<List<UninstalledHubPackagePrompt>>(emptyList())
    val pendingUninstallPrompts: StateFlow<List<UninstalledHubPackagePrompt>> =
        _pendingUninstallPrompts.asStateFlow()

    private val _smsProviderGeneration = MutableStateFlow(0L)
    val smsProviderGeneration: StateFlow<Long> = _smsProviderGeneration.asStateFlow()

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

    @Volatile
    private var cachedCalendarEvents: List<HubCalendarEvent> = emptyList()

    @Volatile
    private var cachedPriorityRules: Map<String, Boolean> = emptyMap()

    /** Uncollapsed evaluated items across DB + ExternalMailBridge (used for Search & Contact X-Ray). */
    @Volatile
    private var cachedRawEvaluatedAll: List<HubItem> = emptyList()

    /** Final Display-filtered & optionally Conversation-collapsed items before tab filtering. */
    @Volatile
    private var cachedFusedAll: List<HubItem> = emptyList()

    @Volatile
    private var fusedDirty: Boolean = true

    @Volatile
    private var externalMailBridge: ExternalMailBridge? = null
    private var mailBridgeCollectJob: Job? = null

    @Volatile
    private var latestBridgeMailItems: List<HubItem> = emptyList()
    private val seenMailTimestamps = ConcurrentHashMap<String, Long>()
    private val knownAlertedMailKeys = HashSet<String>()
    private var initialMailEmissionHandled = false

    @Volatile
    private var lastMarkAllSeenMs: Long = 0L

    private var providerSyncJob: Job? = null
    private var calendarSyncJob: Job? = null
    private var emitCoalesceJob: Job? = null
    private var pendingDeleteCommitJob: Job? = null

    private var lastUndoRecord: UndoDeleteRecord? = null
    private val pendingHiddenMailKeys = HashSet<String>()
    private val recentDeletedFingerprints = ArrayList<DeletedNotifFingerprint>()

    private var smsObserverRegistered = false
    private var mmsObserverRegistered = false
    private var callObserverRegistered = false
    private var voicemailObserverRegistered = false
    private var calendarObserverRegistered = false
    private var contactsObserverRegistered = false
    private var bluetoothObserverRegistered = false
    private var profileReceiverRegistered = false

    private data class UndoDeleteRecord(
        val rows: List<HubDatabaseHelper.RowReadMeta>,
        val pendingProviderSmsDeletes: List<HubItem> = emptyList(),
        val pendingMailDeleteKeys: List<String> = emptyList(),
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
        override fun onChange(selfChange: Boolean) {
            _smsProviderGeneration.value = _smsProviderGeneration.value + 1L
            scheduleProviderRefresh(350L)
        }
    }
    private val mmsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            _smsProviderGeneration.value = _smsProviderGeneration.value + 1L
            scheduleProviderRefresh(350L)
        }
    }
    private val callObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = scheduleProviderRefresh(350L)
    }
    private val voicemailObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = scheduleProviderRefresh(450L)
    }
    private val calendarObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = scheduleCalendarRefresh(350L)
    }
    private val contactsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            providerSync.clearContactCache()
            priorityEngine.invalidateOwnerProfileCache()
            scheduleProviderRefresh(450L)
        }
    }
    private val bluetoothObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            scope.launch {
                if (!isBluetoothEnabledNow() && activeFilter == HubFilter.Bluetooth) {
                    val hasBtRows = cachedRawEvaluatedAll.any { it.category == HubCategory.BLUETOOTH } ||
                        _uiState.value.items.any { it.category == HubCategory.BLUETOOTH }
                    if (!hasBtRows) activeFilter = HubFilter.All
                }
                rebuildAndEmitLocked()
            }
        }
    }

    private val profileStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (!modeEnabled) return
            val action = intent?.action
            scope.launch {
                if (!modeEnabled) return@launch
                fusedDirty = true
                refreshCalendarLocked()
                rebuildAndEmitLocked()
                if (action == Intent.ACTION_USER_UNLOCKED ||
                    action == Intent.ACTION_MANAGED_PROFILE_AVAILABLE ||
                    action == Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE ||
                    action == "android.intent.action.PROFILE_AVAILABLE" ||
                    action == "android.intent.action.PROFILE_UNAVAILABLE" ||
                    action == "android.intent.action.PROFILE_ACCESSIBLE" ||
                    action == "android.intent.action.PROFILE_INACCESSIBLE"
                ) {
                    reconcileUninstalledPackagesLocked()
                }
            }
        }
    }

    /**
     * Connects the Phase 2 native open-protocol email engine (`MailHubController`) into Hub.
     */
    fun attachExternalMailBridge(bridge: ExternalMailBridge) {
        if (externalMailBridge === bridge && mailBridgeCollectJob?.isActive == true) return
        externalMailBridge = bridge
        initialMailEmissionHandled = false
        mailBridgeCollectJob?.cancel()
        mailBridgeCollectJob = scope.launch {
            bridge.mailItems.collect { incomingMail ->
                latestBridgeMailItems = incomingMail
                if (!initialMailEmissionHandled) {
                    initialMailEmissionHandled = true
                    incomingMail.forEach { knownAlertedMailKeys.add(it.id) }
                } else if (modeEnabled) {
                    val hasContacts = providerSync.hasPermission(Manifest.permission.READ_CONTACTS)
                    for (mail in incomingMail) {
                        if (knownAlertedMailKeys.add(mail.id) && !mail.isRead && mail.isIncoming) {
                            val isPrio = mail.isPriority || priorityEngine.evaluateSingleIncoming(
                                item = mail,
                                manualRules = cachedPriorityRules,
                                recentHistory = cachedRawEvaluatedAll,
                                hasContactsPermission = hasContacts,
                            )
                            if (isPrio) {
                                ledAndAlertController.maybeTriggerLevel1Alert(mail.copy(isPriority = true))
                            }
                        }
                    }
                }
                fusedDirty = true
                if (modeEnabled) {
                    rebuildAndEmitLocked()
                }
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

            providerSync.ensureWriteSmsAppOpAllowed()
            ledAndAlertController.setModeEnabled(true)
            ensureDefaultListenerAccessOnce()
            registerProfileStateReceiverIfNeeded()
            syncObservers()

            externalMailBridge?.let { attachExternalMailBridge(it) }

            scope.launch {
                if (!modeEnabled) return@launch
                fusedDirty = true
                cachedPriorityRules = db.loadPriorityRules()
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
                reconcileUninstalledPackagesLocked()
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
        unregisterProfileStateReceiverIfNeeded()
        ledAndAlertController.setModeEnabled(false)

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
            commitPendingDeletesImmediateLocked()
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
        reconcileUninstalledPackagesAsync()
    }

    /**
     * Called when screen-off idle or home return wants to reset Hub filter back to `HubFilter.All`
     * when `prefs.hubReturnDefaultOnIdle` is enabled.
     */
    fun onHubIdleTimeoutIfConfigured() {
        if (!modeEnabled || !prefs.hubReturnDefaultOnIdle) return
        scope.launch {
            if (activeFilter != HubFilter.All || searchQuery.isNotEmpty()) {
                activeFilter = HubFilter.All
                searchQuery = ""
                rebuildAndEmitLocked()
            }
        }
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
            cachedPriorityRules = db.loadPriorityRules()
            refreshDefaultPackages()
            HubNotificationListenerService.getInstance()?.let { service ->
                listenerConnected = true
                syncLiveSnapshotsLocked(service.extractAllActiveSnapshots())
            }
            syncAllProvidersLocked(markNewUnreadAsUnseen = false)
            refreshCalendarLocked()
            runCatching { externalMailBridge?.onRefreshAll() }
            pruneLocked()
            rebuildAndEmitLocked()
            reconcileUninstalledPackagesLocked()
        }
    }

    /**
     * Authentic BB10 5× top-right diagonal swipe `Reset Hub`:
     * Rebinds `HubNotificationListenerService`, flushes contact/surname/icon caches, re-unlocks
     * `OP_WRITE_SMS`, refreshes all system providers + external mail accounts, and rebuilds the
     * native Rust search index without restarting the OS or losing user history.
     */
    suspend fun resetAndReloadHub() {
        withContext(serialIo) {
            providerSync.ensureWriteSmsAppOpAllowed()
            providerSync.clearContactCache()
            priorityEngine.invalidateOwnerProfileCache()
            iconLoader.clearCache()

            ensureDefaultListenerAccessOnce()
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(context.applicationContext, HubNotificationListenerService::class.java),
                )
            }
            delay(180L)

            cachedPriorityRules = db.loadPriorityRules()
            refreshDefaultPackages()
            HubNotificationListenerService.getInstance()?.let { service ->
                listenerConnected = true
                syncLiveSnapshotsLocked(service.extractAllActiveSnapshots())
            }
            syncAllProvidersLocked(markNewUnreadAsUnseen = false)
            refreshCalendarLocked()
            runCatching { externalMailBridge?.onRefreshAll() }
            pruneLocked()
            fusedDirty = true
            rebuildAndEmitLocked()
            reconcileUninstalledPackagesLocked()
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

            // Trigger Level 1 DND-bypass alert if newly arriving notification qualifies as Priority
            if (!effectiveSnap.isSelfSent) {
                val probeItem = HubItem(
                    id = HubDatabaseHelper.notificationId(effectiveSnap.sbnKey),
                    source = HubSource.NOTIFICATION,
                    category = effectiveSnap.category,
                    packageName = effectiveSnap.packageName,
                    appName = effectiveSnap.appName,
                    userId = effectiveSnap.userId,
                    title = effectiveSnap.title,
                    body = effectiveSnap.body,
                    fullBody = effectiveSnap.fullBody,
                    subText = effectiveSnap.subText,
                    timestampMs = effectiveSnap.timestampMs,
                    isRead = false,
                    isUnseen = true,
                    isPriority = effectiveSnap.isPriority,
                    isActiveNotification = true,
                    isIncoming = true,
                    sbnKey = effectiveSnap.sbnKey,
                    contactAddress = effectiveSnap.contactAddress,
                    hasHighImportanceHeader = effectiveSnap.hasHighImportanceHeader,
                )
                val hasContacts = providerSync.hasPermission(Manifest.permission.READ_CONTACTS)
                val isPrio = priorityEngine.evaluateSingleIncoming(
                    item = probeItem,
                    manualRules = cachedPriorityRules,
                    recentHistory = cachedRawEvaluatedAll,
                    hasContactsPermission = hasContacts,
                )
                if (isPrio) {
                    ledAndAlertController.maybeTriggerLevel1Alert(probeItem.copy(isPriority = true))
                }
            }

            scheduleCoalescedEmitLocked()
        }
    }

    fun onNotificationRemoved(sbnKey: String, clickedOrAppHandled: Boolean, reason: Int) {
        scope.launch {
            liveHandles.remove(sbnKey)
            if (reason == NotificationListenerService.REASON_APP_CANCEL ||
                reason == NotificationListenerService.REASON_APP_CANCEL_ALL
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
                fusedDirty = true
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
        val found = cachedFusedAll.firstOrNull { it.id == id || id in it.groupedItemIds }
            ?: cachedRawEvaluatedAll.firstOrNull { it.id == id }
            ?: _uiState.value.items.firstOrNull { it.id == id }
            ?: db.findItemById(id)
        return found?.let { sanitizeItemForProfileDlp(it) }
    }

    /**
     * Clears the unseen Red Splat (`*`) indicator across `☰`, Left Drawer category tabs, App Grid
     * icons, and Zinwa P26's physical GPIO notification LED when the user acknowledges Hub.
     */
    fun markAllSeen() {
        scope.launch {
            val now = System.currentTimeMillis()
            lastMarkAllSeenMs = now
            var mailSeenChanged = false
            for (mail in latestBridgeMailItems) {
                if (!mail.isRead) {
                    val prev = seenMailTimestamps.put(mail.id, mail.timestampMs)
                    if (prev == null || prev < mail.timestampMs) {
                        mailSeenChanged = true
                    }
                }
            }
            val dbChanged = db.markAllSeen(now)
            if (dbChanged || mailSeenChanged || _uiState.value.hasAnyUnseen) {
                fusedDirty = true
                rebuildAndEmitLocked()
            } else {
                ledAndAlertController.updateUnseenLedState(false)
            }
        }
    }

    fun markRead(item: HubItem, read: Boolean) {
        markItemsRead(listOf(item), read)
    }

    fun markItemsRead(items: Collection<HubItem>, read: Boolean) {
        if (items.isEmpty()) return
        scope.launch {
            val dbIds = LinkedHashSet<String>()
            val sbnKeys = LinkedHashSet<String>()
            val mailKeys = LinkedHashSet<String>()

            for (item in items) {
                for (id in item.allItemIds()) {
                    if (id.startsWith(HubItem.NATIVE_MAIL_PREFIX)) {
                        mailKeys.add(id)
                    } else {
                        dbIds.add(id)
                    }
                }
                val keys = item.allSbnKeys()
                sbnKeys.addAll(keys)
                keys.forEach { dbIds.add(HubDatabaseHelper.notificationId(it)) }
            }

            if (dbIds.isNotEmpty()) {
                db.setReadState(dbIds, read = read, explicitUserMarkUnread = !read)
            }
            if (mailKeys.isNotEmpty()) {
                val bridge = externalMailBridge
                for (mKey in mailKeys) {
                    if (!read) seenMailTimestamps.remove(mKey)
                    runCatching { bridge?.onMarkRead(mKey, read) }
                }
            }

            // Asynchronous writeback to Telephony.Sms / Mms and CallLog / VoicemailContract
            providerSync.writeSmsMmsReadState(items, read)
            if (read) {
                providerSync.writeCallLogReadState(items, true)
                cancelLiveStatusBarOnly(sbnKeys, evictCachedIntent = false)
            }

            fusedDirty = true
            rebuildAndEmitLocked()
        }
    }

    fun markPriorRead(cutoffTimestampMs: Long) {
        scope.launch {
            val priorDbItems = db.getItemsAtOrBefore(cutoffTimestampMs, unreadOnly = true)
            val keys = db.markPriorRead(cutoffTimestampMs)

            val priorMailKeys = latestBridgeMailItems
                .filter { !it.isRead && it.timestampMs <= cutoffTimestampMs }
                .map { it.id }
            if (priorMailKeys.isNotEmpty()) {
                val bridge = externalMailBridge
                for (mKey in priorMailKeys) {
                    runCatching { bridge?.onMarkRead(mKey, true) }
                }
            }

            if (priorDbItems.isNotEmpty()) {
                providerSync.writeSmsMmsReadState(priorDbItems, read = true)
                providerSync.writeCallLogReadState(priorDbItems, read = true)
            }

            fusedDirty = true
            cancelLiveStatusBarOnly(keys, evictCachedIntent = false)
            rebuildAndEmitLocked()
        }
    }

    fun markAllRead(currentFilterOnly: Boolean = false) {
        scope.launch {
            if (!currentFilterOnly) {
                val unreadAll = cachedRawEvaluatedAll.filterNot { it.isRead }
                val activeKeys = db.markAllVisibleRead()

                val mailKeys = latestBridgeMailItems.filterNot { it.isRead }.map { it.id }
                if (mailKeys.isNotEmpty()) {
                    val bridge = externalMailBridge
                    for (mKey in mailKeys) {
                        runCatching { bridge?.onMarkRead(mKey, true) }
                    }
                }

                if (unreadAll.isNotEmpty()) {
                    providerSync.writeSmsMmsReadState(unreadAll, read = true)
                    providerSync.writeCallLogReadState(unreadAll, read = true)
                }

                fusedDirty = true
                cancelLiveStatusBarOnly(activeKeys, evictCachedIntent = false)
                rebuildAndEmitLocked()
                return@launch
            }

            val targets = _uiState.value.items.filterNot { it.isRead }
            if (targets.isEmpty()) return@launch

            val dbIds = LinkedHashSet<String>()
            val sbnKeys = LinkedHashSet<String>()
            val mailKeys = LinkedHashSet<String>()
            for (item in targets) {
                for (id in item.allItemIds()) {
                    if (id.startsWith(HubItem.NATIVE_MAIL_PREFIX)) {
                        mailKeys.add(id)
                    } else {
                        dbIds.add(id)
                    }
                }
                val keys = item.allSbnKeys()
                sbnKeys.addAll(keys)
                keys.forEach { dbIds.add(HubDatabaseHelper.notificationId(it)) }
            }
            if (dbIds.isNotEmpty()) {
                db.setReadState(dbIds, read = true, explicitUserMarkUnread = false)
            }
            if (mailKeys.isNotEmpty()) {
                val bridge = externalMailBridge
                for (mKey in mailKeys) {
                    runCatching { bridge?.onMarkRead(mKey, true) }
                }
            }
            providerSync.writeSmsMmsReadState(targets, read = true)
            providerSync.writeCallLogReadState(targets, read = true)

            fusedDirty = true
            cancelLiveStatusBarOnly(sbnKeys, evictCachedIntent = false)
            rebuildAndEmitLocked()
        }
    }

    /**
     * Toggles the BB10 Red Flag indicator on [item] (persisting to `bb10_hub_v1.db` or delegating
     * `\Flagged` sync to [ExternalMailBridge] for native mail items).
     */
    fun toggleFlag(item: HubItem) {
        setItemsFlagged(listOf(item), !item.isFlagged)
    }

    fun setItemsFlagged(items: Collection<HubItem>, flagged: Boolean) {
        if (items.isEmpty()) return
        scope.launch {
            val dbIds = LinkedHashSet<String>()
            val mailKeys = LinkedHashSet<String>()
            for (item in items) {
                for (id in item.allItemIds()) {
                    if (id.startsWith(HubItem.NATIVE_MAIL_PREFIX)) {
                        mailKeys.add(id)
                    } else {
                        dbIds.add(id)
                    }
                }
            }
            if (dbIds.isNotEmpty()) {
                db.setFlaggedState(dbIds, flagged)
            }
            if (mailKeys.isNotEmpty()) {
                val bridge = externalMailBridge
                for (mKey in mailKeys) {
                    runCatching { bridge?.onSetFlagged(mKey, flagged) }
                }
            }
            fusedDirty = true
            rebuildAndEmitLocked()
        }
    }

    /**
     * Marks a non-mail item as locally filed/archived (supporting `hubHideFiled` and fallback `I` key filing).
     */
    fun setItemsFiled(items: Collection<HubItem>, filed: Boolean = true) {
        if (items.isEmpty()) return
        scope.launch {
            val dbIds = LinkedHashSet<String>()
            for (item in items) {
                for (id in item.allItemIds()) {
                    if (!id.startsWith(HubItem.NATIVE_MAIL_PREFIX)) {
                        dbIds.add(id)
                    }
                }
            }
            if (dbIds.isNotEmpty()) {
                db.setFiledState(dbIds, filed)
                fusedDirty = true
                rebuildAndEmitLocked()
            }
        }
    }

    /**
     * Trains a manual Priority Hub sender rule (`hub_priority_rules`) to explicitly include or
     * exclude all messages from [item]'s sender in Priority Hub & Level 1 Alerts.
     */
    fun setSenderPriorityRule(item: HubItem, isPriority: Boolean) {
        scope.launch {
            val senderKey = priorityEngine.computeSenderKey(item)
            db.upsertPriorityRule(senderKey, isPriority)
            cachedPriorityRules = db.loadPriorityRules()
            fusedDirty = true
            rebuildAndEmitLocked()
        }
    }

    fun clearSenderPriorityRule(item: HubItem) {
        scope.launch {
            val senderKey = priorityEngine.computeSenderKey(item)
            db.removePriorityRule(senderKey)
            cachedPriorityRules = db.loadPriorityRules()
            fusedDirty = true
            rebuildAndEmitLocked()
        }
    }

    fun getSenderPriorityRule(item: HubItem): Boolean? {
        val senderKey = priorityEngine.computeSenderKey(item)
        return cachedPriorityRules[senderKey]
    }

    fun deleteItem(item: HubItem) {
        deleteItems(listOf(item))
    }

    fun deleteItems(items: Collection<HubItem>) {
        if (items.isEmpty()) return
        scope.launch {
            // Commit any earlier pending Undo delete before recording the new Undo batch
            commitPendingDeletesImmediateLocked()

            val dbIds = LinkedHashSet<String>()
            val allKeys = LinkedHashSet<String>()
            val smsMmsTargets = ArrayList<HubItem>()
            val mailDeleteKeys = ArrayList<String>()
            val now = System.currentTimeMillis()

            for (item in items) {
                val keys = item.allSbnKeys()
                allKeys.addAll(keys)
                for (id in item.allItemIds()) {
                    if (id.startsWith(HubItem.NATIVE_MAIL_PREFIX)) {
                        mailDeleteKeys.add(id)
                    } else {
                        dbIds.add(id)
                    }
                }
                keys.forEach { dbIds.add(HubDatabaseHelper.notificationId(it)) }

                if (item.source == HubSource.SMS || item.source == HubSource.MMS) {
                    smsMmsTargets.add(item)
                }

                if (item.source == HubSource.NOTIFICATION && !item.isNativeMail &&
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
            if (dbIds.isNotEmpty()) {
                db.softDelete(dbIds)
            }
            if (mailDeleteKeys.isNotEmpty()) {
                pendingHiddenMailKeys.addAll(mailDeleteKeys)
            }

            lastUndoRecord = UndoDeleteRecord(
                rows = prevMeta,
                pendingProviderSmsDeletes = smsMmsTargets,
                pendingMailDeleteKeys = mailDeleteKeys,
            )
            schedulePendingDeleteCommitLocked()

            fusedDirty = true
            cancelLiveStatusBarOnly(allKeys, evictCachedIntent = true)
            rebuildAndEmitLocked()
        }
    }

    /**
     * Authentic BB10 Sticky Date Header "Delete Prior": soft-deletes all Hub items at or before
     * [cutoffTimestampMs] with full Undo support, then commits SMS/MMS & native mail deletes once
     * the Undo window expires.
     */
    fun deletePrior(cutoffTimestampMs: Long) {
        scope.launch {
            commitPendingDeletesImmediateLocked()

            val priorItems = db.getItemsAtOrBefore(cutoffTimestampMs, unreadOnly = false)
            val smsMmsTargets = priorItems.filter {
                it.source == HubSource.SMS || it.source == HubSource.MMS
            }
            val (undoMetas, activeSbnKeys) = db.softDeletePrior(cutoffTimestampMs)

            val mailDeleteKeys = latestBridgeMailItems
                .filter { it.timestampMs <= cutoffTimestampMs && it.id !in pendingHiddenMailKeys }
                .map { it.id }
            if (mailDeleteKeys.isNotEmpty()) {
                pendingHiddenMailKeys.addAll(mailDeleteKeys)
            }

            if (undoMetas.isNotEmpty() || mailDeleteKeys.isNotEmpty()) {
                lastUndoRecord = UndoDeleteRecord(
                    rows = undoMetas,
                    pendingProviderSmsDeletes = smsMmsTargets,
                    pendingMailDeleteKeys = mailDeleteKeys,
                )
                schedulePendingDeleteCommitLocked()
            }

            fusedDirty = true
            cancelLiveStatusBarOnly(activeSbnKeys, evictCachedIntent = true)
            rebuildAndEmitLocked()
        }
    }

    fun undoLastDelete() {
        scope.launch {
            pendingDeleteCommitJob?.cancel()
            pendingDeleteCommitJob = null
            val record = lastUndoRecord ?: return@launch
            lastUndoRecord = null

            if (record.rows.isNotEmpty()) {
                db.restoreSoftDeleted(record.rows)
            }
            if (record.pendingMailDeleteKeys.isNotEmpty()) {
                pendingHiddenMailKeys.removeAll(record.pendingMailDeleteKeys.toSet())
            }
            fusedDirty = true
            rebuildAndEmitLocked()
        }
    }

    private fun schedulePendingDeleteCommitLocked() {
        pendingDeleteCommitJob?.cancel()
        val record = lastUndoRecord ?: return
        if (record.pendingProviderSmsDeletes.isEmpty() && record.pendingMailDeleteKeys.isEmpty()) {
            return
        }
        pendingDeleteCommitJob = scope.launch {
            delay(UNDO_COMMIT_DELAY_MS)
            commitPendingDeletesImmediateLocked()
        }
    }

    private fun commitPendingDeletesImmediateLocked() {
        pendingDeleteCommitJob?.cancel()
        pendingDeleteCommitJob = null
        val record = lastUndoRecord ?: return
        lastUndoRecord = null

        if (record.pendingProviderSmsDeletes.isNotEmpty()) {
            providerSync.deleteSmsMmsInProvider(record.pendingProviderSmsDeletes)
        }
        if (record.pendingMailDeleteKeys.isNotEmpty()) {
            val deletedSet = record.pendingMailDeleteKeys.toSet()
            // Remove from cached bridge items BEFORE unhiding so deleted emails never ghost-flash back
            latestBridgeMailItems = latestBridgeMailItems.filterNot { it.id in deletedSet }
            val bridge = externalMailBridge
            for (mKey in record.pendingMailDeleteKeys) {
                runCatching { bridge?.onDelete(mKey) }
            }
            pendingHiddenMailKeys.removeAll(deletedSet)
            fusedDirty = true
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

    /**
     * Hard-deletes all Hub rows for `(packageName, userId)` from `bb10_hub_v1.db`, clears its
     * `keptUninstalledHubPackages` entry, resets `activeFilter` to [HubFilter.All] if it was
     * filtering that package, and rebuilds/emits [HubUiState] immediately so the app vanishes
     * from the Hub left sidebar and timeline.
     */
    fun deleteItemsByPackage(packageName: String, userId: Int) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        prefs.removeKeptUninstalledHubPackage(cleanPkg, userId)
        _pendingUninstallPrompts.value = _pendingUninstallPrompts.value.filterNot {
            it.packageName == cleanPkg && it.userId == userId
        }
        scope.launch {
            val removedSbnKeys = db.deleteItemsByPackage(cleanPkg, userId)
            if (removedSbnKeys.isNotEmpty()) {
                val service = HubNotificationListenerService.getInstance()
                for (key in removedSbnKeys) {
                    val handle = liveHandles.remove(key)
                    cachedContentIntents.remove(key)
                    if (handle == null || handle.isClearable) {
                        service?.cancelKeySafely(key)
                    }
                }
            }
            val currentByPkg = activeFilter as? HubFilter.ByPackage
            if (currentByPkg != null &&
                currentByPkg.packageName == cleanPkg &&
                currentByPkg.userId == userId
            ) {
                activeFilter = HubFilter.All
            }
            fusedDirty = true
            if (modeEnabled) {
                rebuildAndEmitLocked()
            }
            reconcileUninstalledPackagesLocked()
        }
    }

    /**
     * Records `"$packageName#$userId"` in [LauncherPrefs.keptUninstalledHubPackages] when the user
     * chooses "保留 / Keep" and dismisses the prompt from [pendingUninstallPrompts].
     */
    fun keepUninstalledPackageItems(packageName: String, userId: Int) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        prefs.addKeptUninstalledHubPackage(cleanPkg, userId)
        _pendingUninstallPrompts.value = _pendingUninstallPrompts.value.filterNot {
            it.packageName == cleanPkg && it.userId == userId
        }
    }

    /**
     * Invoked on live package removal (`ACTION_PACKAGE_REMOVED` with `!EXTRA_REPLACING` or
     * `LauncherApps.Callback.onPackageRemoved`): clears any prior "Keep" exemption so fresh
     * uninstalls always prompt, then reconciles cached Hub packages asynchronously.
     */
    fun onPackageUninstalled(packageName: String, userId: Int) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        prefs.removeKeptUninstalledHubPackage(cleanPkg, userId)
        reconcileUninstalledPackagesAsync()
    }

    /**
     * Asynchronously checks all distinct `(packageName, userId)` entries cached in `bb10_hub_v1.db`
     * against `PackageManager.getPackageInfoAsUser(..., PackageInfoFlags.of(0L), userId)` and emits
     * any uninstalled apps with `itemCount > 0` (not marked kept) to [pendingUninstallPrompts].
     */
    fun reconcileUninstalledPackagesAsync() {
        scope.launch {
            reconcileUninstalledPackagesLocked()
        }
    }

    private fun reconcileUninstalledPackagesLocked() {
        val um = context.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) {
            return
        }

        val summaries = db.queryDistinctPackageSummaries()
        if (summaries.isEmpty()) {
            if (_pendingUninstallPrompts.value.isNotEmpty()) {
                _pendingUninstallPrompts.value = emptyList()
            }
            return
        }

        val keptKeys = prefs.keptUninstalledHubPackages
        val prompts = ArrayList<UninstalledHubPackagePrompt>()
        val appCtx = context.applicationContext
        val myPkg = context.packageName

        for (summary in summaries) {
            val pkg = summary.packageName.trim()
            if (pkg.isEmpty() || summary.itemCount <= 0) continue
            if (pkg == myPkg || pkg in INTERNAL_OR_SYSTEM_HUB_PACKAGES) continue
            if (HubWorkProfileGuard.isWorkProfileLockedOrQuiet(appCtx, summary.userId)) continue

            val pkgUserKey = LauncherPrefs.makeHubPackageUserKey(pkg, summary.userId)
            val installed = isPackageInstalledInUser(pkg, summary.userId)
            if (installed) {
                if (pkgUserKey in keptKeys) {
                    prefs.removeKeptUninstalledHubPackage(pkgUserKey)
                }
                continue
            }
            if (pkgUserKey !in keptKeys) {
                prompts.add(
                    UninstalledHubPackagePrompt(
                        packageName = pkg,
                        userId = summary.userId,
                        appLabel = summary.appLabel.ifBlank { pkg },
                        itemCount = summary.itemCount,
                    ),
                )
            }
        }

        _pendingUninstallPrompts.value = prompts
    }

    private fun isPackageInstalledInUser(packageName: String, userId: Int): Boolean {
        return try {
            val flags = PackageManager.PackageInfoFlags.of(
                PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong() or
                    PackageManager.MATCH_ARCHIVED_PACKAGES,
            )
            val pi = context.packageManager.getPackageInfoAsUser(
                packageName,
                flags,
                userId,
            )
            val appInfo = pi.applicationInfo
            appInfo != null &&
                ((appInfo.flags and ApplicationInfo.FLAG_INSTALLED) != 0 || appInfo.isArchived)
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Log.w(TAG, "Package install check inconclusive for $packageName#$userId", e)
            true
        }
    }

    fun clearHistory() {
        scope.launch {
            pendingDeleteCommitJob?.cancel()
            pendingDeleteCommitJob = null
            lastUndoRecord = null
            pendingHiddenMailKeys.clear()
            recentDeletedFingerprints.clear()
            cachedContentIntents.evictAll()
            _pendingUninstallPrompts.value = emptyList()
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
            reconcileUninstalledPackagesLocked()
        }
    }

    /**
     * Resolves canonical header metadata (`threadId`, `rawAddress`, `displayName`, `contactPhotoUri`)
     * for Hub's built-in SMS conversation view (`HubSmsConversationView`).
     */
    suspend fun resolveSmsConversationInfo(
        threadId: Long,
        address: String?,
        fallbackItem: HubItem? = null,
    ): SmsConversationHeaderInfo {
        return withContext(Dispatchers.IO) {
            val myUserId = Process.myUserHandle().identifier
            if (fallbackItem != null && fallbackItem.userId != myUserId) {
                val rawAddr = HubDeduplicator.stripBidiMarks(fallbackItem.contactAddress ?: address)
                    .takeIf { HubDeduplicator.isRawAddressNotDisplayName(it) || it.any { ch -> ch.isDigit() } }
                    .orEmpty()
                val title = fallbackItem.title.ifBlank {
                    rawAddr.ifEmpty { context.getString(R.string.hub_unknown_sender) }
                }
                return@withContext SmsConversationHeaderInfo(
                    threadId = -1L,
                    rawAddress = rawAddr,
                    displayName = title,
                    contactPhotoUri = fallbackItem.contactPhotoUri,
                )
            }
            val resolvedFallback = resolveFallbackSmsItem(threadId, address, fallbackItem)
            providerSync.resolveSmsConversationInfo(threadId, address, resolvedFallback)
        }
    }

    suspend fun resolveSmsConversationInfo(item: HubItem): SmsConversationHeaderInfo {
        return resolveSmsConversationInfo(item.threadId, item.contactAddress, item)
    }

    /**
     * Loads inline multi-bubble SMS/MMS conversation history for Hub's built-in SMS conversation
     * view, resolving direct `sms:<id>`/`mms:<id>` rows, merging both `Telephony.Sms` and
     * `Telephony.Mms` parts, matching normalized phone numbers/shortcodes, and synthesizing a
     * guaranteed fallback bubble when provider query returns empty (e.g. RCS / notification-only).
     */
    suspend fun loadSmsThreadHistory(
        threadId: Long,
        address: String?,
        fallbackItem: HubItem? = null,
    ): List<SmsThreadBubble> {
        return withContext(Dispatchers.IO) {
            val myUserId = Process.myUserHandle().identifier
            val resolvedFallback = resolveFallbackSmsItem(threadId, address, fallbackItem)
            if (resolvedFallback != null && resolveProfileDlpState(resolvedFallback.userId).isLockedOrQuiet) {
                return@withContext emptyList()
            }
            if ((fallbackItem != null && fallbackItem.userId != myUserId) ||
                (resolvedFallback != null && resolvedFallback.userId != myUserId)
            ) {
                return@withContext if (resolvedFallback != null) {
                    synthesizeFallbackSmsBubbles(resolvedFallback)
                } else {
                    emptyList()
                }
            }

            val providerBubbles = providerSync.querySmsThreadHistory(
                threadId = threadId,
                address = address,
                fallbackItem = resolvedFallback,
            )

            if (providerBubbles.isNotEmpty()) {
                if (resolvedFallback != null && resolvedFallback.source == HubSource.NOTIFICATION) {
                    val notifBubble = synthesizeSingleBubbleFromItem(resolvedFallback)
                    if (notifBubble != null) {
                        val alreadyPresent = providerBubbles.any { b ->
                            abs(b.timestampMs - notifBubble.timestampMs) <= 60_000L &&
                                (b.body.equals(notifBubble.body, ignoreCase = true) ||
                                    b.body.contains(notifBubble.body) ||
                                    notifBubble.body.contains(b.body))
                        }
                        if (!alreadyPresent) {
                            return@withContext (providerBubbles + notifBubble)
                                .sortedBy { it.timestampMs }
                        }
                    }
                }
                return@withContext providerBubbles
            }

            if (resolvedFallback != null) {
                return@withContext synthesizeFallbackSmsBubbles(resolvedFallback)
            }
            emptyList()
        }
    }

    suspend fun loadSmsThreadHistory(item: HubItem): List<SmsThreadBubble> {
        return loadSmsThreadHistory(item.threadId, item.contactAddress, item)
    }

    private fun resolveFallbackSmsItem(
        threadId: Long,
        address: String?,
        fallbackItem: HubItem?,
    ): HubItem? {
        val myUserId = Process.myUserHandle().identifier
        if (fallbackItem != null) {
            if (fallbackItem.userId != myUserId) return fallbackItem
            val cached = findItemById(fallbackItem.id)
            if (cached == null || cached.userId != myUserId) return fallbackItem
            return fallbackItem.copy(
                body = fallbackItem.body.ifBlank { cached.body },
                fullBody = fallbackItem.fullBody.ifBlank { cached.fullBody }.ifBlank { fallbackItem.body },
                contactAddress = fallbackItem.contactAddress?.takeIf { it.isNotBlank() }
                    ?: cached.contactAddress,
                threadId = if (fallbackItem.threadId > 0L) fallbackItem.threadId else cached.threadId,
                groupedItemIds = fallbackItem.groupedItemIds.ifEmpty { cached.groupedItemIds },
            )
        }
        val cleanAddr = HubDeduplicator.stripBidiMarks(address)
        if (threadId <= 0L && cleanAddr.isEmpty()) return null

        val pool = cachedFusedAll.ifEmpty { cachedRawEvaluatedAll }
        return pool.firstOrNull { item ->
            if (item.userId != myUserId) return@firstOrNull false
            val isSms = item.source == HubSource.SMS ||
                item.source == HubSource.MMS ||
                item.category == HubCategory.SMS
            if (!isSms) return@firstOrNull false
            if (threadId > 0L && item.threadId == threadId) return@firstOrNull true
            if (cleanAddr.isNotEmpty() && !item.contactAddress.isNullOrBlank() &&
                HubDeduplicator.phoneAddressesMatch(item.contactAddress, cleanAddr)
            ) {
                return@firstOrNull true
            }
            false
        }
    }

    private fun synthesizeFallbackSmsBubbles(targetItem: HubItem): List<SmsThreadBubble> {
        if (targetItem.groupedItemIds.size > 1) {
            val idSet = targetItem.groupedItemIds.toHashSet()
            val members = cachedRawEvaluatedAll
                .filter { it.id in idSet }
                .sortedBy { it.timestampMs }
            if (members.isNotEmpty()) {
                val bubbles = members.mapNotNull { synthesizeSingleBubbleFromItem(it) }
                if (bubbles.isNotEmpty()) return bubbles
            }
        }
        return listOfNotNull(synthesizeSingleBubbleFromItem(targetItem))
    }

    private fun synthesizeSingleBubbleFromItem(item: HubItem): SmsThreadBubble? {
        val cleanBody = cleanSynthesizedSmsBody(item)
        val syntheticId = HubDatabaseHelper.parseSmsRowId(item.id)
            ?: HubDatabaseHelper.parseMmsRowId(item.id)?.let { -it }
            ?: -(item.id.hashCode().toLong().and(0x7FFF_FFFFL).coerceAtLeast(1L))
        return SmsThreadBubble(
            id = syntheticId,
            body = cleanBody,
            timestampMs = item.timestampMs,
            isIncoming = item.isIncoming,
        )
    }

    private fun cleanSynthesizedSmsBody(item: HubItem): String {
        var raw = item.fullBody.ifBlank { item.body }.trim()
        if (!item.isIncoming && raw.isNotEmpty()) {
            val sampleSent = context.getString(R.string.hub_sent_prefix, "\u0000")
            val markerIdx = sampleSent.indexOf('\u0000')
            if (markerIdx > 0) {
                val prefix = sampleSent.substring(0, markerIdx)
                if (raw.startsWith(prefix)) {
                    raw = raw.substring(prefix.length).trim()
                }
            }
        }
        return raw.ifBlank {
            item.body.trim().ifBlank { context.getString(R.string.hub_empty_message) }
        }
    }

    /**
     * Validates non-blank [address]/[body] and `SEND_SMS` permission synchronously, then dispatches
     * `OP_WRITE_SMS`, `SmsManager.sendMultipartTextMessage`, and `Telephony.Sms` refresh
     * asynchronously on [scope] (`Dispatchers.IO`) so UI never blocks on Binder IPC.
     */
    fun sendSmsDirect(address: String, body: String): Boolean {
        val cleanAddr = HubDeduplicator.stripBidiMarks(address)
        val cleanBody = body.trim()
        if (cleanAddr.isEmpty() || !cleanAddr.any { it.isDigit() } || cleanBody.isEmpty()) {
            return false
        }
        if (!providerSync.hasPermission(Manifest.permission.SEND_SMS)) return false

        scope.launch {
            val sent = providerSync.sendSmsDirect(cleanAddr, cleanBody)
            if (!sent) {
                mainHandler.post {
                    Toast.makeText(
                        context.applicationContext,
                        R.string.hub_sms_failed_toast,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return@launch
            }
            delay(220L)
            _smsProviderGeneration.value = _smsProviderGeneration.value + 1L
            if (modeEnabled) {
                syncAllProvidersLocked(markNewUnreadAsUnseen = false)
                rebuildAndEmitLocked()
            }
            delay(950L)
            _smsProviderGeneration.value = _smsProviderGeneration.value + 1L
            if (modeEnabled) {
                syncAllProvidersLocked(markNewUnreadAsUnseen = false)
                rebuildAndEmitLocked()
            }
        }
        return true
    }

    /**
     * Queries unified BB10 Contact X-Ray history across Calls, SMS/MMS, Native Mail, IMs, and
     * shared `CalendarContract.Attendees` events (applying Work Profile DLP sanitization).
     */
    suspend fun queryContactXRay(
        queryKeyOrAddress: String,
        displayName: String,
    ): HubContactXRayResult {
        return withContext(Dispatchers.IO) {
            val dlpCache = HashMap<Int, ProfileDlpState>(4)
        val allItemsSnapshot = cachedRawEvaluatedAll.map { sanitizeItemForProfileDlp(it, dlpCache) }
            val eventsSnapshot = cachedCalendarEvents
            providerSync.buildContactXRay(
                queryKeyOrAddress = queryKeyOrAddress,
                fallbackDisplayName = displayName,
                allHubItems = allItemsSnapshot,
                upcomingEvents = eventsSnapshot,
            )
        }
    }

    /**
     * Writes inline calendar RSVP response (`ATTENDEE_STATUS_ACCEPTED`, `ATTENDEE_STATUS_TENTATIVE`,
     * or `ATTENDEE_STATUS_DECLINED`) to `CalendarContract.Attendees` and refreshes the agenda.
     * Returns `false` for read-only cross-profile Enterprise calendar events or missing permission.
     */
    fun respondToCalendarEvent(eventId: Long, status: Int): Boolean {
        if (eventId <= 0L || eventId >= HubProviderSync.ENTERPRISE_ID_OFFSET) return false
        if (!providerSync.hasPermission(Manifest.permission.WRITE_CALENDAR)) return false
        val knownEnterprise = cachedCalendarEvents.firstOrNull { it.eventId == eventId }?.isEnterprise == true
        if (knownEnterprise) return false

        scope.launch {
            providerSync.respondToCalendarEvent(eventId, status)
            refreshCalendarLocked()
            rebuildAndEmitLocked()
        }
        return true
    }

    /**
     * Builds a pre-addressed BB10 `"I'll be late"` meeting email intent (`Intent.ACTION_SENDTO`,
     * `mailto:`) populated with all meeting attendees / organizer, subject, and polite message body.
     */
    fun buildLateToMeetingEmailIntent(event: HubCalendarEvent): Intent {
        val recipients = LinkedHashSet<String>().apply {
            event.attendeeEmails.forEach { if (it.contains('@')) add(it.trim()) }
            event.organizerEmail?.takeIf { it.contains('@') }?.let { add(it.trim()) }
        }.toTypedArray()

        val subject = "Running late: ${event.title}"
        val body = "Hi,\n\nI'm running a few minutes late for \"${event.title}\". Please start without me and I'll join shortly."

        return Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
            putExtra(Intent.EXTRA_EMAIL, recipients)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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

                val now = System.currentTimeMillis()
                recentSelfReplies[key] = trimmed to now
                persistOutgoingReplyContext(item.id, key, trimmed, now)
                markRead(item, read = true)
                true
            } catch (e: Exception) {
                Log.e(TAG, "Inline RemoteInput reply failed for ${item.id}", e)
                false
            }
        }

        // For historical SMS/MMS items without an active RemoteInput notification, dispatch
        // directly via SmsManager first, falling back to external SMS composer only if needed!
        if ((item.source == HubSource.SMS || item.source == HubSource.MMS) &&
            !item.contactAddress.isNullOrBlank()
        ) {
            if (sendSmsDirect(item.contactAddress, trimmed)) {
                markRead(item, read = true)
                return true
            }
            return try {
                val intent = Intent(
                    Intent.ACTION_SENDTO,
                    Uri.parse("smsto:${Uri.encode(item.contactAddress)}"),
                ).apply {
                    putExtra("sms_body", trimmed)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                markRead(item, read = true)
                true
            } catch (_: Exception) {
                false
            }
        }
        return false
    }

    private fun persistOutgoingReplyContext(
        itemId: String,
        sbnKey: String?,
        replyText: String,
        nowMs: Long,
    ) {
        val timeLabel = runCatching {
            DateFormat.getTimeFormat(context.applicationContext).format(Date(nowMs))
        }.getOrDefault("")
        val sentText = context.getString(R.string.hub_sent_prefix, replyText)
        val line = if (timeLabel.isNotEmpty()) "[$timeLabel] $sentText" else sentText
        scope.launch {
            db.appendConversationReply(itemId, sbnKey, line, nowMs)
            fusedDirty = true
            if (modeEnabled) {
                rebuildAndEmitLocked()
            }
        }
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
            markRead(item, read = true)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Quick action '${action.label}' failed for ${item.id}", e)
            false
        }
    }

    /**
     * Executes the 4-layer BB10 × Android re-open chain when a Hub row is tapped:
     * 1. Native In-Hub Detail Viewer directly for native Email (`mail:*`), SMS/MMS (inline bubble
     *    conversation thread!), and Voicemail items!
     * 2. Live or cached [PendingIntent] (if still valid)
     * 3. Deterministic system/provider URI (`CALL`, `BLUETOOTH` history, `DOWNLOADS`)
     * 4. Privileged `LauncherApps.startShortcut(packageName, conversationShortcutId, ...)`
     * 5. [HubOpenOutcome.ShowInHubDetail] — opens the native BB10 In-Hub Detail Viewer!
     */
    fun openItem(activityContext: Context, item: HubItem): HubOpenOutcome {
        // Native Phase 2 emails, Voicemails, & primary-user built-in BB10 SMS conversations open directly inside Hub!
        val isPrimaryUserSms = item.userId == Process.myUserHandle().identifier &&
            (item.source == HubSource.SMS ||
                item.source == HubSource.MMS ||
                item.category == HubCategory.SMS)
        if (item.isNativeMail || item.isVoicemail || isPrimaryUserSms) {
            markRead(item, read = true)
            return HubOpenOutcome.ShowInHubDetail(item.copy(isRead = true, isUnseen = false))
        }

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
        if (item.isNativeMail) return false
        if (item.source == HubSource.SMS || item.source == HubSource.MMS || item.source == HubSource.CALL) {
            return true
        }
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
        if (item.source == HubSource.SMS || item.source == HubSource.MMS) {
            if (openSmsConversation(activityContext, item)) return true
        }
        if (item.source == HubSource.CALL) {
            if (openCallNumber(activityContext, item.contactAddress)) return true
        }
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

    /**
     * Places an immediate voice call via `Intent.ACTION_CALL` when privileged `CALL_PHONE` is
     * granted (preserving DTMF pauses/PINs like `tel:+16505550199,,123456#`), falling back cleanly
     * to `Intent.ACTION_DIAL`.
     */
    fun openCallNumber(activityContext: Context, number: String?): Boolean {
        val clean = number?.trim().orEmpty()
        if (clean.isEmpty()) {
            return try {
                activityContext.startActivity(
                    Intent(Intent.ACTION_DIAL).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                )
                true
            } catch (_: Exception) {
                false
            }
        }

        val telUri = if (clean.startsWith("tel:", ignoreCase = true)) {
            Uri.parse(clean)
        } else {
            Uri.fromParts("tel", clean, null)
        }

        if (providerSync.hasPermission(Manifest.permission.CALL_PHONE)) {
            try {
                val callIntent = Intent(Intent.ACTION_CALL, telUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activityContext.startActivity(callIntent)
                return true
            } catch (e: Exception) {
                Log.w(TAG, "ACTION_CALL failed for $clean, falling back to ACTION_DIAL", e)
            }
        }

        return try {
            val dialIntent = Intent(Intent.ACTION_DIAL, telUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activityContext.startActivity(dialIntent)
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

    fun openAddOrViewContact(activityContext: Context, numberOrEmail: String?, viewExisting: Boolean): Boolean {
        val clean = numberOrEmail?.trim().orEmpty()
        if (clean.isEmpty()) return false
        val isEmail = clean.contains('@')

        if (viewExisting && providerSync.hasPermission(Manifest.permission.READ_CONTACTS)) {
            try {
                val resolved = providerSync.resolveContactByAddress(clean)
                if (!resolved?.lookupKey.isNullOrBlank()) {
                    val uri = Uri.withAppendedPath(
                        ContactsContract.Contacts.CONTENT_LOOKUP_URI,
                        resolved!!.lookupKey,
                    )
                    activityContext.startActivity(
                        Intent(Intent.ACTION_VIEW, uri).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                    return true
                }
            } catch (_: Exception) {
            }
        }
        return try {
            val intent = Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
                type = ContactsContract.Contacts.CONTENT_ITEM_TYPE
                if (isEmail) {
                    putExtra(ContactsContract.Intents.Insert.EMAIL, clean)
                } else {
                    putExtra(ContactsContract.Intents.Insert.PHONE, clean)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activityContext.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openCalendarEvent(activityContext: Context, event: HubCalendarEvent) {
        openCalendarEvent(activityContext, event.eventId, event.beginMs, event.endMs)
    }

    fun openCalendarEvent(
        activityContext: Context,
        eventId: Long,
        beginMs: Long,
        endMs: Long = beginMs,
    ) {
        if (eventId >= HubProviderSync.ENTERPRISE_ID_OFFSET) {
            if (launchManagedProfileCalendar(beginMs)) {
                return
            }
            try {
                val timeUri = Uri.parse("content://com.android.calendar/time/$beginMs")
                val intent = Intent(Intent.ACTION_VIEW, timeUri).apply {
                    putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMs)
                    putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activityContext.startActivity(intent)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Failed to open enterprise calendar time URI for $eventId", e)
                return
            }
        }

        try {
            val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMs)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activityContext.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open calendar event $eventId", e)
        }
    }

    private fun launchManagedProfileCalendar(beginMs: Long): Boolean {
        return try {
            val um = context.getSystemService(UserManager::class.java) ?: return false
            val myUser = Process.myUserHandle()
            val profiles = runCatching { launcherApps.profiles }.getOrNull() ?: um.userProfiles
            for (profile in profiles) {
                if (profile == myUser) continue
                val uid = profile.identifier
                if (!HubWorkProfileGuard.isManagedOrPrivateProfile(context, uid)) continue
                if (HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, uid)) continue
                val activities = runCatching { launcherApps.getActivityList(null, profile) }
                    .getOrDefault(emptyList())
                val calActivity = activities.firstOrNull { info ->
                    val pkg = info.componentName.packageName.lowercase()
                    pkg.contains("calendar") || pkg.contains("etar") || pkg.contains("outlook")
                }
                if (calActivity != null) {
                    launcherApps.startMainActivity(calActivity.componentName, profile, null, null)
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun registerProfileStateReceiverIfNeeded() {
        if (profileReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
                addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
                addAction(Intent.ACTION_USER_UNLOCKED)
                addAction("android.intent.action.PROFILE_AVAILABLE")
                addAction("android.intent.action.PROFILE_UNAVAILABLE")
                addAction("android.intent.action.PROFILE_ACCESSIBLE")
                addAction("android.intent.action.PROFILE_INACCESSIBLE")
            }
            ContextCompat.registerReceiver(
                context.applicationContext,
                profileStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            profileReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering profile-state DLP receiver", e)
        }
    }

    private fun unregisterProfileStateReceiverIfNeeded() {
        if (!profileReceiverRegistered) return
        profileReceiverRegistered = false
        runCatching { context.applicationContext.unregisterReceiver(profileStateReceiver) }
    }

    private data class ProfileDlpState(
        val isManagedOrPrivate: Boolean,
        val isLockedOrQuiet: Boolean,
        val isCopyBlocked: Boolean,
    )

    private fun resolveProfileDlpState(userId: Int): ProfileDlpState {
        val appCtx = context.applicationContext
        if (!HubWorkProfileGuard.isManagedOrForeignProfile(userId)) {
            return ProfileDlpState(
                isManagedOrPrivate = false,
                isLockedOrQuiet = false,
                isCopyBlocked = false,
            )
        }
        val managedOrPrivate = HubWorkProfileGuard.isManagedOrPrivateProfile(appCtx, userId)
        if (!managedOrPrivate) {
            return ProfileDlpState(
                isManagedOrPrivate = false,
                isLockedOrQuiet = false,
                isCopyBlocked = false,
            )
        }
        return ProfileDlpState(
            isManagedOrPrivate = true,
            isLockedOrQuiet = HubWorkProfileGuard.isWorkProfileLockedOrQuiet(appCtx, userId),
            isCopyBlocked = HubWorkProfileGuard.isCrossProfileCopyBlocked(appCtx, userId),
        )
    }

    private fun sanitizeItemForProfileDlp(
        item: HubItem,
        dlpCache: MutableMap<Int, ProfileDlpState>? = null,
    ): HubItem {
        val state = dlpCache?.getOrPut(item.userId) { resolveProfileDlpState(item.userId) }
            ?: resolveProfileDlpState(item.userId)
        if (!state.isManagedOrPrivate) {
            return item
        }
        if (state.isLockedOrQuiet) {
            val mask = context.applicationContext.getString(R.string.hub_work_profile_locked_mask)
            return item.copy(
                body = mask,
                fullBody = mask,
                conversationContext = "",
                otpCode = null,
                isPickupCode = false,
            )
        }
        if (state.isCopyBlocked && (item.otpCode != null || item.isPickupCode)) {
            return item.copy(
                otpCode = null,
                isPickupCode = false,
            )
        }
        return item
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
        val now = System.currentTimeMillis()
        recentSelfReplies[sbnKey] = trimmed to now
        persistOutgoingReplyContext(HubDatabaseHelper.notificationId(sbnKey), sbnKey, trimmed, now)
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
            val matchedItems = cachedRawEvaluatedAll.filter { sbnKey in it.allSbnKeys() }
            val dbIds = LinkedHashSet<String>().apply {
                add(HubDatabaseHelper.notificationId(sbnKey))
                matchedItems.forEach { matched ->
                    add(matched.id)
                    matched.allSbnKeys().forEach { add(HubDatabaseHelper.notificationId(it)) }
                }
            }
            db.setReadState(dbIds, read = true, explicitUserMarkUnread = false)
            if (matchedItems.isNotEmpty()) {
                providerSync.writeSmsMmsReadState(matchedItems, read = true)
                providerSync.writeCallLogReadState(matchedItems, read = true)
            }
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
        if (voicemailObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(voicemailObserver) }
            voicemailObserverRegistered = false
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

        if (wantCalls && !voicemailObserverRegistered) {
            runCatching {
                resolver.registerContentObserver(
                    VoicemailContract.Voicemails.CONTENT_URI,
                    true,
                    voicemailObserver,
                )
                voicemailObserverRegistered = true
            }
        } else if (!wantCalls && voicemailObserverRegistered) {
            runCatching { resolver.unregisterContentObserver(voicemailObserver) }
            voicemailObserverRegistered = false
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

        val wantContacts = providerSync.hasPermission(Manifest.permission.READ_CONTACTS)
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

    private fun prepareBridgeMailItems(hasContactsPerm: Boolean): List<HubItem> {
        val rawMail = latestBridgeMailItems
        if (rawMail.isEmpty()) return emptyList()
        return rawMail.mapNotNull { mail ->
            if (mail.id in pendingHiddenMailKeys) return@mapNotNull null

            val seenTs = seenMailTimestamps[mail.id]
            val effectiveUnseen = !mail.isRead &&
                mail.isUnseen &&
                (seenTs == null || mail.timestampMs > seenTs) &&
                mail.timestampMs > lastMarkAllSeenMs

            val folder = mail.folderName.ifEmpty { extractMailFolderFromKey(mail.id) }
            val isFiledFolder = folder.isNotEmpty() &&
                !folder.equals("INBOX", ignoreCase = true) &&
                !folder.equals("Sent", ignoreCase = true) &&
                !folder.equals("Drafts", ignoreCase = true)

            var enrichedTitle = mail.title
            var enrichedPhoto = mail.contactPhotoUri
            if (hasContactsPerm && !mail.contactAddress.isNullOrBlank()) {
                val info = providerSync.resolveContactByAddress(mail.contactAddress)
                if (info != null) {
                    if ((enrichedTitle.isBlank() || enrichedTitle.contains('@')) &&
                        info.displayName.isNotEmpty()
                    ) {
                        enrichedTitle = info.displayName
                    }
                    if (enrichedPhoto == null) {
                        enrichedPhoto = info.photoUri
                    }
                }
            }

            mail.copy(
                title = enrichedTitle,
                isUnseen = effectiveUnseen,
                isFiled = mail.isFiled || isFiledFolder,
                folderName = folder,
                contactPhotoUri = enrichedPhoto,
            )
        }
    }

    private fun extractMailFolderFromKey(key: String): String {
        if (!key.startsWith(HubItem.NATIVE_MAIL_PREFIX)) return ""
        val rest = key.substring(HubItem.NATIVE_MAIL_PREFIX.length)
        val firstColon = rest.indexOf(':')
        val lastColon = rest.lastIndexOf(':')
        return if (firstColon > 0 && lastColon > firstColon) {
            rest.substring(firstColon + 1, lastColon)
        } else {
            ""
        }
    }

    private fun extractMailAccountIdLong(key: String): Long {
        if (!key.startsWith(HubItem.NATIVE_MAIL_PREFIX)) return -1L
        val rest = key.substring(HubItem.NATIVE_MAIL_PREFIX.length)
        val firstColon = rest.indexOf(':')
        return if (firstColon > 0) rest.substring(0, firstColon).toLongOrNull() ?: -1L else -1L
    }

    private fun enrichDbRowContactAndDuration(item: HubItem, hasContactsPerm: Boolean): HubItem {
        var photo = item.contactPhotoUri
        var title = item.title
        var subText = item.subText
        val rawAddr = item.contactAddress?.let(HubDeduplicator::stripBidiMarks)?.takeIf { it.isNotEmpty() }
        if (hasContactsPerm && !rawAddr.isNullOrBlank()) {
            val info = providerSync.resolveContactByAddress(rawAddr)
            if (info != null) {
                if (photo == null) photo = info.photoUri
                if ((title.isBlank() ||
                        HubDeduplicator.stripBidiMarks(title) == rawAddr ||
                        title.contains('@')) &&
                    info.displayName.isNotEmpty()
                ) {
                    title = info.displayName
                }
                if (subText.isBlank() && title != rawAddr && !rawAddr.contains('@')) {
                    subText = rawAddr
                }
            }
        }
        val formattedDur = if (item.source == HubSource.CALL && item.formattedCallDuration.isEmpty()) {
            providerSync.formatCallDurationOnly(item.callType, item.callDurationSec)
        } else {
            item.formattedCallDuration
        }
        return if (photo != item.contactPhotoUri ||
            title != item.title ||
            subText != item.subText ||
            rawAddr != item.contactAddress ||
            formattedDur != item.formattedCallDuration
        ) {
            item.copy(
                title = title,
                subText = subText,
                contactAddress = rawAddr,
                contactPhotoUri = photo,
                formattedCallDuration = formattedDur,
            )
        } else {
            item
        }
    }

    private fun rebuildAndEmitLocked() {
        val hasContactsPerm = providerSync.hasPermission(Manifest.permission.READ_CONTACTS)

        val wasFusedDirty = fusedDirty
        val rawEvaluatedAll = if (wasFusedDirty) {
            val dbRows = db.loadVisibleItems().map { enrichDbRowContactAndDuration(it, hasContactsPerm) }
            val bridgeMail = prepareBridgeMailItems(hasContactsPerm)
            val combinedInput = if (bridgeMail.isEmpty()) dbRows else dbRows + bridgeMail

            val deduped = HubDeduplicator.fuseAndDeduplicate(
                rawItems = combinedInput,
                liveHandles = liveHandles,
                mutedPackages = prefs.hubMutedPackages,
                includeSms = prefs.hubIncludeSms,
                includeCalls = prefs.hubIncludeCalls,
                defaultSmsPackage = defaultSmsPackage,
                defaultDialerPackage = defaultDialerPackage,
            )

            val prioEvaluated = priorityEngine.applyPriorityRules(
                items = deduped,
                manualRules = cachedPriorityRules,
                hasContactsPermission = hasContactsPerm,
            )
            cachedRawEvaluatedAll = prioEvaluated
            fusedDirty = false
            prioEvaluated
        } else {
            cachedRawEvaluatedAll
        }

        // Enforce Work/Private Profile DLP masking & cross-profile OTP stripping BEFORE indexing or UI emission
        val dlpCache = HashMap<Int, ProfileDlpState>(4)
        val sanitizedEvaluatedAll = rawEvaluatedAll.map { sanitizeItemForProfileDlp(it, dlpCache) }

        if (wasFusedDirty || dlpCache.values.any { it.isManagedOrPrivate }) {
            val warmedKeys = HashSet<String>()
            val searchDocs = ArrayList<SearchHubDoc>(sanitizedEvaluatedAll.size)
            for (item in sanitizedEvaluatedAll) {
                if (wasFusedDirty) {
                    val key = item.badgeKey
                    if (warmedKeys.add(key)) {
                        iconLoader.getPackageIcon(item.packageName, item.userId)
                    }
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
        }

        // Apply Display & Actions visibility preferences (hubHideSent & hubHideFiled)
        val hideSent = prefs.hubHideSent && activeFilter != HubFilter.Sent
        val hideFiled = prefs.hubHideFiled
        val displayVisibleRaw = if (hideSent || hideFiled) {
            sanitizedEvaluatedAll.filter { item ->
                if (hideSent && !item.isIncoming) return@filter false
                if (hideFiled && item.isFiled && item.isRead) return@filter false
                true
            }
        } else {
            sanitizedEvaluatedAll
        }

        val conversationView = prefs.hubConversationView
        val fusedAll = if (conversationView && activeFilter != HubFilter.Sent) {
            HubDeduplicator.collapseConversations(displayVisibleRaw)
        } else {
            displayVisibleRaw
        }
        cachedFusedAll = fusedAll

        // Counts & unseen state are computed on uncollapsed items so unread/unseen badges stay exact
        val unreadRaw = sanitizedEvaluatedAll.filterNot { it.isRead }
        val unreadPrioCount = unreadRaw.count { it.isPriority }
        val unreadNotifCount = unreadRaw.count {
            it.source == HubSource.NOTIFICATION && !it.isNativeMail && it.category != HubCategory.BLUETOOTH
        }
        val unreadSmsCount = unreadRaw.count { it.source == HubSource.SMS || it.source == HubSource.MMS }
        val unreadCallCount = unreadRaw.count { it.source == HubSource.CALL }
        val unreadBtCount = unreadRaw.count { it.category == HubCategory.BLUETOOTH }
        val unreadEmailCount = unreadRaw.count { it.category == HubCategory.EMAIL }
        val flaggedCount = sanitizedEvaluatedAll.count { it.isFlagged }

        val hasUnseenNotif = unreadRaw.any {
            it.isUnseen && it.source == HubSource.NOTIFICATION && !it.isNativeMail &&
                it.category != HubCategory.BLUETOOTH
        }
        val hasUnseenSms = unreadRaw.any {
            it.isUnseen && (it.source == HubSource.SMS || it.source == HubSource.MMS)
        }
        val hasUnseenCall = unreadRaw.any { it.isUnseen && it.source == HubSource.CALL }
        val hasUnseenBt = unreadRaw.any { it.isUnseen && it.category == HubCategory.BLUETOOTH }
        val hasUnseenEmail = unreadRaw.any { it.isUnseen && it.category == HubCategory.EMAIL }
        val hasAnyUnseen = unreadRaw.any { it.isUnseen }

        // Drive Zinwa P26 physical 7-color GPIO notification LED strictly from hasAnyUnseen
        ledAndAlertController.updateUnseenLedState(hasAnyUnseen)

        var peekGeneral = 0
        var peekEmail = 0
        var peekSms = 0
        var peekMessage = 0
        var peekMissedCall = 0
        for (item in unreadRaw) {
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

        // Exclude SMS, Dialer, Bluetooth, and built-in Native Mail from 3rd-party per-app rows
        val appSummaries = sanitizedEvaluatedAll
            .filterNot {
                it.isNativeMail ||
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
            HubFilter.Priority -> fusedAll.filter { it.isPriority }
            HubFilter.Unread -> fusedAll.filterNot { it.isRead }
            HubFilter.Flagged -> fusedAll.filter { it.isFlagged }
            HubFilter.Sent -> sanitizedEvaluatedAll.filter { !it.isIncoming }
            HubFilter.Attachments -> fusedAll.filter { it.hasAttachments }
            HubFilter.Notifications -> fusedAll.filter {
                it.source == HubSource.NOTIFICATION && !it.isNativeMail && it.category != HubCategory.BLUETOOTH
            }
            HubFilter.Sms -> fusedAll.filter { it.source == HubSource.SMS || it.source == HubSource.MMS }
            HubFilter.Calls -> fusedAll.filter { it.source == HubSource.CALL }
            HubFilter.Bluetooth -> fusedAll.filter { it.category == HubCategory.BLUETOOTH }
            is HubFilter.ByPackage -> fusedAll.filter {
                !it.isNativeMail && it.packageName == f.packageName && it.userId == f.userId
            }
            is HubFilter.MailAccount -> fusedAll.filter {
                it.isNativeMail && extractMailAccountIdLong(it.id) == f.accountId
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
                    for (gid in item.groupedItemIds) {
                        if (!tabById.containsKey(gid)) tabById[gid] = item
                    }
                }
                val seenRowIds = HashSet<String>()
                val matched = ArrayList<HubItem>(minOf(hits.size, tabFiltered.size))
                val highlights = HashMap<String, HubRowHighlight>(hits.size * 2)
                for (hit in hits) {
                    val item = tabById[hit.id] ?: continue
                    if (seenRowIds.add(item.id)) {
                        matched.add(item)
                    }
                    if (hit.id == item.id && (hit.titleSpans.isNotEmpty() || hit.bodySpans.isNotEmpty())) {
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

        val showBtTab = isBluetoothEnabledNow() || rawEvaluatedAll.any { it.category == HubCategory.BLUETOOTH }
        val visibleUnreadCount = filtered.count { !it.isRead }
        val missingPerms = computeMissingPermissions()
        val granted = isNotificationListenerGranted()

        // Authentic BB10 Red Splat (`*`) on App Grid icons strictly tracks UNSEEN items!
        val myUserId = Process.myUserHandle().identifier
        val unseenAppKeys = LinkedHashSet<String>()
        for (item in unreadRaw) {
            if (!item.isUnseen) continue
            if (!item.isNativeMail) {
                unseenAppKeys.add(item.badgeKey)
            }
            if (item.source == HubSource.SMS || item.source == HubSource.MMS) {
                unseenAppKeys.add(HubItem.makeBadgeKey(defaultSmsPackage, myUserId))
            } else if (item.source == HubSource.CALL) {
                unseenAppKeys.add(HubItem.makeBadgeKey(defaultDialerPackage, myUserId))
            }
        }
        onUnreadPackagesChanged(unseenAppKeys)

        val peekItems = fusedAll.take(30)

        _uiState.value = HubUiState(
            items = filtered,
            peekItems = peekItems,
            totalItemCount = fusedAll.size,
            totalUnreadCount = unreadRaw.size,
            visibleUnreadCount = visibleUnreadCount,
            unreadPriorityCount = unreadPrioCount,
            unreadNotificationCount = unreadNotifCount,
            unreadSmsCount = unreadSmsCount,
            unreadCallCount = unreadCallCount,
            unreadBluetoothCount = unreadBtCount,
            unreadEmailCount = unreadEmailCount,
            flaggedCount = flaggedCount,
            hasAnyUnseen = hasAnyUnseen,
            hasUnseenNotifications = hasUnseenNotif,
            hasUnseenSms = hasUnseenSms,
            hasUnseenCalls = hasUnseenCall,
            hasUnseenBluetooth = hasUnseenBt,
            hasUnseenEmail = hasUnseenEmail,
            unseenAppKeys = unseenAppKeys,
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
            conversationViewEnabled = conversationView,
            previewLines = prefs.hubPreviewLines,
            senderFirst = prefs.hubSenderFirst,
            pinchFilterMode = prefs.hubPinchFilterMode,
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
        if (prefs.hubIncludeSms && !providerSync.hasPermission(Manifest.permission.SEND_SMS)) {
            missing.add(Manifest.permission.SEND_SMS)
        }
        if (prefs.hubIncludeCalls && !providerSync.hasPermission(Manifest.permission.READ_CALL_LOG)) {
            missing.add(Manifest.permission.READ_CALL_LOG)
        }
        if (prefs.hubIncludeCalls && !providerSync.hasPermission(Manifest.permission.WRITE_CALL_LOG)) {
            missing.add(Manifest.permission.WRITE_CALL_LOG)
        }
        if (prefs.hubIncludeCalls && !providerSync.hasPermission(Manifest.permission.CALL_PHONE)) {
            missing.add(Manifest.permission.CALL_PHONE)
        }
        if (prefs.hubIncludeCalendar && !providerSync.hasPermission(Manifest.permission.READ_CALENDAR)) {
            missing.add(Manifest.permission.READ_CALENDAR)
        }
        if (prefs.hubIncludeCalendar && !providerSync.hasPermission(Manifest.permission.WRITE_CALENDAR)) {
            missing.add(Manifest.permission.WRITE_CALENDAR)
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
        private const val UNDO_COMMIT_DELAY_MS = 5_800L

        private val INTERNAL_OR_SYSTEM_HUB_PACKAGES = setOf(
            "org.p26.bb10launcher",
            "android",
            "com.android.systemui",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.mms",
            "com.android.mms.service",
            "com.android.bluetooth",
            "com.android.providers.telephony",
            "com.android.contacts",
            "com.android.providers.calendar",
        )
    }
}
