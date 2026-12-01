/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.flow

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import org.p26.bb10launcher.hub.HubPeekContentView
import org.p26.bb10launcher.quickstep.BB10SystemUiBridge
import org.p26.bb10launcher.ui.pager.BB10PageIndicatorView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Native in-launcher bottom-bezel BB10 Flow & Peek controller (Video 2: `20261122_112529.mp4`).
 *
 * Runs 100% in-process inside `BB10Launcher` (zero IPC, zero RecentsActivity flicker) when
 * QuickStep yields Home-over-Home touches to `BB10Launcher`:
 *
 * 1. **From BlackBerry Hub (Page 0)**: bottom-edge swipe up exits directly to Active Frames.
 * 2. **From App Grid Page 1..N (or Active Frames)**:
 *    - Continuous straight swipe up past ~44% height -> jumps directly to Active Frames (skipping
 *      intermediate App Grid pages).
 *    - Slow upward drag into Peek zone (~30-45%) -> scales ONLY the grid icons (~74%, translucent)
 *      over the full-height wallpaper, hides bottom dock, opens the ~17% dark left-edge unread
 *      notification column + top-left date line. Dragging back down cancels cleanly back to the
 *      originating App Grid page and retains the top-left date line for ~1.5s.
 *    - Curving/dragging right from Lift/Peek -> uncovers the stationary [HubPeekContentView]
 *      underlay from `[0 .. curtainX]` while sliding the dimmed Home sheet rightward; releasing past
 *      45% commits seamlessly onto real `HubPageView`, while pulling back left cancels to the
 *      originating page.
 */
