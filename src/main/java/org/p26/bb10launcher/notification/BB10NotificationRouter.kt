/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.notification

import android.app.Notification
import android.app.NotificationManager
import android.os.Bundle
import android.service.notification.StatusBarNotification
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.nativecore.SmartCodeKind
import org.p26.bb10launcher.nativecore.SmartCodeResult
import java.util.Locale

/**
 * Single unified BB10 notification classifier and OTP / pickup code extractor.
 *
 * Replaces all previously duplicated surface-routing rules across SystemUI and
 * `HubNotificationListenerService`, ensuring 100% deterministic alignment between
 * runtime overlays (`Instant Preview`, `Persistent Progress Toast`, `System Prompt Dialog`)
 * and BlackBerry Hub ingestion.
 */
object BB10NotificationRouter {

    const val BB10_LAUNCHER_PACKAGE = "org.p26.bb10launcher"

    enum class Route {
        /**
         * Immediate hardware/system binary confirmation (Bluetooth OPP incoming file confirm,
         * Bluetooth pairing, Nearby/Quick Share receive request, USB prompt) — shown as a
         * centered BB10 modal prompt dialog and excluded from BlackBerry Hub.
         */
        CONFIRMATION_DIALOG,

        /**
         * Live file transfers and task progress bars (Bluetooth sending/receiving progress,
         * DownloadManager, browser/store downloads) — shown as a persistent progress toast/capsule
         * and excluded from BlackBerry Hub until the transfer completes.
         */
        PERSISTENT_PROGRESS_TOAST,

        /**
         * Alerting communications, incoming calls, alarms, and readable notifications —
         * eligible for top-of-screen BB10 Instant Preview when interruptive AND ingested into Hub
         * (except transient ringing calls / firing alarms handled by Telecom / Clock).
         */
        INSTANT_PREVIEW_AND_HUB,

        /**
         * Silent or low/min-importance readable notifications — ingested into BlackBerry Hub
         * without popping a top-of-screen Instant Preview banner.
         */
        HUB_SILENT_ONLY,

        /**
         * Own package, `FLAG_GROUP_SUMMARY`, media transport sessions (`EXTRA_MEDIA_SESSION` /
         * `CATEGORY_TRANSPORT`), active ongoing call timers, and silent foreground service daemons.
         */
        SUPPRESSED,
    }

    internal val SYSTEM_HANDSHAKE_PACKAGES = setOf(
        "com.android.bluetooth",
        "com.google.android.bluetooth",
        "com.android.settings",
        "com.android.systemui",
        "com.google.android.gms",
        "com.android.nfc",
    )

    internal val INTERACTIVE_TRANSFER_PACKAGES = setOf(
        "com.android.bluetooth",
        "com.google.android.bluetooth",
        "com.android.providers.downloads",
        "com.android.providers.downloads.ui",
        "com.android.vending",
        "com.google.android.gms",
        "org.lineageos.updater",
    )

    internal val POSITIVE_TOKENS = listOf(
        "接受", "同意", "允许", "确认", "配对", "连接", "接收",
        "accept", "allow", "approve", "confirm", "pair", "connect", "receive", "yes",
    )

    internal val NEGATIVE_TOKENS = listOf(
        "拒绝", "取消", "禁止", "忽略", "不",
        "decline", "reject", "cancel", "deny", "ignore", "dismiss", "no",
    )

    internal val CANCEL_TOKENS = listOf(
        "取消", "停止", "暂停",
        "cancel", "stop", "abort",
    )

    private val OTP_KEYWORD_REGEX = Regex(
        "(验证码|校验码|动态码|确认码|安全码|认证码|随机码|提货码|取件码|verification|passcode|security\\s*code|auth\\s*code|\\botp\\b)",
        RegexOption.IGNORE_CASE,
    )
    private val OTP_CODE_REGEX = Regex("(?<![0-9A-Za-z])([0-9]{4,8})(?![0-9A-Za-z.])")

    fun classify(
        sbn: StatusBarNotification,
        importance: Int = NotificationManager.IMPORTANCE_DEFAULT,
        @Suppress("UNUSED_PARAMETER") isConversation: Boolean = false,
    ): Route {
        val pkg = sbn.packageName ?: return Route.SUPPRESSED
        if (pkg == BB10_LAUNCHER_PACKAGE) return Route.SUPPRESSED

        val notif = sbn.notification ?: return Route.SUPPRESSED
        val flags = notif.flags
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return Route.SUPPRESSED

        val extras: Bundle = notif.extras ?: Bundle.EMPTY
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            notif.category == Notification.CATEGORY_TRANSPORT
        ) {
            return Route.SUPPRESSED
        }

        val isOngoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isForegroundService = (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0

        // Active connected in-call timer notifications belong to Telecom / InCallUI
        if (isOngoing && notif.category == Notification.CATEGORY_CALL && notif.fullScreenIntent == null) {
            return Route.SUPPRESSED
        }

        // Ringing incoming calls & firing alarms always route to Instant Preview
        if (isCallOrAlarm(notif)) {
            return Route.INSTANT_PREVIEW_AND_HUB
        }

        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0).coerceAtLeast(0)
        val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        val hasProgress = indeterminate ||
            progressMax > 0 ||
            (isOngoing && notif.category == Notification.CATEGORY_PROGRESS)

