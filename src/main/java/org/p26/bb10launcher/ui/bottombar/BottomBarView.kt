/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.bottombar

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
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
 * - Idle: 100% transparent over live wallpaper; Phone & Camera visible.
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

    val leftButton: ImageButton
    val rightButton: ImageButton
    val pageIndicator: BB10PageIndicatorView

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val decelerate = DecelerateInterpolator()
    private var scrubActive: Boolean = false
    private var backdropAlpha: Int = 0
    private var backdropAnimator: ValueAnimator? = null

    private var blankDownX: Float = 0f
    private var blankDownY: Float = 0f
    private var consumingBlankZone: Boolean = false

    init {
        clipChildren = false
        clipToPadding = false
        LayoutInflater.from(context).inflate(R.layout.view_bottom_bar, this, true)
        leftButton = findViewById(R.id.btn_bottom_left)
        rightButton = findViewById(R.id.btn_bottom_right)
        pageIndicator = findViewById(R.id.page_indicator)
    }

    fun setScrubModeActive(scrubbing: Boolean, animate: Boolean = true) {
        if (scrubActive == scrubbing && animate) return
        scrubActive = scrubbing
        leftButton.animate().cancel()
        rightButton.animate().cancel()
        leftButton.isClickable = !scrubbing
        rightButton.isClickable = !scrubbing
        val targetAlpha = if (scrubbing) 0f else 1f
        val targetBgAlpha = if (scrubbing) 255 else 0

        if (!animate) {
            leftButton.alpha = targetAlpha
            rightButton.alpha = targetAlpha
            backdropAnimator?.cancel()
            applyBackdropAlpha(targetBgAlpha)
            return
        }

        val duration = if (scrubbing) 120L else 150L
        leftButton.animate().alpha(targetAlpha).setDuration(duration).start()
        rightButton.animate().alpha(targetAlpha).setDuration(duration).start()

        backdropAnimator?.cancel()
        backdropAnimator = ValueAnimator.ofInt(backdropAlpha, targetBgAlpha).apply {
            this.duration = duration
            interpolator = decelerate
            addUpdateListener { anim ->
                applyBackdropAlpha(anim.animatedValue as Int)
            }
            start()
        }
    }

    private fun applyBackdropAlpha(alphaInt: Int) {
        val clamped = alphaInt.coerceIn(0, 255)
        if (clamped == backdropAlpha) return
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
    ) {
        bindCornerButton(
            button = leftButton,
            customShortcut = prefs.leftShortcutComponent,
            defaultIconRes = R.drawable.ic_bb10_phone,
            allApps = allApps,
            iconLoader = iconLoader,
        ) {
            SystemActions.hapticClick(leftButton)
            SystemActions.launchDefaultPhone(context, prefs.leftShortcutComponent, allApps, leftButton)
        }

        bindCornerButton(
            button = rightButton,
            customShortcut = prefs.rightShortcutComponent,
            defaultIconRes = R.drawable.ic_bb10_camera,
            allApps = allApps,
            iconLoader = iconLoader,
        ) {
            SystemActions.hapticClick(rightButton)
            SystemActions.launchDefaultCamera(context, prefs.rightShortcutComponent, allApps, rightButton)
        }
    }

    private fun bindCornerButton(
        button: ImageButton,
        customShortcut: String?,
        defaultIconRes: Int,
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
            val pad = (7 * resources.displayMetrics.density).toInt()
            button.setPadding(pad, pad, pad, pad)
            button.setImageDrawable(ContextCompat.getDrawable(context, defaultIconRes))
        }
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
        backdropAnimator?.cancel()
        super.onDetachedFromWindow()
    }
}
