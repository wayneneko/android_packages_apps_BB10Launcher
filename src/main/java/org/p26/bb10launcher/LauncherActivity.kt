/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityTaskManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.provider.ContactsContract
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.android.wm.shell.shared.split.SplitScreenConstants
import kotlinx.coroutines.launch
import org.p26.bb10launcher.hub.HubCalendarEvent
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubContactXRayResult
import org.p26.bb10launcher.hub.HubDeduplicator
import org.p26.bb10launcher.hub.HubFilter
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubOpenOutcome
import org.p26.bb10launcher.hub.HubPeekContentView
import org.p26.bb10launcher.hub.HubPeekService
import org.p26.bb10launcher.hub.HubUiState
import org.p26.bb10launcher.hub.HubWorkProfileGuard
import org.p26.bb10launcher.hub.SmsConversationHeaderInfo
import org.p26.bb10launcher.hub.SmsThreadBubble
import org.p26.bb10launcher.hub.UninstalledHubPackagePrompt
import org.p26.bb10launcher.hub.mail.MailHubController
import org.p26.bb10launcher.model.ActiveFrameTask
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.GridPage
import org.p26.bb10launcher.model.LauncherItem
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.model.SearchRepository
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.quickstep.BB10QuickstepHost
import org.p26.bb10launcher.quickstep.BB10QuickstepHostRegistry
import org.p26.bb10launcher.quickstep.BB10QuickstepService
import org.p26.bb10launcher.quickstep.BB10SystemUiBridge
import org.p26.bb10launcher.ui.activeframes.ActiveFrameCardView
import org.p26.bb10launcher.ui.activeframes.ActiveFrameExpandOverlayView
import org.p26.bb10launcher.ui.activeframes.ActiveFrameSplitDragController
import org.p26.bb10launcher.ui.activeframes.ActiveFramesPageView
import org.p26.bb10launcher.ui.activeframes.PassportFramesLayout
import org.p26.bb10launcher.ui.bottombar.BottomBarView
import org.p26.bb10launcher.ui.flow.BB10HomeFlowController
import org.p26.bb10launcher.ui.flow.BB10HomePeekOverlayView
import org.p26.bb10launcher.ui.grid.AppGridPageView
import org.p26.bb10launcher.ui.grid.AppIconView
import org.p26.bb10launcher.ui.grid.DragController
import org.p26.bb10launcher.ui.grid.DragLayerLayout
import org.p26.bb10launcher.ui.grid.FolderOverlayView
import org.p26.bb10launcher.ui.hub.HubCategoryIcons
import org.p26.bb10launcher.ui.hub.HubPageView
import org.p26.bb10launcher.ui.pager.BB10FlowPageTransformer
import org.p26.bb10launcher.ui.pager.BB10FlowPagerAdapter
import org.p26.bb10launcher.ui.pager.BB10PageIndicatorView
import org.p26.bb10launcher.ui.search.UniversalSearchOverlayView
import org.p26.bb10launcher.ui.settings.LauncherSettingsActivity
import org.p26.bb10launcher.util.SystemActions
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Main BB10 Home Activity implementing the 3-zone horizontal BlackBerry Flow:
 *   [Page 0: BlackBerry Hub] <-> [Page 1: Active Frames (Home)] <-> [Page 2..N: Flat App Grid]
 */
class LauncherActivity : AppCompatActivity(), BB10QuickstepHost {

    private val app: BB10LauncherApplication
        get() = application as BB10LauncherApplication

    private lateinit var dragLayer: DragLayerLayout
    private lateinit var hubUnderlay: HubPeekContentView
    private lateinit var topScrim: View
    private lateinit var bottomScrim: View
    private lateinit var mainContent: View
    private lateinit var editModeBar: View
    private lateinit var editModeDoneBtn: View
    private lateinit var splitStagingBar: View
    private lateinit var splitStagingIcon: ImageView
    private lateinit var splitStagingHint: TextView
    private lateinit var splitStagingCancelBtn: View
    private lateinit var flowPager: ViewPager2
    private lateinit var bottomBar: BottomBarView
    private lateinit var homePeekOverlay: BB10HomePeekOverlayView
    private lateinit var folderOverlay: FolderOverlayView
    private lateinit var universalSearchOverlay: UniversalSearchOverlayView
    private lateinit var dragOverlayContainer: FrameLayout
    private lateinit var cardExpandOverlay: ActiveFrameExpandOverlayView

    private var hiddenExpandSourceCard: View? = null
    private var backPressedCallback: OnBackPressedCallback? = null

    private lateinit var pagerAdapter: BB10FlowPagerAdapter
    private lateinit var dragController: DragController
    private lateinit var splitDragController: ActiveFrameSplitDragController
    private lateinit var homeFlowController: BB10HomeFlowController

    private data class SplitStageSelection(
        val taskId: Int,
        val userId: Int,
        val packageName: String,
        var title: String,
        var icon: Bitmap,
        val desiredStagePosition: Int,
        var seenInTaskList: Boolean,
        val createdAtUptimeMs: Long,
    )

    private var stagedSplitSelection: SplitStageSelection? = null
    private val isSplitStagingActive: Boolean
        get() = stagedSplitSelection != null

    @Volatile
    private var isResumedState: Boolean = false

    @Volatile
    private var hasWindowFocusState: Boolean = false

    @Volatile
    private var inAppPeekStageActive: Boolean = false

    private val inAppHubClipRect = Rect()

