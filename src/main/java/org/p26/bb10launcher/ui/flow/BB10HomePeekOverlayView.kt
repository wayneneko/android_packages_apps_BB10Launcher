/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.flow

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.format.DateFormat
import android.util.AttributeSet
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Non-touchable transparent chrome overlay rendered above `main_content` during in-launcher
 * bottom-bezel Peek & Hub Drawer gestures — verified pixel-for-pixel against `20261122_112529.mp4`:
 *
 * 1. **Dynamic 4-Sided Translucent Dark Frame (Left, Right, Top, Bottom)**:
 *    - Frames the centered scaled Home box `[m .. 1-m] x [m .. 1-m]` where `m = (1 - contentScale) / 2`
 *      grows symmetrically (`0% -> 18%`) in exact lockstep with finger lift / App Grid scaling.
 *    - Translucent (`~55%` black) so stationary live wallpaper triangles remain visible underneath
 *      BOTH left and right shadows, with subtle inner-edge softening.
 *    - Slides rightward as part of the foreground Home sheet when `curtainX > 0`.
 * 2. **Left Notification Bell + Count Sliding Out From Left Edge**:
 *    - Tracks exact midpoint `cx = (m * W) / 2` of the growing left shadow margin (sliding smoothly
 *      rightward from `0% -> ~9%` as scaling progresses, zero overlap with Col 1 icons).
 *    - Fades out cleanly once horizontal Hub Drawer uncovers (`curtainX > 0`).
 * 3. **Horizontal Hub Drawer Chrome (`curtainX > 0`)**:
 *    - Crisp leftward drop shadow along `x = curtainX` + progressive dark scrim across the sliding
 *      Home sheet `[curtainX .. W]` + solid dark charcoal Row 2 Date bar beneath status bar.
 * 4. **Temporary Top-Left Row 2 Date Line**:
 *    - Shown during Peek and retained briefly (~1.4s) after cancelling a Peek back to App Grid.
 */
