/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.GridPage
import org.p26.bb10launcher.model.LauncherItem
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.ui.bottombar.BottomBarView
import org.p26.bb10launcher.ui.grid.AppGridPageView
import org.p26.bb10launcher.ui.grid.AppIconView
import org.p26.bb10launcher.ui.grid.DragController
import org.p26.bb10launcher.ui.grid.DragLayerLayout
import org.p26.bb10launcher.ui.grid.FolderOverlayView
import org.p26.bb10launcher.ui.pager.BB10FlowPagerAdapter
import org.p26.bb10launcher.ui.pager.BB10PageIndicatorView
import org.p26.bb10launcher.ui.settings.LauncherSettingsActivity
import org.p26.bb10launcher.util.SystemActions

/**
 * Main BB10 Home Activity implementing the 3-zone horizontal BlackBerry Flow:
 *   [Page 0: BlackBerry Hub] <-> [Page 1: Active Frames (Home)] <-> [Page 2..N: Flat App Grid]
 */
class LauncherActivity : AppCompatActivity() {

    private val app: BB10LauncherApplication
        get() = application as BB10LauncherApplication

    private lateinit var dragLayer: DragLayerLayout
    private lateinit var mainContent: View
    private lateinit var editModeBar: View
    private lateinit var editModeDoneBtn: View
    private lateinit var flowPager: ViewPager2
    private lateinit var bottomBar: BottomBarView
    private lateinit var folderOverlay: FolderOverlayView
    private lateinit var dragOverlayContainer: FrameLayout

    private lateinit var pagerAdapter: BB10FlowPagerAdapter
    private lateinit var dragController: DragController

    private var isEditMode: Boolean = false
    private var initialLandingDone: Boolean = false
    private var latestPages: List<GridPage> = emptyList()
    private var latestUnread: Set<String> = emptySet()
    private var pendingAdapterRefreshAfterDrag: Boolean = false

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            LauncherPrefs.KEY_GRID_SPEC -> {
                app.appRepository.refreshForGridSpecChange()
            }
            LauncherPrefs.KEY_LEFT_SHORTCUT, LauncherPrefs.KEY_RIGHT_SHORTCUT -> {
                bottomBar.bindShortcuts(app.prefs, app.appRepository.allApps.value, app.iconLoader)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        setContentView(R.layout.activity_launcher)

        dragLayer = findViewById(R.id.root_drag_layer)
        mainContent = findViewById(R.id.main_content)
        editModeBar = findViewById(R.id.edit_mode_bar)
        editModeDoneBtn = findViewById(R.id.edit_mode_done)
        flowPager = findViewById(R.id.flow_pager)
        bottomBar = findViewById(R.id.bottom_bar)
        folderOverlay = findViewById(R.id.folder_overlay)
        dragOverlayContainer = findViewById(R.id.drag_overlay_container)

        setupWindowInsets()
        setupDragController()
        setupFlowPager()
        setupBottomBar()
        setupBackHandler()
        observeState()

        editModeDoneBtn.setOnClickListener { exitEditMode() }
        app.prefs.registerListener(prefsListener)
    }

