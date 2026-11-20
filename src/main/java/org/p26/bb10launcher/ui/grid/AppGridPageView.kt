/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.grid

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.GridPage
import org.p26.bb10launcher.model.GridSpec
import org.p26.bb10launcher.model.LauncherItem
import org.p26.bb10launcher.util.IconLoader
import kotlin.math.abs

/**
 * Renders one flat App Grid page (e.g., 5x4 classic Passport layout) distributing rows and columns
 * evenly across the page area. Supports edit-mode jiggle, long-press-to-drag, and hit-testing for
 * cross-page drop / folder merging.
 */
class AppGridPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    interface InteractionListener {
        fun onAppClicked(entry: AppEntry, sourceView: AppIconView)
        fun onFolderClicked(folder: LauncherItem.FolderItem, sourceView: AppIconView)
        fun onAppEditBadgeClicked(app: LauncherItem.AppItem)
        fun onEnterEditModeAndStartDrag(
            item: LauncherItem,
            gridPageIndex: Int,
            slotIndex: Int,
            sourceView: AppIconView,
            iconBitmap: Bitmap,
            rawX: Float,
            rawY: Float,
        )
        fun onEmptySpaceClicked()
        fun onEmptySpaceLongPressed()
    }

    data class HitResult(
        val slotIndex: Int,
        val targetIconView: AppIconView?,
        val isCenterZone: Boolean,
    )

    private var gridSpec: GridSpec = GridSpec.CLASSIC_5X4
    private var currentPage: GridPage = GridPage(0, emptyList())
    private var isEditMode: Boolean = false
    private var listener: InteractionListener? = null

    private val padH = resources.getDimensionPixelSize(R.dimen.bb10_grid_horizontal_padding)
    private val padTop = resources.getDimensionPixelSize(R.dimen.bb10_grid_top_padding)
    private val padBottom = resources.getDimensionPixelSize(R.dimen.bb10_grid_bottom_padding)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = Handler(Looper.getMainLooper())

    private val iconViews = mutableListOf<AppIconView>()

    init {
        clipChildren = false
        clipToPadding = false
        setPadding(padH, padTop, padH, padBottom)
        isClickable = true
        isLongClickable = true

        setOnClickListener {
            listener?.onEmptySpaceClicked()
        }
        setOnLongClickListener {
            listener?.onEmptySpaceLongPressed()
            true
        }
    }

    fun bind(
        page: GridPage,
        spec: GridSpec,
        iconLoader: IconLoader,
        unreadPackages: Set<String>,
        editMode: Boolean,
        interactionListener: InteractionListener,
    ) {
        currentPage = page
        gridSpec = spec
        isEditMode = editMode
        listener = interactionListener

        removeAllViews()
        iconViews.clear()

        for ((slotIdx, item) in page.items.withIndex()) {
            val bitmap = when (item) {
                is LauncherItem.AppItem -> iconLoader.getAppIcon(item.entry)
                is LauncherItem.FolderItem -> iconLoader.createFolderPreview(item)
            }
            val hasUnread = itemHasUnread(item, unreadPackages)

            val iconView = AppIconView(context)
            iconView.bind(
                item = item,
                iconBitmap = bitmap,
                hasUnread = hasUnread,
                editMode = editMode,
            )

            iconView.onEditBadgeClick = { clicked ->
                if (clicked is LauncherItem.AppItem) {
                    listener?.onAppEditBadgeClicked(clicked)
                }
            }

            attachIconTouchHandling(iconView, item, slotIdx, bitmap)
            iconViews.add(iconView)
            addView(iconView)
        }

        requestLayout()
    }

    fun setEditModeInPlace(enabled: Boolean) {
        if (isEditMode == enabled) return
        isEditMode = enabled
        for (iconView in iconViews) {
            iconView.setEditMode(enabled)
        }
    }

    fun updateUnreadInPlace(unreadKeys: Set<String>) {
        for (iconView in iconViews) {
            val item = iconView.boundItem ?: continue
            iconView.setHasUnread(itemHasUnread(item, unreadKeys))
        }
    }

    private fun itemHasUnread(item: LauncherItem, unreadKeys: Set<String>): Boolean {
        return when (item) {
            is LauncherItem.AppItem -> {
                val badgeKey = "${item.entry.packageName}#${item.entry.userHandle.identifier}"
                badgeKey in unreadKeys || item.entry.packageName in unreadKeys
            }
            is LauncherItem.FolderItem -> item.apps.any { app ->
                val badgeKey = "${app.entry.packageName}#${app.entry.userHandle.identifier}"
                badgeKey in unreadKeys || app.entry.packageName in unreadKeys
            }
        }
    }

    private fun attachIconTouchHandling(
        iconView: AppIconView,
        item: LauncherItem,
        slotIdx: Int,
        iconBitmap: Bitmap,
    ) {
        iconView.setOnClickListener {
            when (item) {
                is LauncherItem.AppItem -> {
                    if (!isEditMode) {
                        listener?.onAppClicked(item.entry, iconView)
                    }
                }
                is LauncherItem.FolderItem -> {
                    listener?.onFolderClicked(item, iconView)
                }
            }
        }

        // Unified touch handler:
        // - Normal mode: holding 360ms enters edit mode & lifts icon for immediate fluid drag
        // - Edit mode: holding 150ms lifts icon for drag while allowing quick horizontal page swipes
        var downX = 0f
        var downY = 0f
        var lastRawX = 0f
        var lastRawY = 0f
        var dragTriggered = false
        var pendingDrag: Runnable? = null

        iconView.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Let clicks on the edit delete badge pass directly to the badge
                    if (isEditMode && iconView.editBadge.visibility == VISIBLE) {
                        val badgeRect = android.graphics.Rect()
                        iconView.editBadge.getHitRect(badgeRect)
                        val slop = (8 * resources.displayMetrics.density).toInt()
                        val bx = event.x - iconView.iconFrame.left
                        val by = event.y - iconView.iconFrame.top
                        if (bx >= badgeRect.left - slop && bx <= badgeRect.right + slop &&
                            by >= badgeRect.top - slop && by <= badgeRect.bottom + slop
                        ) {
                            return@setOnTouchListener false
                        }
                    }

                    downX = event.rawX
                    downY = event.rawY
                    lastRawX = downX
                    lastRawY = downY
                    dragTriggered = false

                    val delayMs = if (isEditMode) EDIT_DRAG_HOLD_MS else LONG_PRESS_DRAG_MS
                    val runnable = Runnable {
                        dragTriggered = true
                        listener?.onEnterEditModeAndStartDrag(
                            item = item,
                            gridPageIndex = currentPage.pageIndex,
                            slotIndex = slotIdx,
                            sourceView = iconView,
                            iconBitmap = iconBitmap,
                            rawX = lastRawX,
                            rawY = lastRawY,
                        )
                    }
                    pendingDrag = runnable
                    handler.postDelayed(runnable, delayMs)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    if (!dragTriggered) {
                        val dx = abs(event.rawX - downX)
                        val dy = abs(event.rawY - downY)
                        if (dx > touchSlop || dy > touchSlop) {
                            pendingDrag?.let { handler.removeCallbacks(it) }
                            pendingDrag = null
                        }
                    }
                    dragTriggered
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pendingDrag?.let { handler.removeCallbacks(it) }
                    pendingDrag = null
                    if (dragTriggered) {
                        dragTriggered = false
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    /**
     * Maps viewport-local coordinates (`0..width`, `0..height`) to a grid cell index and checks
     * whether the pointer is inside the central merge zone of an existing item. Using viewport
     * bounds directly avoids skew while ViewPager2 is mid-scroll between pages.
     */
    fun hitTestViewportCoords(viewportX: Float, viewportY: Float): HitResult {
        val localX = (viewportX - paddingLeft).coerceAtLeast(0f)
        val localY = (viewportY - paddingTop).coerceAtLeast(0f)

        val contentW = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val contentH = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()

        val cellW = contentW / gridSpec.columns
        val cellH = contentH / gridSpec.rows

        val col = (localX / cellW).toInt().coerceIn(0, gridSpec.columns - 1)
        val row = (localY / cellH).toInt().coerceIn(0, gridSpec.rows - 1)
        val rawSlot = row * gridSpec.columns + col

        val relX = (localX - col * cellW) / cellW
        val relY = (localY - row * cellH) / cellH
        val isCenter = relX in 0.20f..0.80f && relY in 0.14f..0.76f

        val existingView = iconViews.getOrNull(rawSlot)
        val clampedSlot = rawSlot.coerceAtMost(currentPage.items.size)
        return HitResult(
            slotIndex = if (existingView != null) rawSlot else clampedSlot,
            targetIconView = existingView,
            isCenterZone = isCenter && existingView != null,
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)

        val contentW = (w - paddingLeft - paddingRight).coerceAtLeast(0)
        val contentH = (h - paddingTop - paddingBottom).coerceAtLeast(0)
        val cellW = contentW / gridSpec.columns.coerceAtLeast(1)
        val cellH = contentH / gridSpec.rows.coerceAtLeast(1)

        val childWSpec = MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY)
        val childHSpec = MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.AT_MOST)
        for (i in 0 until childCount) {
            getChildAt(i).measure(childWSpec, childHSpec)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val contentW = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        val contentH = (b - t - paddingTop - paddingBottom).coerceAtLeast(0)
        val cols = gridSpec.columns.coerceAtLeast(1)
        val rows = gridSpec.rows.coerceAtLeast(1)
        val cellW = contentW / cols
        val cellH = contentH / rows

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val col = i % cols
            val row = i / cols
            val cellLeft = paddingLeft + col * cellW
            val cellTop = paddingTop + row * cellH
            val childH = child.measuredHeight.coerceAtMost(cellH)
            val topOffset = ((cellH - childH) / 2).coerceAtLeast(0)
            child.layout(cellLeft, cellTop + topOffset, cellLeft + cellW, cellTop + topOffset + childH)
        }
    }

    companion object {
        private const val LONG_PRESS_DRAG_MS = 380L
        private const val EDIT_DRAG_HOLD_MS = 160L
    }
}