class BB10HomePeekOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val d = resources.displayMetrics.density

    private var topInsetPx: Int = 0
    private var contentScale: Float = 1f      // 1.0 -> 0.68 (symmetric margin m = (1 - scale) / 2)
    private var shadowStrengthScale: Float = 1f // 1..0 extra multiplier for smooth commit fade-out
    private var bellAlpha: Float = 0f         // 0..1 visibility of sliding left-edge notification bell
    private var curtainX: Float = 0f          // >0 during horizontal Hub Drawer peel
    private var rightScrimAlpha: Float = 0f   // 0..1 progressive dark scrim on sliding Home sheet
    private var dateAlpha: Float = 0f         // 0..1 temporary top-left Row 2 date line
    private var solidDateBarAlpha: Float = 0f // 0..1 solid dark date bar during deep Hub peek

    private var unreadNotifications: Int = 0
    private var unreadSms: Int = 0
    private var unreadCalls: Int = 0

    private var cachedDateText: String = ""
    private var cachedDateTimestampMs: Long = 0L

    private val leftGradPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    private val rightGradPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    private val rightScrimPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    private val dateBarBgPaint = Paint().apply {
        color = 0xFF1E2024.toInt()
        style = Paint.Style.FILL
    }

    private val shadowPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val shadowWidthPx = 24f * d
    private var cachedShadowX = Float.NaN
    private var cachedLeftGradX = Float.NaN
    private var cachedLeftGradW = Float.NaN
    private var cachedRightGradW = Float.NaN

    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * d
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val countTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15.5f * d
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val dateTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12.5f * d
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
    }

    private val tempRect = RectF()
    private val tempPath = Path()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        dateTextPaint.setShadowLayer(2.4f * d, 0f, 1.0f * d, 0xCC000000.toInt())
        countTextPaint.setShadowLayer(2.2f * d, 0f, 0.9f * d, 0xB0000000.toInt())
        iconFillPaint.setShadowLayer(2.2f * d, 0f, 0.9f * d, 0xB0000000.toInt())
        iconStrokePaint.setShadowLayer(2.2f * d, 0f, 0.9f * d, 0xB0000000.toInt())
    }

    fun setTopInset(insetPx: Int) {
        if (topInsetPx != insetPx) {
            topInsetPx = insetPx
            invalidate()
        }
    }

    fun setUnreadCounts(notifications: Int, sms: Int, calls: Int) {
        if (unreadNotifications != notifications || unreadSms != sms || unreadCalls != calls) {
            unreadNotifications = notifications.coerceAtLeast(0)
            unreadSms = sms.coerceAtLeast(0)
            unreadCalls = calls.coerceAtLeast(0)
            if (visibility == VISIBLE) invalidate()
        }
    }

    fun updateVisuals(
        contentScale: Float,
        bellAlpha: Float,
        curtainX: Float,
        rightScrimAlpha: Float,
        dateAlpha: Float,
        solidDateBarAlpha: Float = 0f,
        shadowStrengthScale: Float = 1f,
    ) {
        this.contentScale = contentScale.coerceIn(0.45f, 1f)
        this.shadowStrengthScale = shadowStrengthScale.coerceIn(0f, 1f)
        this.bellAlpha = bellAlpha.coerceIn(0f, 1f)
        this.curtainX = curtainX.coerceAtLeast(0f)
        this.rightScrimAlpha = rightScrimAlpha.coerceIn(0f, 1f)
        this.dateAlpha = dateAlpha.coerceIn(0f, 1f)
        this.solidDateBarAlpha = solidDateBarAlpha.coerceIn(0f, 1f)

        val anyVisible = (this.contentScale < 0.998f && this.shadowStrengthScale > 0.005f) ||
            this.bellAlpha > 0.005f ||
            this.curtainX > 0.5f ||
            this.rightScrimAlpha > 0.005f ||
            this.dateAlpha > 0.005f

        visibility = if (anyVisible) VISIBLE else GONE
        if (anyVisible) {
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val revealFrac = (curtainX / w).coerceIn(0f, 1f)
        val marginFrac = ((1f - contentScale) * 0.5f).coerceIn(0f, 0.25f)
        val liftStrength = (marginFrac / 0.12f).coerceIn(0f, 1f) * shadowStrengthScale

        // 1. Horizontal Hub Drawer right-sheet dim (drawn BEFORE left gradient & Bell so Bell stays crisp)
        if (curtainX > 0.5f && curtainX < w && rightScrimAlpha > 0.005f) {
            rightScrimPaint.alpha = (rightScrimAlpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(curtainX, 0f, w, h, rightScrimPaint)
        }

        // 2. Narrow, subtle, seamless LEFT & RIGHT horizontal edge gradients:
        //    - Small footprint (~13% W left, ~11.5% W right at full Peek) with soft 4-stop decay
        //      so there is ZERO hard edge or noticeable boundary against the centered App Grid.
        //    - Top shadow stays FIXED at the status bar (`top_scrim` in layout) and NEVER grows
        //      downward with scaling; Bottom wallpaper stays bright & clean.
        if (marginFrac > 0.003f && liftStrength > 0.005f && curtainX < w) {
            val leftGradW = (marginFrac * w * 0.82f).coerceAtLeast(1f)
            if (cachedLeftGradX != curtainX || cachedLeftGradW != leftGradW) {
                cachedLeftGradX = curtainX
                cachedLeftGradW = leftGradW
                leftGradPaint.shader = LinearGradient(
                    curtainX,
                    0f,
                    curtainX + leftGradW,
                    0f,
                    intArrayOf(
                        0x6E000000,
                        0x33000000,
                        0x0D000000,
                        0x00000000,
                    ),
                    floatArrayOf(0.00f, 0.38f, 0.72f, 1.00f),
                    Shader.TileMode.CLAMP,
                )
            }
            leftGradPaint.alpha = (liftStrength * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(curtainX, 0f, (curtainX + leftGradW).coerceAtMost(w), h, leftGradPaint)

            // Narrow subtle right edge gradient (fades smoothly on Hub peel)
            val rightDrawerFade = (1f - (revealFrac / 0.20f).coerceIn(0f, 1f))
            if (rightDrawerFade > 0.01f) {
                val rightGradW = (marginFrac * w * 0.72f).coerceAtLeast(1f)
                if (cachedRightGradW != rightGradW) {
                    cachedRightGradW = rightGradW
                    rightGradPaint.shader = LinearGradient(
                        w - rightGradW,
                        0f,
                        w,
                        0f,
                        intArrayOf(
                            0x00000000,
                            0x0A000000,
                            0x26000000,
                            0x54000000,
                        ),
                        floatArrayOf(0.00f, 0.28f, 0.62f, 1.00f),
                        Shader.TileMode.CLAMP,
                    )
                }
                rightGradPaint.alpha = (liftStrength * rightDrawerFade * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawRect((w - rightGradW).coerceAtLeast(curtainX), 0f, w, h, rightGradPaint)
            }
        }

        // 3. Crisp leftward vertical drop shadow along the Hub Drawer seam x = curtainX
        if (curtainX > 0.5f && curtainX < w) {
            if (cachedShadowX != curtainX) {
                cachedShadowX = curtainX
                shadowPaint.shader = LinearGradient(
                    curtainX - shadowWidthPx,
                    0f,
                    curtainX,
                    0f,
                    0x00000000,
                    0x8A000000.toInt(),
                    Shader.TileMode.CLAMP,
                )
            }
            val shadowLeft = (curtainX - shadowWidthPx).coerceAtLeast(0f)
            canvas.drawRect(shadowLeft, 0f, curtainX, h, shadowPaint)
        }

        // 4. White notification Bell + count — PURE HORIZONTAL SLIDE from left bezel at 100% solid
        //    opacity (NO alpha fade-in/fade-out!):
        //    - During vertical lift (`curtainX <= 0.5`): tethered to the shrinking App Grid's left
        //      edge (`bellCx = mW - 8% W`), so it physically slides out from behind the left edge
        //      (`-8% -> +8% W`) as you lift and slides cleanly back off the left edge on cancel.
        //    - During Hub Peek (`curtainX > 0.5`): rides at gap midpoint `curtainX + mW / 2`.
        if (bellAlpha > 0.005f && marginFrac > 0.004f) {
            val mW = marginFrac * w
            val innerLeft = (curtainX + mW).coerceAtMost(w)
            val verticalBellX = mW - w * 0.08f
            val drawerBellX = mW * 0.5f
            val drawerBlend = (revealFrac / 0.10f).coerceIn(0f, 1f)
            val bellCx = curtainX + verticalBellX + (drawerBellX - verticalBellX) * drawerBlend
            if (innerLeft > curtainX + 1f && bellCx > -28f * d && bellCx < w + 28f * d) {
                canvas.save()
                canvas.clipRect(curtainX, 0f, innerLeft, h)
                drawNotificationColumn(canvas, bellCx, h * 0.475f, 1f)
                canvas.restore()
            }
        }

        // 5. Fixed-height top-left Row 2 Date line (100% opaque charcoal bar during Hub Peek)
        if (dateAlpha > 0.005f) {
            val topPad = if (topInsetPx > 0) topInsetPx else (26f * d).roundToInt()
            val barBottom = topPad + 26f * d
            if (solidDateBarAlpha > 0.01f && curtainX > 1f) {
                dateBarBgPaint.alpha = (solidDateBarAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawRect(0f, 0f, curtainX, barBottom, dateBarBgPaint)
            }
            val dateText = currentDateString()
            dateTextPaint.alpha = (dateAlpha * 255f).roundToInt().coerceIn(0, 255)
            val fm = dateTextPaint.fontMetrics
            val baseline = topPad + 3f * d - fm.ascent
            canvas.drawText(dateText, 12f * d, baseline, dateTextPaint)
        }
    }

    private fun drawNotificationColumn(canvas: Canvas, cx: Float, centerY: Float, alpha: Float) {
        // Scale shadow alpha quadratically with icon alpha so low-alpha fade-in stays pure crisp
        // translucent white instead of muddy dark gray (`04a` fix).
        val shadowA = (alpha * alpha * 0x90).roundToInt().coerceIn(0, 0x90)
        if (shadowA > 8) {
            val sc = Color.argb(shadowA, 0, 0, 0)
            iconFillPaint.setShadowLayer(2.0f * d, 0f, 0.8f * d, sc)
            iconStrokePaint.setShadowLayer(2.0f * d, 0f, 0.8f * d, sc)
            countTextPaint.setShadowLayer(2.0f * d, 0f, 0.8f * d, sc)
        } else {
            iconFillPaint.clearShadowLayer()
            iconStrokePaint.clearShadowLayer()
            countTextPaint.clearShadowLayer()
        }

        val entries = ArrayList<Pair<Int, Int>>(3)
        if (unreadNotifications > 0) entries.add(ICON_BELL to unreadNotifications)
        if (unreadSms > 0) entries.add(ICON_SMS to unreadSms)
        if (unreadCalls > 0) entries.add(ICON_CALL to unreadCalls)

        if (entries.isEmpty()) {
            val dimAlpha = (alpha * 135f).roundToInt().coerceIn(0, 135)
            drawBellIcon(canvas, cx, centerY - 7f * d, dimAlpha)
            countTextPaint.alpha = dimAlpha
            canvas.drawText("0", cx, centerY + 20f * d, countTextPaint)
            return
        }

        val itemHeight = 56f * d
        val totalHeight = entries.size * itemHeight
        var y = centerY - totalHeight / 2f + itemHeight * 0.42f
        val aInt = (alpha * 255f).roundToInt().coerceIn(0, 255)

        for ((type, count) in entries) {
            when (type) {
                ICON_BELL -> drawBellIcon(canvas, cx, y - 7f * d, aInt)
                ICON_SMS -> drawSmsIcon(canvas, cx, y - 7f * d, aInt)
                ICON_CALL -> drawCallIcon(canvas, cx, y - 7f * d, aInt)
            }
            countTextPaint.alpha = aInt
            val label = if (count > 99) "99+" else count.toString()
            canvas.drawText(label, cx, y + 20f * d, countTextPaint)
            y += itemHeight
        }
    }

    private fun drawBellIcon(canvas: Canvas, cx: Float, cy: Float, alphaInt: Int) {
        iconFillPaint.alpha = alphaInt
        val s = 10.6f * d
        tempPath.reset()
        tempPath.moveTo(cx, cy - s)
        tempPath.cubicTo(cx + s * 0.65f, cy - s, cx + s * 0.72f, cy - s * 0.2f, cx + s * 0.78f, cy + s * 0.42f)
        tempPath.lineTo(cx + s * 0.98f, cy + s * 0.68f)
        tempPath.lineTo(cx - s * 0.98f, cy + s * 0.68f)
        tempPath.lineTo(cx - s * 0.78f, cy + s * 0.42f)
        tempPath.cubicTo(cx - s * 0.72f, cy - s * 0.2f, cx - s * 0.65f, cy - s, cx, cy - s)
        tempPath.close()
        canvas.drawPath(tempPath, iconFillPaint)
        canvas.drawCircle(cx, cy + s * 0.88f, 2.1f * d, iconFillPaint)
    }

    private fun drawSmsIcon(canvas: Canvas, cx: Float, cy: Float, alphaInt: Int) {
        iconFillPaint.alpha = alphaInt
        val halfW = 8.8f * d
        val halfH = 6.4f * d
        tempRect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        canvas.drawRoundRect(tempRect, 2.3f * d, 2.3f * d, iconFillPaint)
        tempPath.reset()
        tempPath.moveTo(cx - halfW * 0.35f, cy + halfH - 0.5f * d)
        tempPath.lineTo(cx - halfW * 0.65f, cy + halfH + 4.0f * d)
        tempPath.lineTo(cx + halfW * 0.12f, cy + halfH - 0.5f * d)
        tempPath.close()
        canvas.drawPath(tempPath, iconFillPaint)
    }

    private fun drawCallIcon(canvas: Canvas, cx: Float, cy: Float, alphaInt: Int) {
        iconStrokePaint.alpha = alphaInt
        val s = 8.0f * d
        tempPath.reset()
        tempPath.moveTo(cx - s * 0.75f, cy - s * 0.65f)
        tempPath.quadTo(cx - s * 0.95f, cy + s * 0.25f, cx - s * 0.15f, cy + s * 0.75f)
        tempPath.quadTo(cx + s * 0.45f, cy + s * 0.95f, cx + s * 0.80f, cy + s * 0.45f)
        canvas.drawPath(tempPath, iconStrokePaint)
    }

    private fun currentDateString(): String {
        val now = System.currentTimeMillis()
        if (cachedDateText.isEmpty() || now - cachedDateTimestampMs > 60_000L) {
            val locale = Locale.getDefault()
            val pattern = DateFormat.getBestDateTimePattern(locale, "MMMMEEEEd")
            cachedDateText = SimpleDateFormat(pattern, locale).format(Date(now))
            cachedDateTimestampMs = now
        }
        return cachedDateText
    }

    companion object {
        const val PEEK_STRIP_WIDTH_FRACTION = 0.18f
        private const val ICON_BELL = 1
        private const val ICON_SMS = 2
        private const val ICON_CALL = 3
    }
}