    override fun onDestroy() {
        app.prefs.unregisterListener(prefsListener)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        if (folderOverlay.isOpen) {
            folderOverlay.dismiss()
        }
        if (isEditMode) {
            exitEditMode()
        }

        when (intent.getStringExtra(EXTRA_TARGET_PAGE)) {
            TARGET_HUB -> flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_HUB, true)
            TARGET_ACTIVE_FRAMES -> flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES, true)
            TARGET_APP_GRID -> flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_FIRST_GRID, true)
            else -> navigateHomeDefault()
        }
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(mainContent) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupDragController() {
        dragController = DragController(
            context = this,
            dragLayer = dragLayer,
            overlayContainer = dragOverlayContainer,
            repository = app.appRepository,
            callbacks = object : DragController.Callbacks {
                override fun getCurrentPagerPosition(): Int = flowPager.currentItem
                override fun getTotalPagerCount(): Int = pagerAdapter.itemCount
                override fun setPagerPosition(position: Int) {
                    flowPager.setCurrentItem(position, true)
                }
                override fun getCurrentGridPageView(): AppGridPageView? {
                    return pagerAdapter.getGridPageViewAt(flowPager.currentItem)
                }
                override fun setPagerUserInputEnabled(enabled: Boolean) {
                    flowPager.isUserInputEnabled = enabled
                }
                override fun onDragStarted() {
                    if (!isEditMode) {
                        isEditMode = true
                        editModeBar.visibility = View.VISIBLE
                        pagerAdapter.getGridPageViewAt(flowPager.currentItem)?.setEditModeInPlace(true)
                    }
                }
                override fun onDragEnded() {
                    if (pendingAdapterRefreshAfterDrag) {
                        pendingAdapterRefreshAfterDrag = false
                        applyAdapterState()
                    }
                }
            },
        )
        dragLayer.dragController = dragController
    }

    private fun setupFlowPager() {
        pagerAdapter = BB10FlowPagerAdapter(
            iconLoader = app.iconLoader,
            gridListener = object : AppGridPageView.InteractionListener {
                override fun onAppClicked(entry: AppEntry, sourceView: AppIconView) {
                    SystemActions.launchApp(this@LauncherActivity, entry, sourceView)
                }

                override fun onFolderClicked(folder: LauncherItem.FolderItem, sourceView: AppIconView) {
                    openFolder(folder)
                }

                override fun onAppEditBadgeClicked(app: LauncherItem.AppItem) {
                    showAppActionDialog(app, containingFolderId = null)
                }

                override fun onEnterEditModeAndStartDrag(
                    item: LauncherItem,
                    gridPageIndex: Int,
                    slotIndex: Int,
                    sourceView: AppIconView,
                    iconBitmap: Bitmap,
                    rawX: Float,
                    rawY: Float,
                ) {
                    dragController.startDrag(
                        item = item,
                        fromGridPage = gridPageIndex,
                        fromSlotIndex = slotIndex,
                        sourceView = sourceView,
                        iconBitmap = iconBitmap,
                        rawX = rawX,
                        rawY = rawY,
                    )
                }

                override fun onEmptySpaceClicked() {
                    if (isEditMode) {
                        exitEditMode()
                    }
                }

                override fun onEmptySpaceLongPressed() {
                    showDesktopMenu()
                }
            },
            onWallpaperLongPress = { showDesktopMenu() },
        )

        flowPager.adapter = pagerAdapter
        flowPager.offscreenPageLimit = 2
        flowPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrolled(
                position: Int,
                positionOffset: Float,
                positionOffsetPixels: Int,
            ) {
                bottomBar.pageIndicator.setScrollProgress(position, positionOffset)
            }

            override fun onPageSelected(position: Int) {
                bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, position)
                // Exit edit mode if user swipes out of the App Grid onto Active Frames / Hub
                if (isEditMode && !dragController.isDragging && position < BB10PageIndicatorView.PAGE_FIRST_GRID) {
                    exitEditMode()
                }
            }
        })
    }

    private fun setupBottomBar() {
        bottomBar.pageIndicator.onPageSelectedListener = { targetPage ->
            flowPager.setCurrentItem(targetPage, true)
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    folderOverlay.isOpen -> folderOverlay.dismiss()
                    isEditMode -> exitEditMode()
                    flowPager.currentItem != BB10PageIndicatorView.PAGE_ACTIVE_FRAMES -> {
                        flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES, true)
                    }
                    // Never finish the Home activity on Back
                }
            }
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        app.appRepository.pages,
                        app.appRepository.unreadPackages,
                    ) { pages, unread -> pages to unread }.collect { (pages, unread) ->
                        latestPages = pages
                        latestUnread = unread
                        bottomBar.pageIndicator.setHubUnread(unread.isNotEmpty())

                        if (dragController.isDragging) {
                            pendingAdapterRefreshAfterDrag = true
                        } else {
                            applyAdapterState()
                        }

                        folderOverlay.currentFolderId()?.let { openId ->
                            folderOverlay.refreshIfOpen(
                                app.appRepository.getFolderById(openId),
                                unread,
                            )
                        }
                    }
                }

                launch {
                    app.appRepository.allApps.collect { apps ->
                        bottomBar.bindShortcuts(app.prefs, apps, app.iconLoader)
                    }
                }
            }
        }
    }

    private fun applyAdapterState() {
        val prevPage = flowPager.currentItem
        pagerAdapter.updateState(
            pages = latestPages,
            spec = app.prefs.gridSpec,
            unread = latestUnread,
            editMode = isEditMode,
        )

        if (!initialLandingDone && latestPages.isNotEmpty()) {
            initialLandingDone = true
            val startPage = computeDefaultHomePage()
            flowPager.setCurrentItem(startPage, false)
            bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, startPage)
        } else {
            val clamped = prevPage.coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
            if (clamped != prevPage) {
                flowPager.setCurrentItem(clamped, false)
            }
            bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, clamped)
        }
    }

    private fun computeDefaultHomePage(): Int {
        val activeFramesCount = pagerAdapter.activeFramesView?.getActiveFrameCount() ?: 0
        return if (activeFramesCount == 0 && !app.prefs.showWallpaperWhenEmpty) {
            BB10PageIndicatorView.PAGE_FIRST_GRID
        } else {
            BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
        }
    }

    private fun navigateHomeDefault() {
        val target = computeDefaultHomePage()
        if (flowPager.currentItem == target && target == BB10PageIndicatorView.PAGE_ACTIVE_FRAMES) {
            // Pressing Home while already on Active Frames toggles conveniently to App Grid Page 1
            flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_FIRST_GRID, true)
        } else {
            flowPager.setCurrentItem(target, true)
        }
    }

    private fun enterEditMode() {
        if (isEditMode) return
        isEditMode = true
        editModeBar.visibility = View.VISIBLE
        if (flowPager.currentItem < BB10PageIndicatorView.PAGE_FIRST_GRID) {
            flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_FIRST_GRID, true)
        }
        applyAdapterState()
    }

    private fun exitEditMode() {
        if (!isEditMode) return
        dragController.cancelDrag()
        isEditMode = false
        editModeBar.visibility = View.GONE
        applyAdapterState()
    }

    private fun openFolder(folder: LauncherItem.FolderItem) {
        folderOverlay.show(
            folder = folder,
            loader = app.iconLoader,
            unread = latestUnread,
            cb = object : FolderOverlayView.Callbacks {
                override fun onFolderAppClicked(entry: AppEntry, sourceView: View) {
                    SystemActions.launchApp(this@LauncherActivity, entry, sourceView)
                }

                override fun onFolderAppLongClicked(folderId: String, app: LauncherItem.AppItem) {
                    showAppActionDialog(app, containingFolderId = folderId)
                }

                override fun onFolderRenamed(folderId: String, newTitle: String) {
                    app.appRepository.renameFolder(folderId, newTitle)
                }

                override fun onFolderDismissed() {
                    // Refresh icons so updated folder preview reflects any edits
                    applyAdapterState()
                }
            },
        )
    }

    private fun showDesktopMenu() {
        SystemActions.hapticLongPress(dragLayer)
        val items = arrayOf(
            getString(R.string.menu_change_wallpaper),
            getString(R.string.menu_edit_icons),
            getString(R.string.menu_launcher_settings),
            getString(R.string.menu_default_home),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.desktop_menu_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> SystemActions.openWallpaperPicker(this)
                    1 -> enterEditMode()
                    2 -> startActivity(Intent(this, LauncherSettingsActivity::class.java))
                    3 -> SystemActions.openDefaultHomeSettings(this)
                }
            }
            .show()
    }

    private fun showAppActionDialog(appItem: LauncherItem.AppItem, containingFolderId: String?) {
        val entry = appItem.entry
        val actions = mutableListOf<Pair<String, () -> Unit>>()

        if (containingFolderId != null) {
            actions += getString(R.string.folder_remove_app) to {
                val targetPage = app.appRepository.findFolderPageIndex(containingFolderId)
                app.appRepository.moveAppOutOfFolder(containingFolderId, appItem.appKey, targetPage)
            }
        }
        actions += getString(R.string.app_action_app_info) to {
            SystemActions.openAppInfo(this, entry)
        }
        actions += getString(R.string.app_action_hide) to {
            app.appRepository.hideApp(appItem.appKey)
            Toast.makeText(
                this,
                getString(R.string.toast_app_hidden, entry.label),
                Toast.LENGTH_SHORT,
            ).show()
        }
        if (!entry.isSystemApp) {
            actions += getString(R.string.app_action_uninstall) to {
                SystemActions.requestUninstall(this, entry)
            }
        }

        val labels = actions.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(entry.label)
            .setItems(labels) { _, which ->
                actions[which].second.invoke()
            }
            .show()
    }

    companion object {
        const val EXTRA_TARGET_PAGE = "org.p26.bb10launcher.extra.TARGET_PAGE"
        const val TARGET_HUB = "hub"
        const val TARGET_ACTIVE_FRAMES = "active_frames"
        const val TARGET_APP_GRID = "app_grid"
    }
}
