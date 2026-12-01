/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.Log
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.text.Collator
import java.util.Calendar
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Standard ADW / Nova / Lawnchair Icon Pack discovery and `appfilter.xml` rendering engine.
 *
 * Supports:
 * - Discovery across all 10 de-facto Android launcher icon pack intent actions.
 * - Parsing `res/xml/appfilter.xml` with fallback to `assets/appfilter.xml` (and `assets/xml/appfilter.xml`).
 * - Exact `<item component="ComponentInfo{pkg/cls}" drawable="..." />` + package-level fallback map.
 * - Dynamic `<calendar component="ComponentInfo{...}" prefix="..." />` day-of-month (`1..31`) lookup.
 * - Unthemed app icon compositing via `<iconback>`, `<iconmask>` (`PorterDuff.Mode.DST_OUT`),
 *   `<iconupon>`, and `<scale factor="..." />` (`0.1f..1.5f`).
 */
class IconPackManager(private val context: Context) {

    data class IconPackInfo(
        val packageName: String,
        val label: String,
    ) {
        fun loadAppIcon(pm: PackageManager): Drawable? = try {
            val appInfo = pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            appInfo.loadIcon(pm)?.mutate()
        } catch (_: Exception) {
            null
        }
    }

    private class LoadedPack(
        val packageName: String,
        val resources: Resources,
        val componentDrawables: Map<ComponentName, String>,
        val packageFallbackDrawables: Map<String, String>,
        val calendarPrefixes: Map<ComponentName, String>,
        val packageCalendarPrefixes: Map<String, String>,
        val iconBackNames: List<String>,
        val iconMaskName: String?,
        val iconUponName: String?,
        val scaleFactor: Float,
    ) {
        private val effectiveDrawableCache = HashMap<String, String>(64)
        private val resourceIdCache = HashMap<String, Int>(128)
        @Volatile private var computedIsFullTilePack: Boolean? = null

        val hasMaskingRules: Boolean
            get() = iconBackNames.isNotEmpty() || iconMaskName != null || iconUponName != null

        private fun findResourceId(name: String): Int {
            synchronized(resourceIdCache) {
                resourceIdCache[name]?.let { return it }
            }
            var resId = resources.getIdentifier(name, "drawable", packageName)
            if (resId == 0) {
                resId = resources.getIdentifier(name, "mipmap", packageName)
            }
            synchronized(resourceIdCache) {
                resourceIdCache[name] = resId
            }
            return resId
        }

        private fun loadRawDrawable(name: String, densityDpi: Int): Drawable? {
            val resId = findResourceId(name)
            if (resId == 0) return null
            return try {
                resources.getDrawableForDensity(resId, densityDpi, null)?.mutate()
            } catch (_: Exception) {
                try {
                    resources.getDrawable(resId, null)?.mutate()
                } catch (_: Exception) {
                    null
                }
            }
        }

        /**
         * Samples up to [PACK_STYLE_SAMPLE_LIMIT] distinct `<item>` drawables once per pack to
         * distinguish full-bodied tile packs (e.g. `com.dalight.iconpack10` where median coverage
         * is ~`0.80f`) from outline / wireframe / monochrome packs where sparse glyphs are the
         * intentional style across the entire drawer.
         */
        private fun isFullTilePack(densityDpi: Int): Boolean {
            computedIsFullTilePack?.let { return it }
            val coverages = ArrayList<Float>(PACK_STYLE_SAMPLE_LIMIT)
            val seen = HashSet<String>(PACK_STYLE_SAMPLE_LIMIT * 2)
            for (name in componentDrawables.values) {
                if (!seen.add(name)) continue
                val d = loadRawDrawable(name, densityDpi) ?: continue
                val cov = measureAlphaCoverage(d)
                if (cov >= 0f) {
                    coverages.add(cov)
                    if (coverages.size >= PACK_STYLE_SAMPLE_LIMIT) break
                }
            }
            val result = if (coverages.isEmpty()) {
                false
            } else {
                coverages.sort()
                coverages[coverages.size / 2] >= FULL_TILE_MIN_COVERAGE
            }
            computedIsFullTilePack = result
            return result
        }

        /**
         * BB10-oriented Nova/ADW icon packs (e.g. `com.dalight.iconpack10`) often map primary
         * `phone`, `camera`, `hub`, and `search` entries in `appfilter.xml` to bare frameless
         * monochrome dock glyphs while shipping the real full-bodied BB10 rounded-square app
         * icons alongside them as `phone2`, `camera2`, `hub2`, `search2`. Since [BottomBarView]
         * already owns the native Passport monochrome dock icons, upgrade sparse dock-glyph
         * drawables to their full-tile `*2` / `*_alt` / `*_app` counterpart when available, while
         * returning the already-decoded [Drawable] directly to avoid duplicate APK PNG decoding.
         */
        private fun loadFullAppTileDrawable(rawName: String, densityDpi: Int): Drawable? {
            val cachedTarget = synchronized(effectiveDrawableCache) {
                effectiveDrawableCache[rawName]
            }
            if (cachedTarget != null) {
                return loadRawDrawable(cachedTarget, densityDpi)
                    ?: if (cachedTarget != rawName) loadRawDrawable(rawName, densityDpi) else null
            }

            val primaryDrawable = loadRawDrawable(rawName, densityDpi) ?: return null
            if (!isFullTilePack(densityDpi)) {
                synchronized(effectiveDrawableCache) {
                    effectiveDrawableCache[rawName] = rawName
                }
                return primaryDrawable
            }

            val primaryCoverage = measureAlphaCoverage(primaryDrawable)
            if (primaryCoverage < 0f || primaryCoverage >= DOCK_GLYPH_MAX_COVERAGE) {
                synchronized(effectiveDrawableCache) {
                    effectiveDrawableCache[rawName] = rawName
                }
                return primaryDrawable
            }

            val candidates = buildList(6) {
                if (!rawName.last().isDigit()) {
                    add("${rawName}2")
                } else if (rawName.length > 1 && rawName.endsWith("1") && !rawName[rawName.length - 2].isDigit()) {
                    add("${rawName.dropLast(1)}2")
                }
                add("${rawName}_2")
                add("${rawName}_alt")
                add("${rawName}_app")
                add("${rawName}_grid")
            }

            for (candidate in candidates) {
                if (findResourceId(candidate) == 0) continue
                val altDrawable = loadRawDrawable(candidate, densityDpi) ?: continue
                val altCoverage = measureAlphaCoverage(altDrawable)
                if (altCoverage >= FULL_TILE_MIN_COVERAGE &&
                    altCoverage >= primaryCoverage * 1.8f
                ) {
                    synchronized(effectiveDrawableCache) {
                        effectiveDrawableCache[rawName] = candidate
                    }
                    return altDrawable
                }
            }

            synchronized(effectiveDrawableCache) {
                effectiveDrawableCache[rawName] = rawName
            }
            return primaryDrawable
        }

        fun loadDrawable(
            drawableName: String?,
            densityDpi: Int,
            preferFullAppTile: Boolean = false,
        ): Drawable? {
            val rawName = drawableName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (preferFullAppTile) {
                loadFullAppTileDrawable(rawName, densityDpi)
            } else {
                loadRawDrawable(rawName, densityDpi)
            }
        }
    }

