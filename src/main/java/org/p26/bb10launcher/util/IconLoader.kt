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
import android.util.LruCache
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.LauncherItem

/**
 * Renders crisp BB10 10.3 style rounded-square app icons (avoiding thick forced circle masks
 * on AdaptiveIconDrawables) and composite 2x2 frosted folder previews.
 */
class IconLoader(private val context: Context) {

    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    private val densityDpi = context.resources.displayMetrics.densityDpi
    private val iconPx = context.resources.getDimensionPixelSize(R.dimen.bb10_icon_size)
    private val cornerRadiusPx = context.resources.getDimension(R.dimen.bb10_icon_corner_radius)

    private val appIconCache = object : LruCache<String, Bitmap>(160) {}

    fun getAppIcon(entry: AppEntry): Bitmap {
        appIconCache.get(entry.key)?.let { return it }

        val info: LauncherActivityInfo? = try {
            launcherApps.getActivityList(entry.packageName, entry.userHandle)
                .firstOrNull { it.componentName == entry.componentName }
        } catch (_: Exception) {
            null
        }

        val rawDrawable: Drawable = info?.getBadgedIcon(densityDpi)
            ?: try {
                context.packageManager.getActivityIcon(entry.componentName)
            } catch (_: Exception) {
                ContextCompat.getDrawable(context, R.drawable.ic_launcher_bb10)!!
            }

        val rendered = renderBB10Icon(rawDrawable, iconPx)
        appIconCache.put(entry.key, rendered)
        return rendered
    }

    fun getPackageIcon(packageName: String, userId: Int): Bitmap {
        val cacheKey = "$packageName#@pkg#$userId"
        appIconCache.get(cacheKey)?.let { return it }

        val userHandle = android.os.UserHandle.of(userId)
        val rawDrawable: Drawable = try {
            val activities = launcherApps.getActivityList(packageName, userHandle)
            activities.firstOrNull()?.getBadgedIcon(densityDpi)
                ?: context.packageManager.getApplicationIcon(packageName)
        } catch (_: Exception) {
            ContextCompat.getDrawable(context, R.drawable.ic_launcher_bb10)!!
        }

        val rendered = renderBB10Icon(rawDrawable, iconPx)
        appIconCache.put(cacheKey, rendered)
        return rendered
    }

    fun createFolderPreview(folder: LauncherItem.FolderItem): Bitmap {
        val size = iconPx
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // Frosted rounded-square BB10 folder tile background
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

        // Draw up to 4 mini app icons in a crisp 2x2 layout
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
            if (key.startsWith("$packageName/")) {
                appIconCache.remove(key)
            }
        }
    }

    fun clearCache() {
        appIconCache.evictAll()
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

            // Expand layer bounds to compensate for AdaptiveIconDrawable's built-in 1/6 inset
            // so the artwork fills the BB10 rounded square cleanly without harsh cropping.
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
