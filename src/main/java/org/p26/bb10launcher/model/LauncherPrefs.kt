/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.UserManager
import android.provider.Settings
import android.util.Log

class LauncherPrefs(context: Context) {

    private val appContext = context.applicationContext
    private val prefsLock = Any()

    @Volatile
    private var unlockedPrefs: SharedPreferences? = null
    private val registeredListeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

    private fun isUserUnlocked(): Boolean {
        return try {
            appContext.getSystemService(UserManager::class.java)?.isUserUnlocked != false
        } catch (_: Exception) {
            false
        }
    }

    private fun getPrefsOrNull(): SharedPreferences? {
        unlockedPrefs?.let { return it }
        if (!isUserUnlocked()) return null
        synchronized(prefsLock) {
            unlockedPrefs?.let { return it }
            return try {
                val sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                for (listener in registeredListeners) {
                    sp.registerOnSharedPreferenceChangeListener(listener)
                }
                unlockedPrefs = sp
                sp
            } catch (e: IllegalStateException) {
                Log.w(TAG, "CE SharedPreferences unavailable before user unlock", e)
                null
            }
        }
    }

    /**
     * Ensures credential-encrypted [SharedPreferences] is initialized and any listeners registered
     * during Direct Boot are attached as soon as `ACTION_USER_UNLOCKED` fires.
     */
    fun onUserUnlocked() {
        getPrefsOrNull()
    }

    var gridSpec: GridSpec
        get() = GridSpec.fromKey(getPrefsOrNull()?.getString(KEY_GRID_SPEC, "5x4"))
        set(value) {
            getPrefsOrNull()?.edit()?.putString(KEY_GRID_SPEC, value.toKey())?.apply()
        }

    /**
     * Package name of the active third-party Icon Pack, or `null` for System Default.
     * Pure read (`Settings.Secure` `"bb10_icon_pack"` first, `SharedPreferences` fallback);
     * setter writes `Settings.Secure` BEFORE `SharedPreferences` so synchronous
     * `OnSharedPreferenceChangeListener` callbacks never observe a stale `Settings.Secure` value.
     */
    var iconPackPackage: String?
        get() {
            val secureVal = try {
                Settings.Secure.getString(appContext.contentResolver, SECURE_KEY_ICON_PACK)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read $SECURE_KEY_ICON_PACK", e)
                null
            }
            if (secureVal != null) {
                return secureVal.trim().takeIf { it.isNotEmpty() }
            }
            return getPrefsOrNull()?.getString(KEY_ICON_PACK, "")?.trim()?.takeIf { it.isNotEmpty() }
        }
        set(value) {
            val normalized = value?.trim().orEmpty()
            writeSecureIconPackSetting(normalized)
            mirrorIconPackToLocalPrefs(normalized)
        }

    fun mirrorIconPackToLocalPrefs(normalizedPkg: String) {
        val sp = getPrefsOrNull() ?: return
        if (sp.getString(KEY_ICON_PACK, null) != normalizedPkg) {
            sp.edit().putString(KEY_ICON_PACK, normalizedPkg).apply()
        }
    }

