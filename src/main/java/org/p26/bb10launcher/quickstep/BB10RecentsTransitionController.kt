/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.quickstep

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.WindowConfiguration
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.RemoteAnimationTarget
import android.view.Surface
import android.view.SurfaceControl
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.window.PictureInPictureSurfaceTransaction
import android.window.TaskSnapshot
import android.window.TaskSnapshotManager
import android.window.TransitionInfo
import com.android.internal.os.IResultReceiver
import com.android.systemui.shared.system.QuickStepContract
import java.util.concurrent.atomic.AtomicLong
import com.android.wm.shell.recents.IRecentsAnimationController
import com.android.wm.shell.recents.IRecentsAnimationRunner
import com.android.wm.shell.shared.TransitionUtil
import com.android.wm.shell.shared.split.SplitBounds
import com.android.wm.shell.shared.split.SplitScreenConstants
import org.p26.bb10launcher.BB10LauncherApplication
import org.p26.bb10launcher.model.RecentTasksRepository
import org.p26.bb10launcher.ui.activeframes.ActiveFrameCardView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Standalone single-threaded BB10 in-app QuickStep transition & 2-stage Peek/Hub Drawer engine.
 *
 * State machine:
 * `IDLE -> STARTING -> DRAGGING_PEEK / DRAGGING_HUB -> SETTLING_HOME / SETTLING_HUB / SETTLING_APP / SETTLING_PIP -> CLEANUP -> IDLE`
 *
 * Runs 100% inside `org.p26.bb10launcher` with zero `RecentsActivity` and zero cross-process
 * `SurfaceControlViewHost` stage copies: `LauncherActivity` sits transiently underneath at
 * `(0, 0)` scale `1.0f` (`alpha = 1.0f`) and renders the left notification Bell, edge gradients,
 * and live `HubPeekContentView` directly in-process via [BB10QuickstepHostRegistry].
 */
