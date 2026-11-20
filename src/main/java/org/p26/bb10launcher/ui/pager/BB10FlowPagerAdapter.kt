/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.pager

import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.model.GridPage
import org.p26.bb10launcher.model.GridSpec
import org.p26.bb10launcher.ui.activeframes.ActiveFramesPageView
import org.p26.bb10launcher.ui.grid.AppGridPageView
import org.p26.bb10launcher.ui.hub.HubPageView
import org.p26.bb10launcher.util.IconLoader

/**
 * ViewPager2 adapter driving the full BB10 3-zone horizontal space:
 *   Position 0     -> BlackBerry Hub
 *   Position 1     -> Active Frames (Center Home)
 *   Position 2..N  -> Flat App Grid Pages (Page 1, Page 2, ...)
 */
class BB10FlowPagerAdapter(
    private val iconLoader: IconLoader,
    private val gridListener: AppGridPageView.InteractionListener,
    private val onWallpaperLongPress: () -> Unit,
) : RecyclerView.Adapter<BB10FlowPagerAdapter.PageHolder>() {

    private var gridPages: List<GridPage> = listOf(GridPage(0, emptyList()))
    private var gridSpec: GridSpec = GridSpec.CLASSIC_5X4
    private var unreadPackages: Set<String> = emptySet()
    private var isEditMode: Boolean = false

    private val attachedGridViews = SparseArray<AppGridPageView>()
    var activeFramesView: ActiveFramesPageView? = null
        private set
    var hubView: HubPageView? = null
        private set

    init {
        setHasStableIds(true)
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
            TYPE_HUB -> HubPageView(parent.context).also { hubView = it }
            TYPE_ACTIVE_FRAMES -> ActiveFramesPageView(parent.context).apply {
                onWallpaperLongPress = this@BB10FlowPagerAdapter.onWallpaperLongPress
            }.also { activeFramesView = it }
            else -> AppGridPageView(parent.context)
        }
        view.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        return PageHolder(view)
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        val gridView = holder.itemView as? AppGridPageView ?: return
        val gridIdx = position - BB10PageIndicatorView.PAGE_FIRST_GRID
        val page = gridPages.getOrElse(gridIdx) { GridPage(gridIdx, emptyList()) }
        attachedGridViews.put(position, gridView)
        gridView.bind(
            page = page,
            spec = gridSpec,
            iconLoader = iconLoader,
            unreadPackages = unreadPackages,
            editMode = isEditMode,
            interactionListener = gridListener,
        )
    }

    override fun onViewRecycled(holder: PageHolder) {
        super.onViewRecycled(holder)
        val gridView = holder.itemView as? AppGridPageView ?: return
        val idx = attachedGridViews.indexOfValue(gridView)
        if (idx >= 0) attachedGridViews.removeAt(idx)
    }

    class PageHolder(view: View) : RecyclerView.ViewHolder(view)

    companion object {
        private const val TYPE_HUB = 0
        private const val TYPE_ACTIVE_FRAMES = 1
        private const val TYPE_APP_GRID = 2
    }
}