    private val packLock = Any()
    @Volatile private var selectedPackage: String? = null
    private var loadedPack: LoadedPack? = null
    private var loadedForPackage: String? = null

    val activePackage: String?
        get() = selectedPackage

    /**
     * Updates the target icon pack package name (`null` or blank = System Default) in O(1) time.
     * Returns `true` if the active icon pack changed or [forceReload] was requested.
     */
    fun setIconPack(packageName: String?, forceReload: Boolean = false): Boolean {
        val normalized = packageName?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(packLock) {
            val changed = selectedPackage != normalized
            if (!changed && !forceReload) {
                return false
            }
            selectedPackage = normalized
            loadedPack = null
            loadedForPackage = null
            return true
        }
    }

    /**
     * Resolves an explicit `<calendar>` or `<item>` [Drawable] for [componentName] if present in
     * the currently active icon pack. When [allowPackageFallback] is true, falls back to the first
     * registered drawable for `componentName.packageName` when exact activity class differs.
     */
    fun resolveExplicitDrawable(
        componentName: ComponentName?,
        packageName: String,
        densityDpi: Int,
        dayOfMonth: Int = currentDayOfMonth(),
        allowPackageFallback: Boolean = true,
    ): Drawable? {
        val pack = ensurePackLoaded() ?: return null
        val safeDay = dayOfMonth.coerceIn(1, 31)

        if (componentName != null) {
            pack.calendarPrefixes[componentName]?.let { prefix ->
                pack.loadDrawable("$prefix$safeDay", densityDpi, preferFullAppTile = false)?.let { return it }
            }
            pack.componentDrawables[componentName]?.let { drawName ->
                pack.loadDrawable(drawName, densityDpi, preferFullAppTile = true)?.let { return it }
            }
        }

        if (allowPackageFallback) {
            pack.packageCalendarPrefixes[packageName]?.let { prefix ->
                pack.loadDrawable("$prefix$safeDay", densityDpi, preferFullAppTile = false)?.let { return it }
            }
            pack.packageFallbackDrawables[packageName]?.let { drawName ->
                pack.loadDrawable(drawName, densityDpi, preferFullAppTile = true)?.let { return it }
            }
        }
        return null
    }

