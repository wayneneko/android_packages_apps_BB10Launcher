/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.util.Log

class LauncherPrefs(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var gridSpec: GridSpec
        get() = GridSpec.fromKey(prefs.getString(KEY_GRID_SPEC, "5x4"))
        set(value) {
            prefs.edit().putString(KEY_GRID_SPEC, value.toKey()).apply()
        }

    var showWallpaperWhenEmpty: Boolean
        get() = prefs.getBoolean(KEY_SHOW_WALLPAPER_WHEN_EMPTY, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_WALLPAPER_WHEN_EMPTY, value).apply()
        }

    var flowPeekHubEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLOW_PEEK_HUB_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_FLOW_PEEK_HUB_ENABLED, value).apply()
            writeSecureFlowSetting(value)
        }

    fun syncFlowPeekSettingToSecure() {
        writeSecureFlowSetting(flowPeekHubEnabled)
    }

    private fun writeSecureFlowSetting(enabled: Boolean) {
        try {
            Settings.Secure.putInt(
                appContext.contentResolver,
                SECURE_KEY_FLOW_PEEK_HUB,
                if (enabled) 1 else 0,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to sync $SECURE_KEY_FLOW_PEEK_HUB", e)
        }
    }

    /** Null or blank means default system Phone dialer. Stores AppEntry.key (`component#serial`). */
    var leftShortcutComponent: String?
        get() = prefs.getString(KEY_LEFT_SHORTCUT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_LEFT_SHORTCUT, value).apply()
        }

    /** Null or blank means default system Camera. Stores AppEntry.key (`component#serial`). */
    var rightShortcutComponent: String?
        get() = prefs.getString(KEY_RIGHT_SHORTCUT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_RIGHT_SHORTCUT, value).apply()
        }

    var hiddenAppKeys: Set<String>
        @Synchronized get() = prefs.getStringSet(KEY_HIDDEN_APPS, emptySet())?.toSet() ?: emptySet()
        @Synchronized set(value) {
            prefs.edit().putStringSet(KEY_HIDDEN_APPS, value.toSet()).apply()
        }

    @Synchronized
    fun addHiddenApp(appKey: String) {
        hiddenAppKeys = hiddenAppKeys + appKey
    }

    @Synchronized
    fun removeHiddenApp(appKey: String) {
        hiddenAppKeys = hiddenAppKeys - appKey
    }

    var lockedTaskKeys: Set<String>
        @Synchronized get() = prefs.getStringSet(KEY_LOCKED_TASKS, emptySet())?.toSet() ?: emptySet()
        @Synchronized set(value) {
            prefs.edit().putStringSet(KEY_LOCKED_TASKS, value.toSet()).apply()
        }

    @Synchronized
    fun toggleLockedTask(taskLockKey: String): Boolean {
        val current = lockedTaskKeys
        return if (taskLockKey in current) {
            lockedTaskKeys = current - taskLockKey
            false
        } else {
            lockedTaskKeys = current + taskLockKey
            true
        }
    }

    var hubRetentionDays: Int
        get() = prefs.getInt(KEY_HUB_RETENTION_DAYS, 7).coerceIn(1, 30)
        set(value) {
            prefs.edit().putInt(KEY_HUB_RETENTION_DAYS, value.coerceIn(1, 30)).apply()
        }

    var hubClearedBeforeMs: Long
        get() = prefs.getLong(KEY_HUB_CLEARED_BEFORE_MS, 0L).coerceAtLeast(0L)
        set(value) {
            prefs.edit().putLong(KEY_HUB_CLEARED_BEFORE_MS, value.coerceAtLeast(0L)).apply()
        }

    var hubIncludeSms: Boolean
        get() = prefs.getBoolean(KEY_HUB_INCLUDE_SMS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_HUB_INCLUDE_SMS, value).apply()
        }

    var hubIncludeCalls: Boolean
        get() = prefs.getBoolean(KEY_HUB_INCLUDE_CALLS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_HUB_INCLUDE_CALLS, value).apply()
        }

    var hubIncludeCalendar: Boolean
        get() = prefs.getBoolean(KEY_HUB_INCLUDE_CALENDAR, true)
        set(value) {
            prefs.edit().putBoolean(KEY_HUB_INCLUDE_CALENDAR, value).apply()
        }

    var hubMutedPackages: Set<String>
        @Synchronized get() = prefs.getStringSet(KEY_HUB_MUTED_PACKAGES, emptySet())?.toSet() ?: emptySet()
        @Synchronized set(value) {
            prefs.edit().putStringSet(KEY_HUB_MUTED_PACKAGES, value.toSet()).apply()
        }

    @Synchronized
    fun addHubMutedPackage(packageName: String) {
        hubMutedPackages = hubMutedPackages + packageName
    }

    @Synchronized
    fun removeHubMutedPackage(packageName: String) {
        hubMutedPackages = hubMutedPackages - packageName
    }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        private const val TAG = "LauncherPrefs"
        private const val PREFS_NAME = "bb10_launcher_prefs"
        const val KEY_GRID_SPEC = "grid_spec"
        const val KEY_SHOW_WALLPAPER_WHEN_EMPTY = "show_wallpaper_when_empty"
        const val KEY_FLOW_PEEK_HUB_ENABLED = "flow_peek_hub_enabled"
        const val SECURE_KEY_FLOW_PEEK_HUB = "bb10_flow_peek_hub_enabled"
        const val KEY_LEFT_SHORTCUT = "left_shortcut_component"
        const val KEY_RIGHT_SHORTCUT = "right_shortcut_component"
        const val KEY_HIDDEN_APPS = "hidden_app_keys"
        const val KEY_LOCKED_TASKS = "locked_task_packages"
        const val KEY_HUB_RETENTION_DAYS = "hub_retention_days"
        const val KEY_HUB_CLEARED_BEFORE_MS = "hub_cleared_before_ms"
        const val KEY_HUB_INCLUDE_SMS = "hub_include_sms"
        const val KEY_HUB_INCLUDE_CALLS = "hub_include_calls"
        const val KEY_HUB_INCLUDE_CALENDAR = "hub_include_calendar"
        const val KEY_HUB_MUTED_PACKAGES = "hub_muted_packages"

        fun makeTaskLockKey(packageName: String, userId: Int): String = "$packageName#$userId"
    }
}
