/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.util

import android.content.Context
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.UserHandle
import android.util.LruCache
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.LauncherItem

/**
 * Thread-safe renderer for crisp BB10 10.3 rounded-square app icons and 2x2 frosted folder tiles.
 */
class IconLoader(private val context: Context) {

    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    @Volatile private var densityDpi = context.resources.displayMetrics.densityDpi
    @Volatile private var iconPx = context.resources.getDimensionPixelSize(R.dimen.bb10_icon_size)
    @Volatile private var cornerRadiusPx = context.resources.getDimension(R.dimen.bb10_icon_corner_radius)

    private val appIconCache = object : LruCache<String, Bitmap>(180) {}

    fun refreshMetricsIfNeeded() {
        val newDpi = context.resources.displayMetrics.densityDpi
        val newIconPx = context.resources.getDimensionPixelSize(R.dimen.bb10_icon_size)
        val newCorner = context.resources.getDimension(R.dimen.bb10_icon_corner_radius)
        if (newDpi != densityDpi || newIconPx != iconPx || newCorner != cornerRadiusPx) {
            densityDpi = newDpi
            iconPx = newIconPx
            cornerRadiusPx = newCorner
            appIconCache.evictAll()
        }
    }

    fun getAppIcon(entry: AppEntry): Bitmap {
        appIconCache.get(entry.key)?.let { return it }

        val info: LauncherActivityInfo? = try {
            launcherApps.getActivityList(entry.packageName, entry.userHandle)
                .firstOrNull { it.componentName == entry.componentName }
        } catch (_: Exception) {
            null
        }

        val rawDrawable: Drawable? = info?.getBadgedIcon(densityDpi)
            ?: try {
                val appInfo = launcherApps.getApplicationInfo(entry.packageName, 0, entry.userHandle)
                context.packageManager.getUserBadgedIcon(
                    context.packageManager.getApplicationIcon(appInfo),
                    entry.userHandle,
                )
            } catch (_: Exception) {
                null
            }

        val rendered = safeRenderBB10Icon(rawDrawable, iconPx)
        appIconCache.put(entry.key, rendered)
        return rendered
    }

    fun getPackageIcon(packageName: String, userId: Int): Bitmap {
        val cacheKey = "$packageName#@pkg#$userId"
        appIconCache.get(cacheKey)?.let { return it }

        val userHandle = UserHandle.of(userId)
        val rawDrawable: Drawable? = try {
            val activities = launcherApps.getActivityList(packageName, userHandle)
            activities.firstOrNull()?.getBadgedIcon(densityDpi) ?: run {
                val appInfo = launcherApps.getApplicationInfo(packageName, 0, userHandle)
                context.packageManager.getUserBadgedIcon(
                    context.packageManager.getApplicationIcon(appInfo),
                    userHandle,
                )
            }
        } catch (_: Exception) {
            null
        }

        val rendered = safeRenderBB10Icon(rawDrawable, iconPx)
        appIconCache.put(cacheKey, rendered)
        return rendered
    }

    fun createFolderPreview(folder: LauncherItem.FolderItem): Bitmap {
        val size = iconPx
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val rect = RectF(1f, 1f, size - 1f, size - 1f)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.bb10_folder_tile_bg)
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.bb10_folder_tile_stroke)
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density
        }
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, bgPaint)
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)

        val pad = size * 0.13f
        val gap = size * 0.08f
        val cell = (size - pad * 2f - gap) / 2f
        val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val previewApps = folder.apps.take(4)
        for (idx in previewApps.indices) {
            val col = idx % 2
            val row = idx / 2
            val left = pad + col * (cell + gap)
            val top = pad + row * (cell + gap)
            val dst = RectF(left, top, left + cell, top + cell)
            val appBmp = getAppIcon(previewApps[idx].entry)
            canvas.drawBitmap(appBmp, null, dst, iconPaint)
        }
        return bitmap
    }

    fun evictPackage(packageName: String) {
        val snapshot = appIconCache.snapshot()
        for (key in snapshot.keys) {
            if (key.startsWith("$packageName/") || key.startsWith("$packageName#")) {
                appIconCache.remove(key)
            }
        }
    }

    fun clearCache() {
        appIconCache.evictAll()
    }

    private fun safeRenderBB10Icon(drawable: Drawable?, size: Int): Bitmap {
        if (drawable != null) {
            try {
                return renderBB10Icon(drawable.mutate(), size)
            } catch (_: Exception) {
                // Fall back to clean built-in icon if 3rd-party drawable throws during draw
            }
        }
        val fallback = ContextCompat.getDrawable(context, R.drawable.ic_launcher_bb10)!!.mutate()
        return renderBB10Icon(fallback, size)
    }

    private fun renderBB10Icon(drawable: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        if (drawable is AdaptiveIconDrawable) {
            val clipPath = Path().apply {
                addRoundRect(
                    RectF(0f, 0f, size.toFloat(), size.toFloat()),
                    cornerRadiusPx,
                    cornerRadiusPx,
                    Path.Direction.CW,
                )
            }
            val saveCount = canvas.save()
            canvas.clipPath(clipPath)

            val inset = (size * AdaptiveIconDrawable.getExtraInsetFraction()).toInt()
            val left = -inset
            val top = -inset
            val right = size + inset
            val bottom = size + inset

            drawable.background?.let { bg ->
                bg.setBounds(left, top, right, bottom)
                bg.draw(canvas)
            }
            drawable.foreground?.let { fg ->
                fg.setBounds(left, top, right, bottom)
                fg.draw(canvas)
            }
            canvas.restoreToCount(saveCount)
        } else {
            val pad = (size * 0.04f).toInt()
            drawable.setBounds(pad, pad, size - pad, size - pad)
            drawable.draw(canvas)
        }
        return bitmap
    }
}
