/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.mode

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.BB10LauncherApplication
import org.p26.bb10launcher.hub.HubNotificationListenerService
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.notification.BB10RuntimeNotificationManager
import org.p26.bb10launcher.quickstep.BB10SystemUiBridge

/**
 * Central lifecycle coordinator for unified BB10 UI Mode (`Settings.Secure.bb10_ui_enabled`)
 * and Direct Boot (`Intent.ACTION_USER_UNLOCKED`) transitions inside [BB10LauncherApplication].
 *
 * When `bb10_ui_enabled == true` (BB10 Mode):
 * - Activates [org.p26.bb10launcher.model.RecentTasksRepository], [org.p26.bb10launcher.hub.HubRepository],
 *   [HubNotificationListenerService], [BB10RuntimeNotificationManager], and [BB10SystemUiBridge].
 *
 * When `bb10_ui_enabled == false` (Native Android / Launcher3 Mode):
 * - Cleanly hibernates all BB10 background listeners, unregisters `TaskStackListener`,
 *   `TaskSnapshotListener`, and Hub `ContentObserver`s, unbinds `HubNotificationListenerService`,
 *   tears down runtime notification overlays, and frees cached `TaskSnapshot` buffers.
 */
class BB10ModeLifecycleManager(
    private val app: BB10LauncherApplication,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var isModeEnabled: Boolean = false
        private set

    private var started: Boolean = false
    private var ceRepositoriesStarted: Boolean = false
    private var unlockReceiverRegistered: Boolean = false
    private var lastAppliedModeEnabled: Boolean? = null
    private var lastAppliedUnlocked: Boolean = false

    private val modeSettingObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            syncModeOnMain(force = false)
        }
    }

    private val userUnlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_UNLOCKED) {
                syncModeOnMain(force = true)
            }
        }
    }

    fun start() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { start() }
            return
        }
        if (started) {
            syncModeOnMain(force = false)
            return
        }
        started = true

        try {
            app.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(LauncherPrefs.SECURE_KEY_BB10_UI_ENABLED),
                false,
                modeSettingObserver,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering observer for ${LauncherPrefs.SECURE_KEY_BB10_UI_ENABLED}", e)
        }

        if (!unlockReceiverRegistered) {
            try {
                ContextCompat.registerReceiver(
                    app,
                    userUnlockReceiver,
                    IntentFilter(Intent.ACTION_USER_UNLOCKED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                unlockReceiverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering ACTION_USER_UNLOCKED receiver", e)
            }
        }

        syncModeOnMain(force = true)
    }

    fun syncNow() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            syncModeOnMain(force = false)
        } else {
            mainHandler.post { syncModeOnMain(force = false) }
        }
    }

    private fun syncModeOnMain(force: Boolean) {
        val unlocked = isUserUnlocked()
        if (unlocked) {
            app.prefs.onUserUnlocked()
            if (!ceRepositoriesStarted) {
                ceRepositoriesStarted = true
                app.syncIconPackFromSettings(forceReload = false)
                app.appRepository.start()
                app.searchRepository.start()
            }
        }

        val enabled = app.prefs.isBB10UiEnabled()
        isModeEnabled = enabled

        if (force || lastAppliedModeEnabled != enabled || lastAppliedUnlocked != unlocked) {
            try {
                BB10SystemUiBridge.onModeEnabledChanged(app, enabled)
            } catch (e: Exception) {
                Log.w(TAG, "BB10SystemUiBridge.onModeEnabledChanged($enabled) failed", e)
            }
        }

        if (!unlocked) {
            lastAppliedModeEnabled = enabled
            lastAppliedUnlocked = false
            return
        }

        if (!force && lastAppliedUnlocked && lastAppliedModeEnabled == enabled) {
            return
        }
        lastAppliedUnlocked = true
        lastAppliedModeEnabled = enabled

        Log.i(TAG, "Applying BB10 UI Mode lifecycle: enabled=$enabled (unlocked=true)")

        app.recentTasksRepository.setModeEnabled(enabled)
        app.hubRepository.setModeEnabled(enabled)
        HubNotificationListenerService.setModeEnabled(app, enabled)
        BB10RuntimeNotificationManager.getInstance(app).setModeEnabled(enabled)

        if (!enabled) {
            app.appRepository.updateUnreadPackages(emptySet())
        }
    }

    private fun isUserUnlocked(): Boolean {
        return try {
            app.getSystemService(UserManager::class.java)?.isUserUnlocked != false
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val TAG = "BB10ModeLifecycle"
    }
}
