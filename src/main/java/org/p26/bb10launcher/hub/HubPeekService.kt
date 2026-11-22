/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.SurfaceControlViewHost
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.p26.bb10launcher.BB10LauncherApplication
import org.p26.bb10launcher.R
import java.lang.ref.WeakReference

/**
 * Privileged bound service supplying QuickStep (`Launcher3QuickStep`) with:
 * 1. An off-screen [SurfaceControlViewHost.SurfacePackage] rendering [HubPeekContentView] for
 *    zero-blur, stationary left-edge drawer Hub Peek inside any foreground app (Video 3).
 * 2. Live unread summary counts (notifications / SMS / missed calls) for the left Peek column.
 * 3. Instant [MSG_FULL_HUB_VISIBLE] notification once [org.p26.bb10launcher.LauncherActivity]
 *    renders its interactive `HubPageView`, enabling zero-flash commit handoff.
 *
 * Protected by `android.permission.CONTROL_REMOTE_APP_TRANSITION_ANIMATIONS` in AndroidManifest.
 */
class HubPeekService : Service() {

    private val app: BB10LauncherApplication
        get() = application as BB10LauncherApplication

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateCollectJob: Job? = null

    private var clientMessenger: Messenger? = null
    private var surfaceHost: SurfaceControlViewHost? = null
    private var hubContentView: HubPeekContentView? = null

    // Last requested surface parameters so dark-mode / config changes can rebuild cleanly
    private var lastHostToken: IBinder? = null
    private var lastDisplayId: Int = Display.DEFAULT_DISPLAY
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    private var lastTopInset: Int = 0
    private var lastBottomInset: Int = 0
    private var lastNightModeMask: Int = 0

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_REGISTER_CLIENT -> {
                    clientMessenger = msg.replyTo
                    startObservingHubState()
                    pushUnreadCounts(app.hubRepository.uiState.value)
                }
                MSG_REQUEST_HUB_SURFACE -> {
                    if (msg.replyTo != null) {
                        clientMessenger = msg.replyTo
                    }
                    startObservingHubState()
                    val data = msg.data
                    val hostToken = data?.getBinder(KEY_HOST_TOKEN)
                    val displayId = data?.getInt(KEY_DISPLAY_ID, Display.DEFAULT_DISPLAY)
                        ?: Display.DEFAULT_DISPLAY
                    val topInset = data?.getInt(KEY_TOP_INSET, 0) ?: 0
                    val bottomInset = data?.getInt(KEY_BOTTOM_INSET, 0) ?: 0
                    buildAndSendSurface(hostToken, displayId, msg.arg1, msg.arg2, topInset, bottomInset)
                }
                MSG_RELEASE_HUB_SURFACE -> {
                    releaseSurfaceHost()
                    lastHostToken = null
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val serviceMessenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        lastNightModeMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        activeService = WeakReference(this)
    }

    override fun onBind(intent: Intent?): IBinder {
        activeService = WeakReference(this)
        return serviceMessenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopObservingHubState()
        releaseSurfaceHost()
        clientMessenger = null
        lastHostToken = null
        return false
    }

