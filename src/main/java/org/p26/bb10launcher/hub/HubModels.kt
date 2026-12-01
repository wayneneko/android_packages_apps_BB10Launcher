/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.PendingIntent
import android.app.RemoteInput
import androidx.annotation.ColorRes
import org.p26.bb10launcher.R
import org.p26.bb10launcher.nativecore.HighlightRange

enum class HubSource {
    NOTIFICATION,
    SMS,
    MMS,
    CALL,
}

/**
 * BlackBerry 10 OS 10.3 Hub category classification.
 */
enum class HubCategory(@param:ColorRes val stripColorRes: Int) {
    EMAIL(R.color.bb10_hub_cat_email),
    MESSAGE(R.color.bb10_hub_cat_message),
    SMS(R.color.bb10_hub_cat_sms),
    MISSED_CALL(R.color.bb10_hub_cat_missed_call),
    CALL(R.color.bb10_hub_cat_call),
    SOCIAL(R.color.bb10_hub_cat_social),
    CALENDAR(R.color.bb10_hub_cat_calendar),
    BLUETOOTH(R.color.bb10_hub_cat_bluetooth),
    DOWNLOAD(R.color.bb10_hub_cat_download),
    SYSTEM(R.color.bb10_hub_cat_system),
}

/**
 * Four-tier Android notification lifecycle policy for BlackBerry Hub:
 * - [IGNORE]: Handled by dedicated BB10 SystemUI surfaces (Bluetooth confirmation dialog,
 *   persistent transfer toast, media controls, foreground-service daemons); never enters Hub.
 * - [EPHEMERAL_AUTO_REMOVE]: Action-only transient system prompts (Captive Portal Wi-Fi login,
 *   USB mode prompt, low battery, temporary system states) — visible in Hub while active,
 *   auto-deleted as soon as clicked or canceled by the OS so no dead rows remain.
 * - [PERSIST_CONVERSATION]: SMS, MMS, CallLog, IM/Chat, and Email — persisted with deep-link
 *   re-entry (`Provider URI` / `LauncherApps.startShortcut` / In-Hub Viewer).
 * - [PERSIST_CONTENT]: Completed file transfers, downloads, calendar reminders, and readable app
 *   notifications — persisted with full multi-line body for the BB10 In-Hub Detail Viewer.
 */
enum class HubPersistenceTier {
    IGNORE,
    EPHEMERAL_AUTO_REMOVE,
    PERSIST_CONVERSATION,
    PERSIST_CONTENT,
}

/**
 * Live RemoteInput reply capability extracted from an active [android.service.notification.StatusBarNotification].
 * Kept strictly in memory (never serialized to SQLite).
 */
class HubReplyAction(
    val label: String,
    val remoteInputs: Array<RemoteInput>,
    val pendingIntent: PendingIntent,
)

/**
 * Live secondary notification button (e.g., "Mark as read", "Archive", "Copy") for active notifications.
 */
data class HubQuickAction(
    val label: String,
    val pendingIntent: PendingIntent,
)

/**
 * In-memory handle to live Android framework intents associated with an active status-bar notification.
 */
class LiveNotificationHandle(
    val sbnKey: String,
    val contentIntent: PendingIntent?,
    val replyAction: HubReplyAction?,
    val quickActions: List<HubQuickAction>,
    val isClearable: Boolean,
    val autoCancelOnTap: Boolean = false,
    val isOngoing: Boolean = false,
)

/**
 * Immutable snapshot extracted synchronously on notification callback before dispatching to IO.
 */
data class NotificationRecordSnapshot(
    val sbnKey: String,
    val packageName: String,
    val appName: String,
    val userId: Int,
    val title: String,
    val body: String,
    val fullBody: String,
    val subText: String,
    val timestampMs: Long,
    val category: HubCategory,
    val persistenceTier: HubPersistenceTier,
    val conversationShortcutId: String? = null,
    val isPriority: Boolean = false,
    val contentHash: String,
    val isSelfSent: Boolean = false,
    val liveHandle: LiveNotificationHandle,
)

/**
 * Unified persisted & deduplicated BlackBerry Hub timeline record.
 */
