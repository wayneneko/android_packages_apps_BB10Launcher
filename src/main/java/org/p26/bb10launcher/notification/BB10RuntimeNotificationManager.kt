/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.notification

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.ServiceManager
import android.os.SystemClock
import android.os.UserHandle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.android.internal.policy.SystemBarUtils
import com.android.internal.statusbar.IStatusBarService
import com.android.internal.statusbar.NotificationVisibility
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.p26.bb10launcher.BB10LauncherApplication
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubNotificationListenerService
import org.p26.bb10launcher.hub.HubRepository
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.quickstep.BB10SystemUiBridge

/**
 * In-process orchestrator for all BB10 OS 10.3 runtime notification overlays inside `BB10Launcher`:
 * 1. **Instant Preview** (`BB10InstantPreviewView`): ~3.5s top-of-screen toast strip with inline
 *    direct reply (`RemoteInput`), OTP/pickup code one-tap copy, and incoming call tiles.
 * 2. **Persistent Progress Toast** (`BB10PersistentToastView`): Live Bluetooth transfer strip
 *    (with completion flash) and 9s auto-minimizing download capsule.
 * 3. **System Prompt Dialog** (`BB10SystemPromptDialogView`): Centered modal popup for immediate
 *    Bluetooth OPP / pairing / Nearby / USB binary confirmations.
 *
 * Key guarantees:
 * - Zero background footprint in Native Android Mode (`setModeEnabled(false)` tears down all
 *   windows, unregisters system receivers, cancels coroutines, and clears cached state).
 * - Hardware keyboard focus safety: collapsed Instant Preview and Persistent Progress Toast keep
 *   `FLAG_NOT_FOCUSABLE` set so incoming alerts NEVER steal Zinwa P26 physical QWERTY focus.
 * - Automatic Keyguard / Shade / Quick Settings suppression via [BB10SystemUiBridge.sysUiStateFlags]
 *   and [KeyguardManager.isKeyguardLocked].
 */
class BB10RuntimeNotificationManager private constructor(context: Context) {

    private data class RankingSnapshot(
        val hasRanking: Boolean,
        val importance: Int,
        val isConversation: Boolean,
        val matchesInterruptionFilter: Boolean,
        val suppressedVisualEffects: Int,
    )

    private data class TrackedEntry(
        val sbn: StatusBarNotification,
        val ranking: RankingSnapshot,
        val route: BB10NotificationRouter.Route,
    )

    private data class PendingGroupChild(
        val sbn: StatusBarNotification,
        val ranking: RankingSnapshot,
        val postedUptimeMs: Long,
    )

    private data class SingleLineExtracted(
        val title: String,
        val body: String,
        val personIcon: Icon?,
        val isSelfSent: Boolean,
    )

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val windowManager: WindowManager? = appContext.getSystemService(WindowManager::class.java)
    private val keyguardManager: KeyguardManager? = appContext.getSystemService(KeyguardManager::class.java)
    private val powerManager: PowerManager? = appContext.getSystemService(PowerManager::class.java)
    private val notificationManager: NotificationManager? =
        appContext.getSystemService(NotificationManager::class.java)

    private val hubRepository: HubRepository?
        get() = (appContext as? BB10LauncherApplication)?.hubRepository

    @Volatile
    private var modeEnabled: Boolean = false
    private var sysUiStateJob: Job? = null
    private var receiverRegistered: Boolean = false

    // Main-thread confined runtime notification state
    private val activeEntries = LinkedHashMap<String, TrackedEntry>()
    private val lastContentSignatures = HashMap<String, Int>()
    private val seenSummaryKeys = HashSet<String>()
    private val recentGroupSummaryAlerts = HashMap<String, Long>()
    private val pendingGroupChildren = HashMap<String, PendingGroupChild>()
    private var currentInterruptionFilter: Int = NotificationListenerService.INTERRUPTION_FILTER_ALL

    // Instant Preview window state
    private var previewView: BB10InstantPreviewView? = null
    private var previewWindowParams: WindowManager.LayoutParams? = null
    private var previewWindowAttached: Boolean = false
    private var activePreviewModel: BB10PreviewModel? = null
    private var isPreviewVisible: Boolean = false
    private var isPreviewUserInteracting: Boolean = false
    private val previewAutoDismissToken = Any()

    // Persistent Progress Toast window state
    private var toastView: BB10PersistentToastView? = null
    private var toastWindowParams: WindowManager.LayoutParams? = null
    private var toastWindowAttached: Boolean = false
    private var activeToastModel: BB10PersistentToastModel? = null
    private var isFlashingToastCompletion: Boolean = false
    private val minimizedToastKeys = HashSet<String>()
    private val toastAutoMinimizeToken = Any()

