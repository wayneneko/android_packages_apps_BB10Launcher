/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.util

import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Process
import android.os.UserHandle
import android.util.LruCache
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.LauncherItem
import kotlin.math.roundToInt

/**
 * Thread-safe renderer for crisp BB10 10.3 rounded-square app icons, third-party ADW/Nova Icon
 * Packs ([IconPackManager]), and 2x2 frosted folder tiles.
 *
 * HWUI / GPU texture invariants:
 * - Every source [Drawable] (including child layers of [AdaptiveIconDrawable]) is `.mutate()`d
 *   under [renderLock] before bounds/draw mutations so concurrent Main + IO callers never corrupt
 *   shared `ConstantState`.
 * - Adaptive icons use [BitmapShader] + `ANTI_ALIAS_FLAG` `drawRoundRect` for true anti-aliased
 *   rounded-square corners instead of jagged 1-bit software `Canvas.clipPath`; custom-shaped
 *   non-adaptive icon pack drawables preserve their silhouette inside `[0..size, 0..size]`.
 * - Icon dimensions are aligned to 4-pixel boundaries (e.g. `136x136` with 32-byte-aligned row
 *   stride at `416dpi` instead of odd `135x135` / `540`-byte stride) for clean Mali-G57 / MediaTek
 *   `MEOW` EGL DMA texture uploads and 2x2 folder sub-cell sampling.
 * - All cached app and folder bitmaps are finalized as **immutable `Bitmap.Config.ARGB_8888`**
 *   without background-thread `Bitmap.prepareToDraw()` calls (which execute `PinAsTexture` +
 *   `flushAndSubmit()` on `RenderThread` without binding a window `EGLSurface`, risking corrupted
 *   or evicted textures on surfaceless `EGL_NO_SURFACE` contexts under `ro.hardware.egl=meow`).
 *   Instead, Skia Ganesh uploads each immutable `SkImage` once inside `SkiaOpenGLPipeline::draw()`
 *   with the live window surface bound while remaining 100% compatible with software `Canvas`
 *   compositing in [createFolderPreview].
 */
class IconLoader(private val context: Context) {

    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    private val iconPackManager = IconPackManager(context.applicationContext)
    private val renderLock = Any()

    @Volatile private var densityDpi = context.resources.displayMetrics.densityDpi
    @Volatile private var iconPx = alignIconSizePx(
        context.resources.getDimensionPixelSize(R.dimen.bb10_icon_size),
    )
    @Volatile private var cornerRadiusPx = context.resources.getDimension(R.dimen.bb10_icon_corner_radius)
    @Volatile private var cachedDayOfMonth = IconPackManager.currentDayOfMonth()
    @Volatile private var cacheEpoch: Int = 0

    private val appIconCache = object : LruCache<String, Bitmap>(320) {}
    private val folderPreviewCache = object : LruCache<String, Bitmap>(64) {}

    val activeIconPackPackage: String?
        get() = iconPackManager.activePackage

    /**
     * Switches the active icon pack (`null` or blank = System Default) and clears cached bitmaps
     * if the pack changed or [forceReload] is true.
     */
    fun setIconPack(packageName: String?, forceReload: Boolean = false): Boolean {
        synchronized(renderLock) {
            val changed = iconPackManager.setIconPack(packageName, forceReload)
            cachedDayOfMonth = IconPackManager.currentDayOfMonth()
            if (changed || forceReload) {
                cacheEpoch++
                appIconCache.evictAll()
                folderPreviewCache.evictAll()
            }
            return changed
        }
    }

    /**
     * Clears cached icons if the calendar day-of-month rolled over so dynamic `<calendar>` icons
     * from third-party icon packs update automatically.
     */
    fun checkCalendarDayRollover(): Boolean {
        val today = IconPackManager.currentDayOfMonth()
        if (today == cachedDayOfMonth) return false
        synchronized(renderLock) {
            if (today == cachedDayOfMonth) return false
            cachedDayOfMonth = today
            if (iconPackManager.activePackage != null) {
                cacheEpoch++
                appIconCache.evictAll()
                folderPreviewCache.evictAll()
                return true
            }
            return false
        }
    }

    fun refreshMetricsIfNeeded() {
        val newDpi = context.resources.displayMetrics.densityDpi
        val newIconPx = alignIconSizePx(
            context.resources.getDimensionPixelSize(R.dimen.bb10_icon_size),
        )
        val newCorner = context.resources.getDimension(R.dimen.bb10_icon_corner_radius)
        if (newDpi != densityDpi || newIconPx != iconPx || newCorner != cornerRadiusPx) {
            synchronized(renderLock) {
                densityDpi = newDpi
                iconPx = newIconPx
                cornerRadiusPx = newCorner
                cacheEpoch++
                appIconCache.evictAll()
                folderPreviewCache.evictAll()
            }
        }
    }

