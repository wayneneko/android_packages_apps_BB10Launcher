/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.util

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.MediaStore
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Toast
import android.window.SplashScreen
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry

object SystemActions {

    fun launchApp(
        context: Context,
        entry: AppEntry,
        sourceView: View? = null,
        useCustomExpandTransition: Boolean = false,
        showFailureToast: Boolean = true,
    ): Boolean {
        return try {
            // Use applicationContext so LauncherApps.startMainActivity passes a null resultTo token;
            // passing an Activity token with FLAG_ACTIVITY_NEW_TASK causes ActivityStarter to send
            // an immediate RESULT_CANCELED bounce back to LauncherActivity (triggering onResume()
            // ~10ms after launch and prematurely clearing our full-screen black holding overlay).
            val launcherApps = context.applicationContext.getSystemService(LauncherApps::class.java)
            val opts = if (useCustomExpandTransition) {
                makeCustomTaskTransitionBundle(context)
            } else {
                makeRevealBundle(sourceView)
            }
            launcherApps.startMainActivity(entry.componentName, entry.userHandle, null, opts)
            true
        } catch (_: Exception) {
            if (showFailureToast) {
                Toast.makeText(context, R.string.toast_cannot_launch, Toast.LENGTH_SHORT).show()
            }
            false
        }
    }

    /**
     * Builds a cross-task `ANIM_CUSTOM` transition bundle (`mOverrideTaskTransition = true`)
     * with `SPLASH_SCREEN_STYLE_SOLID_COLOR` so WindowManager suppresses redundant Android
     * SplashScreen starting windows on cold launch (letting our expanded full-screen pure-black
     * Active Frame overlay hold cleanly until the app's real first frame draws) and crossfades
     * directly into the live app UI.
     */
    fun makeCustomTaskTransitionBundle(context: Context): Bundle? {
        return try {
            ActivityOptions.makeCustomTaskAnimation(
                context,
                R.anim.bb10_card_launch_enter,
                R.anim.bb10_card_launch_exit_hold,
                null,
                null,
                null,
            ).apply {
                setSplashScreenStyle(SplashScreen.SPLASH_SCREEN_STYLE_SOLID_COLOR)
            }.toBundle()
        } catch (_: Exception) {
            ActivityOptions.makeCustomAnimation(
                context,
                R.anim.bb10_card_launch_enter,
                R.anim.bb10_card_launch_exit_hold,
            ).apply {
                setSplashScreenStyle(SplashScreen.SPLASH_SCREEN_STYLE_SOLID_COLOR)
            }.toBundle()
        }
    }

    fun resolveShortcutEntry(shortcutKeyOrComponent: String?, allApps: List<AppEntry>): AppEntry? {
        if (shortcutKeyOrComponent.isNullOrBlank()) return null
        allApps.firstOrNull { it.key == shortcutKeyOrComponent }?.let { return it }
        val cn = ComponentName.unflattenFromString(shortcutKeyOrComponent.substringBefore('#'))
            ?: return null
        return allApps.firstOrNull { it.componentName == cn }
    }

    fun resolveDefaultIntentEntry(
        context: Context,
        intent: Intent,
        allApps: List<AppEntry>,
    ): AppEntry? {
        val resolved = try {
            context.packageManager.resolveActivity(intent, 0)
        } catch (_: Exception) {
            null
        } ?: return null
        val pkg = resolved.activityInfo?.packageName ?: return null
        val cls = resolved.activityInfo?.name
        if (!cls.isNullOrBlank()) {
            allApps.firstOrNull {
                it.componentName.packageName == pkg && it.componentName.className == cls
            }?.let { return it }
        }
        return allApps.firstOrNull { it.packageName == pkg }
    }

    fun launchShortcutOrFallback(
        context: Context,
        shortcutKeyOrComponent: String?,
        allApps: List<AppEntry>,
        fallbackIntent: () -> Intent,
        sourceView: View? = null,
    ) {
        val opts = makeRevealBundle(sourceView)
        val matchedEntry = resolveShortcutEntry(shortcutKeyOrComponent, allApps)
        if (matchedEntry != null) {
            try {
                val launcherApps = context.getSystemService(LauncherApps::class.java)
                launcherApps.startMainActivity(
                    matchedEntry.componentName,
                    matchedEntry.userHandle,
                    null,
                    opts,
                )
                return
            } catch (_: Exception) {
                // Fall through to system default intent
            }
        } else if (!shortcutKeyOrComponent.isNullOrBlank()) {
            val cn = ComponentName.unflattenFromString(shortcutKeyOrComponent.substringBefore('#'))
            if (cn != null) {
                try {
                    val launcherApps = context.getSystemService(LauncherApps::class.java)
                    launcherApps.startMainActivity(cn, Process.myUserHandle(), null, opts)
                    return
                } catch (_: Exception) {
                    // Fall through
                }
            }
        }

        try {
            val intent = fallbackIntent().apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent, opts)
        } catch (_: Exception) {
            Toast.makeText(context, R.string.toast_cannot_launch, Toast.LENGTH_SHORT).show()
        }
    }

    fun launchDefaultPhone(
        context: Context,
        customShortcut: String?,
        allApps: List<AppEntry>,
        sourceView: View? = null,
    ) {
        launchShortcutOrFallback(
            context = context,
            shortcutKeyOrComponent = customShortcut,
            allApps = allApps,
            fallbackIntent = { Intent(Intent.ACTION_DIAL) },
            sourceView = sourceView,
        )
    }

    fun launchDefaultCamera(
        context: Context,
        customShortcut: String?,
        allApps: List<AppEntry>,
        sourceView: View? = null,
    ) {
        launchShortcutOrFallback(
            context = context,
            shortcutKeyOrComponent = customShortcut,
            allApps = allApps,
            fallbackIntent = { Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA) },
            sourceView = sourceView,
        )
    }

    fun openAppInfo(context: Context, entry: AppEntry) {
        try {
            val launcherApps = context.getSystemService(LauncherApps::class.java)
            launcherApps.startAppDetailsActivity(entry.componentName, entry.userHandle, null, null)
        } catch (_: Exception) {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", entry.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun requestUninstall(context: Context, entry: AppEntry) {
        try {
            val intent = Intent(Intent.ACTION_DELETE).apply {
                data = Uri.fromParts("package", entry.packageName, null)
                putExtra(Intent.EXTRA_USER, entry.userHandle)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            openAppInfo(context, entry)
        }
    }

    fun openWallpaperPicker(context: Context) {
        val intent = Intent(Intent.ACTION_SET_WALLPAPER).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(
                Intent.createChooser(intent, context.getString(R.string.menu_change_wallpaper)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        } catch (_: Exception) {
            // Ignore if no picker exists
        }
    }

    fun openDefaultHomeSettings(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_HOME_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        }
    }

    fun openNotificationListenerSettings(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        }
    }

    fun hapticClick(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    fun hapticLongPress(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun makeRevealBundle(sourceView: View?) =
        if (sourceView != null && sourceView.width > 0 && sourceView.height > 0) {
            ActivityOptions.makeClipRevealAnimation(
                sourceView,
                0,
                0,
                sourceView.width,
                sourceView.height,
            ).toBundle()
        } else {
            null
        }
}
