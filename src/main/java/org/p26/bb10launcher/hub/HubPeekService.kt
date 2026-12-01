/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.p26.bb10launcher.BB10LauncherApplication

/**
 * Lightweight privileged bound service supplying `SystemUI`'s `BB10LockscreenNotificationRepository`
 * with:
 * 1. Live 5-category unread summary counts plus unread provider / persisted Hub items (`SMS`, `MMS`,
 *    `CALL`, and dismissed persisted unread notifications) for BB10 Lockscreen fusion.
 * 2. Instant [MSG_FULL_HUB_VISIBLE] notification once [org.p26.bb10launcher.LauncherActivity]
 *    renders its interactive `HubPageView`, advancing lockscreen Red Spark (`*`) seen timestamps.
 *
 * All off-screen `SurfaceControlViewHost` rendering has been retired now that in-app Peek runs
 * in-process inside `LauncherActivity`. When `!app.prefs.isBB10UiEnabled()`, Hub state collection
 * stops and client registrations are ignored/cleared.
 */
class HubPeekService : Service() {

    private val app: BB10LauncherApplication
        get() = application as BB10LauncherApplication

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateCollectJob: Job? = null

    private val clients = ConcurrentHashMap<IBinder, Messenger>()
    private val deathRecipients = ConcurrentHashMap<IBinder, IBinder.DeathRecipient>()

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (!app.prefs.isBB10UiEnabled()) {
                stopObservingHubState()
                clearAllClients()
                return
            }
            when (msg.what) {
                MSG_REGISTER_CLIENT -> {
                    val replyTo = msg.replyTo
                    if (replyTo != null) {
                        registerClient(replyTo)
                        startObservingHubState()
                        sendUnreadCountsTo(replyTo, app.hubRepository.uiState.value)
                    }
                }
                MSG_UNREGISTER_CLIENT -> {
                    val binder = msg.replyTo?.binder
                    if (binder != null) {
                        unregisterClient(binder)
                    }
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val serviceMessenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        activeService = WeakReference(this)
    }

    override fun onBind(intent: Intent?): IBinder? {
        activeService = WeakReference(this)
        if (!app.prefs.isBB10UiEnabled()) {
            stopObservingHubState()
            clearAllClients()
            return null
        }
        return serviceMessenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopObservingHubState()
        clearAllClients()
        return false
    }

    override fun onDestroy() {
        stopObservingHubState()
        clearAllClients()
        scope.cancel()
        if (activeService.get() === this) {
            activeService = WeakReference(null)
        }
        super.onDestroy()
    }

    private fun registerClient(replyTo: Messenger) {
        val binder = replyTo.binder ?: return
        clients[binder] = replyTo
        if (!deathRecipients.containsKey(binder)) {
            val recipient = IBinder.DeathRecipient {
                incomingHandler.post { unregisterClient(binder) }
            }
            try {
                binder.linkToDeath(recipient, 0)
                deathRecipients[binder] = recipient
            } catch (e: RemoteException) {
                Log.w(TAG, "Client binder already dead on register", e)
                clients.remove(binder)
            }
        }
    }

    private fun unregisterClient(binder: IBinder) {
        clients.remove(binder)
        deathRecipients.remove(binder)?.let { recipient ->
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }
        if (clients.isEmpty()) {
            stopObservingHubState()
        }
    }

    private fun clearAllClients() {
        for ((binder, recipient) in deathRecipients) {
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }
        deathRecipients.clear()
        clients.clear()
    }

    private fun startObservingHubState() {
        if (!app.prefs.isBB10UiEnabled()) {
            stopObservingHubState()
            return
        }
        if (stateCollectJob?.isActive == true) return
        stateCollectJob = scope.launch {
            app.hubRepository.uiState.collect { state ->
                if (!app.prefs.isBB10UiEnabled()) {
                    stopObservingHubState()
                    clearAllClients()
                    return@collect
                }
                broadcastUnreadCounts(state)
            }
        }
    }

    private fun stopObservingHubState() {
        stateCollectJob?.cancel()
        stateCollectJob = null
    }

    private fun buildUnreadCountsBundle(state: HubUiState): Bundle {
        val peek = state.peekCounts

        val seenIds = HashSet<String>()
        val unreadCandidates = ArrayList<HubItem>(MAX_LOCKSCREEN_PROV_ITEMS)
        for (item in state.peekItems) {
            if (!item.isRead && seenIds.add(item.id)) {
                unreadCandidates.add(item)
            }
        }
        for (item in state.items) {
            if (!item.isRead && seenIds.add(item.id)) {
                unreadCandidates.add(item)
            }
        }

        val providerUnread = unreadCandidates
            .filter {
                it.source == HubSource.SMS ||
                    it.source == HubSource.MMS ||
                    it.source == HubSource.CALL
            }
            .sortedByDescending { it.timestampMs }

        val dismissedPersistedNotifs = unreadCandidates
            .filter { it.source == HubSource.NOTIFICATION && !it.isActiveNotification }
            .sortedByDescending { it.timestampMs }

        val selected = ArrayList<HubItem>(MAX_LOCKSCREEN_PROV_ITEMS)
        for (item in providerUnread) {
            if (selected.size >= MAX_LOCKSCREEN_PROV_ITEMS) break
            selected.add(item)
        }
        for (item in dismissedPersistedNotifs) {
            if (selected.size >= MAX_LOCKSCREEN_PROV_ITEMS) break
            selected.add(item)
        }

        val count = selected.size
        val ids = ArrayList<String>(count)
        val cats = IntArray(count)
        val titles = ArrayList<String>(count)
        val bodies = ArrayList<String>(count)
        val times = LongArray(count)
        val sbnKeys = ArrayList<String>(count)
        val appNames = ArrayList<String>(count)

        for (i in 0 until count) {
            val item = selected[i]
            ids.add(item.id)
            cats[i] = mapLockscreenCategoryCode(item)
            titles.add(item.title.ifBlank { item.appName })
            bodies.add(item.body.ifBlank { item.subText })
            times[i] = item.timestampMs
            sbnKeys.add(item.allSbnKeys().joinToString("\n"))
            appNames.add(item.appName)
        }

        return Bundle().apply {
            putInt(KEY_UNREAD_EMAIL, peek.emailCount)
            putInt(KEY_UNREAD_MESSAGES, peek.messageCount)
            putInt(KEY_UNREAD_CALLS, peek.missedCallCount)
            putInt(KEY_UNREAD_TOTAL, state.totalUnreadCount)
            putStringArrayList(KEY_LS_PROV_IDS, ids)
            putIntArray(KEY_LS_PROV_CATS, cats)
            putStringArrayList(KEY_LS_PROV_TITLES, titles)
            putStringArrayList(KEY_LS_PROV_BODIES, bodies)
            putLongArray(KEY_LS_PROV_TIMES, times)
            putStringArrayList(KEY_LS_PROV_SBN_KEYS, sbnKeys)
            putStringArrayList(KEY_LS_PROV_APP_NAMES, appNames)
        }
    }

    private fun mapLockscreenCategoryCode(item: HubItem): Int {
        return when {
            item.source == HubSource.CALL || item.category == HubCategory.MISSED_CALL -> CAT_CODE_CALL
            item.source == HubSource.SMS ||
                item.source == HubSource.MMS ||
                item.category == HubCategory.SMS -> CAT_CODE_SMS
            item.category == HubCategory.EMAIL -> CAT_CODE_EMAIL
            item.category == HubCategory.MESSAGE -> CAT_CODE_CHAT
            else -> CAT_CODE_BELL
        }
    }

    private fun sendUnreadCountsTo(target: Messenger, state: HubUiState) {
        val peek = state.peekCounts
        val msg = Message.obtain(
            null,
            MSG_UNREAD_COUNTS,
            peek.generalCount,
            peek.smsCount,
        ).apply {
            data = buildUnreadCountsBundle(state)
        }
        sendToClientSafely(target.binder, target, msg)
    }

    private fun broadcastUnreadCounts(state: HubUiState) {
        if (clients.isEmpty()) return
        val peek = state.peekCounts
        val sharedPayload = buildUnreadCountsBundle(state)
        for ((binder, client) in clients) {
            val msg = Message.obtain(
                null,
                MSG_UNREAD_COUNTS,
                peek.generalCount,
                peek.smsCount,
            ).apply {
                data = Bundle(sharedPayload)
            }
            sendToClientSafely(binder, client, msg)
        }
    }

    private fun sendFullHubVisibleInternal() {
        if (!app.prefs.isBB10UiEnabled() || clients.isEmpty()) return
        for ((binder, client) in clients) {
            sendToClientSafely(binder, client, Message.obtain(null, MSG_FULL_HUB_VISIBLE))
        }
    }

    private fun sendToClientSafely(binder: IBinder?, client: Messenger, msg: Message) {
        try {
            client.send(msg)
        } catch (e: RemoteException) {
            Log.w(TAG, "Client messenger dead, removing registration", e)
            if (binder != null) {
                unregisterClient(binder)
            }
        }
    }

    companion object {
        private const val TAG = "HubPeekService"
        private const val MAX_LOCKSCREEN_PROV_ITEMS = 25

        private const val CAT_CODE_BELL = 1
        private const val CAT_CODE_EMAIL = 2
        private const val CAT_CODE_SMS = 3
        private const val CAT_CODE_CHAT = 4
        private const val CAT_CODE_CALL = 5

        const val ACTION_HUB_PEEK = "org.p26.bb10launcher.action.HUB_PEEK"

        // Client -> Service
        const val MSG_REGISTER_CLIENT = 1
        const val MSG_UNREGISTER_CLIENT = 4

        // Service -> Client
        const val MSG_UNREAD_COUNTS = 102
        const val MSG_FULL_HUB_VISIBLE = 103

        const val KEY_UNREAD_EMAIL = "unread_email"
        const val KEY_UNREAD_MESSAGES = "unread_messages"
        const val KEY_UNREAD_CALLS = "unread_calls"
        const val KEY_UNREAD_TOTAL = "unread_total"

        // Lockscreen secondary provider/Hub sync payload keys
        const val KEY_LS_PROV_IDS = "ls_prov_ids"
        const val KEY_LS_PROV_CATS = "ls_prov_cats"
        const val KEY_LS_PROV_TITLES = "ls_prov_titles"
        const val KEY_LS_PROV_BODIES = "ls_prov_bodies"
        const val KEY_LS_PROV_TIMES = "ls_prov_times"
        const val KEY_LS_PROV_SBN_KEYS = "ls_prov_sbn_keys"
        const val KEY_LS_PROV_APP_NAMES = "ls_prov_app_names"

        @Volatile
        private var activeService: WeakReference<HubPeekService?> = WeakReference(null)

        fun notifyFullHubVisible() {
            activeService.get()?.let { service ->
                service.incomingHandler.post { service.sendFullHubVisibleInternal() }
            }
        }

        internal fun onModeDisabled() {
            activeService.get()?.let { service ->
                service.incomingHandler.post {
                    service.stopObservingHubState()
                    service.clearAllClients()
                }
            }
        }
    }
}