        if (hasProgress) {
            // Suppress silent low-importance cloud sync daemons while keeping Bluetooth,
            // Downloads, installs, and standard/high-importance transfers as Persistent Toasts
            val isInteractiveTransferPkg = pkg in INTERACTIVE_TRANSFER_PACKAGES
            if (!isInteractiveTransferPkg &&
                isForegroundService &&
                importance <= NotificationManager.IMPORTANCE_LOW
            ) {
                return Route.SUPPRESSED
            }
            return Route.PERSISTENT_PROGRESS_TOAST
        }

        val actions = notif.actions
        val hasReplyInput = actions?.any { act ->
            act.remoteInputs?.any { it.allowFreeFormInput } == true
        } == true

        if (!hasReplyInput && !actions.isNullOrEmpty()) {
            var hasPositive = false
            var hasNegative = false
            for (act in actions) {
                if (act.actionIntent == null) continue
                val label = act.title?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (label.isEmpty()) continue
                if (POSITIVE_TOKENS.any { label.contains(it) }) hasPositive = true
                if (NEGATIVE_TOKENS.any { label.contains(it) }) hasNegative = true
            }
            val isBluetoothIncomingConfirm =
                (isBluetoothPackage(pkg) || pkg.contains("bluetooth", ignoreCase = true)) &&
                    (notif.group?.contains("INCOMING_FILE_CONFIRM", ignoreCase = true) == true ||
                        (hasPositive && hasNegative))
            val isSystemHandshake = (isOngoing || pkg in SYSTEM_HANDSHAKE_PACKAGES) &&
                hasPositive &&
                hasNegative
            if (isBluetoothIncomingConfirm || isSystemHandshake) {
                return Route.CONFIRMATION_DIALOG
            }
        }

        if (isForegroundService) return Route.SUPPRESSED
        if (isOngoing && (actions.isNullOrEmpty() || notif.category == Notification.CATEGORY_SERVICE)) {
            return Route.SUPPRESSED
        }

        val isSilentNotif = runCatching { notif.isSilent }.getOrDefault(false)
        if (isSilentNotif || importance < NotificationManager.IMPORTANCE_DEFAULT) {
            return Route.HUB_SILENT_ONLY
        }

        return Route.INSTANT_PREVIEW_AND_HUB
    }

    /**
     * Returns whether a notification classified into [route] should also be persisted/ingested
     * into BlackBerry Hub's unified timeline.
     */
    fun shouldIngestIntoHub(sbn: StatusBarNotification, route: Route): Boolean {
        if (route != Route.INSTANT_PREVIEW_AND_HUB && route != Route.HUB_SILENT_ONLY) {
            return false
        }
        val notif = sbn.notification ?: return false
        // Skip firing alarms / stopwatches & actively ringing fullScreenIntent calls
        // (CallLog handles completed/missed calls; missed-call notifications without FSI still enter Hub)
        if (notif.category == Notification.CATEGORY_ALARM ||
            notif.category == Notification.CATEGORY_STOPWATCH
        ) {
            return false
        }
        if (notif.category == Notification.CATEGORY_CALL && notif.fullScreenIntent != null) {
            return false
        }
        if ((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0 &&
            notif.category == Notification.CATEGORY_CALL
        ) {
            return false
        }
        return true
    }

    fun isCallOrAlarm(notif: Notification): Boolean {
        return notif.category == Notification.CATEGORY_CALL ||
            notif.category == Notification.CATEGORY_ALARM ||
            notif.category == Notification.CATEGORY_STOPWATCH
    }

    fun isBluetoothPackage(packageName: String): Boolean {
        return packageName == "com.android.bluetooth" ||
            packageName == "com.google.android.bluetooth" ||
            packageName.endsWith(".bluetooth")
    }

    /**
     * Extracts a smart OTP or parcel pickup code via the Rust native core (with deterministic
     * regex fallback).
     */
    fun extractSmartCode(title: String, body: String): SmartCodeResult? {
        BB10NativeCore.extractSmartCode(title, body)?.let { return it }
        val fallback = extractOtpFallback(title, body) ?: return null
        return SmartCodeResult(kind = SmartCodeKind.OTP, code = fallback)
    }

    /**
     * Extracts a 4..8 digit OTP / verification or pickup code when verification keywords are present.
     */
    fun extractOtpCode(title: String, body: String): String? {
        return extractSmartCode(title, body)?.code
    }

    private fun extractOtpFallback(title: String, body: String): String? {
        val combined = "$title $body"
        if (!OTP_KEYWORD_REGEX.containsMatchIn(combined)) return null
        val matches = OTP_CODE_REGEX.findAll(body.ifEmpty { combined }).toList()
        if (matches.isEmpty()) return null
        val nonYear = matches.map { it.groupValues[1] }.filterNot { token ->
            token.length == 4 && token.toIntOrNull() in 2018..2035
        }
        return nonYear.firstOrNull { it.length == 6 } ?: nonYear.firstOrNull()
    }
}
