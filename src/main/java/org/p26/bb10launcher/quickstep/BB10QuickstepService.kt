/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.quickstep

import android.app.ActivityOptions
import android.app.Service
import android.app.contextualsearch.ContextualSearchConfig
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Region
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.IRemoteCallback
import android.os.Looper
import android.os.RemoteException
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import androidx.core.content.ContextCompat
import com.android.systemui.shared.recents.ILauncherProxy
import com.android.systemui.shared.recents.ISystemUiProxy
import com.android.systemui.shared.system.QuickStepContract
import com.android.wm.shell.common.pip.IPip
import com.android.wm.shell.recents.IRecentTasks
import org.p26.bb10launcher.model.LauncherPrefs
import java.io.FileDescriptor
import java.io.PrintWriter

/**
 * Standalone `QUICKSTEP_SERVICE` bound dynamically by SystemUI's `LauncherProxyService` when
 * `bb10_ui_enabled == 1`.
 *
 * Replaces `Launcher3`'s `TouchInteractionService` + `RecentsActivity` in BB10 Mode while tearing
 * down cleanly in 0ms on `onUnbind` or `bb10_ui_enabled == 0` so native `Launcher3` takes over
 * without reboot.
 */
class BB10QuickstepService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var transitionController: BB10RecentsTransitionController? = null
    private var gestureInputMonitor: BB10GestureInputMonitor? = null

    private var isServiceBound: Boolean = false
    private var isProxyInitialized: Boolean = false
    private var activeConnectionGeneration: Long = 0L
    private var modeObserverRegistered: Boolean = false
    private var unlockReceiverRegistered: Boolean = false

    private val modeContentObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            val enabled = isBB10ModeEnabledSafe()
            syncInputMonitorLifecycle("Settings.Secure.bb10_ui_enabled=$enabled")
        }
    }

    private val userUnlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_UNLOCKED) {
                syncInputMonitorLifecycle("ACTION_USER_UNLOCKED")
            }
        }
    }

    private val launcherProxyBinder = object : ILauncherProxy.Stub() {

        override fun onInitialize(params: Bundle?) {
            if (params == null) {
                mainHandler.post {
                    teardownBinding("onInitialize(null)")
                }
                return
            }
            val sysUi = params.getBinder(ISystemUiProxy.DESCRIPTOR)
                ?.let { ISystemUiProxy.Stub.asInterface(it) }
            val recentTasksBinder = params.getBinder(IRecentTasks.DESCRIPTOR)
                ?: params.getBinder(FALLBACK_EXTRA_SHELL_RECENT_TASKS)
            val recentTasks = recentTasksBinder?.let { IRecentTasks.Stub.asInterface(it) }
            val pip = params.getBinder(IPip.DESCRIPTOR)
                ?.let { IPip.Stub.asInterface(it) }

            mainHandler.post {
                val enabled = isBB10ModeEnabledSafe()
                activeConnectionGeneration++
                isServiceBound = true
                isProxyInitialized = sysUi != null && recentTasks != null
                BB10SystemUiBridge.attachProxies(
                    sysUi = sysUi,
                    recentTasks = recentTasks,
                    pip = pip,
                    isModeCurrentlyEnabled = enabled,
                )
                Log.i(
                    TAG,
                    "onInitialize: sysUi=${sysUi != null} recentTasks=${recentTasks != null} " +
                        "pip=${pip != null} bb10Enabled=$enabled gen=$activeConnectionGeneration",
                )
                syncInputMonitorLifecycle("onInitialize")
            }
        }

        override fun onSystemUiStateChanged(stateFlags: Long, displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            BB10SystemUiBridge.onSystemUiStateChanged(stateFlags)
            mainHandler.post {
                transitionController?.onSystemUiFlagsChanged(stateFlags)
            }
        }

        override fun onOverviewToggle() {
            mainHandler.post {
                handleOverviewCommand("onOverviewToggle")
            }
        }

        override fun onOverviewShown(triggeredFromAltTab: Boolean) {
            mainHandler.post {
                handleOverviewCommand("onOverviewShown(altTab=$triggeredFromAltTab)")
            }
        }

        override fun onOverviewHidden(triggeredFromAltTab: Boolean, triggeredFromHomeKey: Boolean) {
            // Active Frames is Home itself; nothing to dismiss separately.
        }

        override fun onUnbind(reply: IRemoteCallback?) {
            val unbindGen = activeConnectionGeneration
            val completeUnbind = Runnable {
                try {
                    if (activeConnectionGeneration == unbindGen) {
                        isServiceBound = false
                        teardownBinding("ILauncherProxy.onUnbind")
                    }
                } finally {
                    try {
                        reply?.sendResult(null)
                    } catch (e: RemoteException) {
                        Log.w(TAG, "Failed sending onUnbind reply to LauncherProxyService", e)
                    }
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                completeUnbind.run()
            } else {
                mainHandler.post(completeUnbind)
            }
        }

        override fun onActiveNavBarRegionChanges(activeRegion: Region?) = Unit
        override fun onAssistantAvailable(available: Boolean, longPressHomeEnabled: Boolean) = Unit
        override fun onAssistantVisibilityChanged(visibility: Float) = Unit
        override fun onAssistantOverrideInvoked(invocationType: Int) = Unit
        override fun onRotationProposal(rotation: Int, isValid: Boolean) = Unit
        override fun disable(displayId: Int, state1: Int, state2: Int, animate: Boolean) = Unit
        override fun onSystemBarAttributesChanged(displayId: Int, behavior: Int) = Unit
        override fun onTransitionModeUpdated(barMode: Int, checkBarModes: Boolean) = Unit
        override fun onNavButtonsDarkIntensityChanged(darkIntensity: Float) = Unit
        override fun onNavigationBarLumaSamplingEnabled(displayId: Int, enable: Boolean) = Unit
        override fun enterStageSplitFromRunningApp(displayId: Int, leftOrTop: Boolean) = Unit
        override fun onTaskbarToggled() = Unit
        override fun updateWallpaperVisibility(displayId: Int, visible: Boolean) = Unit
        override fun checkNavBarModes(displayId: Int) = Unit
        override fun finishBarAnimations(displayId: Int) = Unit
        override fun touchAutoDim(displayid: Int, reset: Boolean) = Unit
        override fun transitionTo(displayId: Int, barMode: Int, animate: Boolean) = Unit
        override fun appTransitionPending(pending: Boolean) = Unit
        override fun onDisplayAddSystemDecorations(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayRemoveSystemDecorations(displayId: Int) = Unit
        override fun onActionCornerActivated(action: Int, displayId: Int) = Unit
        override fun invokeContextualSearch(entryPoint: Int, config: ContextualSearchConfig?) = Unit
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        transitionController = BB10RecentsTransitionController(this)
        registerObserversSafely()
        Log.i(TAG, "BB10QuickstepService created")
    }

    override fun onBind(intent: Intent?): IBinder {
        isServiceBound = true
        mainHandler.post {
            isServiceBound = true
            syncInputMonitorLifecycle("Service.onBind")
        }
        return launcherProxyBinder
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        isServiceBound = true
        mainHandler.post {
            isServiceBound = true
            syncInputMonitorLifecycle("Service.onRebind")
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // Guard against delayed AMS Service.onUnbind arriving after a newer direct-binder
        // ILauncherProxy.onInitialize has already attached a live SystemUI proxy.
        if (!BB10SystemUiBridge.isQuickstepConnected()) {
            isServiceBound = false
            teardownBinding("Service.onUnbind")
        }
        return true
    }

    override fun onDestroy() {
        isServiceBound = false
        unregisterObserversSafely()
        teardownBinding("Service.onDestroy")
        transitionController?.destroy()
        transitionController = null
        if (activeInstance === this) {
            activeInstance = null
        }
        Log.i(TAG, "BB10QuickstepService destroyed")
        super.onDestroy()
    }

    private fun handleOverviewCommand(reason: String) {
        if (!isBB10ModeEnabledSafe()) {
            Log.d(TAG, "Ignoring $reason while BB10 UI Mode is disabled")
            return
        }
        val sysUiFlags = BB10SystemUiBridge.sysUiStateFlags.value
        val overviewBlockedMask =
            QuickStepContract.SYSUI_STATE_STATUS_BAR_KEYGUARD_SHOWING or
                QuickStepContract.SYSUI_STATE_BOUNCER_SHOWING or
                QuickStepContract.SYSUI_STATE_OVERVIEW_DISABLED or
                QuickStepContract.SYSUI_STATE_HOME_DISABLED or
                QuickStepContract.SYSUI_STATE_SCREEN_PINNING
        if ((sysUiFlags and overviewBlockedMask) != 0L) {
            return
        }

        val controller = transitionController
        if (controller != null && controller.isTransitionRunning) {
            controller.fastFinishIfSettlingToHome()
            return
        }

        val host = BB10QuickstepHostRegistry.activeHost
        if (host != null && host.isHomeResumed()) {
            host.navigateToActiveFramesFromOverviewCommand()
            return
        }

        try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                setClassName(packageName, LAUNCHER_ACTIVITY_CLASS)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(BB10RecentsTransitionController.EXTRA_BB10_TARGET_PAGE, TARGET_ACTIVE_FRAMES)
                putExtra(BB10RecentsTransitionController.LEGACY_EXTRA_TARGET_PAGE, TARGET_ACTIVE_FRAMES)
            }
            val options = ActivityOptions.makeBasic()
                .setLaunchDisplayId(Display.DEFAULT_DISPLAY)
                .toBundle()
            startActivity(homeIntent, options)
        } catch (e: Exception) {
            Log.e(TAG, "Failed launching LauncherActivity from $reason", e)
        }
    }

    private fun syncInputMonitorLifecycle(reason: String) {
        val shouldMonitor = isServiceBound && isProxyInitialized && isBB10ModeEnabledSafe()
        if (shouldMonitor) {
            val existing = gestureInputMonitor
            if (existing != null && existing.isActive) {
                return
            }
            existing?.dispose()
            gestureInputMonitor = null
            val tc = transitionController ?: BB10RecentsTransitionController(this).also {
                transitionController = it
            }
            val monitor = BB10GestureInputMonitor(
                context = this,
                transitionController = tc,
                isBB10ModeEnabled = ::isBB10ModeEnabledSafe,
            )
            if (monitor.start()) {
                gestureInputMonitor = monitor
            }
        } else {
            disposeInputMonitorAndAbortTransitions(reason)
        }
    }

    private fun teardownBinding(reason: String) {
        isProxyInitialized = false
        disposeInputMonitorAndAbortTransitions(reason)
        BB10SystemUiBridge.detachProxies()
    }

    private fun disposeInputMonitorAndAbortTransitions(reason: String) {
        val monitor = gestureInputMonitor
        gestureInputMonitor = null
        monitor?.dispose()
        transitionController?.forceAbortAndCleanup(reason)
    }

    /**
     * Direct-Boot-safe check for `bb10_ui_enabled`: uses [LauncherPrefs.isBB10UiEnabled] once
     * credential-encrypted storage is unlocked, and reads `Settings.Secure` directly during early
     * Direct Boot so `directBootAware="true"` binding before first unlock never crashes.
     */
    private fun isBB10ModeEnabledSafe(): Boolean {
        val unlocked = try {
            getSystemService(UserManager::class.java)?.isUserUnlocked != false
        } catch (_: Exception) {
            false
        }
        if (unlocked) {
            return try {
                LauncherPrefs(this).isBB10UiEnabled()
            } catch (e: Exception) {
                Log.w(TAG, "LauncherPrefs check failed; falling back to Settings.Secure", e)
                readBb10EnabledFromSecureSettings()
            }
        }
        return readBb10EnabledFromSecureSettings()
    }

    private fun readBb10EnabledFromSecureSettings(): Boolean {
        val raw = try {
            Settings.Secure.getInt(
                contentResolver,
                LauncherPrefs.SECURE_KEY_BB10_UI_ENABLED,
                -1,
            )
        } catch (_: Exception) {
            -1
        }
        return when (raw) {
            1 -> true
            0 -> false
            else -> isDefaultHomeOurPackage()
        }
    }

    private fun isDefaultHomeOurPackage(): Boolean {
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
            }
            val resolved = packageManager.resolveActivity(
                homeIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
            resolved?.activityInfo?.packageName == packageName
        } catch (_: Exception) {
            false
        }
    }

    private fun registerObserversSafely() {
        if (!modeObserverRegistered) {
            try {
                contentResolver.registerContentObserver(
                    Settings.Secure.getUriFor(LauncherPrefs.SECURE_KEY_BB10_UI_ENABLED),
                    false,
                    modeContentObserver,
                )
                modeObserverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering bb10_ui_enabled observer", e)
            }
        }
        if (!unlockReceiverRegistered) {
            try {
                ContextCompat.registerReceiver(
                    this,
                    userUnlockReceiver,
                    IntentFilter(Intent.ACTION_USER_UNLOCKED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                unlockReceiverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering ACTION_USER_UNLOCKED receiver", e)
            }
        }
    }

    private fun unregisterObserversSafely() {
        if (modeObserverRegistered) {
            modeObserverRegistered = false
            try {
                contentResolver.unregisterContentObserver(modeContentObserver)
            } catch (_: Exception) {
            }
        }
        if (unlockReceiverRegistered) {
            unlockReceiverRegistered = false
            try {
                unregisterReceiver(userUnlockReceiver)
            } catch (_: Exception) {
            }
        }
    }

    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        val pw = writer ?: return
        val flags = BB10SystemUiBridge.sysUiStateFlags.value
        pw.println("BB10QuickstepService:")
        pw.println("  isServiceBound=$isServiceBound")
        pw.println("  isProxyInitialized=$isProxyInitialized")
        pw.println("  isQuickstepConnected=${BB10SystemUiBridge.isQuickstepConnected()}")
        pw.println("  isBB10ModeEnabled=${isBB10ModeEnabledSafe()}")
        pw.println("  inputMonitorActive=${gestureInputMonitor?.isActive == true}")
        pw.println("  isTransitionRunning=${transitionController?.isTransitionRunning == true}")
        pw.println("  hasActiveHost=${BB10QuickstepHostRegistry.activeHost != null}")
        pw.println("  sysUiFlags=0x${java.lang.Long.toHexString(flags)} (${QuickStepContract.getSystemUiStateString(flags)})")
    }

    companion object {
        private const val TAG = "BB10QuickstepService"
        private const val LAUNCHER_ACTIVITY_CLASS = "org.p26.bb10launcher.LauncherActivity"
        private const val TARGET_ACTIVE_FRAMES = "active_frames"
        private const val FALLBACK_EXTRA_SHELL_RECENT_TASKS = "extra_shell_recent_tasks"

        @Volatile
        private var activeInstance: BB10QuickstepService? = null

        internal fun isInAppPeekStageRunning(): Boolean {
            return activeInstance?.transitionController?.isInLivePeekStage == true
        }

        internal fun fastFinishOrCleanupOnHomeTouchDown() {
            val tc = activeInstance?.transitionController ?: return
            if (tc.isTransitionRunning) {
                tc.onNewTouchDownWhileRunning()
            }
        }

        internal fun onModeEnabledChanged(@Suppress("UNUSED_PARAMETER") context: Context, enabled: Boolean) {
            val svc = activeInstance ?: return
            if (!enabled) {
                svc.disposeInputMonitorAndAbortTransitions("onModeEnabledChanged(false)")
            } else {
                svc.syncInputMonitorLifecycle("onModeEnabledChanged(true)")
            }
        }
    }
}
