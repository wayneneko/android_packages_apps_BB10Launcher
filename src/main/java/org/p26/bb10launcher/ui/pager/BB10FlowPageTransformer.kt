/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.pager

import android.graphics.Rect
import android.view.View
import androidx.viewpager2.widget.ViewPager2
import org.p26.bb10launcher.ui.activeframes.ActiveFramesPageView
import org.p26.bb10launcher.ui.hub.HubPageView
import kotlin.math.roundToInt

/**
 * Implements BlackBerry 10's iconic asymmetric horizontal transition physics:
 *
 * 1. **Home (Page 1) <-> Hub (Page 0)**: Layered "Curtain / Peel Reveal" (BlackBerry Flow):
 *    - Hub stays anchored underneath at exact integer viewport `x = 0`, clipped strictly to the
 *      revealed left strip `[0 .. localSeamPx]` so `counterShiftPx + localSeamPx == width` holds
 *      with zero IEEE-754 float subpixel drift or 1px seam bleed against Home/Active Frames.
 *    - As Home peels away rightward, Hub smoothly brightens out of a subtle depth veil while
 *      Home's left edge casts a crisp vertical shadow onto Hub.
 *
 * 2. **Home (Page 1) <-> App Grid (Page 2..N)**:
 *    - Standard 1:1 horizontal side-by-side slide across the shared wallpaper plane with zero
 *      scale/alpha/subpixel mutation.
 */
class BB10FlowPageTransformer : ViewPager2.PageTransformer {

    private val clipRect = Rect()

    override fun transformPage(page: View, position: Float) {
        val width = page.width
        val height = page.height
        if (width <= 0 || height <= 0) {
            if (page is HubPageView && position <= -0.999f) {
                if (page.alpha != 0f) page.alpha = 0f
                if (page.translationX != 0f) page.translationX = 0f
                if (page.clipBounds != null) page.clipBounds = null
            } else {
                resetStandardPage(page)
            }
            return
        }

        when (page) {
            is HubPageView -> transformHubPage(page, position, width, height)
            is ActiveFramesPageView -> transformActiveFramesPage(page, position)
            else -> resetStandardPage(page)
        }
    }

    private fun transformHubPage(hub: HubPageView, position: Float, width: Int, height: Int) {
        when {
            position <= -0.999f -> {
                // Fully covered by Home (or user is on App Grid pages): stay completely hidden
                if (hub.alpha != 0f) hub.alpha = 0f
                if (hub.translationX != 0f) hub.translationX = 0f
                if (hub.translationZ != 0f) hub.translationZ = 0f
                if (hub.clipBounds != null) hub.clipBounds = null
                hub.setRevealOverlay(0f, -1f)
            }
            position < 0f -> {
                // Uncovering Hub as Home peels rightward: position moves -1f -> 0f
                val counterShiftPx = (-position * width).roundToInt().coerceIn(0, width)
                val localSeamPx = (width - counterShiftPx).coerceIn(0, width)
                if (localSeamPx <= 0) {
                    if (hub.alpha != 0f) hub.alpha = 0f
                    if (hub.translationX != 0f) hub.translationX = 0f
                    if (hub.translationZ != 0f) hub.translationZ = 0f
                    if (hub.clipBounds != null) hub.clipBounds = null
                    hub.setRevealOverlay(0f, -1f)
                    return
                }
                val reveal = (1f + position).coerceIn(0f, 1f)
                if (hub.alpha != 1f) hub.alpha = 1f
                if (hub.translationZ != 0f) hub.translationZ = 0f

                // Counteract RecyclerView's integer scroll offset by exact integer pixels so Hub
                // stays pixel-locked at viewport X = 0 with zero subpixel resampling jitter.
                val targetTx = counterShiftPx.toFloat()
                if (hub.translationX != targetTx) {
                    hub.translationX = targetTx
                }

                // Exact integer peel seam matching ActiveFramesPageView's left edge (width - counterShiftPx)
                clipRect.set(0, 0, localSeamPx, height)
                hub.clipBounds = clipRect
                hub.setRevealOverlay(reveal, localSeamPx.toFloat())
            }
            else -> {
                // Fully settled on Hub (position == 0f)
                if (hub.alpha != 1f) hub.alpha = 1f
                if (hub.translationX != 0f) hub.translationX = 0f
                if (hub.translationZ != 0f) hub.translationZ = 0f
                if (hub.clipBounds != null) hub.clipBounds = null
                hub.setRevealOverlay(1f, -1f)
            }
        }
    }

    private fun transformActiveFramesPage(home: ActiveFramesPageView, position: Float) {
        if (home.clipBounds != null) home.clipBounds = null
        if (home.translationX != 0f) home.translationX = 0f
        if (home.scaleX != 1f) home.scaleX = 1f
        if (home.scaleY != 1f) home.scaleY = 1f
        if (home.alpha != 1f) home.alpha = 1f
        // Elevate Home cleanly above stationary Hub ONLY while actively peeling over Hub
        val targetTz = if (position > 0f && position < 1f) 16f else 0f
        if (home.translationZ != targetTz) {
            home.translationZ = targetTz
        }
    }

    private fun resetStandardPage(page: View) {
        if (page.clipBounds != null) page.clipBounds = null
        if (page.translationX != 0f) page.translationX = 0f
        if (page.translationZ != 0f) page.translationZ = 0f
        if (page.scaleX != 1f) page.scaleX = 1f
        if (page.scaleY != 1f) page.scaleY = 1f
        if (page.alpha != 1f) page.alpha = 1f
    }
}