    private val bb10UiModeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            syncBb10UiModeBindings()
        }
    }

    private var isEditMode: Boolean = false
    private var initialLandingDone: Boolean = false
    private var pendingRestoredPage: Int = -1
    private var latestPages: List<GridPage> = emptyList()
    private var latestUnread: Set<String> = emptySet()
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
    private var isHubDetailFlagSecure: Boolean = false
    private var latestHubReveal: Float = 0f
    private var latestPagerScrollPages: Float = BB10PageIndicatorView.PAGE_ACTIVE_FRAMES.toFloat()
    private var scrubPagerAnimator: ValueAnimator? = null
    private var hubScrubDismissAnimator: ValueAnimator? = null
    private val fastDecelerate = DecelerateInterpolator()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingLaunchEntryKey: String? = null
    private var pendingLaunchDispatched: Boolean = false
    private var hasPausedSinceLaunchDispatched: Boolean = false
    private var hasStoppedSinceLaunchDispatched: Boolean = false
    private var launchDispatchedUptimeMs: Long = 0L
    private var cardExpandStartedUptimeMs: Long = 0L
    private var pendingLaunchRunnable: Runnable? = null
    private var pendingLaunchFocusCheckRunnable: Runnable? = null
    private var pendingPlaceholderCleanupRunnable: Runnable? = null
    private var pendingMinimizeLandingTimeoutRunnable: Runnable? = null
    private var unlockReceiverRegistered: Boolean = false
    private var packageRemovedReceiverRegistered: Boolean = false
    private var launcherAppsUninstallCallbackRegistered: Boolean = false
    private var showingUninstallPromptKey: String? = null
    private var activeUninstallPromptDialog: AlertDialog? = null

    private val hubUninstallLauncherCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String, user: UserHandle) {
            app.hubRepository.onPackageUninstalled(packageName, user.identifier)
        }

        override fun onPackageAdded(packageName: String, user: UserHandle) {
            app.hubRepository.reconcileUninstalledPackagesAsync()
        }

        override fun onPackageChanged(packageName: String, user: UserHandle) = Unit

        override fun onPackagesAvailable(
            packageNames: Array<out String>,
            user: UserHandle,
            replacing: Boolean,
        ) {
            if (!replacing) {
                app.hubRepository.reconcileUninstalledPackagesAsync()
            }
        }

        override fun onPackagesUnavailable(
            packageNames: Array<out String>,
            user: UserHandle,
            replacing: Boolean,
        ) = Unit
    }

    private val packageRemovedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_PACKAGE_REMOVED) return
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            if (intent.getBooleanExtra(Intent.EXTRA_ARCHIVAL, false)) return
            val pkg = intent.data?.schemeSpecificPart?.trim().orEmpty()
            if (pkg.isEmpty()) return
            val uid = intent.getIntExtra(Intent.EXTRA_UID, -1)
            val userId = if (uid >= 0) {
                UserHandle.getUserHandleForUid(uid).identifier
            } else {
                Process.myUserHandle().identifier
            }
            app.hubRepository.onPackageUninstalled(pkg, userId)
        }
    }

    private val userUnlockAndProfileReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action
            if (action == Intent.ACTION_SCREEN_OFF) {
                if (app.prefs.hubReturnDefaultOnIdle) {
                    app.hubRepository.onHubIdleTimeoutIfConfigured()
                    if (::pagerAdapter.isInitialized) {
                        pagerAdapter.hubView?.onIdleResetIfNeeded()
                    }
                }
                return
            }
            if (action == Intent.ACTION_DATE_CHANGED ||
                action == Intent.ACTION_TIME_CHANGED ||
                action == Intent.ACTION_TIMEZONE_CHANGED
            ) {
                app.checkCalendarIconRollover()
                return
            }
            app.syncIconPackFromSettings(forceReload = true)
            app.iconLoader.clearCache()
            app.appRepository.reloadApps()
            if (::bottomBar.isInitialized) {
                bindBottomBarShortcuts()
                ensureBottomBarInvariant(snapExitAnim = false)
            }
        }
    }

    private val hubPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        app.hubRepository.refreshNow()
        app.searchRepository.refreshContactsIfPermitted()
        if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
            universalSearchOverlay.refreshResults()
        }
    }

    private val richComposeAttachmentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            if (::pagerAdapter.isInitialized) {
                pagerAdapter.hubView?.onAttachmentUriPicked(uri)
            }
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            LauncherPrefs.KEY_GRID_SPEC -> {
                app.appRepository.refreshForGridSpecChange()
            }
            LauncherPrefs.KEY_LEFT_SHORTCUT, LauncherPrefs.KEY_RIGHT_SHORTCUT -> {
                if (::bottomBar.isInitialized) {
                    bindBottomBarShortcuts()
                    ensureBottomBarInvariant(snapExitAnim = false)
                }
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
        splitStagingBar = findViewById(R.id.split_staging_bar)
        splitStagingIcon = findViewById(R.id.split_staging_icon)
        splitStagingHint = findViewById(R.id.split_staging_hint)
        splitStagingCancelBtn = findViewById(R.id.split_staging_cancel)
        flowPager = findViewById(R.id.flow_pager)
        bottomBar = findViewById(R.id.bottom_bar)
        homePeekOverlay = findViewById(R.id.home_flow_peek_overlay)
        folderOverlay = findViewById(R.id.folder_overlay)
        universalSearchOverlay = findViewById(R.id.universal_search_overlay)
        dragOverlayContainer = findViewById(R.id.drag_overlay_container)
        cardExpandOverlay = ActiveFrameExpandOverlayView(this)
        dragOverlayContainer.addView(
            cardExpandOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        hubUnderlay.configure(app.iconLoader)
        homePeekOverlay.setSystemUiOwnsDateHeader(app.prefs.isBB10UiEnabled())

        setupDragController()
        setupSplitDragController()
        setupHomeFlowController()
        setupFlowPager()
        setupUniversalSearch()
        setupWindowInsets()
        setupBottomBar()
        setupBackHandler()
        observeState()

        editModeDoneBtn.setOnClickListener { exitEditMode() }
        splitStagingCancelBtn.setOnClickListener { clearSplitStagingMode() }
        app.prefs.registerListener(prefsListener)
        registerUnlockAndProfileReceiver()
        registerPackageUninstallListeners()
        BB10QuickstepHostRegistry.registerHost(this)

        // Attach Phase 2 Native Open-Protocol Email Engine into HubRepository
        val mailController = MailHubController.getInstance(this)
        app.hubRepository.attachExternalMailBridge(mailController)
        mailController.startBackgroundSyncAndIdle()

        val openMailAccounts = consumeOpenMailAccountsFlag(intent)
        val isInitialTransientPeek = consumeTransientInAppPeekFlag(intent)
        if (isInitialTransientPeek && BB10QuickstepService.isInAppPeekStageRunning()) {
            initialLandingDone = true
            jumpToPageImmediate(computeDefaultHomePage())
            enterInAppPeekStage()
        } else {
            applyTargetPageFromIntent(intent, smooth = false)
            applyStageSplitFromIntentIfPresent(intent)
            ensureBottomBarInvariant(snapExitAnim = true)
            if (openMailAccounts) {
                jumpToPageImmediate(BB10PageIndicatorView.PAGE_HUB)
                flowPager.post {
                    pagerAdapter.hubView?.openMailAccountSetup()
                }
            }
        }
    }

    private fun registerUnlockAndProfileReceiver() {
        if (unlockReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
            addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
            addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE)
            addAction(Intent.ACTION_PROFILE_AVAILABLE)
            addAction(Intent.ACTION_PROFILE_UNAVAILABLE)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        try {
            ContextCompat.registerReceiver(
                this,
                userUnlockAndProfileReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            unlockReceiverRegistered = true
        } catch (_: Exception) {
            // Ignore if registration fails
        }
    }

    private fun registerPackageUninstallListeners() {
        if (!launcherAppsUninstallCallbackRegistered) {
            try {
                getSystemService(LauncherApps::class.java)
                    ?.registerCallback(hubUninstallLauncherCallback, mainHandler)
                launcherAppsUninstallCallbackRegistered = true
            } catch (_: Exception) {
                // Ignore if registration fails
            }
        }
        if (!packageRemovedReceiverRegistered) {
            val pkgFilter = IntentFilter(Intent.ACTION_PACKAGE_REMOVED).apply {
                addDataScheme("package")
            }
            try {
                ContextCompat.registerReceiver(
                    this,
                    packageRemovedReceiver,
                    pkgFilter,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                packageRemovedReceiverRegistered = true
            } catch (_: Exception) {
                // Ignore if registration fails
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::flowPager.isInitialized) {
            outState.putInt(STATE_CURRENT_PAGE, flowPager.currentItem)
        }
    }

    override fun onRestart() {
        super.onRestart()
        // Reset the full-screen expanded card overlay BEFORE the launcher becomes visible again
        // (we intentionally kept it opaque through onStop() so cold-starting apps never expose
        // HOME while waiting for their first real frame to draw).
        if (pendingLaunchDispatched ||
            (::cardExpandOverlay.isInitialized && cardExpandOverlay.isExpanding)
        ) {
            cancelPendingHomeLaunch(clearPlaceholder = true)
        }
    }

    override fun onStart() {
        super.onStart()
        try {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(LauncherPrefs.SECURE_KEY_BB10_UI_ENABLED),
                false,
                bb10UiModeObserver,
            )
        } catch (_: Exception) {
            // Ignore if observer registration fails
        }
        syncBb10UiModeBindings()
    }

    override fun onResume() {
        super.onResume()
        isResumedState = true
        hasWindowFocusState = hasWindowFocus()
        val elapsedSinceDispatch = SystemClock.uptimeMillis() - launchDispatchedUptimeMs
        if (pendingLaunchDispatched &&
            ::cardExpandOverlay.isInitialized &&
            cardExpandOverlay.isExpanding &&
            (hasStoppedSinceLaunchDispatched ||
                hasPausedSinceLaunchDispatched ||
                elapsedSinceDispatch >= RESUME_OVERLAY_GRACE_MS)
        ) {
            cancelPendingHomeLaunch(clearPlaceholder = true)
        }
        syncBb10UiModeBindings()
        app.syncIconPackFromSettings(forceReload = false)
        app.checkCalendarIconRollover()
        syncSystemBackGestureExclusion()
        if (app.appRepository.allApps.value.isEmpty()) {
            app.appRepository.reloadApps()
        }
        bindBottomBarShortcuts()
        if (inAppPeekStageActive && !BB10QuickstepService.isInAppPeekStageRunning()) {
            exitInAppPeekStageVisuals()
        }
        if (!inAppPeekStageActive) {
            ensureBottomBarInvariant(snapExitAnim = true)
        }
        if (app.prefs.isBB10UiEnabled()) {
            app.recentTasksRepository.refreshNow()
            app.hubRepository.onLauncherResumed()
            MailHubController.getInstance(this).onAppResumed()
        }
        app.searchRepository.refreshContactsIfPermitted()
        if (!inAppPeekStageActive &&
            ::flowPager.isInitialized &&
            flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB &&
            ::pagerAdapter.isInitialized
        ) {
            pagerAdapter.hubView?.onHostResumedOnHub()
        }
        if (!inAppPeekStageActive &&
            (pendingFullHubNotify ||
                (::flowPager.isInitialized && flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB))
        ) {
            dispatchFullHubVisibleAfterDraw()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        hasWindowFocusState = hasFocus
        if (hasFocus) {
            val elapsedSinceDispatch = SystemClock.uptimeMillis() - launchDispatchedUptimeMs
            if (pendingLaunchDispatched &&
                ::cardExpandOverlay.isInitialized &&
                cardExpandOverlay.isExpanding &&
                (hasStoppedSinceLaunchDispatched ||
                    hasPausedSinceLaunchDispatched ||
                    elapsedSinceDispatch >= NO_PAUSE_LAUNCH_FALLBACK_MS)
            ) {
                cancelPendingHomeLaunch(clearPlaceholder = true)
            }
            if (inAppPeekStageActive && !BB10QuickstepService.isInAppPeekStageRunning()) {
                exitInAppPeekStageVisuals()
            }
            if (!inAppPeekStageActive) {
                ensureBottomBarInvariant(snapExitAnim = false)
            }
        }
    }

    override fun onPause() {
        isResumedState = false
        if (::pagerAdapter.isInitialized) {
            pagerAdapter.hubView?.onHostPaused()
        }
        if (pendingLaunchDispatched) {
            hasPausedSinceLaunchDispatched = true
        } else {
            cancelPendingHomeLaunch(clearPlaceholder = true)
        }
        cancelHubScrubDismissAnimator()
        bottomBar.pageIndicator.cancelScrubIfActive()
        if (isIndicatorScrubbing) {
            isIndicatorScrubbing = false
            bottomBar.setScrubModeActive(false, animate = false)
        }
        if (!inAppPeekStageActive) {
            homeFlowController.cancelImmediately()
        }
        if (::splitDragController.isInitialized) {
            splitDragController.cancel()
        }
        super.onPause()
    }

    private fun syncBb10UiModeBindings() {
        val enabled = app.prefs.isBB10UiEnabled()
        if (::homePeekOverlay.isInitialized) {
            homePeekOverlay.setSystemUiOwnsDateHeader(enabled)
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
        isResumedState = false
        hasWindowFocusState = false
        if (inAppPeekStageActive) {
            exitInAppPeekStageVisuals()
        }
        pendingLaunchFocusCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLaunchFocusCheckRunnable = null
        pendingMinimizeLandingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingMinimizeLandingTimeoutRunnable = null
        if (pendingLaunchDispatched) {
            // Keep cardExpandOverlay solid full-screen across onStop()! On cold launches with
            // SplashScreen suppressed, ATM sends onStop() as soon as the target activity resumes,
            // ~200-400ms BEFORE its first frame finishes drawing and BEFORE the WM transition
            // finishes; resetting here would redraw exposed HOME directly underneath the fade-in.
            // onRestart() / onNewIntent() / onResume() will reset it cleanly before HOME reappears.
            hasStoppedSinceLaunchDispatched = true
            pendingPlaceholderCleanupRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingPlaceholderCleanupRunnable = null
        } else {
            cancelPendingHomeLaunch(clearPlaceholder = true)
        }
        if (::pagerAdapter.isInitialized) {
            pagerAdapter.activeFramesView?.finishMinimizeLanding()
        }
        cancelScrubPagerAnimator()
        cancelHubScrubDismissAnimator()
        bottomBar.pageIndicator.cancelScrubIfActive()
        isIndicatorScrubbing = false
        bottomBar.ensureIdleState(snapOngoingExitAnimation = true)
        if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
            universalSearchOverlay.close(animate = false)
        }
        homeFlowController.cancelImmediately()
        dragController.cancelDrag()
        if (::splitDragController.isInitialized) {
            splitDragController.cancel()
        }
        if (isSplitStagingActive) {
            clearSplitStagingMode()
        }
        if (::flowPager.isInitialized) {
            if (flowPager.scrollState != ViewPager2.SCROLL_STATE_IDLE) {
                flowPager.setCurrentItem(flowPager.currentItem, false)
            }
            val cur = flowPager.currentItem
            latestPagerScrollPages = cur.toFloat()
            bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, cur)
            applyHubRevealChrome(if (cur == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
        }
        try {
            contentResolver.unregisterContentObserver(bb10UiModeObserver)
        } catch (_: Exception) {
            // Ignore
        }
        super.onStop()
    }

    override fun onDestroy() {
        BB10QuickstepHostRegistry.unregisterHost(this)
        isResumedState = false
        hasWindowFocusState = false
        inAppPeekStageActive = false
        cancelPendingHomeLaunch(clearPlaceholder = true)
        cancelScrubPagerAnimator()
        cancelHubScrubDismissAnimator()
        pendingMinimizeLandingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingMinimizeLandingTimeoutRunnable = null
        if (::splitDragController.isInitialized) {
            splitDragController.cancel()
        }
        if (isSplitStagingActive) {
            clearSplitStagingMode()
        }
        homeFlowController.cancelImmediately()
        activeUninstallPromptDialog?.takeIf { it.isShowing }?.dismiss()
        activeUninstallPromptDialog = null
        showingUninstallPromptKey = null
        if (launcherAppsUninstallCallbackRegistered) {
            launcherAppsUninstallCallbackRegistered = false
            try {
                getSystemService(LauncherApps::class.java)
                    ?.unregisterCallback(hubUninstallLauncherCallback)
            } catch (_: Exception) {
                // Ignore
            }
        }
        if (packageRemovedReceiverRegistered) {
            packageRemovedReceiverRegistered = false
            try {
                unregisterReceiver(packageRemovedReceiver)
            } catch (_: Exception) {
                // Ignore
            }
        }
        if (unlockReceiverRegistered) {
            unlockReceiverRegistered = false
            try {
                unregisterReceiver(userUnlockAndProfileReceiver)
            } catch (_: Exception) {
                // Ignore
            }
        }
        app.prefs.unregisterListener(prefsListener)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val isTransientInAppPeek = consumeTransientInAppPeekFlag(intent)
        cancelPendingHomeLaunch(clearPlaceholder = true)
        cancelScrubPagerAnimator()
        cancelHubScrubDismissAnimator()
        bottomBar.pageIndicator.cancelScrubIfActive()
        isIndicatorScrubbing = false
        bottomBar.ensureIdleState(snapOngoingExitAnimation = true)
        if (!isTransientInAppPeek || !inAppPeekStageActive) {
            homeFlowController.cancelImmediately()
        }
        if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
            universalSearchOverlay.close(animate = false)
        }
        if (folderOverlay.isOpen) {
            folderOverlay.dismiss()
        }
        if (isEditMode) {
            exitEditMode()
        }
        if (::splitDragController.isInitialized) {
            splitDragController.cancel()
        }

        if (app.prefs.isBB10UiEnabled()) {
            app.recentTasksRepository.refreshNow()
        }

        if (isTransientInAppPeek) {
            initialLandingDone = true
            if (BB10QuickstepService.isInAppPeekStageRunning()) {
                if (!inAppPeekStageActive) {
                    enterInAppPeekStage()
                }
            } else {
                // Delayed PendingIntent arrived after the recents gesture already cancelled or
                // settled: never re-enter inAppPeekStageActive (which hides mainContent at alpha=0).
                if (inAppPeekStageActive) {
                    exitInAppPeekStageVisuals()
                }
                ensureBottomBarInvariant(snapExitAnim = true)
            }
            return
        }

        if (inAppPeekStageActive) {
            exitInAppPeekStageVisuals()
        }

        val openMailAccounts = consumeOpenMailAccountsFlag(intent)
        val enteredStageSplit = applyStageSplitFromIntentIfPresent(intent)
        if (!enteredStageSplit && isSplitStagingActive) {
            clearSplitStagingMode()
        }
        val canSmooth = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            hasWindowFocus() &&
            !intent.getBooleanExtra(EXTRA_SKIP_GESTURE_CONTRACT, false)
        intent.removeExtra(EXTRA_SKIP_GESTURE_CONTRACT)
        if (openMailAccounts) {
            jumpToPageImmediate(BB10PageIndicatorView.PAGE_HUB)
            flowPager.post {
                pagerAdapter.hubView?.openMailAccountSetup()
            }
        } else if (!applyTargetPageFromIntent(intent, smooth = canSmooth)) {
            if (enteredStageSplit) {
                jumpToPageImmediate(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES)
            } else {
                navigateHomeDefault(smooth = canSmooth)
            }
        }
        ensureBottomBarInvariant(snapExitAnim = true)
    }

    private fun consumeOpenMailAccountsFlag(intent: Intent?): Boolean {
        if (intent == null) return false
        val open = intent.getBooleanExtra(LauncherSettingsActivity.EXTRA_OPEN_MAIL_ACCOUNTS, false)
        if (open) {
            intent.removeExtra(LauncherSettingsActivity.EXTRA_OPEN_MAIL_ACCOUNTS)
        }
        return open
    }

    private fun consumeTransientInAppPeekFlag(intent: Intent?): Boolean {
        if (intent == null) return false
        val transient = intent.getBooleanExtra(EXTRA_TRANSIENT_IN_APP_PEEK, false) ||
            intent.getBooleanExtra(EXTRA_TRANSIENT_IN_APP_PEEK_ALT, false)
        if (transient) {
            intent.removeExtra(EXTRA_TRANSIENT_IN_APP_PEEK)
            intent.removeExtra(EXTRA_TRANSIENT_IN_APP_PEEK_ALT)
        }
        return transient
    }

    private fun jumpToPageImmediate(pageIndex: Int) {
        val clamped = pageIndex.coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
        flowPager.setCurrentItem(clamped, false)
        latestPagerScrollPages = clamped.toFloat()
        if (flowPager.width > 0 && flowPager.height > 0) {
            val wSpec = View.MeasureSpec.makeMeasureSpec(flowPager.width, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(flowPager.height, View.MeasureSpec.EXACTLY)
            flowPager.measure(wSpec, hSpec)
            flowPager.layout(flowPager.left, flowPager.top, flowPager.right, flowPager.bottom)
            (flowPager.getChildAt(0) as? View)?.let { rv ->
                rv.measure(wSpec, hSpec)
                rv.layout(0, 0, flowPager.width, flowPager.height)
            }
        }
        flowPager.requestTransform()
        pagerAdapter.hubView?.let { hub ->
            if (clamped == BB10PageIndicatorView.PAGE_HUB) {
                hub.alpha = 1f
                hub.translationX = 0f
                hub.translationZ = 0f
                hub.clipBounds = null
                hub.setRevealOverlay(1f, -1f)
            } else {
                hub.alpha = 0f
                hub.translationX = 0f
                hub.translationZ = 0f
                hub.clipBounds = null
                hub.setRevealOverlay(0f, -1f)
            }
        }
        pagerAdapter.activeFramesView?.let { home ->
            home.clipBounds = null
            home.translationX = 0f
            home.translationZ = 0f
            home.scaleX = 1f
            home.scaleY = 1f
            home.alpha = 1f
        }
        flowPager.post {
            if (!isDestroyed) {
                flowPager.requestTransform()
            }
        }
        bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, clamped)
        applyHubRevealChrome(if (clamped == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
    }

    private fun applyTargetPageFromIntent(intent: Intent?, smooth: Boolean): Boolean {
        if (intent == null) return false
        val target = intent.getStringExtra(EXTRA_TARGET_PAGE)
            ?: intent.getStringExtra(EXTRA_QUICKSTEP_TARGET_PAGE)
            ?: return false
        intent.removeExtra(EXTRA_TARGET_PAGE)
        intent.removeExtra(EXTRA_QUICKSTEP_TARGET_PAGE)
        val pageIndex = when (target) {
            TARGET_HUB -> BB10PageIndicatorView.PAGE_HUB
            TARGET_ACTIVE_FRAMES -> BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
            TARGET_APP_GRID -> BB10PageIndicatorView.PAGE_FIRST_GRID
            else -> return false
        }
        initialLandingDone = true
        if (smooth && flowPager.currentItem != pageIndex) {
            flowPager.setCurrentItem(pageIndex, true)
        } else {
            jumpToPageImmediate(pageIndex)
        }
        if (pageIndex == BB10PageIndicatorView.PAGE_HUB) {
            pendingFullHubNotify = true
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                dispatchFullHubVisibleAfterDraw()
            }
        }
        return true
    }

    // --- BB10QuickstepHost implementation (in-process QuickStep stage & Slot-0 handoff) ---

    private inline fun runOnMainInline(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post {
                if (!isDestroyed) {
                    block()
                }
            }
        }
    }

    override fun isHomeResumed(): Boolean {
        return !isFinishing && !isDestroyed && isResumedState
    }

    override fun isHomeResumedAndWindowFocused(): Boolean {
        return !isFinishing &&
            !isDestroyed &&
            !inAppPeekStageActive &&
            isResumedState &&
            hasWindowFocusState
    }

    override fun ensureHomeInteractiveIfIdle() {
        runOnMainInline {
            healStuckInteractiveStateIfNeeded(fromTouchDown = false)
        }
    }

    override fun dump(
        prefix: String,
        fd: FileDescriptor?,
        writer: PrintWriter,
        args: Array<out String>?,
    ) {
        writer.println("${prefix}BB10LauncherState:")
        writer.println("${prefix}  isUserInputEnabled=${if (::flowPager.isInitialized) flowPager.isUserInputEnabled else true}")
        writer.println("${prefix}  inAppPeekStageActive=$inAppPeekStageActive")
        writer.println("${prefix}  currentPage=${if (::flowPager.isInitialized) flowPager.currentItem else -1}")
        writer.println("${prefix}  isFakeDragging=${if (::flowPager.isInitialized) flowPager.isFakeDragging else false}")
        writer.println("${prefix}  isSettling=${if (::homeFlowController.isInitialized) homeFlowController.isSettling else false}")
        writer.println("${prefix}  isHandlingGesture=${if (::homeFlowController.isInitialized) homeFlowController.isHandlingGesture else false}")
        writer.println("${prefix}  mainContentAlpha=${if (::mainContent.isInitialized) mainContent.alpha else -1f}")
        writer.println("${prefix}  isResumedState=$isResumedState")
        writer.println("${prefix}  hasWindowFocusState=$hasWindowFocusState")
        super.dump(prefix, fd, writer, args)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            BB10QuickstepService.fastFinishOrCleanupOnHomeTouchDown()
            if (::homeFlowController.isInitialized && homeFlowController.isSettling) {
                homeFlowController.fastFinishSettling()
            }
            healStuckInteractiveStateIfNeeded(fromTouchDown = true)
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Deterministic self-healing watchdog executed on every `ACTION_DOWN` (and when QuickStep
     * yields to Home) so `LauncherActivity` can NEVER remain non-interactive due to a stale
     * `inAppPeekStageActive` flag, an orphaned `cardExpandOverlay`, a stuck `FakeDrag` /
     * `isUserInputEnabled = false` on `flowPager`, or `mainContent.alpha == 0f`.
     */
    private fun healStuckInteractiveStateIfNeeded(fromTouchDown: Boolean) {
        if (isFinishing || isDestroyed) return

        if (inAppPeekStageActive && !BB10QuickstepService.isInAppPeekStageRunning()) {
            Log.w(TAG, "Self-healing stale inAppPeekStageActive (fromTouchDown=$fromTouchDown)")
            exitInAppPeekStageVisuals()
            ensureBottomBarInvariant(snapExitAnim = true)
        }

        if (::cardExpandOverlay.isInitialized && cardExpandOverlay.isExpanding) {
            val now = SystemClock.uptimeMillis()
            val expandAgeMs = if (cardExpandStartedUptimeMs > 0L) {
                now - cardExpandStartedUptimeMs
            } else {
                Long.MAX_VALUE
            }
            val dispatchAgeMs = if (launchDispatchedUptimeMs > 0L) {
                now - launchDispatchedUptimeMs
            } else {
                0L
            }
            val returnedFromLaunchedApp = isResumedState &&
                (hasPausedSinceLaunchDispatched || hasStoppedSinceLaunchDispatched)
            val launchStalledOnHome = pendingLaunchDispatched &&
                dispatchAgeMs >= NO_PAUSE_LAUNCH_FALLBACK_MS
            val expandOrphaned = !pendingLaunchDispatched &&
                pendingLaunchRunnable == null &&
                expandAgeMs > ActiveFrameExpandOverlayView.EXPAND_DURATION_MS + 150L
            if (returnedFromLaunchedApp || launchStalledOnHome || expandOrphaned) {
                Log.w(TAG, "Self-healing stale cardExpandOverlay (returned=$returnedFromLaunchedApp stalled=$launchStalledOnHome orphaned=$expandOrphaned)")
                cancelPendingHomeLaunch(clearPlaceholder = true)
            }
        }

        if (::flowPager.isInitialized && scrubPagerAnimator == null && flowPager.isFakeDragging) {
            cancelScrubPagerAnimator(snapToNearestPage = true)
        }

        if (isIndicatorScrubbing &&
            ::bottomBar.isInitialized &&
            !bottomBar.pageIndicator.isScrubActive
        ) {
            isIndicatorScrubbing = false
            bottomBar.ensureIdleState(snapOngoingExitAnimation = true)
        }

        val activelyDraggingIcon = ::dragController.isInitialized && dragController.isDragging
        val activelyDraggingSplitCard =
            ::splitDragController.isInitialized && splitDragController.isSessionActive
        val activelyHandlingFlow = ::homeFlowController.isInitialized && homeFlowController.isHandlingGesture
        if (!inAppPeekStageActive &&
            !activelyDraggingIcon &&
            !activelyDraggingSplitCard &&
            !activelyHandlingFlow &&
            ::flowPager.isInitialized
        ) {
            if (!flowPager.isUserInputEnabled) {
                Log.w(TAG, "Self-healing flowPager.isUserInputEnabled=false")
                flowPager.isUserInputEnabled = true
            }
            if (flowPager.alpha < 0.99f ||
                abs(flowPager.scaleX - 1f) > 0.01f ||
                abs(flowPager.scaleY - 1f) > 0.01f ||
                abs(flowPager.translationX) > 0.5f ||
                abs(flowPager.translationY) > 0.5f ||
                flowPager.clipBounds != null
            ) {
                flowPager.alpha = 1f
                flowPager.scaleX = 1f
                flowPager.scaleY = 1f
                flowPager.translationX = 0f
                flowPager.translationY = 0f
                flowPager.clipBounds = null
            }
        }

        val expandingCard = ::cardExpandOverlay.isInitialized && cardExpandOverlay.isExpanding
        if (!inAppPeekStageActive &&
            !expandingCard &&
            !activelyHandlingFlow &&
            ::mainContent.isInitialized &&
            (mainContent.visibility != View.VISIBLE ||
                mainContent.alpha < 0.99f ||
                abs(mainContent.scaleX - 1f) > 0.01f ||
                abs(mainContent.scaleY - 1f) > 0.01f)
        ) {
            mainContent.visibility = View.VISIBLE
            mainContent.alpha = 1f
            mainContent.scaleX = 1f
            mainContent.scaleY = 1f
            mainContent.translationX = 0f
            mainContent.translationY = 0f
        }
    }

    override fun onInAppPeekStarted() {
        runOnMainInline {
            enterInAppPeekStage()
        }
    }

    override fun onInAppPeekProgress(
        verticalProgress: Float,
        curtainX: Float,
        bellAlpha: Float,
        dateAlpha: Float,
    ) {
        runOnMainInline {
            if (!::dragLayer.isInitialized) return@runOnMainInline
            if (!inAppPeekStageActive) {
                enterInAppPeekStage()
            }
            val w = dragLayer.width.toFloat().coerceAtLeast(1f)
            val h = dragLayer.height
            val vp = verticalProgress.coerceIn(0f, 1f)
            val cx = curtainX.coerceIn(0f, w)
            val revealFrac = (cx / w).coerceIn(0f, 1f)

            mainContent.visibility = View.VISIBLE
            mainContent.alpha = 0f
            bottomScrim.visibility = View.INVISIBLE
            topScrim.translationX = cx
            topScrim.alpha = 1f
            topScrim.visibility = if (cx >= w - 1f) View.INVISIBLE else View.VISIBLE

            if (cx > 1f && h > 0) {
                if (hubUnderlay.visibility != View.VISIBLE) {
                    hubUnderlay.applySystemInsets(latestTopInsetPx, latestBottomInsetPx)
                    hubUnderlay.bindState(latestHubState)
                    hubUnderlay.visibility = View.VISIBLE
                }
                inAppHubClipRect.set(0, 0, cx.roundToInt(), h)
                hubUnderlay.clipBounds = inAppHubClipRect
                val hubDim = 0.34f * (1f - ((revealFrac - 0.15f) / 0.45f).coerceIn(0f, 1f))
                hubUnderlay.setDimFraction(hubDim)
            } else {
                hubUnderlay.clipBounds = null
                if (hubUnderlay.visibility != View.GONE) {
                    hubUnderlay.visibility = View.GONE
                }
            }

            val contentScale = 1f + (0.68f - 1f) * vp
            val rightScrimAlpha = if (cx > 1f) {
                0.48f * ((revealFrac - 0.14f) / 0.58f).coerceIn(0f, 1f)
            } else {
                0f
            }
            homePeekOverlay.updateVisuals(
                contentScale = contentScale,
                bellAlpha = bellAlpha,
                curtainX = cx,
                rightScrimAlpha = rightScrimAlpha,
                dateAlpha = dateAlpha,
                solidDateBarAlpha = 0f,
                shadowStrengthScale = 1f,
            )
        }
    }

    override fun onInAppPeekCancelled() {
        runOnMainInline {
            if (!::dragLayer.isInitialized) return@runOnMainInline
            exitInAppPeekStageVisuals()
            ensureBottomBarInvariant(snapExitAnim = true)
        }
    }

    override fun onInAppCommitHub(onHubVisible: () -> Unit) {
        runOnMainInline {
            if (!::dragLayer.isInitialized) {
                onHubVisible()
                return@runOnMainInline
            }
            cancelScrubPagerAnimator()
            cancelHubScrubDismissAnimator()
            initialLandingDone = true
            inAppPeekStageActive = false

            jumpToPageImmediate(BB10PageIndicatorView.PAGE_HUB)

            mainContent.visibility = View.VISIBLE
            mainContent.alpha = 1f
            mainContent.scaleX = 1f
            mainContent.scaleY = 1f
            mainContent.translationX = 0f
            mainContent.translationY = 0f

            hubUnderlay.clipBounds = null
            hubUnderlay.setDimFraction(0f)
            hubUnderlay.visibility = View.GONE
            homePeekOverlay.reset()
            applyHubRevealChrome(1f)

            if (app.prefs.isBB10UiEnabled()) {
                app.hubRepository.onLauncherResumed()
            }
            pagerAdapter.hubView?.onHubPageVisible()
            pendingFullHubNotify = true
            HubPeekService.notifyFullHubVisible()
            syncSystemBackGestureExclusion()

            if (dragLayer.isAttachedToWindow) {
                dragLayer.postOnAnimation {
                    pendingFullHubNotify = false
                    onHubVisible()
                }
            } else {
                mainHandler.post {
                    pendingFullHubNotify = false
                    onHubVisible()
                }
            }
        }
    }

    override fun prepareAndResolveMinimizeSlot0Rect(
        taskId: Int,
        packageName: String?,
        userId: Int,
    ): RectF? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return prepareAndResolveMinimizeSlot0RectOnMain(taskId, packageName, userId)
        }
        val ref = AtomicReference<RectF?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (!isDestroyed) {
                    ref.set(prepareAndResolveMinimizeSlot0RectOnMain(taskId, packageName, userId))
                }
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(150L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return ref.get()
    }

    private fun prepareAndResolveMinimizeSlot0RectOnMain(
        taskId: Int,
        packageName: String?,
        userId: Int,
    ): RectF? {
        if (!::flowPager.isInitialized || !::pagerAdapter.isInitialized) return null
        cancelScrubPagerAnimator()
        cancelHubScrubDismissAnimator()
        initialLandingDone = true
        exitInAppPeekStageVisuals()
        jumpToPageImmediate(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES)
        ensureBottomBarInvariant(snapExitAnim = true)

        if ((pagerAdapter.activeFramesView == null || pagerAdapter.activeFramesView?.width == 0) &&
            flowPager.width > 0 &&
            flowPager.height > 0
        ) {
            flowPager.measure(
                View.MeasureSpec.makeMeasureSpec(flowPager.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(flowPager.height, View.MeasureSpec.EXACTLY),
            )
            flowPager.layout(flowPager.left, flowPager.top, flowPager.right, flowPager.bottom)
        }

        val activeFrames = pagerAdapter.activeFramesView ?: return null
        activeFrames.prepareMinimizeLanding(taskId, packageName, userId)
        scheduleMinimizeLandingSafetyTimeout()
        return activeFrames.resolveGestureTargetScreenRect(taskId, packageName, userId)
    }

    override fun onInAppMinimizeRevealSlot0() {
        runOnMainInline {
            pendingMinimizeLandingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingMinimizeLandingTimeoutRunnable = null
            val activeFrames = if (::pagerAdapter.isInitialized) pagerAdapter.activeFramesView else null
            val targetTaskId = activeFrames?.activeMinimizeTaskId ?: -1
            activeFrames?.onMinimizeLeashLanding()
            if (app.prefs.isBB10UiEnabled()) {
                val currentTasks = app.recentTasksRepository.tasks.value
                val targetTask = if (targetTaskId >= 0) {
                    currentTasks.firstOrNull { it.taskId == targetTaskId }
                } else {
                    currentTasks.firstOrNull()
                }
                if (targetTask == null || targetTask.snapshot == null || targetTask.snapshot.isRecycled) {
                    app.recentTasksRepository.refreshNow()
                }
            }
        }
    }

    override fun onInAppMinimizeFinished() {
        runOnMainInline {
            pendingMinimizeLandingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingMinimizeLandingTimeoutRunnable = null
            if (inAppPeekStageActive) {
                exitInAppPeekStageVisuals()
            }
            if (::pagerAdapter.isInitialized) {
                pagerAdapter.activeFramesView?.finishMinimizeLanding()
            }
            ensureBottomBarInvariant(snapExitAnim = false)
            if (app.prefs.isBB10UiEnabled()) {
                app.recentTasksRepository.refreshNow()
            }
        }
    }

    override fun navigateToActiveFramesFromOverviewCommand() {
        runOnMainInline {
            if (!::flowPager.isInitialized || !::pagerAdapter.isInitialized) return@runOnMainInline
            cancelPendingHomeLaunch(clearPlaceholder = true)
            if (inAppPeekStageActive) {
                exitInAppPeekStageVisuals()
            }
            cancelScrubPagerAnimator()
            cancelHubScrubDismissAnimator()
            if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
                universalSearchOverlay.close(animate = false)
            }
            if (::folderOverlay.isInitialized && folderOverlay.isOpen) {
                folderOverlay.dismiss()
            }
            if (isEditMode) {
                exitEditMode()
            }
            homeFlowController.cancelImmediately()
            if (app.prefs.isBB10UiEnabled()) {
                app.recentTasksRepository.refreshNow()
            }
            if (flowPager.currentItem != BB10PageIndicatorView.PAGE_ACTIVE_FRAMES) {
                animatePagerScrubTo(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES)
            } else {
                ensureBottomBarInvariant(snapExitAnim = false)
            }
        }
    }

    private fun enterInAppPeekStage() {
        if (!::dragLayer.isInitialized) return
        cancelPendingHomeLaunch(clearPlaceholder = true)
        cancelScrubPagerAnimator()
        cancelHubScrubDismissAnimator()
        bottomBar.pageIndicator.cancelScrubIfActive()
        if (isIndicatorScrubbing) {
            isIndicatorScrubbing = false
            bottomBar.setScrubModeActive(false, animate = false)
        }
        homeFlowController.cancelImmediately()
        if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
            universalSearchOverlay.close(animate = false)
        }
        if (::folderOverlay.isInitialized && folderOverlay.isOpen) {
            folderOverlay.dismiss()
        }
        if (isEditMode) {
            exitEditMode()
        }
        if (::splitDragController.isInitialized) {
            splitDragController.cancel()
        }
        if (isSplitStagingActive) {
            clearSplitStagingMode()
        }

        inAppPeekStageActive = true
        mainContent.visibility = View.VISIBLE
        mainContent.alpha = 0f
        mainContent.scaleX = 1f
        mainContent.scaleY = 1f
        mainContent.translationX = 0f
        mainContent.translationY = 0f

        bottomScrim.visibility = View.INVISIBLE
        topScrim.translationX = 0f
        topScrim.alpha = 1f
        topScrim.visibility = View.VISIBLE

        hubUnderlay.applySystemInsets(latestTopInsetPx, latestBottomInsetPx)
        hubUnderlay.bindState(latestHubState)
        hubUnderlay.clipBounds = null
        hubUnderlay.setDimFraction(0f)
        hubUnderlay.visibility = View.GONE

        homePeekOverlay.setSystemUiOwnsDateHeader(app.prefs.isBB10UiEnabled())
        homePeekOverlay.reset()
    }

    private fun exitInAppPeekStageVisuals() {
        inAppPeekStageActive = false
        if (::mainContent.isInitialized) {
            mainContent.visibility = View.VISIBLE
            mainContent.alpha = 1f
            mainContent.scaleX = 1f
            mainContent.scaleY = 1f
            mainContent.translationX = 0f
            mainContent.translationY = 0f
        }
        if (::hubUnderlay.isInitialized) {
            hubUnderlay.clipBounds = null
            hubUnderlay.setDimFraction(0f)
            hubUnderlay.visibility = View.GONE
        }
        if (::homePeekOverlay.isInitialized) {
            homePeekOverlay.reset()
        }
    }

    private fun scheduleMinimizeLandingSafetyTimeout() {
        pendingMinimizeLandingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val timeout = Runnable {
            pendingMinimizeLandingTimeoutRunnable = null
            if (::pagerAdapter.isInitialized) {
                pagerAdapter.activeFramesView?.onMinimizeLeashLanding()
            }
        }
        pendingMinimizeLandingTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, MINIMIZE_LANDING_SAFETY_TIMEOUT_MS)
    }

    private fun setupWindowInsets() {
        val bottomBarHeight = resources.getDimensionPixelSize(R.dimen.bb10_bottom_bar_height)
        val editPadBaseV = (8 * resources.displayMetrics.density).toInt()
        val editPadStart = (14 * resources.displayMetrics.density).toInt()
        val editPadEnd = (12 * resources.displayMetrics.density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(mainContent) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val imeBottom = if (imeVisible) {
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            } else {
                0
            }
            latestTopInsetPx = bars.top
            latestBottomInsetPx = navBars.bottom

            (bottomBar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.leftMargin = 0
                lp.rightMargin = 0
                lp.bottomMargin = 0
                lp.height = bottomBarHeight + navBars.bottom
                bottomBar.layoutParams = lp
            }
            bottomBar.setPadding(bars.left, 0, bars.right, navBars.bottom)

            editModeBar.setPadding(editPadStart, bars.top + editPadBaseV, editPadEnd, editPadBaseV)
            (splitStagingBar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = bars.top + (6 * resources.displayMetrics.density).roundToInt()
                splitStagingBar.layoutParams = lp
            }
            hubUnderlay.applySystemInsets(bars.top, navBars.bottom)
            homePeekOverlay.setTopInset(bars.top)
            universalSearchOverlay.applySystemInsets(bars.top, navBars.bottom, imeBottom)
            pagerAdapter.setSystemInsets(bars.top, navBars.bottom, bottomBarHeight, imeBottom)
            insets
        }
    }

    private fun setupUniversalSearch() {
        universalSearchOverlay.bind(
            searchRepository = app.searchRepository,
            iconLoader = app.iconLoader,
            callbacks = object : UniversalSearchOverlayView.Callbacks {
                override fun onLaunchApp(entry: AppEntry) {
                    universalSearchOverlay.close(animate = false)
                    launchAppViaHome(entry)
                }

                override fun onOpenContact(contactId: Long, lookupKey: String) {
                    app.searchRepository.recordTargetUsed(BB10NativeCore.contactFrecencyKey(lookupKey))
                    universalSearchOverlay.close(animate = false)
                    val contactUri = ContactsContract.Contacts.getLookupUri(contactId, lookupKey)
                    if (contactUri != null) {
                        try {
                            startActivity(
                                Intent(Intent.ACTION_VIEW, contactUri).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                },
                            )
                        } catch (_: Exception) {
                            Toast.makeText(
                                this@LauncherActivity,
                                R.string.toast_cannot_launch,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    } else {
                        Toast.makeText(
                            this@LauncherActivity,
                            R.string.toast_cannot_launch,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }

                override fun onCallNumber(phone: String) {
                    universalSearchOverlay.close(animate = false)
                    if (!app.hubRepository.openCallNumber(this@LauncherActivity, phone)) {
                        Toast.makeText(
                            this@LauncherActivity,
                            R.string.toast_cannot_launch,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }

                override fun onSendSms(phone: String) {
                    universalSearchOverlay.close(animate = false)
                    if (!app.hubRepository.openSmsCompose(this@LauncherActivity, phone)) {
                        Toast.makeText(
                            this@LauncherActivity,
                            R.string.toast_cannot_launch,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }

                override fun onOpenHubItemById(hubId: String) {
                    app.searchRepository.recordTargetUsed(BB10NativeCore.hubFrecencyKey(hubId))
                    universalSearchOverlay.close(animate = false)
                    val item = app.hubRepository.findItemById(hubId) ?: return
                    when (val outcome = app.hubRepository.openItem(this@LauncherActivity, item)) {
                        HubOpenOutcome.LaunchedExternal -> {
                            if (flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB) {
                                pagerAdapter.hubView?.recordExternalItemOpened(item.id)
                            }
                        }
                        is HubOpenOutcome.ShowInHubDetail -> {
                            cancelScrubPagerAnimator()
                            cancelHubScrubDismissAnimator()
                            if (flowPager.currentItem != BB10PageIndicatorView.PAGE_HUB) {
                                jumpToPageImmediate(BB10PageIndicatorView.PAGE_HUB)
                                pendingFullHubNotify = true
                                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                    dispatchFullHubVisibleAfterDraw()
                                }
                            }
                            val canLaunchExt = app.hubRepository.canLaunchPackageExternally(outcome.item)
                            val hub = pagerAdapter.hubView
                            if (hub != null) {
                                hub.openItemDetail(outcome.item, canLaunchExt)
                            } else {
                                flowPager.post {
                                    pagerAdapter.hubView?.openItemDetail(outcome.item, canLaunchExt)
                                }
                            }
                        }
                    }
                }

                override fun onOpenSetting(settingId: String) {
                    app.searchRepository.recordTargetUsed(BB10NativeCore.settingFrecencyKey(settingId))
                    universalSearchOverlay.close(animate = false)
                    if (settingId == SearchRepository.SETTING_WALLPAPER) {
                        SystemActions.openWallpaperPicker(this@LauncherActivity)
                    } else {
                        startActivity(
                            Intent(this@LauncherActivity, LauncherSettingsActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                if (settingId == SearchRepository.SETTING_ICON_PACK) {
                                    putExtra(LauncherSettingsActivity.EXTRA_OPEN_ICON_PACK_PICKER, true)
                                }
                            },
                        )
                    }
                }

                override fun onVisibilityChanged(isShowing: Boolean) {
                    syncSystemBackGestureExclusion()
                    backPressedCallback?.isEnabled = true
                    if (!isShowing) {
                        ensureBottomBarInvariant(snapExitAnim = false)
                    }
                }
            },
        )
    }

    private fun setupHomeFlowController() {
        val bottomBarHeight = resources.getDimensionPixelSize(R.dimen.bb10_bottom_bar_height)
        val extraBezelMargin = (14 * resources.displayMetrics.density).toInt()
        homeFlowController = BB10HomeFlowController(
            context = this,
            host = object : BB10HomeFlowController.Host {
                override fun isFlowGestureAllowed(): Boolean {
                    return app.prefs.isBB10UiEnabled() &&
                        !inAppPeekStageActive &&
                        !isEditMode &&
                        !dragController.isDragging &&
                        !(::splitDragController.isInitialized && splitDragController.isSessionActive) &&
                        !folderOverlay.isOpen &&
                        !universalSearchOverlay.isShowing &&
                        !cardExpandOverlay.isExpanding &&
                        !(pagerAdapter.hubView?.isContextStripOpen == true)
                }

                override fun isIndicatorScrubbing(): Boolean {
                    return isIndicatorScrubbing || bottomBar.pageIndicator.isScrubActive
                }

                override fun isSystemUiHandlingPeekDate(): Boolean {
                    return app.prefs.isBB10UiEnabled()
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

                override fun getTopScrimView(): View = topScrim
                override fun getBottomBarView(): View = bottomBar
                override fun getBottomScrimView(): View = bottomScrim
                override fun getHubUnderlayView(): HubPeekContentView = hubUnderlay
                override fun getPeekOverlayView(): BB10HomePeekOverlayView = homePeekOverlay

                override fun setPagerUserInputEnabled(enabled: Boolean) {
                    flowPager.isUserInputEnabled = enabled
                }

                override fun onFlowGestureStarted() {
                    cancelPendingHomeLaunch(clearPlaceholder = true)
                    cancelScrubPagerAnimator()
                    cancelHubScrubDismissAnimator()
                    bottomBar.pageIndicator.cancelScrubIfActive()
                    if (isIndicatorScrubbing) {
                        isIndicatorScrubbing = false
                        bottomBar.setScrubModeActive(false, animate = false)
                    }
                    pagerAdapter.activeFramesView?.animate()?.cancel()
                }

                override fun onPrepareHubUnderlay() {
                    hubUnderlay.applySystemInsets(latestTopInsetPx, latestBottomInsetPx)
                    hubUnderlay.bindState(latestHubState)
                }

                override fun onCommitActiveFrames() {
                    cancelScrubPagerAnimator()
                    cancelHubScrubDismissAnimator()
                    // Fast smooth horizontal page-slide animation straight to Active Frames (HOME)
                    // instead of an abrupt blink/flash!
                    animatePagerScrubTo(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES)
                }

                override fun onCommitHub() {
                    cancelScrubPagerAnimator()
                    cancelHubScrubDismissAnimator()
                    jumpToPageImmediate(BB10PageIndicatorView.PAGE_HUB)
                }

                override fun onSyncBottomChrome() {
                    ensureBottomBarInvariant(snapExitAnim = false)
                }

                override fun ensureHomeInteractiveOnTouchDown() {
                    healStuckInteractiveStateIfNeeded(fromTouchDown = true)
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
                    if (isSplitStagingActive) {
                        clearSplitStagingMode()
                    }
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

    private fun setupSplitDragController() {
        splitDragController = ActiveFrameSplitDragController(
            context = this,
            dragLayer = dragLayer,
            overlayContainer = dragOverlayContainer,
            callbacks = object : ActiveFrameSplitDragController.Callbacks {
                override fun setPagerUserInputEnabled(enabled: Boolean) {
                    if (::flowPager.isInitialized) {
                        flowPager.isUserInputEnabled = enabled
                    }
                }

                override fun getActiveFramesPageView(): ActiveFramesPageView? {
                    return if (::pagerAdapter.isInitialized) pagerAdapter.activeFramesView else null
                }

                override fun onDragExceededSlop() {
                    if (isSplitStagingActive) {
                        clearSplitStagingMode()
                    }
                }

                override fun onStationaryLongPress(task: ActiveFrameTask) {
                    showActiveFrameMenu(task)
                }

                override fun onPairDroppedTasks(targetB: ActiveFrameTask, draggedA: ActiveFrameTask) {
                    if (targetB.taskId == draggedA.taskId) return
                    val ok = BB10SystemUiBridge.startSplitTasks(
                        taskId1 = targetB.taskId,
                        options1 = Bundle(),
                        taskId2 = draggedA.taskId,
                        options2 = Bundle(),
                        splitPosition = SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT,
                        snapPosition = SplitScreenConstants.SNAP_TO_2_50_50,
                    )
                    if (!ok) {
                        Toast.makeText(
                            this@LauncherActivity,
                            R.string.toast_split_screen_unavailable,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
        )
        dragLayer.splitDragController = splitDragController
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
                    when (val outcome = app.hubRepository.openItem(this@LauncherActivity, item)) {
                        HubOpenOutcome.LaunchedExternal -> {
                            pagerAdapter.hubView?.recordExternalItemOpened(item.id)
                        }
                        is HubOpenOutcome.ShowInHubDetail -> {
                            pagerAdapter.hubView?.openItemDetail(
                                outcome.item,
                                app.hubRepository.canLaunchPackageExternally(outcome.item),
                            )
                        }
                    }
                }

                override fun onOpenTargetAppExplicitly(item: HubItem) {
                    SystemActions.hapticClick(dragLayer)
                    if (!app.hubRepository.launchItemTargetAppExplicitly(this@LauncherActivity, item)) {
                        Toast.makeText(
                            this@LauncherActivity,
                            R.string.toast_cannot_launch,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }

                override fun onToggleRead(item: HubItem) {
                    app.hubRepository.markRead(item, read = !item.isRead)
                }

                override fun onMarkItemsRead(items: List<HubItem>, read: Boolean) {
                    app.hubRepository.markItemsRead(items, read = read)
                }

                override fun onToggleFlag(item: HubItem) {
                    app.hubRepository.toggleFlag(item)
                }

                override fun onSetItemsFlagged(items: List<HubItem>, flagged: Boolean) {
                    app.hubRepository.setItemsFlagged(items, flagged)
                }

                override fun onDeleteItem(item: HubItem) {
                    app.hubRepository.deleteItem(item)
                }

                override fun onDeleteItems(items: List<HubItem>) {
                    app.hubRepository.deleteItems(items)
                }

                override fun onDeletePrior(cutoffTimestampMs: Long) {
                    app.hubRepository.deletePrior(cutoffTimestampMs)
                }

                override fun onUndoDelete() {
                    app.hubRepository.undoLastDelete()
                }

                override fun onMarkAllRead(currentFilterOnly: Boolean) {
                    app.hubRepository.markAllRead(currentFilterOnly = currentFilterOnly)
                    Toast.makeText(
                        this@LauncherActivity,
                        R.string.hub_toast_all_read,
                        Toast.LENGTH_SHORT,
                    ).show()
                }

                override fun onMarkPriorRead(cutoffTimestampMs: Long) {
                    app.hubRepository.markPriorRead(cutoffTimestampMs)
                    Toast.makeText(
                        this@LauncherActivity,
                        R.string.hub_toast_prior_read,
                        Toast.LENGTH_SHORT,
                    ).show()
                }

                override fun onDrawerOpenedSeen() {
                    app.hubRepository.markAllSeen()
                    MailHubController.getInstance(this@LauncherActivity).clearAllUnseen()
                }

                override fun onSearchQueryChanged(query: String) {
                    app.hubRepository.setSearchQuery(query)
                }

                override fun onComposeClicked() {
                    val hub = pagerAdapter.hubView
                    if (hub != null) {
                        hub.openRichComposeNew(
                            preferSms = latestHubState.activeFilter == HubFilter.Sms,
                        )
                    } else {
                        showHubComposeDialog()
                    }
                }

                override fun onSendInlineReply(item: HubItem, replyText: String): Boolean {
                    if (item.isNativeMail) {
                        lifecycleScope.launch {
                            val res = MailHubController.getInstance(this@LauncherActivity)
                                .sendQuickReply(item.id, replyText)
                            if (res.isSuccess) {
                                app.hubRepository.markRead(item, read = true)
                                Toast.makeText(
                                    this@LauncherActivity,
                                    R.string.hub_reply_sent,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                Toast.makeText(
                                    this@LauncherActivity,
                                    R.string.hub_reply_failed,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                        return true
                    }
                    val ok = app.hubRepository.sendInlineReply(item, replyText)
                    Toast.makeText(
                        this@LauncherActivity,
                        if (ok) R.string.hub_reply_sent else R.string.hub_reply_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                    return ok
                }

                override fun onSendSmsDirect(address: String, body: String): Boolean {
                    return app.hubRepository.sendSmsDirect(address, body)
                }

                override suspend fun resolveSmsConversationInfo(item: HubItem): SmsConversationHeaderInfo {
                    return app.hubRepository.resolveSmsConversationInfo(
                        item.smsThreadId,
                        item.replyAddress.ifBlank { item.senderAddress },
                        item,
                    )
                }

                override suspend fun resolveSmsConversationInfoByAddress(address: String): SmsConversationHeaderInfo {
                    return app.hubRepository.resolveSmsConversationInfo(-1L, address, null)
                }

                override suspend fun loadSmsThreadHistory(item: HubItem): List<SmsThreadBubble> {
                    return app.hubRepository.loadSmsThreadHistory(
                        item.smsThreadId,
                        item.replyAddress.ifBlank { item.senderAddress },
                        item,
                    )
                }

                override suspend fun loadSmsThreadHistory(
                    threadId: Long,
                    address: String?,
                    fallbackItem: HubItem?,
                ): List<SmsThreadBubble> {
                    return app.hubRepository.loadSmsThreadHistory(threadId, address, fallbackItem)
                }

                override suspend fun queryContactXRay(
                    queryKeyOrAddress: String,
                    displayName: String,
                ): HubContactXRayResult {
                    return app.hubRepository.queryContactXRay(queryKeyOrAddress, displayName)
                }

                override fun canLaunchPackageExternally(item: HubItem): Boolean {
                    return app.hubRepository.canLaunchPackageExternally(item)
                }

                override fun onArchiveOrFileFallback(item: HubItem): Boolean {
                    val quickActions = app.hubRepository.getQuickActions(item)
                    val archiveAction = quickActions.firstOrNull { act ->
                        val lbl = act.label.lowercase()
                        lbl.contains("archive") || lbl.contains("归档") || lbl.contains("存档")
                    }
                    if (archiveAction != null &&
                        app.hubRepository.triggerQuickAction(this@LauncherActivity, item, archiveAction)
                    ) {
                        return true
                    }
                    app.hubRepository.setItemsFiled(listOf(item), filed = true)
                    app.hubRepository.markRead(item, read = true)
                    return true
                }

                override fun getSenderPriorityRule(item: HubItem): Boolean? {
                    return app.hubRepository.getSenderPriorityRule(item)
                }

                override fun onSetSenderPriorityRule(item: HubItem, isPriority: Boolean?) {
                    if (isPriority == null) {
                        app.hubRepository.clearSenderPriorityRule(item)
                    } else {
                        app.hubRepository.setSenderPriorityRule(item, isPriority)
                    }
                }

                override fun onCallNumber(number: String?) {
                    app.hubRepository.openCallNumber(this@LauncherActivity, number)
                }

                override fun onSendSms(number: String?) {
                    app.hubRepository.openSmsCompose(this@LauncherActivity, number)
                }

                override fun onContactAction(item: HubItem, viewExisting: Boolean) {
                    app.hubRepository.openAddOrViewContact(
                        this@LauncherActivity,
                        item.contactAddress,
                        viewExisting,
                    )
                }

                override fun onMutePackage(packageName: String, appName: String) {
                    app.hubRepository.mutePackage(packageName)
                    Toast.makeText(
                        this@LauncherActivity,
                        getString(R.string.hub_toast_muted, appName),
                        Toast.LENGTH_SHORT,
                    ).show()
                }

                override fun onDeleteItemsByPackage(packageName: String, userId: Int, appName: String) {
                    app.hubRepository.deleteItemsByPackage(packageName, userId)
                    Toast.makeText(
                        this@LauncherActivity,
                        getString(R.string.hub_uninstall_clean_done_toast, appName),
                        Toast.LENGTH_SHORT,
                    ).show()
                }

                override fun onCopyTextForUser(userId: Int, label: String, text: String) {
                    val copied = HubWorkProfileGuard.copyTextRespectingProfile(
                        this@LauncherActivity,
                        userId,
                        label,
                        text,
                    )
                    Toast.makeText(
                        this@LauncherActivity,
                        if (copied) R.string.hub_toast_copied else R.string.hub_work_copy_blocked_toast,
                        Toast.LENGTH_SHORT,
                    ).show()
                }

                override fun onDetailSecurityStateChanged(disallowScreenshot: Boolean) {
                    updateHubDetailFlagSecure(disallowScreenshot)
                }

                override fun onCalendarEventClicked(event: HubCalendarEvent) {
                    app.hubRepository.openCalendarEvent(this@LauncherActivity, event)
                }

                override fun onCalendarRsvp(eventId: Long, status: Int): Boolean {
                    return app.hubRepository.respondToCalendarEvent(eventId, status)
                }

                override fun onCalendarLateEmail(event: HubCalendarEvent) {
                    runCatching {
                        startActivity(app.hubRepository.buildLateToMeetingEmailIntent(event))
                    }.onFailure {
                        Toast.makeText(
                            this@LauncherActivity,
                            R.string.toast_cannot_launch,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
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

                override fun onRequestPickAttachment() {
                    runCatching {
                        richComposeAttachmentLauncher.launch(arrayOf("*/*"))
                    }
                }

                override fun getHostActivity(): AppCompatActivity {
                    return this@LauncherActivity
                }

                override suspend fun onResetAndReloadHub() {
                    app.hubRepository.resetAndReloadHub()
                }

                override fun onBackTargetStateChanged() {
                    syncSystemBackGestureExclusion()
                }
            },
            activeFrameListener = object : PassportFramesLayout.CardListener {
                override fun onCardClicked(task: ActiveFrameTask, cardView: ActiveFrameCardView) {
                    if (task.isLaunchingPlaceholder || cardExpandOverlay.isExpanding) return
                    val staged = stagedSplitSelection
                    if (staged != null) {
                        if (task.taskId == staged.taskId) {
                            Toast.makeText(
                                this@LauncherActivity,
                                R.string.toast_split_select_another_card,
                                Toast.LENGTH_SHORT,
                            ).show()
                            return
                        }
                        cancelPendingHomeLaunch(clearPlaceholder = true)
                        SystemActions.hapticClick(cardView)
                        clearSplitStagingMode()
                        val ok = BB10SystemUiBridge.startSplitTasks(
                            taskId1 = staged.taskId,
                            options1 = Bundle(),
                            taskId2 = task.taskId,
                            options2 = Bundle(),
                            splitPosition = staged.desiredStagePosition,
                            snapPosition = SplitScreenConstants.SNAP_TO_2_50_50,
                        )
                        if (!ok) {
                            Toast.makeText(
                                this@LauncherActivity,
                                R.string.toast_split_screen_unavailable,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        return
                    }

                    cancelPendingHomeLaunch(clearPlaceholder = true)
                    SystemActions.hapticClick(cardView)
                    if (task.isSplitPaired) {
                        app.recentTasksRepository.resumeSplitPair(this@LauncherActivity, task)
                        return
                    }
                    expandCardAndLaunch(task, cardView) {
                        app.recentTasksRepository.resumeTask(
                            this@LauncherActivity,
                            task,
                            useCustomExpandTransition = true,
                        )
                    }
                }

                override fun onCardLongClicked(task: ActiveFrameTask, cardView: ActiveFrameCardView) {
                    if (task.isLaunchingPlaceholder || cardExpandOverlay.isExpanding) return
                    SystemActions.hapticLongPress(cardView)
                    val realCardCount = app.recentTasksRepository.tasks.value.count {
                        !it.isLaunchingPlaceholder && it.taskId >= 0
                    }
                    val isMinimizingNow = inAppPeekStageActive ||
                        (pagerAdapter.activeFramesView?.activeMinimizeTaskId ?: -1) >= 0
                    if (realCardCount >= 2 &&
                        !isMinimizingNow &&
                        !BB10SystemUiBridge.isKeyguardOrShadeBlockingOverlays()
                    ) {
                        splitDragController.beginArmedSession(
                            task = task,
                            sourceCard = cardView,
                            engageRawX = cardView.lastTouchRawX,
                            engageRawY = cardView.lastTouchRawY,
                        )
                    } else {
                        showActiveFrameMenu(task)
                    }
                }

                override fun onCardCloseClicked(task: ActiveFrameTask) {
                    if (task.isLaunchingPlaceholder || cardExpandOverlay.isExpanding) return
                    SystemActions.hapticClick(dragLayer)
                    if (stagedSplitSelection?.taskId == task.taskId) {
                        clearSplitStagingMode()
                    }
                    app.recentTasksRepository.closeTask(task.taskId)
                }
            },
            gridListener = object : AppGridPageView.InteractionListener {
                override fun onAppClicked(entry: AppEntry, sourceView: AppIconView) {
                    launchAppViaHome(entry)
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
        flowPager.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft && right > left) {
                applyHubRevealChrome(latestHubReveal)
                ensureBottomBarInvariant(snapExitAnim = false)
            }
        }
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
                    cancelHubScrubDismissAnimator()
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
                    updateHubDetailFlagSecure(false)
                    pagerAdapter.hubView?.onHubPageHidden()
                }
                if (isEditMode && !dragController.isDragging && position < BB10PageIndicatorView.PAGE_FIRST_GRID) {
                    exitEditMode()
                }
                syncSystemBackGestureExclusion()
            }

            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_DRAGGING &&
                    !flowPager.isFakeDragging &&
                    !pendingLaunchDispatched
                ) {
                    cancelPendingHomeLaunch(clearPlaceholder = true)
                }
                if (state == ViewPager2.SCROLL_STATE_IDLE && !isIndicatorScrubbing) {
                    val pos = flowPager.currentItem
                    latestPagerScrollPages = pos.toFloat()
                    bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, pos)
                    if (!hubScrubDismissing) {
                        applyHubRevealChrome(if (pos == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
                    }
                    ensureBottomBarInvariant(snapExitAnim = false)
                    syncSystemBackGestureExclusion()
                }
            }
        })
    }

    private fun updateHubDetailFlagSecure(disallowScreenshot: Boolean) {
        isHubDetailFlagSecure = disallowScreenshot
        val hasFlag = (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        if (disallowScreenshot && !hasFlag) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else if (!disallowScreenshot && hasFlag) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun applyHubRevealChrome(hubReveal: Float) {
        val clampedReveal = hubReveal.coerceIn(0f, 1f)
        latestHubReveal = clampedReveal
        if (::flowPager.isInitialized &&
            flowPager.currentItem != BB10PageIndicatorView.PAGE_HUB &&
            clampedReveal <= 0.01f
        ) {
            updateHubDetailFlagSecure(false)
        }
        if (inAppPeekStageActive) {
            return
        }
        val pagerW = flowPager.width.toFloat()
        val peelX = clampedReveal * pagerW

        val dockManagedByFlow = ::homeFlowController.isInitialized && homeFlowController.isManagingDock
        if (isIndicatorScrubbing) {
            // Video 1: Keep full-width solid black bottom bar pinned cleanly on top across ALL pages
            cancelHubScrubDismissAnimator()
            bottomBar.animate().cancel()
            bottomBar.translationX = 0f
            bottomBar.translationY = 0f
            bottomBar.alpha = 1f
            bottomBar.visibility = View.VISIBLE
        } else if (!hubScrubDismissing) {
            bottomBar.translationX = peelX
            if (!dockManagedByFlow) {
                bottomBar.translationY = 0f
                bottomBar.alpha = 1f
                bottomBar.visibility = if (clampedReveal >= 0.999f) View.INVISIBLE else View.VISIBLE
            }
        }

        topScrim.translationX = peelX
        topScrim.alpha = 1f
        topScrim.visibility = if (clampedReveal >= 0.999f) View.INVISIBLE else View.VISIBLE

        bottomScrim.translationX = peelX
        if (!dockManagedByFlow) {
            bottomScrim.translationY = 0f
            bottomScrim.alpha = 1f
            bottomScrim.visibility = if (clampedReveal >= 0.999f) View.INVISIBLE else View.VISIBLE
        }

        updateSystemBarIconAppearance(onHub = clampedReveal > 0.55f)
    }

    private fun updateSystemBarIconAppearance(@Suppress("UNUSED_PARAMETER") onHub: Boolean) {
        // Authentic BB10 OS 10.3: System status bar is always pure black (#000000) on Hub and
        // white-icon dark-scrim across Home/Grid, so status bar icons are ALWAYS crisp white!
        val wantLightBars = false
        if (wantLightBars != lastLightStatusBars || !initialLandingDone) {
            lastLightStatusBars = wantLightBars
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }

    private fun bindBottomBarShortcuts() {
        bottomBar.bindShortcuts(app.prefs, app.appRepository.allApps.value, app.iconLoader) { entry, _ ->
            launchAppViaHome(entry)
        }
    }

    /**
     * Deterministic invariant guard ensuring that whenever Launcher is on Active Frames or any
     * App Grid page without an active Peek gesture, Indicator Scrub, or full-screen card expansion
     * in flight, [BottomBarView] and both left/right shortcut buttons are visible, opaque,
     * untranslated, interactive, and bound.
     */
    private fun ensureBottomBarInvariant(snapExitAnim: Boolean = true) {
        if (!::bottomBar.isInitialized || !::flowPager.isInitialized || !::pagerAdapter.isInitialized) {
            return
        }
        if (scrubPagerAnimator == null && flowPager.isFakeDragging) {
            cancelScrubPagerAnimator(snapToNearestPage = true)
        }
        if (!bottomBar.hasBoundShortcuts) {
            bindBottomBarShortcuts()
        }
        if (inAppPeekStageActive) {
            if (!BB10QuickstepService.isInAppPeekStageRunning()) {
                exitInAppPeekStageVisuals()
            } else {
                return
            }
        }

        val activelyScrubbing = isIndicatorScrubbing || bottomBar.pageIndicator.isScrubActive
        if (!activelyScrubbing) {
            isIndicatorScrubbing = false
            bottomBar.ensureIdleState(snapOngoingExitAnimation = snapExitAnim)
        }

        if (!(::cardExpandOverlay.isInitialized && cardExpandOverlay.isExpanding) &&
            ::mainContent.isInitialized
        ) {
            mainContent.visibility = View.VISIBLE
            mainContent.alpha = 1f
            mainContent.scaleX = 1f
            mainContent.scaleY = 1f
            mainContent.translationX = 0f
            mainContent.translationY = 0f
        }

        val activePeekInFlight = ::homeFlowController.isInitialized &&
            (homeFlowController.isHandlingGesture || homeFlowController.isManagingDock)
        if (activePeekInFlight) {
            return
        }

        if (::dragController.isInitialized &&
            !dragController.isDragging &&
            !(::splitDragController.isInitialized && splitDragController.isSessionActive)
        ) {
            flowPager.isUserInputEnabled = true
        }

        bottomBar.scaleX = 1f
        bottomBar.scaleY = 1f
        bottomBar.translationY = 0f
        bottomScrim.translationY = 0f

        if (!activelyScrubbing &&
            !hubScrubDismissing &&
            flowPager.scrollState == ViewPager2.SCROLL_STATE_IDLE
        ) {
            val pos = flowPager.currentItem.coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
            latestPagerScrollPages = pos.toFloat()
            bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, pos)
            if (pos >= BB10PageIndicatorView.PAGE_ACTIVE_FRAMES) {
                latestHubReveal = 0f
                bottomBar.translationX = 0f
                bottomBar.alpha = 1f
                bottomBar.visibility = View.VISIBLE
                bottomBar.isEnabled = true

                bottomScrim.translationX = 0f
                bottomScrim.alpha = 1f
                bottomScrim.visibility = View.VISIBLE

                topScrim.translationX = 0f
                topScrim.alpha = 1f
                topScrim.visibility = View.VISIBLE
            } else {
                applyHubRevealChrome(1f)
            }
        }
    }

    private fun cancelHubScrubDismissAnimator() {
        hubScrubDismissAnimator?.cancel()
        hubScrubDismissAnimator = null
        hubScrubDismissing = false
        if (::bottomBar.isInitialized) {
            bottomBar.animate().cancel()
        }
    }

    private fun setupBottomBar() {
        bindBottomBarShortcuts()
        bottomBar.pageIndicator.onScrubStateChanged = { scrubbing ->
            if (scrubbing) {
                cancelPendingHomeLaunch(clearPlaceholder = true)
            }
            isIndicatorScrubbing = scrubbing
            bottomBar.setScrubModeActive(scrubbing, animate = true)
            if (scrubbing) {
                lastScrubTargetPage = flowPager.currentItem
                cancelHubScrubDismissAnimator()
                applyHubRevealChrome(latestHubReveal)
            } else {
                val settlingOnHub = lastScrubTargetPage == BB10PageIndicatorView.PAGE_HUB
                if (settlingOnHub) {
                    cancelHubScrubDismissAnimator()
                    hubScrubDismissing = true
                    val startAlpha = bottomBar.alpha.coerceIn(0f, 1f)
                    val anim = ValueAnimator.ofFloat(startAlpha, 0f).apply {
                        duration = 160L
                        interpolator = fastDecelerate
                        addUpdateListener { va ->
                            bottomBar.alpha = va.animatedValue as Float
                        }
                        addListener(object : AnimatorListenerAdapter() {
                            private var cancelled = false
                            override fun onAnimationCancel(animation: Animator) {
                                cancelled = true
                            }

                            override fun onAnimationEnd(animation: Animator) {
                                if (hubScrubDismissAnimator === animation) {
                                    hubScrubDismissAnimator = null
                                }
                                hubScrubDismissing = false
                                if (!cancelled && !isIndicatorScrubbing) {
                                    applyHubRevealChrome(
                                        if (flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB) 1f else 0f,
                                    )
                                }
                            }
                        })
                    }
                    hubScrubDismissAnimator = anim
                    anim.start()
                } else {
                    applyHubRevealChrome(
                        if (flowPager.scrollState == ViewPager2.SCROLL_STATE_IDLE) {
                            if (flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB) 1f else 0f
                        } else {
                            latestHubReveal
                        },
                    )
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

    private fun stopFlowPagerRecyclerViewScroll() {
        if (!::flowPager.isInitialized) return
        (flowPager.getChildAt(0) as? RecyclerView)?.stopScroll()
    }

    /**
     * Drives ViewPager2 smoothly across arbitrary page distances during Bottom Bar Scrub
     * (Video 1 `00:12`, `00:16`) and app-launch transitions back to Active Frames without
     * ViewPager2's multi-page jump stutter.
     */
    private fun animatePagerScrubTo(targetPage: Int, onArrived: (() -> Unit)? = null) {
        val clampedTarget = targetPage.coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
        val pageWidth = flowPager.width
        if (pageWidth <= 0 || !ValueAnimator.areAnimatorsEnabled()) {
            cancelScrubPagerAnimator(snapToNearestPage = false)
            jumpToPageImmediate(clampedTarget)
            onArrived?.invoke()
            return
        }

        // Cancel any previous scrub animator while keeping an active fake-drag session alive so
        // rapid multi-slot indicator scrubs glide continuously without mid-flight endFakeDrag flings.
        scrubPagerAnimator?.cancel()
        scrubPagerAnimator = null

        val startPages = if (flowPager.scrollState == ViewPager2.SCROLL_STATE_IDLE && !flowPager.isFakeDragging) {
            flowPager.currentItem.toFloat()
        } else {
            latestPagerScrollPages
        }
        val deltaPages = clampedTarget - startPages
        if (abs(deltaPages) < 0.01f) {
            if (flowPager.isFakeDragging) {
                flowPager.endFakeDrag()
                stopFlowPagerRecyclerViewScroll()
            }
            if (flowPager.currentItem != clampedTarget ||
                flowPager.scrollState != ViewPager2.SCROLL_STATE_IDLE
            ) {
                jumpToPageImmediate(clampedTarget)
            } else {
                latestPagerScrollPages = clampedTarget.toFloat()
                if (!isIndicatorScrubbing) {
                    bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, clampedTarget)
                    applyHubRevealChrome(if (clampedTarget == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
                }
            }
            onArrived?.invoke()
            return
        }

        if (!flowPager.isFakeDragging) {
            if (!flowPager.beginFakeDrag()) {
                stopFlowPagerRecyclerViewScroll()
                if (!flowPager.beginFakeDrag()) {
                    jumpToPageImmediate(clampedTarget)
                    onArrived?.invoke()
                    return
                }
            }
        }
        val totalDragPx = -deltaPages * pageWidth
        var prevDragPx = 0f
        val anim = ValueAnimator.ofFloat(0f, totalDragPx).apply {
            duration = (135L + (abs(deltaPages) * 28f).toLong()).coerceAtMost(210L)
            interpolator = fastDecelerate
            addUpdateListener { va ->
                val curPx = va.animatedValue as Float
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
                    if (scrubPagerAnimator === animation) {
                        scrubPagerAnimator = null
                    }
                    if (wasCancelled) {
                        return
                    }
                    val remainingPx = totalDragPx - prevDragPx
                    if (abs(remainingPx) > 0.001f && flowPager.isFakeDragging) {
                        flowPager.fakeDragBy(remainingPx)
                    }
                    if (flowPager.isFakeDragging) {
                        flowPager.endFakeDrag()
                    }
                    // FakeDrag.endFakeDrag() computes velocity from synthetic fakeDragBy events
                    // and calls mRecyclerView.fling(vx, vy), which can fling past clampedTarget
                    // onto Hub or leave ScrollEventAdapter out of sync; stop scroll synchronously.
                    stopFlowPagerRecyclerViewScroll()
                    if (flowPager.currentItem != clampedTarget ||
                        flowPager.scrollState != ViewPager2.SCROLL_STATE_IDLE
                    ) {
                        jumpToPageImmediate(clampedTarget)
                    } else {
                        latestPagerScrollPages = clampedTarget.toFloat()
                        if (!isIndicatorScrubbing) {
                            bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, clampedTarget)
                            if (!hubScrubDismissing) {
                                applyHubRevealChrome(
                                    if (clampedTarget == BB10PageIndicatorView.PAGE_HUB) 1f else 0f,
                                )
                            }
                        }
                    }
                    onArrived?.invoke()
                }
            })
        }
        scrubPagerAnimator = anim
        anim.start()
    }

    /**
     * Authentic BlackBerry 10 app launch flow:
     * 1. Inserts a launching Active Frame at Slot 0 showing the app's name with a solid black
     *    placeholder snapshot (or locates its existing Active Frame if already running).
     * 2. Glides smoothly back to the HOME (Active Frames) page so the user sees the launching
     *    Active Frame settle briefly on HOME.
     * 3. Expands the app window directly out of that Active Frame card via clip-reveal animation.
     */
    private fun launchAppViaHome(entry: AppEntry) {
        val staged = stagedSplitSelection
        if (staged != null) {
            handleStagedSplitAppLaunch(staged, entry)
            return
        }
        if (pendingLaunchEntryKey == entry.key && pendingLaunchRunnable != null) {
            return
        }
        app.searchRepository.recordAppLaunch(entry.key)
        cancelPendingHomeLaunch(clearPlaceholder = true)
        if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
            universalSearchOverlay.close(animate = false)
        }
        if (folderOverlay.isOpen) {
            folderOverlay.dismiss()
        }
        if (isEditMode) {
            exitEditMode()
        }
        homeFlowController.cancelImmediately()

        val icon = app.iconLoader.getAppIcon(entry)
        val targetTask = app.recentTasksRepository.beginLaunchingPlaceholder(entry, icon)
        // Push the new black launching card into ActiveFramesPageView synchronously so it is
        // already visible on frame 0 as the horizontal slide reveals HOME.
        pagerAdapter.updateActiveFrames(app.recentTasksRepository.tasks.value)
        val holdDelayMs = if (targetTask.isLaunchingPlaceholder) {
            HOME_LAUNCH_HOLD_MS
        } else {
            HOME_RESUME_HOLD_MS
        }

        pendingLaunchEntryKey = entry.key
        pendingLaunchDispatched = false

        val launchRunnable = Runnable {
            pendingLaunchRunnable = null
            if (isFinishing || isDestroyed) {
                cancelPendingHomeLaunch(clearPlaceholder = true)
                return@Runnable
            }
            val activeFrames = pagerAdapter.activeFramesView
            val cardView = activeFrames?.findCardViewByTaskId(targetTask.taskId)
                ?: if (targetTask.isLaunchingPlaceholder) {
                    activeFrames?.findMainLauncherCardView(entry)
                } else {
                    null
                }
            val expandTask = cardView?.boundTask ?: targetTask
            expandCardAndLaunch(expandTask, cardView) {
                val launched = SystemActions.launchApp(
                    this,
                    entry,
                    useCustomExpandTransition = true,
                    showFailureToast = expandTask.isLaunchingPlaceholder,
                )
                if (!launched && !expandTask.isLaunchingPlaceholder) {
                    app.recentTasksRepository.resumeTask(
                        this,
                        expandTask,
                        useCustomExpandTransition = true,
                    )
                }
            }
        }
        pendingLaunchRunnable = launchRunnable

        animatePagerScrubTo(BB10PageIndicatorView.PAGE_ACTIVE_FRAMES) {
            if (pendingLaunchRunnable === launchRunnable) {
                mainHandler.postDelayed(launchRunnable, holdDelayMs)
            }
        }
    }

    /**
     * Smoothly expands an Active Frame card (either a solid-black launching placeholder or an
     * existing live-snapshot card on HOME) from its exact slot rectangle to full screen, while
     * subtly receding the rest of HOME for 3D depth, then hands off seamlessly to the app window.
     */
    private fun expandCardAndLaunch(
        task: ActiveFrameTask,
        cardView: ActiveFrameCardView?,
        dispatchLaunch: () -> Unit,
    ) {
        val hostW = dragOverlayContainer.width
        val hostH = dragOverlayContainer.height
        if (cardView == null || cardView.width <= 0 || cardView.height <= 0 || hostW <= 0 || hostH <= 0) {
            pendingLaunchDispatched = true
            hasPausedSinceLaunchDispatched = false
            hasStoppedSinceLaunchDispatched = false
            launchDispatchedUptimeMs = SystemClock.uptimeMillis()
            dispatchLaunch()
            scheduleExpandSafetyCleanup()
            return
        }

        val cardLoc = IntArray(2)
        val hostLoc = IntArray(2)
        cardView.getLocationInWindow(cardLoc)
        dragOverlayContainer.getLocationInWindow(hostLoc)
        val left = (cardLoc[0] - hostLoc[0]).toFloat()
        val top = (cardLoc[1] - hostLoc[1]).toFloat()
        val fromRect = RectF(left, top, left + cardView.width, top + cardView.height)

        resetCardExpandOverlay()
        hiddenExpandSourceCard = cardView
        cardView.visibility = View.INVISIBLE

        mainContent.pivotX = mainContent.width * 0.5f
        mainContent.pivotY = mainContent.height * 0.5f
        pendingLaunchDispatched = false
        cardExpandStartedUptimeMs = SystemClock.uptimeMillis()

        cardExpandOverlay.startExpand(
            task = task,
            fromRect = fromRect,
            viewportWidth = hostW,
            viewportHeight = hostH,
            onProgress = { t ->
                val bgScale = 1f - 0.06f * t
                mainContent.scaleX = bgScale
                mainContent.scaleY = bgScale
                mainContent.alpha = 1f - 0.38f * t
            },
            onExpanded = {
                if (isFinishing || isDestroyed) {
                    cancelPendingHomeLaunch(clearPlaceholder = true)
                    return@startExpand
                }
                pendingLaunchDispatched = true
                hasPausedSinceLaunchDispatched = false
                hasStoppedSinceLaunchDispatched = false
                launchDispatchedUptimeMs = SystemClock.uptimeMillis()
                dispatchLaunch()
                scheduleExpandSafetyCleanup()
            },
        )
    }

    private fun scheduleExpandSafetyCleanup() {
        pendingLaunchFocusCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        val focusCheck = Runnable {
            pendingLaunchFocusCheckRunnable = null
            // If Launcher never even paused/stopped (e.g. target launch threw or no-op'd), clear
            // the full-screen clickable holding overlay promptly in 450ms instead of waiting 5.5s,
            // even if WindowManager dropped or delayed reportFocusChanged!
            if (pendingLaunchDispatched &&
                !hasPausedSinceLaunchDispatched &&
                !hasStoppedSinceLaunchDispatched &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                cancelPendingHomeLaunch(clearPlaceholder = true)
            }
        }
        pendingLaunchFocusCheckRunnable = focusCheck
        mainHandler.postDelayed(focusCheck, NO_PAUSE_LAUNCH_FALLBACK_MS)

        pendingPlaceholderCleanupRunnable?.let { mainHandler.removeCallbacks(it) }
        val cleanup = Runnable {
            pendingPlaceholderCleanupRunnable = null
            cancelPendingHomeLaunch(clearPlaceholder = true)
        }
        pendingPlaceholderCleanupRunnable = cleanup
        mainHandler.postDelayed(cleanup, PLACEHOLDER_SAFETY_TIMEOUT_MS)
    }

    private fun resetCardExpandOverlay() {
        cardExpandStartedUptimeMs = 0L
        if (::cardExpandOverlay.isInitialized) {
            cardExpandOverlay.reset()
        }
        hiddenExpandSourceCard?.visibility = View.VISIBLE
        hiddenExpandSourceCard = null
        if (::mainContent.isInitialized && !inAppPeekStageActive) {
            mainContent.visibility = View.VISIBLE
            mainContent.scaleX = 1f
            mainContent.scaleY = 1f
            mainContent.alpha = 1f
            mainContent.translationX = 0f
            mainContent.translationY = 0f
        }
    }

    private fun cancelPendingHomeLaunch(clearPlaceholder: Boolean) {
        pendingLaunchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLaunchRunnable = null
        pendingLaunchFocusCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLaunchFocusCheckRunnable = null
        pendingPlaceholderCleanupRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPlaceholderCleanupRunnable = null
        pendingLaunchEntryKey = null
        val wasExpanding = ::cardExpandOverlay.isInitialized && cardExpandOverlay.isExpanding
        pendingLaunchDispatched = false
        hasPausedSinceLaunchDispatched = false
        hasStoppedSinceLaunchDispatched = false
        launchDispatchedUptimeMs = 0L
        resetCardExpandOverlay()
        if (clearPlaceholder) {
            app.recentTasksRepository.clearLaunchingPlaceholder()
        }
        if (wasExpanding) {
            ensureBottomBarInvariant(snapExitAnim = false)
        }
    }

    private fun cancelScrubPagerAnimator(snapToNearestPage: Boolean = true) {
        scrubPagerAnimator?.cancel()
        scrubPagerAnimator = null
        if (::flowPager.isInitialized && flowPager.isFakeDragging) {
            flowPager.endFakeDrag()
            stopFlowPagerRecyclerViewScroll()
            if (snapToNearestPage && ::pagerAdapter.isInitialized) {
                val nearest = latestPagerScrollPages.roundToInt()
                    .coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
                jumpToPageImmediate(nearest)
            }
        }
    }

    private fun setupBackHandler() {
        val callback = object : OnBackPressedCallback(true) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
                    universalSearchOverlay.onPredictiveBackStarted(backEvent.swipeEdge)
                    return
                }
                if (::flowPager.isInitialized &&
                    ::pagerAdapter.isInitialized &&
                    flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB &&
                    !isLauncherModalOpen()
                ) {
                    pagerAdapter.hubView?.onPredictiveBackStarted(backEvent.swipeEdge)
                }
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
                    universalSearchOverlay.onPredictiveBackProgressed(
                        backEvent.progress,
                        backEvent.swipeEdge,
                    )
                    return
                }
                if (::flowPager.isInitialized &&
                    ::pagerAdapter.isInitialized &&
                    flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB &&
                    !isLauncherModalOpen()
                ) {
                    pagerAdapter.hubView?.onPredictiveBackProgressed(
                        backEvent.progress,
                        backEvent.swipeEdge,
                    )
                }
            }

            override fun handleOnBackCancelled() {
                if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
                    universalSearchOverlay.onPredictiveBackCancelled()
                }
                if (::flowPager.isInitialized && ::pagerAdapter.isInitialized) {
                    pagerAdapter.hubView?.onPredictiveBackCancelled()
                }
            }

            override fun handleOnBackPressed() {
                if (::universalSearchOverlay.isInitialized && universalSearchOverlay.handleBackPress()) {
                    return
                }
                if (::folderOverlay.isInitialized && folderOverlay.isOpen) {
                    folderOverlay.dismiss()
                    return
                }
                if (isEditMode) {
                    exitEditMode()
                    return
                }
                if (isSplitStagingActive) {
                    clearSplitStagingMode()
                    return
                }
                if (::flowPager.isInitialized &&
                    ::pagerAdapter.isInitialized &&
                    flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB &&
                    pagerAdapter.hubView?.handleBackPress() == true
                ) {
                    return
                }
                // On Launcher root (Hub unified All inbox with no secondary layer, Active Frames,
                // or App Grid with no folder/edit mode), consume safely without exiting Home.
            }
        }
        backPressedCallback = callback
        onBackPressedDispatcher.addCallback(this, callback)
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
                        pagerAdapter.updateHubState(hubState)
                        if (latestUnread != hubState.unseenAppKeys) {
                            latestUnread = hubState.unseenAppKeys
                            pagerAdapter.updateUnreadPackagesInPlace(hubState.unseenAppKeys)
                            folderOverlay.currentFolderId()?.let { openId ->
                                folderOverlay.refreshIfOpen(
                                    app.appRepository.getFolderById(openId),
                                    hubState.unseenAppKeys,
                                )
                            }
                        }
                        val peekCounts = hubState.peekCounts
                        homePeekOverlay.setUnreadCounts(
                            general = peekCounts.generalCount,
                            email = peekCounts.emailCount,
                            sms = peekCounts.smsCount,
                            messages = peekCounts.messageCount,
                            calls = peekCounts.missedCallCount,
                        )
                        if (hubUnderlay.visibility == View.VISIBLE) {
                            hubUnderlay.bindState(hubState)
                        }
                        if (universalSearchOverlay.isShowing) {
                            universalSearchOverlay.refreshResults()
                        }
                    }
                }

                launch {
                    app.recentTasksRepository.tasks.collect { tasks ->
                        val hadTasks = previousTaskCount > 0
                        previousTaskCount = tasks.size
                        stagedSplitSelection?.let { staged ->
                            val matched = tasks.firstOrNull {
                                it.taskId == staged.taskId && !it.isLaunchingPlaceholder
                            }
                            if (matched != null) {
                                staged.seenInTaskList = true
                                if (staged.title != matched.title || staged.icon !== matched.icon) {
                                    staged.title = matched.title
                                    staged.icon = matched.icon
                                    bindSplitStagingBannerVisuals(staged)
                                }
                            } else if (staged.seenInTaskList ||
                                (SystemClock.uptimeMillis() - staged.createdAtUptimeMs) >
                                    SPLIT_STAGE_INITIAL_SYNC_GRACE_MS
                            ) {
                                clearSplitStagingMode()
                            }
                        }
                        pagerAdapter.updateActiveFrames(tasks)

                        if (hadTasks &&
                            tasks.isEmpty() &&
                            !app.prefs.showWallpaperWhenEmpty &&
                            flowPager.currentItem == BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
                        ) {
                            val smooth = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                hasWindowFocus()
                            if (smooth) {
                                flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_FIRST_GRID, true)
                            } else {
                                jumpToPageImmediate(BB10PageIndicatorView.PAGE_FIRST_GRID)
                            }
                        }
                    }
                }

                launch {
                    app.appRepository.allApps.collect {
                        bindBottomBarShortcuts()
                        ensureBottomBarInvariant(snapExitAnim = false)
                        if (universalSearchOverlay.isShowing) {
                            universalSearchOverlay.refreshResults()
                        }
                    }
                }

                launch {
                    var lastSeenGen = app.appRepository.iconGeneration.value
                    app.appRepository.iconGeneration.collect { gen ->
                        if (gen == lastSeenGen) return@collect
                        lastSeenGen = gen

                        if (dragController.isDragging) {
                            pendingAdapterRefreshAfterDrag = true
                        } else if (latestPages.isNotEmpty()) {
                            applyAdapterState()
                        }

                        folderOverlay.currentFolderId()?.let { openId ->
                            folderOverlay.refreshIfOpen(
                                app.appRepository.getFolderById(openId),
                                latestUnread,
                            )
                        }
                        bindBottomBarShortcuts()
                        ensureBottomBarInvariant(snapExitAnim = false)
                        pagerAdapter.hubView?.refreshIcons()
                        if (hubUnderlay.visibility == View.VISIBLE) {
                            hubUnderlay.refreshIcons()
                        }
                        if (universalSearchOverlay.isShowing) {
                            universalSearchOverlay.refreshResults()
                        }
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var lastSmsGen = app.hubRepository.smsProviderGeneration.value
                app.hubRepository.smsProviderGeneration.collect { gen ->
                    if (gen == lastSmsGen) return@collect
                    lastSmsGen = gen
                    if (::pagerAdapter.isInitialized) {
                        pagerAdapter.hubView?.onSmsProviderChanged()
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                app.hubRepository.pendingUninstallPrompts.collect { prompts ->
                    maybeShowUninstalledHubCleanupPrompt(prompts)
                }
            }
        }
    }

    private fun maybeShowUninstalledHubCleanupPrompt(prompts: List<UninstalledHubPackagePrompt>) {
        if (isFinishing || isDestroyed) return
        val prompt = prompts.firstOrNull()
        if (prompt == null) {
            activeUninstallPromptDialog?.takeIf { it.isShowing }?.dismiss()
            activeUninstallPromptDialog = null
            showingUninstallPromptKey = null
            return
        }

        val promptKey = prompt.packageUserKey
        if (showingUninstallPromptKey == promptKey && activeUninstallPromptDialog?.isShowing == true) {
            return
        }
        activeUninstallPromptDialog?.takeIf { it.isShowing }?.dismiss()
        activeUninstallPromptDialog = null
        showingUninstallPromptKey = promptKey

        val appLabel = prompt.appLabel.ifBlank { prompt.packageName }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.hub_uninstall_prompt_title)
            .setMessage(getString(R.string.hub_uninstall_prompt_message, appLabel, prompt.itemCount))
            .setCancelable(false)
            .setPositiveButton(R.string.hub_uninstall_prompt_clean) { _, _ ->
                if (showingUninstallPromptKey == promptKey) {
                    showingUninstallPromptKey = null
                    activeUninstallPromptDialog = null
                }
                app.hubRepository.deleteItemsByPackage(prompt.packageName, prompt.userId)
                Toast.makeText(
                    this,
                    getString(R.string.hub_uninstall_clean_done_toast, appLabel),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNegativeButton(R.string.hub_uninstall_prompt_keep) { _, _ ->
                if (showingUninstallPromptKey == promptKey) {
                    showingUninstallPromptKey = null
                    activeUninstallPromptDialog = null
                }
                app.hubRepository.keepUninstalledPackageItems(prompt.packageName, prompt.userId)
            }
            .setOnDismissListener {
                if (showingUninstallPromptKey == promptKey) {
                    showingUninstallPromptKey = null
                    activeUninstallPromptDialog = null
                }
            }
            .create()
        activeUninstallPromptDialog = dialog
        dialog.show()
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
            jumpToPageImmediate(startPage)
        } else {
            val clamped = prevPage.coerceIn(0, (pagerAdapter.itemCount - 1).coerceAtLeast(0))
            if (clamped != prevPage) {
                flowPager.setCurrentItem(clamped, false)
            }
            flowPager.post { flowPager.requestTransform() }
            if (!isIndicatorScrubbing) {
                bottomBar.pageIndicator.setPageState(pagerAdapter.itemCount, clamped)
                if (flowPager.scrollState == ViewPager2.SCROLL_STATE_IDLE && !hubScrubDismissing) {
                    latestPagerScrollPages = clamped.toFloat()
                    applyHubRevealChrome(if (clamped == BB10PageIndicatorView.PAGE_HUB) 1f else 0f)
                }
            }
        }
        syncSystemBackGestureExclusion()
    }

    private fun computeDefaultHomePage(): Int {
        val activeFramesCount = app.recentTasksRepository.tasks.value.size
        return if (activeFramesCount == 0 && !app.prefs.showWallpaperWhenEmpty) {
            BB10PageIndicatorView.PAGE_FIRST_GRID
        } else {
            BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
        }
    }

    private fun navigateHomeDefault(smooth: Boolean = true) {
        val target = computeDefaultHomePage()
        val finalTarget = if (flowPager.currentItem == target &&
            target == BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
        ) {
            BB10PageIndicatorView.PAGE_FIRST_GRID
        } else {
            target
        }
        if (smooth && flowPager.currentItem != finalTarget) {
            flowPager.setCurrentItem(finalTarget, true)
        } else {
            jumpToPageImmediate(finalTarget)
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
        if (isSplitStagingActive) {
            clearSplitStagingMode()
        }
        isEditMode = true
        showEditModeBar(true)
        applyAdapterState()
        if (flowPager.currentItem < BB10PageIndicatorView.PAGE_FIRST_GRID) {
            val smooth = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && hasWindowFocus()
            if (smooth) {
                flowPager.setCurrentItem(BB10PageIndicatorView.PAGE_FIRST_GRID, true)
            } else {
                jumpToPageImmediate(BB10PageIndicatorView.PAGE_FIRST_GRID)
            }
        }
        syncSystemBackGestureExclusion()
    }

    private fun exitEditMode() {
        if (!isEditMode) return
        dragController.cancelDrag()
        isEditMode = false
        showEditModeBar(false)
        applyAdapterState()
        ensureBottomBarInvariant(snapExitAnim = false)
        syncSystemBackGestureExclusion()
    }

    private fun openFolder(folder: LauncherItem.FolderItem) {
        cancelHubScrubDismissAnimator()
        bottomBar.pageIndicator.cancelScrubIfActive()
        if (isIndicatorScrubbing) {
            isIndicatorScrubbing = false
            bottomBar.setScrubModeActive(false, animate = false)
        }
        folderOverlay.show(
            folder = folder,
            loader = app.iconLoader,
            unread = latestUnread,
            cb = object : FolderOverlayView.Callbacks {
                override fun onFolderAppClicked(entry: AppEntry, sourceView: View) {
                    launchAppViaHome(entry)
                }

                override fun onFolderAppLongClicked(folderId: String, app: LauncherItem.AppItem) {
                    showAppActionDialog(app, containingFolderId = folderId)
                }

                override fun onFolderRenamed(folderId: String, newTitle: String) {
                    app.appRepository.renameFolder(folderId, newTitle)
                }

                override fun onFolderDismissed() {
                    ensureBottomBarInvariant(snapExitAnim = false)
                    syncSystemBackGestureExclusion()
                }
            },
        )
        syncSystemBackGestureExclusion()
    }

    private fun syncSystemBackGestureExclusion() {
        if (!::dragLayer.isInitialized) return
        val searchOpen = ::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing
        val folderOpen = ::folderOverlay.isInitialized && folderOverlay.isOpen
        val hubHasBackTarget = ::flowPager.isInitialized &&
            ::pagerAdapter.isInitialized &&
            flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB &&
            pagerAdapter.hubView?.hasActiveBackTarget == true
        dragLayer.allowSystemBackGesture = searchOpen || folderOpen || isEditMode || hubHasBackTarget
    }

    private fun isLauncherModalOpen(): Boolean {
        return isEditMode ||
            (::dragController.isInitialized && dragController.isDragging) ||
            (::splitDragController.isInitialized && splitDragController.isSessionActive) ||
            (::folderOverlay.isInitialized && folderOverlay.isOpen) ||
            (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) ||
            (::cardExpandOverlay.isInitialized && cardExpandOverlay.isExpanding)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
            if (universalSearchOverlay.handleKeyEvent(event)) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE &&
            event.action == KeyEvent.ACTION_DOWN &&
            isSplitStagingActive &&
            !isLauncherModalOpen()
        ) {
            clearSplitStagingMode()
            return true
        }

        if (::flowPager.isInitialized &&
            ::pagerAdapter.isInitialized &&
            flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB &&
            !isLauncherModalOpen()
        ) {
            if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (event.action == KeyEvent.ACTION_DOWN &&
                    pagerAdapter.hubView?.handleKeyShortcut(event.keyCode, event) == true
                ) {
                    return true
                }
            } else if (event.action == KeyEvent.ACTION_DOWN && currentFocus !is EditText) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_SPACE,
                    KeyEvent.KEYCODE_T,
                    KeyEvent.KEYCODE_B,
                    KeyEvent.KEYCODE_U,
                    KeyEvent.KEYCODE_R,
                    KeyEvent.KEYCODE_M,
                    KeyEvent.KEYCODE_L,
                    KeyEvent.KEYCODE_F,
                    KeyEvent.KEYCODE_W,
                    KeyEvent.KEYCODE_I,
                    KeyEvent.KEYCODE_A,
                    KeyEvent.KEYCODE_N,
                    KeyEvent.KEYCODE_P,
                    KeyEvent.KEYCODE_D,
                    KeyEvent.KEYCODE_C,
                    KeyEvent.KEYCODE_S,
                    KeyEvent.KEYCODE_DEL,
                    KeyEvent.KEYCODE_FORWARD_DEL,
                    -> {
                        if (pagerAdapter.hubView?.handleKeyShortcut(event.keyCode, event) == true) {
                            return true
                        }
                    }
                }
            }
        }

        if (::flowPager.isInitialized &&
            ::universalSearchOverlay.isInitialized &&
            flowPager.currentItem >= BB10PageIndicatorView.PAGE_ACTIVE_FRAMES &&
            !inAppPeekStageActive &&
            !isLauncherModalOpen() &&
            !(::homeFlowController.isInitialized && homeFlowController.isHandlingGesture) &&
            !isIndicatorScrubbing &&
            currentFocus !is EditText &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            !event.isCtrlPressed &&
            !event.isAltPressed &&
            !event.isMetaPressed &&
            (event.keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ||
                event.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9)
        ) {
            val uc = event.unicodeChar
            val ch: Char? = when {
                uc > 0 && !Character.isISOControl(uc) -> uc.toChar()
                event.keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                    val base = if (event.isShiftPressed) 'A' else 'a'
                    (base.code + (event.keyCode - KeyEvent.KEYCODE_A)).toChar()
                }
                event.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    ('0'.code + (event.keyCode - KeyEvent.KEYCODE_0)).toChar()
                }
                else -> null
            }
            if (ch != null) {
                if (!pendingLaunchDispatched) {
                    cancelPendingHomeLaunch(clearPlaceholder = true)
                }
                universalSearchOverlay.openWithInitialText(ch.toString(), showSoftInput = false)
                return true
            }
        }

        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (::flowPager.isInitialized &&
            ::pagerAdapter.isInitialized &&
            flowPager.currentItem == BB10PageIndicatorView.PAGE_HUB &&
            !isLauncherModalOpen() &&
            pagerAdapter.hubView?.handleKeyShortcut(keyCode, event) == true
        ) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private data class ComposeOption(
        val label: String,
        val icon: Drawable,
        val action: () -> Unit,
    )

    private fun showHubComposeDialog() {
        val d = resources.displayMetrics.density
        val accentTint = ContextCompat.getColor(this, R.color.bb10_accent)
        val answeredTint = ContextCompat.getColor(this, R.color.bb10_hub_call_answered)

        val options = ArrayList<ComposeOption>()

        options += ComposeOption(
            label = getString(R.string.hub_compose_sms),
            icon = HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.SMS_BUBBLE, accentTint),
            action = {
                if (!app.hubRepository.openSmsCompose(this)) {
                    Toast.makeText(this, R.string.toast_cannot_launch, Toast.LENGTH_SHORT).show()
                }
            },
        )

        options += ComposeOption(
            label = getString(R.string.hub_compose_call),
            icon = HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.CALL_OUTGOING, answeredTint),
            action = {
                if (!app.hubRepository.openCallNumber(this, null)) {
                    Toast.makeText(this, R.string.toast_cannot_launch, Toast.LENGTH_SHORT).show()
                }
            },
        )

        val mailtoPackages = try {
            packageManager.queryIntentActivities(
                Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")),
                0,
            ).mapNotNull { it.activityInfo?.packageName }.toSet()
        } catch (_: Exception) {
            emptySet()
        }

        val defaultSms = app.hubRepository.defaultSmsPackage
        val defaultDialer = app.hubRepository.defaultDialerPackage
        val seenPkgUser = HashSet<String>()
        val emailEntries = ArrayList<AppEntry>()
        val imEntries = ArrayList<AppEntry>()

        for (entry in app.appRepository.allApps.value) {
            if (entry.packageName == packageName) continue
            if (HubDeduplicator.isSmsPackage(entry.packageName, defaultSms) ||
                HubDeduplicator.isDialerPackage(entry.packageName, defaultDialer)
            ) {
                continue
            }
            val dedupKey = "${entry.packageName}#${entry.userHandle.identifier}"
            if (!seenPkgUser.add(dedupKey)) continue

            val isEmailHandler = entry.packageName in mailtoPackages
            val classified = HubDeduplicator.classifyNotification(
                packageName = entry.packageName,
                notificationCategory = null,
                hasMessagingStyle = false,
                isConversation = false,
                title = "",
                body = "",
                defaultSmsPackage = defaultSms,
                defaultDialerPackage = defaultDialer,
            )

            when {
                isEmailHandler || classified == HubCategory.EMAIL -> emailEntries.add(entry)
                classified == HubCategory.MESSAGE -> imEntries.add(entry)
            }
        }

        emailEntries.sortBy { it.label.lowercase() }
        imEntries.sortBy { it.label.lowercase() }

        for (entry in emailEntries) {
            options += ComposeOption(
                label = entry.label,
                icon = BitmapDrawable(resources, app.iconLoader.getAppIcon(entry)),
                action = { launchEmailComposeOrApp(entry, entry.packageName in mailtoPackages) },
            )
        }
        for (entry in imEntries) {
            options += ComposeOption(
                label = entry.label,
                icon = BitmapDrawable(resources, app.iconLoader.getAppIcon(entry)),
                action = { SystemActions.launchApp(this, entry) },
            )
        }

        val iconSizePx = (26 * d).toInt()
        val padHPx = (18 * d).toInt()
        val padVPx = (11 * d).toInt()
        val iconGapPx = (14 * d).toInt()
        val textPrimaryColor = ContextCompat.getColor(this, R.color.bb10_hub_text_primary)

        val listAdapter = object : ArrayAdapter<ComposeOption>(this, 0, options) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = getItem(position)!!
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(padHPx, padVPx, padHPx, padVPx)
                    val iv = ImageView(context).apply {
                        id = android.R.id.icon
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        layoutParams = LinearLayout.LayoutParams(iconSizePx, iconSizePx).apply {
                            marginEnd = iconGapPx
                        }
                    }
                    val tv = TextView(context).apply {
                        id = android.R.id.text1
                        setTextColor(textPrimaryColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        maxLines = 1
                    }
                    addView(iv)
                    addView(
                        tv,
                        LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f,
                        ),
                    )
                }
                row.findViewById<ImageView>(android.R.id.icon).setImageDrawable(item.icon)
                row.findViewById<TextView>(android.R.id.text1).text = item.label
                return row
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.hub_compose_title)
            .setAdapter(listAdapter) { _, which ->
                options.getOrNull(which)?.action?.invoke()
            }
            .show()
    }

    private fun launchEmailComposeOrApp(entry: AppEntry, supportsMailto: Boolean) {
        if (supportsMailto && entry.userHandle == Process.myUserHandle()) {
            try {
                val composeIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
                    setPackage(entry.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(composeIntent)
                return
            } catch (_: Exception) {
                // Fall back to launching the email app's main activity
            }
        }
        SystemActions.launchApp(this, entry)
    }

    private fun enterSplitStagingMode(
        task: ActiveFrameTask,
        desiredStagePosition: Int,
    ) {
        if (task.isLaunchingPlaceholder || task.taskId < 0) return
        if (BB10SystemUiBridge.isKeyguardOrShadeBlockingOverlays()) return
        if (isEditMode) {
            exitEditMode()
        }
        if (::splitDragController.isInitialized) {
            splitDragController.cancel()
        }
        val selection = SplitStageSelection(
            taskId = task.taskId,
            userId = task.userId,
            packageName = task.packageName,
            title = task.title,
            icon = task.icon,
            desiredStagePosition = desiredStagePosition,
            seenInTaskList = true,
            createdAtUptimeMs = SystemClock.uptimeMillis(),
        )
        stagedSplitSelection = selection
        bindSplitStagingBannerVisuals(selection)
        splitStagingBar.visibility = View.VISIBLE
        if (::pagerAdapter.isInitialized) {
            pagerAdapter.setStagedSplitTaskId(selection.taskId)
        }
    }

    private fun applyStageSplitFromIntentIfPresent(intent: Intent?): Boolean {
        if (intent == null) return false
        val stageTaskId = intent.getIntExtra(EXTRA_STAGE_SPLIT_TASK_ID, ActivityTaskManager.INVALID_TASK_ID)
        if (stageTaskId == ActivityTaskManager.INVALID_TASK_ID || stageTaskId < 0) {
            return false
        }
        val desiredPos = intent.getIntExtra(
            EXTRA_STAGE_SPLIT_POSITION,
            SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT,
        )
        val pkg = intent.getStringExtra(EXTRA_STAGE_SPLIT_PKG)?.trim().orEmpty()
        val userId = intent.getIntExtra(EXTRA_STAGE_SPLIT_USER_ID, UserHandle.myUserId())
        intent.removeExtra(EXTRA_STAGE_SPLIT_TASK_ID)
        intent.removeExtra(EXTRA_STAGE_SPLIT_POSITION)
        intent.removeExtra(EXTRA_STAGE_SPLIT_PKG)
        intent.removeExtra(EXTRA_STAGE_SPLIT_USER_ID)

        if (BB10SystemUiBridge.isKeyguardOrShadeBlockingOverlays() || pkg.isEmpty()) {
            return false
        }

        val existingTask = app.recentTasksRepository.tasks.value.firstOrNull {
            it.taskId == stageTaskId && !it.isLaunchingPlaceholder
        }
        val resolvedTitle = existingTask?.title ?: resolveAppLabelFallback(pkg, userId)
        val resolvedIcon = existingTask?.icon ?: app.iconLoader.getPackageIcon(pkg, userId)
        val selection = SplitStageSelection(
            taskId = stageTaskId,
            userId = userId,
            packageName = pkg,
            title = resolvedTitle,
            icon = resolvedIcon,
            desiredStagePosition = desiredPos,
            seenInTaskList = existingTask != null,
            createdAtUptimeMs = SystemClock.uptimeMillis(),
        )
        stagedSplitSelection = selection
        bindSplitStagingBannerVisuals(selection)
        splitStagingBar.visibility = View.VISIBLE
        if (::pagerAdapter.isInitialized) {
            pagerAdapter.setStagedSplitTaskId(selection.taskId)
        }
        return true
    }

    private fun resolveAppLabelFallback(packageName: String, userId: Int): String {
        app.appRepository.allApps.value.firstOrNull {
            it.packageName == packageName && it.userHandle.identifier == userId
        }?.label?.takeIf { it.isNotBlank() }?.let { return it }

        return try {
            val launcherApps = getSystemService(LauncherApps::class.java)
            val appInfo = launcherApps?.getApplicationInfo(packageName, 0, UserHandle.of(userId))
            if (appInfo != null) {
                packageManager.getApplicationLabel(appInfo).toString().trim().ifEmpty { packageName }
            } else {
                packageName
            }
        } catch (_: Exception) {
            packageName
        }
    }

    private fun bindSplitStagingBannerVisuals(selection: SplitStageSelection) {
        if (!::splitStagingBar.isInitialized) return
        splitStagingIcon.setImageBitmap(selection.icon)
        splitStagingHint.text = getString(R.string.split_staging_banner_hint, selection.title)
    }

    private fun clearSplitStagingMode() {
        val hadStaged = stagedSplitSelection != null
        stagedSplitSelection = null
        if (::splitStagingBar.isInitialized && splitStagingBar.visibility != View.GONE) {
            splitStagingBar.visibility = View.GONE
        }
        if (hadStaged && ::pagerAdapter.isInitialized) {
            pagerAdapter.setStagedSplitTaskId(-1)
        }
    }

    /**
     * Intercepts ALL app launch entry points (App Grid, `FolderOverlayView`, physical-keyboard
     * `UniversalSearchOverlayView`, and Bottom Bar shortcuts) while Split Staging Mode is active.
     */
    private fun handleStagedSplitAppLaunch(
        staged: SplitStageSelection,
        entry: AppEntry,
    ) {
        app.searchRepository.recordAppLaunch(entry.key)
        cancelPendingHomeLaunch(clearPlaceholder = true)
        if (::universalSearchOverlay.isInitialized && universalSearchOverlay.isShowing) {
            universalSearchOverlay.close(animate = false)
        }
        if (::folderOverlay.isInitialized && folderOverlay.isOpen) {
            folderOverlay.dismiss()
        }
        if (isEditMode) {
            exitEditMode()
        }
        homeFlowController.cancelImmediately()

        val targetUserId = entry.userHandle.identifier
        val runningTasks = app.recentTasksRepository.tasks.value
        val existingPartner = runningTasks.firstOrNull {
            !it.isLaunchingPlaceholder &&
                it.taskId >= 0 &&
                it.taskId != staged.taskId &&
                it.matchesMainLauncherEntry(entry)
        } ?: runningTasks.firstOrNull {
            !it.isLaunchingPlaceholder &&
                it.taskId >= 0 &&
                it.taskId != staged.taskId &&
                it.packageName == entry.packageName &&
                it.userId == targetUserId
        }

        if (existingPartner != null) {
            clearSplitStagingMode()
            val ok = BB10SystemUiBridge.startSplitTasks(
                taskId1 = staged.taskId,
                options1 = Bundle(),
                taskId2 = existingPartner.taskId,
                options2 = Bundle(),
                splitPosition = staged.desiredStagePosition,
                snapPosition = SplitScreenConstants.SNAP_TO_2_50_50,
            )
            if (!ok) {
                Toast.makeText(this, R.string.toast_split_screen_unavailable, Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (entry.packageName == staged.packageName &&
            targetUserId == staged.userId &&
            !supportsMultiInstanceSplit(entry.componentName, targetUserId)
        ) {
            Toast.makeText(
                this,
                getString(R.string.toast_split_same_app_unsupported, entry.label),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        val explicitLaunchIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = entry.componentName
            setPackage(entry.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        val pendingIntent = try {
            PendingIntent.getActivityAsUser(
                this,
                0,
                explicitLaunchIntent,
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                null,
                entry.userHandle,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed creating PendingIntent for split launch ${entry.componentName}", e)
            null
        }

        // `pendingIntent` ALWAYS enters `sidePosition` in WM Shell `StageCoordinator.startIntentAndTask`
        // while `staged.taskId` enters the opposite stage (`mMainStage`), so reverse `desiredStagePosition`!
        val sidePosition = if (staged.desiredStagePosition == SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT) {
            SplitScreenConstants.SPLIT_POSITION_BOTTOM_OR_RIGHT
        } else {
            SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT
        }

        clearSplitStagingMode()
        val ok = if (pendingIntent != null) {
            BB10SystemUiBridge.startIntentAndTask(
                pendingIntent = pendingIntent,
                userId1 = targetUserId,
                options1 = Bundle(),
                taskId = staged.taskId,
                options2 = Bundle(), // Must be non-null so WM Shell attaches fillInIntent when needed!
                sidePosition = sidePosition,
                snapPosition = SplitScreenConstants.SNAP_TO_2_50_50,
            )
        } else {
            false
        }
        if (!ok) {
            Toast.makeText(this, R.string.toast_split_screen_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun supportsMultiInstanceSplit(componentName: ComponentName, userId: Int): Boolean {
        try {
            val activityProp = packageManager.getPropertyAsUser(
                WindowManager.PROPERTY_SUPPORTS_MULTI_INSTANCE_SYSTEM_UI,
                componentName.packageName,
                componentName.className,
                userId,
            )
            if (activityProp.isBoolean) {
                return activityProp.boolean
            }
        } catch (_: PackageManager.NameNotFoundException) {
        } catch (_: Exception) {
        }
        try {
            val appProp = packageManager.getPropertyAsUser(
                WindowManager.PROPERTY_SUPPORTS_MULTI_INSTANCE_SYSTEM_UI,
                componentName.packageName,
                null,
                userId,
            )
            if (appProp.isBoolean) {
                return appProp.boolean
            }
        } catch (_: PackageManager.NameNotFoundException) {
        } catch (_: Exception) {
        }
        return false
    }

    private fun showActiveFrameMenu(task: ActiveFrameTask) {
        val lockLabel = if (task.isLocked) {
            getString(R.string.frame_action_unlock)
        } else {
            getString(R.string.frame_action_lock)
        }

        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (!task.isLaunchingPlaceholder && !BB10SystemUiBridge.isKeyguardOrShadeBlockingOverlays()) {
            actions += getString(R.string.frame_action_split_screen) to {
                enterSplitStagingMode(
                    task = task,
                    desiredStagePosition = SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT,
                )
            }
            if (task.isSplitPaired) {
                actions += getString(R.string.frame_action_exit_split_fullscreen) to {
                    clearSplitStagingMode()
                    app.recentTasksRepository.unpairAndOpenFullscreen(this, task)
                }
            }
        }
        actions += lockLabel to { app.recentTasksRepository.toggleLock(task.packageName, task.userId) }
        actions += getString(R.string.app_action_app_info) to {
            val entry = AppEntry(
                componentName = task.componentName,
                userHandle = UserHandle.of(task.userId),
                userSerial = 0L,
                label = task.title,
                isSystemApp = false,
            )
            SystemActions.openAppInfo(this, entry)
        }
        actions += getString(R.string.frame_action_close) to {
            if (stagedSplitSelection?.taskId == task.taskId) {
                clearSplitStagingMode()
            }
            app.recentTasksRepository.closeTask(task.taskId)
        }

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
        private const val TAG = "LauncherActivity"
        private const val STATE_CURRENT_PAGE = "state_current_page"
        private const val HOME_LAUNCH_HOLD_MS = 160L
        private const val HOME_RESUME_HOLD_MS = 80L
        private const val NO_PAUSE_LAUNCH_FALLBACK_MS = 450L
        private const val PLACEHOLDER_SAFETY_TIMEOUT_MS = 5500L
        private const val RESUME_OVERLAY_GRACE_MS = 650L
        private const val MINIMIZE_LANDING_SAFETY_TIMEOUT_MS = 650L
        private const val SPLIT_STAGE_INITIAL_SYNC_GRACE_MS = 1500L
        const val EXTRA_TARGET_PAGE = "org.p26.bb10launcher.extra.TARGET_PAGE"
        const val EXTRA_QUICKSTEP_TARGET_PAGE = "bb10_target_page"
        const val EXTRA_TRANSIENT_IN_APP_PEEK = "bb10_transient_in_app_peek"
        const val EXTRA_TRANSIENT_IN_APP_PEEK_ALT = "org.p26.bb10launcher.extra.TRANSIENT_IN_APP_PEEK"
        const val EXTRA_SKIP_GESTURE_CONTRACT = "org.p26.bb10launcher.extra.SKIP_GESTURE_CONTRACT"
        const val EXTRA_STAGE_SPLIT_TASK_ID = "org.p26.bb10launcher.extra.STAGE_SPLIT_TASK_ID"
        const val EXTRA_STAGE_SPLIT_POSITION = "org.p26.bb10launcher.extra.STAGE_SPLIT_POSITION"
        const val EXTRA_STAGE_SPLIT_PKG = "org.p26.bb10launcher.extra.STAGE_SPLIT_PKG"
        const val EXTRA_STAGE_SPLIT_USER_ID = "org.p26.bb10launcher.extra.STAGE_SPLIT_USER_ID"
        const val TARGET_HUB = "hub"
        const val TARGET_ACTIVE_FRAMES = "active_frames"
        const val TARGET_APP_GRID = "app_grid"
    }
}