    /**
     * Composites an unthemed app's base icon [Bitmap] (`size x size`) through the active icon
     * pack's `<iconback>`, `<iconmask>` (`DST_OUT`), `<iconupon>`, and `<scale>` rules if defined.
     * Returns `null` if no icon pack is active or the pack defines no masking/backing drawables.
     */
    fun compositeUnthemedIcon(
        baseIconBitmap: Bitmap,
        stableKey: String,
        size: Int,
        densityDpi: Int,
    ): Bitmap? {
        val pack = ensurePackLoaded() ?: return null
        if (!pack.hasMaskingRules || size <= 0) return null

        val backDrawable: Drawable? = if (pack.iconBackNames.isNotEmpty()) {
            val startIdx = (stableKey.hashCode() and 0x7FFFFFFF) % pack.iconBackNames.size
            var chosen: Drawable? = null
            for (offset in pack.iconBackNames.indices) {
                val candidate = pack.iconBackNames[(startIdx + offset) % pack.iconBackNames.size]
                chosen = pack.loadDrawable(candidate, densityDpi)
                if (chosen != null) break
            }
            chosen
        } else {
            null
        }
        val maskDrawable = pack.loadDrawable(pack.iconMaskName, densityDpi)
        val uponDrawable = pack.loadDrawable(pack.iconUponName, densityDpi)

        if (backDrawable == null && maskDrawable == null && uponDrawable == null) {
            return null
        }

        // 1. Render scaled app icon onto an isolated layer so DST_OUT mask only clips the app icon
        val iconLayer = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val iconCanvas = Canvas(iconLayer)
        val scaledSize = (size * pack.scaleFactor).coerceIn(size * 0.1f, size * 1.5f)
        val halfDelta = (size - scaledSize) * 0.5f
        val dstRect = RectF(halfDelta, halfDelta, size - halfDelta, size - halfDelta)
        val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        iconCanvas.drawBitmap(baseIconBitmap, null, dstRect, bitmapPaint)

        if (maskDrawable != null) {
            val maskBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val maskCanvas = Canvas(maskBmp)
            fitDrawableBounds(maskDrawable, 0, 0, size, size)
            maskDrawable.draw(maskCanvas)

            val dstOutPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
            }
            iconCanvas.drawBitmap(maskBmp, 0f, 0f, dstOutPaint)
            maskBmp.recycle()
        }

        if (backDrawable == null && uponDrawable == null) {
            return iconLayer
        }

