/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.os.UserHandle
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.launch
import org.p26.bb10launcher.hub.HubCalendarEvent
import org.p26.bb10launcher.hub.HubFilter
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubPeekContentView
import org.p26.bb10launcher.hub.HubPeekService
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.hub.HubUiState
import org.p26.bb10launcher.model.ActiveFrameTask
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.GridPage
import org.p26.bb10launcher.model.LauncherItem
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.ui.activeframes.ActiveFrameCardView
import org.p26.bb10launcher.ui.activeframes.PassportFramesLayout
import org.p26.bb10launcher.ui.bottombar.BottomBarView
import org.p26.bb10launcher.ui.flow.BB10HomeFlowController
import org.p26.bb10launcher.ui.flow.BB10HomePeekOverlayView
import org.p26.bb10launcher.ui.grid.AppGridPageView
import org.p26.bb10launcher.ui.grid.AppIconView
import org.p26.bb10launcher.ui.grid.DragController
import org.p26.bb10launcher.ui.grid.DragLayerLayout
import org.p26.bb10launcher.ui.grid.FolderOverlayView
import org.p26.bb10launcher.ui.hub.HubPageView
import org.p26.bb10launcher.ui.pager.BB10FlowPageTransformer
import org.p26.bb10launcher.ui.pager.BB10FlowPagerAdapter
import org.p26.bb10launcher.ui.pager.BB10PageIndicatorView
import org.p26.bb10launcher.ui.settings.LauncherSettingsActivity
import org.p26.bb10launcher.util.GestureContractHelper
import org.p26.bb10launcher.util.SystemActions
import kotlin.math.abs

/**
 * Main BB10 Home Activity implementing the 3-zone horizontal BlackBerry Flow:
 *   [Page 0: BlackBerry Hub] <-> [Page 1: Active Frames (Home)] <-> [Page 2..N: Flat App Grid]
 */
class LauncherActivity : AppCompatActivity() {

    private val app: BB10LauncherApplication
        get() = application as BB10LauncherApplication

    private lateinit var dragLayer: DragLayerLayout
    private lateinit var hubUnderlay: HubPeekContentView
    private lateinit var topScrim: View
    private lateinit var bottomScrim: View
    private lateinit var mainContent: View
    private lateinit var editModeBar: View
    private lateinit var editModeDoneBtn: View
    private lateinit var flowPager: ViewPager2
    private lateinit var bottomBar: BottomBarView
    private lateinit var homePeekOverlay: BB10HomePeekOverlayView
    private lateinit var folderOverlay: FolderOverlayView
    private lateinit var dragOverlayContainer: FrameLayout

    private lateinit var pagerAdapter: BB10FlowPagerAdapter
    private lateinit var dragController: DragController
    private lateinit var homeFlowController: BB10HomeFlowController

    private var isEditMode: Boolean = false
    private var initialLandingDone: Boolean = false
    private var pendingRestoredPage: Int = -1
    private var latestPages: List<GridPage> = emptyList()
    private var latestUnread: Set<String> = emptySet()
    private var latestHubUnreadCount: Int = 0
    private var latestHubState: HubUiState = HubUiState()
    private var previousTaskCount: Int = 0
    private var pendingAdapterRefreshAfterDrag: Boolean = false
    private var lastLightStatusBars: Boolean = false

    private var latestTopInsetPx: Int = 0
    private var latestBottomInsetPx: Int = 0
    private var isIndicatorScrubbing: Boolean = false
    private var hubScrubDismissing: Boolean = false
    private var lastScrubTargetPage: Int = BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
    private var pendingFullHubNotify: Boolean = false
    private var latestHubReveal: Float = 0f
    private var latestPagerScrollPages: Float = BB10PageIndicatorView.PAGE_ACTIVE_FRAMES.toFloat()
    private var scrubPagerAnimator: ValueAnimator? = null
    private val fastDecelerate = DecelerateInterpolator()

