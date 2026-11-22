/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.PendingIntent
import android.app.RemoteInput
import androidx.annotation.ColorRes
import org.p26.bb10launcher.R

enum class HubSource {
    NOTIFICATION,
    SMS,
    MMS,
    CALL,
}

/**
 * Authentic BlackBerry 10 Hub left-edge category strip classification.
 */
enum class HubCategory(@param:ColorRes val stripColorRes: Int) {
    EMAIL(R.color.bb10_hub_cat_email),
    MESSAGE(R.color.bb10_hub_cat_message),
    SMS(R.color.bb10_hub_cat_sms),
    MISSED_CALL(R.color.bb10_hub_cat_missed_call),
    CALL(R.color.bb10_hub_cat_call),
    SOCIAL(R.color.bb10_hub_cat_social),
    CALENDAR(R.color.bb10_hub_cat_calendar),
    SYSTEM(R.color.bb10_hub_cat_system),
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
 * Live secondary notification button (e.g., "Mark as read", "Archive") for active notifications.
 */
class HubQuickAction(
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
    val subText: String,
    val timestampMs: Long,
    val category: HubCategory,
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
    val subText: String,
    val timestampMs: Long,
    val isRead: Boolean,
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
 * Active view filter in BlackBerry Hub.
 */
sealed class HubFilter {
    data object All : HubFilter()
    data object Unread : HubFilter()
    data object Notifications : HubFilter()
    data object Sms : HubFilter()
    data object Calls : HubFilter()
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
    val category: HubCategory,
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
    val unreadNotificationCount: Int = 0,
    val unreadSmsCount: Int = 0,
    val unreadCallCount: Int = 0,
    val appSummaries: List<HubAppSummary> = emptyList(),
    val upcomingEvents: List<HubCalendarEvent> = emptyList(),
    val activeFilter: HubFilter = HubFilter.All,
    val listenerConnected: Boolean = false,
    val listenerGranted: Boolean = false,
    val missingPermissions: List<String> = emptyList(),
    val calendarEnabled: Boolean = true,
)
