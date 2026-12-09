/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.quickstep

import android.app.ActivityTaskManager
import android.app.PendingIntent
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.RemoteException
import android.util.Log
import android.view.Display
import com.android.systemui.shared.recents.ISystemUiProxy
import com.android.systemui.shared.system.QuickStepContract
import com.android.wm.shell.common.pip.IPip
import com.android.wm.shell.recents.IRecentTasks
import com.android.wm.shell.recents.IRecentTasksListener
import com.android.wm.shell.shared.GroupedTaskInfo
import com.android.wm.shell.shared.split.SplitScreenConstants
import com.android.wm.shell.splitscreen.ISplitScreen
import com.android.wm.shell.splitscreen.ISplitScreenListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide bridge between `BB10Launcher` (Home Flow, QuickStep gestures, and Runtime
 * Notification overlays) and `SystemUI` / `WM Shell` binder proxies supplied to
 * [BB10QuickstepService].
 */
object BB10SystemUiBridge {

    private const val TAG = "BB10SystemUiBridge"

    private const val OVERLAY_BLOCKING_MASK: Long =
        QuickStepContract.SYSUI_STATE_STATUS_BAR_KEYGUARD_SHOWING or
            QuickStepContract.SYSUI_STATE_STATUS_BAR_KEYGUARD_SHOWING_OCCLUDED or
            QuickStepContract.SYSUI_STATE_BOUNCER_SHOWING or
            QuickStepContract.SYSUI_STATE_NOTIFICATION_PANEL_EXPANDED or
            QuickStepContract.SYSUI_STATE_QUICK_SETTINGS_EXPANDED

    private data class PeekStatusPayload(
        val showBatteryPercent: Boolean,
        val showBlackDateHeader: Boolean,
        val lingerOnCancel: Boolean,
        val immediateClear: Boolean,
    ) {
        val isActive: Boolean
            get() = showBatteryPercent || showBlackDateHeader
    }

    private val _sysUiStateFlags = MutableStateFlow(0L)
    val sysUiStateFlags: StateFlow<Long> = _sysUiStateFlags.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val binderThread = HandlerThread(
        "bb10-sysui-bridge",
        Process.THREAD_PRIORITY_DISPLAY,
    ).apply { start() }
    private val binderHandler = Handler(binderThread.looper)

    private val proxyLock = Any()

    @Volatile
    private var systemUiProxy: ISystemUiProxy? = null

    @Volatile
    private var recentTasksProxy: IRecentTasks? = null

    @Volatile
    private var pipProxy: IPip? = null

    @Volatile
    private var splitScreenProxy: ISplitScreen? = null

    @Volatile
    private var modeEnabled: Boolean = true

    private var linkedBinder: IBinder? = null
    private var registeredRecentTasksProxy: IRecentTasks? = null
    private var registeredSplitScreenProxy: ISplitScreen? = null
    private var lastSentPeekPayload: PeekStatusPayload? = null
    private var pendingPeekPayload: PeekStatusPayload? = null

    private val shellTaskChangeCallbacks = CopyOnWriteArrayList<() -> Unit>()

    private val recentTasksListener = object : IRecentTasksListener.Stub() {
        override fun onRecentTasksChanged() {
            notifyShellTaskStateChanged()
        }

        override fun onRunningTaskAppeared(taskInfo: android.app.ActivityManager.RunningTaskInfo?) {
            notifyShellTaskStateChanged()
        }

        override fun onRunningTaskVanished(taskInfo: android.app.ActivityManager.RunningTaskInfo?) {
            notifyShellTaskStateChanged()
        }

        override fun onRunningTaskChanged(taskInfo: android.app.ActivityManager.RunningTaskInfo?) {
            notifyShellTaskStateChanged()
        }

        override fun onTaskMovedToFront(taskToFront: GroupedTaskInfo?) {
            notifyShellTaskStateChanged()
        }

        override fun onTaskInfoChanged(taskInfo: android.app.ActivityManager.RunningTaskInfo?) {
            notifyShellTaskStateChanged()
        }

        override fun onVisibleTasksChanged(visibleTasks: Array<GroupedTaskInfo>?) {
            notifyShellTaskStateChanged()
        }
    }