        // 2. Composite [iconback] -> [masked app icon] -> [iconupon]
        val outBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val outCanvas = Canvas(outBmp)
        if (backDrawable != null) {
            fitDrawableBounds(backDrawable, 0, 0, size, size)
            backDrawable.draw(outCanvas)
        }
        outCanvas.drawBitmap(iconLayer, 0f, 0f, bitmapPaint)
        iconLayer.recycle()
        if (uponDrawable != null) {
            fitDrawableBounds(uponDrawable, 0, 0, size, size)
            uponDrawable.draw(outCanvas)
        }
        return outBmp
    }

    private fun ensurePackLoaded(): LoadedPack? {
        val target = selectedPackage ?: return null
        synchronized(packLock) {
            val currentTarget = selectedPackage ?: return null
            if (loadedForPackage == currentTarget) {
                return loadedPack
            }
            val parsed = loadPackInternal(currentTarget)
            loadedPack = parsed
            loadedForPackage = currentTarget
            return parsed
        }
    }

    private fun loadPackInternal(packPkg: String): LoadedPack? {
        val pm = context.packageManager
        val packRes = try {
            val appInfo = pm.getApplicationInfo(packPkg, PackageManager.ApplicationInfoFlags.of(0L))
            if (!appInfo.enabled) return null
            pm.getResourcesForApplication(appInfo)
        } catch (e: Exception) {
            Log.w(TAG, "Icon pack $packPkg unavailable", e)
            return null
        }

        val componentDrawables = HashMap<ComponentName, String>(1024)
        val packageFallbackDrawables = HashMap<String, String>(512)
        val calendarPrefixes = HashMap<ComponentName, String>(16)
        val packageCalendarPrefixes = HashMap<String, String>(16)
        val iconBacks = ArrayList<String>(8)
        var iconMask: String? = null
        var iconUpon: String? = null
        var scaleFactor = 1.0f

        var xmlResourceParser: android.content.res.XmlResourceParser? = null
        var assetStream: InputStream? = null

        try {
            val parser: XmlPullParser? = run {
                val xmlResId = packRes.getIdentifier("appfilter", "xml", packPkg)
                if (xmlResId != 0) {
                    try {
                        packRes.getXml(xmlResId).also { xmlResourceParser = it }
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
            } ?: run {
                val stream = openAppfilterAsset(packRes)
                if (stream != null) {
                    assetStream = stream
                    val factory = XmlPullParserFactory.newInstance().apply {
                        isNamespaceAware = false
                    }
                    factory.newPullParser().apply {
                        setInput(stream, "UTF-8")
                    }
                } else {
                    null
                }
            }

            if (parser != null) {
                var eventType = parser.eventType
                while (eventType != XmlPullParser.END_DOCUMENT) {
                    if (eventType == XmlPullParser.START_TAG) {
                        try {
                            when (parser.name) {
                                "item" -> {
                                    val compRaw = getAttr(parser, "component")
                                    val drawableName = getAttr(parser, "drawable")?.trim()
                                    val cn = parseComponentInfo(compRaw)
                                    if (cn != null && !drawableName.isNullOrEmpty()) {
                                        componentDrawables[cn] = drawableName
                                        packageFallbackDrawables.putIfAbsent(cn.packageName, drawableName)
                                    }
                                }
                                "calendar" -> {
                                    val compRaw = getAttr(parser, "component")
                                    val prefix = getAttr(parser, "prefix")?.trim()
                                    val cn = parseComponentInfo(compRaw)
                                    if (cn != null && !prefix.isNullOrEmpty()) {
                                        calendarPrefixes[cn] = prefix
                                        packageCalendarPrefixes.putIfAbsent(cn.packageName, prefix)
                                    }
                                }
                                "iconback" -> {
                                    for (i in 0 until parser.attributeCount) {
                                        val attrName = parser.getAttributeName(i).orEmpty()
                                        val value = parser.getAttributeValue(i)?.trim().orEmpty()
                                        if (value.isNotEmpty() && (attrName.startsWith("img") || attrName == "drawable")) {
                                            iconBacks.add(value)
                                        }
                                    }
                                }
                                "iconmask" -> {
                                    if (iconMask == null) {
                                        iconMask = firstDrawableAttr(parser)
                                    }
                                }
                                "iconupon" -> {
                                    if (iconUpon == null) {
                                        iconUpon = firstDrawableAttr(parser)
                                    }
                                }
                                "scale" -> {
                                    val factorStr = getAttr(parser, "factor") ?: firstDrawableAttr(parser)
                                    factorStr?.toFloatOrNull()?.let { f ->
                                        if (f.isFinite() && f > 0f) {
                                            scaleFactor = f.coerceIn(0.1f, 1.5f)
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            // Skip malformed individual tag without aborting entire appfilter.xml
                        }
                    }
                    eventType = parser.next()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error parsing appfilter.xml for $packPkg", e)
        } finally {
            try {
                xmlResourceParser?.close()
            } catch (_: Exception) {
            }
            try {
                assetStream?.close()
            } catch (_: Exception) {
            }
        }

        return LoadedPack(
            packageName = packPkg,
            resources = packRes,
            componentDrawables = componentDrawables,
            packageFallbackDrawables = packageFallbackDrawables,
            calendarPrefixes = calendarPrefixes,
            packageCalendarPrefixes = packageCalendarPrefixes,
            iconBackNames = iconBacks,
            iconMaskName = iconMask,
            iconUponName = iconUpon,
            scaleFactor = scaleFactor,
        )
    }

    private fun openAppfilterAsset(res: Resources): InputStream? {
        for (path in ASSET_CANDIDATES) {
            try {
                return res.assets.open(path)
            } catch (_: Exception) {
                // Try next asset location
            }
        }
        return null
    }

    private fun getAttr(parser: XmlPullParser, name: String): String? {
        parser.getAttributeValue(null, name)?.let { return it }
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i).equals(name, ignoreCase = true)) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    private fun firstDrawableAttr(parser: XmlPullParser): String? {
        for (i in 0 until parser.attributeCount) {
            val v = parser.getAttributeValue(i)?.trim()
            if (!v.isNullOrEmpty()) return v
        }
        return null
    }

    private fun parseComponentInfo(raw: String?): ComponentName? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val inner = if (trimmed.startsWith("ComponentInfo{", ignoreCase = true) && trimmed.endsWith("}")) {
            trimmed.substring("ComponentInfo{".length, trimmed.length - 1).trim()
        } else {
            trimmed
        }
        if ('/' !in inner) return null
        return ComponentName.unflattenFromString(inner)
    }

    companion object {
        private const val TAG = "IconPackManager"
        private const val COVERAGE_SAMPLE_PX = 32
        private const val PACK_STYLE_SAMPLE_LIMIT = 7
        private const val DOCK_GLYPH_MAX_COVERAGE = 0.35f
        private const val FULL_TILE_MIN_COVERAGE = 0.50f

        private val ASSET_CANDIDATES = arrayOf(
            "appfilter.xml",
            "xml/appfilter.xml",
        )

        private fun measureAlphaCoverage(drawable: Drawable): Float {
            if (drawable is BitmapDrawable) {
                val bitmap = drawable.bitmap
                if (bitmap != null && !bitmap.isRecycled && !bitmap.hasAlpha()) {
                    return 1f
                }
            }
            val s = COVERAGE_SAMPLE_PX
            val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            val savedBounds = Rect(drawable.bounds)
            return try {
                val canvas = Canvas(bmp)
                if (drawable is AdaptiveIconDrawable) {
                    val inset = (s * AdaptiveIconDrawable.getExtraInsetFraction()).roundToInt()
                    drawable.background?.let { bg ->
                        val prev = Rect(bg.bounds)
                        bg.setBounds(-inset, -inset, s + inset, s + inset)
                        bg.draw(canvas)
                        bg.bounds = prev
                    }
                    drawable.foreground?.let { fg ->
                        val prev = Rect(fg.bounds)
                        fg.setBounds(-inset, -inset, s + inset, s + inset)
                        fg.draw(canvas)
                        fg.bounds = prev
                    }
                } else {
                    fitDrawableBounds(drawable, 0, 0, s, s)
                    drawable.draw(canvas)
                }
                val pixels = IntArray(s * s)
                bmp.getPixels(pixels, 0, s, 0, 0, s, s)
                var visible = 0
                for (px in pixels) {
                    if ((px ushr 24) > 24) {
                        visible++
                    }
                }
                visible.toFloat() / (s * s).toFloat()
            } catch (_: Exception) {
                -1f
            } finally {
                drawable.bounds = savedBounds
                bmp.recycle()
            }
        }

        val ICON_PACK_INTENT_ACTIONS: List<String> = listOf(
            "org.adw.launcher.THEMES",
            "com.novalauncher.THEME",
            "com.anddoes.launcher.THEME",
            "com.teslacoilsw.launcher.THEME",
            "com.gau.go.launcherex.theme",
            "com.fede.launcher.THEME_ICONPACK",
            "net.oneplus.launcher.icons.ACTION_PICK_ICON",
            "ginlemon.smartlauncher.THEMES",
            "ch.deletescape.lawnchair.ICONPACK",
            "app.lawnchair.icons.THEMED_ICON",
        )

        private val EXCLUDED_PACKAGES = setOf(
            "org.p26.bb10launcher",
            "com.android.launcher3",
        )

        fun currentDayOfMonth(): Int = Calendar.getInstance().get(Calendar.DAY_OF_MONTH).coerceIn(1, 31)

        fun fitDrawableBounds(
            drawable: Drawable,
            boxLeft: Int,
            boxTop: Int,
            boxRight: Int,
            boxBottom: Int,
        ) {
            val boxW = (boxRight - boxLeft).coerceAtLeast(1)
            val boxH = (boxBottom - boxTop).coerceAtLeast(1)
            val iw = drawable.intrinsicWidth
            val ih = drawable.intrinsicHeight
            if (iw > 0 && ih > 0 && iw != ih) {
                val scale = min(boxW.toFloat() / iw.toFloat(), boxH.toFloat() / ih.toFloat())
                val drawW = (iw * scale).roundToInt().coerceIn(1, boxW)
                val drawH = (ih * scale).roundToInt().coerceIn(1, boxH)
                val left = boxLeft + (boxW - drawW) / 2
                val top = boxTop + (boxH - drawH) / 2
                drawable.setBounds(left, top, left + drawW, top + drawH)
            } else {
                drawable.setBounds(boxLeft, boxTop, boxRight, boxBottom)
            }
        }

        fun isPackageInstalledAndEnabled(context: Context, packageName: String?): Boolean {
            val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return try {
                val info = context.packageManager.getApplicationInfo(
                    pkg,
                    PackageManager.ApplicationInfoFlags.of(0L),
                )
                info.enabled
            } catch (_: Exception) {
                false
            }
        }

        fun resolveIconPackLabel(context: Context, packageName: String?): String? {
            val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val pm = context.packageManager
            return try {
                val info = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
                if (!info.enabled) return null
                info.loadLabel(pm).toString().trim().ifEmpty { pkg }
            } catch (_: Exception) {
                null
            }
        }

        fun getInstalledIconPacks(context: Context): List<IconPackInfo> {
            val pm = context.packageManager
            val discovered = LinkedHashMap<String, IconPackInfo>()
            val flags = PackageManager.ResolveInfoFlags.of(0L)

            for (action in ICON_PACK_INTENT_ACTIONS) {
                val matches = try {
                    pm.queryIntentActivities(Intent(action), flags)
                } catch (_: Exception) {
                    emptyList()
                }
                for (resolveInfo in matches) {
                    val appInfo = resolveInfo.activityInfo?.applicationInfo ?: continue
                    val pkg = appInfo.packageName ?: continue
                    if (pkg in EXCLUDED_PACKAGES || !appInfo.enabled || discovered.containsKey(pkg)) {
                        continue
                    }
                    val label = try {
                        appInfo.loadLabel(pm).toString().trim().ifEmpty { pkg }
                    } catch (_: Exception) {
                        pkg
                    }
                    discovered[pkg] = IconPackInfo(packageName = pkg, label = label)
                }
            }

            val collator = Collator.getInstance()
            return discovered.values.sortedWith { a, b ->
                val cmp = collator.compare(a.label, b.label)
                if (cmp != 0) cmp else a.packageName.compareTo(b.packageName)
            }
        }
    }
}
