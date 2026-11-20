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
 *    - Hub stays anchored underneath with gentle parallax (18% travel), clipped strictly to the
 *      revealed left strip `[0 .. seamX]` so it never bleeds behind the transparent wallpaper of
 *      Home/Active Frames.
 *    - As Home peels away rightward, Hub smoothly brightens out of a subtle depth veil while
 *      Home's left edge casts a crisp vertical shadow onto Hub.
 *    - Active Frames (Page 1) glides rightward cleanly with subtle elevation feel.
 *
 * 2. **Home (Page 1) <-> App Grid (Page 2..N)**:
 *    - Standard 1:1 horizontal side-by-side slide across the shared wallpaper plane.
 */
class BB10FlowPageTransformer : ViewPager2.PageTransformer {

    private val clipRect = Rect()

    override fun transformPage(page: View, position: Float) {
        val width = page.width
        val height = page.height
        if (width <= 0 || height <= 0) return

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
                hub.alpha = 0f
                hub.translationX = 0f
                hub.translationZ = 0f
                hub.clipBounds = null
                hub.setRevealOverlay(0f, -1f)
            }
            position < 0f -> {
                // Uncovering Hub as Home peels rightward: position moves -1f -> 0f
                val reveal = (1f + position).coerceIn(0f, 1f)
                hub.alpha = 1f
                hub.translationZ = 0f

                // Anchor Hub underneath with subtle BB10 parallax (travels only 18% of width)
                hub.translationX = -position * width * (1f - HUB_PARALLAX_RATIO)

                // Exact peel seam in Hub's local coordinates so Hub never shows through
                // Active Frames' transparent wallpaper region on the right side
                val seamViewportX = reveal * width
                val hubVisualLeft = position * width * HUB_PARALLAX_RATIO
                val localSeamX = (seamViewportX - hubVisualLeft).coerceIn(0f, width.toFloat())

                clipRect.set(0, 0, localSeamX.roundToInt(), height)
                hub.clipBounds = clipRect
                hub.setRevealOverlay(reveal, localSeamX)
            }
            else -> {
                // Fully settled on Hub (position == 0f)
                hub.alpha = 1f
                hub.translationX = 0f
                hub.translationZ = 0f
                hub.clipBounds = null
                hub.setRevealOverlay(1f, -1f)
            }
        }
    }

    private fun transformActiveFramesPage(home: ActiveFramesPageView, position: Float) {
        home.clipBounds = null
        home.translationX = 0f
        if (position > 0f && position < 1f) {
            // Peeling rightward to uncover Hub: elevate cleanly above Hub
            home.translationZ = 16f
            home.alpha = (1f - position * 0.15f).coerceIn(0f, 1f)
        } else {
            // Standard horizontal slide between Home and App Grid pages
            home.translationZ = 0f
            home.alpha = 1f
        }
    }

    private fun resetStandardPage(page: View) {
        page.clipBounds = null
        page.translationX = 0f
        page.translationZ = 0f
        page.alpha = 1f
    }

    companion object {
        private const val HUB_PARALLAX_RATIO = 0.18f
    }
}