class BB10HomeFlowController(
    context: Context,
    private val host: Host,
) {
    interface Host {
        fun isFlowGestureAllowed(): Boolean
        fun isIndicatorScrubbing(): Boolean
        fun isSystemUiHandlingPeekDate(): Boolean
        fun getCurrentPage(): Int
        fun getViewportWidth(): Int
        fun getViewportHeight(): Int
        fun getBottomEdgeZoneHeightPx(): Int
        fun getFlowPagerView(): View
        fun getCurrentContentPageView(): View?
        fun getTopScrimView(): View
        fun getBottomBarView(): View
        fun getBottomScrimView(): View
        fun getHubUnderlayView(): HubPeekContentView
        fun getPeekOverlayView(): BB10HomePeekOverlayView
        fun setPagerUserInputEnabled(enabled: Boolean)
        fun onFlowGestureStarted()
        fun onPrepareHubUnderlay()
        fun onCommitActiveFrames()
        fun onCommitHub()
        fun onSyncBottomChrome() {}
        fun ensureHomeInteractiveOnTouchDown() {}
    }

    private enum class Mode {
        IDLE,
        TRACKING_EDGE,
        HUB_EXIT_UP,
        HOME_PEEK_FLOW,
        SETTLING,
    }

    private val d = context.resources.displayMetrics.density
    private val vc = ViewConfiguration.get(context)
    private val touchSlop = vc.scaledTouchSlop.toFloat()
    private val minFlingVelocity = (vc.scaledMinimumFlingVelocity * 3.0f).coerceAtLeast(900f * d)
    private val upwardCommitFlingVelocity = (vc.scaledMinimumFlingVelocity * 1.6f).coerceAtLeast(260f * d)
    private val decelerate = DecelerateInterpolator()
    private val popOvershoot = OvershootInterpolator(0.35f)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mode: Mode = Mode.IDLE
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var startPage: Int = BB10PageIndicatorView.PAGE_ACTIVE_FRAMES
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var peakUpDist: Float = 0f

    // Live visual state
    private var verticalProgress: Float = 0f     // 0..1
    private var curtainX: Float = 0f             // 0..W
    private var maxCurtainFraction: Float = 0f
    private var hubDrawerEngaged: Boolean = false
    private var hubDrawerPopped: Boolean = false
    private var everPoppedHub: Boolean = false
    private var plateauAnchorSet: Boolean = false
    private var plateauAnchorX: Float = 0f
    private var horizontalAnchorX: Float = 0f
    private var popAnchorX: Float = 0f
    private var popPeakX: Float = 0f
    private var popOffsetPx: Float = 0f
    private var drawerEngageVp: Float = 0f
    private var hadReachedPeek: Boolean = false
    private var peekZoneEnteredMs: Long = 0L
    private var hasShownSystemUiBlackDate: Boolean = false
    private var peekDwellScheduled: Boolean = false
    private var lastAppliedBellAlpha: Float = 0f
    private var lastAppliedDateAlpha: Float = 0f
    private var hubExitProgress: Float = 0f      // 0..1 (when starting inside Hub)
    private var peekTargetPageView: View? = null

    // Triggered autonomous bottom dock hide/restore animation state (NOT scrubbed 1:1 with finger Y)
    private var dockHidden: Boolean = false
    private var dockAnimProgress: Float = 0f     // 0 = visible at rest, 1 = slid off bottom
    private var dockAnimator: ValueAnimator? = null

    private var velocityTracker: VelocityTracker? = null
    private var popAnimator: ValueAnimator? = null
    private var settleAnimator: ValueAnimator? = null
    private var postCancelDateAnimator: ValueAnimator? = null
    private var pendingHubCommitCleanup: Runnable? = null
    private val clipRect = Rect()
    private val pagerClipRect = Rect()

    private fun updatePeekStatusBar(
        showBatteryPercent: Boolean,
        showBlackDateHeader: Boolean,
        lingerOnCancel: Boolean = false,
        immediateClear: Boolean = false,
    ) {
        if (!immediateClear && !host.isSystemUiHandlingPeekDate()) {
            return
        }
        BB10SystemUiBridge.updatePeekStatusBar(
            showBatteryPercent = showBatteryPercent,
            showBlackDateHeader = showBlackDateHeader,
            lingerOnCancel = lingerOnCancel,
            immediateClear = immediateClear,
        )
    }

    private fun isHubHeaderRevealed(cX: Float): Boolean {
        val w = host.getViewportWidth().toFloat().coerceAtLeast(1f)
        return hubDrawerPopped || cX > w * HUB_HEADER_REVEAL_FRAC
    }

    private val peekDwellRunnable = Runnable {
        peekDwellScheduled = false
        if (mode == Mode.HOME_PEEK_FLOW &&
            !isHubHeaderRevealed(curtainX) &&
            verticalProgress >= PEEK_DWELL_VP_THRESHOLD
        ) {
            hasShownSystemUiBlackDate = true
            updatePeekStatusBar(
                showBatteryPercent = true,
                showBlackDateHeader = true,
            )
            if (!host.isSystemUiHandlingPeekDate()) {
                applyHomePeekVisuals(verticalProgress, curtainX)
            }
        } else if (mode == Mode.HUB_EXIT_UP && hubExitProgress >= PEEK_DWELL_VP_THRESHOLD) {
            hasShownSystemUiBlackDate = true
            updatePeekStatusBar(
                showBatteryPercent = true,
                showBlackDateHeader = true,
            )
        }
    }

    private val fadePostCancelDateRunnable = Runnable {
        postCancelDateAnimator?.cancel()
        val anim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 320L
            interpolator = decelerate
            addUpdateListener { va ->
                if (mode == Mode.IDLE) {
                    val a = va.animatedValue as Float
                    host.getPeekOverlayView().updateVisuals(1f, 0f, 0f, 0f, a, 0f)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (postCancelDateAnimator === animation) {
                        postCancelDateAnimator = null
                    }
                }
            })
        }
        postCancelDateAnimator = anim
        anim.start()
    }

    private val settleWatchdogRunnable = Runnable {
        if (mode == Mode.SETTLING) {
            fastFinishSettling()
        }
    }

    val isHandlingGesture: Boolean
        get() = mode == Mode.HUB_EXIT_UP || mode == Mode.HOME_PEEK_FLOW || mode == Mode.SETTLING

    val isSettling: Boolean
        get() = mode == Mode.SETTLING

    val isTrackingEdge: Boolean
        get() = mode == Mode.TRACKING_EDGE

    val isManagingDock: Boolean
        get() = ((mode == Mode.HOME_PEEK_FLOW || mode == Mode.SETTLING) && dockHidden) ||
            dockAnimator != null

    fun isIndicatorScrubbingNow(): Boolean = host.isIndicatorScrubbing()

    fun fastFinishSettling() {
        mainHandler.removeCallbacks(settleWatchdogRunnable)
        val anim = settleAnimator
        if (anim != null) {
            try {
                anim.end()
            } catch (_: Exception) {
            }
            if (settleAnimator === anim) {
                settleAnimator = null
            }
        }
        val hubCleanup = pendingHubCommitCleanup
        if (hubCleanup != null) {
            mainHandler.removeCallbacks(hubCleanup)
            pendingHubCommitCleanup = null
            hubCleanup.run()
        }
        if (mode == Mode.SETTLING) {
            mode = Mode.IDLE
            restoreVisualsImmediately(keepDate = false)
            host.setPagerUserInputEnabled(true)
        }
    }

    private fun scheduleSettleWatchdog() {
        mainHandler.removeCallbacks(settleWatchdogRunnable)
        mainHandler.postDelayed(settleWatchdogRunnable, SETTLE_WATCHDOG_MS)
    }

    fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (mode == Mode.SETTLING) {
            if (action == MotionEvent.ACTION_DOWN) {
                // Snap any in-flight 145-190ms settle animation cleanly to its end state on a
                // new touch-down so Home responds in 0ms instead of swallowing the user's tap/swipe.
                fastFinishSettling()
            } else if (settleAnimator == null && pendingHubCommitCleanup == null) {
                cancelImmediately()
            } else {
                return true
            }
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                if (mode == Mode.HOME_PEEK_FLOW || mode == Mode.HUB_EXIT_UP) {
                    cancelImmediately()
                } else {
                    resetTrackingOnly()
                }
                host.ensureHomeInteractiveOnTouchDown()
                if (!host.isFlowGestureAllowed()) return false
                val h = host.getViewportHeight()
                if (h <= 0) return false
                val edgeZone = host.getBottomEdgeZoneHeightPx().coerceAtLeast((52f * d).toInt())
                if (ev.y < h - edgeZone) {
                    return false
                }
                mode = Mode.TRACKING_EDGE
                activePointerId = ev.getPointerId(0)
                startPage = host.getCurrentPage()
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                peakUpDist = 0f
                obtainVelocityTracker(ev)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode != Mode.TRACKING_EDGE) return isHandlingGesture
                if (!host.isFlowGestureAllowed() || host.isIndicatorScrubbing()) {
                    resetTrackingOnly()
                    return false
                }
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) {
                    resetTrackingOnly()
                    return false
                }
                velocityTracker?.addMovement(ev)
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                val dx = x - downX
                val upDist = downY - y

                // Only hand off to horizontal indicator scrub when motion is deliberately horizontal
                if (abs(dx) > touchSlop * 1.25f && abs(dx) > abs(upDist) * 1.65f) {
                    resetTrackingOnly()
                    return false
                }

                // Natural upward drag (including gentle thumb diagonals from center indicator)
                // cleanly engages BB10 Flow
                if (upDist > touchSlop * 0.75f && upDist >= abs(dx) * 0.65f) {
                    beginActiveFlow(x, y)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mode == Mode.TRACKING_EDGE) {
                    resetTrackingOnly()
                }
                return false
            }
        }
        return false
    }

    fun onTouchEvent(ev: MotionEvent): Boolean {
        if (mode == Mode.SETTLING) return true
        if (mode != Mode.HUB_EXIT_UP && mode != Mode.HOME_PEEK_FLOW) return false

        velocityTracker?.addMovement(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) {
                    if (ev.pointerCount > 0) {
                        val fallbackX = ev.getX(0)
                        val fallbackY = ev.getY(0)
                        downX += (fallbackX - lastX)
                        downY += (fallbackY - lastY)
                        if (plateauAnchorSet) {
                            plateauAnchorX += (fallbackX - lastX)
                        }
                        if (hubDrawerEngaged) {
                            horizontalAnchorX += (fallbackX - lastX)
                            popAnchorX += (fallbackX - lastX)
                            popPeakX += (fallbackX - lastX)
                        }
                        lastX = fallbackX
                        lastY = fallbackY
                        activePointerId = ev.getPointerId(0)
                    } else {
                        finishGesture(cancelled = true, vx = 0f, vy = 0f)
                    }
                    return true
                }
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                val stepDx = x - lastX
                val stepDyUp = lastY - y
                lastX = x
                lastY = y
                if (mode == Mode.HUB_EXIT_UP) {
                    updateHubExitDrag(downY - y)
                } else {
                    updateHomePeekDrag(x, downY - y, stepDx, stepDyUp)
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = ev.actionIndex
                if (ev.getPointerId(upIndex) == activePointerId) {
                    val newIndex = if (upIndex == 0) 1 else 0
                    if (newIndex < ev.pointerCount) {
                        val newX = ev.getX(newIndex)
                        val newY = ev.getY(newIndex)
                        downX += (newX - lastX)
                        downY += (newY - lastY)
                        if (plateauAnchorSet) {
                            plateauAnchorX += (newX - lastX)
                        }
                        if (hubDrawerEngaged) {
                            horizontalAnchorX += (newX - lastX)
                            popAnchorX += (newX - lastX)
                            popPeakX += (newX - lastX)
                        }
                        lastX = newX
                        lastY = newY
                        activePointerId = ev.getPointerId(newIndex)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val idx = ev.findPointerIndex(activePointerId)
                if (idx >= 0) {
                    lastX = ev.getX(idx)
                    lastY = ev.getY(idx)
                    val upDist = (downY - lastY).coerceAtLeast(0f)
                    if (upDist > peakUpDist) {
                        peakUpDist = upDist
                    }
                }
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.getXVelocity(activePointerId) ?: 0f
                val vy = velocityTracker?.getYVelocity(activePointerId) ?: 0f
                finishGesture(cancelled = false, vx = vx, vy = vy)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                finishGesture(cancelled = true, vx = 0f, vy = 0f)
                return true
            }
        }
        return true
    }

    fun cancelImmediately() {
        val ownsPeekState =
            isHandlingGesture || hasShownSystemUiBlackDate || peekDwellScheduled
        mainHandler.removeCallbacks(fadePostCancelDateRunnable)
        mainHandler.removeCallbacks(settleWatchdogRunnable)
        cancelPeekDwellTimer()
        clearPendingHubCommitCleanup()
        popAnimator?.cancel()
        popAnimator = null
        dockAnimator?.cancel()
        dockAnimator = null
        settleAnimator?.cancel()
        settleAnimator = null
        postCancelDateAnimator?.cancel()
        postCancelDateAnimator = null
        hasShownSystemUiBlackDate = false
        if (ownsPeekState) {
            updatePeekStatusBar(
                showBatteryPercent = false,
                showBlackDateHeader = false,
                lingerOnCancel = false,
                immediateClear = true,
            )
        }
        mode = Mode.IDLE
        restoreVisualsImmediately(keepDate = false)
        host.setPagerUserInputEnabled(true)
        recycleVelocityTracker()
        activePointerId = MotionEvent.INVALID_POINTER_ID
    }

    private fun cancelPeekDwellTimer() {
        if (peekDwellScheduled) {
            mainHandler.removeCallbacks(peekDwellRunnable)
            peekDwellScheduled = false
        }
    }

    private fun clearPendingHubCommitCleanup() {
        pendingHubCommitCleanup?.let {
            mainHandler.removeCallbacks(it)
        }
        pendingHubCommitCleanup = null
    }

    private fun beginActiveFlow(x: Float, y: Float) {
        mainHandler.removeCallbacks(fadePostCancelDateRunnable)
        mainHandler.removeCallbacks(settleWatchdogRunnable)
        cancelPeekDwellTimer()
        clearPendingHubCommitCleanup()
        postCancelDateAnimator?.cancel()
        postCancelDateAnimator = null
        popAnimator?.cancel()
        popAnimator = null
        settleAnimator?.cancel()
        settleAnimator = null

        host.onFlowGestureStarted()
        // Re-read current page after onFlowGestureStarted() snaps any in-flight fake-drag scrub
        startPage = host.getCurrentPage()
        host.setPagerUserInputEnabled(false)
        lastX = x
        lastY = y
        verticalProgress = 0f
        curtainX = 0f
        maxCurtainFraction = 0f
        hubDrawerEngaged = false
        hubDrawerPopped = false
        everPoppedHub = false
        plateauAnchorSet = false
        plateauAnchorX = x
        popOffsetPx = 0f
        hadReachedPeek = false
        peekZoneEnteredMs = 0L
        hasShownSystemUiBlackDate = false
        lastAppliedBellAlpha = 0f
        lastAppliedDateAlpha = 0f
        hubExitProgress = 0f
        peakUpDist = max(0f, downY - y)

        // Stage 1: flip StatusBar battery icon to percentage on the first Home Peek frame
        updatePeekStatusBar(
            showBatteryPercent = true,
            showBlackDateHeader = false,
        )
        if (startPage == BB10PageIndicatorView.PAGE_HUB) {
            mode = Mode.HUB_EXIT_UP
            updateHubExitDrag(peakUpDist)
        } else {
            mode = Mode.HOME_PEEK_FLOW
            peekTargetPageView = host.getCurrentContentPageView()
            host.onPrepareHubUnderlay()
            // Autonomous triggered downward slide-out animation for bottom dock (NOT finger-Y scrubbed)
            setDockHidden(hidden = true, animate = true)
            updateHomePeekDrag(x, peakUpDist, 0f, peakUpDist)
        }
    }

    private fun setDockHidden(hidden: Boolean, animate: Boolean) {
        dockHidden = hidden
        val target = if (hidden) 1f else 0f
        dockAnimator?.cancel()
        dockAnimator = null

        if (!animate || abs(dockAnimProgress - target) < 0.01f) {
            applyDockAnimProgress(target)
            return
        }

        val start = dockAnimProgress
        // Sync current frame immediately so any prior visibility/alpha change (e.g. page switch)
        // never flashes 1 frame at alpha=1 before the first ValueAnimator tick.
        applyDockAnimProgress(start)
        val anim = ValueAnimator.ofFloat(start, target).apply {
            duration = if (hidden) DOCK_HIDE_ANIM_MS else DOCK_SHOW_ANIM_MS
            interpolator = decelerate
            addUpdateListener { va ->
                applyDockAnimProgress(va.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (dockAnimator === animation) {
                        dockAnimator = null
                    }
                    if (!cancelled) {
                        applyDockAnimProgress(target)
                        if (!dockHidden && mode == Mode.IDLE) {
                            host.onSyncBottomChrome()
                        }
                    }
                }
            })
        }
        dockAnimator = anim
        anim.start()
    }

    private fun applyDockAnimProgress(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        dockAnimProgress = p
        val bottomBar = host.getBottomBarView()
        val bottomScrim = host.getBottomScrimView()
        val slideDownDist = (bottomBar.height.takeIf { it > 0 }?.toFloat() ?: (52f * d)) + 12f * d
        val ty = p * slideDownDist
        val alpha = (1f - p).coerceIn(0f, 1f)

        bottomBar.translationY = ty
        bottomBar.alpha = alpha
        bottomBar.visibility = if (p >= 0.99f) View.INVISIBLE else View.VISIBLE

        bottomScrim.translationY = ty
        bottomScrim.alpha = alpha
        bottomScrim.visibility = if (p >= 0.99f) View.INVISIBLE else View.VISIBLE
    }

    private fun updateHubExitDrag(upDist: Float) {
        val h = host.getViewportHeight().toFloat().coerceAtLeast(1f)
        val clampedUp = upDist.coerceAtLeast(0f)
        if (clampedUp > peakUpDist) {
            peakUpDist = clampedUp
        }
        hubExitProgress = (clampedUp / (h * 0.34f)).coerceIn(0f, 1f)
        val nowMs = SystemClock.uptimeMillis()
        if (hubExitProgress >= PEEK_DWELL_VP_THRESHOLD) {
            if (peekZoneEnteredMs == 0L) {
                peekZoneEnteredMs = nowMs
            }
            val elapsedMs = nowMs - peekZoneEnteredMs
            if (elapsedMs >= PEEK_DATE_DWELL_MS) {
                cancelPeekDwellTimer()
                hasShownSystemUiBlackDate = true
                updatePeekStatusBar(
                    showBatteryPercent = true,
                    showBlackDateHeader = true,
                )
            } else if (!hasShownSystemUiBlackDate && !peekDwellScheduled) {
                peekDwellScheduled = true
                mainHandler.postDelayed(peekDwellRunnable, PEEK_DATE_DWELL_MS - elapsedMs)
            }
        } else {
            peekZoneEnteredMs = 0L
            cancelPeekDwellTimer()
        }
        // Native BB10 OS 10.3: BlackBerry Hub is the stationary base layer and has NO scale,
        // vertical lift, or alpha shrink effect on bottom-bezel swipe-up.
    }

    private fun computeStickyCurtainX(x: Float, w: Float): Float {
        val dxFrac = ((x - horizontalAnchorX) / w).coerceAtLeast(0f)
        val p = (dxFrac / POP_THRESHOLD_FRAC).coerceIn(0f, 1f)
        // Rubbery sticky resistance: 0% -> ~13% W over 0..24% W drag (~0.42–0.54x)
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
        popAnimator?.cancel()
        popOffsetPx = fromOffset
        val anim = ValueAnimator.ofFloat(fromOffset, 0f).apply {
            duration = durationMs
            interpolator = if (useOvershoot) popOvershoot else decelerate
            addUpdateListener { va ->
                if (mode != Mode.HOME_PEEK_FLOW) return@addUpdateListener
                val w = host.getViewportWidth().toFloat().coerceAtLeast(1f)
                popOffsetPx = va.animatedValue as Float
                val target = computeCurrentDrawerTargetX(lastX, w)
                curtainX = (target + popOffsetPx).coerceIn(0f, w * 0.94f)
                maxCurtainFraction = max(maxCurtainFraction, curtainX / w)
                applyHomePeekVisuals(verticalProgress, curtainX)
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

    private fun updateHomePeekDrag(
        x: Float,
        rawUpDist: Float,
        stepDx: Float = 0f,
        stepDyUp: Float = 0f,
    ) {
        val w = host.getViewportWidth().toFloat().coerceAtLeast(1f)
        val h = host.getViewportHeight().toFloat().coerceAtLeast(1f)
        val upDist = rawUpDist.coerceAtLeast(0f)
        if (upDist > peakUpDist) {
            peakUpDist = upDist
        }

        if (!hubDrawerEngaged) {
            verticalProgress = (upDist / (h * 0.38f)).coerceIn(0f, 1f)
            if (verticalProgress >= 0.65f && !hadReachedPeek) {
                hadReachedPeek = true
                host.getFlowPagerView().performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }

            // Track a plateau X anchor that advances while still sweeping strongly upward, so
            // natural diagonal thumb drift during a bottom swipe-up to Active Frames never trips
            // the horizontal Hub Drawer; deliberate rightward motion after leveling off still opens Hub.
            if (verticalProgress >= 0.45f) {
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

            // Engage Stage 2 sticky Hub Drawer once lifted enough and dragging deliberately right
            val dxFromPlateau = if (plateauAnchorSet) x - plateauAnchorX else 0f
            val rightEngageThreshold = max(touchSlop * 2.5f, 26f * d)
            if (verticalProgress >= 0.45f && plateauAnchorSet && dxFromPlateau > rightEngageThreshold) {
                hubDrawerEngaged = true
                hubDrawerPopped = false
                horizontalAnchorX = x
                drawerEngageVp = verticalProgress
                popAnimator?.cancel()
                popAnimator = null
                popOffsetPx = 0f
                curtainX = 0f
            }
        } else {
            if (!hubDrawerPopped) {
                val dxFrac = ((x - horizontalAnchorX) / w).coerceAtLeast(0f)
                if (dxFrac >= POP_THRESHOLD_FRAC) {
                    // Breakaway threshold crossed -> elastic POP-OPEN from sticky sliver (~13%) to ~68% W!
                    val curShown = curtainX
                    hubDrawerPopped = true
                    everPoppedHub = true
                    popAnchorX = x
                    popPeakX = x
                    val openTarget = computePoppedCurtainX(x, w)
                    host.getFlowPagerView().performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    animatePopOffset(
                        fromOffset = curShown - openTarget,
                        durationMs = POP_OPEN_ANIM_MS,
                        useOvershoot = true,
                    )
                    curtainX = (openTarget + popOffsetPx).coerceIn(0f, w * 0.94f)
                } else if (x < horizontalAnchorX - touchSlop && curtainX <= 4f * d) {
                    // Pulled back cleanly out of sticky peek into pure vertical Peek
                    hubDrawerEngaged = false
                    plateauAnchorSet = true
                    plateauAnchorX = x
                    popAnimator?.cancel()
                    popAnimator = null
                    popOffsetPx = 0f
                    curtainX = 0f
                    verticalProgress = (upDist / (h * 0.38f)).coerceIn(0f, 1f)
                } else {
                    val baseCurtain = computeStickyCurtainX(x, w)
                    curtainX = (baseCurtain + popOffsetPx).coerceIn(0f, w * 0.94f)
                }
            } else {
                popPeakX = max(popPeakX, x)
                if ((popPeakX - x) >= w * PULLBACK_CLOSE_FRAC) {
                    // Elastic pullback close: pulling left from peak snaps Hub back shut cleanly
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

            maxCurtainFraction = max(maxCurtainFraction, curtainX / w)
            if (hubDrawerEngaged) {
                val revealRamp = ((curtainX / w) / 0.14f).coerceIn(0f, 1f)
                verticalProgress = max(
                    lerp(drawerEngageVp, 0.92f, revealRamp),
                    (upDist / (h * 0.38f)).coerceIn(0f, 1f),
                )
            }
        }

        applyHomePeekVisuals(verticalProgress, curtainX)
    }

    private fun applyHomePeekVisuals(
        vProgress: Float,
        cX: Float,
        forceDateAlpha: Float? = null,
    ) {
        val w = host.getViewportWidth().toFloat().coerceAtLeast(1f)
        val h = host.getViewportHeight()
        val revealFrac = (cX / w).coerceIn(0f, 1f)

        // 1. Strictly HORIZONTALLY CENTERED symmetric Home scaling (unified 1.00 -> 0.68 across
        //    BOTH Active Frames/HOME and App Grid pages so the left notification Bell, unread
        //    count, and L/R edge gradients land at the exact same position on every Home page;
        //    bottom dock is driven independently by setDockHidden()'s triggered animation)
        val contentView = peekTargetPageView ?: host.getCurrentContentPageView()?.also {
            peekTargetPageView = it
        }
        val minScale = 0.68f
        val minAlpha = 0.86f
        val currentScale = lerp(1f, minScale, vProgress)
        if (contentView != null) {
            contentView.pivotX = contentView.width * 0.5f
            contentView.pivotY = contentView.height * 0.5f
            contentView.scaleX = currentScale
            contentView.scaleY = currentScale
            // Slightly dimmer icons as Home sheet peels right over Hub (Video 2 `00:08`)
            val peelExtraFade = if (cX > 1f) (revealFrac * 0.24f) else 0f
            contentView.alpha = (lerp(1f, minAlpha, vProgress) - peelExtraFade).coerceAtLeast(0.42f)
        }

        // 2. Bell + count slides physically out from the left edge at 100% solid white (NO alpha
        //    fade-in/fade-out logic!) and stays 100% visible while Hub peeks from the side
        val bellAlpha = if (vProgress > 0.005f || cX > 0.5f) 1f else 0f

        // 3. Strictly zero horizontal shift during vertical Peek (`cX == 0`); 1:1 `cX` on Hub Drawer.
        //    Clip ViewPager2 strictly to local [0..W] when `cX > 0` so offscreen left pages
        //    (Active Frames at local x < 0) NEVER bleed on top of the revealed Hub underlay!
        val pager = host.getFlowPagerView()
        pager.translationX = cX
        host.getTopScrimView().translationX = cX
        if (cX > 0.5f) {
            pagerClipRect.set(0, 0, w.roundToInt(), h)
            pager.clipBounds = pagerClipRect
        } else if (pager.clipBounds != null) {
            pager.clipBounds = null
        }

        // 5. Stationary Hub underlay clipped strictly to [0 .. curtainX]
        val hubUnderlay = host.getHubUnderlayView()
        if (cX > 1f) {
            if (hubUnderlay.visibility != View.VISIBLE) {
                hubUnderlay.visibility = View.VISIBLE
            }
            clipRect.set(0, 0, cX.roundToInt(), h)
            hubUnderlay.clipBounds = clipRect
            // Brighten Hub from shaded (0.34) to full brightness (0.0) as reveal crosses 15% -> 60%
            val hubDim = lerp(0.34f, 0f, ((revealFrac - 0.15f) / 0.45f).coerceIn(0f, 1f))
            hubUnderlay.setDimFraction(hubDim)
        } else {
            hubUnderlay.clipBounds = null
            if (hubUnderlay.visibility != View.GONE) {
                hubUnderlay.visibility = View.GONE
            }
        }

        // 6. Progressive dark scrim over sliding Home sheet + leftward seam shadow + top-left date
        //    Keep `rightScrimAlpha` strictly 0 across the entire vertical Peek & sticky Hub sliver
        //    (`revealFrac <= 0.14`) so slight rightward thumb drift NEVER flashes a full-screen dim
        //    mask over the wallpaper; ramp smoothly from 0 -> 0.48 only once Hub pops open wide.
        //    Suppress Date flash during fast straight upward flicks (Video 2 `00:01`->`00:03`):
        //    only show top-left Date once Hub Drawer opens OR user dwells >= 130ms in Peek zone.
        val rightScrimAlpha = if (cX > 1f) {
            lerp(0f, 0.48f, ((revealFrac - 0.14f) / 0.58f).coerceIn(0f, 1f))
        } else {
            0f
        }
        val hubLaterallyRevealed = isHubHeaderRevealed(cX)
        val nowMs = SystemClock.uptimeMillis()
        if (hubLaterallyRevealed) {
            // Lateral Hub Peek exposes BlackBerry Hub's own #F0F0F0 title bar inside [0..cX];
            // keep SystemUI's 2-row black date header retracted so it never covers the Hub header!
            peekZoneEnteredMs = 0L
            cancelPeekDwellTimer()
            if (hasShownSystemUiBlackDate) {
                hasShownSystemUiBlackDate = false
            }
            if (mode == Mode.HOME_PEEK_FLOW) {
                updatePeekStatusBar(
                    showBatteryPercent = true,
                    showBlackDateHeader = false,
                )
            }
        } else if (mode == Mode.HOME_PEEK_FLOW) {
            if (vProgress >= PEEK_DWELL_VP_THRESHOLD) {
                if (peekZoneEnteredMs == 0L) {
                    peekZoneEnteredMs = nowMs
                }
                val elapsedMs = nowMs - peekZoneEnteredMs
                if (elapsedMs < PEEK_DATE_DWELL_MS && !hasShownSystemUiBlackDate && !peekDwellScheduled) {
                    peekDwellScheduled = true
                    mainHandler.postDelayed(peekDwellRunnable, PEEK_DATE_DWELL_MS - elapsedMs)
                }
            } else {
                peekZoneEnteredMs = 0L
                cancelPeekDwellTimer()
            }
        } else if (vProgress >= PEEK_DWELL_VP_THRESHOLD) {
            if (peekZoneEnteredMs == 0L) {
                peekZoneEnteredMs = nowMs
            }
        } else {
            peekZoneEnteredMs = 0L
        }
        val dwellReady = !hubLaterallyRevealed &&
            peekZoneEnteredMs > 0L &&
            (nowMs - peekZoneEnteredMs) >= PEEK_DATE_DWELL_MS
        if (mode == Mode.HOME_PEEK_FLOW && dwellReady) {
            cancelPeekDwellTimer()
            hasShownSystemUiBlackDate = true
            updatePeekStatusBar(
                showBatteryPercent = true,
                showBlackDateHeader = true,
            )
        }
        val verticalDateAlpha = if (dwellReady) ((vProgress - 0.55f) / 0.35f).coerceIn(0f, 1f) else 0f
        val dateAlpha = if (hubLaterallyRevealed) 0f else (forceDateAlpha ?: verticalDateAlpha)
        lastAppliedBellAlpha = bellAlpha
        lastAppliedDateAlpha = dateAlpha
        host.getPeekOverlayView().updateVisuals(
            contentScale = currentScale,
            bellAlpha = bellAlpha,
            curtainX = cX,
            rightScrimAlpha = rightScrimAlpha,
            dateAlpha = dateAlpha,
            solidDateBarAlpha = 0f,
            shadowStrengthScale = 1f,
        )
    }

    private fun finishGesture(cancelled: Boolean, vx: Float, vy: Float) {
        recycleVelocityTracker()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        popAnimator?.cancel()
        popAnimator = null
        popOffsetPx = 0f

        if (mode == Mode.HUB_EXIT_UP) {
            val h = host.getViewportHeight().toFloat().coerceAtLeast(1f)
            val upDist = (downY - lastY).coerceAtLeast(0f)
            val commitExit = !cancelled && (vy < -upwardCommitFlingVelocity || upDist >= h * 0.16f)
            settleHubExit(commitExit, cancelled)
            return
        }

        val w = host.getViewportWidth().toFloat().coerceAtLeast(1f)
        val h = host.getViewportHeight().toFloat().coerceAtLeast(1f)
        val upDist = (downY - lastY).coerceAtLeast(0f)
        val revealFrac = (curtainX / w).coerceIn(0f, 1f)
        val dxFromAnchorFrac = if (hubDrawerEngaged) {
            ((lastX - horizontalAnchorX) / w).coerceAtLeast(0f)
        } else {
            0f
        }

        if (cancelled) {
            animateHomeCancel(showPostCancelDate = false, immediateClearStatusBar = true)
            return
        }

        // Branch 1: Commit into BlackBerry Hub (popped open and not flicking left, or fast right flick)
        val commitHub = (hubDrawerPopped && vx >= -minFlingVelocity) ||
            (hubDrawerEngaged && revealFrac >= 0.45f) ||
            (hubDrawerEngaged && dxFromAnchorFrac >= 0.12f && vx > minFlingVelocity)
        if (commitHub) {
            animateCommitHub()
            return
        }

        val pulledDownSignificantly = (peakUpDist - upDist) > 36f * d || vy > 480f * d
        val isUpwardFling = vy < -upwardCommitFlingVelocity &&
            upDist >= h * 0.08f &&
            !pulledDownSignificantly
        val isStationaryPeekHold = hasShownSystemUiBlackDate && !isUpwardFling && upDist < h * 0.46f
        val crossedCommitHeight =
            upDist >= h * 0.24f && !pulledDownSignificantly && !isStationaryPeekHold

        // Branch 2: Deep Hub peek pulled back left OR light sticky Hub peek released -> cancel back
        // (allow a clear upward fling from App Grid that barely grazed sticky reveal < 4% W to enter HOME)
        val allowUpwardGrazedCommit = !everPoppedHub &&
            maxCurtainFraction < 0.04f &&
            isUpwardFling &&
            startPage >= BB10PageIndicatorView.PAGE_FIRST_GRID
        if (everPoppedHub || (hubDrawerEngaged && !allowUpwardGrazedCommit)) {
            animateHomeCancel(showPostCancelDate = true)
            return
        }

        // Branch 3 / 4: Straight upward flick / lift from App Grid -> Active Frames; otherwise cancel
        if (startPage >= BB10PageIndicatorView.PAGE_FIRST_GRID && (isUpwardFling || crossedCommitHeight)) {
            // Branch 4: Fast upward flick / high lift from App Grid -> directly to Active Frames
            animateCommitActiveFrames()
        } else {
            animateHomeCancel(
                showPostCancelDate = hadReachedPeek &&
                    (lastAppliedDateAlpha > 0.15f || hasShownSystemUiBlackDate),
            )
        }
    }

    private fun settleHubExit(
        commit: Boolean,
        gestureCancelled: Boolean = false,
    ) {
        cancelPeekDwellTimer()
        val hadBlackDate = hasShownSystemUiBlackDate
        hasShownSystemUiBlackDate = false
        peekZoneEnteredMs = 0L
        updatePeekStatusBar(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            lingerOnCancel = if (gestureCancelled) false else hadBlackDate,
            immediateClear = gestureCancelled,
        )
        settleAnimator?.cancel()
        settleAnimator = null
        dockAnimator?.cancel()
        dockAnimator = null
        dockHidden = false
        dockAnimProgress = 0f
        hubExitProgress = 0f
        host.getBottomBarView().translationY = 0f
        host.getBottomScrimView().translationY = 0f
        host.setPagerUserInputEnabled(true)
        mode = Mode.IDLE
        host.onSyncBottomChrome()
        if (commit) {
            host.onCommitActiveFrames()
        }
    }

    private fun animateCommitHub() {
        cancelPeekDwellTimer()
        hasShownSystemUiBlackDate = false
        mode = Mode.SETTLING
        scheduleSettleWatchdog()
        updatePeekStatusBar(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            lingerOnCancel = false,
            immediateClear = false,
        )
        val w = host.getViewportWidth().toFloat().coerceAtLeast(1f)
        val startCx = curtainX
        val startVp = verticalProgress
        settleAnimator?.cancel()
        settleAnimator = null
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 190L
            interpolator = decelerate
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                applyHomePeekVisuals(startVp, lerp(startCx, w, t))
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
                    if (cancelled) {
                        if (mode == Mode.SETTLING && settleAnimator == null && pendingHubCommitCleanup == null) {
                            mainHandler.removeCallbacks(settleWatchdogRunnable)
                            mode = Mode.IDLE
                            restoreVisualsImmediately(keepDate = false)
                            host.setPagerUserInputEnabled(true)
                        }
                        return
                    }
                    // Switch real ViewPager2 to Hub first, then clear underlay on next frame
                    host.onCommitHub()
                    clearPendingHubCommitCleanup()
                    val cleanup = Runnable {
                        pendingHubCommitCleanup = null
                        mainHandler.removeCallbacks(settleWatchdogRunnable)
                        mode = Mode.IDLE
                        restoreVisualsImmediately(keepDate = false)
                        host.setPagerUserInputEnabled(true)
                    }
                    pendingHubCommitCleanup = cleanup
                    mainHandler.post(cleanup)
                }
            })
        }
        settleAnimator = anim
        anim.start()
    }

    /**
     * Fast bottom swipe-up back to HOME (Active Frames):
     * Triggers an immediate brisk horizontal page-slide animation straight onto Active Frames
     * (`host.onCommitActiveFrames()`) — ZERO blink/fade-to-empty-wallpaper — while concurrently
     * easing `flowPager` scale smoothly back to `1.0` (`145ms`), sliding the Peek overlay/Bell
     * back off the left edge, and smoothly sliding the bottom dock back up (`180ms`).
     */
    private fun animateCommitActiveFrames() {
        cancelPeekDwellTimer()
        val hadBlackDate = hasShownSystemUiBlackDate
        hasShownSystemUiBlackDate = false
        mode = Mode.SETTLING
        scheduleSettleWatchdog()
        updatePeekStatusBar(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            lingerOnCancel = hadBlackDate,
            immediateClear = false,
        )
        val pager = host.getFlowPagerView()
        val contentView = peekTargetPageView ?: host.getCurrentContentPageView()
        val startScale = contentView?.scaleX ?: lerp(1f, 0.68f, verticalProgress)
        val startDate = lastAppliedDateAlpha

        // Reset outgoing page local transforms cleanly and transfer scale to the pager container
        // so ViewPager2's horizontal page-slide animation runs seamlessly across pages with zero pop.
        clearFlowLayersForCommit()
        pager.pivotX = pager.width * 0.5f
        pager.pivotY = pager.height * 0.5f
        pager.scaleX = startScale
        pager.scaleY = startScale

        // Start fast horizontal page-slide straight to Active Frames + smooth dock return immediately
        host.onCommitActiveFrames()
        setDockHidden(hidden = false, animate = true)

        settleAnimator?.cancel()
        settleAnimator = null
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = COMMIT_AF_SCALE_MS
            interpolator = decelerate
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                val curScale = lerp(startScale, 1f, t)
                pager.scaleX = curScale
                pager.scaleY = curScale
                host.getPeekOverlayView().updateVisuals(
                    contentScale = curScale,
                    bellAlpha = if (curScale < 0.995f) 1f else 0f,
                    curtainX = 0f,
                    rightScrimAlpha = 0f,
                    dateAlpha = lerp(startDate, 0f, t),
                    solidDateBarAlpha = 0f,
                    shadowStrengthScale = (1f - t).coerceIn(0f, 1f),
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
                    mainHandler.removeCallbacks(settleWatchdogRunnable)
                    if (cancelled) {
                        if (mode == Mode.SETTLING && settleAnimator == null && pendingHubCommitCleanup == null) {
                            mode = Mode.IDLE
                            restoreVisualsImmediately(keepDate = false)
                            host.setPagerUserInputEnabled(true)
                        }
                        return
                    }
                    pager.scaleX = 1f
                    pager.scaleY = 1f
                    host.getPeekOverlayView().updateVisuals(
                        contentScale = 1f,
                        bellAlpha = 0f,
                        curtainX = 0f,
                        rightScrimAlpha = 0f,
                        dateAlpha = 0f,
                        solidDateBarAlpha = 0f,
                        shadowStrengthScale = 0f,
                    )
                    host.setPagerUserInputEnabled(true)
                    mode = Mode.IDLE
                    if (dockAnimator == null) {
                        host.onSyncBottomChrome()
                    }
                }
            })
        }
        settleAnimator = anim
        anim.start()
    }

    private fun clearFlowLayersForCommit() {
        cancelPeekDwellTimer()
        popAnimator?.cancel()
        popAnimator = null
        popOffsetPx = 0f

        val pager = host.getFlowPagerView()
        pager.clipBounds = null
        pager.translationX = 0f
        pager.translationY = 0f
        pager.scaleX = 1f
        pager.scaleY = 1f
        pager.alpha = 1f
        host.getTopScrimView().translationX = 0f

        peekTargetPageView?.let { v ->
            v.scaleX = 1f
            v.scaleY = 1f
            v.translationY = 0f
            v.alpha = 1f
        }
        peekTargetPageView = null

        val hubUnderlay = host.getHubUnderlayView()
        hubUnderlay.clipBounds = null
        hubUnderlay.setDimFraction(0f)
        hubUnderlay.visibility = View.GONE

        host.getPeekOverlayView().updateVisuals(
            contentScale = 1f,
            bellAlpha = 0f,
            curtainX = 0f,
            rightScrimAlpha = 0f,
            dateAlpha = 0f,
            solidDateBarAlpha = 0f,
            shadowStrengthScale = 0f,
        )

        verticalProgress = 0f
        curtainX = 0f
        maxCurtainFraction = 0f
        hubDrawerEngaged = false
        hubDrawerPopped = false
        everPoppedHub = false
        hadReachedPeek = false
        peekZoneEnteredMs = 0L
        hasShownSystemUiBlackDate = false
        lastAppliedBellAlpha = 0f
        lastAppliedDateAlpha = 0f
        hubExitProgress = 0f
    }

    private fun animateHomeCancel(
        showPostCancelDate: Boolean,
        immediateClearStatusBar: Boolean = false,
    ) {
        cancelPeekDwellTimer()
        val hadBlackDate = hasShownSystemUiBlackDate
        hasShownSystemUiBlackDate = false
        mode = Mode.SETTLING
        scheduleSettleWatchdog()
        updatePeekStatusBar(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            lingerOnCancel = if (immediateClearStatusBar) false else hadBlackDate,
            immediateClear = immediateClearStatusBar,
        )
        val useLegacyOverlayDate = showPostCancelDate && !host.isSystemUiHandlingPeekDate()
        val startVp = verticalProgress
        val startCx = curtainX
        settleAnimator?.cancel()
        settleAnimator = null
        // Trigger smooth autonomous slide-up recovery animation for bottom dock on finger release
        setDockHidden(hidden = false, animate = true)
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            interpolator = decelerate
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                val curVp = lerp(startVp, 0f, t)
                val curCx = lerp(startCx, 0f, t)
                applyHomePeekVisuals(
                    vProgress = curVp,
                    cX = curCx,
                    forceDateAlpha = if (useLegacyOverlayDate) 1f else null,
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
                    mainHandler.removeCallbacks(settleWatchdogRunnable)
                    if (cancelled) {
                        if (mode == Mode.SETTLING && settleAnimator == null && pendingHubCommitCleanup == null) {
                            mode = Mode.IDLE
                            restoreVisualsImmediately(keepDate = false)
                            host.setPagerUserInputEnabled(true)
                        }
                        return
                    }
                    mode = Mode.IDLE
                    restoreVisualsImmediately(keepDate = useLegacyOverlayDate)
                    host.setPagerUserInputEnabled(true)
                    if (useLegacyOverlayDate) {
                        mainHandler.removeCallbacks(fadePostCancelDateRunnable)
                        mainHandler.postDelayed(fadePostCancelDateRunnable, POST_CANCEL_DATE_HOLD_MS)
                    }
                }
            })
        }
        settleAnimator = anim
        anim.start()
    }

    private fun restoreVisualsImmediately(keepDate: Boolean) {
        cancelPeekDwellTimer()
        popAnimator?.cancel()
        popAnimator = null
        popOffsetPx = 0f
        dockAnimator?.cancel()
        dockAnimator = null
        dockHidden = false
        dockAnimProgress = 0f

        val pager = host.getFlowPagerView()
        pager.clipBounds = null
        pager.translationX = 0f
        pager.translationY = 0f
        pager.scaleX = 1f
        pager.scaleY = 1f
        pager.alpha = 1f

        peekTargetPageView?.let { v ->
            v.scaleX = 1f
            v.scaleY = 1f
            v.translationY = 0f
            v.alpha = 1f
        }
        peekTargetPageView = null

        val isOnHub = host.getCurrentPage() == BB10PageIndicatorView.PAGE_HUB
        val topScrim = host.getTopScrimView()
        topScrim.translationX = if (isOnHub) host.getViewportWidth().toFloat() else 0f
        topScrim.visibility = if (isOnHub) View.INVISIBLE else View.VISIBLE
        val bottomBar = host.getBottomBarView()
        val bottomScrim = host.getBottomScrimView()
        bottomBar.translationY = 0f
        bottomBar.scaleX = 1f
        bottomBar.scaleY = 1f
        // Keep alpha = 1f even on Hub (visibility = INVISIBLE handles hiding on Hub) so that
        // leaving Hub via horizontal swipe, Home intent, or Hub exit immediately peels the
        // bottom bar back in at full opacity with dockHidden = false!
        bottomBar.alpha = 1f
        bottomBar.visibility = if (isOnHub) View.INVISIBLE else View.VISIBLE

        bottomScrim.translationY = 0f
        bottomScrim.alpha = 1f
        bottomScrim.visibility = if (isOnHub) View.INVISIBLE else View.VISIBLE

        val hubUnderlay = host.getHubUnderlayView()
        hubUnderlay.clipBounds = null
        hubUnderlay.setDimFraction(0f)
        hubUnderlay.visibility = View.GONE

        host.getPeekOverlayView().updateVisuals(
            contentScale = 1f,
            bellAlpha = 0f,
            curtainX = 0f,
            rightScrimAlpha = 0f,
            dateAlpha = if (keepDate) 1f else 0f,
            solidDateBarAlpha = 0f,
            shadowStrengthScale = 0f,
        )

        verticalProgress = 0f
        curtainX = 0f
        maxCurtainFraction = 0f
        hubDrawerEngaged = false
        hubDrawerPopped = false
        everPoppedHub = false
        hadReachedPeek = false
        peekZoneEnteredMs = 0L
        hasShownSystemUiBlackDate = false
        lastAppliedBellAlpha = 0f
        lastAppliedDateAlpha = if (keepDate) 1f else 0f
        hubExitProgress = 0f

        host.onSyncBottomChrome()
    }

    private fun resetTrackingOnly() {
        mode = Mode.IDLE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        recycleVelocityTracker()
    }

    private fun obtainVelocityTracker(ev: MotionEvent) {
        recycleVelocityTracker()
        velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    companion object {
        private const val POST_CANCEL_DATE_HOLD_MS = 600L
        private const val PEEK_DATE_DWELL_MS = 240L
        private const val PEEK_DWELL_VP_THRESHOLD = 0.45f
        private const val HUB_HEADER_REVEAL_FRAC = 0.08f
        private const val COMMIT_AF_SCALE_MS = 145L
        private const val SETTLE_WATCHDOG_MS = 350L
        private const val DOCK_HIDE_ANIM_MS = 185L
        private const val DOCK_SHOW_ANIM_MS = 180L
        private const val POP_THRESHOLD_FRAC = 0.24f
        private const val STICKY_MAX_REVEAL_FRAC = 0.13f
        private const val POP_OPEN_BASE_FRAC = 0.68f
        private const val PULLBACK_CLOSE_FRAC = 0.16f
        private const val POP_OPEN_ANIM_MS = 180L
        private const val PULLBACK_CLOSE_ANIM_MS = 155L
    }
}