internal class BB10RecentsTransitionController(
    context: Context,
) {
    private enum class State {
        IDLE,
        STARTING,
        DRAGGING_PEEK,
        DRAGGING_HUB,
        SETTLING_HOME,
        SETTLING_HUB,
        SETTLING_APP,
        SETTLING_PIP,
        CLEANUP,
    }

    private enum class ReleaseBranch {
        COMMIT_HUB,
        RETURN_TO_APP,
        COMMIT_ACTIVE_FRAMES,
    }

    private data class PendingRelease(
        val cancelled: Boolean,
        val vxPxPerMs: Float,
        val vyPxPerMs: Float,
    )

    private data class SplitTargetSettleSpec(
        val target: RemoteAnimationTarget,
        val bufW: Int,
        val bufH: Int,
        val deltaRot: Int,
        val startDstRect: RectF,
        val endDstRect: RectF,
        val startRotCrop: RectF,
        val endRotCrop: RectF,
        val endRadiusPx: Float,
        val endShadowPx: Float,
        val fadeOut: Boolean,
    )

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val helperThread = HandlerThread(
        "bb10-recents-helper",
        Process.THREAD_PRIORITY_DISPLAY,
    ).apply { start() }
    private val helperHandler = Handler(helperThread.looper)

    private val vibrator: Vibrator? = appContext.getSystemService(Vibrator::class.java)
    private val tickEffect: VibrationEffect? = runCatching {
        VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
    }.getOrNull()

    private val decelerate = DecelerateInterpolator()
    private val popOvershoot = OvershootInterpolator(0.35f)
    private val minimizeInterpolator = PathInterpolator(0.18f, 1f, 0.30f, 1f)
    private val pipInterpolator = PathInterpolator(0.20f, 0f, 0f, 1f)

    private val appMatrix = Matrix()
    private val dividerMatrix = Matrix()
    private val homeMatrix = Matrix()
    private val tmpFloat9 = FloatArray(9)
    private val appCrop = Rect()
    private val dividerCrop = Rect()
    private val tmpScreenRect = Rect()
    private val tmpVisibleRect = Rect()
    private val tmpDisplayRect = Rect()
    private val currentAppRect = RectF()

    @Volatile
    private var state: State = State.IDLE

    @Volatile
    var lastFinishToHomeUptimeMs: Long = 0L
        private set

    val isTransitionRunning: Boolean
        get() = state != State.IDLE

    val isSettlingToHome: Boolean
        get() = state == State.SETTLING_HOME ||
            state == State.SETTLING_HUB ||
            state == State.SETTLING_PIP

    val isInLivePeekStage: Boolean
        get() {
            val s = state
            return s == State.STARTING ||
                s == State.DRAGGING_PEEK ||
                s == State.DRAGGING_HUB ||
                s == State.SETTLING_HUB ||
                s == State.SETTLING_APP
        }

    private val sessionCounter = AtomicLong(0L)
    private var activeSessionId: Long = 0L
    private var startGestureUptimeMs: Long = 0L
    private var pendingHubHandoffComplete: (() -> Unit)? = null
    private var activeController: IRecentsAnimationController? = null
    private var allReceivedTargets: Array<RemoteAnimationTarget> = emptyArray()
    private var closingAppTargets: List<RemoteAnimationTarget> = emptyList()
    private var closingDividerTargets: List<RemoteAnimationTarget> = emptyList()
    private var closingDimLayerTargets: List<RemoteAnimationTarget> = emptyList()
    private var activeSplitBounds: SplitBounds? = null
    private var openingHomeTargets: List<RemoteAnimationTarget> = emptyList()
    private var wallpaperTargets: List<RemoteAnimationTarget> = emptyList()

    private val isMultiSplitClosing: Boolean
        get() = closingAppTargets.size >= 2 || closingDividerTargets.isNotEmpty()

    // Display geometry captured at gesture start (in current logical display rotation)
    private var displayW: Int = 1440
    private var displayH: Int = 1440
    private var displayRotation: Int = Surface.ROTATION_0
    private var density: Float = appContext.resources.displayMetrics.density
    private var touchSlop: Float = ViewConfiguration.get(appContext).scaledTouchSlop.toFloat()
    private var flingThresholdPxPerMs: Float = 1.0f

    // Live pointer & 2-stage BB10 Peek / Hub Drawer physics
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var peakUpDist: Float = 0f

    private var verticalProgress: Float = 0f
    private var curtainX: Float = 0f
    private var maxHubRevealFrac: Float = 0f
    private var bellAlpha: Float = 0f
    private var dateAlpha: Float = 0f

    private var plateauAnchorSet: Boolean = false
    private var plateauAnchorX: Float = 0f
    private var hubDrawerEngaged: Boolean = false
    private var hubDrawerPopped: Boolean = false
    private var everPoppedHub: Boolean = false
    private var horizontalAnchorX: Float = 0f
    private var popAnchorX: Float = 0f
    private var popPeakX: Float = 0f
    private var popOffsetPx: Float = 0f
    private var drawerEngageVp: Float = 0f

    private var peekHapticPlayed: Boolean = false
    private var peekZoneEnteredMs: Long = 0L
    private var peekDwellScheduled: Boolean = false
    private var hasShownSystemUiBlackDate: Boolean = false

    private var pendingRelease: PendingRelease? = null
    private var willFinishToHome: Boolean = false
    private var finishRequested: Boolean = false
    private var minimizingToSlot0: Boolean = false
    private var slot0Revealed: Boolean = false
    private var activePipTaskId: Int = -1
    private var activePipComponent: ComponentName? = null

    private var popAnimator: ValueAnimator? = null
    private var settleAnimator: ValueAnimator? = null
    private var pendingRecentsIntent: PendingIntent? = null

    private val hostListener = object : BB10QuickstepHostRegistry.Listener {
        override fun onHostChanged(host: BB10QuickstepHost?) {
            if (host == null) return
            mainHandler.post {
                if (state == State.STARTING ||
                    state == State.DRAGGING_PEEK ||
                    state == State.DRAGGING_HUB
                ) {
                    host.onInAppPeekStarted()
                    host.onInAppPeekProgress(verticalProgress, curtainX, bellAlpha, dateAlpha)
                }
            }
        }
    }

    private fun isHubHeaderRevealed(): Boolean {
        val w = displayW.toFloat().coerceAtLeast(1f)
        return hubDrawerPopped || curtainX > w * HUB_HEADER_REVEAL_FRAC
    }

    private val peekDwellRunnable = Runnable {
        peekDwellScheduled = false
        if ((state == State.STARTING || state == State.DRAGGING_PEEK || state == State.DRAGGING_HUB) &&
            !isHubHeaderRevealed() &&
            verticalProgress >= PEEK_DWELL_VP_THRESHOLD
        ) {
            hasShownSystemUiBlackDate = true
            BB10SystemUiBridge.updatePeekStatusBar(
                showBatteryPercent = true,
                showBlackDateHeader = true,
            )
            recomputeBellAndDateAlpha()
            applyLiveDragVisuals()
        }
    }

    private val startWatchdogRunnable = Runnable {
        if (state == State.STARTING) {
            Log.w(TAG, "Recents transition start timed out (session=$activeSessionId); cleaning up")
            abortLocalSession(
                reason = "startWatchdogTimeout",
                clearStatusBarImmediate = true,
                notifyHostCancelled = true,
            )
        }
    }

    private val finishWatchdogRunnable = Runnable {
        if (state != State.IDLE) {
            Log.w(TAG, "Recents transition settle/finish watchdog fired in state=$state")
            val wasMinimize = minimizingToSlot0
            abortLocalSession(
                reason = "finishWatchdogTimeout",
                clearStatusBarImmediate = true,
                notifyHostCancelled = !wasMinimize,
                notifyMinimizeFinished = wasMinimize,
            )
        }
    }

    init {
        BB10QuickstepHostRegistry.addListener(hostListener)
    }

    fun destroy() {
        BB10QuickstepHostRegistry.removeListener(hostListener)
        forceAbortAndCleanup("destroy")
        helperThread.quitSafely()
    }

    /**
     * Begins a new in-app BB10 Flow & Peek recents transition from the bottom bezel.
     * Must be called on the main thread right after `InputMonitor.pilferPointers()`.
     */
    fun startGesture(
        downX: Float,
        downY: Float,
        currentX: Float,
        currentY: Float,
        downEventTimeMs: Long,
        logicalWidth: Int,
        logicalHeight: Int,
        rotation: Int,
    ): Boolean {
        if (state != State.IDLE) {
            Log.w(TAG, "Ignoring startGesture while transition is already in state=$state")
            return false
        }
        val recentTasks = BB10SystemUiBridge.getRecentTasksProxy()
        if (recentTasks == null) {
            Log.w(TAG, "Cannot start recents transition: IRecentTasks proxy is null")
            return false
        }

        val dm = appContext.resources.displayMetrics
        density = dm.density
        val vc = ViewConfiguration.get(appContext)
        touchSlop = vc.scaledTouchSlop.toFloat()
        flingThresholdPxPerMs = max(
            vc.scaledMinimumFlingVelocity * 2.5f / 1000f,
            0.85f * density,
        )

        displayW = logicalWidth.coerceAtLeast(1)
        displayH = logicalHeight.coerceAtLeast(1)
        displayRotation = rotation
        currentAppRect.set(0f, 0f, displayW.toFloat(), displayH.toFloat())

        val sessionId = sessionCounter.incrementAndGet()
        activeSessionId = sessionId
        startGestureUptimeMs = SystemClock.uptimeMillis()
        pendingHubHandoffComplete = null
        state = State.STARTING
        activeController = null
        allReceivedTargets = emptyArray()
        closingAppTargets = emptyList()
        closingDividerTargets = emptyList()
        closingDimLayerTargets = emptyList()
        activeSplitBounds = null
        openingHomeTargets = emptyList()
        wallpaperTargets = emptyList()
        pendingRelease = null
        willFinishToHome = false
        finishRequested = false
        minimizingToSlot0 = false
        slot0Revealed = false
        activePipTaskId = -1
        activePipComponent = null

        this.downX = downX
        this.downY = downY
        this.lastX = currentX
        this.lastY = currentY
        this.peakUpDist = max(0f, downY - currentY)

        verticalProgress = 0f
        curtainX = 0f
        maxHubRevealFrac = 0f
        bellAlpha = 0f
        dateAlpha = 0f
        plateauAnchorSet = false
        plateauAnchorX = currentX
        hubDrawerEngaged = false
        hubDrawerPopped = false
        everPoppedHub = false
        horizontalAnchorX = currentX
        popAnchorX = currentX
        popPeakX = currentX
        popOffsetPx = 0f
        drawerEngageVp = 0f
        peekHapticPlayed = false
        peekZoneEnteredMs = 0L
        hasShownSystemUiBlackDate = false
        cancelPeekDwellTimer()
        cancelPopAnimator()
        cancelSettleAnimator()

        // Stage 1 status bar: immediately show battery percentage while keeping date retracted
        BB10SystemUiBridge.updatePeekStatusBar(
            showBatteryPercent = true,
            showBlackDateHeader = false,
        )
        BB10QuickstepHostRegistry.activeHost?.onInAppPeekStarted()
        updateDragPhysics(currentX, currentY, currentX - downX, max(0f, downY - currentY))

        val runner = RunnerImpl(sessionId)
        val pendingIntent = getOrCreateLauncherPendingIntent()
        val fillInIntent = Intent().apply {
            putExtra(EXTRA_TRANSIENT_IN_APP_PEEK, true)
        }
        val options = ActivityOptions.makeBasic().apply {
            setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS,
            )
            setTransientLaunch()
            setSourceInfo(ActivityOptions.SourceInfo.TYPE_RECENTS_ANIMATION, downEventTimeMs)
            setLaunchDisplayId(Display.DEFAULT_DISPLAY)
        }

        mainHandler.removeCallbacks(startWatchdogRunnable)
        mainHandler.postDelayed(startWatchdogRunnable, START_WATCHDOG_TIMEOUT_MS)

        return try {
            recentTasks.startRecentsTransition(
                pendingIntent,
                fillInIntent,
                options.toBundle(),
                null,
                appContext.iApplicationThread,
                runner,
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed calling IRecentTasks.startRecentsTransition", e)
            abortLocalSession(
                reason = "startRecentsTransitionException",
                clearStatusBarImmediate = true,
                notifyHostCancelled = true,
            )
            false
        }
    }

    fun onTouchMove(x: Float, y: Float) {
        if (state != State.STARTING &&
            state != State.DRAGGING_PEEK &&
            state != State.DRAGGING_HUB
        ) {
            return
        }
        if (pendingRelease != null) return

        val stepDx = x - lastX
        val stepDyUp = lastY - y
        lastX = x
        lastY = y
        updateDragPhysics(x, y, stepDx, stepDyUp)
    }

    fun onPointerShift(deltaX: Float, deltaY: Float) {
        if (state != State.STARTING &&
            state != State.DRAGGING_PEEK &&
            state != State.DRAGGING_HUB
        ) {
            return
        }
        downX += deltaX
        downY += deltaY
        if (plateauAnchorSet) {
            plateauAnchorX += deltaX
        }
        if (hubDrawerEngaged) {
            horizontalAnchorX += deltaX
            popAnchorX += deltaX
            popPeakX += deltaX
        }
        lastX += deltaX
        lastY += deltaY
    }

    fun onTouchUp(vxPxPerSec: Float, vyPxPerSec: Float, cancelled: Boolean) {
        if (state != State.STARTING &&
            state != State.DRAGGING_PEEK &&
            state != State.DRAGGING_HUB
        ) {
            return
        }
        val release = PendingRelease(
            cancelled = cancelled,
            vxPxPerMs = vxPxPerSec / 1000f,
            vyPxPerMs = vyPxPerSec / 1000f,
        )
        if (state == State.STARTING || activeController == null) {
            pendingRelease = release
            return
        }
        resolveAndSettle(release)
    }

    /**
     * If a previous gesture is already in its final frames settling onto Home/Hub when the user
     * touches down again, snap the settle animator to its end frame so Home is immediately
     * interactive without ever starting an overlapping recents transition.
     */
    fun fastFinishIfSettlingToHome() {
        onNewTouchDownWhileRunning()
    }

    /**
     * Self-heals or snaps an in-flight recents transition when a brand-new `ACTION_DOWN` arrives
     * on the display:
     * - Settling transitions snap synchronously to their end frame;
     * - Stale `STARTING` sessions (e.g. WM Shell silently skipped `startRecentsTransition` due to
     *   `existing_running_transition`) or orphaned `DRAGGING_*` sessions immediately abort/settle
     *   so `LauncherActivity` is never stranded in `inAppPeekStageActive = true`.
     */
    fun onNewTouchDownWhileRunning() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onNewTouchDownWhileRunning() }
            return
        }
        when (state) {
            State.SETTLING_HOME, State.SETTLING_HUB, State.SETTLING_PIP, State.SETTLING_APP -> {
                val anim = settleAnimator
                if (anim != null) {
                    try {
                        anim.end()
                    } catch (_: Exception) {
                    }
                }
                pendingHubHandoffComplete?.invoke()
            }
            State.STARTING -> {
                val elapsed = SystemClock.uptimeMillis() - startGestureUptimeMs
                if (activeController == null && (pendingRelease != null || elapsed >= 160L)) {
                    forceAbortAndCleanup("newTouchDownDuringStaleStart")
                }
            }
            State.DRAGGING_PEEK, State.DRAGGING_HUB -> {
                onTouchUp(vxPxPerSec = 0f, vyPxPerSec = 0f, cancelled = true)
                try {
                    settleAnimator?.end()
                } catch (_: Exception) {
                }
            }
            State.CLEANUP -> {
                if (willFinishToHome) {
                    BB10QuickstepHostRegistry.activeHost?.ensureHomeInteractiveIfIdle()
                }
            }
            State.IDLE -> Unit
        }
    }

    fun onSystemUiFlagsChanged(flags: Long) {
        if (state == State.IDLE) return
        val lockOrSleepMask =
            QuickStepContract.SYSUI_STATE_STATUS_BAR_KEYGUARD_SHOWING or
                QuickStepContract.SYSUI_STATE_BOUNCER_SHOWING or
                QuickStepContract.SYSUI_STATE_DEVICE_DOZING
        if ((flags and lockOrSleepMask) != 0L) {
            forceAbortAndCleanup("sysUiLockedOrDozing")
        }
    }

    fun forceAbortAndCleanup(reason: String) {
        if (state == State.IDLE) return
        Log.i(TAG, "forceAbortAndCleanup: reason=$reason state=$state session=$activeSessionId")
        val controller = activeController
        val toHome = willFinishToHome
        val wasMinimize = minimizingToSlot0
        maybeAbortActivePip()
        abortLocalSession(
            reason = reason,
            clearStatusBarImmediate = true,
            notifyHostCancelled = !wasMinimize,
            notifyMinimizeFinished = wasMinimize,
        )
        if (controller != null) {
            helperHandler.post {
                try {
                    controller.finish(toHome, false, null)
                } catch (_: RemoteException) {
                }
            }
        }
    }

    private fun getOrCreateLauncherPendingIntent(): PendingIntent {
        pendingRecentsIntent?.let { return it }
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            setPackage(appContext.packageName)
            setClassName(appContext.packageName, LAUNCHER_ACTIVITY_CLASS)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_TRANSIENT_IN_APP_PEEK, true)
        }
        val creatorOptions = ActivityOptions.makeBasic()
            .setPendingIntentCreatorBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
            )
            .setLaunchDisplayId(Display.DEFAULT_DISPLAY)
            .toBundle()
        return PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_RECENTS_TRANSITION,
            homeIntent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            creatorOptions,
        ).also { pendingRecentsIntent = it }
    }

    private fun computeStickyCurtainX(x: Float, w: Float): Float {
        val dxFrac = ((x - horizontalAnchorX) / w).coerceAtLeast(0f)
        val p = (dxFrac / POP_THRESHOLD_FRAC).coerceIn(0f, 1f)
        // Rubbery sticky resistance: 0% -> 13% W over 0..24% W drag
        return w * STICKY_MAX_REVEAL_FRAC * (0.65f * p + 0.35f * p * p)
    }

    private fun computePoppedCurtainX(x: Float, w: Float): Float {
        return (w * POP_OPEN_BASE_FRAC + (x - popAnchorX) * 0.85f)
            .coerceIn(w * 0.52f, w * 0.92f)
    }

    private fun computeCurrentDrawerTargetX(x: Float, w: Float): Float {
        if (!hubDrawerEngaged) return 0f
        return if (hubDrawerPopped) computePoppedCurtainX(x, w) else computeStickyCurtainX(x, w)
    }

    private fun animatePopOffset(fromOffset: Float, durationMs: Long, useOvershoot: Boolean) {
        cancelPopAnimator()
        popOffsetPx = fromOffset
        val anim = ValueAnimator.ofFloat(fromOffset, 0f).apply {
            duration = durationMs
            interpolator = if (useOvershoot) popOvershoot else decelerate
            addUpdateListener { va ->
                if (state != State.STARTING &&
                    state != State.DRAGGING_PEEK &&
                    state != State.DRAGGING_HUB
                ) {
                    return@addUpdateListener
                }
                val w = displayW.toFloat()
                popOffsetPx = va.animatedValue as Float
                val target = computeCurrentDrawerTargetX(lastX, w)
                curtainX = (target + popOffsetPx).coerceIn(0f, w * 0.94f)
                maxHubRevealFrac = max(maxHubRevealFrac, curtainX / w)
                recomputeBellAndDateAlpha()
                applyLiveDragVisuals()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (popAnimator === animation) {
                        popAnimator = null
                        popOffsetPx = 0f
                    }
                }
            })
        }
        popAnimator = anim
        anim.start()
    }

    private fun updateDragPhysics(
        x: Float,
        y: Float,
        stepDx: Float,
        stepDyUp: Float,
    ) {
        val w = displayW.toFloat()
        val h = displayH.toFloat()
        val upDist = max(0f, downY - y)
        if (upDist > peakUpDist) {
            peakUpDist = upDist
        }
        val plateauPx = (h * VERTICAL_PLATEAU_FRACTION).coerceAtLeast(1f)

        if (!hubDrawerEngaged) {
            verticalProgress = (upDist / plateauPx).coerceIn(0f, 1f)
            if (verticalProgress >= 0.72f && !peekHapticPlayed) {
                peekHapticPlayed = true
                performTickHaptic()
            }

            if (verticalProgress >= 0.48f) {
                if (!plateauAnchorSet ||
                    x < plateauAnchorX ||
                    (stepDyUp > 0f && stepDyUp > abs(stepDx) * 1.15f)
                ) {
                    plateauAnchorSet = true
                    plateauAnchorX = x
                }
            } else {
                plateauAnchorSet = false
            }

            val dxFromPlateau = if (plateauAnchorSet) x - plateauAnchorX else 0f
            val rightEngageThreshold = max(touchSlop * 2.0f, 22f * density)
            if (verticalProgress >= 0.50f &&
                plateauAnchorSet &&
                dxFromPlateau > rightEngageThreshold
            ) {
                hubDrawerEngaged = true
                hubDrawerPopped = false
                horizontalAnchorX = x
                drawerEngageVp = verticalProgress
                cancelPopAnimator()
                curtainX = 0f
                if (state == State.DRAGGING_PEEK) {
                    state = State.DRAGGING_HUB
                }
            }
        } else {
            if (!hubDrawerPopped) {
                val dxFrac = ((x - horizontalAnchorX) / w).coerceAtLeast(0f)
                if (dxFrac >= POP_THRESHOLD_FRAC) {
                    val curShown = curtainX
                    hubDrawerPopped = true
                    everPoppedHub = true
                    popAnchorX = x
                    popPeakX = x
                    val openTarget = computePoppedCurtainX(x, w)
                    performTickHaptic()
                    animatePopOffset(
                        fromOffset = curShown - openTarget,
                        durationMs = POP_OPEN_ANIM_MS,
                        useOvershoot = true,
                    )
                    curtainX = (openTarget + popOffsetPx).coerceIn(0f, w * 0.94f)
                } else if (x < horizontalAnchorX - touchSlop && curtainX <= 4f * density) {
                    hubDrawerEngaged = false
                    plateauAnchorSet = true
                    plateauAnchorX = x
                    cancelPopAnimator()
                    curtainX = 0f
                    verticalProgress = (upDist / plateauPx).coerceIn(0f, 1f)
                    if (state == State.DRAGGING_HUB) {
                        state = State.DRAGGING_PEEK
                    }
                } else {
                    val baseCurtain = computeStickyCurtainX(x, w)
                    curtainX = (baseCurtain + popOffsetPx).coerceIn(0f, w * 0.94f)
                }
            } else {
                popPeakX = max(popPeakX, x)
                if ((popPeakX - x) >= w * PULLBACK_CLOSE_FRAC) {
                    val curShown = curtainX
                    hubDrawerPopped = false
                    horizontalAnchorX = x
                    animatePopOffset(
                        fromOffset = curShown,
                        durationMs = PULLBACK_CLOSE_ANIM_MS,
                        useOvershoot = false,
                    )
                    curtainX = popOffsetPx.coerceIn(0f, w * 0.94f)
                } else {
                    val openTarget = computePoppedCurtainX(x, w)
                    curtainX = (openTarget + popOffsetPx).coerceIn(0f, w * 0.94f)
                }
            }

            maxHubRevealFrac = max(maxHubRevealFrac, curtainX / w)
            if (hubDrawerEngaged) {
                val ramp = ((curtainX / w) / 0.14f).coerceIn(0f, 1f)
                verticalProgress = max(
                    lerp(drawerEngageVp, 1f, ramp),
                    (upDist / plateauPx).coerceIn(0f, 1f),
                )
            }
        }

        updateStatusBarDwellAndRetraction()
        recomputeBellAndDateAlpha()
        applyLiveDragVisuals()
    }

    private fun updateStatusBarDwellAndRetraction() {
        val hubLaterallyRevealed = isHubHeaderRevealed()
        val nowMs = SystemClock.uptimeMillis()
        if (hubLaterallyRevealed) {
            peekZoneEnteredMs = 0L
            cancelPeekDwellTimer()
            hasShownSystemUiBlackDate = false
            BB10SystemUiBridge.updatePeekStatusBar(
                showBatteryPercent = true,
                showBlackDateHeader = false,
            )
            return
        }

        if (verticalProgress >= PEEK_DWELL_VP_THRESHOLD) {
            if (peekZoneEnteredMs == 0L) {
                peekZoneEnteredMs = nowMs
            }
            val elapsed = nowMs - peekZoneEnteredMs
            if (elapsed >= PEEK_DATE_DWELL_MS) {
                cancelPeekDwellTimer()
                hasShownSystemUiBlackDate = true
                BB10SystemUiBridge.updatePeekStatusBar(
                    showBatteryPercent = true,
                    showBlackDateHeader = true,
                )
            } else if (!hasShownSystemUiBlackDate && !peekDwellScheduled) {
                peekDwellScheduled = true
                mainHandler.postDelayed(peekDwellRunnable, PEEK_DATE_DWELL_MS - elapsed)
            }
        } else {
            peekZoneEnteredMs = 0L
            cancelPeekDwellTimer()
        }
    }

    private fun recomputeBellAndDateAlpha() {
        bellAlpha = if (verticalProgress > 0.005f || curtainX > 0.5f) 1f else 0f
        val hubLaterallyRevealed = isHubHeaderRevealed()
        val nowMs = SystemClock.uptimeMillis()
        val dwellReady = !hubLaterallyRevealed &&
            peekZoneEnteredMs > 0L &&
            (nowMs - peekZoneEnteredMs) >= PEEK_DATE_DWELL_MS
        dateAlpha = if (dwellReady || hasShownSystemUiBlackDate) {
            if (hubLaterallyRevealed) 0f else ((verticalProgress - 0.55f) / 0.35f).coerceIn(0f, 1f)
        } else {
            0f
        }
    }

    private fun computePeekAppLeft(vp: Float, cx: Float): Float {
        val w = displayW.toFloat()
        val scale = lerp(1f, MIN_APP_SCALE, vp)
        val scaledW = w * scale
        val centeredLeft = (w - scaledW) * 0.5f
        if (cx <= 0.5f) {
            return centeredLeft
        }
        val revealFrac = (cx / w).coerceIn(0f, 1f)
        val insetBlend = (revealFrac / 0.50f).coerceIn(0f, 1f)
        val curtainInset = lerp(centeredLeft, w * CURTAIN_APP_INSET_FRACTION, insetBlend)
        return cx + curtainInset
    }

    private fun applyLiveDragVisuals() {
        applyPeekTransformAndHostStage(
            vp = verticalProgress,
            cx = curtainX,
            bell = bellAlpha,
            date = dateAlpha,
        )
    }

    private fun applyPeekTransformAndHostStage(
        vp: Float,
        cx: Float,
        bell: Float,
        date: Float,
    ) {
        val w = displayW.toFloat()
        val h = displayH.toFloat()
        val scale = lerp(1f, MIN_APP_SCALE, vp)
        val scaledW = w * scale
        val scaledH = h * scale
        val targetTop = lerp(0f, h * TARGET_APP_TOP_FRACTION, vp)
        val targetLeft = computePeekAppLeft(vp, cx)

        currentAppRect.set(targetLeft, targetTop, targetLeft + scaledW, targetTop + scaledH)

        if (closingAppTargets.isNotEmpty() ||
            closingDividerTargets.isNotEmpty() ||
            openingHomeTargets.isNotEmpty()
        ) {
            val shadowPx = if (vp > 0.02f) 14f * density else 0f
            try {
                val tx = SurfaceControl.Transaction()
                tx.setFrameTimelineVsync(Choreographer.getInstance().vsyncId)
                ensureUnderlaySurfacesVisible(tx, homeScale = 1f)
                if (isMultiSplitClosing) {
                    for (target in closingAppTargets) {
                        applyCompositeAppTarget(
                            tx = tx,
                            target = target,
                            dstCompositeRect = currentAppRect,
                            shadowRadiusPx = shadowPx,
                            alpha = 1f,
                        )
                    }
                    for (divider in closingDividerTargets) {
                        applyCompositeDividerTarget(
                            tx = tx,
                            target = divider,
                            dstCompositeRect = currentAppRect,
                            alpha = 1f,
                        )
                    }
                    for (dim in closingDimLayerTargets) {
                        applyDimLayerAlpha(
                            tx = tx,
                            target = dim,
                            alpha = SplitScreenConstants.DEFAULT_OFFSCREEN_DIM,
                        )
                    }
                } else {
                    for (target in closingAppTargets) {
                        applyClosingTargetRect(
                            tx = tx,
                            target = target,
                            dstRect = currentAppRect,
                            screenCornerRadiusPx = 0f,
                            shadowRadiusPx = shadowPx,
                            alpha = 1f,
                            fitCenter = false,
                        )
                    }
                }
                tx.apply()
            } catch (e: Exception) {
                Log.w(TAG, "Failed applying live drag SurfaceControl transaction", e)
            }
        }

        BB10QuickstepHostRegistry.activeHost?.onInAppPeekProgress(vp, cx, bell, date)
    }

    private fun ensureUnderlaySurfacesVisible(
        tx: SurfaceControl.Transaction,
        homeScale: Float,
    ) {
        for (wp in wallpaperTargets) {
            val leash = wp.leash
            if (leash != null && leash.isValid) {
                tx.show(leash)
                tx.setAlpha(leash, 1f)
            }
        }
        val clampedScale = homeScale.coerceIn(0.5f, 1.2f)
        val transX = (1f - clampedScale) * displayW * 0.5f
        val transY = (1f - clampedScale) * displayH * 0.5f
        homeMatrix.reset()
        homeMatrix.setScale(clampedScale, clampedScale)
        homeMatrix.postTranslate(transX, transY)

        for (home in openingHomeTargets) {
            val leash = home.leash
            if (leash != null && leash.isValid) {
                tx.show(leash)
                tx.setAlpha(leash, 1f)
                tx.setMatrix(leash, homeMatrix, tmpFloat9)
                tx.setWindowCrop(leash, null)
                tx.setCornerRadius(leash, 0f)
            }
        }
    }

    private fun applyClosingTargetRect(
        tx: SurfaceControl.Transaction,
        target: RemoteAnimationTarget,
        dstRect: RectF,
        screenCornerRadiusPx: Float,
        shadowRadiusPx: Float,
        alpha: Float,
        fitCenter: Boolean,
    ) {
        val leash = target.leash ?: return
        if (!leash.isValid) return

        val startBounds = target.startBounds?.takeIf { it.width() > 0 && it.height() > 0 }
        val localBounds = target.localBounds?.takeIf { it.width() > 0 && it.height() > 0 }
        val bufW = startBounds?.width() ?: localBounds?.width() ?: displayW
        val bufH = startBounds?.height() ?: localBounds?.height() ?: displayH

        val deltaRot = ((-target.rotationChange) % 4 + 4) % 4
        val rotW = if (deltaRot % 2 == 1) bufH else bufW
        val rotH = if (deltaRot % 2 == 1) bufW else bufH

        val sx: Float
        val sy: Float
        val dstL: Float
        val dstT: Float
        if (fitCenter) {
            val uniformScale = min(
                dstRect.width() / rotW.toFloat().coerceAtLeast(1f),
                dstRect.height() / rotH.toFloat().coerceAtLeast(1f),
            ).coerceAtLeast(0.01f)
            sx = uniformScale
            sy = uniformScale
            val fittedW = rotW * uniformScale
            val fittedH = rotH * uniformScale
            dstL = dstRect.left + (dstRect.width() - fittedW) * 0.5f
            dstT = dstRect.top + (dstRect.height() - fittedH) * 0.5f
        } else {
            sx = (dstRect.width() / rotW.toFloat().coerceAtLeast(1f)).coerceAtLeast(0.01f)
            sy = (dstRect.height() / rotH.toFloat().coerceAtLeast(1f)).coerceAtLeast(0.01f)
            dstL = dstRect.left
            dstT = dstRect.top
        }

        appCrop.set(0, 0, bufW, bufH)
        appMatrix.reset()
        when (deltaRot) {
            1 -> {
                appMatrix.postRotate(90f)
                appMatrix.postTranslate(bufH.toFloat(), 0f)
            }
            2 -> {
                appMatrix.postRotate(180f)
                appMatrix.postTranslate(bufW.toFloat(), bufH.toFloat())
            }
            3 -> {
                appMatrix.postRotate(270f)
                appMatrix.postTranslate(0f, bufW.toFloat())
            }
        }
        appMatrix.postScale(sx, sy)
        appMatrix.postTranslate(dstL, dstT)

        val avgScale = ((sx + sy) * 0.5f).coerceAtLeast(0.05f)
        val preMatrixCornerRadius = if (screenCornerRadiusPx > 0f) {
            screenCornerRadiusPx / avgScale
        } else {
            0f
        }

        tx.show(leash)
        tx.setMatrix(leash, appMatrix, tmpFloat9)
        tx.setWindowCrop(leash, appCrop)
        tx.setCornerRadius(leash, preMatrixCornerRadius)
        tx.setShadowRadius(leash, shadowRadiusPx)
        tx.setAlpha(leash, alpha.coerceIn(0f, 1f))
    }

    /**
     * Resolves a closing split task's true starting screen-space bounds (`startAbsBounds` /
     * `endAbsBounds`). Never prefers `localBounds` first because child tasks inside a secondary
     * split stage (`mSideStage`) carry stage-relative `(0, 0)` `endRelOffset` in `localBounds`.
     */
    private fun resolveTargetStartScreenBounds(
        target: RemoteAnimationTarget,
        outRect: Rect,
    ) {
        val startB = target.startBounds?.takeIf { it.width() > 0 && it.height() > 0 }
        if (startB != null) {
            outRect.set(startB)
            return
        }
        val screenB = target.screenSpaceBounds?.takeIf { it.width() > 0 && it.height() > 0 }
        if (screenB != null) {
            outRect.set(screenB)
            return
        }
        val sb = activeSplitBounds
        val tid = target.taskInfo?.taskId ?: target.taskId
        if (sb != null && tid >= 0) {
            if (sb.leftTopTaskIds.contains(tid) &&
                sb.leftTopBounds.width() > 0 &&
                sb.leftTopBounds.height() > 0
            ) {
                outRect.set(sb.leftTopBounds)
                return
            }
            if (sb.rightBottomTaskIds.contains(tid) &&
                sb.rightBottomBounds.width() > 0 &&
                sb.rightBottomBounds.height() > 0
            ) {
                outRect.set(sb.rightBottomBounds)
                return
            }
        }
        val wcB = target.windowConfiguration.bounds.takeIf { it.width() > 0 && it.height() > 0 }
        if (wcB != null) {
            outRect.set(wcB)
            return
        }
        val localB = target.localBounds?.takeIf { it.width() > 0 && it.height() > 0 }
        if (localB != null) {
            outRect.set(localB)
            return
        }
        outRect.set(0, 0, displayW, displayH)
    }

    /**
     * Maps a crop rectangle in rotated target space `[0, 0, rotW, rotH]` back into pre-matrix
     * unrotated buffer space `[0, 0, bufW, bufH]` for `SurfaceControl.Transaction.setWindowCrop`.
     */
    private fun mapRotatedCropToBufferCrop(
        rL: Float,
        rT: Float,
        rR: Float,
        rB: Float,
        bufW: Int,
        bufH: Int,
        deltaRot: Int,
        outCrop: Rect,
    ) {
        val l: Int
        val t: Int
        val r: Int
        val b: Int
        when (deltaRot) {
            1 -> {
                l = rT.roundToInt()
                t = (bufH - rR).roundToInt()
                r = rB.roundToInt()
                b = (bufH - rL).roundToInt()
            }
            2 -> {
                l = (bufW - rR).roundToInt()
                t = (bufH - rB).roundToInt()
                r = (bufW - rL).roundToInt()
                b = (bufH - rT).roundToInt()
            }
            3 -> {
                l = (bufW - rB).roundToInt()
                t = rL.roundToInt()
                r = (bufW - rT).roundToInt()
                b = rR.roundToInt()
            }
            else -> {
                l = rL.roundToInt()
                t = rT.roundToInt()
                r = rR.roundToInt()
                b = rB.roundToInt()
            }
        }
        val clampedL = l.coerceIn(0, bufW)
        val clampedT = t.coerceIn(0, bufH)
        val clampedR = r.coerceIn(clampedL, bufW)
        val clampedB = b.coerceIn(clampedT, bufH)
        outCrop.set(clampedL, clampedT, clampedR, clampedB)
    }

    /**
     * Maps a split-screen app target proportionally as part of the `[0, 0, displayW, displayH]`
     * composite display frame projected onto [dstCompositeRect], clipping offscreen `10:90` /
     * `90:10` portions cleanly to `[0, 0, displayW, displayH]` so offscreen split surfaces never
     * bleed outside [dstCompositeRect] when shrunk during Peek / Hub Drawer drag.
     */
    private fun applyCompositeAppTarget(
        tx: SurfaceControl.Transaction,
        target: RemoteAnimationTarget,
        dstCompositeRect: RectF,
        shadowRadiusPx: Float,
        alpha: Float,
    ) {
        val leash = target.leash ?: return
        if (!leash.isValid) return

        resolveTargetStartScreenBounds(target, tmpScreenRect)
        tmpDisplayRect.set(0, 0, displayW, displayH)
        tmpVisibleRect.set(tmpScreenRect)
        if (!tmpVisibleRect.intersect(tmpDisplayRect) || tmpVisibleRect.isEmpty) {
            tx.setAlpha(leash, 0f)
            tx.hide(leash)
            return
        }

        val rotW = tmpScreenRect.width().coerceAtLeast(1)
        val rotH = tmpScreenRect.height().coerceAtLeast(1)
        val deltaRot = ((-target.rotationChange) % 4 + 4) % 4
        val bufW = if (deltaRot % 2 == 1) rotH else rotW
        val bufH = if (deltaRot % 2 == 1) rotW else rotH

        val compScaleX =
            (dstCompositeRect.width() / displayW.toFloat().coerceAtLeast(1f)).coerceAtLeast(0.01f)
        val compScaleY =
            (dstCompositeRect.height() / displayH.toFloat().coerceAtLeast(1f)).coerceAtLeast(0.01f)
        val dstL = dstCompositeRect.left + tmpScreenRect.left * compScaleX
        val dstT = dstCompositeRect.top + tmpScreenRect.top * compScaleY

        mapRotatedCropToBufferCrop(
            rL = (tmpVisibleRect.left - tmpScreenRect.left).toFloat(),
            rT = (tmpVisibleRect.top - tmpScreenRect.top).toFloat(),
            rR = (tmpVisibleRect.right - tmpScreenRect.left).toFloat(),
            rB = (tmpVisibleRect.bottom - tmpScreenRect.top).toFloat(),
            bufW = bufW,
            bufH = bufH,
            deltaRot = deltaRot,
            outCrop = appCrop,
        )

        appMatrix.reset()
        when (deltaRot) {
            1 -> {
                appMatrix.postRotate(90f)
                appMatrix.postTranslate(bufH.toFloat(), 0f)
            }
            2 -> {
                appMatrix.postRotate(180f)
                appMatrix.postTranslate(bufW.toFloat(), bufH.toFloat())
            }
            3 -> {
                appMatrix.postRotate(270f)
                appMatrix.postTranslate(0f, bufW.toFloat())
            }
        }
        appMatrix.postScale(compScaleX, compScaleY)
        appMatrix.postTranslate(dstL, dstT)

        tx.show(leash)
        tx.setMatrix(leash, appMatrix, tmpFloat9)
        tx.setWindowCrop(leash, appCrop)
        tx.setCornerRadius(leash, 0f)
        tx.setShadowRadius(leash, shadowRadiusPx)
        tx.setAlpha(leash, alpha.coerceIn(0f, 1f))
    }

    /**
     * Maps a `TYPE_DOCK_DIVIDER` outer transition leash proportionally with [dstCompositeRect].
     *
     * Note on WM Shell `TransitionUtil.createLeash` divider coordinates:
     * Unlike task leashes (whose inner surface is reset to `(0, 0)` while the outer leash is placed
     * at `startAbsBounds`), `TransitionUtil` places the divider's outer transition leash at `(0, 0)`
     * and preserves the inner `SplitWindowManager` divider surface at `(dividerLeashBounds.left,
     * dividerLeashBounds.top)` in display space so `returnToApp` reparenting stays intact. Scaling
     * around `(0, 0)` and translating by `(dstCompositeRect.left, dstCompositeRect.top)` therefore
     * places the divider at `(dstCompositeRect.left + dividerLeft * sx, dstCompositeRect.top +
     * dividerTop * sy)` without double-offsetting!
     */
    private fun applyCompositeDividerTarget(
        tx: SurfaceControl.Transaction,
        target: RemoteAnimationTarget,
        dstCompositeRect: RectF,
        alpha: Float,
    ) {
        val leash = target.leash ?: return
        if (!leash.isValid) return
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        if (clampedAlpha <= 0.001f) {
            tx.setAlpha(leash, 0f)
            tx.hide(leash)
            return
        }
        val sx =
            (dstCompositeRect.width() / displayW.toFloat().coerceAtLeast(1f)).coerceAtLeast(0.01f)
        val sy =
            (dstCompositeRect.height() / displayH.toFloat().coerceAtLeast(1f)).coerceAtLeast(0.01f)
        dividerCrop.set(0, 0, displayW, displayH)
        dividerMatrix.reset()
        dividerMatrix.setScale(sx, sy)
        dividerMatrix.postTranslate(dstCompositeRect.left, dstCompositeRect.top)
        tx.show(leash)
        tx.setMatrix(leash, dividerMatrix, tmpFloat9)
        tx.setWindowCrop(leash, dividerCrop)
        tx.setAlpha(leash, clampedAlpha)
    }

    /**
     * Adjusts alpha on a `TYPE_SPLIT_SCREEN_DIM_LAYER` target (`10:90` / `90:10` offscreen dim
     * veil). Because `SplitTransitionModifier` parents `dimLayerCopy` directly under the associated
     * offscreen app surface at `(0, 0)`, it automatically inherits that app leash's matrix & crop.
     */
    private fun applyDimLayerAlpha(
        tx: SurfaceControl.Transaction,
        target: RemoteAnimationTarget,
        alpha: Float,
    ) {
        val leash = target.leash ?: return
        if (!leash.isValid) return
        val clamped = alpha.coerceIn(0f, 1f)
        if (clamped <= 0.001f) {
            tx.setAlpha(leash, 0f)
            tx.hide(leash)
        } else {
            tx.show(leash)
            tx.setAlpha(leash, clamped)
        }
    }

    private fun resolveReleaseBranch(release: PendingRelease): ReleaseBranch {
        if (release.cancelled) {
            return ReleaseBranch.RETURN_TO_APP
        }
        val w = displayW.toFloat()
        val revealFrac = (curtainX / w).coerceIn(0f, 1f)
        val upDist = max(0f, downY - lastY)
        val dxFromAnchorFrac = if (hubDrawerEngaged) {
            ((lastX - horizontalAnchorX) / w).coerceAtLeast(0f)
        } else {
            0f
        }

        // 1. Commit Hub: popped open without left-fling, revealed >= 45%, or right-flung
        val isRightFling = release.vxPxPerMs > flingThresholdPxPerMs
        val isLeftFling = release.vxPxPerMs < -flingThresholdPxPerMs
        if ((hubDrawerPopped && !isLeftFling) ||
            (hubDrawerEngaged && revealFrac >= 0.45f) ||
            (hubDrawerEngaged && dxFromAnchorFrac >= 0.12f && isRightFling)
        ) {
            return ReleaseBranch.COMMIT_HUB
        }

        // 2. Hub drawer pulled back left or light sticky peek released -> return to app
        if (everPoppedHub || hubDrawerEngaged) {
            return ReleaseBranch.RETURN_TO_APP
        }

        // 3. Vertical cancel (downward fling, pulled down significantly, or low release)
        val isDownFling = release.vyPxPerMs > flingThresholdPxPerMs * 0.5f
        val pulledDownSignificantly =
            (peakUpDist - upDist) > 36f * density && release.vyPxPerMs >= -0.05f
        val isUpFling = -release.vyPxPerMs > flingThresholdPxPerMs &&
            abs(release.vyPxPerMs) >= abs(release.vxPxPerMs) &&
            !pulledDownSignificantly
        if (isDownFling || pulledDownSignificantly || (verticalProgress < 0.35f && !isUpFling)) {
            return ReleaseBranch.RETURN_TO_APP
        }

        // 4. Straight upward swipe or high Peek release -> BB10 Active Frames (HOME)
        return ReleaseBranch.COMMIT_ACTIVE_FRAMES
    }

    private fun resolveAndSettle(release: PendingRelease) {
        pendingRelease = null
        cancelPeekDwellTimer()
        cancelPopAnimator()
        cancelSettleAnimator()

        when (resolveReleaseBranch(release)) {
            ReleaseBranch.COMMIT_HUB -> settleCommitHub()
            ReleaseBranch.RETURN_TO_APP -> settleReturnToApp(cancelled = release.cancelled)
            ReleaseBranch.COMMIT_ACTIVE_FRAMES -> settleCommitActiveFrames()
        }
    }

    private fun settleCommitHub() {
        state = State.SETTLING_HUB
        willFinishToHome = true
        scheduleFinishWatchdog(SETTLE_WATCHDOG_TIMEOUT_MS)

        hasShownSystemUiBlackDate = false
        BB10SystemUiBridge.updatePeekStatusBar(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            lingerOnCancel = false,
            immediateClear = true,
        )
        postSetWillFinishToHome(true)
        postDetachNavigationBar(moveHomeToTop = true)

        val sessionId = activeSessionId
        val startCx = curtainX
        val startVp = max(verticalProgress, 0.85f)
        val startBell = bellAlpha
        val targetCx = displayW.toFloat()

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = HUB_COMMIT_ANIM_MS
            interpolator = decelerate
            addUpdateListener { va ->
                if (activeSessionId != sessionId || state != State.SETTLING_HUB) return@addUpdateListener
                val t = va.animatedValue as Float
                val cx = lerp(startCx, targetCx, t)
                applyPeekTransformAndHostStage(
                    vp = startVp,
                    cx = cx,
                    bell = startBell,
                    date = 0f,
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) {
                        settleAnimator = null
                    }
                    if (cancelled || activeSessionId != sessionId || state != State.SETTLING_HUB) {
                        return
                    }
                    applyPeekTransformAndHostStage(
                        vp = startVp,
                        cx = targetCx,
                        bell = 0f,
                        date = 0f,
                    )
                    handoffToLiveHubAndFinish(sessionId)
                }
            })
        }
        settleAnimator = anim
        anim.start()
    }

    private fun handoffToLiveHubAndFinish(sessionId: Long) {
        var completed = false
        val completeOnce = {
            if (!completed && activeSessionId == sessionId && state == State.SETTLING_HUB) {
                completed = true
                pendingHubHandoffComplete = null
                finishController(
                    sessionId = sessionId,
                    toHome = true,
                    sendUserLeaveHint = true,
                    onFinishedMain = null,
                )
            }
        }
        pendingHubHandoffComplete = completeOnce

        val host = BB10QuickstepHostRegistry.activeHost
        if (host != null) {
            mainHandler.postDelayed({ completeOnce() }, HUB_HANDOFF_TIMEOUT_MS)
            host.onInAppCommitHub {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    completeOnce()
                } else {
                    mainHandler.post { completeOnce() }
                }
            }
        } else {
            launchHomeActivityExplicit(TARGET_PAGE_HUB)
            mainHandler.postDelayed({ completeOnce() }, 48L)
        }
    }

    private fun settleReturnToApp(cancelled: Boolean) {
        state = State.SETTLING_APP
        willFinishToHome = false
        scheduleFinishWatchdog(SETTLE_WATCHDOG_TIMEOUT_MS)

        val lingerDate = hasShownSystemUiBlackDate && !cancelled
        BB10SystemUiBridge.updatePeekStatusBar(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            lingerOnCancel = lingerDate,
            immediateClear = !lingerDate,
        )
        postSetWillFinishToHome(false)

        val sessionId = activeSessionId
        val startVp = verticalProgress
        val startCx = curtainX
        val startBell = bellAlpha
        val startDate = dateAlpha

        if (closingAppTargets.isEmpty() || (startVp < 0.008f && startCx < 1f)) {
            applyPeekTransformAndHostStage(0f, 0f, 0f, 0f)
            BB10QuickstepHostRegistry.activeHost?.onInAppPeekCancelled()
            postDetachNavigationBar(moveHomeToTop = false)
            finishController(
                sessionId = sessionId,
                toHome = false,
                sendUserLeaveHint = false,
                onFinishedMain = null,
            )
            return
        }

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = RETURN_APP_ANIM_MS
            interpolator = decelerate
            addUpdateListener { va ->
                if (activeSessionId != sessionId || state != State.SETTLING_APP) return@addUpdateListener
                val t = va.animatedValue as Float
                val curVp = lerp(startVp, 0f, t)
                val curCx = lerp(startCx, 0f, t)
                val curBell = if (curVp > 0.005f || curCx > 0.5f) startBell else 0f
                val curDate = lerp(startDate, 0f, t)
                applyPeekTransformAndHostStage(curVp, curCx, curBell, curDate)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var animCancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    animCancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) {
                        settleAnimator = null
                    }
                    if (animCancelled || activeSessionId != sessionId || state != State.SETTLING_APP) {
                        return
                    }
                    applyPeekTransformAndHostStage(0f, 0f, 0f, 0f)
                    BB10QuickstepHostRegistry.activeHost?.onInAppPeekCancelled()
                    postDetachNavigationBar(moveHomeToTop = false)
                    finishController(
                        sessionId = sessionId,
                        toHome = false,
                        sendUserLeaveHint = false,
                        onFinishedMain = null,
                    )
                }
            })
        }
        settleAnimator = anim
        anim.start()
    }

    private fun settleCommitActiveFrames() {
        val primaryTarget = closingAppTargets.firstOrNull()
        val taskInfo = primaryTarget?.taskInfo

        val lingerDate = hasShownSystemUiBlackDate
        hasShownSystemUiBlackDate = false
        BB10SystemUiBridge.updatePeekStatusBar(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            lingerOnCancel = lingerDate,
            immediateClear = false,
        )

        if (isMultiSplitClosing) {
            settleMultiSplitCommitActiveFrames()
            return
        }

        if (primaryTarget != null &&
            taskInfo != null &&
            primaryTarget.allowEnterPip &&
            taskInfo.pictureInPictureParams?.isAutoEnterEnabled == true &&
            taskInfo.configuration.windowConfiguration.windowingMode !=
                WindowConfiguration.WINDOWING_MODE_FREEFORM
        ) {
            if (trySettleAutoPip(primaryTarget, taskInfo)) {
                return
            }
        }

        state = State.SETTLING_HOME
        willFinishToHome = true
        minimizingToSlot0 = true
        slot0Revealed = false
        scheduleFinishWatchdog(SETTLE_WATCHDOG_TIMEOUT_MS)

        postSetWillFinishToHome(true)
        postDetachNavigationBar(moveHomeToTop = true)

        if (taskInfo != null && taskInfo.taskId >= 0) {
            captureTaskSnapshotAsync(taskInfo.taskId)
        }

        val closingTaskId = taskInfo?.taskId ?: -1
        val pkg = resolveTargetPackageName(taskInfo)
        val userId = taskInfo?.userId ?: 0
        val host = BB10QuickstepHostRegistry.activeHost
        val resolvedSlot0 = if (host != null && (closingTaskId >= 0 || pkg != null)) {
            host.prepareAndResolveMinimizeSlot0Rect(closingTaskId, pkg, userId)
        } else {
            host?.onInAppPeekCancelled()
            null
        }
        val targetSlot0Rect = resolvedSlot0?.takeIf { !it.isEmpty }
            ?: computeFallbackSlot0PreviewRect(displayW, displayH)

        val sessionId = activeSessionId
        val startRect = RectF(currentAppRect)
        val currentRect = RectF(startRect)
        val targetCornerRadiusScreenPx = SLOT0_CORNER_RADIUS_DP * density
        val startShadowPx = if (verticalProgress > 0.02f) 14f * density else 0f
        val endShadowPx = 3f * density

        if (closingAppTargets.isEmpty()) {
            host?.onInAppMinimizeRevealSlot0()
            finishController(
                sessionId = sessionId,
                toHome = true,
                sendUserLeaveHint = true,
                onFinishedMain = {
                    BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeFinished()
                },
            )
            return
        }

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SLOT0_MINIMIZE_ANIM_MS
            interpolator = minimizeInterpolator
            addUpdateListener { va ->
                if (activeSessionId != sessionId || state != State.SETTLING_HOME) {
                    return@addUpdateListener
                }
                val rawT = va.animatedFraction.coerceIn(0f, 1f)
                val easedT = (va.animatedValue as Float).coerceIn(0f, 1f)

                lerpRectF(startRect, targetSlot0Rect, easedT, currentRect)
                val homeScale = lerp(HOME_MINIMIZE_START_SCALE, 1f, easedT)
                val radiusPx = lerp(0f, targetCornerRadiusScreenPx, easedT)
                val shadowPx = lerp(startShadowPx, endShadowPx, easedT)

                try {
                    val tx = SurfaceControl.Transaction()
                    tx.setFrameTimelineVsync(Choreographer.getInstance().vsyncId)
                    ensureUnderlaySurfacesVisible(tx, homeScale = homeScale)
                    for (target in closingAppTargets) {
                        applyClosingTargetRect(
                            tx = tx,
                            target = target,
                            dstRect = currentRect,
                            screenCornerRadiusPx = radiusPx,
                            shadowRadiusPx = shadowPx,
                            alpha = 1f,
                            fitCenter = true,
                        )
                    }
                    tx.apply()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed applying Slot-0 minimize frame", e)
                }

                if (!slot0Revealed && rawT >= SLOT0_REVEAL_RAW_FRACTION) {
                    slot0Revealed = true
                    BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeRevealSlot0()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var animCancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    animCancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) {
                        settleAnimator = null
                    }
                    if (animCancelled || activeSessionId != sessionId || state != State.SETTLING_HOME) {
                        return
                    }
                    if (!slot0Revealed) {
                        slot0Revealed = true
                        BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeRevealSlot0()
                    }
                    try {
                        val tx = SurfaceControl.Transaction()
                        ensureUnderlaySurfacesVisible(tx, homeScale = 1f)
                        for (target in closingAppTargets) {
                            applyClosingTargetRect(
                                tx = tx,
                                target = target,
                                dstRect = targetSlot0Rect,
                                screenCornerRadiusPx = targetCornerRadiusScreenPx,
                                shadowRadiusPx = endShadowPx,
                                alpha = 1f,
                                fitCenter = true,
                            )
                        }
                        tx.apply()
                    } catch (_: Exception) {
                    }

                    finishController(
                        sessionId = sessionId,
                        toHome = true,
                        sendUserLeaveHint = true,
                        onFinishedMain = {
                            BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeFinished()
                        },
                    )
                }
            })
        }
        settleAnimator = anim
        anim.start()
    }

    /**
     * Settles a multi-target split-screen session cleanly into BB10 Active Frames:
     * - Skips single-app `trySettleAutoPip` so a split video player never leaves its partner app
     *   and divider bar stranded on screen;
     * - Captures fresh `TaskSnapshot`s for ALL closing `taskInfo.taskId`s;
     * - Fades out `closingDividerTargets` and `closingDimLayerTargets` cleanly while shrinking each
     *   visible split app pane smoothly from its live composite position into its exact
     *   `PassportFramesLayout` Active Frame card preview rect (`FIT_CENTER`-aligned).
     */
    private fun settleMultiSplitCommitActiveFrames() {
        state = State.SETTLING_HOME
        willFinishToHome = true
        minimizingToSlot0 = true
        slot0Revealed = false
        scheduleFinishWatchdog(SETTLE_WATCHDOG_TIMEOUT_MS)

        postSetWillFinishToHome(true)
        postDetachNavigationBar(moveHomeToTop = true)

        for (target in closingAppTargets) {
            val tid = target.taskInfo?.taskId ?: -1
            if (tid >= 0) {
                captureTaskSnapshotAsync(tid)
            }
        }

        val sessionId = activeSessionId
        val host = BB10QuickstepHostRegistry.activeHost
        if (closingAppTargets.isEmpty()) {
            try {
                val tx = SurfaceControl.Transaction()
                ensureUnderlaySurfacesVisible(tx, homeScale = 1f)
                for (divider in closingDividerTargets) {
                    applyCompositeDividerTarget(tx, divider, currentAppRect, alpha = 0f)
                }
                for (dim in closingDimLayerTargets) {
                    applyDimLayerAlpha(tx, dim, alpha = 0f)
                }
                tx.apply()
            } catch (_: Exception) {
            }
            host?.onInAppMinimizeRevealSlot0()
            finishController(
                sessionId = sessionId,
                toHome = true,
                sendUserLeaveHint = true,
                onFinishedMain = {
                    BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeFinished()
                },
            )
            return
        }

        val repoTasks = getRecentTasksRepositorySafe()?.tasks?.value.orEmpty()
        val sb = activeSplitBounds
        val existingIndices = IntArray(closingAppTargets.size) { i ->
            val tid = closingAppTargets[i].taskInfo?.taskId ?: -1
            if (tid >= 0) repoTasks.indexOfFirst { it.taskId == tid } else -1
        }
        val isPrimarySplitParticipant = BooleanArray(closingAppTargets.size) { i ->
            val t = closingAppTargets[i]
            val tid = t.taskInfo?.taskId ?: -1
            val inSb = sb != null && tid >= 0 &&
                (sb.leftTopTaskIds.contains(tid) || sb.rightBottomTaskIds.contains(tid))
            existingIndices[i] >= 0 ||
                inSb ||
                t.windowConfiguration.windowingMode == WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW ||
                !t.isNotInRecents ||
                closingAppTargets.size <= 2
        }

        val participantIndices = ArrayList<Int>(closingAppTargets.size)
        var missingParticipantCount = 0
        for (i in closingAppTargets.indices) {
            if (isPrimarySplitParticipant[i]) {
                participantIndices.add(i)
                if (existingIndices[i] < 0) {
                    missingParticipantCount++
                }
            }
        }
        val pCount = participantIndices.size
        val alreadyAtFrontSlots = pCount > 0 && run {
            val seen = HashSet<Int>(pCount)
            participantIndices.all { idx ->
                val existing = existingIndices[idx]
                existing in 0 until pCount && seen.add(existing)
            }
        }

        val assignedSlots = IntArray(closingAppTargets.size) { -1 }
        if (alreadyAtFrontSlots) {
            for (idx in participantIndices) {
                assignedSlots[idx] = existingIndices[idx]
            }
        } else {
            for (rank in participantIndices.indices) {
                assignedSlots[participantIndices[rank]] = rank
            }
        }
        val predictedTotalCards = (repoTasks.size + missingParticipantCount)
            .coerceAtLeast(pCount.coerceAtLeast(1))

        var stageTargetIdx = 0
        var bestSlot = Int.MAX_VALUE
        for (i in closingAppTargets.indices) {
            val s = assignedSlots[i]
            if (s in 0 until bestSlot) {
                bestSlot = s
                stageTargetIdx = i
            }
        }
        val stageTaskInfo = closingAppTargets[stageTargetIdx].taskInfo
        val stageTaskId = stageTaskInfo?.taskId ?: -1
        val stagePkg = resolveTargetPackageName(stageTaskInfo)
        val stageUserId = stageTaskInfo?.userId ?: 0

        val resolvedSlot0 = if (host != null && (stageTaskId >= 0 || stagePkg != null)) {
            host.prepareAndResolveMinimizeSlot0Rect(stageTaskId, stagePkg, stageUserId)
        } else {
            host?.onInAppPeekCancelled()
            null
        }
        val targetSlot0Rect = resolvedSlot0?.takeIf { !it.isEmpty }
            ?: computeFallbackSlot0PreviewRect(displayW, displayH)

        val startCompositeRect = RectF(currentAppRect)
        val compScaleX0 =
            (startCompositeRect.width() / displayW.toFloat().coerceAtLeast(1f)).coerceAtLeast(0.01f)
        val compScaleY0 =
            (startCompositeRect.height() / displayH.toFloat().coerceAtLeast(1f)).coerceAtLeast(0.01f)
        val targetCornerRadiusScreenPx = SLOT0_CORNER_RADIUS_DP * density
        val startShadowPx = if (verticalProgress > 0.02f) 14f * density else 0f
        val endShadowPx = 3f * density

        val specs = ArrayList<SplitTargetSettleSpec>(closingAppTargets.size)
        val pairTargetEnvelope = RectF()
        val slotPreviewRect = RectF()
        tmpDisplayRect.set(0, 0, displayW, displayH)

        for (i in closingAppTargets.indices) {
            val target = closingAppTargets[i]
            val leash = target.leash
            if (leash == null || !leash.isValid) continue

            resolveTargetStartScreenBounds(target, tmpScreenRect)
            tmpVisibleRect.set(tmpScreenRect)
            if (!tmpVisibleRect.intersect(tmpDisplayRect) || tmpVisibleRect.isEmpty) {
                try {
                    SurfaceControl.Transaction().apply {
                        setAlpha(leash, 0f)
                        hide(leash)
                        apply()
                    }
                } catch (_: Exception) {
                }
                continue
            }

            val rotW = tmpScreenRect.width().coerceAtLeast(1)
            val rotH = tmpScreenRect.height().coerceAtLeast(1)
            val deltaRot = ((-target.rotationChange) % 4 + 4) % 4
            val bufW = if (deltaRot % 2 == 1) rotH else rotW
            val bufH = if (deltaRot % 2 == 1) rotW else rotH

            val startDst = RectF(
                startCompositeRect.left + tmpVisibleRect.left * compScaleX0,
                startCompositeRect.top + tmpVisibleRect.top * compScaleY0,
                startCompositeRect.left + tmpVisibleRect.right * compScaleX0,
                startCompositeRect.top + tmpVisibleRect.bottom * compScaleY0,
            )
            val startRotCrop = RectF(
                (tmpVisibleRect.left - tmpScreenRect.left).toFloat(),
                (tmpVisibleRect.top - tmpScreenRect.top).toFloat(),
                (tmpVisibleRect.right - tmpScreenRect.left).toFloat(),
                (tmpVisibleRect.bottom - tmpScreenRect.top).toFloat(),
            )
            val endRotCrop = RectF(0f, 0f, rotW.toFloat(), rotH.toFloat())

            val slotIdx = assignedSlots[i]
            val fadeOut = slotIdx !in 0..7
            computeActiveFrameSlotPreviewRect(
                slotIndex = if (slotIdx in 0..7) slotIdx else 0,
                totalCount = predictedTotalCards,
                slot0PreviewRect = targetSlot0Rect,
                outRect = slotPreviewRect,
            )
            pairTargetEnvelope.union(slotPreviewRect)

            val fitScale = min(
                slotPreviewRect.width() / rotW.toFloat().coerceAtLeast(1f),
                slotPreviewRect.height() / rotH.toFloat().coerceAtLeast(1f),
            ).coerceAtLeast(0.01f)
            val fittedW = rotW * fitScale
            val fittedH = rotH * fitScale
            val endDst = RectF(
                slotPreviewRect.left + (slotPreviewRect.width() - fittedW) * 0.5f,
                slotPreviewRect.top + (slotPreviewRect.height() - fittedH) * 0.5f,
                slotPreviewRect.left + (slotPreviewRect.width() + fittedW) * 0.5f,
                slotPreviewRect.top + (slotPreviewRect.height() + fittedH) * 0.5f,
            )
            val hasMatteBars =
                (slotPreviewRect.width() - fittedW) > 2f || (slotPreviewRect.height() - fittedH) > 2f

            specs.add(
                SplitTargetSettleSpec(
                    target = target,
                    bufW = bufW,
                    bufH = bufH,
                    deltaRot = deltaRot,
                    startDstRect = startDst,
                    endDstRect = endDst,
                    startRotCrop = startRotCrop,
                    endRotCrop = endRotCrop,
                    endRadiusPx = if (hasMatteBars) 0f else targetCornerRadiusScreenPx,
                    endShadowPx = if (hasMatteBars) 0f else endShadowPx,
                    fadeOut = fadeOut,
                ),
            )
        }

        if (pairTargetEnvelope.isEmpty) {
            pairTargetEnvelope.set(targetSlot0Rect)
        }

        val curTargetDst = RectF()
        val curRotCrop = RectF()
        val curDividerEnvelope = RectF()

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SLOT0_MINIMIZE_ANIM_MS
            interpolator = minimizeInterpolator
            addUpdateListener { va ->
                if (activeSessionId != sessionId || state != State.SETTLING_HOME) {
                    return@addUpdateListener
                }
                val rawT = va.animatedFraction.coerceIn(0f, 1f)
                val easedT = (va.animatedValue as Float).coerceIn(0f, 1f)
                val homeScale = lerp(HOME_MINIMIZE_START_SCALE, 1f, easedT)
                val dividerAlpha = (1f - (rawT / DIVIDER_SETTLE_FADE_FRACTION)).coerceIn(0f, 1f)
                val dimAlpha = SplitScreenConstants.DEFAULT_OFFSCREEN_DIM * (1f - easedT)
                lerpRectF(startCompositeRect, pairTargetEnvelope, easedT, curDividerEnvelope)

                try {
                    val tx = SurfaceControl.Transaction()
                    tx.setFrameTimelineVsync(Choreographer.getInstance().vsyncId)
                    ensureUnderlaySurfacesVisible(tx, homeScale = homeScale)
                    for (spec in specs) {
                        lerpRectF(spec.startDstRect, spec.endDstRect, easedT, curTargetDst)
                        lerpRectF(spec.startRotCrop, spec.endRotCrop, easedT, curRotCrop)
                        applySplitSettleSpecFrame(
                            tx = tx,
                            spec = spec,
                            dstRect = curTargetDst,
                            rotCrop = curRotCrop,
                            screenCornerRadiusPx = lerp(0f, spec.endRadiusPx, easedT),
                            shadowRadiusPx = lerp(startShadowPx, spec.endShadowPx, easedT),
                            alpha = if (spec.fadeOut) (1f - easedT).coerceIn(0f, 1f) else 1f,
                        )
                    }
                    for (divider in closingDividerTargets) {
                        applyCompositeDividerTarget(
                            tx = tx,
                            target = divider,
                            dstCompositeRect = curDividerEnvelope,
                            alpha = dividerAlpha,
                        )
                    }
                    for (dim in closingDimLayerTargets) {
                        applyDimLayerAlpha(tx = tx, target = dim, alpha = dimAlpha)
                    }
                    tx.apply()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed applying multi-split minimize frame", e)
                }

                if (!slot0Revealed && rawT >= SLOT0_REVEAL_RAW_FRACTION) {
                    slot0Revealed = true
                    BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeRevealSlot0()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var animCancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    animCancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) {
                        settleAnimator = null
                    }
                    if (animCancelled || activeSessionId != sessionId || state != State.SETTLING_HOME) {
                        return
                    }
                    if (!slot0Revealed) {
                        slot0Revealed = true
                        BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeRevealSlot0()
                    }
                    try {
                        val tx = SurfaceControl.Transaction()
                        ensureUnderlaySurfacesVisible(tx, homeScale = 1f)
                        for (spec in specs) {
                            applySplitSettleSpecFrame(
                                tx = tx,
                                spec = spec,
                                dstRect = spec.endDstRect,
                                rotCrop = spec.endRotCrop,
                                screenCornerRadiusPx = spec.endRadiusPx,
                                shadowRadiusPx = spec.endShadowPx,
                                alpha = if (spec.fadeOut) 0f else 1f,
                            )
                        }
                        for (divider in closingDividerTargets) {
                            applyCompositeDividerTarget(
                                tx = tx,
                                target = divider,
                                dstCompositeRect = pairTargetEnvelope,
                                alpha = 0f,
                            )
                        }
                        for (dim in closingDimLayerTargets) {
                            applyDimLayerAlpha(tx = tx, target = dim, alpha = 0f)
                        }
                        tx.apply()
                    } catch (_: Exception) {
                    }

                    finishController(
                        sessionId = sessionId,
                        toHome = true,
                        sendUserLeaveHint = true,
                        onFinishedMain = {
                            BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeFinished()
                        },
                    )
                }
            })
        }
        settleAnimator = anim
        anim.start()
    }

    private fun applySplitSettleSpecFrame(
        tx: SurfaceControl.Transaction,
        spec: SplitTargetSettleSpec,
        dstRect: RectF,
        rotCrop: RectF,
        screenCornerRadiusPx: Float,
        shadowRadiusPx: Float,
        alpha: Float,
    ) {
        val leash = spec.target.leash ?: return
        if (!leash.isValid) return
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        if (clampedAlpha <= 0.001f) {
            tx.setAlpha(leash, 0f)
            tx.hide(leash)
            return
        }

        val cropW = rotCrop.width().coerceAtLeast(1f)
        val cropH = rotCrop.height().coerceAtLeast(1f)
        val sx = (dstRect.width() / cropW).coerceAtLeast(0.01f)
        val sy = (dstRect.height() / cropH).coerceAtLeast(0.01f)
        val dstL = dstRect.left - rotCrop.left * sx
        val dstT = dstRect.top - rotCrop.top * sy

        mapRotatedCropToBufferCrop(
            rL = rotCrop.left,
            rT = rotCrop.top,
            rR = rotCrop.right,
            rB = rotCrop.bottom,
            bufW = spec.bufW,
            bufH = spec.bufH,
            deltaRot = spec.deltaRot,
            outCrop = appCrop,
        )

        appMatrix.reset()
        when (spec.deltaRot) {
            1 -> {
                appMatrix.postRotate(90f)
                appMatrix.postTranslate(spec.bufH.toFloat(), 0f)
            }
            2 -> {
                appMatrix.postRotate(180f)
                appMatrix.postTranslate(spec.bufW.toFloat(), spec.bufH.toFloat())
            }
            3 -> {
                appMatrix.postRotate(270f)
                appMatrix.postTranslate(0f, spec.bufW.toFloat())
            }
        }
        appMatrix.postScale(sx, sy)
        appMatrix.postTranslate(dstL, dstT)

        val avgScale = ((sx + sy) * 0.5f).coerceAtLeast(0.05f)
        val preMatrixCornerRadius = if (screenCornerRadiusPx > 0f) {
            screenCornerRadiusPx / avgScale
        } else {
            0f
        }

        tx.show(leash)
        tx.setMatrix(leash, appMatrix, tmpFloat9)
        tx.setWindowCrop(leash, appCrop)
        tx.setCornerRadius(leash, preMatrixCornerRadius)
        tx.setShadowRadius(leash, shadowRadiusPx)
        tx.setAlpha(leash, clampedAlpha)
    }

    /**
     * Derives the exact settled screen-space preview [RectF] of Active Frame [slotIndex] (`0..7`)
     * directly from [slot0PreviewRect], matching `PassportFramesLayout.computeSlots` and
     * `ActiveFramesPageView.resolveGestureTargetScreenRect` to the pixel.
     */
    private fun computeActiveFrameSlotPreviewRect(
        slotIndex: Int,
        totalCount: Int,
        slot0PreviewRect: RectF,
        outRect: RectF,
    ) {
        if (slotIndex <= 0) {
            outRect.set(slot0PreviewRect)
            return
        }
        val res = appContext.resources
        val x0 = slot0PreviewRect.left
        val y0 = slot0PreviewRect.top
        val cw = slot0PreviewRect.width()
        val stdPreviewH = slot0PreviewRect.height()
        val baseFooterH = ActiveFrameCardView.baseFooterHeightPx(res).toFloat()
        val rowHInt = (stdPreviewH + baseFooterH).roundToInt().coerceAtLeast(1)
        val rowH = rowHInt.toFloat()
        val gapInt = (6.5f * density).roundToInt()
        val gap = gapInt.toFloat()
        val x1 = x0 + cw + gap
        val x2 = x0 + 2f * (cw + gap)
        val y1 = y0 + rowH + gap

        when (slotIndex) {
            1 -> {
                outRect.set(x1, y0, x1 + cw, y0 + stdPreviewH)
                return
            }
            2 -> {
                outRect.set(x2, y0, x2 + cw, y0 + stdPreviewH)
                return
            }
            3 -> {
                outRect.set(x0, y1, x0 + cw, y1 + stdPreviewH)
                return
            }
        }

        if (totalCount <= 6 && slotIndex in 4..5) {
            val left = if (slotIndex == 4) x1 else x2
            outRect.set(left, y1, left + cw, y1 + stdPreviewH)
            return
        }

        val smallHInt = ((rowHInt - gapInt) / 2).coerceAtLeast(1)
        val smallH = smallHInt.toFloat()
        val y1Bottom = y1 + smallH + gap
        val row1BottomEdge = max(y1 + rowH, y1Bottom + 1f)

        if (totalCount == 7) {
            when (slotIndex) {
                4 -> {
                    outRect.set(x1, y1, x1 + cw, y1 + stdPreviewH)
                    return
                }
                5 -> {
                    val footerH = ActiveFrameCardView.computeFooterHeightPx(smallHInt, res).toFloat()
                    outRect.set(x2, y1, x2 + cw, (y1 + smallH - footerH).coerceAtLeast(y1 + 1f))
                    return
                }
                6 -> {
                    val cardH = (row1BottomEdge - y1Bottom).roundToInt().coerceAtLeast(1)
                    val footerH = ActiveFrameCardView.computeFooterHeightPx(cardH, res).toFloat()
                    outRect.set(
                        x2,
                        y1Bottom,
                        x2 + cw,
                        (row1BottomEdge - footerH).coerceAtLeast(y1Bottom + 1f),
                    )
                    return
                }
            }
        }

        if (slotIndex in 4..7) {
            val left = if (slotIndex == 4 || slotIndex == 6) x1 else x2
            val top = if (slotIndex <= 5) y1 else y1Bottom
            val bottom = if (slotIndex <= 5) (y1 + smallH) else row1BottomEdge
            val cardH = (bottom - top).roundToInt().coerceAtLeast(1)
            val footerH = ActiveFrameCardView.computeFooterHeightPx(cardH, res).toFloat()
            outRect.set(left, top, left + cw, (bottom - footerH).coerceAtLeast(top + 1f))
            return
        }

        outRect.set(slot0PreviewRect)
    }

    private fun getRecentTasksRepositorySafe(): RecentTasksRepository? =
        runCatching {
            (appContext as? BB10LauncherApplication)?.recentTasksRepository
        }.getOrNull()

    private fun trySettleAutoPip(
        primaryTarget: RemoteAnimationTarget,
        taskInfo: ActivityManager.RunningTaskInfo,
    ): Boolean {
        val pipProxy = BB10SystemUiBridge.getPipProxy() ?: return false
        val component = taskInfo.topActivity ?: taskInfo.realActivity ?: return false
        val dockKeepClear = Rect(
            0,
            (displayH - (52f * density).roundToInt()).coerceAtLeast(0),
            displayW,
            displayH,
        )
        val destBounds = try {
            pipProxy.startSwipePipToHome(taskInfo, displayRotation, dockKeepClear)
        } catch (e: Exception) {
            Log.w(TAG, "IPip.startSwipePipToHome failed; falling back to Slot-0 minimize", e)
            null
        } ?: return false

        if (destBounds.isEmpty) return false

        state = State.SETTLING_PIP
        willFinishToHome = true
        activePipTaskId = taskInfo.taskId
        activePipComponent = component
        scheduleFinishWatchdog(SETTLE_WATCHDOG_TIMEOUT_MS)

        postSetWillFinishToHome(true)
        postDetachNavigationBar(moveHomeToTop = true)
        captureTaskSnapshotAsync(taskInfo.taskId)

        // Restore clean Home stage underneath the shrinking PiP window
        BB10QuickstepHostRegistry.activeHost?.onInAppPeekCancelled()

        val appBounds = Rect(
            taskInfo.configuration.windowConfiguration.bounds.takeIf { !it.isEmpty }
                ?: Rect(0, 0, displayW, displayH),
        )
        val rawHint = taskInfo.pictureInPictureParams?.sourceRectHint
        val validHint = if (rawHint != null &&
            !rawHint.isEmpty &&
            appBounds.contains(rawHint) &&
            rawHint.width() >= destBounds.width() &&
            rawHint.height() >= destBounds.height()
        ) {
            Rect(rawHint)
        } else {
            Rect()
        }

        try {
            pipProxy.stopSwipePipToHome(
                taskInfo.taskId,
                component,
                destBounds,
                null,
                appBounds,
                validHint,
            )
        } catch (e: Exception) {
            Log.w(TAG, "IPip.stopSwipePipToHome failed", e)
        }

        val sessionId = activeSessionId
        val startRect = RectF(currentAppRect)
        val endRect = RectF(destBounds)
        val curRect = RectF(startRect)
        val pipCornerPx = 12f * density

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PIP_SETTLE_ANIM_MS
            interpolator = pipInterpolator
            addUpdateListener { va ->
                if (activeSessionId != sessionId || state != State.SETTLING_PIP) {
                    return@addUpdateListener
                }
                val t = (va.animatedValue as Float).coerceIn(0f, 1f)
                lerpRectF(startRect, endRect, t, curRect)
                try {
                    val tx = SurfaceControl.Transaction()
                    tx.setFrameTimelineVsync(Choreographer.getInstance().vsyncId)
                    ensureUnderlaySurfacesVisible(tx, homeScale = lerp(0.95f, 1f, t))
                    applyClosingTargetRect(
                        tx = tx,
                        target = primaryTarget,
                        dstRect = curRect,
                        screenCornerRadiusPx = lerp(0f, pipCornerPx, t),
                        shadowRadiusPx = 8f * density,
                        alpha = 1f,
                        fitCenter = false,
                    )
                    tx.apply()
                } catch (_: Exception) {
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var animCancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    animCancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) {
                        settleAnimator = null
                    }
                    if (animCancelled || activeSessionId != sessionId || state != State.SETTLING_PIP) {
                        return
                    }
                    val cropRect = if (!validHint.isEmpty) validHint else Rect(0, 0, appBounds.width(), appBounds.height())
                    val sx = destBounds.width().toFloat() / cropRect.width().coerceAtLeast(1).toFloat()
                    val sy = destBounds.height().toFloat() / cropRect.height().coerceAtLeast(1).toFloat()
                    val scaleOnlyMatrix = Matrix().apply { setScale(sx, sy) }
                    val float9 = FloatArray(9)
                    scaleOnlyMatrix.getValues(float9)
                    val posX = destBounds.left - cropRect.left * sx
                    val posY = destBounds.top - cropRect.top * sy
                    val preCorner = pipCornerPx / ((sx + sy) * 0.5f).coerceAtLeast(0.05f)

                    val pipTx = PictureInPictureSurfaceTransaction.Builder()
                        .setPosition(posX, posY)
                        .setTransform(float9, 0f)
                        .setWindowCrop(cropRect)
                        .setCornerRadius(preCorner)
                        .setAlpha(1f)
                        .build()

                    val controller = activeController
                    activePipTaskId = -1
                    activePipComponent = null
                    helperHandler.post {
                        try {
                            controller?.setFinishTaskTransaction(taskInfo.taskId, pipTx, null)
                        } catch (e: RemoteException) {
                            Log.w(TAG, "setFinishTaskTransaction failed for PiP", e)
                        }
                    }
                    finishController(
                        sessionId = sessionId,
                        toHome = true,
                        sendUserLeaveHint = true,
                        onFinishedMain = null,
                    )
                }
            })
        }
        settleAnimator = anim
        anim.start()
        return true
    }

    private fun finishController(
        sessionId: Long,
        toHome: Boolean,
        sendUserLeaveHint: Boolean,
        onFinishedMain: (() -> Unit)?,
    ) {
        if (activeSessionId != sessionId) return
        if (finishRequested) return
        finishRequested = true
        state = State.CLEANUP
        if (toHome) {
            lastFinishToHomeUptimeMs = SystemClock.uptimeMillis()
        }
        scheduleFinishWatchdog(FINISH_CALLBACK_WATCHDOG_MS)

        val controller = activeController
        if (controller == null) {
            onFinishedMain?.invoke()
            completeCleanupOnMain(sessionId)
            return
        }

        val receiver = object : IResultReceiver.Stub() {
            override fun send(resultCode: Int, resultData: Bundle?) {
                mainHandler.post {
                    if (activeSessionId == sessionId) {
                        onFinishedMain?.invoke()
                        completeCleanupOnMain(sessionId)
                    }
                }
            }
        }

        helperHandler.post {
            try {
                controller.finish(toHome, sendUserLeaveHint, receiver)
            } catch (e: RemoteException) {
                Log.w(TAG, "IRecentsAnimationController.finish failed", e)
                mainHandler.post {
                    if (activeSessionId == sessionId) {
                        onFinishedMain?.invoke()
                        completeCleanupOnMain(sessionId)
                    }
                }
            }
        }
    }

    private fun postSetWillFinishToHome(toHome: Boolean) {
        willFinishToHome = toHome
        val controller = activeController ?: return
        helperHandler.post {
            try {
                controller.setWillFinishToHome(toHome)
            } catch (_: RemoteException) {
            }
        }
    }

    private fun postDetachNavigationBar(moveHomeToTop: Boolean) {
        val controller = activeController ?: return
        helperHandler.post {
            try {
                controller.detachNavigationBarFromApp(moveHomeToTop)
            } catch (_: RemoteException) {
            }
        }
    }

    private fun captureTaskSnapshotAsync(taskId: Int) {
        if (taskId < 0) return
        helperHandler.post {
            var snap: TaskSnapshot? = null
            try {
                snap = TaskSnapshotManager.getInstance().takeTaskSnapshot(
                    taskId,
                    true, // updateCache -> triggers RecentTasksRepository.TaskSnapshotListener
                )
            } catch (e: Exception) {
                Log.w(TAG, "Async takeTaskSnapshot failed for taskId=$taskId", e)
            } finally {
                try {
                    snap?.closeBuffer()
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Exact Passport 3x2 Slot-0 preview geometry fallback matching `PassportFramesLayout` and
     * `ActiveFramesPageView.resolveGestureTargetScreenRect` on `1440x1440` (and arbitrary sizes).
     */
    private fun computeFallbackSlot0PreviewRect(totalW: Int, totalH: Int): RectF {
        val res = appContext.resources
        val statusBarResId = res.getIdentifier("status_bar_height", "dimen", "android")
        val topInsetPx = if (statusBarResId != 0) {
            res.getDimensionPixelSize(statusBarResId)
        } else {
            (26f * density).roundToInt()
        }
        val bottomDockPx = (52f * density).roundToInt()
        val viewportH = (totalH - topInsetPx - bottomDockPx).coerceAtLeast(16)

        val padH = (7f * density).roundToInt()
        val minPadTop = (6f * density).roundToInt()
        val minPadBottom = (10f * density).roundToInt()
        val gap = (6.5f * density).roundToInt()
        val baseFooterH = (30f * density).roundToInt()

        val w = (totalW - padH * 2).coerceAtLeast(16)
        val availGridH = (viewportH - minPadTop - minPadBottom).coerceAtLeast(16)
        val cw = ((w - gap * 2) / 3).coerceAtLeast(1)
        val maxRowH = ((availGridH - gap) / 2).coerceAtLeast(1)

        val aspect = (totalH.toFloat() / totalW.toFloat().coerceAtLeast(1f)).coerceIn(0.6f, 2.2f)
        val idealRowH = ((cw * aspect).roundToInt() + baseFooterH).coerceAtLeast(1)
        val rowH = min(maxRowH, idealRowH)

        val twoRowUsedH = rowH * 2 + gap
        val verticalSlack = (availGridH - twoRowUsedH).coerceAtLeast(0)
        val y0 = minPadTop + (verticalSlack * 0.44f).roundToInt()

        val top = topInsetPx + y0
        val previewBottom = (top + rowH - baseFooterH).coerceAtLeast(top + 1)
        return RectF(
            padH.toFloat(),
            top.toFloat(),
            (padH + cw).toFloat(),
            previewBottom.toFloat(),
        )
    }

    private fun resolveTargetPackageName(taskInfo: ActivityManager.RunningTaskInfo?): String? {
        if (taskInfo == null) return null
        val cn = taskInfo.realActivity
            ?: taskInfo.topActivity
            ?: taskInfo.baseActivity
            ?: taskInfo.baseIntent?.component
        return cn?.packageName
    }

    private fun launchHomeActivityExplicit(targetPage: String) {
        try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                setClassName(appContext.packageName, LAUNCHER_ACTIVITY_CLASS)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_BB10_TARGET_PAGE, targetPage)
                putExtra(LEGACY_EXTRA_TARGET_PAGE, targetPage)
            }
            val opts = ActivityOptions.makeCustomAnimation(appContext, 0, 0).apply {
                setLaunchDisplayId(Display.DEFAULT_DISPLAY)
            }
            appContext.startActivity(intent, opts.toBundle())
        } catch (e: Exception) {
            Log.w(TAG, "Failed launching LauncherActivity for targetPage=$targetPage", e)
        }
    }

    private fun maybeAbortActivePip() {
        val pipTaskId = activePipTaskId
        val pipComponent = activePipComponent
        activePipTaskId = -1
        activePipComponent = null
        if (pipTaskId >= 0 && pipComponent != null) {
            helperHandler.post {
                try {
                    BB10SystemUiBridge.getPipProxy()?.abortSwipePipToHome(pipTaskId, pipComponent)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun scheduleFinishWatchdog(timeoutMs: Long) {
        mainHandler.removeCallbacks(finishWatchdogRunnable)
        mainHandler.postDelayed(finishWatchdogRunnable, timeoutMs)
    }

    private fun completeCleanupOnMain(sessionId: Long) {
        if (activeSessionId != sessionId) return
        mainHandler.removeCallbacks(startWatchdogRunnable)
        mainHandler.removeCallbacks(finishWatchdogRunnable)
        pendingHubHandoffComplete = null
        cancelPeekDwellTimer()
        cancelPopAnimator()
        cancelSettleAnimator()
        releaseTargetLeashes(allReceivedTargets)
        allReceivedTargets = emptyArray()
        closingAppTargets = emptyList()
        closingDividerTargets = emptyList()
        closingDimLayerTargets = emptyList()
        activeSplitBounds = null
        openingHomeTargets = emptyList()
        wallpaperTargets = emptyList()
        activeController = null
        pendingRelease = null
        minimizingToSlot0 = false
        slot0Revealed = false
        activePipTaskId = -1
        activePipComponent = null
        state = State.IDLE
    }

    private fun abortLocalSession(
        reason: String,
        clearStatusBarImmediate: Boolean,
        notifyHostCancelled: Boolean,
        notifyMinimizeFinished: Boolean = false,
    ) {
        Log.d(TAG, "abortLocalSession($reason) session=$activeSessionId state=$state")
        val prevTargets = allReceivedTargets
        // Advance session id so any in-flight binder callbacks for the aborted session are ignored
        activeSessionId = sessionCounter.incrementAndGet()
        mainHandler.removeCallbacks(startWatchdogRunnable)
        mainHandler.removeCallbacks(finishWatchdogRunnable)
        pendingHubHandoffComplete = null
        cancelPeekDwellTimer()
        cancelPopAnimator()
        cancelSettleAnimator()

        if (clearStatusBarImmediate) {
            BB10SystemUiBridge.updatePeekStatusBar(
                showBatteryPercent = false,
                showBlackDateHeader = false,
                lingerOnCancel = false,
                immediateClear = true,
            )
        }
        if (notifyMinimizeFinished) {
            BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeFinished()
        } else if (notifyHostCancelled) {
            BB10QuickstepHostRegistry.activeHost?.onInAppPeekCancelled()
        }

        releaseTargetLeashes(prevTargets)
        allReceivedTargets = emptyArray()
        closingAppTargets = emptyList()
        closingDividerTargets = emptyList()
        closingDimLayerTargets = emptyList()
        activeSplitBounds = null
        openingHomeTargets = emptyList()
        wallpaperTargets = emptyList()
        activeController = null
        pendingRelease = null
        minimizingToSlot0 = false
        slot0Revealed = false
        activePipTaskId = -1
        activePipComponent = null
        state = State.IDLE
    }

    private fun releaseTargetLeashes(targets: Array<RemoteAnimationTarget>) {
        for (target in targets) {
            try {
                target.leash?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun cancelPeekDwellTimer() {
        if (peekDwellScheduled) {
            mainHandler.removeCallbacks(peekDwellRunnable)
            peekDwellScheduled = false
        }
    }

    private fun cancelPopAnimator() {
        popAnimator?.cancel()
        popAnimator = null
        popOffsetPx = 0f
    }

    private fun cancelSettleAnimator() {
        settleAnimator?.cancel()
        settleAnimator = null
    }

    private fun performTickHaptic() {
        val vib = vibrator ?: return
        try {
            if (tickEffect != null) {
                vib.vibrate(tickEffect)
            }
        } catch (_: Exception) {
        }
    }

    private inner class RunnerImpl(
        private val sessionId: Long,
    ) : IRecentsAnimationRunner.Stub() {

        override fun onAnimationStart(
            controller: IRecentsAnimationController?,
            apps: Array<RemoteAnimationTarget>?,
            wallpapers: Array<RemoteAnimationTarget>?,
            homeContentInsets: Rect?,
            extras: Bundle?,
            info: TransitionInfo?,
        ) {
            mainHandler.post {
                val appArray = apps ?: emptyArray()
                val wpArray = wallpapers ?: emptyArray()
                val combined = ArrayList<RemoteAnimationTarget>(appArray.size + wpArray.size).apply {
                    addAll(appArray)
                    addAll(wpArray)
                }.toTypedArray()

                if (sessionId != activeSessionId || state != State.STARTING || controller == null) {
                    Log.w(TAG, "Stale onAnimationStart (session=$sessionId active=$activeSessionId state=$state)")
                    if (controller != null) {
                        helperHandler.post {
                            try {
                                controller.finish(false, false, null)
                            } catch (_: RemoteException) {
                            }
                            mainHandler.post { releaseTargetLeashes(combined) }
                        }
                    } else {
                        releaseTargetLeashes(combined)
                    }
                    return@post
                }

                mainHandler.removeCallbacks(startWatchdogRunnable)
                activeController = controller
                allReceivedTargets = combined
                wallpaperTargets = wpArray.toList()

                activeSplitBounds = try {
                    extras?.classLoader = SplitBounds::class.java.classLoader
                    extras?.getParcelable(SplitBounds.KEY_EXTRA_SPLIT_BOUNDS, SplitBounds::class.java)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed reading KEY_EXTRA_SPLIT_BOUNDS from recents extras", e)
                    null
                }

                val homes = ArrayList<RemoteAnimationTarget>()
                val closings = ArrayList<RemoteAnimationTarget>()
                val dividers = ArrayList<RemoteAnimationTarget>()
                val dimLayers = ArrayList<RemoteAnimationTarget>()
                for (target in appArray) {
                    val leash = target.leash
                    val hasValidLeash = leash != null && leash.isValid
                    if (target.windowType == WindowManager.LayoutParams.TYPE_DOCK_DIVIDER) {
                        if (hasValidLeash && target.mode == RemoteAnimationTarget.MODE_CLOSING) {
                            dividers.add(target)
                        }
                        continue
                    }
                    if (target.windowType == TransitionUtil.TYPE_SPLIT_SCREEN_DIM_LAYER) {
                        if (hasValidLeash && target.mode == RemoteAnimationTarget.MODE_CLOSING) {
                            dimLayers.add(target)
                        }
                        continue
                    }
                    if (target.taskInfo == null) {
                        if (hasValidLeash && target.mode == RemoteAnimationTarget.MODE_CLOSING) {
                            dividers.add(target)
                        }
                        continue
                    }
                    val activityType = target.windowConfiguration.activityType
                    val topType = target.taskInfo?.topActivityType ?: WindowConfiguration.ACTIVITY_TYPE_UNDEFINED
                    val targetCn = target.taskInfo?.topActivity
                        ?: target.taskInfo?.realActivity
                        ?: target.taskInfo?.baseIntent?.component
                    val isLauncherHome = targetCn?.packageName == appContext.packageName &&
                        targetCn.className == LAUNCHER_ACTIVITY_CLASS
                    val isHome = activityType == WindowConfiguration.ACTIVITY_TYPE_HOME ||
                        topType == WindowConfiguration.ACTIVITY_TYPE_HOME ||
                        isLauncherHome
                    val isRecents = activityType == WindowConfiguration.ACTIVITY_TYPE_RECENTS ||
                        topType == WindowConfiguration.ACTIVITY_TYPE_RECENTS
                    if (isHome) {
                        homes.add(target)
                    } else if (!isRecents &&
                        target.mode == RemoteAnimationTarget.MODE_CLOSING &&
                        hasValidLeash
                    ) {
                        closings.add(target)
                    }
                }
                openingHomeTargets = homes
                closingAppTargets = closings
                closingDividerTargets = dividers
                closingDimLayerTargets = dimLayers

                if (closings.isEmpty()) {
                    Log.w(TAG, "onAnimationStart received 0 closing app targets; finishing cleanly")
                    try {
                        val tx = SurfaceControl.Transaction()
                        ensureUnderlaySurfacesVisible(tx, homeScale = 1f)
                        for (divider in dividers) {
                            applyCompositeDividerTarget(tx, divider, currentAppRect, alpha = 0f)
                        }
                        for (dim in dimLayers) {
                            applyDimLayerAlpha(tx, dim, alpha = 0f)
                        }
                        tx.apply()
                    } catch (_: Exception) {
                    }
                    BB10SystemUiBridge.updatePeekStatusBar(
                        showBatteryPercent = false,
                        showBlackDateHeader = false,
                        lingerOnCancel = false,
                        immediateClear = true,
                    )
                    BB10QuickstepHostRegistry.activeHost?.onInAppPeekCancelled()
                    postSetWillFinishToHome(true)
                    finishController(
                        sessionId = sessionId,
                        toHome = true,
                        sendUserLeaveHint = false,
                        onFinishedMain = null,
                    )
                    return@post
                }

                if (isMultiSplitClosing) {
                    getRecentTasksRepositorySafe()?.refreshNow()
                }

                helperHandler.post {
                    try {
                        controller.setInputConsumerEnabled(true)
                    } catch (_: RemoteException) {
                    }
                }

                state = if (hubDrawerEngaged) State.DRAGGING_HUB else State.DRAGGING_PEEK
                applyLiveDragVisuals()

                val queuedRelease = pendingRelease
                if (queuedRelease != null) {
                    resolveAndSettle(queuedRelease)
                }
            }
        }

        override fun onAnimationCanceled(
            taskIds: IntArray?,
            taskSnapshots: Array<TaskSnapshot?>?,
        ) {
            if (taskSnapshots != null) {
                for (snap in taskSnapshots) {
                    try {
                        snap?.closeBuffer()
                    } catch (_: Exception) {
                    }
                }
            }
            mainHandler.post {
                if (sessionId != activeSessionId || state == State.IDLE) {
                    return@post
                }
                Log.i(TAG, "onAnimationCanceled by WM Shell (session=$sessionId state=$state)")
                val controller = activeController
                val toHome = willFinishToHome
                val wasMinimize = minimizingToSlot0
                maybeAbortActivePip()
                abortLocalSession(
                    reason = "onAnimationCanceled",
                    clearStatusBarImmediate = true,
                    notifyHostCancelled = !wasMinimize,
                    notifyMinimizeFinished = wasMinimize,
                )
                if (controller != null && taskSnapshots != null) {
                    // WM Shell cancel(withScreenshots = true) waits for runner to call finish()
                    helperHandler.post {
                        try {
                            controller.finish(toHome, false, null)
                        } catch (_: RemoteException) {
                        }
                    }
                }
            }
        }

        override fun onTasksAppeared(
            apps: Array<RemoteAnimationTarget>?,
            transitionInfo: TransitionInfo?,
        ) {
            val appeared = apps ?: return
            mainHandler.post {
                if (sessionId != activeSessionId || state == State.IDLE) {
                    releaseTargetLeashes(appeared)
                    return@post
                }
                val newAll = ArrayList<RemoteAnimationTarget>(allReceivedTargets.size + appeared.size)
                newAll.addAll(allReceivedTargets)
                newAll.addAll(appeared)
                allReceivedTargets = newAll.toTypedArray()

                val newHomes = ArrayList<RemoteAnimationTarget>(openingHomeTargets)
                val nonHomeOpening = ArrayList<RemoteAnimationTarget>()
                var addedHome = false
                for (target in appeared) {
                    if (target.taskInfo == null ||
                        target.windowType == WindowManager.LayoutParams.TYPE_DOCK_DIVIDER ||
                        target.windowType == TransitionUtil.TYPE_SPLIT_SCREEN_DIM_LAYER
                    ) {
                        continue
                    }
                    val activityType = target.windowConfiguration.activityType
                    val topType = target.taskInfo?.topActivityType ?: WindowConfiguration.ACTIVITY_TYPE_UNDEFINED
                    val targetCn = target.taskInfo?.topActivity
                        ?: target.taskInfo?.realActivity
                        ?: target.taskInfo?.baseIntent?.component
                    val isHome = activityType == WindowConfiguration.ACTIVITY_TYPE_HOME ||
                        topType == WindowConfiguration.ACTIVITY_TYPE_HOME ||
                        (targetCn?.packageName == appContext.packageName &&
                            targetCn.className == LAUNCHER_ACTIVITY_CLASS)
                    val isRecents = activityType == WindowConfiguration.ACTIVITY_TYPE_RECENTS ||
                        topType == WindowConfiguration.ACTIVITY_TYPE_RECENTS
                    if (isHome && target.leash != null && target.leash.isValid) {
                        newHomes.add(target)
                        addedHome = true
                    } else if (!isHome && !isRecents && target.leash != null && target.leash.isValid) {
                        nonHomeOpening.add(target)
                    }
                }
                if (addedHome) {
                    openingHomeTargets = newHomes
                    try {
                        val tx = SurfaceControl.Transaction()
                        ensureUnderlaySurfacesVisible(tx, homeScale = 1f)
                        tx.apply()
                    } catch (_: Exception) {
                    }
                }
                // If WM Shell merged a newly opened non-Home activity/popup (which WM Shell hides
                // at startT.hide(target.leash) and sets mState = STATE_NEW_TASK), immediately
                // reveal its leash and finish the recents transition so it never freezes hidden.
                if (nonHomeOpening.isNotEmpty() && state != State.CLEANUP) {
                    Log.i(TAG, "onTasksAppeared received ${nonHomeOpening.size} non-Home opening task(s); finishing recents transition")
                    cancelPeekDwellTimer()
                    cancelPopAnimator()
                    cancelSettleAnimator()
                    maybeAbortActivePip()
                    try {
                        val tx = SurfaceControl.Transaction()
                        for (target in nonHomeOpening) {
                            val leash = target.leash
                            if (leash != null && leash.isValid) {
                                tx.show(leash)
                                tx.setAlpha(leash, 1f)
                                tx.setMatrix(leash, Matrix.IDENTITY_MATRIX, tmpFloat9)
                                tx.setWindowCrop(leash, null)
                                tx.setCornerRadius(leash, 0f)
                            }
                        }
                        tx.apply()
                    } catch (_: Exception) {
                    }
                    BB10SystemUiBridge.updatePeekStatusBar(
                        showBatteryPercent = false,
                        showBlackDateHeader = false,
                        lingerOnCancel = false,
                        immediateClear = true,
                    )
                    if (minimizingToSlot0) {
                        BB10QuickstepHostRegistry.activeHost?.onInAppMinimizeFinished()
                    } else {
                        BB10QuickstepHostRegistry.activeHost?.onInAppPeekCancelled()
                    }
                    finishController(
                        sessionId = sessionId,
                        toHome = false,
                        sendUserLeaveHint = false,
                        onFinishedMain = null,
                    )
                }
            }
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun lerpRectF(start: RectF, end: RectF, t: Float, out: RectF) {
        out.set(
            lerp(start.left, end.left, t),
            lerp(start.top, end.top, t),
            lerp(start.right, end.right, t),
            lerp(start.bottom, end.bottom, t),
        )
    }

    companion object {
        private const val TAG = "BB10RecentsTransition"

        const val EXTRA_TRANSIENT_IN_APP_PEEK = "bb10_transient_in_app_peek"
        const val EXTRA_BB10_TARGET_PAGE = "bb10_target_page"
        const val LEGACY_EXTRA_TARGET_PAGE = "org.p26.bb10launcher.extra.TARGET_PAGE"
        const val TARGET_PAGE_ACTIVE_FRAMES = "active_frames"
        const val TARGET_PAGE_HUB = "hub"

        private const val LAUNCHER_ACTIVITY_CLASS = "org.p26.bb10launcher.LauncherActivity"
        private const val REQUEST_CODE_RECENTS_TRANSITION = 2610

        // Stage 1 & Stage 2 BB10 Peek / Hub Drawer constants
        private const val VERTICAL_PLATEAU_FRACTION = 0.35f
        private const val MIN_APP_SCALE = 0.53f
        private const val TARGET_APP_TOP_FRACTION = 0.205f
        private const val CURTAIN_APP_INSET_FRACTION = 0.16f
        private const val POP_THRESHOLD_FRAC = 0.24f
        private const val STICKY_MAX_REVEAL_FRAC = 0.13f
        private const val POP_OPEN_BASE_FRAC = 0.68f
        private const val PULLBACK_CLOSE_FRAC = 0.16f

        // Dwell & timing constants
        private const val PEEK_DWELL_VP_THRESHOLD = 0.50f
        private const val PEEK_DATE_DWELL_MS = 220L
        private const val HUB_HEADER_REVEAL_FRAC = 0.08f
        private const val POP_OPEN_ANIM_MS = 180L
        private const val PULLBACK_CLOSE_ANIM_MS = 155L
        private const val HUB_COMMIT_ANIM_MS = 185L
        private const val HUB_HANDOFF_TIMEOUT_MS = 280L
        private const val RETURN_APP_ANIM_MS = 190L

        // Slot-0 Active Frames minimize & Auto-PiP constants
        private const val SLOT0_MINIMIZE_ANIM_MS = 215L
        private const val SLOT0_REVEAL_RAW_FRACTION = 0.92f
        private const val DIVIDER_SETTLE_FADE_FRACTION = 0.45f
        private const val SLOT0_CORNER_RADIUS_DP = 1.5f
        private const val HOME_MINIMIZE_START_SCALE = 0.925f
        private const val PIP_SETTLE_ANIM_MS = 210L

        // Safety watchdogs
        private const val START_WATCHDOG_TIMEOUT_MS = 550L
        private const val SETTLE_WATCHDOG_TIMEOUT_MS = 650L
        private const val FINISH_CALLBACK_WATCHDOG_MS = 400L
    }
}