    private val hubPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        app.hubRepository.refreshNow()
    }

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
        pendingRestoredPage = savedInstanceState?.getInt(STATE_CURRENT_PAGE, -1) ?: -1

        WindowCompat.setDecorFitsSystemWindows(window, false)
        updateSystemBarIconAppearance(onHub = pendingRestoredPage == BB10PageIndicatorView.PAGE_HUB)

        setContentView(R.layout.activity_launcher)

        dragLayer = findViewById(R.id.root_drag_layer)
        hubUnderlay = findViewById(R.id.home_flow_hub_underlay)
        topScrim = findViewById(R.id.top_scrim)
        bottomScrim = findViewById(R.id.bottom_scrim)
        mainContent = findViewById(R.id.main_content)
        editModeBar = findViewById(R.id.edit_mode_bar)
        editModeDoneBtn = findViewById(R.id.edit_mode_done)
        flowPager = findViewById(R.id.flow_pager)
        bottomBar = findViewById(R.id.bottom_bar)
        homePeekOverlay = findViewById(R.id.home_flow_peek_overlay)
        folderOverlay = findViewById(R.id.folder_overlay)
        dragOverlayContainer = findViewById(R.id.drag_overlay_container)

        hubUnderlay.configure(app.iconLoader)

        setupDragController()
        setupHomeFlowController()
        setupFlowPager()
        setupWindowInsets()
        setupBottomBar()
        setupBackHandler()
        observeState()

        editModeDoneBtn.setOnClickListener { exitEditMode() }
        app.prefs.registerListener(prefsListener)

        if (!handleGestureContractIfPresent(intent)) {
            applyTargetPageFromIntent(intent, smooth = false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::flowPager.isInitialized) {
            outState.putInt(STATE_CURRENT_PAGE, flowPager.currentItem)
        }
    }

    override fun onResume() {
        super.onResume()
        app.recentTasksRepository.refreshNow()
        app.hubRepository.onLauncherResumed()
        if (pendingFullHubNotify ||
            (::flowPager.isInitialized && flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB)
        ) {
            dispatchFullHubVisibleAfterDraw()
        }
    }

    private fun dispatchFullHubVisibleAfterDraw() {
        dragLayer.postOnAnimation {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                ::flowPager.isInitialized &&
                flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB
            ) {
                pendingFullHubNotify = false
                HubPeekService.notifyFullHubVisible()
            }
        }
    }

    override fun onStop() {
        cancelScrubPagerAnimator()
        bottomBar.pageIndicator.cancelScrubIfActive()
        if (isIndicatorScrubbing || hubScrubDismissing) {
            isIndicatorScrubbing = false
            hubScrubDismissing = false
            bottomBar.animate().cancel()
            bottomBar.setScrubModeActive(false, animate = false)
            applyHubRevealChrome(if (flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
        }
        homeFlowController.cancelImmediately()
        dragController.cancelDrag()
        super.onStop()
    }

    override fun onDestroy() {
        cancelScrubPagerAnimator()
        homeFlowController.cancelImmediately()
        app.prefs.unregisterListener(prefsListener)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        cancelScrubPagerAnimator()
        bottomBar.pageIndicator.cancelScrubIfActive()
        homeFlowController.cancelImmediately()
        if (folderOverlay.isOpen) {
            folderOverlay.dismiss()
        }
        if (isEditMode) {
            exitEditMode()
        }

        app.recentTasksRepository.refreshNow()

        if (handleGestureContractIfPresent(intent)) {
            return
        }

        if (!applyTargetPageFromIntent(intent, smooth = !intent.getBooleanExtra(EXTRA_SKIP_GESTURE_CONTRACT, false))) {
            navigateHomeDefault()
        }
    }

    private fun applyTargetPageFromIntent(intent: Intent?, smooth: Boolean): Boolean {
        val target = intent?.getStringExtra(EXTRA_TARGET_PAGE) ?: return false
        intent.removeExtra(EXTRA_TARGET_PAGE)
        val pageIndex = when (target) {
            TARGET_HUB -> BB10PageIndicatorView.PAGE_HUB
            TARGET_ACTIVE_FRAMES -> BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
            TARGET_APP_GRID -> BB10PageIndicatorView.PAGE_FIRST_GRID
            else -> return false
        }
        initialLandingDone = true
        flowPager.setCurrentItem(pageIndex, smooth)
        if (!smooth) {
            flowPager.requestTransform()
            bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, pageIndex)
            applyHubRevealChrome(if (pageIndex == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
        }
        if (pageIndex == BB10PageIndicatorView.PAGE_HUB) {
            pendingFullHubNotify = true
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                dispatchFullHubVisibleAfterDraw()
            }
        }
        return true
    }

    private fun handleGestureContractIfPresent(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(EXTRA_SKIP_GESTURE_CONTRACT, false) == true) {
            GestureContractHelper.consumeFromIntent(intent)
            return false
        }
        val contract = GestureContractHelper.consumeFromIntent(intent) ?: return false
        initialLandingDone = true

        if (flowPager.currentItem != BB10PageIndicatorView.PAGE_ACTIVE_FRAMES) {
            flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES, false)
            flowPager.requestTransform()
            bottomBar.pageIndicator.setPageState(
                pagerAdapter.itemCount,
                BB10PageIndicatorView.PAGE_ACTIVE_FRAMES,
            )
            applyHubRevealChrome(0f)
        }

        flowPager.post {
            val rect = pagerAdapter.activeFramesView?.resolveGestureTargetScreenRect(
                contract.componentName.packageName,
                contract.userHandle.identifier,
            )
            if (rect != null) {
                contract.sendTargetPosition(rect)
            }
        }
        return true
    }

    private fun setupWindowInsets() {
        val bottomBarHeight = resources.getDimensionPixelSize(R.dimen.bb10_bottom_bar_height)
        val editPadBaseV = (8 * resources.displayMetrics.density).toInt()
        val editPadStart = (14 * resources.displayMetrics.density).toInt()
        val editPadEnd = (12 * resources.displayMetrics.density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(mainContent) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            latestTopInsetPx = bars.top
            latestBottomInsetPx = bars.bottom

            (bottomBar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.leftMargin = 0
                lp.rightMargin = 0
                lp.bottomMargin = 0
                lp.height = bottomBarHeight + bars.bottom
                bottomBar.layoutParams = lp
            }
            bottomBar.setPadding(bars.left, 0, bars.right, bars.bottom)

            editModeBar.setPadding(editPadStart, bars.top + editPadBaseV, editPadEnd, editPadBaseV)
            hubUnderlay.applySystemInsets(bars.top, bars.bottom)
            homePeekOverlay.setTopInset(bars.top)
            pagerAdapter.setSystemInsets(bars.top, bars.bottom, bottomBarHeight, ime.bottom)
            insets
        }
    }

    private fun setupHomeFlowController() {
        val bottomBarHeight = resources.getDimensionPixelSize(R.dimen.bb10_bottom_bar_height)
        val extraBezelMargin = (14 * resources.displayMetrics.density).toInt()
        homeFlowController = BB10HomeFlowController(
            context = this,
            host = object : BB10HomeFlowController.Host {
                override fun isFlowGestureAllowed(): Boolean {
                    return app.prefs.flowPeekHubEnabled &&
                        !isEditMode &&
                        !dragController.isDragging &&
                        !folderOverlay.isOpen &&
                        !(pagerAdapter.hubView?.isFilterDrawerOpen == true)
                }

                override fun isIndicatorScrubbing(): Boolean {
                    return isIndicatorScrubbing || bottomBar.pageIndicator.isScrubActive
                }

                override fun getCurrentPage(): Int = flowPager.currentItem
                override fun getViewportWidth(): Int = dragLayer.width
                override fun getViewportHeight(): Int = dragLayer.height
                override fun getBottomEdgeZoneHeightPx(): Int {
                    return latestBottomInsetPx + bottomBarHeight + extraBezelMargin
                }

                override fun getFlowPagerView(): View = flowPager
                override fun getCurrentContentPageView(): View? {
                    return when (val pos = flowPager.currentItem) {
                        BB10PageIndicatorView.PAGE_ACTIVE_FRAMES -> pagerAdapter.activeFramesView
                        else -> pagerAdapter.getGridPageViewAt(pos)
                    }
                }

                override fun getBottomBarView(): View = bottomBar
                override fun getBottomScrimView(): View = bottomScrim
                override fun getHubUnderlayView(): HubPeekContentView = hubUnderlay
                override fun getPeekOverlayView(): BB10HomePeekOverlayView = homePeekOverlay

                override fun setPagerUserInputEnabled(enabled: Boolean) {
                    flowPager.isUserInputEnabled = enabled
                }

                override fun onFlowGestureStarted() {
                    cancelScrubPagerAnimator()
                    pagerAdapter.activeFramesView?.animate()?.cancel()
                }

                override fun onPrepareHubUnderlay() {
                    hubUnderlay.applySystemInsets(latestTopInsetPx, latestBottomInsetPx)
                    hubUnderlay.bindState(latestHubState)
                }

                override fun onCommitActiveFrames() {
                    cancelScrubPagerAnimator()
                    // Fast smooth horizontal page-slide animation straight to Active Frames (HOME)
                    // instead of an abrupt blink/flash!
                    animatePagerScrubTo(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES)
                }

                override fun onCommitHub() {
                    cancelScrubPagerAnimator()
                    flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_HUB, false)
                    flowPager.requestTransform()
                    bottomBar.pageIndicator.setPageState(
                        pagerAdapter.itemCount,
                        BB10PageIndicatorView.PAGE_HUB,
                    )
                    applyHubRevealChrome(1f)
                }
            },
        )
        dragLayer.homeFlowController = homeFlowController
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
                override fun getGridPageViewAt(pagerPosition: Int): AppGridPageView? {
                    return pagerAdapter.getGridPageViewAt(pagerPosition)
                }
                override fun onTrailingPageCreated(newGridPageIndex: Int) {
                    pagerAdapter.insertTrailingEmptyGridPage(newGridPageIndex)
                    bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, flowPager.currentItem)
                }
                override fun setPagerUserInputEnabled(enabled: Boolean) {
                    flowPager.isUserInputEnabled = enabled
                }
                override fun onDragStarted() {
                    if (!isEditMode) {
                        isEditMode = true
                        pagerAdapter.setEditModeInPlace(true)
                        showEditModeBar(true)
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
            hubCallbacks = object : HubPageView.Callbacks {
                override fun onFilterChanged(filter: HubFilter) {
                    app.hubRepository.setFilter(filter)
                }

                override fun onItemClicked(item: HubItem) {
                    SystemActions.hapticClick(dragLayer)
                    if (!app.hubRepository.openItem(this@LauncherActivity, item)) {
                        Toast.makeText(this@LauncherActivity, R.string.toast_cannot_launch, Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onItemLongClicked(item: HubItem) {
                    showHubItemMenu(item)
                }

                override fun onToggleRead(item: HubItem) {
                    app.hubRepository.markRead(item, read = !item.isRead)
                }

                override fun onDeleteItem(item: HubItem) {
                    app.hubRepository.deleteItem(item)
                }

                override fun onUndoDelete() {
                    app.hubRepository.undoLastDelete()
                }

                override fun onMarkAllRead(currentFilterOnly: Boolean) {
                    app.hubRepository.markAllRead(currentFilterOnly = currentFilterOnly)
                    Toast.makeText(this@LauncherActivity, R.string.hub_toast_all_read, Toast.LENGTH_SHORT).show()
                }

                override fun onSendInlineReply(item: HubItem, replyText: String): Boolean {
                    val ok = app.hubRepository.sendInlineReply(item, replyText)
                    Toast.makeText(
                        this@LauncherActivity,
                        if (ok) R.string.hub_reply_sent else R.string.hub_reply_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                    return ok
                }

                override fun onCalendarEventClicked(event: HubCalendarEvent) {
                    app.hubRepository.openCalendarEvent(this@LauncherActivity, event)
                }

                override fun onEnableNotificationAccess() {
                    SystemActions.openNotificationListenerSettings(this@LauncherActivity)
                }

                override fun onRequestMissingPermissions(permissions: List<String>) {
                    if (permissions.isNotEmpty()) {
                        hubPermissionLauncher.launch(permissions.toTypedArray())
                    }
                }

                override fun onSyncNow() {
                    app.hubRepository.refreshNow()
                }

                override fun onOpenHubSettings() {
                    startActivity(
                        Intent(this@LauncherActivity, LauncherSettingsActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
            },
            activeFrameListener = object : PassportFramesLayout.CardListener {
                override fun onCardClicked(task: ActiveFrameTask, cardView: ActiveFrameCardView) {
                    SystemActions.hapticClick(cardView)
                    app.recentTasksRepository.resumeTask(this@LauncherActivity, task, cardView)
                }

                override fun onCardLongClicked(task: ActiveFrameTask, cardView: ActiveFrameCardView) {
                    SystemActions.hapticLongPress(cardView)
                    showActiveFrameMenu(task)
                }

                override fun onCardCloseClicked(task: ActiveFrameTask) {
                    SystemActions.hapticClick(dragLayer)
                    app.recentTasksRepository.closeTask(task.taskId)
                }
            },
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
            },
        )

        flowPager.adapter = pagerAdapter
        flowPager.offscreenPageLimit = 2
        flowPager.setPageTransformer(BB10FlowPageTransformer())
        flowPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrolled(
                position: Int,
                positionOffset: Float,
                positionOffsetPixels: Int,
            ) {
                latestPagerScrollPages = position + positionOffset
                bottomBar.pageIndicator.setScrollProgress(position, positionOffset)
                val hubReveal = if (position == BB10PageIndicatorView.PAGE_HUB) {
                    (1f - positionOffset).coerceIn(0f, 1f)
                } else {
                    0f
                }
                if (hubScrubDismissing && hubReveal < 0.98f && scrubPagerAnimator == null) {
                    hubScrubDismissing = false
                    bottomBar.animate().cancel()
                }
                applyHubRevealChrome(hubReveal)
            }

            override fun onPageSelected(position: Int) {
                if (!isIndicatorScrubbing) {
                    bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, position)
                    applyHubRevealChrome(if (position == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
                }
                if (position == BB10PageIndicatorView.PAGE_ACTIVE_FRAMES) {
                    app.recentTasksRepository.refreshNow()
                }
                if (position == BB10PageIndicatorView.PAGE_HUB) {
                    app.hubRepository.onLauncherResumed()
                    pagerAdapter.hubView?.onHubPageVisible()
                } else {
                    pagerAdapter.hubView?.closeInlineReply()
                    pagerAdapter.hubView?.closeFilterDrawer()
                }
                if (isEditMode && !dragController.isDragging && position < BB10PageIndicatorView.PAGE_FIRST_GRID) {
                    exitEditMode()
                }
            }

            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_IDLE && !isIndicatorScrubbing) {
                    val pos = flowPager.currentItem
                    latestPagerScrollPages = pos.toFloat()
                    bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, pos)
                    if (!hubScrubDismissing) {
                        applyHubRevealChrome(if (pos == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
                    }
                }
            }
        })
    }

    private fun applyHubRevealChrome(hubReveal: Float) {
        latestHubReveal = hubReveal
        val pagerW = flowPager.width.toFloat()
        val peelX = hubReveal * pagerW

        val dockManagedByFlow = ::homeFlowController.isInitialized && homeFlowController.isManagingDock
        if (isIndicatorScrubbing) {
            // Video 1: Keep full-width solid black bottom bar pinned cleanly on top across ALL pages
            bottomBar.animate().cancel()
            bottomBar.translationX = 0f
            bottomBar.translationY = 0f
            bottomBar.alpha = 1f
            bottomBar.visibility = View.VISIBLE
        } else if (!hubScrubDismissing) {
            bottomBar.translationX = peelX
            if (!dockManagedByFlow) {
                bottomBar.alpha = 1f
                bottomBar.visibility = if (hubReveal >= 0.999f) View.INVISIBLE else View.VISIBLE
            }
        }

        topScrim.translationX = peelX
        topScrim.alpha = 1f
        topScrim.visibility = if (hubReveal >= 0.999f) View.INVISIBLE else View.VISIBLE

        bottomScrim.translationX = peelX
        if (!dockManagedByFlow) {
            bottomScrim.alpha = 1f
            bottomScrim.visibility = if (hubReveal >= 0.999f) View.INVISIBLE else View.VISIBLE
        }

        updateSystemBarIconAppearance(onHub = hubReveal > 0.55f)
    }

    private fun updateSystemBarIconAppearance(onHub: Boolean) {
        val nightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val wantLightBars = onHub && !nightMode
        if (wantLightBars != lastLightStatusBars || !initialLandingDone) {
            lastLightStatusBars = wantLightBars
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = wantLightBars
                isAppearanceLightNavigationBars = wantLightBars
            }
        }
    }

    private fun setupBottomBar() {
        bottomBar.pageIndicator.onScrubStateChanged = { scrubbing ->
            isIndicatorScrubbing = scrubbing
            bottomBar.setScrubModeActive(scrubbing, animate = true)
            if (scrubbing) {
                lastScrubTargetPage = flowPager.currentItem
                hubScrubDismissing = false
                bottomBar.animate().cancel()
                applyHubRevealChrome(latestHubReveal)
            } else {
                val settlingOnHub = lastScrubTargetPage == BB10PageIndicatorView.PAGE_HUB
                if (settlingOnHub) {
                    hubScrubDismissing = true
                    bottomBar.animate()
                        .alpha(0f)
                        .setDuration(160L)
                        .setInterpolator(fastDecelerate)
                        .withEndAction {
                            hubScrubDismissing = false
                            applyHubRevealChrome(if (flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
                        }
                        .start()
                } else {
                    applyHubRevealChrome(latestHubReveal)
                }
            }
        }
        bottomBar.pageIndicator.onPageSelectedListener = { targetPage, fromScrub ->
            if (fromScrub) {
                lastScrubTargetPage = targetPage
                animatePagerScrubTo(targetPage)
            } else {
                cancelScrubPagerAnimator()
                flowPager.setCurrentItem(targetPage, true)
            }
        }
    }

    /**
     * Drives ViewPager2 smoothly across arbitrary page distances during Bottom Bar Scrub
     * (Video 1 `00:12`, `00:16`) without ViewPager2's multi-page jump stutter.
     */
    private fun animatePagerScrubTo(targetPage: Int) {
        val clampedTarget = targetPage.coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
        val pageWidth = flowPager.width
        if (pageWidth <= 0) {
            flowPager.setCurrentItem(clampedTarget, false)
            return
        }

        cancelScrubPagerAnimator()
        val startPages = latestPagerScrollPages
        val deltaPages = clampedTarget - startPages
        if (abs(deltaPages) < 0.01f) {
            if (flowPager.currentItem != clampedTarget) {
                flowPager.setCurrentItem(clampedTarget, false)
            }
            return
        }

        if (!flowPager.isFakeDragging) {
            flowPager.beginFakeDrag()
        }
        val totalDragPx = -deltaPages * pageWidth
        var prevDragPx = 0f
        scrubPagerAnimator = ValueAnimator.ofFloat(0f, totalDragPx).apply {
            duration = (135L + (abs(deltaPages) * 28f).toLong()).coerceAtMost(210L)
            interpolator = fastDecelerate
            addUpdateListener { anim ->
                val curPx = anim.animatedValue as Float
                val step = curPx - prevDragPx
                prevDragPx = curPx
                if (flowPager.isFakeDragging) {
                    flowPager.fakeDragBy(step)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var wasCancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    wasCancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    scrubPagerAnimator = null
                    if (flowPager.isFakeDragging) {
                        flowPager.endFakeDrag()
                    }
                    if (!wasCancelled && flowPager.currentItem != clampedTarget) {
                        flowPager.setCurrentItem(clampedTarget, false)
                    }
                }
            })
            start()
        }
    }

    private fun cancelScrubPagerAnimator() {
        scrubPagerAnimator?.cancel()
        scrubPagerAnimator = null
        if (::flowPager.isInitialized && flowPager.isFakeDragging) {
            flowPager.endFakeDrag()
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Intentionally disabled across LauncherActivity (Option 2):
                // blocks both hardware/3-button Back page-jumping and system back exit.
                // Folders, edit mode, and Hub drawer dismiss via tap-outside / UI controls,
                // while LauncherSettingsActivity retains standard Back navigation.
            }
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.appRepository.pages.collect { pages ->
                        latestPages = pages
                        if (dragController.isDragging) {
                            pendingAdapterRefreshAfterDrag = true
                        } else {
                            applyAdapterState()
                        }

                        folderOverlay.currentFolderId()?.let { openId ->
                            folderOverlay.refreshIfOpen(
                                app.appRepository.getFolderById(openId),
                                latestUnread,
                            )
                        }
                    }
                }

                launch {
                    app.appRepository.unreadPackages.collect { unread ->
                        latestUnread = unread
                        pagerAdapter.updateUnreadPackagesInPlace(unread)
                        bottomBar.pageIndicator.setHubUnread(latestHubUnreadCount > 0 || unread.isNotEmpty())

                        folderOverlay.currentFolderId()?.let { openId ->
                            folderOverlay.refreshIfOpen(
                                app.appRepository.getFolderById(openId),
                                unread,
                            )
                        }
                    }
                }

                launch {
                    app.hubRepository.uiState.collect { hubState ->
                        latestHubState = hubState
                        latestHubUnreadCount = hubState.totalUnreadCount
                        pagerAdapter.updateHubState(hubState)
                        homePeekOverlay.setUnreadCounts(
                            notifications = hubState.unreadNotificationCount,
                            sms = hubState.unreadSmsCount,
                            calls = hubState.unreadCallCount,
                        )
                        if (hubUnderlay.visibility == View.VISIBLE) {
                            hubUnderlay.bindState(hubState)
                        }
                        bottomBar.pageIndicator.setHubUnread(
                            hubState.totalUnreadCount > 0 || latestUnread.isNotEmpty(),
                        )
                    }
                }

                launch {
                    app.recentTasksRepository.tasks.collect { tasks ->
                        val hadTasks = previousTaskCount > 0
                        previousTaskCount = tasks.size
                        pagerAdapter.updateActiveFrames(tasks)

                        if (hadTasks &&
                            tasks.isEmpty() &&
                            !app.prefs.showWallpaperWhenEmpty &&
                            flowPager.currentItem == BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
                        ) {
                            flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_FIRST_GRID, true)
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
            val startPage = if (pendingRestoredPage >= 0) {
                pendingRestoredPage.coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
            } else {
                computeDefaultHomePage()
            }
            pendingRestoredPage = -1
            flowPager.setCurrentItem(startPage, false)
            flowPager.post { flowPager.requestTransform() }
            bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, startPage)
            applyHubRevealChrome(if (startPage == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
        } else {
            val clamped = prevPage.coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
            if (clamped != prevPage) {
                flowPager.setCurrentItem(clamped, false)
            }
            flowPager.post { flowPager.requestTransform() }
            bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, clamped)
        }
    }

    private fun computeDefaultHomePage(): Int {
        val activeFramesCount = app.recentTasksRepository.tasks.value.size
        return if (activeFramesCount == 0 && !app.prefs.showWallpaperWhenEmpty) {
            BB10PageIndicatorView.PAGE_FIRST_GRID
        } else {
            BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
        }
    }

    private fun navigateHomeDefault() {
        val target = computeDefaultHomePage()
        if (flowPager.currentItem == target && target == BB10PageIndicatorView.PAGE_ACTIVE_FRAMES) {
            flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_FIRST_GRID, true)
        } else {
            flowPager.setCurrentItem(target, true)
        }
    }

    private fun showEditModeBar(show: Boolean) {
        editModeBar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            editModeBar.post { pagerAdapter.setEditModeBarHeight(editModeBar.height) }
        } else {
            pagerAdapter.setEditModeBarHeight(0)
        }
    }

    private fun enterEditMode() {
        if (isEditMode) return
        isEditMode = true
        showEditModeBar(true)
        if (flowPager.currentItem < BB10PageIndicatorView.PAGE_FIRST_GRID) {
            flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_FIRST_GRID, true)
        }
        applyAdapterState()
    }

    private fun exitEditMode() {
        if (!isEditMode) return
        dragController.cancelDrag()
        isEditMode = false
        showEditModeBar(false)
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
                    // Rename updates flow automatically via observeState(); avoid redundant full rebinds
                }
            },
        )
    }

    private fun showHubItemMenu(item: HubItem) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()

        actions += getString(R.string.hub_action_open) to {
            app.hubRepository.openItem(this, item)
        }

        if (item.canInlineReply) {
            actions += getString(R.string.hub_reply_button) to {
                pagerAdapter.hubView?.openInlineReply(item)
            }
        }

        val quickActions = app.hubRepository.getQuickActions(item)
        for (qa in quickActions) {
            actions += qa.label to {
                app.hubRepository.triggerQuickAction(item, qa)
            }
        }

        if (!item.contactAddress.isNullOrBlank()) {
            if (item.source == HubSource.CALL || item.source == HubSource.SMS || item.source == HubSource.MMS) {
                actions += getString(R.string.hub_action_call_back, item.title) to {
                    app.hubRepository.openCallNumber(this, item.contactAddress)
                }
                actions += getString(R.string.hub_action_send_sms) to {
                    app.hubRepository.openSmsCompose(this, item.contactAddress)
                }
            }
        }

        val readLabel = if (item.isRead) {
            getString(R.string.hub_action_mark_unread)
        } else {
            getString(R.string.hub_action_mark_read)
        }
        actions += readLabel to {
            app.hubRepository.markRead(item, read = !item.isRead)
        }

        actions += getString(R.string.hub_action_filter_app, item.appName) to {
            app.hubRepository.setFilter(HubFilter.ByPackage(item.packageName, item.userId, item.appName))
        }

        actions += getString(R.string.hub_action_mute_app, item.appName) to {
            app.hubRepository.mutePackage(item.packageName)
            Toast.makeText(
                this,
                getString(R.string.hub_toast_muted, item.appName),
                Toast.LENGTH_SHORT,
            ).show()
        }

        actions += getString(R.string.hub_action_delete) to {
            app.hubRepository.deleteItem(item)
            pagerAdapter.hubView?.showUndoDeleteBar()
        }

        val labels = actions.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(labels) { _, which -> actions[which].second.invoke() }
            .show()
    }

    private fun showActiveFrameMenu(task: ActiveFrameTask) {
        val lockLabel = if (task.isLocked) {
            getString(R.string.frame_action_unlock)
        } else {
            getString(R.string.frame_action_lock)
        }

        val actions = mutableListOf<Pair<String, () -> Unit>>(
            lockLabel to { app.recentTasksRepository.toggleLock(task.packageName, task.userId) },
            getString(R.string.app_action_app_info) to {
                val entry = AppEntry(
                    componentName = task.componentName,
                    userHandle = UserHandle.of(task.userId),
                    userSerial = 0L,
                    label = task.title,
                    isSystemApp = false,
                )
                SystemActions.openAppInfo(this, entry)
            },
            getString(R.string.frame_action_close) to {
                app.recentTasksRepository.closeTask(task.taskId)
            },
        )

        if (app.recentTasksRepository.tasks.value.any { !it.isLocked }) {
            actions += getString(R.string.frame_action_close_all) to {
                app.recentTasksRepository.closeAllUnlockedTasks()
            }
        }

        val labels = actions.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(task.title)
            .setItems(labels) { _, which -> actions[which].second.invoke() }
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
        private const val STATE_CURRENT_PAGE = "state_current_page"
        const val EXTRA_TARGET_PAGE = "org.p26.bb10launcher.extra.TARGET_PAGE"
        const val EXTRA_SKIP_GESTURE_CONTRACT = "org.p26.bb10launcher.extra.SKIP_GESTURE_CONTRACT"
        const val TARGET_HUB = "hub"
        const val TARGET_ACTIVE_FRAMES = "active_frames"
        const val TARGET_APP_GRID = "app_grid"
    }
}