    fun getAppIcon(entry: AppEntry): Bitmap {
        appIconCache.get(entry.key)?.let { return it }

        synchronized(renderLock) {
            appIconCache.get(entry.key)?.let { return it }

            val activities: List<LauncherActivityInfo> = try {
                launcherApps.getActivityList(entry.packageName, entry.userHandle)
            } catch (_: Exception) {
                emptyList()
            }
            val info = activities.firstOrNull { it.componentName == entry.componentName }
            // Allow package-level fallback for single-launcher-activity apps whose class name
            // differs across ROM variants, without colliding multi-launcher-icon packages.
            val allowPkgFallback = activities.size <= 1 && entry.packageName != context.packageName

            val rendered = renderThemedOrDefaultLocked(
                componentName = entry.componentName,
                packageName = entry.packageName,
                userHandle = entry.userHandle,
                stableKey = entry.key,
                allowPackageFallback = allowPkgFallback,
                activityInfo = info,
                size = iconPx,
            )
            appIconCache.put(entry.key, rendered)
            return rendered
        }
    }

    fun getPackageIcon(packageName: String, userId: Int): Bitmap {
        val cacheKey = "$packageName#@pkg#$userId"
        appIconCache.get(cacheKey)?.let { return it }

        synchronized(renderLock) {
            appIconCache.get(cacheKey)?.let { return it }

            val userHandle = UserHandle.of(userId)
            val firstActivity: LauncherActivityInfo? = try {
                launcherApps.getActivityList(packageName, userHandle).firstOrNull()
            } catch (_: Exception) {
                null
            }

            val rendered = renderThemedOrDefaultLocked(
                componentName = firstActivity?.componentName,
                packageName = packageName,
                userHandle = userHandle,
                stableKey = cacheKey,
                allowPackageFallback = true,
                activityInfo = firstActivity,
                size = iconPx,
            )
            appIconCache.put(cacheKey, rendered)
            return rendered
        }
    }

