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
        fun getCurrentPage(): Int
        fun getViewportWidth(): Int
        fun getViewportHeight(): Int
        fun getBottomEdgeZoneHeightPx(): Int
        fun getFlowPagerView(): View
        fun getCurrentContentPageView(): View?
        fun getBottomBarView(): View
        fun getBottomScrimView(): View
        fun getHubUnderlayView(): HubPeekContentView
        fun getPeekOverlayView(): BB10HomePeekOverlayView
        fun setPagerUserInputEnabled(enabled: Boolean)
        fun onFlowGestureStarted()
        fun onPrepareHubUnderlay()
        fun onCommitActiveFrames()
        fun onCommitHub()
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
    private var horizontalAnchorX: Float = 0f
    private var popAnchorX: Float = 0f
    private var popPeakX: Float = 0f
    private var popOffsetPx: Float = 0f
    private var drawerEngageVp: Float = 0f
    private var hadReachedPeek: Boolean = false
    private var peekZoneEnteredMs: Long = 0L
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

    private val fadePostCancelDateRunnable = Runnable {
        postCancelDateAnimator?.cancel()
        postCancelDateAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 320L
            interpolator = decelerate
            addUpdateListener { anim ->
                if (mode == Mode.IDLE) {
                    val a = anim.animatedValue as Float
                    host.getPeekOverlayView().updateVisuals(1f, 0f, 0f, 0f, a, 0f)
                }
            }
            start()
        }
    }

    val isHandlingGesture: Boolean
        get() = mode == Mode.HUB_EXIT_UP || mode == Mode.HOME_PEEK_FLOW || mode == Mode.SETTLING

    val isTrackingEdge: Boolean
        get() = mode == Mode.TRACKING_EDGE

    val isManagingDock: Boolean
        get() = dockHidden || dockAnimator != null

    fun isIndicatorScrubbingNow(): Boolean = host.isIndicatorScrubbing()

    fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (mode == Mode.SETTLING) {
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetTrackingOnly()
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
                if (abs(dx) > touchSlop * 1.25f && abs(dx) > abs(upDist) * 1.45f) {
                    resetTrackingOnly()
                    return false
                }

                // Natural upward drag (including gentle thumb diagonals from center indicator)
                // cleanly engages BB10 Flow
                if (upDist > touchSlop * 0.80f && upDist >= abs(dx) * 0.85f) {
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
                if (idx < 0) return true
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                lastX = x
                lastY = y
                if (mode == Mode.HUB_EXIT_UP) {
                    updateHubExitDrag(downY - y)
                } else {
                    updateHomePeekDrag(x, downY - y)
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
        mainHandler.removeCallbacks(fadePostCancelDateRunnable)
        clearPendingHubCommitCleanup()
        popAnimator?.cancel()
        popAnimator = null
        dockAnimator?.cancel()
        dockAnimator = null
        settleAnimator?.cancel()
        settleAnimator = null
        postCancelDateAnimator?.cancel()
        postCancelDateAnimator = null
        if (mode != Mode.IDLE) {
            restoreVisualsImmediately(keepDate = false)
            host.setPagerUserInputEnabled(true)
            mode = Mode.IDLE
        } else {
            host.getPeekOverlayView().updateVisuals(1f, 0f, 0f, 0f, 0f, 0f)
        }
        recycleVelocityTracker()
        activePointerId = MotionEvent.INVALID_POINTER_ID
    }

    private fun clearPendingHubCommitCleanup() {
        pendingHubCommitCleanup?.let {
            host.getFlowPagerView().removeCallbacks(it)
        }
        pendingHubCommitCleanup = null
    }

    private fun beginActiveFlow(x: Float, y: Float) {
        mainHandler.removeCallbacks(fadePostCancelDateRunnable)
        clearPendingHubCommitCleanup()
        postCancelDateAnimator?.cancel()
        popAnimator?.cancel()
        popAnimator = null
        settleAnimator?.cancel()

        host.onFlowGestureStarted()
        host.setPagerUserInputEnabled(false)
        lastX = x
        lastY = y
        verticalProgress = 0f
        curtainX = 0f
        maxCurtainFraction = 0f
        hubDrawerEngaged = false
        hubDrawerPopped = false
        everPoppedHub = false
        popOffsetPx = 0f
        hadReachedPeek = false
        peekZoneEnteredMs = 0L
        lastAppliedBellAlpha = 0f
        lastAppliedDateAlpha = 0f
        hubExitProgress = 0f
        peakUpDist = max(0f, downY - y)

        if (startPage == BB10PageIndicatorView.PAGE_HUB) {
            mode = Mode.HUB_EXIT_UP
            updateHubExitDrag(peakUpDist)
        } else {
            mode = Mode.HOME_PEEK_FLOW
            peekTargetPageView = host.getCurrentContentPageView()
            host.onPrepareHubUnderlay()
            // Autonomous triggered downward slide-out animation for bottom dock (NOT finger-Y scrubbed)
            setDockHidden(hidden = true, animate = true)
            updateHomePeekDrag(x, peakUpDist)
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
        dockAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = if (hidden) DOCK_HIDE_ANIM_MS else DOCK_SHOW_ANIM_MS
            interpolator = decelerate
            addUpdateListener { anim ->
                applyDockAnimProgress(anim.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (dockAnimator === animation) {
                        dockAnimator = null
                    }
                }
            })
            start()
        }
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
        hubExitProgress = (upDist / (h * 0.34f)).coerceIn(0f, 1f)
        val pager = host.getFlowPagerView()
        pager.pivotX = pager.width * 0.5f
        pager.pivotY = pager.height * 0.5f
        val scale = lerp(1f, 0.93f, hubExitProgress)
        pager.scaleX = scale
        pager.scaleY = scale
        pager.translationY = -hubExitProgress * 22f * d
        pager.alpha = lerp(1f, 0.84f, hubExitProgress)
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
        popAnimator = ValueAnimator.ofFloat(fromOffset, 0f).apply {
            duration = durationMs
            interpolator = if (useOvershoot) popOvershoot else decelerate
            addUpdateListener { anim ->
                if (mode != Mode.HOME_PEEK_FLOW) return@addUpdateListener
                val w = host.getViewportWidth().toFloat().coerceAtLeast(1f)
                popOffsetPx = anim.animatedValue as Float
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
            start()
        }
    }

    private fun updateHomePeekDrag(x: Float, rawUpDist: Float) {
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

            // Engage Stage 2 sticky Hub Drawer once lifted enough and dragging deliberately right
            // (guard against natural slight rightward thumb wobble while holding vertical Peek)
            val dxFromDown = x - downX
            val rightEngageThreshold = max(touchSlop * 2.4f, 24f * d)
            if (verticalProgress >= 0.45f && dxFromDown > rightEngageThreshold) {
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
        val solidDateBarAlpha = if (forceDateAlpha != null) {
            0f
        } else {
            (revealFrac / 0.10f).coerceIn(0f, 1f)
        }
        val nowMs = SystemClock.uptimeMillis()
        if (vProgress >= 0.58f) {
            if (peekZoneEnteredMs == 0L) {
                peekZoneEnteredMs = nowMs
            }
        } else if (cX <= 1f) {
            peekZoneEnteredMs = 0L
        }
        val dwellReady = peekZoneEnteredMs > 0L && (nowMs - peekZoneEnteredMs) >= PEEK_DATE_DWELL_MS
        val verticalDateAlpha = if (dwellReady) ((vProgress - 0.55f) / 0.35f).coerceIn(0f, 1f) else 0f
        val dateAlpha = forceDateAlpha ?: max(verticalDateAlpha, solidDateBarAlpha)
        lastAppliedBellAlpha = bellAlpha
        lastAppliedDateAlpha = dateAlpha
        host.getPeekOverlayView().updateVisuals(
            contentScale = currentScale,
            bellAlpha = bellAlpha,
            curtainX = cX,
            rightScrimAlpha = rightScrimAlpha,
            dateAlpha = dateAlpha,
            solidDateBarAlpha = solidDateBarAlpha,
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
            settleHubExit(commitExit)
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
            animateHomeCancel(showPostCancelDate = false)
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

        // Branch 2: Deep Hub peek pulled back left OR light sticky Hub peek released -> cancel back
        if (everPoppedHub || hubDrawerEngaged) {
            animateHomeCancel(showPostCancelDate = true)
            return
        }

        // Branch 3: Pulled back down (cancel Peek) -> stay on originating page & briefly show date
        val pulledDownSignificantly = (peakUpDist - upDist) > 28f * d || vy > 220f * d
        val isUpwardFling = vy < -upwardCommitFlingVelocity &&
            upDist >= h * 0.12f &&
            !pulledDownSignificantly
        val crossedCommitHeight = upDist >= h * 0.36f && !pulledDownSignificantly

        if (startPage >= BB10PageIndicatorView.PAGE_FIRST_GRID && (isUpwardFling || crossedCommitHeight)) {
            // Branch 4: Fast upward flick / high lift from App Grid -> directly to Active Frames
            animateCommitActiveFrames()
        } else {
            animateHomeCancel(showPostCancelDate = hadReachedPeek && lastAppliedDateAlpha > 0.15f)
        }
    }

    private fun settleHubExit(commit: Boolean) {
        mode = Mode.SETTLING
        val startProgress = hubExitProgress
        val pager = host.getFlowPagerView()
        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(startProgress, 0f).apply {
            duration = if (commit) 120L else 170L
            interpolator = decelerate
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                val scale = lerp(1f, 0.93f, p)
                pager.scaleX = scale
                pager.scaleY = scale
                pager.translationY = -p * 22f * d
                pager.alpha = lerp(1f, 0.84f, p)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    settleAnimator = null
                    if (cancelled) return
                    pager.scaleX = 1f
                    pager.scaleY = 1f
                    pager.translationY = 0f
                    pager.alpha = 1f
                    host.setPagerUserInputEnabled(true)
                    mode = Mode.IDLE
                    if (commit) {
                        host.onCommitActiveFrames()
                    }
                }
            })
            start()
        }
    }

    private fun animateCommitHub() {
        mode = Mode.SETTLING
        val w = host.getViewportWidth().toFloat().coerceAtLeast(1f)
        val startCx = curtainX
        val startVp = verticalProgress
        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 190L
            interpolator = decelerate
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                applyHomePeekVisuals(startVp, lerp(startCx, w, t))
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    settleAnimator = null
                    if (cancelled) return
                    // Switch real ViewPager2 to Hub first, then clear underlay on next frame
                    host.onCommitHub()
                    clearPendingHubCommitCleanup()
                    val cleanup = Runnable {
                        pendingHubCommitCleanup = null
                        restoreVisualsImmediately(keepDate = false)
                        host.setPagerUserInputEnabled(true)
                        mode = Mode.IDLE
                    }
                    pendingHubCommitCleanup = cleanup
                    host.getFlowPagerView().post(cleanup)
                }
            })
            start()
        }
    }

    /**
     * Fast bottom swipe-up back to HOME (Active Frames):
     * Triggers an immediate brisk horizontal page-slide animation straight onto Active Frames
     * (`host.onCommitActiveFrames()`) — ZERO blink/fade-to-empty-wallpaper — while concurrently
     * easing `flowPager` scale smoothly back to `1.0` (`145ms`), sliding the Peek overlay/Bell
     * back off the left edge, and smoothly sliding the bottom dock back up (`180ms`).
     */
    private fun animateCommitActiveFrames() {
        mode = Mode.SETTLING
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
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = COMMIT_AF_SCALE_MS
            interpolator = decelerate
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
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
                    settleAnimator = null
                    if (cancelled) return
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
                }
            })
            start()
        }
    }

    private fun clearFlowLayersForCommit() {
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
        lastAppliedBellAlpha = 0f
        lastAppliedDateAlpha = 0f
        hubExitProgress = 0f
    }

    private fun animateHomeCancel(showPostCancelDate: Boolean) {
        mode = Mode.SETTLING
        val startVp = verticalProgress
        val startCx = curtainX
        settleAnimator?.cancel()
        // Trigger smooth autonomous slide-up recovery animation for bottom dock on finger release
        setDockHidden(hidden = false, animate = true)
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            interpolator = decelerate
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val curVp = lerp(startVp, 0f, t)
                val curCx = lerp(startCx, 0f, t)
                applyHomePeekVisuals(
                    vProgress = curVp,
                    cX = curCx,
                    forceDateAlpha = if (showPostCancelDate) 1f else null,
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    settleAnimator = null
                    if (cancelled) return
                    restoreVisualsImmediately(keepDate = showPostCancelDate)
                    host.setPagerUserInputEnabled(true)
                    mode = Mode.IDLE
                    if (showPostCancelDate) {
                        mainHandler.removeCallbacks(fadePostCancelDateRunnable)
                        mainHandler.postDelayed(fadePostCancelDateRunnable, POST_CANCEL_DATE_HOLD_MS)
                    }
                }
            })
            start()
        }
    }

    private fun restoreVisualsImmediately(keepDate: Boolean) {
        popAnimator?.cancel()
        popAnimator = null
        popOffsetPx = 0f
        dockAnimator?.cancel()
        dockAnimator = null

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
        val bottomBar = host.getBottomBarView()
        val bottomScrim = host.getBottomScrimView()
        dockHidden = isOnHub
        dockAnimProgress = if (isOnHub) 1f else 0f
        bottomBar.translationY = 0f
        bottomScrim.translationY = 0f
        if (!isOnHub) {
            bottomBar.alpha = 1f
            bottomBar.visibility = View.VISIBLE
            bottomScrim.alpha = 1f
            bottomScrim.visibility = View.VISIBLE
        }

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
        )

        verticalProgress = 0f
        curtainX = 0f
        maxCurtainFraction = 0f
        hubDrawerEngaged = false
        hubDrawerPopped = false
        everPoppedHub = false
        hadReachedPeek = false
        hubExitProgress = 0f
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
        private const val POST_CANCEL_DATE_HOLD_MS = 1400L
        private const val PEEK_DATE_DWELL_MS = 130L
        private const val COMMIT_AF_SCALE_MS = 145L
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