data class HubItem(
    val id: String,
    val source: HubSource,
    val category: HubCategory,
    val packageName: String,
    val appName: String,
    val userId: Int,
    val title: String,
    val body: String,
    val fullBody: String = body,
    val subText: String,
    val timestampMs: Long,
    val isRead: Boolean,
    val isUnseen: Boolean = false,
    val userMarkedUnread: Boolean = false,
    val isPriority: Boolean = false,
    val persistenceTier: HubPersistenceTier = HubPersistenceTier.PERSIST_CONTENT,
    val conversationShortcutId: String? = null,
    val isActiveNotification: Boolean,
    val isIncoming: Boolean = true,
    val sbnKey: String? = null,
    val linkedSbnKeys: Set<String> = emptySet(),
    val contactAddress: String? = null,
    val threadId: Long = -1L,
    val callType: Int = 0,
    val callDurationSec: Long = 0L,
    val contentHash: String = "",
    val canInlineReply: Boolean = false,
    val replySbnKey: String? = null,
    val quickActions: List<HubQuickAction> = emptyList(),
    val otpCode: String? = null,
    val isPickupCode: Boolean = false,
) {
    /** Profile-aware badge key matching AppEntry (`packageName#userId`). */
    val badgeKey: String
        get() = makeBadgeKey(packageName, userId)

    /** All active status-bar keys (direct or deduplicated) tied to this Hub item. */
    fun allSbnKeys(): Set<String> {
        val direct = sbnKey
        return when {
            direct != null && linkedSbnKeys.isNotEmpty() -> linkedSbnKeys + direct
            direct != null -> setOf(direct)
            else -> linkedSbnKeys
        }
    }

    companion object {
        fun makeBadgeKey(packageName: String, userId: Int): String = "$packageName#$userId"
    }
}

/**
 * Outcome of tapping a row in BlackBerry Hub.
 */
sealed class HubOpenOutcome {
    data object LaunchedExternal : HubOpenOutcome()
    data class ShowInHubDetail(val item: HubItem) : HubOpenOutcome()
}

/**
 * Upcoming calendar event displayed inside the signature BB10 Hub pull-down schedule peek.
 */
data class HubCalendarEvent(
    val eventId: Long,
    val title: String,
    val location: String,
    val beginMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val calendarColor: Int,
)

/**
 * Active view filter in BlackBerry Hub (matching Left Account/Category Tab Drawer).
 */
sealed class HubFilter {
    data object All : HubFilter()
    data object Priority : HubFilter()
    data object Unread : HubFilter()
    data object Notifications : HubFilter()
    data object Sms : HubFilter()
    data object Calls : HubFilter()
    data object Bluetooth : HubFilter()
    data class ByPackage(
        val packageName: String,
        val userId: Int,
        val appName: String,
    ) : HubFilter()
}

/**
 * Per-app account entry rendered inside the BB10 Hub left filter drawer.
 */
data class HubAppSummary(
    val packageName: String,
    val appName: String,
    val userId: Int,
    val totalCount: Int,
    val unreadCount: Int,
    val hasUnseen: Boolean,
    val category: HubCategory,
)

/**
 * Categorized unread summary counts rendered in the BB10 left-edge Peek column
 * (synchronized across both in-Launcher Home Peek and in-App QuickStep Peek).
 */
data class HubPeekCounts(
    val generalCount: Int = 0,
    val emailCount: Int = 0,
    val smsCount: Int = 0,
    val messageCount: Int = 0,
    val missedCallCount: Int = 0,
)

/**
 * UTF-16 matched highlight ranges for a single Hub row during In-Hub Search.
 */
data class HubRowHighlight(
    val titleRanges: List<HighlightRange> = emptyList(),
    val bodyRanges: List<HighlightRange> = emptyList(),
)

/**
 * Complete UI snapshot observed by [org.p26.bb10launcher.ui.hub.HubPageView].
 */
data class HubUiState(
    val items: List<HubItem> = emptyList(),
    val peekItems: List<HubItem> = emptyList(),
    val totalItemCount: Int = 0,
    val totalUnreadCount: Int = 0,
    val visibleUnreadCount: Int = 0,
    val unreadPriorityCount: Int = 0,
    val unreadNotificationCount: Int = 0,
    val unreadSmsCount: Int = 0,
    val unreadCallCount: Int = 0,
    val unreadBluetoothCount: Int = 0,
    val hasAnyUnseen: Boolean = false,
    val hasUnseenNotifications: Boolean = false,
    val hasUnseenSms: Boolean = false,
    val hasUnseenCalls: Boolean = false,
    val hasUnseenBluetooth: Boolean = false,
    val showBluetoothTab: Boolean = false,
    val peekCounts: HubPeekCounts = HubPeekCounts(),
    val appSummaries: List<HubAppSummary> = emptyList(),
    val upcomingEvents: List<HubCalendarEvent> = emptyList(),
    val activeFilter: HubFilter = HubFilter.All,
    val searchQuery: String = "",
    val searchHighlights: Map<String, HubRowHighlight> = emptyMap(),
    val listenerConnected: Boolean = false,
    val listenerGranted: Boolean = false,
    val missingPermissions: List<String> = emptyList(),
    val calendarEnabled: Boolean = true,
)