    private val splitScreenListener = object : ISplitScreenListener.Stub() {
        override fun onStagePositionChanged(stage: Int, position: Int) {
            notifyShellTaskStateChanged()
        }

        override fun onTaskStageChanged(taskId: Int, stage: Int, visible: Boolean) {
            notifyShellTaskStateChanged()
        }
    }

    private val deathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "ISystemUiProxy binder died; clearing QuickStep proxies")
        detachProxies()
    }

    fun isQuickstepConnected(): Boolean = systemUiProxy != null

    fun isSplitScreenAvailable(): Boolean = splitScreenProxy != null

    fun addShellTaskChangeCallback(callback: () -> Unit) {
        shellTaskChangeCallbacks.addIfAbsent(callback)
    }

    fun removeShellTaskChangeCallback(callback: () -> Unit) {
        shellTaskChangeCallbacks.remove(callback)
    }

    private fun notifyShellTaskStateChanged() {
        for (cb in shellTaskChangeCallbacks) {
            try {
                cb.invoke()
            } catch (e: Exception) {
                Log.w(TAG, "Shell task change callback threw", e)
            }
        }
    }

    fun isKeyguardOrShadeBlockingOverlays(): Boolean {
        return (_sysUiStateFlags.value and OVERLAY_BLOCKING_MASK) != 0L
    }

    fun updatePeekStatusBar(
        showBatteryPercent: Boolean,
        showBlackDateHeader: Boolean,
        lingerOnCancel: Boolean = false,
        immediateClear: Boolean = false,
    ) {
        val payload = PeekStatusPayload(
            showBatteryPercent = showBatteryPercent,
            showBlackDateHeader = showBlackDateHeader,
            lingerOnCancel = lingerOnCancel,
            immediateClear = immediateClear,
        )

        binderHandler.post {
            val proxy: ISystemUiProxy = synchronized(proxyLock) {
                if (!modeEnabled && payload.isActive) {
                    pendingPeekPayload = null
                    return@post
                }
                val currentProxy = systemUiProxy
                if (currentProxy == null) {
                    // Queue active state so if SystemUI finishes binding a few ms later, battery%
                    // still updates seamlessly; drop pure idle clears when disconnected.
                    pendingPeekPayload = if (payload.isActive) payload else null
                    return@post
                }

                val prev = lastSentPeekPayload
                if (payload.isActive) {
                    if (prev == payload) {
                        return@post
                    }
                } else {
                    if (prev == null && !payload.immediateClear) {
                        return@post
                    }
                    if (prev == payload && !payload.immediateClear) {
                        return@post
                    }
                }
                currentProxy
            }

            sendPeekPayloadOnBinderThread(proxy, payload)
        }
    }

    fun onModeEnabledChanged(context: Context, enabled: Boolean) {
        synchronized(proxyLock) {
            modeEnabled = enabled
            if (!enabled) {
                pendingPeekPayload = null
            }
        }
        if (!enabled) {
            // Ensure any active or lingering Peek battery%/date header in SystemUI is cleared
            // before LauncherProxyService unbinds us.
            binderHandler.post {
                val proxy = synchronized(proxyLock) { systemUiProxy }
                if (proxy != null) {
                    sendPeekPayloadOnBinderThread(
                        proxy,
                        PeekStatusPayload(
                            showBatteryPercent = false,
                            showBlackDateHeader = false,
                            lingerOnCancel = false,
                            immediateClear = true,
                        ),
                    )
                }
                synchronized(proxyLock) {
                    lastSentPeekPayload = null
                    pendingPeekPayload = null
                }
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            BB10QuickstepService.onModeEnabledChanged(context.applicationContext, enabled)
        } else {
            val appCtx = context.applicationContext
            mainHandler.post {
                BB10QuickstepService.onModeEnabledChanged(appCtx, enabled)
            }
        }
    }

    internal fun attachProxies(
        sysUi: ISystemUiProxy?,
        recentTasks: IRecentTasks?,
        pip: IPip?,
        splitScreen: ISplitScreen?,
        isModeCurrentlyEnabled: Boolean,
    ) {
        var flushPayload: PeekStatusPayload? = null
        var prevRecentTasks: IRecentTasks? = null
        var prevSplitScreen: ISplitScreen? = null
        synchronized(proxyLock) {
            unlinkDeathLocked()
            prevRecentTasks = registeredRecentTasksProxy
            prevSplitScreen = registeredSplitScreenProxy
            registeredRecentTasksProxy = null
            registeredSplitScreenProxy = null

            systemUiProxy = sysUi
            recentTasksProxy = recentTasks
            pipProxy = pip
            splitScreenProxy = splitScreen
            modeEnabled = isModeCurrentlyEnabled
            lastSentPeekPayload = null

            val binder = sysUi?.asBinder()
            if (binder != null) {
                try {
                    binder.linkToDeath(deathRecipient, 0)
                    linkedBinder = binder
                } catch (e: RemoteException) {
                    Log.w(TAG, "ISystemUiProxy already dead during attachProxies", e)
                    systemUiProxy = null
                    recentTasksProxy = null
                    pipProxy = null
                    splitScreenProxy = null
                    return
                }
            }

            if (recentTasks != null) {
                registeredRecentTasksProxy = recentTasks
            }
            if (splitScreen != null) {
                registeredSplitScreenProxy = splitScreen
            }

            if (sysUi != null && isModeCurrentlyEnabled) {
                flushPayload = pendingPeekPayload
            }
            pendingPeekPayload = null
        }

        val oldRecent = prevRecentTasks
        val oldSplit = prevSplitScreen
        binderHandler.post {
            if (oldRecent != null && oldRecent !== recentTasks && oldRecent.asBinder().isBinderAlive) {
                try {
                    oldRecent.unregisterRecentTasksListener(recentTasksListener)
                } catch (_: Exception) {
                }
            }
            if (oldSplit != null && oldSplit !== splitScreen && oldSplit.asBinder().isBinderAlive) {
                try {
                    oldSplit.unregisterSplitScreenListener(splitScreenListener)
                } catch (_: Exception) {
                }
            }
            if (recentTasks != null) {
                try {
                    recentTasks.registerRecentTasksListener(recentTasksListener)
                } catch (e: RemoteException) {
                    Log.w(TAG, "Failed registering IRecentTasksListener", e)
                }
            }
            if (splitScreen != null) {
                try {
                    splitScreen.registerSplitScreenListener(splitScreenListener)
                } catch (e: RemoteException) {
                    Log.w(TAG, "Failed registering ISplitScreenListener", e)
                }
            }
            if (recentTasks != null || splitScreen != null) {
                notifyShellTaskStateChanged()
            }
        }

        val queued = flushPayload
        if (queued != null && sysUi != null) {
            binderHandler.post {
                sendPeekPayloadOnBinderThread(sysUi, queued)
            }
        }
    }

    internal fun detachProxies() {
        var prevRecentTasks: IRecentTasks? = null
        var prevSplitScreen: ISplitScreen? = null
        synchronized(proxyLock) {
            unlinkDeathLocked()
            prevRecentTasks = registeredRecentTasksProxy
            prevSplitScreen = registeredSplitScreenProxy
            registeredRecentTasksProxy = null
            registeredSplitScreenProxy = null
            systemUiProxy = null
            recentTasksProxy = null
            pipProxy = null
            splitScreenProxy = null
            lastSentPeekPayload = null
            pendingPeekPayload = null
        }
        _sysUiStateFlags.value = 0L

        val oldRecent = prevRecentTasks
        val oldSplit = prevSplitScreen
        if (oldRecent != null || oldSplit != null) {
            binderHandler.post {
                if (oldRecent != null && oldRecent.asBinder().isBinderAlive) {
                    try {
                        oldRecent.unregisterRecentTasksListener(recentTasksListener)
                    } catch (_: Exception) {
                    }
                }
                if (oldSplit != null && oldSplit.asBinder().isBinderAlive) {
                    try {
                        oldSplit.unregisterSplitScreenListener(splitScreenListener)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    internal fun onSystemUiStateChanged(stateFlags: Long) {
        _sysUiStateFlags.value = stateFlags
    }

    internal fun getRecentTasksProxy(): IRecentTasks? = recentTasksProxy

    internal fun getPipProxy(): IPip? = pipProxy

    internal fun getSplitScreenProxy(): ISplitScreen? = splitScreenProxy

    fun startSplitTasks(
        taskId1: Int,
        options1: Bundle? = Bundle(),
        taskId2: Int,
        options2: Bundle? = Bundle(),
        splitPosition: Int = SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT,
        snapPosition: Int = SplitScreenConstants.SNAP_TO_2_50_50,
    ): Boolean {
        val proxy = splitScreenProxy ?: return false
        return try {
            proxy.startTasks(
                taskId1,
                options1 ?: Bundle(),
                taskId2,
                options2 ?: Bundle(),
                splitPosition,
                snapPosition,
                null,
                null,
            )
            true
        } catch (e: RemoteException) {
            Log.w(TAG, "Failed calling ISplitScreen.startTasks($taskId1, $taskId2)", e)
            false
        }
    }

    fun startSingleTaskFullscreen(
        taskId: Int,
        options: Bundle? = Bundle(),
    ): Boolean {
        val proxy = splitScreenProxy ?: return false
        return try {
            proxy.startTasks(
                taskId,
                options ?: Bundle(),
                ActivityTaskManager.INVALID_TASK_ID,
                null,
                SplitScreenConstants.SPLIT_POSITION_UNDEFINED,
                SplitScreenConstants.SNAP_TO_2_50_50,
                null,
                null,
            )
            true
        } catch (e: RemoteException) {
            Log.w(TAG, "Failed calling ISplitScreen.startTasks single-task unpair for $taskId", e)
            false
        }
    }

    fun startIntentAndTask(
        pendingIntent: PendingIntent,
        userId1: Int,
        options1: Bundle? = Bundle(),
        taskId: Int,
        options2: Bundle = Bundle(),
        sidePosition: Int,
        snapPosition: Int = SplitScreenConstants.SNAP_TO_2_50_50,
    ): Boolean {
        val proxy = splitScreenProxy ?: return false
        return try {
            proxy.startIntentAndTask(
                pendingIntent,
                userId1,
                options1 ?: Bundle(),
                taskId,
                options2,
                sidePosition,
                snapPosition,
                null,
                null,
            )
            true
        } catch (e: RemoteException) {
            Log.w(TAG, "Failed calling ISplitScreen.startIntentAndTask(taskId=$taskId)", e)
            false
        }
    }

    fun exitSplitScreen(toTopTaskId: Int = ActivityTaskManager.INVALID_TASK_ID): Boolean {
        val proxy = splitScreenProxy ?: return false
        return try {
            proxy.exitSplitScreen(toTopTaskId)
            true
        } catch (e: RemoteException) {
            Log.w(TAG, "Failed calling ISplitScreen.exitSplitScreen($toTopTaskId)", e)
            false
        }
    }

    internal fun sendKeyEvent(keycode: Int, displayId: Int = Display.DEFAULT_DISPLAY) {
        binderHandler.post {
            val proxy = systemUiProxy ?: return@post
            try {
                proxy.onKeyEvent(keycode, displayId)
            } catch (e: RemoteException) {
                Log.w(TAG, "Failed sending keyEvent=$keycode to SystemUI", e)
            }
        }
    }

    private fun sendPeekPayloadOnBinderThread(
        proxy: ISystemUiProxy,
        payload: PeekStatusPayload,
    ) {
        try {
            proxy.onBB10PeekStateChanged(
                payload.showBatteryPercent,
                payload.showBlackDateHeader,
                payload.lingerOnCancel,
                payload.immediateClear,
            )
            synchronized(proxyLock) {
                if (systemUiProxy === proxy) {
                    lastSentPeekPayload = when {
                        payload.isActive -> payload
                        payload.lingerOnCancel && !payload.immediateClear -> payload
                        else -> null
                    }
                }
            }
        } catch (e: RemoteException) {
            Log.w(TAG, "Failed calling onBB10PeekStateChanged", e)
        }
    }

    private fun unlinkDeathLocked() {
        val prevBinder = linkedBinder
        linkedBinder = null
        if (prevBinder != null) {
            try {
                prevBinder.unlinkToDeath(deathRecipient, 0)
            } catch (_: NoSuchElementException) {
            } catch (_: Exception) {
            }
        }
    }
}
