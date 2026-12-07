/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.quickstep

import android.graphics.RectF
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-process stage & minimize host contract implemented by `LauncherActivity`.
 *
 * Allows [BB10GestureInputMonitor] and [BB10RecentsTransitionController] to query Home window
 * focus with zero IPC, drive live 2-stage Peek & BlackBerry Hub Drawer visuals directly on
 * `LauncherActivity`'s own views, and resolve exact Slot-0 Active Frame coordinates synchronously.
 */
interface BB10QuickstepHost {
    fun isHomeResumed(): Boolean
    fun isHomeResumedAndWindowFocused(): Boolean
    fun ensureHomeInteractiveIfIdle()
    fun onInAppPeekStarted()
    fun onInAppPeekProgress(
        verticalProgress: Float,
        curtainX: Float,
        bellAlpha: Float,
        dateAlpha: Float,
    )
    fun onInAppPeekCancelled()
    fun onInAppCommitHub(onHubVisible: () -> Unit)
    fun prepareAndResolveMinimizeSlot0Rect(
        taskId: Int,
        packageName: String?,
        userId: Int,
    ): RectF?
    fun onInAppMinimizeRevealSlot0()
    fun onInAppMinimizeFinished()
    fun navigateToActiveFramesFromOverviewCommand()
}

object BB10QuickstepHostRegistry {

    internal interface Listener {
        fun onHostChanged(host: BB10QuickstepHost?)
    }

    @Volatile
    var activeHost: BB10QuickstepHost? = null
        private set

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun registerHost(host: BB10QuickstepHost) {
        synchronized(lock) {
            activeHost = host
        }
        for (listener in listeners) {
            listener.onHostChanged(host)
        }
    }

    fun unregisterHost(host: BB10QuickstepHost) {
        val cleared: Boolean
        synchronized(lock) {
            if (activeHost === host) {
                activeHost = null
                cleared = true
            } else {
                cleared = false
            }
        }
        if (cleared) {
            for (listener in listeners) {
                listener.onHostChanged(null)
            }
        }
    }

    internal fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    internal fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }
}