    // System Prompt Dialog window state
    private var dialogView: BB10SystemPromptDialogView? = null
    private var dialogWindowParams: WindowManager.LayoutParams? = null
    private var dialogWindowAttached: Boolean = false
    private var activeDialogModel: BB10PromptDialogModel? = null
    private val dismissedDialogHashes = HashMap<String, Int>()

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF,
                Intent.ACTION_USER_PRESENT,
                -> onOverlayGateChangedOnMain()
                Intent.ACTION_CONFIGURATION_CHANGED -> {
                    if (!modeEnabled) return
                    previewView?.updateStatusBarHeight(SystemBarUtils.getStatusBarHeight(appContext))
                    syncToastWindowLayout()
                }
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                    currentInterruptionFilter = resolveInterruptionFilterFallback()
                }
            }
        }
    }

    private val previewCallbacks = object : BB10InstantPreviewView.Callbacks {
        override fun onBodyClicked(model: BB10PreviewModel) {
            sendPendingIntentAllowed(model.contentIntent, model.key)
            hubRepository?.markReadBySbnKeyInDbOnly(model.key)
            if (model.autoCancelOnTap) {
                notifySystemClickOrCancel(model.key)
            }
            hidePreviewImmediate()
        }

        override fun onActionClicked(
            model: BB10PreviewModel,
            action: BB10PreviewModel.ActionSpec,
        ) {
            sendPendingIntentAllowed(action.actionIntent, model.key)
            hubRepository?.markReadBySbnKeyInDbOnly(model.key)
            hidePreviewImmediate()
        }

        override fun onSendInlineReply(
            model: BB10PreviewModel,
            replySpec: BB10PreviewModel.ReplySpec,
            text: String,
        ): Boolean {
            return try {
                val results = Bundle()
                for (ri in replySpec.remoteInputs) {
                    results.putCharSequence(ri.resultKey, text)
                }
                val fillIn = Intent()
                RemoteInput.addResultsToIntent(replySpec.remoteInputs, fillIn, results)
                val opts = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                    )
                    .toBundle()
                replySpec.actionIntent.send(appContext, 0, fillIn, null, null, null, opts)
                hubRepository?.recordSelfReply(model.key, text)
                true
            } catch (e: Exception) {
                Log.w(TAG, "Inline reply failed for ${model.key}", e)
                false
            }
        }

        override fun onCopyOtpClicked(code: String) {
            try {
                val cm = appContext.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("OTP", code))
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.bb10_toast_code_copied),
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (e: Exception) {
                Log.w(TAG, "Failed copying OTP code", e)
            }
            activePreviewModel?.key?.let { key ->
                hubRepository?.markReadBySbnKeyInDbOnly(key)
            }
            hidePreviewImmediate()
        }

        override fun onDismissPreviewOnly() {
            hidePreviewImmediate()
        }

        override fun onReplyExpandedChanged(expanded: Boolean) {
            updatePreviewWindowFlags(visible = isPreviewVisible, focusable = expanded)
            if (expanded) {
                cancelPreviewAutoDismiss()
            } else if (isPreviewVisible) {
                schedulePreviewAutoDismissIfNeeded()
            }
        }

        override fun onUserInteractionActiveChanged(active: Boolean) {
            isPreviewUserInteracting = active
            if (active) {
                cancelPreviewAutoDismiss()
            } else if (isPreviewVisible && previewView?.isReplyExpanded != true) {
                schedulePreviewAutoDismissIfNeeded()
            }
        }
    }

    private val toastCallbacks = object : BB10PersistentToastView.Callbacks {
        override fun onToastClicked(model: BB10PersistentToastModel) {
            sendPendingIntentAllowed(model.contentIntent, model.key)
        }

        override fun onCancelActionClicked(
            model: BB10PersistentToastModel,
            intent: PendingIntent,
        ) {
            sendPendingIntentAllowed(intent, model.key)
        }

        override fun onMinimizedChanged(minimized: Boolean) {
            val key = activeToastModel?.key
            if (key != null) {
                if (minimized) minimizedToastKeys.add(key) else minimizedToastKeys.remove(key)
            }
            mainHandler.removeCallbacksAndMessages(toastAutoMinimizeToken)
            syncToastWindowLayout()
        }
    }

    private val dialogCallbacks = object : BB10SystemPromptDialogView.Callbacks {
        override fun onPositiveClicked(model: BB10PromptDialogModel) {
            val target = model.positiveIntent ?: model.contentIntent
            sendPendingIntentAllowed(target, model.key)
            dismissedDialogHashes[model.key] = dialogContentSignature(model)
            dismissDialogAnimated()
        }

        override fun onNegativeClicked(model: BB10PromptDialogModel) {
            sendPendingIntentAllowed(model.negativeIntent, model.key)
            dismissedDialogHashes[model.key] = dialogContentSignature(model)
            dismissDialogAnimated()
        }

        override fun onCloseOverlayOnly(model: BB10PromptDialogModel) {
            dismissedDialogHashes[model.key] = dialogContentSignature(model)
            dismissDialogAnimated()
        }
    }

    init {
        if (LauncherPrefs(appContext).isBB10UiEnabled()) {
            setModeEnabled(true)
        }
    }

    fun setModeEnabled(enabled: Boolean) {
        runOnMain {
            if (modeEnabled == enabled) {
                if (enabled) {
                    reconcileToastAndDialogOnMain()
                }
                return@runOnMain
            }
            modeEnabled = enabled
            if (enabled) {
                currentInterruptionFilter = resolveInterruptionFilterFallback()
                registerSystemReceiverIfNeeded()
                startObservingSysUiState()
                reconcileToastAndDialogOnMain()
            } else {
                stopObservingSysUiState()
                unregisterSystemReceiverIfNeeded()
                clearAllStateOnMain()
                teardownAllWindowsImmediate()
            }
        }
    }

    internal fun onListenerConnected(
        activeNotifications: Array<StatusBarNotification>,
        rankingMap: NotificationListenerService.RankingMap?,
        interruptionFilter: Int,
    ) {
        runOnMain {
            if (!modeEnabled) return@runOnMain
            currentInterruptionFilter = normalizeInterruptionFilter(interruptionFilter)
            activeEntries.clear()
            lastContentSignatures.clear()
            seenSummaryKeys.clear()
            recentGroupSummaryAlerts.clear()
            pendingGroupChildren.clear()

            var ringingCallCandidate: BB10PreviewModel? = null
            for (sbn in activeNotifications) {
                val notif = sbn.notification ?: continue
                if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) {
                    seenSummaryKeys.add(sbn.key)
                    continue
                }
                val ranking = parseRanking(sbn.key, rankingMap)
                val route = BB10NotificationRouter.classify(
                    sbn = sbn,
                    importance = ranking.importance,
                    isConversation = ranking.isConversation,
                )
                activeEntries[sbn.key] = TrackedEntry(sbn, ranking, route)
                lastContentSignatures[sbn.key] = computeContentSignature(sbn)

                if (ringingCallCandidate == null &&
                    route == BB10NotificationRouter.Route.INSTANT_PREVIEW_AND_HUB &&
                    notif.category == Notification.CATEGORY_CALL &&
                    notif.fullScreenIntent != null
                ) {
                    ringingCallCandidate = extractPreviewModel(sbn)
                }
            }

            reconcileToastAndDialogOnMain()
            if (ringingCallCandidate != null && isOverlayAllowedUnlocked()) {
                BB10SystemUiBridge.updatePeekStatusBar(
                    showBatteryPercent = false,
                    showBlackDateHeader = false,
                    lingerOnCancel = false,
                    immediateClear = true,
                )
                showPreviewOnMain(ringingCallCandidate)
            }
        }
    }

    internal fun onListenerDisconnected() {
        runOnMain {
            clearAllStateOnMain()
            hidePreviewImmediate()
            isFlashingToastCompletion = false
            hideToastImmediate()
            hideDialogImmediate()
        }
    }

    internal fun onInterruptionFilterChanged(interruptionFilter: Int) {
        runOnMain {
            currentInterruptionFilter = normalizeInterruptionFilter(interruptionFilter)
        }
    }

    internal fun onNotificationRankingUpdate(rankingMap: NotificationListenerService.RankingMap?) {
        if (rankingMap == null) return
        runOnMain {
            if (!modeEnabled || activeEntries.isEmpty()) return@runOnMain
            val keys = ArrayList(activeEntries.keys)
            for (key in keys) {
                val existing = activeEntries[key] ?: continue
                val updatedRanking = parseRanking(key, rankingMap)
                val updatedRoute = BB10NotificationRouter.classify(
                    sbn = existing.sbn,
                    importance = updatedRanking.importance,
                    isConversation = updatedRanking.isConversation,
                )
                activeEntries[key] = TrackedEntry(existing.sbn, updatedRanking, updatedRoute)
            }
            reconcileToastAndDialogOnMain()
        }
    }

    internal fun onNotificationPosted(
        sbn: StatusBarNotification,
        rankingMap: NotificationListenerService.RankingMap?,
        interruptionFilter: Int,
    ) {
        runOnMain {
            if (!modeEnabled) return@runOnMain
            currentInterruptionFilter = normalizeInterruptionFilter(interruptionFilter)

            val notif = sbn.notification ?: return@runOnMain
            val ranking = parseRanking(sbn.key, rankingMap)
            pruneExpiredGroupBursts()

            if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) {
                handleGroupSummaryPostedOnMain(sbn, notif, ranking)
                return@runOnMain
            }

            val wasAlreadyActiveKey = activeEntries.containsKey(sbn.key)
            val prevSig = lastContentSignatures[sbn.key]
            val nextSig = computeContentSignature(sbn)
            lastContentSignatures[sbn.key] = nextSig

            val route = BB10NotificationRouter.classify(
                sbn = sbn,
                importance = ranking.importance,
                isConversation = ranking.isConversation,
            )
            activeEntries[sbn.key] = TrackedEntry(sbn, ranking, route)

            reconcileToastAndDialogOnMain()

            // Update or dismiss currently visible Instant Preview if same key
            if (isPreviewVisible && activePreviewModel?.key == sbn.key) {
                if (route == BB10NotificationRouter.Route.INSTANT_PREVIEW_AND_HUB && !isSelfSentOrEcho(sbn)) {
                    val updated = extractPreviewModel(sbn)
                    if (updated != null) {
                        activePreviewModel = updated
                        previewView?.bindModel(updated, animateIn = false)
                        if (previewView?.isReplyExpanded != true && !isPreviewUserInteracting) {
                            schedulePreviewAutoDismissIfNeeded()
                        }
                    } else {
                        previewView?.animateOutUp { hidePreviewImmediate() }
                    }
                } else {
                    previewView?.animateOutUp { hidePreviewImmediate() }
                }
                return@runOnMain
            }

            if (route != BB10NotificationRouter.Route.INSTANT_PREVIEW_AND_HUB) return@runOnMain
            if (!isOverlayAllowedUnlocked()) return@runOnMain
            if (isSelfSentOrEcho(sbn)) return@runOnMain

            val isCall = isIncomingCallNotification(notif)
            val isAlarm = notif.category == Notification.CATEGORY_ALARM ||
                notif.category == Notification.CATEGORY_STOPWATCH
            val isCallOrAlarm = isCall || isAlarm

            if (!isAllowedByDnd(currentInterruptionFilter, ranking, isCall, isAlarm)) {
                return@runOnMain
            }

            if (!isCallOrAlarm) {
                if (ranking.importance < NotificationManager.IMPORTANCE_DEFAULT) return@runOnMain
                if (runCatching { notif.isSilent }.getOrDefault(false)) return@runOnMain
                val onlyAlertOnce = (notif.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0
                if (onlyAlertOnce && wasAlreadyActiveKey) return@runOnMain
                if (prevSig != null && prevSig == nextSig) return@runOnMain

                if (sbn.isGroup && notif.groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY) {
                    val groupKey = sbn.groupKey
                    val summaryAlertTime = groupKey?.let { recentGroupSummaryAlerts.remove(it) }
                    if (summaryAlertTime == null) {
                        if (!groupKey.isNullOrEmpty()) {
                            pendingGroupChildren[groupKey] = PendingGroupChild(
                                sbn = sbn,
                                ranking = ranking,
                                postedUptimeMs = SystemClock.uptimeMillis(),
                            )
                        }
                        return@runOnMain
                    }
                }
            }

            tryPresentInstantPreviewOnMain(sbn)
        }
    }

    internal fun onNotificationRemoved(
        sbn: StatusBarNotification,
        @Suppress("UNUSED_PARAMETER") rankingMap: NotificationListenerService.RankingMap?,
        reason: Int,
    ) {
        runOnMain {
            seenSummaryKeys.remove(sbn.key)
            activeEntries.remove(sbn.key)
            lastContentSignatures.remove(sbn.key)
            minimizedToastKeys.remove(sbn.key)
            dismissedDialogHashes.remove(sbn.key)
            sbn.groupKey?.let { grp ->
                if (pendingGroupChildren[grp]?.sbn?.key == sbn.key) {
                    pendingGroupChildren.remove(grp)
                }
            }

            if (!modeEnabled) return@runOnMain

            if (isPreviewVisible && activePreviewModel?.key == sbn.key) {
                previewView?.animateOutUp { hidePreviewImmediate() }
            }

            val wasActiveBluetooth =
                activeToastModel?.key == sbn.key && activeToastModel?.isBluetooth == true
            if (wasActiveBluetooth &&
                reason != NotificationListenerService.REASON_CANCEL &&
                reason != NotificationListenerService.REASON_CANCEL_ALL &&
                reason != NotificationListenerService.REASON_CLICK &&
                reason != NotificationListenerService.REASON_LISTENER_CANCEL &&
                isOverlayAllowedUnlocked()
            ) {
                activeToastModel = null
                isFlashingToastCompletion = true
                toastView?.showCompletionFlash(
                    appContext.getString(R.string.bb10_progress_toast_complete),
                ) {
                    isFlashingToastCompletion = false
                    reconcileToastAndDialogOnMain()
                }
            } else {
                reconcileToastAndDialogOnMain()
            }
        }
    }

    private fun handleGroupSummaryPostedOnMain(
        sbn: StatusBarNotification,
        notif: Notification,
        ranking: RankingSnapshot,
    ) {
        val wasAlreadySeen = !seenSummaryKeys.add(sbn.key)
        val groupKey = sbn.groupKey ?: return
        if (notif.groupAlertBehavior == Notification.GROUP_ALERT_CHILDREN) return
        if (runCatching { notif.isSilent }.getOrDefault(false)) return
        if (ranking.importance < NotificationManager.IMPORTANCE_DEFAULT) return
        val onlyAlertOnce = (notif.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0
        if (onlyAlertOnce && wasAlreadySeen) return
        if (!isOverlayAllowedUnlocked()) return
        if (!isAllowedByDnd(currentInterruptionFilter, ranking, isCall = false, isAlarm = false)) return

        val pendingChild = pendingGroupChildren.remove(groupKey)
        if (pendingChild != null &&
            SystemClock.uptimeMillis() - pendingChild.postedUptimeMs <= GROUP_BURST_WINDOW_MS
        ) {
            if (!isSelfSentOrEcho(pendingChild.sbn)) {
                tryPresentInstantPreviewOnMain(pendingChild.sbn)
            }
        } else {
            recentGroupSummaryAlerts[groupKey] = SystemClock.uptimeMillis()
        }
    }

    private fun pruneExpiredGroupBursts() {
        val now = SystemClock.uptimeMillis()
        recentGroupSummaryAlerts.entries.removeIf { now - it.value > GROUP_BURST_WINDOW_MS }
        pendingGroupChildren.entries.removeIf { now - it.value.postedUptimeMs > GROUP_BURST_WINDOW_MS }
    }

    private fun tryPresentInstantPreviewOnMain(sbn: StatusBarNotification) {
        val model = extractPreviewModel(sbn) ?: return

        // Authentic BB10 10.3 anti-interruption lock: never replace an open inline reply with a
        // different conversation's preview (incoming phone calls still take priority).
        if (isPreviewVisible &&
            previewView?.isReplyExpanded == true &&
            activePreviewModel?.key != model.key &&
            !model.isIncomingCall
        ) {
            return
        }

        // Clear any lingering Peek status bar state before sliding the top Instant Preview in
        BB10SystemUiBridge.updatePeekStatusBar(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            lingerOnCancel = false,
            immediateClear = true,
        )
        showPreviewOnMain(model)
    }

    private fun onOverlayGateChangedOnMain() {
        runOnMain {
            if (!isOverlayAllowedUnlocked()) {
                hidePreviewImmediate()
                isFlashingToastCompletion = false
                hideToastImmediate()
                hideDialogImmediate()
            } else {
                reconcileToastAndDialogOnMain()
            }
        }
    }

    private fun isOverlayAllowedUnlocked(): Boolean {
        if (!modeEnabled) return false
        if (keyguardManager?.isKeyguardLocked == true) return false
        if (powerManager?.isInteractive == false) return false
        if (BB10SystemUiBridge.isKeyguardOrShadeBlockingOverlays()) return false
        return true
    }

    private fun reconcileToastAndDialogOnMain() {
        if (!isOverlayAllowedUnlocked()) {
            isFlashingToastCompletion = false
            hideToastImmediate()
            hideDialogImmediate()
            return
        }
        reconcileToastOnMain()
        reconcileDialogOnMain()
    }

    // -------------------------------------------------------------------------
    // Instant Preview Window Management
    // -------------------------------------------------------------------------

    private fun showPreviewOnMain(model: BB10PreviewModel) {
        ensurePreviewWindowAttached()
        val view = previewView ?: return
        val wasAlreadyVisibleSameKey = isPreviewVisible && activePreviewModel?.key == model.key
        activePreviewModel = model
        isPreviewVisible = true

        view.updateStatusBarHeight(SystemBarUtils.getStatusBarHeight(appContext))
        view.visibility = View.VISIBLE
        updatePreviewWindowFlags(visible = true, focusable = view.isReplyExpanded)
        view.bindModel(model, animateIn = !wasAlreadyVisibleSameKey)

        if (!view.isReplyExpanded && !isPreviewUserInteracting) {
            schedulePreviewAutoDismissIfNeeded()
        }
    }

    private fun hidePreviewImmediate() {
        cancelPreviewAutoDismiss()
        isPreviewVisible = false
        isPreviewUserInteracting = false
        activePreviewModel = null
        val view = previewView ?: return
        view.resetImmediate()
        view.visibility = View.GONE
        updatePreviewWindowFlags(visible = false, focusable = false)
    }

    private fun ensurePreviewWindowAttached() {
        if (previewWindowAttached && previewView != null) return
        val wm = windowManager ?: return
        val view = BB10InstantPreviewView(appContext, previewCallbacks).apply {
            visibility = View.GONE
            updateStatusBarHeight(SystemBarUtils.getStatusBarHeight(appContext))
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL,
            PREVIEW_FLAGS_HIDDEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = "BB10InstantPreview"
            gravity = Gravity.TOP or Gravity.FILL_HORIZONTAL
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            privateFlags = privateFlags or
                WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS
        }
        try {
            wm.addView(view, lp)
            previewView = view
            previewWindowParams = lp
            previewWindowAttached = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach BB10InstantPreview window", e)
        }
    }

    private fun updatePreviewWindowFlags(visible: Boolean, focusable: Boolean) {
        val wm = windowManager ?: return
        val view = previewView ?: return
        val lp = previewWindowParams ?: return
        if (!previewWindowAttached) return

        val desiredFlags = when {
            !visible -> PREVIEW_FLAGS_HIDDEN
            focusable -> PREVIEW_FLAGS_VISIBLE_FOCUSABLE
            else -> PREVIEW_FLAGS_VISIBLE_NON_FOCUSABLE
        }
        if (lp.flags != desiredFlags) {
            lp.flags = desiredFlags
            try {
                wm.updateViewLayout(view, lp)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to update BB10InstantPreview window flags", e)
            }
        }
    }

    private fun teardownPreviewWindowImmediate() {
        hidePreviewImmediate()
        val view = previewView
        if (previewWindowAttached && view != null) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
        previewWindowAttached = false
        previewView = null
        previewWindowParams = null
    }

    private fun schedulePreviewAutoDismissIfNeeded() {
        cancelPreviewAutoDismiss()
        val model = activePreviewModel ?: return
        if (!isPreviewVisible || model.autoDismissMs <= 0L) return
        mainHandler.postDelayed(
            {
                if (isPreviewVisible &&
                    activePreviewModel?.key == model.key &&
                    previewView?.isReplyExpanded != true &&
                    !isPreviewUserInteracting
                ) {
                    previewView?.animateOutUp { hidePreviewImmediate() }
                }
            },
            previewAutoDismissToken,
            model.autoDismissMs,
        )
    }

    private fun cancelPreviewAutoDismiss() {
        mainHandler.removeCallbacksAndMessages(previewAutoDismissToken)
    }

    // -------------------------------------------------------------------------
    // Persistent Progress Toast Window Management
    // -------------------------------------------------------------------------

    private fun reconcileToastOnMain() {
        if (isFlashingToastCompletion) return

        val candidate = activeEntries.values
            .filter { it.route == BB10NotificationRouter.Route.PERSISTENT_PROGRESS_TOAST }
            .sortedWith(
                compareByDescending<TrackedEntry> {
                    BB10NotificationRouter.isBluetoothPackage(it.sbn.packageName.orEmpty())
                }.thenByDescending { it.sbn.postTime },
            )
            .firstNotNullOfOrNull { extractToastModel(it.sbn) }

        if (candidate == null) {
            hideToastImmediate()
            return
        }

        val prevKey = activeToastModel?.key
        val isNewKey = prevKey != candidate.key
        activeToastModel = candidate

        ensureToastWindowAttached()
        val view = toastView ?: return
        view.visibility = View.VISIBLE

        val wantMinimized = !candidate.isBluetooth && candidate.key in minimizedToastKeys
        if (view.isMinimized != wantMinimized) {
            view.setMinimizedState(wantMinimized)
        }
        syncToastWindowLayout(visible = true)
        view.bindModel(candidate, animateIn = isNewKey)

        if (isNewKey) {
            mainHandler.removeCallbacksAndMessages(toastAutoMinimizeToken)
            if (!candidate.isBluetooth && !wantMinimized) {
                mainHandler.postDelayed(
                    {
                        if (activeToastModel?.key == candidate.key &&
                            activeToastModel?.isBluetooth == false &&
                            toastView?.isMinimized == false
                        ) {
                            minimizedToastKeys.add(candidate.key)
                            toastView?.setMinimizedState(true)
                        }
                    },
                    toastAutoMinimizeToken,
                    NON_BT_AUTO_MINIMIZE_MS,
                )
            }
        }
    }

    private fun ensureToastWindowAttached() {
        if (toastWindowAttached && toastView != null) return
        val wm = windowManager ?: return
        val d = appContext.resources.displayMetrics.density
        val sbHeight = SystemBarUtils.getStatusBarHeight(appContext)
        val view = BB10PersistentToastView(appContext, toastCallbacks).apply {
            visibility = View.GONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL,
            TOAST_FLAGS_HIDDEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = "BB10PersistentToast"
            gravity = Gravity.TOP or Gravity.END
            y = sbHeight + (5f * d).roundToInt()
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            privateFlags = privateFlags or
                WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS
        }
        try {
            wm.addView(view, lp)
            toastView = view
            toastWindowParams = lp
            toastWindowAttached = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach BB10PersistentToast window", e)
        }
    }

    private fun syncToastWindowLayout(visible: Boolean = activeToastModel != null || isFlashingToastCompletion) {
        val wm = windowManager ?: return
        val view = toastView ?: return
        val lp = toastWindowParams ?: return
        if (!toastWindowAttached) return

        val d = appContext.resources.displayMetrics.density
        val sbHeight = SystemBarUtils.getStatusBarHeight(appContext)
        val desiredY = sbHeight + (5f * d).roundToInt()
        val desiredW = if (view.isMinimized) {
            WindowManager.LayoutParams.WRAP_CONTENT
        } else {
            WindowManager.LayoutParams.MATCH_PARENT
        }
        val desiredFlags = if (visible) TOAST_FLAGS_VISIBLE_NON_FOCUSABLE else TOAST_FLAGS_HIDDEN

        if (lp.y != desiredY || lp.width != desiredW || lp.flags != desiredFlags) {
            lp.y = desiredY
            lp.width = desiredW
            lp.flags = desiredFlags
            runCatching { wm.updateViewLayout(view, lp) }
        }
    }

    private fun hideToastImmediate() {
        mainHandler.removeCallbacksAndMessages(toastAutoMinimizeToken)
        activeToastModel = null
        val view = toastView ?: return
        view.resetState()
        view.visibility = View.GONE
        syncToastWindowLayout(visible = false)
    }

    private fun teardownToastWindowImmediate() {
        isFlashingToastCompletion = false
        hideToastImmediate()
        val view = toastView
        if (toastWindowAttached && view != null) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
        toastWindowAttached = false
        toastView = null
        toastWindowParams = null
    }

    // -------------------------------------------------------------------------
    // System Prompt Dialog Window Management
    // -------------------------------------------------------------------------

    private fun reconcileDialogOnMain() {
        val candidate = activeEntries.values
            .filter { it.route == BB10NotificationRouter.Route.CONFIRMATION_DIALOG }
            .sortedByDescending { it.sbn.postTime }
            .mapNotNull { extractDialogModel(it.sbn) }
            .firstOrNull { model ->
                dismissedDialogHashes[model.key] != dialogContentSignature(model)
            }

        if (candidate == null) {
            if (activeDialogModel != null) {
                dismissDialogAnimated()
            }
            return
        }

        val wasSameKey = activeDialogModel?.key == candidate.key
        activeDialogModel = candidate
        ensureDialogWindowAttached()
        val view = dialogView ?: return
        if ( !wasSameKey ) {
            BB10SystemUiBridge.updatePeekStatusBar(
                showBatteryPercent = false,
                showBlackDateHeader = false,
                lingerOnCancel = false,
                immediateClear = true,
            )
        }
        view.visibility = View.VISIBLE
        setDialogWindowInteractive(true)
        view.bindModel(candidate, animateIn = !wasSameKey)
    }

    private fun ensureDialogWindowAttached() {
        if (dialogWindowAttached && dialogView != null) return
        val wm = windowManager ?: return
        val view = BB10SystemPromptDialogView(appContext, dialogCallbacks).apply {
            visibility = View.GONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL,
            DIALOG_FLAGS_HIDDEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = "BB10SystemPromptDialog"
            gravity = Gravity.FILL
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            privateFlags = privateFlags or
                WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS
        }
        try {
            wm.addView(view, lp)
            dialogView = view
            dialogWindowParams = lp
            dialogWindowAttached = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach BB10SystemPromptDialog window", e)
        }
    }

    private fun setDialogWindowInteractive(interactive: Boolean) {
        val wm = windowManager ?: return
        val view = dialogView ?: return
        val lp = dialogWindowParams ?: return
        if (!dialogWindowAttached) return
        val desired = if (interactive) DIALOG_FLAGS_INTERACTIVE else DIALOG_FLAGS_HIDDEN
        if (lp.flags != desired) {
            lp.flags = desired
            runCatching { wm.updateViewLayout(view, lp) }
        }
    }

    private fun dismissDialogAnimated() {
        val view = dialogView
        activeDialogModel = null
        if (view != null && view.visibility == View.VISIBLE) {
            view.animateOut { hideDialogImmediate() }
        } else {
            hideDialogImmediate()
        }
    }

    private fun hideDialogImmediate() {
        activeDialogModel = null
        dialogView?.visibility = View.GONE
        setDialogWindowInteractive(false)
    }

    private fun teardownDialogWindowImmediate() {
        hideDialogImmediate()
        val view = dialogView
        if (dialogWindowAttached && view != null) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
        dialogWindowAttached = false
        dialogView = null
        dialogWindowParams = null
    }

    private fun teardownAllWindowsImmediate() {
        teardownPreviewWindowImmediate()
        teardownToastWindowImmediate()
        teardownDialogWindowImmediate()
    }

    private fun clearAllStateOnMain() {
        activeEntries.clear()
        lastContentSignatures.clear()
        seenSummaryKeys.clear()
        recentGroupSummaryAlerts.clear()
        pendingGroupChildren.clear()
        minimizedToastKeys.clear()
        dismissedDialogHashes.clear()
    }

    // -------------------------------------------------------------------------
    // Model Extraction & Helpers
    // -------------------------------------------------------------------------

    private fun extractPreviewModel(sbn: StatusBarNotification): BB10PreviewModel? {
        val notif: Notification = sbn.notification ?: return null
        val flags = notif.flags
        val extras: Bundle = notif.extras ?: Bundle.EMPTY

        val pkg = sbn.packageName ?: return null
        val userHandle = sbn.user ?: UserHandle.CURRENT
        val appLabel = resolveAppLabel(pkg, userHandle)

        val extracted = extractSingleLineContent(extras)
        val title = extracted.title.ifEmpty { appLabel }
        val body = extracted.body.ifEmpty {
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        }
        if (extracted.title.isEmpty() && body.isEmpty()) return null

        var replySpec: BB10PreviewModel.ReplySpec? = null
        val actionSpecs = ArrayList<BB10PreviewModel.ActionSpec>(2)
        notif.actions?.forEach { act ->
            val pi = act.actionIntent ?: return@forEach
            val label = act.title?.toString()?.trim().orEmpty()
            val freeInputs = act.remoteInputs?.filter { it.allowFreeFormInput }
            if (!freeInputs.isNullOrEmpty() && replySpec == null) {
                replySpec = BB10PreviewModel.ReplySpec(
                    label = label,
                    remoteInputs = freeInputs.toTypedArray(),
                    actionIntent = pi,
                )
            } else if (label.isNotEmpty() && actionSpecs.size < 2) {
                actionSpecs.add(
                    BB10PreviewModel.ActionSpec(
                        label = label,
                        actionIntent = pi,
                        role = BB10InstantPreviewView.classifyActionRole(label, act.semanticAction),
                    ),
                )
            }
        }

        val isCall = isIncomingCallNotification(notif, actionSpecs)
        val isAlarmOrError = notif.category == Notification.CATEGORY_ALARM ||
            notif.category == Notification.CATEGORY_ERROR

        val accentColor = when {
            isCall -> BB10InstantPreviewView.COLOR_CALL_GREEN
            isAlarmOrError -> BB10InstantPreviewView.COLOR_URGENT_RED
            else -> BB10InstantPreviewView.COLOR_ACCENT_BLUE
        }

        val (iconDrawable, isAvatar) = loadPreviewIconDrawable(
            sbn = sbn,
            notif = notif,
            personIcon = extracted.personIcon,
            userHandle = userHandle,
        )

        val otpCode = if (!isCall && !isAlarmOrError) {
            BB10NotificationRouter.extractOtpCode(title, body)
        } else {
            null
        }

        val autoDismissMs = when {
            isCall -> 0L // Sticky while ringing
            isAlarmOrError || otpCode != null -> CONFIRM_PREVIEW_TIMEOUT_MS
            else -> DEFAULT_PREVIEW_TIMEOUT_MS
        }

        return BB10PreviewModel(
            key = sbn.key,
            packageName = pkg,
            iconDrawable = iconDrawable,
            isAvatarIcon = isAvatar,
            title = title,
            body = flattenSingleLine(body),
            accentColor = accentColor,
            isIncomingCall = isCall,
            contentIntent = notif.contentIntent ?: notif.fullScreenIntent,
            autoCancelOnTap = (flags and Notification.FLAG_AUTO_CANCEL) != 0,
            replyAction = replySpec,
            inlineActions = actionSpecs,
            otpCode = otpCode,
            autoDismissMs = autoDismissMs,
        )
    }

    private fun extractToastModel(sbn: StatusBarNotification): BB10PersistentToastModel? {
        val notif: Notification = sbn.notification ?: return null
        val extras: Bundle = notif.extras ?: Bundle.EMPTY
        val pkg = sbn.packageName ?: return null
        val user = sbn.user ?: UserHandle.CURRENT

        val isBt = BB10NotificationRouter.isBluetoothPackage(pkg)
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return null

        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0).coerceAtLeast(0)
        val cur = extras.getInt(Notification.EXTRA_PROGRESS, 0).coerceAtLeast(0)
        val indet = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)

        var cancelLabel: String? = null
        var cancelIntent: PendingIntent? = null
        notif.actions?.forEach { act ->
            val pi = act.actionIntent ?: return@forEach
            val label = act.title?.toString()?.trim().orEmpty()
            val lower = label.lowercase(Locale.ROOT)
            if (cancelIntent == null && BB10NotificationRouter.CANCEL_TOKENS.any { lower.contains(it) }) {
                cancelLabel = label
                cancelIntent = pi
            }
        }

        val icon = loadTintedCyanIcon(sbn, notif, user)

        return BB10PersistentToastModel(
            key = sbn.key,
            packageName = pkg,
            isBluetooth = isBt,
            iconDrawable = icon,
            title = rawTitle,
            statusText = subText,
            progress = cur,
            progressMax = max,
            indeterminate = indet,
            contentIntent = notif.contentIntent,
            cancelLabel = cancelLabel,
            cancelIntent = cancelIntent,
        )
    }

    private fun extractDialogModel(sbn: StatusBarNotification): BB10PromptDialogModel? {
        val notif: Notification = sbn.notification ?: return null
        val extras: Bundle = notif.extras ?: Bundle.EMPTY
        val pkg = sbn.packageName ?: return null
        val user = sbn.user ?: UserHandle.CURRENT

        val title = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: resolveAppLabel(pkg, user)

        val body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        var posLabel = ""
        var posIntent: PendingIntent? = null
        var negLabel = ""
        var negIntent: PendingIntent? = null

        notif.actions?.forEach { act ->
            val pi = act.actionIntent ?: return@forEach
            val label = act.title?.toString()?.trim().orEmpty()
            if (label.isEmpty()) return@forEach
            val lower = label.lowercase(Locale.ROOT)
            val isNeg = BB10NotificationRouter.NEGATIVE_TOKENS.any { lower.contains(it) }
            val isPos = BB10NotificationRouter.POSITIVE_TOKENS.any { lower.contains(it) }
            when {
                isNeg && negIntent == null -> {
                    negLabel = label
                    negIntent = pi
                }
                isPos && posIntent == null -> {
                    posLabel = label
                    posIntent = pi
                }
                negIntent == null -> {
                    negLabel = label
                    negIntent = pi
                }
                posIntent == null -> {
                    posLabel = label
                    posIntent = pi
                }
            }
        }

        if (posIntent == null || negIntent == null) return null

        val iconDrawable = loadTintedCyanIcon(sbn, notif, user)

        return BB10PromptDialogModel(
            key = sbn.key,
            packageName = pkg,
            iconDrawable = iconDrawable,
            title = title,
            body = body,
            subText = subText,
            negativeLabel = negLabel,
            negativeIntent = negIntent,
            positiveLabel = posLabel,
            positiveIntent = posIntent,
            contentIntent = notif.contentIntent,
        )
    }

    @Suppress("DEPRECATION")
    private fun extractSingleLineContent(extras: Bundle): SingleLineExtracted {
        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?.toString()?.trim().orEmpty()
        val rawMsgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (!rawMsgs.isNullOrEmpty()) {
            val messages = Notification.MessagingStyle.Message.getMessagesFromBundleArray(rawMsgs)
            if (!messages.isNullOrEmpty()) {
                val latest = messages.last()
                val selfPerson = extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
                val selfDisplayName = extras.getCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME)
                    ?.toString()?.trim().orEmpty()

                val person: Person? = latest.senderPerson
                val sender = person?.name?.toString()?.trim()
                    ?: latest.sender?.toString()?.trim().orEmpty()
                val msgText = latest.text?.toString()?.trim().orEmpty()

                val isSelfSent = (person == null && latest.sender == null) ||
                    (selfPerson != null && person != null && samePerson(selfPerson, person)) ||
                    (selfDisplayName.isNotEmpty() && sender.equals(selfDisplayName, ignoreCase = true))

                val title = convTitle.ifEmpty { sender }.ifEmpty {
                    extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                }
                val body = if (convTitle.isNotEmpty() && sender.isNotEmpty() && sender != convTitle) {
                    "$sender: $msgText"
                } else {
                    msgText
                }
                return SingleLineExtracted(title, body, person?.icon, isSelfSent)
            }
        }

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.lastOrNull()?.toString()?.trim().orEmpty()
        return SingleLineExtracted(title, text, null, isSelfSent = false)
    }

    private fun samePerson(a: Person, b: Person): Boolean {
        if (!a.key.isNullOrEmpty() && a.key == b.key) return true
        if (!a.uri.isNullOrEmpty() && a.uri == b.uri) return true
        val nameA = a.name?.toString()?.trim().orEmpty()
        val nameB = b.name?.toString()?.trim().orEmpty()
        return nameA.isNotEmpty() && nameA.equals(nameB, ignoreCase = true)
    }

    private fun isSelfSentOrEcho(sbn: StatusBarNotification): Boolean {
        val extras = sbn.notification?.extras ?: return false
        val extracted = extractSingleLineContent(extras)
        if (extracted.isSelfSent) return true
        return hubRepository?.hasRecentSelfReplyEcho(sbn.key, extracted.body) == true
    }

    private fun computeContentSignature(sbn: StatusBarNotification): Int {
        val notif = sbn.notification ?: return 0
        val extras = notif.extras ?: Bundle.EMPTY
        val extracted = extractSingleLineContent(extras)
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val body = flattenSingleLine(extracted.body.ifEmpty { sub })
        return "${extracted.title}|$body".hashCode()
    }

    private fun dialogContentSignature(m: BB10PromptDialogModel): Int {
        return "${m.title}|${m.body}|${m.subText}".hashCode()
    }

    private fun isIncomingCallNotification(
        notif: Notification,
        parsedActions: List<BB10PreviewModel.ActionSpec>? = null,
    ): Boolean {
        if (notif.category == Notification.CATEGORY_CALL) {
            val isOngoingConnected =
                (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0 && notif.fullScreenIntent == null
            return !isOngoingConnected
        }
        if (notif.fullScreenIntent != null) {
            val actions = parsedActions ?: notif.actions?.mapNotNull { act ->
                val pi = act.actionIntent ?: return@mapNotNull null
                val label = act.title?.toString()?.trim().orEmpty()
                if (label.isEmpty()) return@mapNotNull null
                BB10PreviewModel.ActionSpec(
                    label = label,
                    actionIntent = pi,
                    role = BB10InstantPreviewView.classifyActionRole(label, act.semanticAction),
                )
            }.orEmpty()
            return actions.any {
                it.role == BB10PreviewModel.ActionSpec.Role.POSITIVE ||
                    it.role == BB10PreviewModel.ActionSpec.Role.NEGATIVE
            }
        }
        return false
    }

    private fun parseRanking(
        key: String,
        rankingMap: NotificationListenerService.RankingMap?,
    ): RankingSnapshot {
        if (rankingMap != null) {
            val r = NotificationListenerService.Ranking()
            if (rankingMap.getRanking(key, r)) {
                return RankingSnapshot(
                    hasRanking = true,
                    importance = r.importance,
                    isConversation = r.isConversation,
                    matchesInterruptionFilter = r.matchesInterruptionFilter(),
                    suppressedVisualEffects = r.suppressedVisualEffects,
                )
            }
        }
        return RankingSnapshot(
            hasRanking = false,
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            isConversation = false,
            matchesInterruptionFilter = true,
            suppressedVisualEffects = 0,
        )
    }

    private fun isAllowedByDnd(
        interruptionFilter: Int,
        ranking: RankingSnapshot,
        isCall: Boolean,
        isAlarm: Boolean,
    ): Boolean {
        if (interruptionFilter == NotificationListenerService.INTERRUPTION_FILTER_ALL ||
            interruptionFilter == NotificationListenerService.INTERRUPTION_FILTER_UNKNOWN
        ) {
            return true
        }
        if (interruptionFilter == NotificationListenerService.INTERRUPTION_FILTER_NONE) {
            return false
        }
        if (interruptionFilter == NotificationListenerService.INTERRUPTION_FILTER_ALARMS) {
            return isAlarm
        }
        // INTERRUPTION_FILTER_PRIORITY
        if (isCall || isAlarm) {
            return !ranking.hasRanking || ranking.matchesInterruptionFilter
        }
        if (ranking.hasRanking && ranking.matchesInterruptionFilter) {
            val peekSuppressed =
                (ranking.suppressedVisualEffects and NotificationManager.Policy.SUPPRESSED_EFFECT_PEEK) != 0
            return !peekSuppressed
        }
        return false
    }

    private fun normalizeInterruptionFilter(filter: Int): Int {
        return if (filter == NotificationListenerService.INTERRUPTION_FILTER_UNKNOWN || filter <= 0) {
            resolveInterruptionFilterFallback()
        } else {
            filter
        }
    }

    private fun resolveInterruptionFilterFallback(): Int {
        val nmFilter = runCatching { notificationManager?.currentInterruptionFilter }
            .getOrNull() ?: NotificationManager.INTERRUPTION_FILTER_ALL
        return when (nmFilter) {
            NotificationManager.INTERRUPTION_FILTER_PRIORITY ->
                NotificationListenerService.INTERRUPTION_FILTER_PRIORITY
            NotificationManager.INTERRUPTION_FILTER_NONE ->
                NotificationListenerService.INTERRUPTION_FILTER_NONE
            NotificationManager.INTERRUPTION_FILTER_ALARMS ->
                NotificationListenerService.INTERRUPTION_FILTER_ALARMS
            else -> NotificationListenerService.INTERRUPTION_FILTER_ALL
        }
    }

    private fun loadPreviewIconDrawable(
        sbn: StatusBarNotification,
        notif: Notification,
        personIcon: Icon?,
        userHandle: UserHandle,
    ): Pair<Drawable?, Boolean> {
        val avatarIcon = personIcon ?: notif.getLargeIcon()
        if (avatarIcon != null) {
            try {
                val d = avatarIcon.loadDrawableAsUser(appContext, userHandle.identifier)
                if (d != null) return d to true
            } catch (_: Exception) {
            }
        }

        try {
            val small = notif.smallIcon?.loadDrawableAsUser(appContext, userHandle.identifier)?.mutate()
            if (small != null) {
                small.colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
                return small to false
            }
        } catch (_: Exception) {
        }

        return try {
            val appInfo = appContext.packageManager.getApplicationInfoAsUser(
                sbn.packageName,
                0,
                userHandle.identifier,
            )
            appContext.packageManager.getApplicationIcon(appInfo) to true
        } catch (_: PackageManager.NameNotFoundException) {
            null to false
        } catch (_: Exception) {
            null to false
        }
    }

    private fun loadTintedCyanIcon(
        sbn: StatusBarNotification,
        notif: Notification,
        user: UserHandle,
    ): Drawable? {
        try {
            val small = notif.smallIcon?.loadDrawableAsUser(appContext, user.identifier)?.mutate()
            if (small != null) {
                small.colorFilter = PorterDuffColorFilter(0xFF29B6F6.toInt(), PorterDuff.Mode.SRC_IN)
                return small
            }
        } catch (_: Exception) {
        }
        return try {
            val info = appContext.packageManager.getApplicationInfoAsUser(
                sbn.packageName,
                0,
                user.identifier,
            )
            appContext.packageManager.getApplicationIcon(info)
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveAppLabel(pkg: String, user: UserHandle): String {
        return try {
            val info = appContext.packageManager.getApplicationInfoAsUser(pkg, 0, user.identifier)
            appContext.packageManager.getApplicationLabel(info).toString().trim().ifEmpty { pkg }
        } catch (_: Exception) {
            pkg
        }
    }

    private fun flattenSingleLine(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw.replace('\n', ' ').replace(WHITESPACE_REGEX, " ").trim()
    }

    private fun sendPendingIntentAllowed(pi: PendingIntent?, key: String) {
        if (pi == null) return
        try {
            val opts = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                )
                .toBundle()
            pi.send(appContext, 0, null, null, null, null, opts)
        } catch (e: Exception) {
            Log.w(TAG, "Failed sending PendingIntent for $key", e)
        }
    }

    private fun notifySystemClickOrCancel(key: String) {
        var notified = false
        try {
            val binder = ServiceManager.getService(Context.STATUS_BAR_SERVICE)
            val sbs = if (binder != null) IStatusBarService.Stub.asInterface(binder) else null
            if (sbs != null) {
                val nv = NotificationVisibility.obtain(
                    key,
                    0,
                    activeEntries.size.coerceAtLeast(1),
                    true,
                )
                try {
                    sbs.onNotificationClick(key, nv)
                    notified = true
                } finally {
                    nv.recycle()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "IStatusBarService.onNotificationClick fallback to NLS cancel for $key", e)
        }
        if (!notified) {
            HubNotificationListenerService.getInstance()?.cancelKeySafely(key)
        }
    }

    private fun startObservingSysUiState() {
        if (sysUiStateJob?.isActive == true) return
        sysUiStateJob = scope.launch {
            BB10SystemUiBridge.sysUiStateFlags.collect {
                onOverlayGateChangedOnMain()
            }
        }
    }

    private fun stopObservingSysUiState() {
        sysUiStateJob?.cancel()
        sysUiStateJob = null
    }

    private fun registerSystemReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_CONFIGURATION_CHANGED)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        }
        try {
            appContext.registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering system receiver", e)
        }
    }

    private fun unregisterSystemReceiverIfNeeded() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(systemReceiver) }
        receiverRegistered = false
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "BB10RuntimeNotifMgr"

        /** Authentic BB10 10.3 ~3.5s crisp Instant Preview dwell duration. */
        private const val DEFAULT_PREVIEW_TIMEOUT_MS = 3_500L

        /** Extended dwell for OTP codes and alarms/urgent errors. */
        private const val CONFIRM_PREVIEW_TIMEOUT_MS = 8_000L

        /** 9s auto-minimize into top-right download capsule for non-Bluetooth transfers. */
        private const val NON_BT_AUTO_MINIMIZE_MS = 9_000L

        /** Coalescing window for transferring `GROUP_ALERT_SUMMARY` alerts to the newest child. */
        private const val GROUP_BURST_WINDOW_MS = 350L

        private val WHITESPACE_REGEX = Regex("\\s+")

        private const val PREVIEW_BASE_FLAGS =
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        private const val PREVIEW_FLAGS_HIDDEN =
            PREVIEW_BASE_FLAGS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        private const val PREVIEW_FLAGS_VISIBLE_NON_FOCUSABLE =
            PREVIEW_BASE_FLAGS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE

        private const val PREVIEW_FLAGS_VISIBLE_FOCUSABLE = PREVIEW_BASE_FLAGS

        private const val TOAST_BASE_FLAGS =
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        private const val TOAST_FLAGS_HIDDEN =
            TOAST_BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        private const val TOAST_FLAGS_VISIBLE_NON_FOCUSABLE = TOAST_BASE_FLAGS

        private const val DIALOG_BASE_FLAGS =
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        private const val DIALOG_FLAGS_HIDDEN =
            DIALOG_BASE_FLAGS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        private const val DIALOG_FLAGS_INTERACTIVE = DIALOG_BASE_FLAGS

        @Volatile
        private var instance: BB10RuntimeNotificationManager? = null

        fun getInstance(context: Context): BB10RuntimeNotificationManager {
            return instance ?: synchronized(this) {
                instance ?: BB10RuntimeNotificationManager(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
