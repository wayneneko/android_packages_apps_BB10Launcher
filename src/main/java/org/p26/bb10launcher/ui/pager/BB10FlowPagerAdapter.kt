/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.pager

import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubUiState
import org.p26.bb10launcher.model.ActiveFrameTask
import org.p26.bb10launcher.model.GridPage
import org.p26.bb10launcher.model.GridSpec
import org.p26.bb10launcher.ui.activeframes.ActiveFramesPageView
import org.p26.bb10launcher.ui.activeframes.PassportFramesLayout
import org.p26.bb10launcher.ui.grid.AppGridPageView
import org.p26.bb10launcher.ui.hub.HubPageView
import org.p26.bb10launcher.util.IconLoader

/**
 * ViewPager2 adapter driving the full BB10 3-zone horizontal space:
 *   Position 0     -> BlackBerry Hub (full-screen edge-to-edge)
 *   Position 1     -> Active Frames (Center Home, padded above BottomBar)
 *   Position 2..N  -> Flat App Grid Pages (Page 1, Page 2, ..., padded above BottomBar)
 */
class BB10FlowPagerAdapter(
    private val iconLoader: IconLoader,
    private val hubCallbacks: HubPageView.Callbacks,
    private val activeFrameListener: PassportFramesLayout.CardListener,
    private val gridListener: AppGridPageView.InteractionListener,
) : RecyclerView.Adapter<BB10FlowPagerAdapter.PageHolder>() {

    private var gridPages: List<GridPage> = listOf(GridPage(0, emptyList()))
    private var activeTasks: List<ActiveFrameTask> = emptyList()
    private var hubState: HubUiState = HubUiState()
    private var gridSpec: GridSpec = GridSpec.CLASSIC_5X4
    private var unreadPackages: Set<String> = emptySet()
    private var isEditMode: Boolean = false

    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var imeBottomInsetPx: Int = 0
    private var bottomBarHeightPx: Int = 0
    private var editModeBarHeightPx: Int = 0
    private var stagedSplitTaskId: Int = -1

    private val attachedGridViews = SparseArray<AppGridPageView>()
    var activeFramesView: ActiveFramesPageView? = null
        private set
    var hubView: HubPageView? = null
        private set

    init {
        setHasStableIds(true)
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        // Eliminate DefaultItemAnimator transient alpha/translation mutations on full-screen pages
        // and enforce strict viewport clipping on both RecyclerView and its ViewPager2 host so
        // Mali-G57 partial tile damage never leaks across page boundaries.
        recyclerView.itemAnimator = null
        recyclerView.clipChildren = true
        recyclerView.clipToPadding = true
        (recyclerView.parent as? ViewGroup)?.apply {
            clipChildren = true
            clipToPadding = true
        }
    }

    fun setSystemInsets(topInset: Int, bottomInset: Int, bottomBarHeight: Int, imeBottom: Int = imeBottomInsetPx) {
        topInsetPx = topInset
        bottomInsetPx = bottomInset
        imeBottomInsetPx = imeBottom
        bottomBarHeightPx = bottomBarHeight
        hubView?.applySystemInsets(topInsetPx, bottomInsetPx, imeBottomInsetPx)
        activeFramesView?.setPadding(0, topInsetPx, 0, bottomInsetPx + bottomBarHeightPx)
        for (i in 0 until attachedGridViews.size()) {
            applyGridInsets(attachedGridViews.valueAt(i))
        }
    }

    fun updateHubState(state: HubUiState) {
        hubState = state
        hubView?.bindState(state)
    }

    /**
     * Updates red '*' unread badges across all attached grid pages in-place without triggering
     * a full ViewPager2 `notifyDataSetChanged()` rebuild.
     */
    fun updateUnreadPackagesInPlace(unread: Set<String>) {
        unreadPackages = unread
        for (i in 0 until attachedGridViews.size()) {
            attachedGridViews.valueAt(i).updateUnreadInPlace(unread)
        }
    }

    fun setEditModeBarHeight(heightPx: Int) {
        if (editModeBarHeightPx != heightPx) {
            editModeBarHeightPx = heightPx
            for (i in 0 until attachedGridViews.size()) {
                applyGridInsets(attachedGridViews.valueAt(i))
            }
        }
    }

    /**
     * Updates edit mode in-place across all attached grid pages without rebinding or disturbing
     * an active drag gesture.
     */
    fun setEditModeInPlace(enabled: Boolean) {
        isEditMode = enabled
        for (i in 0 until attachedGridViews.size()) {
            val view = attachedGridViews.valueAt(i)
            view.setEditModeInPlace(enabled)
            applyGridInsets(view)
        }
    }

    /**
     * Inserts a newly spawned trailing empty grid page during cross-page drag using
     * `notifyItemInserted` so existing pages are never rebound mid-drag.
     */
    fun insertTrailingEmptyGridPage(newGridPageIndex: Int) {
        if (newGridPageIndex < gridPages.size) return
        gridPages = gridPages + GridPage(newGridPageIndex, emptyList())
        notifyItemInserted(itemCount - 1)
    }

    fun updateState(
        pages: List<GridPage>,
        spec: GridSpec,
        unread: Set<String>,
        editMode: Boolean,
    ) {
        gridPages = if (pages.isEmpty()) listOf(GridPage(0, emptyList())) else pages
        gridSpec = spec
        unreadPackages = unread
        isEditMode = editMode
        notifyDataSetChanged()
    }

    fun updateActiveFrames(tasks: List<ActiveFrameTask>) {
        activeTasks = tasks
        activeFramesView?.setStagedSplitTaskId(stagedSplitTaskId)
        activeFramesView?.submitTasks(tasks, activeFrameListener)
    }

    fun setStagedSplitTaskId(taskId: Int) {
        stagedSplitTaskId = taskId
        activeFramesView?.setStagedSplitTaskId(taskId)
    }

    fun getGridPageViewAt(pagerPosition: Int): AppGridPageView? {
        return attachedGridViews.get(pagerPosition)
    }

    override fun getItemCount(): Int = BB10PageIndicatorView.PAGE_FIRST_GRID + gridPages.size

    override fun getItemId(position: Int): Long = when (position) {
        BB10PageIndicatorView.PAGE_HUB -> 1L
        BB10PageIndicatorView.PAGE_ACTIVE_FRAMES -> 2L
        else -> 100L + (position - BB10PageIndicatorView.PAGE_FIRST_GRID)
    }

    override fun getItemViewType(position: Int): Int = when (position) {
        BB10PageIndicatorView.PAGE_HUB -> TYPE_HUB
        BB10PageIndicatorView.PAGE_ACTIVE_FRAMES -> TYPE_ACTIVE_FRAMES
        else -> TYPE_APP_GRID
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val view: View = when (viewType) {
            TYPE_HUB -> HubPageView(parent.context).also {
                hubView = it
                it.configure(iconLoader, hubCallbacks)
                it.applySystemInsets(topInsetPx, bottomInsetPx, imeBottomInsetPx)
                it.bindState(hubState)
            }
            TYPE_ACTIVE_FRAMES -> ActiveFramesPageView(parent.context).apply {
                setPadding(0, topInsetPx, 0, bottomInsetPx + bottomBarHeightPx)
                setStagedSplitTaskId(stagedSplitTaskId)
                submitTasks(activeTasks, activeFrameListener)
            }.also { activeFramesView = it }
            else -> AppGridPageView(parent.context).also { applyGridInsets(it) }
        }
        view.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        return PageHolder(view)
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        val itemView = holder.itemView
        itemView.scaleX = 1f
        itemView.scaleY = 1f
        itemView.alpha = 1f
        when (val view = itemView) {
            is HubPageView -> {
                hubView = view
                view.configure(iconLoader, hubCallbacks)
                view.applySystemInsets(topInsetPx, bottomInsetPx, imeBottomInsetPx)
                view.bindState(hubState)
            }
            is ActiveFramesPageView -> {
                activeFramesView = view
                view.setPadding(0, topInsetPx, 0, bottomInsetPx + bottomBarHeightPx)
                view.setStagedSplitTaskId(stagedSplitTaskId)
                view.submitTasks(activeTasks, activeFrameListener)
            }
            is AppGridPageView -> {
                val gridIdx = position - BB10PageIndicatorView.PAGE_FIRST_GRID
                val page = gridPages.getOrElse(gridIdx) { GridPage(gridIdx, emptyList()) }
                attachedGridViews.put(position, view)
                applyGridInsets(view)
                view.bind(
                    page = page,
                    spec = gridSpec,
                    iconLoader = iconLoader,
                    unreadPackages = unreadPackages,
                    editMode = isEditMode,
                    interactionListener = gridListener,
                )
            }
        }
    }

    override fun onViewRecycled(holder: PageHolder) {
        super.onViewRecycled(holder)
        val view = holder.itemView
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = 1f
        view.clipBounds = null
        view.translationX = 0f
        view.translationZ = 0f
        if (view === hubView) {
            hubView = null
        } else if (view === activeFramesView) {
            activeFramesView = null
        } else if (view is AppGridPageView) {
            val idx = attachedGridViews.indexOfValue(view)
            if (idx >= 0) attachedGridViews.removeAt(idx)
        }
    }

    private fun applyGridInsets(gridView: AppGridPageView) {
        val res = gridView.resources
        val padH = res.getDimensionPixelSize(R.dimen.bb10_grid_horizontal_padding)
        val padTop = res.getDimensionPixelSize(R.dimen.bb10_grid_top_padding)
        val padBottom = res.getDimensionPixelSize(R.dimen.bb10_grid_bottom_padding)
        val topExtra = if (isEditMode && editModeBarHeightPx > 0) editModeBarHeightPx else topInsetPx
        gridView.setPadding(padH, topExtra + padTop, padH, bottomInsetPx + bottomBarHeightPx + padBottom)
    }

    class PageHolder(view: View) : RecyclerView.ViewHolder(view)

    companion object {
        private const val TYPE_HUB = 0
        private const val TYPE_ACTIVE_FRAMES = 1
        private const val TYPE_APP_GRID = 2
    }
}