    fun createFolderPreview(folder: LauncherItem.FolderItem): Bitmap {
        val previewApps = folder.apps.take(4)
        val startEpoch = cacheEpoch
        val size = iconPx
        val packTag = iconPackManager.activePackage.orEmpty()
        val cacheKey = buildString {
            append(folder.folderId).append('@').append(size).append('@').append(packTag).append(':')
            for (app in previewApps) {
                append(app.entry.key).append('|')
            }
        }
        folderPreviewCache.get(cacheKey)?.let { return it }

        val appBitmaps = previewApps.map { getAppIcon(it.entry) }

        synchronized(renderLock) {
            if (cacheEpoch == startEpoch) {
                folderPreviewCache.get(cacheKey)?.let { return it }
            }

            val mutableBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            mutableBmp.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(mutableBmp)

            val strokeW = context.resources.displayMetrics.density
            val halfStroke = strokeW * 0.5f
            val rect = RectF(halfStroke, halfStroke, size - halfStroke, size - halfStroke)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ContextCompat.getColor(context, R.color.bb10_folder_tile_bg)
                style = Paint.Style.FILL
            }
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ContextCompat.getColor(context, R.color.bb10_folder_tile_stroke)
                style = Paint.Style.STROKE
                strokeWidth = strokeW
            }
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, bgPaint)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)

            val pad = (size * 0.13f).roundToInt()
            val gap = (size * 0.08f).roundToInt()
            val cell = ((size - pad * 2 - gap) / 2).coerceAtLeast(1)
            val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val dst = RectF()

            for (idx in appBitmaps.indices) {
                val col = idx % 2
                val row = idx / 2
                val left = (pad + col * (cell + gap)).toFloat()
                val top = (pad + row * (cell + gap)).toFloat()
                dst.set(left, top, left + cell, top + cell)
                canvas.drawBitmap(appBitmaps[idx], null, dst, iconPaint)
            }
            canvas.setBitmap(null)

            val finalized = finalizeImmutableBitmap(mutableBmp)
            if (cacheEpoch == startEpoch) {
                folderPreviewCache.put(cacheKey, finalized)
            }
            return finalized
        }
    }

    fun evictPackage(packageName: String) {
        synchronized(renderLock) {
            cacheEpoch++
            val snapshot = appIconCache.snapshot()
            for (key in snapshot.keys) {
                if (key.startsWith("$packageName/") || key.startsWith("$packageName#")) {
                    appIconCache.remove(key)
                }
            }
            val folderSnap = folderPreviewCache.snapshot()
            for (key in folderSnap.keys) {
                if (key.contains("$packageName/")) {
                    folderPreviewCache.remove(key)
                }
            }
        }
    }

    fun clearCache() {
        synchronized(renderLock) {
            cacheEpoch++
            appIconCache.evictAll()
            folderPreviewCache.evictAll()
        }
    }

    private fun renderThemedOrDefaultLocked(
        componentName: ComponentName?,
        packageName: String,
        userHandle: UserHandle,
        stableKey: String,
        allowPackageFallback: Boolean,
        activityInfo: LauncherActivityInfo?,
        size: Int,
    ): Bitmap {
        val hasActivePack = iconPackManager.activePackage != null
        val isManagedProfile = userHandle != Process.myUserHandle()

        if (hasActivePack) {
            // 1. Explicit <calendar> or <item> icon from the active third-party icon pack
            val explicitThemed = iconPackManager.resolveExplicitDrawable(
                componentName = componentName,
                packageName = packageName,
                densityDpi = densityDpi,
                dayOfMonth = cachedDayOfMonth,
                allowPackageFallback = allowPackageFallback,
            )
            if (explicitThemed != null) {
                val badgedThemed = if (isManagedProfile) {
                    applyUserBadgeSafely(explicitThemed, userHandle)
                } else {
                    explicitThemed
                }
                try {
                    return renderDrawableToMutableBitmap(
                        drawable = badgedThemed.mutate(),
                        size = size,
                        padFraction = 0.02f,
                    ).let(::finalizeImmutableBitmap)
                } catch (_: Exception) {
                    // Fall through to unthemed fallback if a 3rd-party pack drawable throws on draw
                }
            }

            // 2. Fallback <iconback> / <iconmask> (DST_OUT) / <iconupon> / <scale> compositing
            val unbadgedBase = loadRawAppDrawable(packageName, userHandle, activityInfo, applyUserBadge = false)
            if (unbadgedBase != null) {
                try {
                    val baseMutable = renderDrawableToMutableBitmap(
                        drawable = unbadgedBase.mutate(),
                        size = size,
                        padFraction = 0.04f,
                    )
                    val composited = iconPackManager.compositeUnthemedIcon(
                        baseIconBitmap = baseMutable,
                        stableKey = stableKey,
                        size = size,
                        densityDpi = densityDpi,
                    )
                    baseMutable.recycle()
                    if (composited != null) {
                        val finalMutable = if (isManagedProfile) {
                            val wrapped = BitmapDrawable(context.resources, composited)
                            val badged = applyUserBadgeSafely(wrapped, userHandle)
                            val badgedBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                            badgedBmp.eraseColor(Color.TRANSPARENT)
                            val c = Canvas(badgedBmp)
                            badged.setBounds(0, 0, size, size)
                            badged.draw(c)
                            c.setBitmap(null)
                            composited.recycle()
                            badgedBmp
                        } else {
                            composited
                        }
                        return finalizeImmutableBitmap(finalMutable)
                    }
                } catch (_: Exception) {
                    // Fall back to standard BB10 rounded-square icon
                }
            }
        }

        // 3. System default BB10 10.3 rounded-square rendering
        // Shape the unbadged AdaptiveIconDrawable first so managed-profile LayerDrawable wrappers
        // never bypass BB10 rounded-square corner anti-aliasing.
        val rawUnbadged = loadRawAppDrawable(packageName, userHandle, activityInfo, applyUserBadge = false)
        if (isManagedProfile && rawUnbadged != null) {
            try {
                val baseShaped = renderDrawableToMutableBitmap(rawUnbadged.mutate(), size, padFraction = 0.04f)
                val wrapped = BitmapDrawable(context.resources, baseShaped)
                val badged = applyUserBadgeSafely(wrapped, userHandle)
                val badgedBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                badgedBmp.eraseColor(Color.TRANSPARENT)
                val c = Canvas(badgedBmp)
                badged.setBounds(0, 0, size, size)
                badged.draw(c)
                c.setBitmap(null)
                baseShaped.recycle()
                return finalizeImmutableBitmap(badgedBmp)
            } catch (_: Exception) {
                // Fall back to standard badged path below
            }
        }
        val rawDefault = if (isManagedProfile) {
            loadRawAppDrawable(packageName, userHandle, activityInfo, applyUserBadge = true)
        } else {
            rawUnbadged
        }
        return safeRenderBB10Icon(rawDefault, size)
    }

    private fun loadRawAppDrawable(
        packageName: String,
        userHandle: UserHandle,
        activityInfo: LauncherActivityInfo?,
        applyUserBadge: Boolean,
    ): Drawable? {
        if (activityInfo != null) {
            try {
                val icon = if (applyUserBadge) {
                    activityInfo.getBadgedIcon(densityDpi)
                } else {
                    activityInfo.getIcon(densityDpi)
                }
                if (icon != null) return icon.mutate()
            } catch (_: Exception) {
            }
        }
        return try {
            val appInfo = launcherApps.getApplicationInfo(packageName, 0, userHandle)
            val baseIcon = context.packageManager.getApplicationIcon(appInfo).mutate()
            if (applyUserBadge && userHandle != Process.myUserHandle()) {
                applyUserBadgeSafely(baseIcon, userHandle)
            } else {
                baseIcon
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun applyUserBadgeSafely(drawable: Drawable, userHandle: UserHandle): Drawable {
        return try {
            context.packageManager.getUserBadgedIcon(drawable.mutate(), userHandle).mutate()
        } catch (_: Exception) {
            drawable
        }
    }

    private fun safeRenderBB10Icon(drawable: Drawable?, size: Int): Bitmap {
        if (drawable != null) {
            try {
                return finalizeImmutableBitmap(
                    renderDrawableToMutableBitmap(drawable.mutate(), size, padFraction = 0.04f),
                )
            } catch (_: Exception) {
                // Fall back to clean built-in icon if 3rd-party drawable throws during draw
            }
        }
        val fallback = ContextCompat.getDrawable(context, R.drawable.ic_launcher_bb10)?.mutate()
        return if (fallback != null) {
            finalizeImmutableBitmap(
                renderDrawableToMutableBitmap(fallback, size, padFraction = 0.04f),
            )
        } else {
            finalizeImmutableBitmap(Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888))
        }
    }

    private fun renderDrawableToMutableBitmap(
        drawable: Drawable,
        size: Int,
        padFraction: Float,
    ): Bitmap {
        if (drawable is AdaptiveIconDrawable) {
            val layerBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            layerBmp.eraseColor(Color.TRANSPARENT)
            val layerCanvas = Canvas(layerBmp)

            val inset = (size * AdaptiveIconDrawable.getExtraInsetFraction()).roundToInt()
            val left = -inset
            val top = -inset
            val right = size + inset
            val bottom = size + inset

            drawable.background?.mutate()?.let { bg ->
                bg.setBounds(left, top, right, bottom)
                bg.draw(layerCanvas)
            }
            drawable.foreground?.mutate()?.let { fg ->
                fg.setBounds(left, top, right, bottom)
                fg.draw(layerCanvas)
            }
            layerCanvas.setBitmap(null)

            val outBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            outBmp.eraseColor(Color.TRANSPARENT)
            val outCanvas = Canvas(outBmp)
            val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                shader = BitmapShader(layerBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            outCanvas.drawRoundRect(
                RectF(0f, 0f, size.toFloat(), size.toFloat()),
                cornerRadiusPx,
                cornerRadiusPx,
                shaderPaint,
            )
            outCanvas.setBitmap(null)
            // Detach BitmapShader before recycling layerBmp so no native SkShader holds a freed pixelRef
            shaderPaint.shader = null
            layerBmp.recycle()
            return outBmp
        }

        val outBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        outBmp.eraseColor(Color.TRANSPARENT)
        val outCanvas = Canvas(outBmp)
        val pad = (size * padFraction).roundToInt().coerceAtLeast(0)
        IconPackManager.fitDrawableBounds(drawable, pad, pad, size - pad, size - pad)
        drawable.draw(outCanvas)
        outCanvas.setBitmap(null)
        return outBmp
    }

    private fun finalizeImmutableBitmap(mutableBitmap: Bitmap): Bitmap {
        val immutable = try {
            mutableBitmap.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Exception) {
            null
        }
        return if (immutable != null) {
            if (immutable !== mutableBitmap) {
                mutableBitmap.recycle()
            }
            immutable
        } else {
            mutableBitmap
        }
    }

    companion object {
        /**
         * Rounds icon pixel dimensions up to a multiple of 4 pixels (`rowBytes` multiple of 16 bytes;
         * at `416dpi`, `52dp = 135px` -> `136px`, `rowBytes = 544` = 32-byte aligned) so GPU texture
         * uploads on Mali-G57 / MediaTek `MEOW` never hit unaligned odd-width row strides.
         */
        fun alignIconSizePx(rawPx: Int): Int {
            val clamped = rawPx.coerceAtLeast(4)
            return (clamped + 3) and -4
        }
    }
}
