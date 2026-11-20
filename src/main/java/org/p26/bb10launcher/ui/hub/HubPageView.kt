/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R

/**
 * Page 0 (left of Active Frames): Native BlackBerry Hub surface.
 *
 * Renders the BB10 Flow reveal effects (subtle depth dimming veil + crisp drop shadow cast
 * leftward by the peeling Home sheet onto Hub as Home slides away to the right).
 */
class HubPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    private val d = resources.displayMetrics.density
    private val header: LinearLayout
    private val body: LinearLayout

    // BB10 Flow curtain-reveal overlay state (driven by BB10FlowPageTransformer)
    private var revealProgress: Float = 1f
    private var seamLocalX: Float = -1f
    private val shadowWidthPx = 22f * d
    private var cachedShadowSeamX = Float.NaN

    private val dimVeilPaint = Paint().apply {
        color = 0xFF000000.toInt()
        style = Paint.Style.FILL
    }

    private val seamShadowPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_bg))

        // BB10 Hub top bar (extends behind status bar via top inset padding)
        header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_header_bg))
            setPadding((16 * d).toInt(), (14 * d).toInt(), (16 * d).toInt(), (14 * d).toInt())
        }

        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_hub_large)
            layoutParams = LayoutParams((26 * d).toInt(), (26 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        }

        val title = TextView(context).apply {
            text = context.getString(R.string.page_hub_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            textSize = 18f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        header.addView(icon)
        header.addView(title)
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Crisp BB10 cerulean accent hairline under header
        val accentLine = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_accent))
        }
        addView(accentLine, LayoutParams(LayoutParams.MATCH_PARENT, (2 * d).toInt()))

        // Body placeholder for Phase 3 unified Hub timeline
        body = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding((28 * d).toInt(), (24 * d).toInt(), (28 * d).toInt(), (24 * d).toInt())
        }

        val hint = TextView(context).apply {
            text = context.getString(R.string.page_hub_phase_hint)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            textSize = 14f
            gravity = Gravity.CENTER
            setLineSpacing(4f * d, 1f)
        }
        body.addView(hint)
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        val basePadH = (16 * d).toInt()
        val basePadV = (14 * d).toInt()
        header.setPadding(basePadH, topInset + basePadV, basePadH, basePadV)
        body.setPadding((28 * d).toInt(), (24 * d).toInt(), (28 * d).toInt(), (24 * d).toInt() + bottomInset)
    }

    /**
     * Updates the BB10 Flow reveal curtain state:
     * @param progress 0f (covered under Home) -> 1f (fully open Hub)
     * @param localSeamX X coordinate in this view's local space where the peeling Home sheet edge sits
     */
    fun setRevealOverlay(progress: Float, localSeamX: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        if (clamped != revealProgress || localSeamX != seamLocalX) {
            revealProgress = clamped
            seamLocalX = localSeamX
            invalidate()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)

        if (revealProgress < 0.999f && revealProgress > 0.001f) {
            // Subtle depth veil that lifts cleanly as the upper Home sheet slides away
            val dimAlpha = ((1f - revealProgress) * 0.22f * 255f).toInt().coerceIn(0, 255)
            if (dimAlpha > 0) {
                dimVeilPaint.alpha = dimAlpha
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimVeilPaint)
            }

            // Crisp leftward drop shadow cast by the elevated Home sheet onto Hub along the peel seam
            if (seamLocalX > 0f) {
                val right = seamLocalX
                val left = right - shadowWidthPx
                if (cachedShadowSeamX != right) {
                    cachedShadowSeamX = right
                    seamShadowPaint.shader = LinearGradient(
                        left,
                        0f,
                        right,
                        0f,
                        intArrayOf(0x00000000, 0x26000000, 0x70000000),
                        floatArrayOf(0f, 0.65f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawRect(left, 0f, right, height.toFloat(), seamShadowPaint)
            }
        }
    }
}
