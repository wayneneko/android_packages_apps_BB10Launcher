/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import org.p26.bb10launcher.LauncherActivity
import org.p26.bb10launcher.R

/**
 * Foreground data-sync service keeping RFC 2177 `IMAP IDLE` push sockets alive when one or more
 * email accounts have real-time push enabled (`android:foregroundServiceType="dataSync"`).
 *
 * Strictly complies with Android 14–17 FGS contracts:
 * - Unconditionally promotes via `startForeground(...)` FIRST in [onStartCommand] before checking
 *   DB account count so `ForegroundServiceDidNotStartInTimeException` can never occur.
 * - Handles Android 15–17 6-hour `dataSync` time limits in both [onTimeout] overloads to prevent
 *   `ForegroundServiceDidNotStopInTimeException`.
 * - Notifies [MailHubController.onForegroundServiceStarted] (instead of `startBackgroundSyncAndIdle`)
 *   to avoid start-command recursion.
 */
class MailSyncService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val controller = MailHubController.getInstance(applicationContext)

        // Unconditionally enter foreground FIRST to satisfy startForegroundService() 5s contract
        val promoted = runCatching {
            startForeground(
                NOTIFICATION_ID,
                buildPushNotification(1),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            true
        }.getOrElse { err ->
            Log.w(TAG, "startForeground rejected: ${err.message}")
            controller.onForegroundServiceStopped(timedOut = true)
            stopSelf(startId)
            false
        }
        if (!promoted) {
            return START_NOT_STICKY
        }

        val idleCount = runCatching { controller.countIdleEnabledAccountsSync() }.getOrDefault(0)
        if (idleCount <= 0) {
            controller.onForegroundServiceStopped(timedOut = false)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (idleCount > 1) {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildPushNotification(idleCount))
        }

        controller.onForegroundServiceStarted()
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.i(TAG, "Android 17 dataSync FGS time limit reached (startId=$startId, fgsType=$fgsType); demoting cleanly")
        handleFgsTimeout(startId)
    }

    override fun onTimeout(startId: Int) {
        Log.i(TAG, "FGS time limit reached (startId=$startId); demoting cleanly")
        handleFgsTimeout(startId)
    }

    private fun handleFgsTimeout(startId: Int) {
        MailHubController.getInstance(applicationContext).onForegroundServiceStopped(timedOut = true)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    override fun onDestroy() {
        MailHubController.getInstance(applicationContext).onForegroundServiceStopped(timedOut = false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "BlackBerry Hub Push Mail",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "Maintains real-time IMAP IDLE email push connections"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildPushNotification(accountCount: Int): Notification {
        val launchIntent = Intent(this, LauncherActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_bb10)
            .setContentTitle("BlackBerry Hub Mail")
            .setContentText("IMAP IDLE Push active ($accountCount)")
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val TAG = "MailSyncService"
        private const val CHANNEL_ID = "bb10_hub_mail_idle_push"
        private const val NOTIFICATION_ID = 26102
    }
}
