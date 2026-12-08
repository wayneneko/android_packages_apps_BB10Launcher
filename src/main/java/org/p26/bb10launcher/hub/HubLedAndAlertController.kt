/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.LauncherPrefs

/**
 * Hardware notification LED (`GPIO 46` Red, `GPIO 48` Green, `GPIO 49` Blue) & Level 1 DND-bypass
 * alert controller for BlackBerry Hub on Zinwa P26.
 *
 * Hardware & OS Integration:
 * 1. **P26 7-Color GPIO LED (`hasAnyUnseen`)**:
 *    - Uses `NotificationManager.IMPORTANCE_MIN` (`bb10_hub_led_v2_*`) so no persistent status-bar
 *      icon or intrusive shade card ever appears; LineageOS `NotificationAttentionHelper.canShowLightsLocked`
 *      checks `lineage.forceShowLights` before `aboveThreshold`.
 *    - Posted strictly while `!powerManager.isInteractive` (screen off), canceled immediately on
 *      `ACTION_SCREEN_ON` / `ACTION_USER_PRESENT` or when `markAllSeen()` clears `hasAnyUnseen`.
 *    - On `ACTION_SCREEN_OFF`, schedules a `250ms` delayed repost via `mainHandler` so
 *      `system_server` clears `mUserPresent` before `nm.notify()` registers the LED in `mLights`.
 * 2. **BB10 Level 1 Priority Alerts (`setBypassDnd(true)`)**:
 *    - Masks locked/quiet Work Profile message bodies via [HubWorkProfileGuard] before posting.
 */
