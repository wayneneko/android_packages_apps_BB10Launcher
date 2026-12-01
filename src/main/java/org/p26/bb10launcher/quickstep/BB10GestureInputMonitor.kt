/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.quickstep

import android.app.ActivityTaskManager
import android.app.WindowConfiguration
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.input.InputManagerGlobal
import android.os.Looper
import android.util.Log
import android.view.BatchedInputEventReceiver
import android.view.Choreographer
import android.view.Display
import android.view.DisplayInfo
import android.view.InputDevice
import android.view.InputEvent
import android.view.InputMonitor
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewConfiguration
import com.android.systemui.shared.system.QuickStepContract
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Monitors bottom-bezel gesture input on [Display.DEFAULT_DISPLAY] for in-app BB10 Flow & Peek.
 *
 * Guarantees **Zero-Freeze Home**: whenever `LauncherActivity` is already resumed & window-focused
 * (or already the top `ACTIVITY_TYPE_HOME` task) and no in-app recents transition is running,
 * touches are ignored with zero pointer pilfering and zero recents transitions so
 * `LauncherActivity`'s own in-process `BB10HomeFlowController` handles them directly.
 */
internal class BB10GestureInputMonitor(
    context: Context,
    private val transitionController: BB10RecentsTransitionController,
    private val isBB10ModeEnabled: () -> Boolean,
) {
    private enum class TrackingState {
        IDLE,
        IGNORED,
        TRACKING_APP_EDGE,
        TRACKING_OCCLUDED_KEYGUARD,
        CONSUMED_OCCLUDED_KEYGUARD,
        PILFERED_TRANSITION,
    }

    private val appContext = context.applicationContext
    private val displayManager = appContext.getSystemService(DisplayManager::class.java)
    private val atm = ActivityTaskManager.getInstance()
    private val displayInfo = DisplayInfo()
    private val mappedPoint = FloatArray(2)
    private val tmpMotionMatrix = android.graphics.Matrix()

    private var inputMonitor: InputMonitor? = null
    private var inputReceiver: BatchedInputEventReceiver? = null
    private var disposed: Boolean = false

    private var trackingState: TrackingState = TrackingState.IDLE
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var downLogicalW: Int = 1440
    private var downLogicalH: Int = 1440
    private var downRotation: Int = Surface.ROTATION_0
    private var velocityTracker: android.view.VelocityTracker? = null

    val isActive: Boolean
        get() = !disposed && inputMonitor != null && inputReceiver != null

    fun start(): Boolean {
        if (disposed) return false
        if (inputMonitor != null && inputReceiver != null) return true

        return try {
            val monitor = InputManagerGlobal.getInstance()
                .monitorGestureInput(MONITOR_NAME, Display.DEFAULT_DISPLAY)
            val receiver = object : BatchedInputEventReceiver(
                monitor.inputChannel,
                Looper.getMainLooper(),
                Choreographer.getInstance(),
            ) {
                override fun onInputEvent(event: InputEvent) {
                    var handled = false
                    try {
                        if (!disposed && event is MotionEvent) {
                            onMotionEvent(event)
                            handled = true
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "Error processing gesture MotionEvent", t)
                    } finally {
                        finishInputEvent(event, handled)
                    }
                }
            }
            inputMonitor = monitor
            inputReceiver = receiver
            Log.i(TAG, "Started InputMonitor ($MONITOR_NAME) on display ${Display.DEFAULT_DISPLAY}")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to create InputMonitor ($MONITOR_NAME)", t)
            dispose()
            false
        }
    }

    fun dispose() {
        disposed = true
        resetTrackingState()
        val receiver = inputReceiver
        inputReceiver = null
        if (receiver != null) {
            try {
                receiver.dispose()
            } catch (t: Throwable) {
                Log.w(TAG, "Error disposing BatchedInputEventReceiver", t)
            }
        }
        val monitor = inputMonitor
        inputMonitor = null
        if (monitor != null) {
            try {
                monitor.dispose()
            } catch (t: Throwable) {
                Log.w(TAG, "Error disposing InputMonitor", t)
            }
        }
    }

    private fun onMotionEvent(ev: MotionEvent) {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_HOVER_MOVE ||
            action == MotionEvent.ACTION_HOVER_ENTER ||
            action == MotionEvent.ACTION_HOVER_EXIT ||
            action == MotionEvent.ACTION_SCROLL
        ) {
            return
        }
        if ((ev.source and InputDevice.SOURCE_CLASS_POINTER) == 0) {
            return
        }

        when (action) {
            MotionEvent.ACTION_DOWN -> handleActionDown(ev)
            MotionEvent.ACTION_MOVE -> handleActionMove(ev)
            MotionEvent.ACTION_POINTER_UP -> handleActionPointerUp(ev)
            MotionEvent.ACTION_UP -> handleActionUp(ev, cancelled = false)
            MotionEvent.ACTION_CANCEL -> handleActionUp(ev, cancelled = true)
        }
    }

    private fun handleActionDown(ev: MotionEvent) {
        resetTrackingState()

        if (!isBB10ModeEnabled() || !BB10SystemUiBridge.isQuickstepConnected()) {
            trackingState = TrackingState.IGNORED
            return
        }

        // Zero-Freeze Home Guarantee:
        // 1. If a previous transition is still settling onto Home/Hub (or stuck in a stale start /
        //    orphaned drag), snap/cleanup immediately without pilfering so LauncherActivity can
        //    handle touches directly in-process.
        val host = BB10QuickstepHostRegistry.activeHost
        if (transitionController.isTransitionRunning) {
            transitionController.onNewTouchDownWhileRunning()
            if (transitionController.isTransitionRunning) {
                trackingState = TrackingState.IGNORED
                return
            }
        }

        // 2. Yield 100% to Home's own in-process BB10HomeFlowController whenever LauncherActivity
        //    is resumed, REGARDLESS of transient hasWindowFocus() lag (e.g. when WindowManager
        //    drops reportFocusChanged right after returning Home, right after NotificationShade /
        //    QS closes, or while StatusBar / dialog / IME transitions window focus).
        if (host != null && host.isHomeResumed()) {
            host.ensureHomeInteractiveIfIdle()
            trackingState = TrackingState.IGNORED
            return
        }

        val sysUiFlags = BB10SystemUiBridge.sysUiStateFlags.value
        if (isGestureBlockedBySysUi(sysUiFlags)) {
            trackingState = TrackingState.IGNORED
            return
        }

        if (!refreshDisplayGeometry()) {
            trackingState = TrackingState.IGNORED
            return
        }

        downLogicalW = displayInfo.logicalWidth.coerceAtLeast(1)
        downLogicalH = displayInfo.logicalHeight.coerceAtLeast(1)
        downRotation = displayInfo.rotation

        val density = appContext.resources.displayMetrics.density
        val edgeZonePx = computeBottomEdgeZoneHeightPx(density)
        val x = ev.x
        val y = ev.y
        if (y < downLogicalH - edgeZonePx || x < 0f || x > downLogicalW) {
            trackingState = TrackingState.IGNORED
            return
        }

        // Also check ActivityTaskManager top task for bottom-edge touches in the narrow <15ms
        // window where Home is already top on Display 0 before performResumeActivity completes.
        if (isTopRunningTaskHome()) {
            host?.ensureHomeInteractiveIfIdle()
            trackingState = TrackingState.IGNORED
            return
        }

        activePointerId = ev.getPointerId(0)
        downX = x
        downY = y
        lastX = x
        lastY = y
        obtainVelocityTracker(ev)

        val isKeyguardOccluded =
            (sysUiFlags and QuickStepContract.SYSUI_STATE_STATUS_BAR_KEYGUARD_SHOWING_OCCLUDED) != 0L
        trackingState = if (isKeyguardOccluded) {
            TrackingState.TRACKING_OCCLUDED_KEYGUARD
        } else {
            TrackingState.TRACKING_APP_EDGE
        }
    }

    private fun handleActionMove(ev: MotionEvent) {
        if (trackingState == TrackingState.IDLE ||
            trackingState == TrackingState.IGNORED ||
            trackingState == TrackingState.CONSUMED_OCCLUDED_KEYGUARD
        ) {
            return
        }

        val idx = ev.findPointerIndex(activePointerId)
        if (idx < 0) {
            if (trackingState == TrackingState.PILFERED_TRANSITION) {
                transitionController.onTouchUp(0f, 0f, cancelled = true)
            }
            resetTrackingState()
            trackingState = TrackingState.IGNORED
            return
        }

        addMovementInDownRotation(ev)
        mapPointerToDownRotation(ev.getX(idx), ev.getY(idx), mappedPoint)
        val x = mappedPoint[0]
        val y = mappedPoint[1]
        lastX = x
        lastY = y

        if (trackingState == TrackingState.PILFERED_TRANSITION) {
            transitionController.onTouchMove(x, y)
            return
        }

        val sysUiFlags = BB10SystemUiBridge.sysUiStateFlags.value
        if (isGestureBlockedBySysUi(sysUiFlags) || !isBB10ModeEnabled()) {
            resetTrackingState()
            trackingState = TrackingState.IGNORED
            return
        }

        val density = appContext.resources.displayMetrics.density
        val vc = ViewConfiguration.get(appContext)
        val slop = max(vc.scaledTouchSlop * 1.35f, 11f * density)

        val dx = x - downX
        val dy = y - downY
        val upDist = downY - y

        // Reject purely horizontal drags (e.g. bottom seekbars / sliders) and downward drags
        if ((abs(dx) > abs(dy) * 2.2f && (upDist < slop * 0.75f || abs(dx) > slop * 1.6f)) ||
            dy > slop * 1.5f
        ) {
            resetTrackingState()
            trackingState = TrackingState.IGNORED
            return
        }

        // Trigger upward gesture once upward travel crosses slop (allowing gentle diagonal arcs)
        if (upDist >= slop && abs(dx) <= upDist * 2.2f) {
            if (trackingState == TrackingState.TRACKING_OCCLUDED_KEYGUARD) {
                pilferPointersSafely()
                BB10SystemUiBridge.sendKeyEvent(KeyEvent.KEYCODE_HOME, Display.DEFAULT_DISPLAY)
                trackingState = TrackingState.CONSUMED_OCCLUDED_KEYGUARD
                return
            }

            // Re-verify Home resumed state AND top task type right before pilfering so even a touch
            // <20ms after returning Home (before windowFocusChanged IPC arrives) NEVER pilfers Home!
            val host = BB10QuickstepHostRegistry.activeHost
            if (transitionController.isTransitionRunning ||
                (host != null && host.isHomeResumed()) ||
                isTopRunningTaskHome()
            ) {
                if (!transitionController.isTransitionRunning) {
                    host?.ensureHomeInteractiveIfIdle()
                }
                resetTrackingState()
                trackingState = TrackingState.IGNORED
                return
            }

            if (!pilferPointersSafely()) {
                resetTrackingState()
                trackingState = TrackingState.IGNORED
                return
            }

            val started = transitionController.startGesture(
                downX = downX,
                downY = downY,
                currentX = x,
                currentY = y,
                downEventTimeMs = ev.downTime,
                logicalWidth = downLogicalW,
                logicalHeight = downLogicalH,
                rotation = downRotation,
            )
            if (started) {
                trackingState = TrackingState.PILFERED_TRANSITION
            } else {
                resetTrackingState()
                trackingState = TrackingState.IGNORED
            }
        }
    }

    private fun handleActionPointerUp(ev: MotionEvent) {
        if (trackingState != TrackingState.TRACKING_APP_EDGE &&
            trackingState != TrackingState.TRACKING_OCCLUDED_KEYGUARD &&
            trackingState != TrackingState.PILFERED_TRANSITION
        ) {
            return
        }
        val upIndex = ev.actionIndex
        if (ev.getPointerId(upIndex) != activePointerId) return

        val newIndex = if (upIndex == 0) 1 else 0
        if (newIndex >= ev.pointerCount) return

        mapPointerToDownRotation(ev.getX(newIndex), ev.getY(newIndex), mappedPoint)
        val newX = mappedPoint[0]
        val newY = mappedPoint[1]
        val shiftX = newX - lastX
        val shiftY = newY - lastY

        downX += shiftX
        downY += shiftY
        lastX = newX
        lastY = newY
        activePointerId = ev.getPointerId(newIndex)

        if (trackingState == TrackingState.PILFERED_TRANSITION) {
            transitionController.onPointerShift(shiftX, shiftY)
        }
    }

    private fun handleActionUp(ev: MotionEvent, cancelled: Boolean) {
        if (trackingState == TrackingState.PILFERED_TRANSITION) {
            val idx = ev.findPointerIndex(activePointerId)
            if (idx >= 0 && !cancelled) {
                addMovementInDownRotation(ev)
                mapPointerToDownRotation(ev.getX(idx), ev.getY(idx), mappedPoint)
                lastX = mappedPoint[0]
                lastY = mappedPoint[1]
                transitionController.onTouchMove(lastX, lastY)
            }
            velocityTracker?.computeCurrentVelocity(1000)
            val vx = if (cancelled) 0f else (velocityTracker?.getXVelocity(activePointerId) ?: 0f)
            val vy = if (cancelled) 0f else (velocityTracker?.getYVelocity(activePointerId) ?: 0f)
            transitionController.onTouchUp(vxPxPerSec = vx, vyPxPerSec = vy, cancelled = cancelled)
        }
        resetTrackingState()
    }

    private fun isGestureBlockedBySysUi(flags: Long): Boolean {
        if ((flags and HARD_BLOCKING_SYSUI_MASK) != 0L) {
            return true
        }
        val keyguardShowing =
            (flags and QuickStepContract.SYSUI_STATE_STATUS_BAR_KEYGUARD_SHOWING) != 0L
        val keyguardOccluded =
            (flags and QuickStepContract.SYSUI_STATE_STATUS_BAR_KEYGUARD_SHOWING_OCCLUDED) != 0L
        return keyguardShowing && !keyguardOccluded
    }

    private fun isTopRunningTaskHome(): Boolean {
        return try {
            val tasks = atm.getTasks(4, false, false, Display.DEFAULT_DISPLAY)
            val topTask = tasks.firstOrNull { task ->
                task.topActivityType != WindowConfiguration.ACTIVITY_TYPE_RECENTS || task.isVisible
            } ?: tasks.firstOrNull()
            if (topTask == null) {
                false
            } else if (topTask.topActivityType == WindowConfiguration.ACTIVITY_TYPE_HOME) {
                true
            } else {
                val cn = topTask.topActivity
                    ?: topTask.realActivity
                    ?: topTask.baseIntent?.component
                cn?.packageName == appContext.packageName &&
                    cn.className == LAUNCHER_ACTIVITY_CLASS_NAME
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun refreshDisplayGeometry(): Boolean {
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
        return display.getDisplayInfo(displayInfo) &&
            displayInfo.logicalWidth > 0 &&
            displayInfo.logicalHeight > 0
    }

    private fun computeBottomEdgeZoneHeightPx(density: Float): Int {
        val res = appContext.resources
        val gestureResId = res.getIdentifier("navigation_bar_gesture_height", "dimen", "android")
        val frameResId = res.getIdentifier("navigation_bar_frame_height", "dimen", "android")
        val sysGestureHeight = when {
            gestureResId != 0 -> res.getDimensionPixelSize(gestureResId)
            frameResId != 0 -> res.getDimensionPixelSize(frameResId)
            else -> 0
        }
        // Matches BB10HomeFlowController's >= 52dp bottom bezel height + comfortable Y tolerance
        val minBb10BezelPx = (54f * density).roundToInt()
        return max(sysGestureHeight, minBb10BezelPx)
    }

    /**
     * Maps pointer coordinates `(x, y)` from the display's current rotation back into the logical
     * coordinate space `[0..downLogicalW] x [0..downLogicalH]` captured at `ACTION_DOWN`, ensuring
     * `0 / 90 / 180 / 270` rotations and mid-gesture display flips never invert swipe deltas.
     */
    private fun mapPointerToDownRotation(rawX: Float, rawY: Float, out: FloatArray) {
        val curRotation = if (refreshDisplayGeometry()) displayInfo.rotation else downRotation
        val delta = ((downRotation - curRotation) % 4 + 4) % 4
        if (delta == 0) {
            out[0] = rawX
            out[1] = rawY
            return
        }
        val curW = displayInfo.logicalWidth.toFloat().coerceAtLeast(1f)
        val curH = displayInfo.logicalHeight.toFloat().coerceAtLeast(1f)
        when (delta) {
            1 -> {
                // Current -> Down is 90 deg CCW (postRotate(270) + translate(0, curW))
                out[0] = rawY
                out[1] = curW - rawX
            }
            2 -> {
                out[0] = curW - rawX
                out[1] = curH - rawY
            }
            3 -> {
                // Current -> Down is 270 deg CCW / 90 deg CW (postRotate(90) + translate(curH, 0))
                out[0] = curH - rawY
                out[1] = rawX
            }
            else -> {
                out[0] = rawX
                out[1] = rawY
            }
        }
    }

    private fun addMovementInDownRotation(ev: MotionEvent) {
        val vt = velocityTracker ?: return
        val curRotation = if (refreshDisplayGeometry()) displayInfo.rotation else downRotation
        val delta = ((downRotation - curRotation) % 4 + 4) % 4
        if (delta == 0) {
            vt.addMovement(ev)
            return
        }
        val copy = MotionEvent.obtain(ev)
        try {
            val curW = displayInfo.logicalWidth.toFloat().coerceAtLeast(1f)
            val curH = displayInfo.logicalHeight.toFloat().coerceAtLeast(1f)
            tmpMotionMatrix.reset()
            when (delta) {
                1 -> {
                    tmpMotionMatrix.postRotate(270f)
                    tmpMotionMatrix.postTranslate(0f, curW)
                }
                2 -> {
                    tmpMotionMatrix.postRotate(180f)
                    tmpMotionMatrix.postTranslate(curW, curH)
                }
                3 -> {
                    tmpMotionMatrix.postRotate(90f)
                    tmpMotionMatrix.postTranslate(curH, 0f)
                }
            }
            copy.applyTransform(tmpMotionMatrix)
            vt.addMovement(copy)
        } finally {
            copy.recycle()
        }
    }

    private fun pilferPointersSafely(): Boolean {
        val monitor = inputMonitor ?: return false
        return try {
            monitor.pilferPointers()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "pilferPointers() failed", t)
            false
        }
    }

    private fun obtainVelocityTracker(ev: MotionEvent) {
        recycleVelocityTracker()
        velocityTracker = android.view.VelocityTracker.obtain().also {
            it.addMovement(ev)
        }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun resetTrackingState() {
        recycleVelocityTracker()
        trackingState = TrackingState.IDLE
        activePointerId = MotionEvent.INVALID_POINTER_ID
    }

    companion object {
        private const val TAG = "BB10GestureInputMonitor"
        private const val MONITOR_NAME = "bb10-swipe-up"
        private const val LAUNCHER_ACTIVITY_CLASS_NAME = "org.p26.bb10launcher.LauncherActivity"

        private const val HARD_BLOCKING_SYSUI_MASK: Long =
            QuickStepContract.SYSUI_STATE_NOTIFICATION_PANEL_EXPANDED or
                QuickStepContract.SYSUI_STATE_QUICK_SETTINGS_EXPANDED or
                QuickStepContract.SYSUI_STATE_BOUNCER_SHOWING or
                QuickStepContract.SYSUI_STATE_SCREEN_PINNING or
                QuickStepContract.SYSUI_STATE_HOME_DISABLED or
                QuickStepContract.SYSUI_STATE_BUBBLES_EXPANDED or
                QuickStepContract.SYSUI_STATE_DEVICE_DOZING
    }
}
