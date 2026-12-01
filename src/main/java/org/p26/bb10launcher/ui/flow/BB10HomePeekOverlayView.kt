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
import kotlin.math.min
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
    private var systemUiOwnsDateHeader: Boolean = true
    private var contentScale: Float = 1f      // 1.0 -> 0.68 (symmetric margin m = (1 - scale) / 2)
    private var shadowStrengthScale: Float = 1f // 1..0 extra multiplier for smooth commit fade-out
    private var bellAlpha: Float = 0f         // 0..1 visibility of sliding left-edge notification bell
    private var curtainX: Float = 0f          // >0 during horizontal Hub Drawer peel
    private var rightScrimAlpha: Float = 0f   // 0..1 progressive dark scrim on sliding Home sheet
    private var dateAlpha: Float = 0f         // 0..1 temporary top-left Row 2 date line
    private var solidDateBarAlpha: Float = 0f // 0..1 solid dark date bar during deep Hub peek

    private var unreadGeneral: Int = 0
    private var unreadEmail: Int = 0
    private var unreadSms: Int = 0
    private var unreadMessages: Int = 0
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

    /**
     * When BB10 UI Mode is active, SystemUI's top StatusBar window renders the unified
     * 2-row pure black date header across both Launcher and Apps; skip our legacy Row-2
     * charcoal date bar to eliminate any duplicate text or seam.
     */
    fun setSystemUiOwnsDateHeader(owned: Boolean) {
        if (systemUiOwnsDateHeader != owned) {
            systemUiOwnsDateHeader = owned
            updateVisibilityAndInvalidate()
        }
    }

    fun setUnreadCounts(
        general: Int,
        email: Int,
        sms: Int,
        messages: Int,
        calls: Int,
    ) {
        val g = general.coerceAtLeast(0)
        val e = email.coerceAtLeast(0)
        val s = sms.coerceAtLeast(0)
        val m = messages.coerceAtLeast(0)
        val c = calls.coerceAtLeast(0)
        if (unreadGeneral != g ||
            unreadEmail != e ||
            unreadSms != s ||
            unreadMessages != m ||
            unreadCalls != c
        ) {
            unreadGeneral = g
            unreadEmail = e
            unreadSms = s
            unreadMessages = m
            unreadCalls = c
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

        updateVisibilityAndInvalidate()
    }

    fun reset() {
        updateVisuals(
            contentScale = 1f,
            bellAlpha = 0f,
            curtainX = 0f,
            rightScrimAlpha = 0f,
            dateAlpha = 0f,
            solidDateBarAlpha = 0f,
            shadowStrengthScale = 0f,
        )
    }

    private fun updateVisibilityAndInvalidate() {
        val anyVisible = (this.contentScale < 0.998f && this.shadowStrengthScale > 0.005f) ||
            this.bellAlpha > 0.005f ||
            this.curtainX > 0.5f ||
            this.rightScrimAlpha > 0.005f ||
            (!systemUiOwnsDateHeader && this.dateAlpha > 0.005f)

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

        // 4. Categorized BB10 monochrome white unread column — PURE HORIZONTAL SLIDE from left
        //    bezel at 100% solid opacity (NO alpha fade-in/fade-out!):
        //    - During vertical lift (`curtainX <= 0.5`): tethered to the shrinking App Grid's left
        //      edge (`bellCx = mW - 8.8% W`), landing at `7.2% W` (`104px` on `1440x1440`, matching
        //      `IMG_20261123_232143_112206.png` 1:1) and sliding cleanly off left edge on cancel.
        //    - During Hub Peek (`curtainX > 0.5`): rides at gap midpoint `curtainX + mW / 2`.
        if (bellAlpha > 0.005f && marginFrac > 0.004f) {
            val mW = marginFrac * w
            val innerLeft = (curtainX + mW).coerceAtMost(w)
            val verticalBellX = mW - w * 0.088f
            val drawerBellX = mW * 0.5f
            val drawerBlend = (revealFrac / 0.10f).coerceIn(0f, 1f)
            val bellCx = curtainX + verticalBellX + (drawerBellX - verticalBellX) * drawerBlend
            if (innerLeft > curtainX + 1f && bellCx > -34f * d && bellCx < w + 34f * d) {
                canvas.save()
                canvas.clipRect(curtainX, 0f, innerLeft, h)
                drawNotificationColumn(canvas, bellCx, h * 0.51f, min(w, h), 1f)
                canvas.restore()
            }
        }

        // 5. Legacy fallback top-left Row 2 Date line (ONLY when BB10 UI Mode is off and SystemUI
        //    is not drawing the unified 2-row pure black date header)
        if (!systemUiOwnsDateHeader && dateAlpha > 0.005f) {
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

    private fun drawNotificationColumn(
        canvas: Canvas,
        cx: Float,
        centerY: Float,
        shortSide: Float,
        alpha: Float,
    ) {
        // 1u == 1px on 1440x1440 (BlackBerry Passport & Zinwa P26 reference grid)
        val u = (shortSide / 1440f).coerceAtLeast(0.5f)
        val shadowA = (alpha * alpha * 0x72).roundToInt().coerceIn(0, 0x72)
        if (shadowA > 8) {
            val sc = Color.argb(shadowA, 0, 0, 0)
            val blur = 3.6f * u
            val dy = 1.8f * u
            iconFillPaint.setShadowLayer(blur, 0f, dy, sc)
            iconStrokePaint.setShadowLayer(blur, 0f, dy, sc)
            countTextPaint.setShadowLayer(blur, 0f, dy, sc)
        } else {
            iconFillPaint.clearShadowLayer()
            iconStrokePaint.clearShadowLayer()
            countTextPaint.clearShadowLayer()
        }

        val entries = ArrayList<Pair<Int, Int>>(5)
        if (unreadGeneral > 0) entries.add(ICON_BELL to unreadGeneral)
        if (unreadEmail > 0) entries.add(ICON_EMAIL to unreadEmail)
        if (unreadSms > 0) entries.add(ICON_SMS to unreadSms)
        if (unreadMessages > 0) entries.add(ICON_CHAT to unreadMessages)
        if (unreadCalls > 0) entries.add(ICON_CALL to unreadCalls)

        if (entries.isEmpty()) {
            val dimAlpha = (alpha * 135f).roundToInt().coerceIn(0, 135)
            countTextPaint.textSize = 50f * u
            val blockH = 122f * u
            val top = centerY - blockH * 0.5f
            drawBellGlyph(canvas, cx, top, u, dimAlpha)
            countTextPaint.alpha = dimAlpha
            canvas.drawText("0", cx, top + blockH, countTextPaint)
            return
        }

        val n = entries.size
        val baseBlockH = 122f * u
        val baseGap = 55f * u
        val rawTotalH = n * baseBlockH + (n - 1) * baseGap
        val maxColH = height * 0.74f
        val fitScale = if (maxColH > 0f && rawTotalH > maxColH) maxColH / rawTotalH else 1f
        val s = u * fitScale
        val blockH = 122f * s
        val rowPitch = (122f + 55f) * s
        val totalH = n * blockH + (n - 1) * (55f * s)

        countTextPaint.textSize = 50f * s
        val aInt = (alpha * 255f).roundToInt().coerceIn(0, 255)
        var blockTop = centerY - totalH * 0.5f

        for ((type, count) in entries) {
            when (type) {
                ICON_BELL -> drawBellGlyph(canvas, cx, blockTop, s, aInt)
                ICON_EMAIL -> drawEmailGlyph(canvas, cx, blockTop, s, aInt)
                ICON_SMS -> drawSmsGlyph(canvas, cx, blockTop, s, aInt)
                ICON_CHAT -> drawChatGlyph(canvas, cx, blockTop, s, aInt)
                ICON_CALL -> drawCallGlyph(canvas, cx, blockTop, s, aInt)
            }
            countTextPaint.alpha = aInt
            val label = if (count > 99) "99+" else count.toString()
            canvas.drawText(label, cx, blockTop + blockH, countTextPaint)
            blockTop += rowPitch
        }
    }

    /**
     * BB10 10.3 Bell glyph (46x56 at 1440p): top finial knob, semi-elliptical dome, concave
     * flared flat-bottom lip, and separated semicircular clapper.
     */
    private fun drawBellGlyph(canvas: Canvas, cx: Float, iconTop: Float, s: Float, alphaInt: Int) {
        iconFillPaint.alpha = alphaInt
        tempPath.reset()
        tempPath.fillType = Path.FillType.WINDING
        val top = iconTop
        tempPath.moveTo(cx - 4.5f * s, top + 6.0f * s)
        tempPath.cubicTo(
            cx - 4.5f * s,
            top - 0.4f * s,
            cx + 4.5f * s,
            top - 0.4f * s,
            cx + 4.5f * s,
            top + 6.0f * s,
        )
        tempPath.cubicTo(
            cx + 15.2f * s,
            top + 8.2f * s,
            cx + 16.8f * s,
            top + 19.5f * s,
            cx + 17.6f * s,
            top + 38.0f * s,
        )
        tempPath.quadTo(cx + 18.4f * s, top + 42.5f * s, cx + 23.0f * s, top + 45.2f * s)
        tempPath.lineTo(cx + 23.0f * s, top + 47.6f * s)
        tempPath.lineTo(cx - 23.0f * s, top + 47.6f * s)
        tempPath.lineTo(cx - 23.0f * s, top + 45.2f * s)
        tempPath.quadTo(cx - 18.4f * s, top + 42.5f * s, cx - 17.6f * s, top + 38.0f * s)
        tempPath.cubicTo(
            cx - 16.8f * s,
            top + 19.5f * s,
            cx - 15.2f * s,
            top + 8.2f * s,
            cx - 4.5f * s,
            top + 6.0f * s,
        )
        tempPath.close()

        tempRect.set(cx - 6.5f * s, top + 43.6f * s, cx + 6.5f * s, top + 56.0f * s)
        tempPath.arcTo(tempRect, 0f, 180f, true)
        tempPath.close()
        canvas.drawPath(tempPath, iconFillPaint)
    }

    /**
     * BB10 10.3 Email envelope glyph (55x39 at 1440p): solid white rectangle with crisp
     * negative-space V-chevron flap seam.
     */
    private fun drawEmailGlyph(canvas: Canvas, cx: Float, iconTop: Float, s: Float, alphaInt: Int) {
        iconFillPaint.alpha = alphaInt
        tempPath.reset()
        tempPath.fillType = Path.FillType.WINDING
        val left = cx - 27.5f * s
        val right = cx + 27.5f * s
        val top = iconTop + 8.5f * s
        val bottom = top + 39.0f * s
        val r = 2.6f * s

        tempPath.moveTo(left + 1.2f * s, top)
        tempPath.lineTo(right - 1.2f * s, top)
        tempPath.lineTo(cx, top + 21.2f * s)
        tempPath.close()

        tempPath.moveTo(left, top + 4.4f * s)
        tempPath.lineTo(cx, top + 26.2f * s)
        tempPath.lineTo(right, top + 4.4f * s)
        tempPath.lineTo(right, bottom - r)
        tempPath.quadTo(right, bottom, right - r, bottom)
        tempPath.lineTo(left + r, bottom)
        tempPath.quadTo(left, bottom, left, bottom - r)
        tempPath.close()
        canvas.drawPath(tempPath, iconFillPaint)
    }

    /**
     * BB10 10.3 SMS / Text Message glyph (55x39 body + 14px bottom-left vertical tail at 1440p)
     * with two equal-length horizontal bar cutouts (`IMG_20261123_232143_112206.png` 1:1).
     */
    private fun drawSmsGlyph(canvas: Canvas, cx: Float, iconTop: Float, s: Float, alphaInt: Int) {
        iconFillPaint.alpha = alphaInt
        tempPath.reset()
        tempPath.fillType = Path.FillType.EVEN_ODD
        val left = cx - 27.5f * s
        val right = cx + 27.5f * s
        val top = iconTop + 1.5f * s
        val bodyBottom = top + 39.0f * s
        val tailTipY = bodyBottom + 14.0f * s
        val r = 2.6f * s
        val tailLeftX = left + 8.8f * s
        val tailRightX = left + 21.2f * s

        tempPath.moveTo(left + r, top)
        tempPath.lineTo(right - r, top)
        tempPath.quadTo(right, top, right, top + r)
        tempPath.lineTo(right, bodyBottom - r)
        tempPath.quadTo(right, bodyBottom, right - r, bodyBottom)
        tempPath.lineTo(tailRightX, bodyBottom)
        tempPath.lineTo(tailLeftX, tailTipY)
        tempPath.lineTo(tailLeftX, bodyBottom)
        tempPath.lineTo(left + r, bodyBottom)
        tempPath.quadTo(left, bodyBottom, left, bodyBottom - r)
        tempPath.lineTo(left, top + r)
        tempPath.quadTo(left, top, left + r, top)
        tempPath.close()

        val lineLeft = left + 8.8f * s
        val lineRight = right - 8.8f * s
        tempPath.addRect(lineLeft, top + 11.5f * s, lineRight, top + 16.3f * s, Path.Direction.CW)
        tempPath.addRect(lineLeft, top + 22.7f * s, lineRight, top + 27.5f * s, Path.Direction.CW)
        canvas.drawPath(tempPath, iconFillPaint)
    }

    /**
     * BB10 10.3 IM / Chat glyph (overlapping dual rounded speech bubbles with 3 chat dots).
     */
    private fun drawChatGlyph(canvas: Canvas, cx: Float, iconTop: Float, s: Float, alphaInt: Int) {
        iconFillPaint.alpha = alphaInt
        tempPath.reset()
        tempPath.fillType = Path.FillType.EVEN_ODD
        val fgLeft = cx - 28.0f * s
        val fgTop = iconTop + 2.0f * s
        val fgRight = cx + 13.0f * s
        val fgBottom = fgTop + 29.0f * s
        val r = 4.2f * s

        tempPath.moveTo(fgLeft + r, fgTop)
        tempPath.lineTo(fgRight - r, fgTop)
        tempPath.quadTo(fgRight, fgTop, fgRight, fgTop + r)
        tempPath.lineTo(fgRight, fgBottom - r)
        tempPath.quadTo(fgRight, fgBottom, fgRight - r, fgBottom)
        tempPath.lineTo(fgLeft + 16.5f * s, fgBottom)
        tempPath.lineTo(fgLeft + 7.0f * s, fgBottom + 10.0f * s)
        tempPath.lineTo(fgLeft + 7.0f * s, fgBottom)
        tempPath.lineTo(fgLeft + r, fgBottom)
        tempPath.quadTo(fgLeft, fgBottom, fgLeft, fgBottom - r)
        tempPath.lineTo(fgLeft, fgTop + r)
        tempPath.quadTo(fgLeft, fgTop, fgLeft + r, fgTop)
        tempPath.close()

        val fgCx = (fgLeft + fgRight) * 0.5f
        val fgCy = (fgTop + fgBottom) * 0.5f
        val dotR = 2.5f * s
        tempPath.addCircle(fgCx - 9.5f * s, fgCy, dotR, Path.Direction.CW)
        tempPath.addCircle(fgCx, fgCy, dotR, Path.Direction.CW)
        tempPath.addCircle(fgCx + 9.5f * s, fgCy, dotR, Path.Direction.CW)

        val seamRight = fgRight + 3.8f * s
        val seamBottom = fgBottom + 3.8f * s
        val bgLeft = cx - 10.0f * s
        val bgTop = fgTop + 12.0f * s
        val bgRight = cx + 28.0f * s
        val bgBottom = fgTop + 40.0f * s

        tempPath.moveTo(seamRight, bgTop)
        tempPath.lineTo(bgRight - r, bgTop)
        tempPath.quadTo(bgRight, bgTop, bgRight, bgTop + r)
        tempPath.lineTo(bgRight, bgBottom - r)
        tempPath.quadTo(bgRight, bgBottom, bgRight - r, bgBottom)
        tempPath.lineTo(bgRight - 6.5f * s, bgBottom)
        tempPath.lineTo(bgRight - 6.5f * s, bgBottom + 9.5f * s)
        tempPath.lineTo(bgRight - 15.5f * s, bgBottom)
        tempPath.lineTo(bgLeft + r, bgBottom)
        tempPath.quadTo(bgLeft, bgBottom, bgLeft, bgBottom - r)
        tempPath.lineTo(bgLeft, seamBottom)
        tempPath.lineTo(seamRight - 1.6f * s, seamBottom)
        tempPath.quadTo(seamRight, seamBottom, seamRight, seamBottom - 1.6f * s)
        tempPath.close()
        canvas.drawPath(tempPath, iconFillPaint)
    }

    /**
     * BB10 10.3 Missed Call glyph: solid white telephone handset + bounced missed-call arrow.
     */
    private fun drawCallGlyph(canvas: Canvas, cx: Float, iconTop: Float, s: Float, alphaInt: Int) {
        iconFillPaint.alpha = alphaInt
        iconStrokePaint.alpha = alphaInt
        iconStrokePaint.strokeWidth = 3.6f * s

        val k = 2.22f * s
        val ox = cx - 12.0f * k
        val oy = iconTop + 1.4f * s

        tempPath.reset()
        tempPath.fillType = Path.FillType.WINDING
        tempPath.moveTo(ox + 6.62f * k, oy + 10.79f * k)
        tempPath.cubicTo(
            ox + 8.06f * k,
            oy + 13.62f * k,
            ox + 10.38f * k,
            oy + 15.93f * k,
            ox + 13.21f * k,
            oy + 17.38f * k,
        )
        tempPath.lineTo(ox + 15.41f * k, oy + 15.18f * k)
        tempPath.quadTo(ox + 15.80f * k, oy + 14.79f * k, ox + 16.43f * k, oy + 15.00f * k)
        tempPath.quadTo(ox + 18.18f * k, oy + 15.57f * k, ox + 20.00f * k, oy + 15.57f * k)
        tempPath.quadTo(ox + 21.00f * k, oy + 15.57f * k, ox + 21.00f * k, oy + 16.57f * k)
        tempPath.lineTo(ox + 21.00f * k, oy + 20.00f * k)
        tempPath.quadTo(ox + 21.00f * k, oy + 21.00f * k, ox + 20.00f * k, oy + 21.00f * k)
        tempPath.cubicTo(
            ox + 10.61f * k,
            oy + 21.00f * k,
            ox + 3.00f * k,
            oy + 13.39f * k,
            ox + 3.00f * k,
            oy + 4.00f * k,
        )
        tempPath.quadTo(ox + 3.00f * k, oy + 3.00f * k, ox + 4.00f * k, oy + 3.00f * k)
        tempPath.lineTo(ox + 7.50f * k, oy + 3.00f * k)
        tempPath.quadTo(ox + 8.50f * k, oy + 3.00f * k, ox + 8.50f * k, oy + 4.00f * k)
        tempPath.quadTo(ox + 8.50f * k, oy + 5.85f * k, ox + 9.07f * k, oy + 7.57f * k)
        tempPath.quadTo(ox + 9.25f * k, oy + 8.16f * k, ox + 8.82f * k, oy + 8.59f * k)
        tempPath.close()
        canvas.drawPath(tempPath, iconFillPaint)

        tempPath.reset()
        tempPath.moveTo(ox + 11.8f * k, oy + 5.2f * k)
        tempPath.lineTo(ox + 15.3f * k, oy + 8.7f * k)
        tempPath.lineTo(ox + 20.2f * k, oy + 3.8f * k)
        tempPath.moveTo(ox + 16.6f * k, oy + 3.8f * k)
        tempPath.lineTo(ox + 20.2f * k, oy + 3.8f * k)
        tempPath.lineTo(ox + 20.2f * k, oy + 7.4f * k)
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
        private const val ICON_EMAIL = 2
        private const val ICON_SMS = 3
        private const val ICON_CHAT = 4
        private const val ICON_CALL = 5
    }
}
