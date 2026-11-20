/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.grid

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppRepository
import org.p26.bb10launcher.model.LauncherItem
import org.p26.bb10launcher.ui.pager.BB10PageIndicatorView

/**
 * Coordinates cross-page drag-and-drop for the flat BB10 App Grid:
 * - Floating scaled drag shadow hosted above ViewPager2
 * - Same-page & cross-page slot reordering
 * - Center-hover drop onto another AppItem -> creates a new FolderItem
 * - Center-hover drop onto a FolderItem -> merges AppItem into that folder
 * - Continuous left/right screen edge hover auto-flips App Grid pages & spawns a trailing page
 */
class DragController(
    private val context: Context,
    private val dragLayer: DragLayerLayout,
    private val overlayContainer: FrameLayout,
    private val repository: AppRepository,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun getCurrentPagerPosition(): Int
        fun getTotalPagerCount(): Int
        fun setPagerPosition(position: Int)
        fun getGridPageViewAt(pagerPosition: Int): AppGridPageView?
        fun onTrailingPageCreated(newGridPageIndex: Int)
        fun setPagerUserInputEnabled(enabled: Boolean)
        fun onDragStarted()
        fun onDragEnded()
    }

    private data class DragSession(
        val item: LauncherItem,
        val fromGridPage: Int,
        val fromSlotIndex: Int,
        val sourceView: View,
        val floatingView: ImageView,
        val iconSizePx: Int,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val edgeMarginPx = (44 * context.resources.displayMetrics.density).toInt()
    private val iconPx = context.resources.getDimensionPixelSize(R.dimen.bb10_icon_size)

    private var session: DragSession? = null
    private var hoveredGridPage: Int = -1
    private var hoveredSlotIndex: Int = -1
    private var hoveredIsFolderMerge: Boolean = false
    private var highlightedTargetView: AppIconView? = null
    private var pendingEdgeDirection: Int = 0 // -1 left, +1 right, 0 none
    private var lastLayerX: Float = 0f
    private var lastLayerY: Float = 0f

    val isDragging: Boolean
        get() = session != null

    private val edgeFlipRunnable = object : Runnable {
        override fun run() {
            val dir = pendingEdgeDirection
            if (!isDragging || dir == 0) return

            val currentPagerPos = callbacks.getCurrentPagerPosition()
            var flippedToPagerPos = -1

            if (dir < 0) {
                if (currentPagerPos > BB10PageIndicatorView.PAGE_FIRST_GRID) {
                    flippedToPagerPos = currentPagerPos - 1
                    callbacks.setPagerPosition(flippedToPagerPos)
                    dragLayer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            } else {
                val total = callbacks.getTotalPagerCount()
                if (currentPagerPos + 1 < total) {
                    flippedToPagerPos = currentPagerPos + 1
                    callbacks.setPagerPosition(flippedToPagerPos)
                    dragLayer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                } else {
                    val currentGridIdx = currentPagerPos - BB10PageIndicatorView.PAGE_FIRST_GRID
                    val currentGrid = repository.pages.value.getOrNull(currentGridIdx)
                    val s = session
                    val canSpawn = currentGrid != null &&
                        (currentGrid.items.size > 1 || (s != null && s.fromGridPage != currentGridIdx))
                    if (canSpawn) {
                        val newGridIdx = repository.ensureTrailingDropPage()
                        callbacks.onTrailingPageCreated(newGridIdx)
                        flippedToPagerPos = BB10PageIndicatorView.PAGE_FIRST_GRID + newGridIdx
                        callbacks.setPagerPosition(flippedToPagerPos)
                        dragLayer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
            }

            if (flippedToPagerPos >= BB10PageIndicatorView.PAGE_FIRST_GRID) {
                refreshHoverForPagerPosition(flippedToPagerPos, lastLayerX, lastLayerY)
                // Re-arm timer while user continues holding finger in the edge margin
                if (pendingEdgeDirection != 0) {
                    handler.postDelayed(this, EDGE_FLIP_REPEAT_MS)
                }
            } else {
                pendingEdgeDirection = 0
            }
        }
    }

    fun startDrag(
        item: LauncherItem,
        fromGridPage: Int,
        fromSlotIndex: Int,
        sourceView: View,
        iconBitmap: Bitmap,
        rawX: Float,
        rawY: Float,
    ) {
        if (isDragging) return

        val loc = IntArray(2)
        dragLayer.getLocationOnScreen(loc)
        val localX = rawX - loc[0]
        val localY = rawY - loc[1]
        lastLayerX = localX
        lastLayerY = localY

        val floatingSize = (iconPx * 1.15f).toInt()
        val floatingView = ImageView(context).apply {
            setImageBitmap(iconBitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = 0.92f
            elevation = 16 * context.resources.displayMetrics.density
            layoutParams = FrameLayout.LayoutParams(floatingSize, floatingSize)
            translationX = localX - floatingSize / 2f
            translationY = localY - floatingSize * 0.72f
        }

        overlayContainer.addView(floatingView)
        sourceView.alpha = 0.2f

        session = DragSession(
            item = item,
            fromGridPage = fromGridPage,
            fromSlotIndex = fromSlotIndex,
            sourceView = sourceView,
            floatingView = floatingView,
            iconSizePx = floatingSize,
        )

        hoveredGridPage = fromGridPage
        hoveredSlotIndex = fromSlotIndex
        hoveredIsFolderMerge = false

        callbacks.setPagerUserInputEnabled(false)
        callbacks.onDragStarted()
        dragLayer.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    fun handleTouchEvent(event: MotionEvent): Boolean {
        val active = session ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                lastLayerX = event.x
                lastLayerY = event.y
                active.floatingView.translationX = event.x - active.iconSizePx / 2f
                active.floatingView.translationY = event.y - active.iconSizePx * 0.72f
                updateHoverTarget(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                finishDrag(commit = true)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                finishDrag(commit = false)
                return true
            }
        }
        return true
    }

    fun cancelDrag() {
        if (isDragging) {
            finishDrag(commit = false)
        }
    }

    private fun updateHoverTarget(layerX: Float, layerY: Float) {
        val newDir = when {
            layerX < edgeMarginPx -> -1
            layerX > dragLayer.width - edgeMarginPx -> 1
            else -> 0
        }
        if (newDir != pendingEdgeDirection) {
            handler.removeCallbacks(edgeFlipRunnable)
            pendingEdgeDirection = newDir
            if (newDir != 0) {
                handler.postDelayed(edgeFlipRunnable, EDGE_FLIP_DELAY_MS)
            }
        }

        refreshHoverForPagerPosition(callbacks.getCurrentPagerPosition(), layerX, layerY)
    }

    private fun refreshHoverForPagerPosition(pagerPos: Int, layerX: Float, layerY: Float) {
        val active = session ?: return
        val gridPageIdx = pagerPos - BB10PageIndicatorView.PAGE_FIRST_GRID
        if (gridPageIdx < 0) {
            clearHighlight()
            return
        }

        hoveredGridPage = gridPageIdx
        val gridView = callbacks.getGridPageViewAt(pagerPos)
        if (gridView == null) {
            clearHighlight()
            val targetItems = repository.pages.value.getOrNull(gridPageIdx)?.items
            hoveredSlotIndex = targetItems?.size ?: 0
            hoveredIsFolderMerge = false
            return
        }

        // Hit-test using viewport-local coordinates so mid-scroll ViewPager translation
        // never skews column/row resolution.
        val hit = gridView.hitTestViewportCoords(layerX, layerY)
        hoveredSlotIndex = hit.slotIndex

        val isSameItem = (gridPageIdx == active.fromGridPage && hit.slotIndex == active.fromSlotIndex)
        val canMerge = active.item is LauncherItem.AppItem &&
            hit.isCenterZone &&
            hit.targetIconView != null &&
            !isSameItem

        hoveredIsFolderMerge = canMerge
        if (canMerge) {
            if (highlightedTargetView != hit.targetIconView) {
                clearHighlight()
                highlightedTargetView = hit.targetIconView
                highlightedTargetView?.setDropHighlight(true)
            }
        } else {
            clearHighlight()
        }
    }

    private fun finishDrag(commit: Boolean) {
        handler.removeCallbacks(edgeFlipRunnable)
        pendingEdgeDirection = 0
        clearHighlight()

        val active = session ?: return
        session = null

        overlayContainer.removeView(active.floatingView)
        active.sourceView.alpha = 1f

        if (commit && hoveredGridPage >= 0) {
            val sameSlot = hoveredGridPage == active.fromGridPage &&
                hoveredSlotIndex == active.fromSlotIndex

            if (!sameSlot) {
                if (hoveredIsFolderMerge && active.item is LauncherItem.AppItem) {
                    val targetPage = repository.pages.value.getOrNull(hoveredGridPage)
                    val targetItem = targetPage?.items?.getOrNull(hoveredSlotIndex)
                    when (targetItem) {
                        is LauncherItem.AppItem -> {
                            repository.createFolder(
                                fromPage = active.fromGridPage,
                                fromIndex = active.fromSlotIndex,
                                targetPage = hoveredGridPage,
                                targetIndex = hoveredSlotIndex,
                                defaultTitle = context.getString(R.string.folder_default_name),
                            )
                        }
                        is LauncherItem.FolderItem -> {
                            repository.addAppToFolder(
                                fromPage = active.fromGridPage,
                                fromIndex = active.fromSlotIndex,
                                targetPage = hoveredGridPage,
                                targetFolderIndex = hoveredSlotIndex,
                            )
                        }
                        null -> {
                            repository.moveItem(
                                fromPage = active.fromGridPage,
                                fromIndex = active.fromSlotIndex,
                                toPage = hoveredGridPage,
                                toIndex = hoveredSlotIndex,
                            )
                        }
                    }
                } else {
                    repository.moveItem(
                        fromPage = active.fromGridPage,
                        fromIndex = active.fromSlotIndex,
                        toPage = hoveredGridPage,
                        toIndex = hoveredSlotIndex,
                    )
                }
            }
        }

        repository.trimEmptyPages()
        callbacks.setPagerUserInputEnabled(true)
        callbacks.onDragEnded()
    }

    private fun clearHighlight() {
        highlightedTargetView?.setDropHighlight(false)
        highlightedTargetView = null
    }

    companion object {
        private const val EDGE_FLIP_DELAY_MS = 500L
        private const val EDGE_FLIP_REPEAT_MS = 640L
    }
}