    private fun writeSecureIconPackSetting(normalizedPkg: String) {
        try {
            val current = Settings.Secure.getString(appContext.contentResolver, SECURE_KEY_ICON_PACK)
            if (current != normalizedPkg) {
                Settings.Secure.putString(
                    appContext.contentResolver,
                    SECURE_KEY_ICON_PACK,
                    normalizedPkg,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write $SECURE_KEY_ICON_PACK=$normalizedPkg", e)
        }
    }

    var showWallpaperWhenEmpty: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_SHOW_WALLPAPER_WHEN_EMPTY, true) ?: true
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_SHOW_WALLPAPER_WHEN_EMPTY, value)?.apply()
        }

    fun isBB10UiEnabled(): Boolean {
        val raw = try {
            Settings.Secure.getInt(appContext.contentResolver, SECURE_KEY_BB10_UI_ENABLED, -1)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read $SECURE_KEY_BB10_UI_ENABLED", e)
            -1
        }
        return when (raw) {
            1 -> true
            0 -> false
            else -> isBB10DefaultHome()
        }
    }

    fun setBB10UiEnabled(enabled: Boolean) {
        try {
            Settings.Secure.putInt(
                appContext.contentResolver,
                SECURE_KEY_BB10_UI_ENABLED,
                if (enabled) 1 else 0,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write $SECURE_KEY_BB10_UI_ENABLED=$enabled", e)
        }
    }

    private fun isBB10DefaultHome(): Boolean {
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
            }
            val resolved = appContext.packageManager.resolveActivity(
                homeIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
            resolved?.activityInfo?.packageName == appContext.packageName
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve default HOME activity", e)
            false
        }
    }

    /** Null or blank means default system Phone dialer. Stores AppEntry.key (`component#serial`). */
    var leftShortcutComponent: String?
        get() = getPrefsOrNull()?.getString(KEY_LEFT_SHORTCUT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            getPrefsOrNull()?.edit()?.putString(KEY_LEFT_SHORTCUT, value)?.apply()
        }

    /** Null or blank means default system Camera. Stores AppEntry.key (`component#serial`). */
    var rightShortcutComponent: String?
        get() = getPrefsOrNull()?.getString(KEY_RIGHT_SHORTCUT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            getPrefsOrNull()?.edit()?.putString(KEY_RIGHT_SHORTCUT, value)?.apply()
        }

    var hiddenAppKeys: Set<String>
        @Synchronized get() = getPrefsOrNull()?.getStringSet(KEY_HIDDEN_APPS, emptySet())?.toSet() ?: emptySet()
        @Synchronized set(value) {
            getPrefsOrNull()?.edit()?.putStringSet(KEY_HIDDEN_APPS, value.toSet())?.apply()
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
        @Synchronized get() = getPrefsOrNull()?.getStringSet(KEY_LOCKED_TASKS, emptySet())?.toSet() ?: emptySet()
        @Synchronized set(value) {
            getPrefsOrNull()?.edit()?.putStringSet(KEY_LOCKED_TASKS, value.toSet())?.apply()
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
        get() = (getPrefsOrNull()?.getInt(KEY_HUB_RETENTION_DAYS, 7) ?: 7).coerceIn(1, 30)
        set(value) {
            getPrefsOrNull()?.edit()?.putInt(KEY_HUB_RETENTION_DAYS, value.coerceIn(1, 30))?.apply()
        }

    var hubClearedBeforeMs: Long
        get() = (getPrefsOrNull()?.getLong(KEY_HUB_CLEARED_BEFORE_MS, 0L) ?: 0L).coerceAtLeast(0L)
        set(value) {
            getPrefsOrNull()?.edit()?.putLong(KEY_HUB_CLEARED_BEFORE_MS, value.coerceAtLeast(0L))?.apply()
        }

    var hubIncludeSms: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_INCLUDE_SMS, true) ?: true
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_INCLUDE_SMS, value)?.apply()
        }

    var hubIncludeCalls: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_INCLUDE_CALLS, true) ?: true
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_INCLUDE_CALLS, value)?.apply()
        }

    var hubIncludeCalendar: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_INCLUDE_CALENDAR, true) ?: true
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_INCLUDE_CALENDAR, value)?.apply()
        }

    var hubMutedPackages: Set<String>
        @Synchronized get() = getPrefsOrNull()?.getStringSet(KEY_HUB_MUTED_PACKAGES, emptySet())?.toSet() ?: emptySet()
        @Synchronized set(value) {
            getPrefsOrNull()?.edit()?.putStringSet(KEY_HUB_MUTED_PACKAGES, value.toSet())?.apply()
        }

    @Synchronized
    fun addHubMutedPackage(packageName: String) {
        hubMutedPackages = hubMutedPackages + packageName
    }

    @Synchronized
    fun removeHubMutedPackage(packageName: String) {
        hubMutedPackages = hubMutedPackages - packageName
    }

    /**
     * Profile-qualified package keys (`"packageName#userId"`) of uninstalled apps whose legacy Hub
     * items the user explicitly chose to keep (`保留`).
     */
    var keptUninstalledHubPackages: Set<String>
        @Synchronized get() = getPrefsOrNull()
            ?.getStringSet(KEY_HUB_KEPT_UNINSTALLED_PACKAGES, emptySet())
            ?.toSet()
            ?: emptySet()
        @Synchronized set(value) {
            getPrefsOrNull()?.edit()?.putStringSet(KEY_HUB_KEPT_UNINSTALLED_PACKAGES, value.toSet())?.apply()
        }

    @Synchronized
    fun addKeptUninstalledHubPackage(packageName: String, userId: Int) {
        val clean = packageName.trim()
        if (clean.isEmpty()) return
        keptUninstalledHubPackages = keptUninstalledHubPackages + makeHubPackageUserKey(clean, userId)
    }

    @Synchronized
    fun addKeptUninstalledHubPackage(packageUserKey: String) {
        val clean = packageUserKey.trim()
        if (clean.isEmpty()) return
        keptUninstalledHubPackages = keptUninstalledHubPackages + clean
    }

    @Synchronized
    fun removeKeptUninstalledHubPackage(packageName: String, userId: Int) {
        val clean = packageName.trim()
        if (clean.isEmpty()) return
        keptUninstalledHubPackages = keptUninstalledHubPackages - makeHubPackageUserKey(clean, userId)
    }

    @Synchronized
    fun removeKeptUninstalledHubPackage(packageUserKey: String) {
        val clean = packageUserKey.trim()
        if (clean.isEmpty()) return
        keptUninstalledHubPackages = keptUninstalledHubPackages - clean
    }

    /** BB10 Hub Display & Actions: collapse multi-message conversations into a single row with count pill. */
    var hubConversationView: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_CONVERSATION_VIEW, true) ?: true
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_CONVERSATION_VIEW, value)?.apply()
        }

    /** BB10 Hub Display & Actions: body preview line count (0..3, default 1). */
    var hubPreviewLines: Int
        get() = (getPrefsOrNull()?.getInt(KEY_HUB_PREVIEW_LINES, 1) ?: 1).coerceIn(0, 3)
        set(value) {
            getPrefsOrNull()?.edit()?.putInt(KEY_HUB_PREVIEW_LINES, value.coerceIn(0, 3))?.apply()
        }

    /** BB10 Hub Display & Actions: show sender name above subject/preview (`true` = Sender First, `false` = Subject First). */
    var hubSenderFirst: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_SENDER_FIRST, true) ?: true
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_SENDER_FIRST, value)?.apply()
        }

    /** BB10 Hub Display & Actions: hide outgoing/self-sent items from unified timeline. */
    var hubHideSent: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_HIDE_SENT, false) ?: false
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_HIDE_SENT, value)?.apply()
        }

    /** BB10 Hub Display & Actions: hide already-read filed/archived messages from unified timeline. */
    var hubHideFiled: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_HIDE_FILED, false) ?: false
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_HIDE_FILED, value)?.apply()
        }

    /** BB10 Hub Display & Actions: return Hub filter/scroll to default All view after screen-off idle. */
    var hubReturnDefaultOnIdle: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_RETURN_DEFAULT_ON_IDLE, false) ?: false
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_RETURN_DEFAULT_ON_IDLE, value)?.apply()
        }

    /** BB10 Hub Pinch-to-Filter target mode: `"UNREAD"`, `"FLAGGED"`, `"PRIORITY"`, or `"SENT"`. */
    var hubPinchFilterMode: String
        get() {
            val raw = getPrefsOrNull()?.getString(KEY_HUB_PINCH_FILTER_MODE, PINCH_MODE_UNREAD)
                ?.trim()?.uppercase()
            return if (raw in VALID_PINCH_MODES) raw!! else PINCH_MODE_UNREAD
        }
        set(value) {
            val normalized = value.trim().uppercase().let {
                if (it in VALID_PINCH_MODES) it else PINCH_MODE_UNREAD
            }
            getPrefsOrNull()?.edit()?.putString(KEY_HUB_PINCH_FILTER_MODE, normalized)?.apply()
        }

    /** BB10 Hub Level 1 Priority Alerts: allow DND-bypassing alerts for Priority Hub senders. */
    var hubLevel1AlertsEnabled: Boolean
        get() = getPrefsOrNull()?.getBoolean(KEY_HUB_LEVEL1_ALERTS_ENABLED, true) ?: true
        set(value) {
            getPrefsOrNull()?.edit()?.putBoolean(KEY_HUB_LEVEL1_ALERTS_ENABLED, value)?.apply()
        }

    /** Zinwa P26 physical 7-color GPIO notification LED color ARGB (default classic BlackBerry Red `#FFFF0000`). */
    var hubLedColorHex: Int
        get() = getPrefsOrNull()?.getInt(KEY_HUB_LED_COLOR_HEX, DEFAULT_HUB_LED_COLOR_HEX)
            ?: DEFAULT_HUB_LED_COLOR_HEX
        set(value) {
            getPrefsOrNull()?.edit()?.putInt(KEY_HUB_LED_COLOR_HEX, value or 0xFF000000.toInt())?.apply()
        }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        val sp = getPrefsOrNull()
        synchronized(prefsLock) {
            registeredListeners.add(listener)
            (unlockedPrefs ?: sp)?.registerOnSharedPreferenceChangeListener(listener)
        }
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(prefsLock) {
            registeredListeners.remove(listener)
            unlockedPrefs?.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    companion object {
        private const val TAG = "LauncherPrefs"
        private const val PREFS_NAME = "bb10_launcher_prefs"
        const val KEY_GRID_SPEC = "grid_spec"
        const val KEY_ICON_PACK = "icon_pack_package"
        const val SECURE_KEY_ICON_PACK = "bb10_icon_pack"
        const val KEY_SHOW_WALLPAPER_WHEN_EMPTY = "show_wallpaper_when_empty"
        const val SECURE_KEY_BB10_UI_ENABLED = "bb10_ui_enabled"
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
        const val KEY_HUB_KEPT_UNINSTALLED_PACKAGES = "hub_kept_uninstalled_packages"
        const val KEY_HUB_CONVERSATION_VIEW = "hub_conversation_view"
        const val KEY_HUB_PREVIEW_LINES = "hub_preview_lines"
        const val KEY_HUB_SENDER_FIRST = "hub_sender_first"
        const val KEY_HUB_HIDE_SENT = "hub_hide_sent"
        const val KEY_HUB_HIDE_FILED = "hub_hide_filed"
        const val KEY_HUB_RETURN_DEFAULT_ON_IDLE = "hub_return_default_on_idle"
        const val KEY_HUB_PINCH_FILTER_MODE = "hub_pinch_filter_mode"
        const val KEY_HUB_LEVEL1_ALERTS_ENABLED = "hub_level1_alerts_enabled"
        const val KEY_HUB_LED_COLOR_HEX = "hub_led_color_hex"

        const val PINCH_MODE_UNREAD = "UNREAD"
        const val PINCH_MODE_FLAGGED = "FLAGGED"
        const val PINCH_MODE_PRIORITY = "PRIORITY"
        const val PINCH_MODE_SENT = "SENT"
        const val DEFAULT_HUB_LED_COLOR_HEX: Int = 0xFFFF0000.toInt()

        val VALID_PINCH_MODES = setOf(
            PINCH_MODE_UNREAD,
            PINCH_MODE_FLAGGED,
            PINCH_MODE_PRIORITY,
            PINCH_MODE_SENT,
        )

        fun makeTaskLockKey(packageName: String, userId: Int): String = "$packageName#$userId"

        fun makeHubPackageUserKey(packageName: String, userId: Int): String = "${packageName.trim()}#$userId"
    }
}
