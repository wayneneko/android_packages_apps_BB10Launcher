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
import android.os.Process
import android.provider.MediaStore
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Toast
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry

object SystemActions {

    fun launchApp(context: Context, entry: AppEntry, sourceView: View? = null) {
        try {
            val launcherApps = context.getSystemService(LauncherApps::class.java)
            val opts = if (sourceView != null) {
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
            launcherApps.startMainActivity(entry.componentName, entry.userHandle, null, opts)
        } catch (_: Exception) {
            Toast.makeText(context, R.string.toast_cannot_launch, Toast.LENGTH_SHORT).show()
        }
    }

    fun launchComponentOrFallback(
        context: Context,
        componentFlattened: String?,
        fallbackIntent: () -> Intent,
        sourceView: View? = null,
    ) {
        if (!componentFlattened.isNullOrBlank()) {
            val cn = ComponentName.unflattenFromString(componentFlattened)
            if (cn != null) {
                try {
                    val launcherApps = context.getSystemService(LauncherApps::class.java)
                    launcherApps.startMainActivity(cn, Process.myUserHandle(), null, null)
                    return
                } catch (_: Exception) {
                    // Fall through to system default intent
                }
            }
        }
        try {
            val intent = fallbackIntent().apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val opts = if (sourceView != null) {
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
            context.startActivity(intent, opts)
        } catch (_: Exception) {
            Toast.makeText(context, R.string.toast_cannot_launch, Toast.LENGTH_SHORT).show()
        }
    }

    fun launchDefaultPhone(context: Context, customComponent: String?, sourceView: View? = null) {
        launchComponentOrFallback(
            context = context,
            componentFlattened = customComponent,
            fallbackIntent = { Intent(Intent.ACTION_DIAL) },
            sourceView = sourceView,
        )
    }

    fun launchDefaultCamera(context: Context, customComponent: String?, sourceView: View? = null) {
        launchComponentOrFallback(
            context = context,
            componentFlattened = customComponent,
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
            context.startActivity(Intent.createChooser(intent, context.getString(R.string.menu_change_wallpaper)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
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

    fun hapticClick(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    fun hapticLongPress(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
}
