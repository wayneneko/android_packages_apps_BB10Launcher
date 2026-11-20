/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.content.Context
import android.content.SharedPreferences

class LauncherPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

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

    /** Null or blank means default system Phone dialer. */
    var leftShortcutComponent: String?
        get() = prefs.getString(KEY_LEFT_SHORTCUT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_LEFT_SHORTCUT, value).apply()
        }

    /** Null or blank means default system Camera. */
    var rightShortcutComponent: String?
        get() = prefs.getString(KEY_RIGHT_SHORTCUT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_RIGHT_SHORTCUT, value).apply()
        }

    var hiddenAppKeys: Set<String>
        get() = prefs.getStringSet(KEY_HIDDEN_APPS, emptySet())?.toSet() ?: emptySet()
        set(value) {
            prefs.edit().putStringSet(KEY_HIDDEN_APPS, value.toSet()).apply()
        }

    fun addHiddenApp(appKey: String) {
        hiddenAppKeys = hiddenAppKeys + appKey
    }

    fun removeHiddenApp(appKey: String) {
        hiddenAppKeys = hiddenAppKeys - appKey
    }

    var lockedTaskPackages: Set<String>
        get() = prefs.getStringSet(KEY_LOCKED_TASKS, emptySet())?.toSet() ?: emptySet()
        set(value) {
            prefs.edit().putStringSet(KEY_LOCKED_TASKS, value.toSet()).apply()
        }

    fun toggleLockedTaskPackage(packageName: String): Boolean {
        val current = lockedTaskPackages
        return if (packageName in current) {
            lockedTaskPackages = current - packageName
            false
        } else {
            lockedTaskPackages = current + packageName
            true
        }
    }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        private const val PREFS_NAME = "bb10_launcher_prefs"
        const val KEY_GRID_SPEC = "grid_spec"
        const val KEY_SHOW_WALLPAPER_WHEN_EMPTY = "show_wallpaper_when_empty"
        const val KEY_LEFT_SHORTCUT = "left_shortcut_component"
        const val KEY_RIGHT_SHORTCUT = "right_shortcut_component"
        const val KEY_HIDDEN_APPS = "hidden_app_keys"
        const val KEY_LOCKED_TASKS = "locked_task_packages"
    }
}