class HubLedAndAlertController(
    context: Context,
    private val prefs: LauncherPrefs,
) {
    private val appContext = context.applicationContext
    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var modeEnabled: Boolean = false

    @Volatile
    private var currentHasUnseen: Boolean = false

    @Volatile
    private var activeLedColor: Int = 0

    @Volatile
    private var ledNotificationPosted: Boolean = false

    private var activeLedChannelId: String? = null
    private var activeLevel1ChannelId: String? = null
    private var screenReceiverRegistered: Boolean = false
    private var lastLevel1AlertElapsedMs: Long = 0L

    private val screenOffRepostToken = Any()
    private val cancelLevel1Token = Any()

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    mainHandler.removeCallbacksAndMessages(screenOffRepostToken)
                    if (modeEnabled && currentHasUnseen) {
                        // Delay 250ms so system_server clears mUserPresent before nm.notify()
                        mainHandler.postDelayed(
                            {
                                if (modeEnabled && currentHasUnseen && isScreenNonInteractive()) {
                                    postOrUpdateUnseenLedCarrier(forceRepost = true)
                                }
                            },
                            screenOffRepostToken,
                            SCREEN_OFF_LED_REPOST_DELAY_MS,
                        )
                    }
                }
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT,
                -> {
                    mainHandler.removeCallbacksAndMessages(screenOffRepostToken)
                    cancelUnseenLedCarrier()
                }
            }
        }
    }

    private fun isScreenNonInteractive(): Boolean {
        return powerManager?.isInteractive == false
    }

    fun setModeEnabled(enabled: Boolean) {
        modeEnabled = enabled
        if (enabled) {
            ensureDndPolicyAccessGranted()
            registerScreenReceiverIfNeeded()
            ensureLevel1Channel(snapToP26PureColor(prefs.hubLedColorHex))
        } else {
            mainHandler.removeCallbacksAndMessages(screenOffRepostToken)
            unregisterScreenReceiverIfNeeded()
            currentHasUnseen = false
            cancelUnseenLedCarrier()
            cancelLevel1AlertCarrier()
        }
    }

    /**
     * Synchronizes P26's physical notification LED strictly with [hasAnyUnseen] while screen is off.
     */
    fun updateUnseenLedState(hasAnyUnseen: Boolean) {
        if (!modeEnabled) {
            currentHasUnseen = false
            mainHandler.removeCallbacksAndMessages(screenOffRepostToken)
            cancelUnseenLedCarrier()
            return
        }
        val snappedColor = snapToP26PureColor(prefs.hubLedColorHex)
        val colorChanged = snappedColor != activeLedColor
        currentHasUnseen = hasAnyUnseen

        if (!hasAnyUnseen) {
            mainHandler.removeCallbacksAndMessages(screenOffRepostToken)
            cancelUnseenLedCarrier()
        } else if (isScreenNonInteractive()) {
            if (!ledNotificationPosted || colorChanged) {
                postOrUpdateUnseenLedCarrier(forceRepost = colorChanged)
            }
        } else {
            // Keep shade/status bar completely clean while screen is interactive
            cancelUnseenLedCarrier()
        }

        if (colorChanged) {
            ensureLevel1Channel(snappedColor)
        }
    }

    /**
     * Triggers a DND-bypassing Level 1 alert when a newly arriving incoming item is marked
     * [HubItem.isPriority] and [LauncherPrefs.hubLevel1AlertsEnabled] is enabled while Android
     * Do Not Disturb would otherwise silence the sender app.
     */
    fun maybeTriggerLevel1Alert(item: HubItem) {
        if (!modeEnabled || !prefs.hubLevel1AlertsEnabled) return
        if (!item.isPriority || item.isRead || !item.isIncoming) return
        val nm = notificationManager ?: return

        val filter = runCatching { nm.currentInterruptionFilter }
            .getOrDefault(NotificationManager.INTERRUPTION_FILTER_ALL)
        if (filter == NotificationManager.INTERRUPTION_FILTER_ALL) {
            // Standard notification audio & BB10 Instant Preview already alert normally when DND is off
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastLevel1AlertElapsedMs < LEVEL1_COOLDOWN_MS) return
        lastLevel1AlertElapsedMs = now

        ensureDndPolicyAccessGranted()
        val snappedColor = snapToP26PureColor(prefs.hubLedColorHex)
        val channelId = ensureLevel1Channel(snappedColor)

        val safeBody = if (HubWorkProfileGuard.isWorkProfileLockedOrQuiet(appContext, item.userId)) {
            appContext.getString(R.string.hub_work_profile_locked_mask)
        } else {
            item.body
        }

        try {
            val extras = Bundle().apply {
                putBoolean(EXTRA_LINEAGE_FORCE_SHOW_LIGHTS, true)
                putInt(EXTRA_LINEAGE_FORCE_COLOR, snappedColor)
                putInt(EXTRA_LINEAGE_FORCE_LIGHT_ON_MS, LED_ON_MS)
                putInt(EXTRA_LINEAGE_FORCE_LIGHT_OFF_MS, LED_OFF_MS)
            }
            @Suppress("DEPRECATION")
            val notif = Notification.Builder(appContext, channelId)
                .setSmallIcon(R.drawable.ic_launcher_bb10)
                .setContentTitle(item.title.ifBlank { item.appName })
                .setContentText(safeBody)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setLights(snappedColor, LED_ON_MS, LED_OFF_MS)
                .addExtras(extras)
                .build()

            nm.notify(TAG_HUB_LEVEL1_ALERT, NOTIF_ID_LEVEL1_ALERT, notif)
            mainHandler.removeCallbacksAndMessages(cancelLevel1Token)
            mainHandler.postDelayed(
                { cancelLevel1AlertCarrier() },
                cancelLevel1Token,
                LEVEL1_AUTO_CLEAR_MS,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed posting Level 1 DND-bypass alert", e)
        }
    }

    private fun postOrUpdateUnseenLedCarrier(forceRepost: Boolean) {
        if (!isScreenNonInteractive()) {
            cancelUnseenLedCarrier()
            return
        }
        val nm = notificationManager ?: return
        val snappedColor = snapToP26PureColor(prefs.hubLedColorHex)
        val channelId = ensureSilentLedChannel(snappedColor)

        try {
            if (forceRepost && ledNotificationPosted) {
                runCatching { nm.cancel(TAG_HUB_UNSEEN_LED, NOTIF_ID_UNSEEN_LED) }
            }
            val extras = Bundle().apply {
                putBoolean(EXTRA_LINEAGE_FORCE_SHOW_LIGHTS, true)
                putInt(EXTRA_LINEAGE_FORCE_COLOR, snappedColor)
                putInt(EXTRA_LINEAGE_FORCE_LIGHT_ON_MS, LED_ON_MS)
                putInt(EXTRA_LINEAGE_FORCE_LIGHT_OFF_MS, LED_OFF_MS)
            }
            @Suppress("DEPRECATION")
            val notif = Notification.Builder(appContext, channelId)
                .setSmallIcon(R.drawable.ic_launcher_bb10)
                .setContentTitle(appContext.getString(R.string.page_hub_title))
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOngoing(false)
                .setSilent(true)
                .setShowWhen(false)
                .setLights(snappedColor, LED_ON_MS, LED_OFF_MS)
                .addExtras(extras)
                .build()

            nm.notify(TAG_HUB_UNSEEN_LED, NOTIF_ID_UNSEEN_LED, notif)
            activeLedColor = snappedColor
            ledNotificationPosted = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed posting unseen LED carrier notification", e)
        }
    }

    private fun cancelUnseenLedCarrier() {
        if (!ledNotificationPosted && activeLedColor == 0) return
        ledNotificationPosted = false
        runCatching {
            notificationManager?.cancel(TAG_HUB_UNSEEN_LED, NOTIF_ID_UNSEEN_LED)
        }
    }

    private fun cancelLevel1AlertCarrier() {
        mainHandler.removeCallbacksAndMessages(cancelLevel1Token)
        runCatching {
            notificationManager?.cancel(TAG_HUB_LEVEL1_ALERT, NOTIF_ID_LEVEL1_ALERT)
        }
    }

    private fun ensureDndPolicyAccessGranted() {
        val nm = notificationManager ?: return
        try {
            if (!nm.isNotificationPolicyAccessGranted) {
                nm.setNotificationPolicyAccessGranted(appContext.packageName, true)
            }
        } catch (e: Exception) {
            Log.d(TAG, "setNotificationPolicyAccessGranted skipped", e)
        }
    }

    private fun ensureSilentLedChannel(@ColorInt snappedColor: Int): String {
        val hex = String.format("%06X", snappedColor and 0xFFFFFF)
        val targetId = "${CHANNEL_PREFIX_LED}$hex"
        if (activeLedChannelId == targetId) return targetId

        val nm = notificationManager ?: return targetId
        try {
            // Clean up any legacy v1 or previous color-keyed LED channels
            for (existing in nm.notificationChannels) {
                val id = existing.id ?: continue
                if ((id.startsWith(LEGACY_CHANNEL_PREFIX_LED) || id.startsWith(CHANNEL_PREFIX_LED)) &&
                    id != targetId
                ) {
                    runCatching { nm.deleteNotificationChannel(id) }
                }
            }
            val channel = NotificationChannel(
                targetId,
                "BlackBerry Hub LED",
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = "Drives Zinwa P26 physical 7-color notification LED while screen is off and Hub has unseen items"
                setSound(null, null)
                enableVibration(false)
                enableLights(true)
                lightColor = snappedColor
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(channel)
            activeLedChannelId = targetId
        } catch (e: Exception) {
            Log.w(TAG, "Failed creating silent LED channel $targetId", e)
        }
        return targetId
    }

    private fun ensureLevel1Channel(@ColorInt snappedColor: Int): String {
        val hex = String.format("%06X", snappedColor and 0xFFFFFF)
        val targetId = "${CHANNEL_PREFIX_LEVEL1}$hex"
        if (activeLevel1ChannelId == targetId) return targetId

        val nm = notificationManager ?: return targetId
        try {
            for (existing in nm.notificationChannels) {
                val id = existing.id ?: continue
                if (id.startsWith(CHANNEL_PREFIX_LEVEL1) && id != targetId) {
                    runCatching { nm.deleteNotificationChannel(id) }
                }
            }
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val channel = NotificationChannel(
                targetId,
                "BlackBerry Hub Level 1 Priority Alerts",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "DND-bypassing alerts for BlackBerry Priority Hub contacts"
                setBypassDnd(true)
                setSound(soundUri, audioAttrs)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 180L, 100L, 180L)
                enableLights(true)
                lightColor = snappedColor
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
            activeLevel1ChannelId = targetId
        } catch (e: Exception) {
            Log.w(TAG, "Failed creating Level 1 DND-bypass channel $targetId", e)
        }
        return targetId
    }

    private fun registerScreenReceiverIfNeeded() {
        if (screenReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                appContext,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering screen-state LED receiver", e)
        }
    }

    private fun unregisterScreenReceiverIfNeeded() {
        if (!screenReceiverRegistered) return
        screenReceiverRegistered = false
        runCatching { appContext.unregisterReceiver(screenStateReceiver) }
    }

    companion object {
        private const val TAG = "HubLedAlertCtrl"

        private const val LEGACY_CHANNEL_PREFIX_LED = "bb10_hub_led_"
        private const val CHANNEL_PREFIX_LED = "bb10_hub_led_v2_"
        private const val CHANNEL_PREFIX_LEVEL1 = "bb10_hub_lvl1_"
        private const val TAG_HUB_UNSEEN_LED = "bb10_hub_unseen_led"
        private const val TAG_HUB_LEVEL1_ALERT = "bb10_hub_level1_alert"
        private const val NOTIF_ID_UNSEEN_LED = 0x42421001
        private const val NOTIF_ID_LEVEL1_ALERT = 0x42421002

        // Authentic BlackBerry 10 Notification LED pulse cadence (250ms ON / 2750ms OFF = 3.0s period)
        const val LED_ON_MS = 250
        const val LED_OFF_MS = 2750

        private const val SCREEN_OFF_LED_REPOST_DELAY_MS = 250L
        private const val LEVEL1_COOLDOWN_MS = 2_500L
        private const val LEVEL1_AUTO_CLEAR_MS = 4_000L

        // LineageOS NotificationAttentionHelper / LineageNotificationLights privileged extras
        private const val EXTRA_LINEAGE_FORCE_SHOW_LIGHTS = "lineage.forceShowLights"
        private const val EXTRA_LINEAGE_FORCE_COLOR = "lineage.forceColor"
        private const val EXTRA_LINEAGE_FORCE_LIGHT_ON_MS = "lineage.forceLightOnMs"
        private const val EXTRA_LINEAGE_FORCE_LIGHT_OFF_MS = "lineage.forceLightOffMs"

        const val LED_RED: Int = 0xFFFF0000.toInt()
        const val LED_GREEN: Int = 0xFF00FF00.toInt()
        const val LED_BLUE: Int = 0xFF0000FF.toInt()
        const val LED_YELLOW: Int = 0xFFFFFF00.toInt()
        const val LED_CYAN: Int = 0xFF00FFFF.toInt()
        const val LED_MAGENTA: Int = 0xFFFF00FF.toInt()
        const val LED_WHITE: Int = 0xFFFFFFFF.toInt()

        /** Zinwa P26 7 pure hardware GPIO LED colors (`GPIO 46` R, `GPIO 48` G, `GPIO 49` B). */
        val P26_PURE_LED_COLORS: IntArray = intArrayOf(
            LED_RED,
            LED_BLUE,
            LED_GREEN,
            LED_CYAN,
            LED_MAGENTA,
            LED_YELLOW,
            LED_WHITE,
        )

        /**
         * Snaps any arbitrary RGB color to the closest non-black pure 3-bit GPIO color supported
         * by Zinwa P26's digital `gpio-leds` hardware.
         */
        @JvmStatic
        @ColorInt
        fun snapToP26PureColor(@ColorInt color: Int): Int {
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            val maxChannel = maxOf(r, g, b)
            if (maxChannel < 16) return LED_RED

            val threshold = (maxChannel * 0.52f).toInt().coerceAtLeast(64)
            val rBit = if (r >= threshold) 0xFF else 0x00
            val gBit = if (g >= threshold) 0xFF else 0x00
            val bBit = if (b >= threshold) 0xFF else 0x00
            val snapped = Color.rgb(rBit, gBit, bBit)
            return if ((snapped and 0xFFFFFF) == 0) LED_RED else snapped
        }
    }
}
