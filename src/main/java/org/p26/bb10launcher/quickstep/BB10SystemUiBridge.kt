/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.quickstep

import android.content.Context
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    private var modeEnabled: Boolean = true

    private var linkedBinder: IBinder? = null
    private var lastSentPeekPayload: PeekStatusPayload? = null
    private var pendingPeekPayload: PeekStatusPayload? = null

    private val deathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "ISystemUiProxy binder died; clearing QuickStep proxies")
        detachProxies()
    }

    fun isQuickstepConnected(): Boolean = systemUiProxy != null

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
        isModeCurrentlyEnabled: Boolean,
    ) {
        var flushPayload: PeekStatusPayload? = null
        synchronized(proxyLock) {
            unlinkDeathLocked()
            systemUiProxy = sysUi
            recentTasksProxy = recentTasks
            pipProxy = pip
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
                    return
                }
            }

            if (sysUi != null && isModeCurrentlyEnabled) {
                flushPayload = pendingPeekPayload
            }
            pendingPeekPayload = null
        }

        val queued = flushPayload
        if (queued != null && sysUi != null) {
            binderHandler.post {
                sendPeekPayloadOnBinderThread(sysUi, queued)
            }
        }
    }

    internal fun detachProxies() {
        synchronized(proxyLock) {
            unlinkDeathLocked()
            systemUiProxy = null
            recentTasksProxy = null
            pipProxy = null
            lastSentPeekPayload = null
            pendingPeekPayload = null
        }
        _sysUiStateFlags.value = 0L
    }

    internal fun onSystemUiStateChanged(stateFlags: Long) {
        _sysUiStateFlags.value = stateFlags
    }

    internal fun getRecentTasksProxy(): IRecentTasks? = recentTasksProxy

    internal fun getPipProxy(): IPip? = pipProxy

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