    override fun onDestroy() {
        stopObservingHubState()
        releaseSurfaceHost()
        clientMessenger = null
        lastHostToken = null
        scope.cancel()
        if (activeService.get() === this) {
            activeService = WeakReference(null)
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val newNightMask = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (newNightMask != lastNightModeMask) {
            lastNightModeMask = newNightMask
            val token = lastHostToken
            if (token != null && lastWidth > 0 && lastHeight > 0 && clientMessenger != null) {
                buildAndSendSurface(
                    hostToken = token,
                    displayId = lastDisplayId,
                    width = lastWidth,
                    height = lastHeight,
                    topInset = lastTopInset,
                    bottomInset = lastBottomInset,
                )
            }
        }
    }

    private fun startObservingHubState() {
        if (stateCollectJob?.isActive == true) return
        stateCollectJob = scope.launch {
            app.hubRepository.uiState.collect { state ->
                hubContentView?.bindState(state)
                pushUnreadCounts(state)
            }
        }
    }

    private fun stopObservingHubState() {
        stateCollectJob?.cancel()
        stateCollectJob = null
    }

    private fun buildAndSendSurface(
        hostToken: IBinder?,
        displayId: Int,
        width: Int,
        height: Int,
        topInset: Int,
        bottomInset: Int,
    ) {
        if (hostToken == null || width <= 0 || height <= 0) {
            Log.w(TAG, "Ignoring invalid Hub surface request: w=$width h=$height token=$hostToken")
            return
        }

        lastHostToken = hostToken
        lastDisplayId = displayId
        lastWidth = width
        lastHeight = height
        lastTopInset = topInset
        lastBottomInset = bottomInset

        val displayManager = getSystemService(DisplayManager::class.java)
        val display = displayManager?.getDisplay(displayId)
            ?: displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display == null) {
            Log.w(TAG, "No display found for id=$displayId")
            return
        }

        releaseSurfaceHost()

        try {
            val displayContext = createDisplayContext(display)
                .createConfigurationContext(Configuration(resources.configuration))
            val themedContext = ContextThemeWrapper(displayContext, R.style.Theme_BB10Launcher)
            val contentView = HubPeekContentView(themedContext).apply {
                configure(app.iconLoader)
                applySystemInsets(topInset, bottomInset)
                bindState(app.hubRepository.uiState.value)
                // Force immediate initial measure/layout before sending package
                measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                )
                layout(0, 0, width, height)
            }

            val host = SurfaceControlViewHost(themedContext, display, hostToken)
            host.setView(contentView, width, height)

            surfaceHost = host
            hubContentView = contentView

            val pkg = host.surfacePackage
            if (pkg != null) {
                try {
                    sendMessageToClient(
                        Message.obtain(null, MSG_HUB_SURFACE_PACKAGE, width, height).apply {
                            data = Bundle().apply {
                                putParcelable(KEY_SURFACE_PACKAGE, pkg)
                            }
                        },
                    )
                } finally {
                    // Parceling via Messenger does not auto-release the sender's SurfaceControl copy
                    pkg.release()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create SurfaceControlViewHost for Hub Peek", e)
            releaseSurfaceHost()
        }
    }

    private fun pushUnreadCounts(state: HubUiState) {
        val msg = Message.obtain(
            null,
            MSG_UNREAD_COUNTS,
            state.unreadNotificationCount,
            state.unreadSmsCount,
        ).apply {
            data = Bundle().apply {
                putInt(KEY_UNREAD_CALLS, state.unreadCallCount)
                putInt(KEY_UNREAD_TOTAL, state.totalUnreadCount)
            }
        }
        sendMessageToClient(msg)
    }

    private fun sendFullHubVisibleInternal() {
        sendMessageToClient(Message.obtain(null, MSG_FULL_HUB_VISIBLE))
    }

    private fun sendMessageToClient(msg: Message) {
        val client = clientMessenger ?: return
        try {
            client.send(msg)
        } catch (e: RemoteException) {
            Log.w(TAG, "Client messenger dead, clearing reference", e)
            clientMessenger = null
        }
    }

    private fun releaseSurfaceHost() {
        try {
            surfaceHost?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing SurfaceControlViewHost", e)
        }
        surfaceHost = null
        hubContentView = null
    }

    companion object {
        private const val TAG = "HubPeekService"

        const val ACTION_HUB_PEEK = "org.p26.bb10launcher.action.HUB_PEEK"

        // Client -> Service
        const val MSG_REGISTER_CLIENT = 1
        const val MSG_REQUEST_HUB_SURFACE = 2
        const val MSG_RELEASE_HUB_SURFACE = 3

        // Service -> Client
        const val MSG_HUB_SURFACE_PACKAGE = 101
        const val MSG_UNREAD_COUNTS = 102
        const val MSG_FULL_HUB_VISIBLE = 103

        const val KEY_HOST_TOKEN = "host_token"
        const val KEY_DISPLAY_ID = "display_id"
        const val KEY_TOP_INSET = "top_inset"
        const val KEY_BOTTOM_INSET = "bottom_inset"
        const val KEY_SURFACE_PACKAGE = "surface_package"
        const val KEY_UNREAD_CALLS = "unread_calls"
        const val KEY_UNREAD_TOTAL = "unread_total"

        @Volatile
        private var activeService: WeakReference<HubPeekService?> = WeakReference(null)

        fun notifyFullHubVisible() {
            activeService.get()?.let { service ->
                service.incomingHandler.post { service.sendFullHubVisibleInternal() }
            }
        }
    }
}
