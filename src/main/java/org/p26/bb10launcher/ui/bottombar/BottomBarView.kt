/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.bottombar

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Process
import android.provider.MediaStore
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.ui.pager.BB10PageIndicatorView
import org.p26.bb10launcher.util.IconLoader
import org.p26.bb10launcher.util.SystemActions
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Iconic BB10 10.3 bottom dock bar:
 *   [Phone (left)]   [Envelope / Home / • • ○ indicator]   [Camera (right)]
 *
 * Verified against `20261121_165250.mp4`:
 * - Idle: 100% transparent over live wallpaper; Phone & Camera visible (no notification badges).
 * - Active Indicator Scrub: Phone & Camera fade out, and a full-width solid pure-black dock strip
 *   (`#FF000000`) appears behind the indicator row across ALL pages (App Grid, Active Frames, Hub).
 * - Empty gaps between Phone/Camera and the centered indicator cluster consume horizontal touches
 *   so dragging in the blank gaps never triggers page swipes, while upward drags cleanly yield to
 *   bottom-bezel Peek/Flow (`BB10HomeFlowController`).
 */
class BottomBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val leftContainer: View
    private val rightContainer: View
    val leftButton: ImageButton
    val rightButton: ImageButton
    val pageIndicator: BB10PageIndicatorView

    private var latestAllApps: List<AppEntry> = emptyList()

    var hasBoundShortcuts: Boolean = false
        private set

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val decelerate = DecelerateInterpolator()
    private var scrubActive: Boolean = false
    private var scrubProgress: Float = 0f
    private var backdropAlpha: Int = 0
    private var scrubAnimator: ValueAnimator? = null

    private var blankDownX: Float = 0f
    private var blankDownY: Float = 0f
    private var consumingBlankZone: Boolean = false

    init {
        clipChildren = false
        clipToPadding = false
        LayoutInflater.from(context).inflate(R.layout.view_bottom_bar, this, true)
        leftContainer = findViewById(R.id.left_shortcut_container)
        rightContainer = findViewById(R.id.right_shortcut_container)
        leftButton = findViewById(R.id.btn_bottom_left)
        rightButton = findViewById(R.id.btn_bottom_right)
        pageIndicator = findViewById(R.id.page_indicator)
    }

    fun setScrubModeActive(scrubbing: Boolean, animate: Boolean = true) {
        val targetProgress = if (scrubbing) 1f else 0f
        val targetAlpha = 1f - targetProgress
        val targetBgAlpha = if (scrubbing) 255 else 0
        val targetClickable = !scrubbing

        leftContainer.visibility = View.VISIBLE
        rightContainer.visibility = View.VISIBLE
        leftButton.visibility = View.VISIBLE
        rightButton.visibility = View.VISIBLE
        leftButton.isEnabled = true
        rightButton.isEnabled = true
        leftButton.isClickable = targetClickable
        rightButton.isClickable = targetClickable

        val alreadyAtTarget = scrubActive == scrubbing &&
            scrubAnimator?.isRunning != true &&
            abs(scrubProgress - targetProgress) < 0.005f &&
            abs(leftContainer.alpha - targetAlpha) < 0.005f &&
            abs(rightContainer.alpha - targetAlpha) < 0.005f &&
            backdropAlpha == targetBgAlpha
        if (alreadyAtTarget) return

        scrubActive = scrubbing
        leftContainer.animate().cancel()
        rightContainer.animate().cancel()
        scrubAnimator?.cancel()
        scrubAnimator = null

        if (!animate || abs(scrubProgress - targetProgress) < 0.005f) {
            applyScrubProgress(targetProgress)
            return
        }

        val startProgress = scrubProgress
        val duration = if (scrubbing) 120L else 150L
        scrubAnimator = ValueAnimator.ofFloat(startProgress, targetProgress).apply {
            this.duration = duration
            interpolator = decelerate
            addUpdateListener { anim ->
                applyScrubProgress(anim.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (scrubAnimator === animation) {
                        scrubAnimator = null
                    }
                    if (!cancelled) {
                        applyScrubProgress(targetProgress)
                    }
                }
            })
            start()
        }
    }

    /**
     * Deterministically restores [BottomBarView], both left/right shortcut containers, and the
     * center [BB10PageIndicatorView] to their idle visible, opaque, untransformed, interactive
     * state whenever Indicator Scrub is not active.
     */
    fun ensureIdleState(snapOngoingExitAnimation: Boolean = true) {
        if (scrubActive || pageIndicator.isScrubActive) return
        consumingBlankZone = false
        leftContainer.animate().cancel()
        rightContainer.animate().cancel()

        leftContainer.visibility = View.VISIBLE
        leftContainer.translationX = 0f
        leftContainer.translationY = 0f
        leftContainer.scaleX = 1f
        leftContainer.scaleY = 1f

        rightContainer.visibility = View.VISIBLE
        rightContainer.translationX = 0f
        rightContainer.translationY = 0f
        rightContainer.scaleX = 1f
        rightContainer.scaleY = 1f

        leftButton.visibility = View.VISIBLE
        leftButton.alpha = 1f
        leftButton.isEnabled = true
        leftButton.isClickable = true
        if (leftButton.drawable == null) {
            leftButton.setImageDrawable(ContextCompat.getDrawable(context, R.drawable.ic_bb10_phone)?.mutate())
        }

        rightButton.visibility = View.VISIBLE
        rightButton.alpha = 1f
        rightButton.isEnabled = true
        rightButton.isClickable = true
        if (rightButton.drawable == null) {
            rightButton.setImageDrawable(ContextCompat.getDrawable(context, R.drawable.ic_bb10_camera)?.mutate())
        }

        pageIndicator.visibility = View.VISIBLE
        pageIndicator.alpha = 1f
        pageIndicator.translationX = 0f
        pageIndicator.translationY = 0f

        val exitAnimRunning = scrubAnimator?.isRunning == true
        if (snapOngoingExitAnimation || !exitAnimRunning) {
            scrubAnimator?.cancel()
            scrubAnimator = null
            applyScrubProgress(0f)
        }
    }

    private fun applyScrubProgress(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        scrubProgress = p
        val shortcutAlpha = (1f - p).coerceIn(0f, 1f)
        leftContainer.alpha = shortcutAlpha
        rightContainer.alpha = shortcutAlpha
        applyBackdropAlpha((p * 255f).roundToInt())
    }

    private fun applyBackdropAlpha(alphaInt: Int) {
        val clamped = alphaInt.coerceIn(0, 255)
        if (clamped == backdropAlpha) {
            if (clamped == 0 && background != null) {
                background = null
            }
            return
        }
        backdropAlpha = clamped
        if (clamped == 0) {
            background = null
        } else {
            setBackgroundColor(Color.argb(clamped, 0, 0, 0))
        }
    }

    fun bindShortcuts(
        prefs: LauncherPrefs,
        allApps: List<AppEntry>,
        iconLoader: IconLoader,
        onLaunchApp: ((AppEntry, ImageButton) -> Unit)? = null,
    ) {
        latestAllApps = allApps

        val leftCustomSpec = prefs.leftShortcutComponent
        val rightCustomSpec = prefs.rightShortcutComponent

        bindCornerButton(
            button = leftButton,
            customShortcut = leftCustomSpec,
            defaultIconRes = R.drawable.ic_bb10_phone,
            defaultContentDescRes = R.string.cd_phone_shortcut,
            allApps = allApps,
            iconLoader = iconLoader,
        ) {
            SystemActions.hapticClick(leftButton)
            val currentApps = latestAllApps
            val custom = prefs.leftShortcutComponent
            val entry = SystemActions.resolveShortcutEntry(custom, currentApps)
                ?: if (custom.isNullOrBlank()) {
                    SystemActions.resolveDefaultIntentEntry(context, Intent(Intent.ACTION_DIAL), currentApps)
                } else {
                    null
                }
            if (entry != null && onLaunchApp != null) {
                onLaunchApp(entry, leftButton)
            } else {
                SystemActions.launchDefaultPhone(context, custom, currentApps, leftButton)
            }
        }

        bindCornerButton(
            button = rightButton,
            customShortcut = rightCustomSpec,
            defaultIconRes = R.drawable.ic_bb10_camera,
            defaultContentDescRes = R.string.cd_camera_shortcut,
            allApps = allApps,
            iconLoader = iconLoader,
        ) {
            SystemActions.hapticClick(rightButton)
            val currentApps = latestAllApps
            val custom = prefs.rightShortcutComponent
            val entry = SystemActions.resolveShortcutEntry(custom, currentApps)
                ?: if (custom.isNullOrBlank()) {
                    SystemActions.resolveDefaultIntentEntry(
                        context,
                        Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                        currentApps,
                    )
                } else {
                    null
                }
            if (entry != null && onLaunchApp != null) {
                onLaunchApp(entry, rightButton)
            } else {
                SystemActions.launchDefaultCamera(context, custom, currentApps, rightButton)
            }
        }

        hasBoundShortcuts = true
    }

    private fun bindCornerButton(
        button: ImageButton,
        customShortcut: String?,
        defaultIconRes: Int,
        defaultContentDescRes: Int,
        allApps: List<AppEntry>,
        iconLoader: IconLoader,
        onClick: () -> Unit,
    ) {
        val customEntry = SystemActions.resolveShortcutEntry(customShortcut, allApps)

        if (customEntry != null) {
            val pad = (6 * resources.displayMetrics.density).toInt()
            button.setPadding(pad, pad, pad, pad)
            button.setImageBitmap(iconLoader.getAppIcon(customEntry))
            button.contentDescription = customEntry.label
        } else {
            val fallbackCn = customShortcut?.takeIf { it.isNotBlank() }
                ?.let { ComponentName.unflattenFromString(it.substringBefore('#')) }
            val fallbackAppInfo = fallbackCn?.let { cn ->
                try {
                    context.packageManager.getApplicationInfo(cn.packageName, 0).takeIf { it.enabled }
                } catch (_: Exception) {
                    null
                }
            }
            if (fallbackCn != null && fallbackAppInfo != null) {
                val pad = (6 * resources.displayMetrics.density).toInt()
                button.setPadding(pad, pad, pad, pad)
                button.setImageBitmap(
                    iconLoader.getPackageIcon(fallbackCn.packageName, Process.myUserHandle().identifier),
                )
                val appLabel = try {
                    context.packageManager.getApplicationLabel(fallbackAppInfo).toString()
                        .takeIf { it.isNotBlank() }
                } catch (_: Exception) {
                    null
                }
                button.contentDescription = appLabel ?: context.getString(defaultContentDescRes)
            } else {
                val pad = (7 * resources.displayMetrics.density).toInt()
                button.setPadding(pad, pad, pad, pad)
                button.setImageDrawable(ContextCompat.getDrawable(context, defaultIconRes)?.mutate())
                button.contentDescription = context.getString(defaultContentDescRes)
            }
        }
        button.visibility = View.VISIBLE
        button.isEnabled = true
        button.setOnClickListener { onClick() }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (alpha > 0.05f && visibility == VISIBLE && event.y >= 0f && event.y <= height.toFloat()) {
                    blankDownX = event.x
                    blankDownY = event.y
                    consumingBlankZone = true
                    return true
                }
                consumingBlankZone = false
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (consumingBlankZone) {
                    val dy = event.y - blankDownY
                    val dx = event.x - blankDownX
                    // Yield upward drags cleanly to BB10HomeFlowController (including gentle thumb
                    // diagonals); swallow horizontal drags so blank gaps NEVER trigger page swipes.
                    if (-dy > touchSlop * 0.80f && -dy >= abs(dx) * 0.85f) {
                        consumingBlankZone = false
                        return false
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (consumingBlankZone) {
                    consumingBlankZone = false
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        scrubAnimator?.cancel()
        scrubAnimator = null
        leftContainer.animate().cancel()
        rightContainer.animate().cancel()
        scrubActive = false
        consumingBlankZone = false
        applyScrubProgress(0f)
        leftButton.isClickable = true
        rightButton.isClickable = true
        super.onDetachedFromWindow()
    }
}
