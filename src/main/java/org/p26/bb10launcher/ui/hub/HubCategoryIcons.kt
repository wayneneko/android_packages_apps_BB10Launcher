/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.provider.CallLog
import androidx.annotation.ColorInt
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * High-precision BlackBerry 10 OS 10.3 vector glyph renderer and semantic category icon resolver.
 *
 * Calibrated 1:1 to Passport 10.3 Hub screenshots & reference captures:
 * - Native communication & system sources (SMS, MMS, CallLog, Bluetooth, Downloads, core OS
 *   packages) render crisp BB10 vector glyphs with semantic unread/call colors.
 * - Third-party Android app notifications retain full-color icons when unread and apply
 *   [READ_APP_ICON_COLOR_FILTER] when read, desaturating around `#808080` while preserving
 *   internal silhouette contrast.
 */
object HubCategoryIcons {

    enum class Glyph {
        HUB_STACK,
        PRIORITY_ARROW,
        BELL,
        SMS_BUBBLE,
        EMAIL_ENVELOPE,
        CALL_MISSED,
        CALL_INCOMING,
        CALL_OUTGOING,
        CALL_BIDIR,
        BLUETOOTH,
        DOWNLOAD,
        CHEVRON_DOWN,
        CHEVRON_UP,
        TRIAGE_TOGGLE,
        HAMBURGER,
        COMPOSE,
        SEARCH,
        OVERFLOW_DOTS,
        GO_TOP,
        GO_BOTTOM,
        MARK_READ,
        MARK_UNREAD,
        REPLY_LEFT,
        QUICK_REPLY_BADGE,
        TRASH,
        ADD_CONTACT,
        VIEW_CONTACT,
        MUTE_APP,
        SELECT_MORE,
        REFRESH,
        SETTINGS_GEAR,
        COPY,
        UNDO_ARROW,
        OPEN_EXTERNAL,
        BACK_ARROW,
        FLAG,
        FOLDER,
        PAPERCLIP,
        FORWARD_RIGHT,
        REPLY_ALL,
        CALENDAR_CHECK,
        CONTACT_XRAY,
    }

    private val NATIVE_GLYPH_SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.providers.downloads",
        "com.android.providers.downloads.ui",
        "com.android.bluetooth",
        "com.google.android.bluetooth",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.captiveportallogin",
        "com.google.android.captiveportallogin",
    )

    /**
     * Desaturates 3rd-party app icons to monochrome mid-gray centered at `#808080` (128)
     * while preserving internal foreground/background silhouette legibility.
     */
    val READ_APP_ICON_COLOR_FILTER: ColorFilter = run {
        val contrastScale = 0.52f
        val midGrayOffset = 128f * (1f - contrastScale) // 61.44f -> exact fixed point at #808080
        val lr = 0.2126f * contrastScale
        val lg = 0.7152f * contrastScale
        val lb = 0.0722f * contrastScale
        ColorMatrixColorFilter(
            ColorMatrix(
                floatArrayOf(
                    lr, lg, lb, 0f, midGrayOffset,
                    lr, lg, lb, 0f, midGrayOffset,
                    lr, lg, lb, 0f, midGrayOffset,
                    0f, 0f, 0f, 1f, 0f,
                ),
            ),
        )
    }

    /**
     * Returns `true` when [item] should display a native BB10 vector category glyph rather than
     * a 3rd-party launcher package icon.
     */
    fun usesNativeCategoryGlyph(item: HubItem): Boolean {
        if (item.isNativeMail || item.isVoicemail) return true
        return when (item.source) {
            HubSource.SMS,
            HubSource.MMS,
            HubSource.CALL,
            -> true
            HubSource.NOTIFICATION -> {
                when (item.category) {
                    HubCategory.SMS,
                    HubCategory.CALL,
                    HubCategory.MISSED_CALL,
                    HubCategory.BLUETOOTH,
                    HubCategory.DOWNLOAD,
                    -> true
                    else -> item.packageName in NATIVE_GLYPH_SYSTEM_PACKAGES
                }
            }
        }
    }

    /**
     * Resolves the authentic BB10 10.3 [Glyph] and semantic tint color for a timeline row.
     */
    fun resolveRowGlyphAndColor(
        item: HubItem,
        @ColorInt unreadGold: Int,
        @ColorInt readGray: Int,
        @ColorInt missedRed: Int,
        @ColorInt answeredTeal: Int,
        @ColorInt accentBlue: Int,
    ): Pair<Glyph, Int> {
        val isCallItem = item.source == HubSource.CALL ||
            item.category == HubCategory.MISSED_CALL ||
            item.category == HubCategory.CALL

        if (isCallItem) {
            val isMissedOrDeclined = item.category == HubCategory.MISSED_CALL ||
                item.callType == CallLog.Calls.MISSED_TYPE ||
                item.callType == CallLog.Calls.REJECTED_TYPE ||
                item.callType == CallLog.Calls.BLOCKED_TYPE
            if (isMissedOrDeclined) {
                return Glyph.CALL_MISSED to missedRed
            }
            val isOutgoing = item.callType == CallLog.Calls.OUTGOING_TYPE || !item.isIncoming
            return (if (isOutgoing) Glyph.CALL_OUTGOING else Glyph.CALL_INCOMING) to answeredTeal
        }

        if (item.source == HubSource.SMS ||
            item.source == HubSource.MMS ||
            item.category == HubCategory.SMS
        ) {
            return Glyph.SMS_BUBBLE to (if (item.isRead) readGray else unreadGold)
        }

        return when (item.category) {
            HubCategory.BLUETOOTH -> Glyph.BLUETOOTH to (if (item.isRead) readGray else accentBlue)
            HubCategory.DOWNLOAD -> Glyph.DOWNLOAD to (if (item.isRead) readGray else accentBlue)
            HubCategory.EMAIL -> Glyph.EMAIL_ENVELOPE to (if (item.isRead) readGray else unreadGold)
            HubCategory.MESSAGE -> Glyph.SMS_BUBBLE to (if (item.isRead) readGray else unreadGold)
            HubCategory.MISSED_CALL -> Glyph.CALL_MISSED to missedRed
            HubCategory.CALL -> {
                val glyph = if (!item.isIncoming) Glyph.CALL_OUTGOING else Glyph.CALL_INCOMING
                glyph to answeredTeal
            }
            HubCategory.SMS -> Glyph.SMS_BUBBLE to (if (item.isRead) readGray else unreadGold)
            HubCategory.SOCIAL,
            HubCategory.CALENDAR,
            HubCategory.SYSTEM,
            -> Glyph.BELL to (if (item.isRead) readGray else unreadGold)
        }
    }

    /**
     * Creates a resolution-independent Canvas-drawn [Drawable] for [glyph] tinted with [color].
     */
    fun createDrawable(glyph: Glyph, @ColorInt color: Int): Drawable {
        return BB10GlyphDrawable(glyph, color)
    }

    private class BB10GlyphDrawable(
        private val glyph: Glyph,
        @param:ColorInt private val baseColor: Int,
    ) : Drawable() {

        private val intrinsicPx: Int =
            (24f * Resources.getSystem().displayMetrics.density).roundToInt().coerceAtLeast(24)

        private var drawableAlpha: Int = 255
        private var customColorFilter: ColorFilter? = null
        private var tintList: ColorStateList? = null
        private var tintMode: PorterDuff.Mode = PorterDuff.Mode.SRC_IN
        private var tintFilter: PorterDuffColorFilter? = null

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val badgeFgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        private val path = Path()
        private val auxPath = Path()
        private val rect = RectF()

        override fun getIntrinsicWidth(): Int = intrinsicPx

        override fun getIntrinsicHeight(): Int = intrinsicPx

        override fun setAlpha(alpha: Int) {
            val clamped = alpha.coerceIn(0, 255)
            if (drawableAlpha != clamped) {
                drawableAlpha = clamped
                invalidateSelf()
            }
        }

        override fun getAlpha(): Int = drawableAlpha

        override fun setColorFilter(colorFilter: ColorFilter?) {
            if (customColorFilter !== colorFilter) {
                customColorFilter = colorFilter
                invalidateSelf()
            }
        }

        override fun getColorFilter(): ColorFilter? = customColorFilter

        override fun setTintList(tint: ColorStateList?) {
            tintList = tint
            updateTintFilter()
            invalidateSelf()
        }

        override fun setTintMode(tintMode: PorterDuff.Mode?) {
            if (tintMode != null) {
                this.tintMode = tintMode
                updateTintFilter()
                invalidateSelf()
            }
        }

        override fun onStateChange(state: IntArray): Boolean {
            if (tintList != null) {
                updateTintFilter()
                return true
            }
            return false
        }

        override fun isStateful(): Boolean = tintList?.isStateful == true

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun mutate(): Drawable = this

        override fun getConstantState(): ConstantState = GlyphConstantState(glyph, baseColor)

        private fun updateTintFilter() {
            val list = tintList
            if (list == null) {
                tintFilter = null
                return
            }
            val c = list.getColorForState(state, baseColor)
            tintFilter = PorterDuffColorFilter(c, tintMode)
        }

        private fun applyAlpha(@ColorInt color: Int): Int {
            val combinedAlpha = (Color.alpha(color) * drawableAlpha + 127) / 255
            return (color and 0x00FFFFFF) or (combinedAlpha shl 24)
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val bw = b.width().toFloat()
            val bh = b.height().toFloat()
            if (bw <= 0f || bh <= 0f || drawableAlpha <= 0) return

            val side = min(bw, bh)
            val ox = b.left + (bw - side) * 0.5f
            val oy = b.top + (bh - side) * 0.5f
            val u = side / 24f

            val activeFilter = customColorFilter ?: tintFilter
            val paintedColor = applyAlpha(baseColor)
            fillPaint.color = paintedColor
            fillPaint.colorFilter = activeFilter
            strokePaint.color = paintedColor
            strokePaint.colorFilter = activeFilter
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.strokeJoin = Paint.Join.ROUND
            strokePaint.strokeWidth = 2.0f * u

            val saveCount = canvas.save()
            canvas.translate(ox, oy)

            when (glyph) {
                Glyph.HUB_STACK -> drawHubStack(canvas, u)
                Glyph.PRIORITY_ARROW -> drawPriorityArrow(canvas, u)
                Glyph.BELL -> drawBell(canvas, u)
                Glyph.SMS_BUBBLE -> drawSmsBubble(canvas, u)
                Glyph.EMAIL_ENVELOPE -> drawEmailEnvelope(canvas, u)
                Glyph.CALL_MISSED -> drawCallWithBadge(canvas, u, CallBadge.MISSED)
                Glyph.CALL_INCOMING -> drawCallWithBadge(canvas, u, CallBadge.INCOMING)
                Glyph.CALL_OUTGOING -> drawCallWithBadge(canvas, u, CallBadge.OUTGOING)
                Glyph.CALL_BIDIR -> drawCallWithBadge(canvas, u, CallBadge.BIDIR)
                Glyph.BLUETOOTH -> drawBluetooth(canvas, u)
                Glyph.DOWNLOAD -> drawDownload(canvas, u)
                Glyph.CHEVRON_DOWN -> drawChevron(canvas, u, pointUp = false)
                Glyph.CHEVRON_UP -> drawChevron(canvas, u, pointUp = true)
                Glyph.TRIAGE_TOGGLE -> drawTriageToggle(canvas, u)
                Glyph.HAMBURGER -> drawHamburger(canvas, u)
                Glyph.COMPOSE -> drawCompose(canvas, u)
                Glyph.SEARCH -> drawSearch(canvas, u)
                Glyph.OVERFLOW_DOTS -> drawOverflowDots(canvas, u)
                Glyph.GO_TOP -> drawGoEdge(canvas, u, toTop = true)
                Glyph.GO_BOTTOM -> drawGoEdge(canvas, u, toTop = false)
                Glyph.MARK_READ -> drawMarkRead(canvas, u)
                Glyph.MARK_UNREAD -> drawMarkUnread(canvas, u)
                Glyph.REPLY_LEFT -> drawReplyLeft(canvas, u)
                Glyph.QUICK_REPLY_BADGE -> drawQuickReplyBadge(canvas, u)
                Glyph.TRASH -> drawTrash(canvas, u)
                Glyph.ADD_CONTACT -> drawAddContact(canvas, u)
                Glyph.VIEW_CONTACT -> drawViewContact(canvas, u)
                Glyph.MUTE_APP -> drawMuteApp(canvas, u)
                Glyph.SELECT_MORE -> drawSelectMore(canvas, u)
                Glyph.REFRESH -> drawRefresh(canvas, u)
                Glyph.SETTINGS_GEAR -> drawSettingsGear(canvas, u)
                Glyph.COPY -> drawCopy(canvas, u)
                Glyph.UNDO_ARROW -> drawUndoArrow(canvas, u)
                Glyph.OPEN_EXTERNAL -> drawOpenExternal(canvas, u)
                Glyph.BACK_ARROW -> drawBackArrow(canvas, u)
                Glyph.FLAG -> drawFlag(canvas, u)
                Glyph.FOLDER -> drawFolder(canvas, u)
                Glyph.PAPERCLIP -> drawPaperclip(canvas, u)
                Glyph.FORWARD_RIGHT -> drawForwardRight(canvas, u)
                Glyph.REPLY_ALL -> drawReplyAll(canvas, u)
                Glyph.CALENDAR_CHECK -> drawCalendarCheck(canvas, u)
                Glyph.CONTACT_XRAY -> drawContactXRay(canvas, u)
            }

            canvas.restoreToCount(saveCount)
        }

        /**
         * BB10 Hub stacked inbox cards: top message card with two stepped tray layers below.
         */
        private fun drawHubStack(canvas: Canvas, u: Float) {
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            rect.set(3.0f * u, 3.8f * u, 21.0f * u, 13.6f * u)
            path.addRoundRect(rect, 1.8f * u, 1.8f * u, Path.Direction.CW)
            // Subtle BB10 message line cutouts inside top card
            path.addRect(6.2f * u, 6.8f * u, 17.8f * u, 8.3f * u, Path.Direction.CW)
            path.addRect(6.2f * u, 9.7f * u, 14.4f * u, 11.1f * u, Path.Direction.CW)
            canvas.drawPath(path, fillPaint)

            strokePaint.strokeWidth = 2.0f * u
            auxPath.reset()
            auxPath.moveTo(4.4f * u, 16.5f * u)
            auxPath.lineTo(19.6f * u, 16.5f * u)
            auxPath.moveTo(6.0f * u, 19.6f * u)
            auxPath.lineTo(18.0f * u, 19.6f * u)
            canvas.drawPath(auxPath, strokePaint)
        }

        /**
         * BB10 Priority Hub glyph: bold upward priority arrow rising out of an inbox tray.
         */
        private fun drawPriorityArrow(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.15f * u
            path.reset()
            // Upward priority arrow
            path.moveTo(12.0f * u, 15.2f * u)
            path.lineTo(12.0f * u, 4.0f * u)
            path.moveTo(7.4f * u, 8.6f * u)
            path.lineTo(12.0f * u, 3.8f * u)
            path.lineTo(16.6f * u, 8.6f * u)
            // Lower Hub tray
            path.moveTo(4.0f * u, 14.2f * u)
            path.lineTo(4.0f * u, 19.6f * u)
            path.lineTo(20.0f * u, 19.6f * u)
            path.lineTo(20.0f * u, 14.2f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Authentic BB10 10.3 notification bell: top finial knob, flared dome, flat rim,
         * and separated semicircular clapper.
         */
        private fun drawBell(canvas: Canvas, u: Float) {
            path.reset()
            path.fillType = Path.FillType.WINDING
            val cx = 12.0f * u
            path.moveTo(cx - 1.7f * u, 4.8f * u)
            path.cubicTo(
                cx - 1.7f * u,
                2.3f * u,
                cx + 1.7f * u,
                2.3f * u,
                cx + 1.7f * u,
                4.8f * u,
            )
            path.cubicTo(
                cx + 5.9f * u,
                5.6f * u,
                cx + 6.5f * u,
                9.8f * u,
                cx + 6.8f * u,
                15.4f * u,
            )
            path.quadTo(cx + 7.2f * u, 17.0f * u, cx + 8.9f * u, 18.0f * u)
            path.lineTo(cx + 8.9f * u, 19.0f * u)
            path.lineTo(cx - 8.9f * u, 19.0f * u)
            path.lineTo(cx - 8.9f * u, 18.0f * u)
            path.quadTo(cx - 7.2f * u, 17.0f * u, cx - 6.8f * u, 15.4f * u)
            path.cubicTo(
                cx - 6.5f * u,
                9.8f * u,
                cx - 5.9f * u,
                5.6f * u,
                cx - 1.7f * u,
                4.8f * u,
            )
            path.close()

            rect.set(cx - 2.5f * u, 17.6f * u, cx + 2.5f * u, 22.0f * u)
            path.arcTo(rect, 0f, 180f, true)
            path.close()
            canvas.drawPath(path, fillPaint)
        }

        /**
         * Authentic BB10 10.3 SMS speech bubble with bottom-left tail and 2 horizontal cutout bars.
         */
        private fun drawSmsBubble(canvas: Canvas, u: Float) {
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            val left = 2.4f * u
            val right = 21.6f * u
            val top = 3.4f * u
            val bodyBottom = 17.0f * u
            val tailTipY = 21.4f * u
            val r = 1.8f * u
            val tailLeftX = 5.6f * u
            val tailRightX = 10.2f * u

            path.moveTo(left + r, top)
            path.lineTo(right - r, top)
            path.quadTo(right, top, right, top + r)
            path.lineTo(right, bodyBottom - r)
            path.quadTo(right, bodyBottom, right - r, bodyBottom)
            path.lineTo(tailRightX, bodyBottom)
            path.lineTo(tailLeftX, tailTipY)
            path.lineTo(tailLeftX, bodyBottom)
            path.lineTo(left + r, bodyBottom)
            path.quadTo(left, bodyBottom, left, bodyBottom - r)
            path.lineTo(left, top + r)
            path.quadTo(left, top, left + r, top)
            path.close()

            val lineLeft = 6.0f * u
            val lineRight = 18.0f * u
            path.addRect(lineLeft, 7.5f * u, lineRight, 9.3f * u, Path.Direction.CW)
            path.addRect(lineLeft, 11.3f * u, lineRight, 13.1f * u, Path.Direction.CW)
            canvas.drawPath(path, fillPaint)
        }

        /**
         * Authentic BB10 10.3 solid envelope with negative-space V-chevron flap seam.
         */
        private fun drawEmailEnvelope(canvas: Canvas, u: Float) {
            path.reset()
            path.fillType = Path.FillType.WINDING
            val left = 2.4f * u
            val right = 21.6f * u
            val top = 5.0f * u
            val bottom = 19.0f * u
            val cx = 12.0f * u
            val r = 1.4f * u

            path.moveTo(left + 0.5f * u, top)
            path.lineTo(right - 0.5f * u, top)
            path.lineTo(cx, top + 7.6f * u)
            path.close()

            path.moveTo(left, top + 1.8f * u)
            path.lineTo(cx, top + 9.6f * u)
            path.lineTo(right, top + 1.8f * u)
            path.lineTo(right, bottom - r)
            path.quadTo(right, bottom, right - r, bottom)
            path.lineTo(left + r, bottom)
            path.quadTo(left, bottom, left, bottom - r)
            path.close()
            canvas.drawPath(path, fillPaint)
        }

        private enum class CallBadge {
            MISSED,
            INCOMING,
            OUTGOING,
            BIDIR,
        }

        /**
         * BB10 10.3 telephone handset paired with call status badge (`×`, `↙`, `↗`, or `↙↗`).
         */
        private fun drawCallWithBadge(canvas: Canvas, u: Float, badge: CallBadge) {
            // Sleek curved BB10 handset anchored on [2.5 .. 19.5] x [4.5 .. 21.5]
            val k = 0.90f * u
            val ox = 0.2f * u
            val oy = 2.2f * u
            path.reset()
            path.fillType = Path.FillType.WINDING
            path.moveTo(ox + 6.62f * k, oy + 10.79f * k)
            path.cubicTo(
                ox + 8.06f * k,
                oy + 13.62f * k,
                ox + 10.38f * k,
                oy + 15.93f * k,
                ox + 13.21f * k,
                oy + 17.38f * k,
            )
            path.lineTo(ox + 15.41f * k, oy + 15.18f * k)
            path.quadTo(ox + 15.80f * k, oy + 14.79f * k, ox + 16.43f * k, oy + 15.00f * k)
            path.quadTo(ox + 18.18f * k, oy + 15.57f * k, ox + 20.00f * k, oy + 15.57f * k)
            path.quadTo(ox + 21.00f * k, oy + 15.57f * k, ox + 21.00f * k, oy + 16.57f * k)
            path.lineTo(ox + 21.00f * k, oy + 20.00f * k)
            path.quadTo(ox + 21.00f * k, oy + 21.00f * k, ox + 20.00f * k, oy + 21.00f * k)
            path.cubicTo(
                ox + 10.61f * k,
                oy + 21.00f * k,
                ox + 3.00f * k,
                oy + 13.39f * k,
                ox + 3.00f * k,
                oy + 4.00f * k,
            )
            path.quadTo(ox + 3.00f * k, oy + 3.00f * k, ox + 4.00f * k, oy + 3.00f * k)
            path.lineTo(ox + 7.50f * k, oy + 3.00f * k)
            path.quadTo(ox + 8.50f * k, oy + 3.00f * k, ox + 8.50f * k, oy + 4.00f * k)
            path.quadTo(ox + 8.50f * k, oy + 5.85f * k, ox + 9.07f * k, oy + 7.57f * k)
            path.quadTo(ox + 9.25f * k, oy + 8.16f * k, ox + 8.82f * k, oy + 8.59f * k)
            path.close()
            canvas.drawPath(path, fillPaint)

            strokePaint.strokeWidth = 2.0f * u
            auxPath.reset()
            when (badge) {
                CallBadge.MISSED -> {
                    auxPath.moveTo(14.3f * u, 4.0f * u)
                    auxPath.lineTo(19.9f * u, 9.6f * u)
                    auxPath.moveTo(19.9f * u, 4.0f * u)
                    auxPath.lineTo(14.3f * u, 9.6f * u)
                }
                CallBadge.INCOMING -> {
                    auxPath.moveTo(20.2f * u, 3.6f * u)
                    auxPath.lineTo(14.0f * u, 9.8f * u)
                    auxPath.moveTo(14.0f * u, 5.5f * u)
                    auxPath.lineTo(14.0f * u, 9.8f * u)
                    auxPath.lineTo(18.3f * u, 9.8f * u)
                }
                CallBadge.OUTGOING -> {
                    auxPath.moveTo(14.0f * u, 9.8f * u)
                    auxPath.lineTo(20.2f * u, 3.6f * u)
                    auxPath.moveTo(15.9f * u, 3.6f * u)
                    auxPath.lineTo(20.2f * u, 3.6f * u)
                    auxPath.lineTo(20.2f * u, 7.9f * u)
                }
                CallBadge.BIDIR -> {
                    strokePaint.strokeWidth = 1.8f * u
                    auxPath.moveTo(13.8f * u, 10.0f * u)
                    auxPath.lineTo(20.4f * u, 3.4f * u)
                    // Lower-left arrowhead
                    auxPath.moveTo(13.8f * u, 6.6f * u)
                    auxPath.lineTo(13.8f * u, 10.0f * u)
                    auxPath.lineTo(17.2f * u, 10.0f * u)
                    // Upper-right arrowhead
                    auxPath.moveTo(17.0f * u, 3.4f * u)
                    auxPath.lineTo(20.4f * u, 3.4f * u)
                    auxPath.lineTo(20.4f * u, 6.8f * u)
                }
            }
            canvas.drawPath(auxPath, strokePaint)
        }

        /**
         * Classic Nordic Bluetooth rune.
         */
        private fun drawBluetooth(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.95f * u
            path.reset()
            path.moveTo(6.6f * u, 7.4f * u)
            path.lineTo(17.2f * u, 16.2f * u)
            path.lineTo(12.0f * u, 21.0f * u)
            path.lineTo(12.0f * u, 3.0f * u)
            path.lineTo(17.2f * u, 7.8f * u)
            path.lineTo(6.6f * u, 16.6f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * BB10 Download tray with downward arrow.
         */
        private fun drawDownload(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.1f * u
            path.reset()
            path.moveTo(12.0f * u, 3.6f * u)
            path.lineTo(12.0f * u, 15.2f * u)
            path.moveTo(7.6f * u, 10.8f * u)
            path.lineTo(12.0f * u, 15.4f * u)
            path.lineTo(16.4f * u, 10.8f * u)
            path.moveTo(4.2f * u, 15.8f * u)
            path.lineTo(4.2f * u, 19.8f * u)
            path.lineTo(19.8f * u, 19.8f * u)
            path.lineTo(19.8f * u, 15.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Header calendar peek chevron (`⌄` / `⌃`).
         */
        private fun drawChevron(canvas: Canvas, u: Float, pointUp: Boolean) {
            strokePaint.strokeWidth = 2.15f * u
            path.reset()
            if (pointUp) {
                path.moveTo(5.5f * u, 15.0f * u)
                path.lineTo(12.0f * u, 8.5f * u)
                path.lineTo(18.5f * u, 15.0f * u)
            } else {
                path.moveTo(5.5f * u, 9.0f * u)
                path.lineTo(12.0f * u, 15.5f * u)
                path.lineTo(18.5f * u, 9.0f * u)
            }
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Authentic BB10 10.3 Instant Actions Triage toggle (`≡✓`, Screenshot 4 & Video `00:13`).
         */
        private fun drawTriageToggle(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.0f * u
            path.reset()
            // Three horizontal list lines on the left
            path.moveTo(2.4f * u, 6.5f * u)
            path.lineTo(14.0f * u, 6.5f * u)
            path.moveTo(2.4f * u, 12.0f * u)
            path.lineTo(11.4f * u, 12.0f * u)
            path.moveTo(2.4f * u, 17.5f * u)
            path.lineTo(9.8f * u, 17.5f * u)
            // Crisp checkmark on the right
            path.moveTo(12.8f * u, 14.0f * u)
            path.lineTo(15.8f * u, 17.2f * u)
            path.lineTo(21.6f * u, 9.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Bottom-left Accounts & Views drawer hamburger (`☰`).
         */
        private fun drawHamburger(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.15f * u
            path.reset()
            path.moveTo(3.5f * u, 6.2f * u)
            path.lineTo(20.5f * u, 6.2f * u)
            path.moveTo(3.5f * u, 12.0f * u)
            path.lineTo(20.5f * u, 12.0f * u)
            path.moveTo(3.5f * u, 17.8f * u)
            path.lineTo(20.5f * u, 17.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Signature BB10 Compose icon: open square note sheet + diagonal stylus/pencil.
         */
        private fun drawCompose(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.95f * u
            path.reset()
            // Note box with top-right opening for the pencil
            path.moveTo(12.8f * u, 5.2f * u)
            path.lineTo(4.6f * u, 5.2f * u)
            path.lineTo(4.6f * u, 19.4f * u)
            path.lineTo(18.8f * u, 19.4f * u)
            path.lineTo(18.8f * u, 11.2f * u)
            canvas.drawPath(path, strokePaint)

            // Diagonal pencil body + tapered tip
            auxPath.reset()
            auxPath.fillType = Path.FillType.WINDING
            auxPath.moveTo(17.9f * u, 3.3f * u)
            auxPath.lineTo(20.7f * u, 6.1f * u)
            auxPath.lineTo(12.3f * u, 14.5f * u)
            auxPath.lineTo(8.8f * u, 15.2f * u)
            auxPath.lineTo(9.5f * u, 11.7f * u)
            auxPath.close()
            canvas.drawPath(auxPath, fillPaint)
        }

        /**
         * BB10 Search magnifying glass.
         */
        private fun drawSearch(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.1f * u
            canvas.drawCircle(10.4f * u, 10.4f * u, 6.2f * u, strokePaint)
            canvas.drawLine(15.0f * u, 15.0f * u, 20.2f * u, 20.2f * u, strokePaint)
        }

        /**
         * Bottom-right three vertical overflow dots (`⋮`).
         */
        private fun drawOverflowDots(canvas: Canvas, u: Float) {
            val cx = 12.0f * u
            val r = 1.9f * u
            canvas.drawCircle(cx, 5.5f * u, r, fillPaint)
            canvas.drawCircle(cx, 12.0f * u, r, fillPaint)
            canvas.drawCircle(cx, 18.5f * u, r, fillPaint)
        }

        /**
         * Overflow menu Go-to-Top (`T`) / Go-to-Bottom (`B`) arrow with horizontal stop bar.
         */
        private fun drawGoEdge(canvas: Canvas, u: Float, toTop: Boolean) {
            strokePaint.strokeWidth = 2.1f * u
            path.reset()
            if (toTop) {
                path.moveTo(5.0f * u, 4.5f * u)
                path.lineTo(19.0f * u, 4.5f * u)
                path.moveTo(12.0f * u, 20.0f * u)
                path.lineTo(12.0f * u, 7.8f * u)
                path.moveTo(7.4f * u, 12.4f * u)
                path.lineTo(12.0f * u, 7.6f * u)
                path.lineTo(16.6f * u, 12.4f * u)
            } else {
                path.moveTo(5.0f * u, 19.5f * u)
                path.lineTo(19.0f * u, 19.5f * u)
                path.moveTo(12.0f * u, 4.0f * u)
                path.lineTo(12.0f * u, 16.2f * u)
                path.moveTo(7.4f * u, 11.6f * u)
                path.lineTo(12.0f * u, 16.4f * u)
                path.lineTo(16.6f * u, 11.6f * u)
            }
            canvas.drawPath(path, strokePaint)
        }

        /**
         * BB10 Mark as Read / Mark Prior Read open envelope glyph.
         */
        private fun drawMarkRead(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.85f * u
            path.reset()
            // Open top triangular flap
            path.moveTo(3.4f * u, 9.2f * u)
            path.lineTo(12.0f * u, 3.6f * u)
            path.lineTo(20.6f * u, 9.2f * u)
            // Envelope body
            path.lineTo(20.6f * u, 19.4f * u)
            path.lineTo(3.4f * u, 19.4f * u)
            path.close()
            // Inner fold V
            path.moveTo(3.6f * u, 9.4f * u)
            path.lineTo(12.0f * u, 14.8f * u)
            path.lineTo(20.4f * u, 9.4f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * BB10 Mark as Unread closed envelope with top-right unread indicator dot.
         */
        private fun drawMarkUnread(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.85f * u
            path.reset()
            // Envelope frame leaving room for top-right unread dot
            path.moveTo(14.6f * u, 6.4f * u)
            path.lineTo(3.2f * u, 6.4f * u)
            path.lineTo(3.2f * u, 19.4f * u)
            path.lineTo(20.6f * u, 19.4f * u)
            path.lineTo(20.6f * u, 11.2f * u)
            // Envelope flap seam
            path.moveTo(3.5f * u, 6.8f * u)
            path.lineTo(11.9f * u, 13.2f * u)
            path.lineTo(16.0f * u, 10.0f * u)
            canvas.drawPath(path, strokePaint)

            // Prominent unread dot badge at top-right
            canvas.drawCircle(18.8f * u, 6.4f * u, 2.7f * u, fillPaint)
        }

        /**
         * Classic BB10 curved reply-left arrow (`↩`).
         */
        private fun drawReplyLeft(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.1f * u
            path.reset()
            path.moveTo(9.6f * u, 5.6f * u)
            path.lineTo(4.2f * u, 10.8f * u)
            path.lineTo(9.6f * u, 16.0f * u)
            path.moveTo(4.6f * u, 10.8f * u)
            path.lineTo(14.4f * u, 10.8f * u)
            path.quadTo(19.8f * u, 10.8f * u, 19.8f * u, 16.2f * u)
            path.lineTo(19.8f * u, 18.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * BB10 Triage inline Quick Reply badge (Screenshot 4): dark rounded badge with white `⬅`.
         */
        private fun drawQuickReplyBadge(canvas: Canvas, u: Float) {
            val r = Color.red(baseColor)
            val g = Color.green(baseColor)
            val b = Color.blue(baseColor)
            // Ensure high-contrast dark charcoal badge even if caller passes a very bright tint
            val badgeBase = if (r > 220 && g > 220 && b > 220) {
                0xFF3B3F46.toInt()
            } else {
                baseColor
            }
            fillPaint.color = applyAlpha(badgeBase)
            rect.set(2.2f * u, 3.4f * u, 21.8f * u, 20.6f * u)
            canvas.drawRoundRect(rect, 3.4f * u, 3.4f * u, fillPaint)

            badgeFgPaint.color = applyAlpha(Color.WHITE)
            badgeFgPaint.colorFilter = customColorFilter
            badgeFgPaint.strokeWidth = 2.25f * u
            path.reset()
            path.moveTo(17.4f * u, 12.0f * u)
            path.lineTo(6.8f * u, 12.0f * u)
            path.moveTo(11.4f * u, 7.6f * u)
            path.lineTo(6.6f * u, 12.0f * u)
            path.lineTo(11.4f * u, 16.4f * u)
            canvas.drawPath(path, badgeFgPaint)
        }

        /**
         * BB10 Triage & Context Strip delete trash bin (`🗑`).
         */
        private fun drawTrash(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.9f * u
            path.reset()
            // Lid & handle
            path.moveTo(4.4f * u, 6.2f * u)
            path.lineTo(19.6f * u, 6.2f * u)
            path.moveTo(9.2f * u, 6.2f * u)
            path.lineTo(9.2f * u, 3.8f * u)
            path.lineTo(14.8f * u, 3.8f * u)
            path.lineTo(14.8f * u, 6.2f * u)
            // Tapered bin body
            path.moveTo(6.2f * u, 6.4f * u)
            path.lineTo(7.2f * u, 20.2f * u)
            path.lineTo(16.8f * u, 20.2f * u)
            path.lineTo(17.8f * u, 6.4f * u)
            // Vertical inner slats
            path.moveTo(10.2f * u, 9.8f * u)
            path.lineTo(10.5f * u, 17.0f * u)
            path.moveTo(13.8f * u, 9.8f * u)
            path.lineTo(13.5f * u, 17.0f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Add to Contacts glyph: person bust + crisp `+` badge.
         */
        private fun drawAddContact(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.95f * u
            canvas.drawCircle(9.6f * u, 7.8f * u, 3.4f * u, strokePaint)
            path.reset()
            path.moveTo(3.4f * u, 19.4f * u)
            path.cubicTo(
                3.4f * u,
                14.8f * u,
                15.8f * u,
                14.8f * u,
                15.8f * u,
                19.4f * u,
            )
            // Plus sign on the right
            path.moveTo(16.2f * u, 11.2f * u)
            path.lineTo(21.4f * u, 11.2f * u)
            path.moveTo(18.8f * u, 8.6f * u)
            path.lineTo(18.8f * u, 13.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * View Contact glyph: centered person bust silhouette.
         */
        private fun drawViewContact(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.0f * u
            canvas.drawCircle(12.0f * u, 8.0f * u, 3.7f * u, strokePaint)
            path.reset()
            path.moveTo(4.6f * u, 19.6f * u)
            path.cubicTo(
                4.6f * u,
                14.2f * u,
                19.4f * u,
                14.2f * u,
                19.4f * u,
                19.6f * u,
            )
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Mute App in Hub glyph: bell outline crossed by a diagonal mute slash.
         */
        private fun drawMuteApp(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.9f * u
            path.reset()
            // Bell contour
            path.moveTo(12.0f * u, 3.4f * u)
            path.lineTo(12.0f * u, 4.8f * u)
            path.moveTo(8.2f * u, 6.6f * u)
            path.quadTo(12.0f * u, 4.2f * u, 15.8f * u, 7.6f * u)
            path.quadTo(17.2f * u, 9.4f * u, 17.6f * u, 14.8f * u)
            path.moveTo(6.4f * u, 10.2f * u)
            path.lineTo(6.0f * u, 15.4f * u)
            path.lineTo(4.4f * u, 17.4f * u)
            path.lineTo(17.2f * u, 17.4f * u)
            // Clapper
            path.moveTo(10.0f * u, 19.8f * u)
            path.quadTo(12.0f * u, 21.4f * u, 14.0f * u, 19.8f * u)
            // Diagonal mute slash
            path.moveTo(3.8f * u, 3.8f * u)
            path.lineTo(20.2f * u, 20.2f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Multi-select (`Select More`) glyph: foreground checked box + stacked trailing frame.
         */
        private fun drawSelectMore(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.9f * u
            rect.set(3.6f * u, 3.8f * u, 16.4f * u, 16.6f * u)
            canvas.drawRoundRect(rect, 1.8f * u, 1.8f * u, strokePaint)

            path.reset()
            // Checkmark inside foreground box
            path.moveTo(7.0f * u, 10.2f * u)
            path.lineTo(9.4f * u, 12.6f * u)
            path.lineTo(13.4f * u, 8.0f * u)
            // Offset second card corner indicating multi-selection
            path.moveTo(20.2f * u, 8.2f * u)
            path.lineTo(20.2f * u, 18.6f * u)
            path.quadTo(20.2f * u, 20.2f * u, 18.6f * u, 20.2f * u)
            path.lineTo(8.2f * u, 20.2f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Circular Refresh / Sync glyph with directional arrowhead.
         */
        private fun drawRefresh(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.05f * u
            rect.set(4.8f * u, 4.8f * u, 19.2f * u, 19.2f * u)
            path.reset()
            path.addArc(rect, 35f, 290f)
            // Exact arc endpoint at 325° is (17.90, 7.87), tangent (+0.57, +0.82)
            path.moveTo(14.0f * u, 7.5f * u)
            path.lineTo(17.9f * u, 7.9f * u)
            path.lineTo(18.4f * u, 4.0f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * 8-tooth BB10 Settings gear with circular center cutout.
         */
        private fun drawSettingsGear(canvas: Canvas, u: Float) {
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            val cx = 12.0f * u
            val cy = 12.0f * u
            val outerR = 9.0f * u
            val innerR = 6.9f * u
            val teeth = 8
            val step = (Math.PI * 2.0) / (teeth * 4)

            for (t in 0 until teeth) {
                val base = t * 4 * step - step * 1.5
                val a0 = base
                val a1 = base + step * 0.65
                val a2 = base + step * 2.35
                val a3 = base + step * 3.0
                val x0 = cx + (innerR * cos(a0)).toFloat()
                val y0 = cy + (innerR * sin(a0)).toFloat()
                val x1 = cx + (outerR * cos(a1)).toFloat()
                val y1 = cy + (outerR * sin(a1)).toFloat()
                val x2 = cx + (outerR * cos(a2)).toFloat()
                val y2 = cy + (outerR * sin(a2)).toFloat()
                val x3 = cx + (innerR * cos(a3)).toFloat()
                val y3 = cy + (innerR * sin(a3)).toFloat()
                if (t == 0) {
                    path.moveTo(x0, y0)
                } else {
                    path.lineTo(x0, y0)
                }
                path.lineTo(x1, y1)
                path.lineTo(x2, y2)
                path.lineTo(x3, y3)
            }
            path.close()
            path.addCircle(cx, cy, 3.2f * u, Path.Direction.CW)
            canvas.drawPath(path, fillPaint)
        }

        /**
         * Copy text / OTP glyph: overlapping twin document sheets.
         */
        private fun drawCopy(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.85f * u
            // Front document
            rect.set(4.4f * u, 7.2f * u, 15.8f * u, 20.4f * u)
            canvas.drawRoundRect(rect, 1.6f * u, 1.6f * u, strokePaint)

            // Rear offset document + subtle text lines
            path.reset()
            path.moveTo(8.2f * u, 7.0f * u)
            path.lineTo(8.2f * u, 5.2f * u)
            path.quadTo(8.2f * u, 3.6f * u, 9.8f * u, 3.6f * u)
            path.lineTo(18.0f * u, 3.6f * u)
            path.quadTo(19.6f * u, 3.6f * u, 19.6f * u, 5.2f * u)
            path.lineTo(19.6f * u, 16.4f * u)
            path.quadTo(19.6f * u, 18.0f * u, 18.0f * u, 18.0f * u)
            path.lineTo(16.0f * u, 18.0f * u)
            // Front document lines
            path.moveTo(7.4f * u, 11.6f * u)
            path.lineTo(12.8f * u, 11.6f * u)
            path.moveTo(7.4f * u, 15.2f * u)
            path.lineTo(12.8f * u, 15.2f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * BB10 Undo bar counter-clockwise curved arrow (`↶`, Video `00:29`).
         */
        private fun drawUndoArrow(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.15f * u
            rect.set(5.4f * u, 6.4f * u, 19.4f * u, 19.6f * u)
            path.reset()
            path.addArc(rect, 195f, 195f)
            // Exact arc start at 195° is (5.64, 11.29), counter-clockwise tangent (-0.26, +0.97)
            path.moveTo(3.6f * u, 8.0f * u)
            path.lineTo(5.64f * u, 11.29f * u)
            path.lineTo(9.1f * u, 9.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * Open External App glyph: open square frame with diagonal launch arrow (`↗`).
         */
        private fun drawOpenExternal(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.95f * u
            path.reset()
            // Open container box
            path.moveTo(11.2f * u, 5.2f * u)
            path.lineTo(4.4f * u, 5.2f * u)
            path.lineTo(4.4f * u, 19.6f * u)
            path.lineTo(18.8f * u, 19.6f * u)
            path.lineTo(18.8f * u, 12.8f * u)
            // Diagonal external arrow
            path.moveTo(10.6f * u, 13.4f * u)
            path.lineTo(19.8f * u, 4.2f * u)
            path.moveTo(14.4f * u, 4.2f * u)
            path.lineTo(19.8f * u, 4.2f * u)
            path.lineTo(19.8f * u, 9.6f * u)
            canvas.drawPath(path, strokePaint)
        }

        /**
         * BB10 Back navigation arrow (`←`).
         */
        private fun drawBackArrow(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.15f * u
            path.reset()
            path.moveTo(19.6f * u, 12.0f * u)
            path.lineTo(4.8f * u, 12.0f * u)
            path.moveTo(11.2f * u, 5.6f * u)
            path.lineTo(4.6f * u, 12.0f * u)
            path.lineTo(11.2f * u, 18.4f * u)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawFlag(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.0f * u
            canvas.drawLine(5.4f * u, 3.6f * u, 5.4f * u, 20.6f * u, strokePaint)
            path.reset()
            path.fillType = Path.FillType.WINDING
            path.moveTo(5.8f * u, 4.2f * u)
            path.lineTo(19.2f * u, 4.2f * u)
            path.lineTo(16.2f * u, 8.8f * u)
            path.lineTo(19.2f * u, 13.4f * u)
            path.lineTo(5.8f * u, 13.4f * u)
            path.close()
            canvas.drawPath(path, fillPaint)
        }

        private fun drawFolder(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.95f * u
            path.reset()
            path.moveTo(3.2f * u, 6.4f * u)
            path.lineTo(9.4f * u, 6.4f * u)
            path.lineTo(11.4f * u, 8.6f * u)
            path.lineTo(20.8f * u, 8.6f * u)
            path.lineTo(20.8f * u, 19.0f * u)
            path.lineTo(3.2f * u, 19.0f * u)
            path.close()
            canvas.drawPath(path, strokePaint)
        }

        private fun drawPaperclip(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.95f * u
            path.reset()
            path.moveTo(16.6f * u, 7.6f * u)
            path.lineTo(9.2f * u, 15.0f * u)
            path.quadTo(6.8f * u, 17.4f * u, 9.2f * u, 19.6f * u)
            path.quadTo(11.6f * u, 21.6f * u, 14.0f * u, 19.2f * u)
            path.lineTo(19.6f * u, 13.6f * u)
            path.quadTo(22.2f * u, 10.6f * u, 18.8f * u, 7.0f * u)
            path.quadTo(15.4f * u, 3.6f * u, 12.2f * u, 6.8f * u)
            path.lineTo(5.6f * u, 13.4f * u)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawForwardRight(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 2.1f * u
            path.reset()
            path.moveTo(14.4f * u, 5.6f * u)
            path.lineTo(19.8f * u, 10.8f * u)
            path.lineTo(14.4f * u, 16.0f * u)
            path.moveTo(19.4f * u, 10.8f * u)
            path.lineTo(9.6f * u, 10.8f * u)
            path.quadTo(4.2f * u, 10.8f * u, 4.2f * u, 16.2f * u)
            path.lineTo(4.2f * u, 18.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawReplyAll(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.95f * u
            path.reset()
            // Outer chevron
            path.moveTo(8.4f * u, 5.8f * u)
            path.lineTo(3.2f * u, 10.8f * u)
            path.lineTo(8.4f * u, 15.8f * u)
            // Inner chevron + tail
            path.moveTo(12.6f * u, 5.8f * u)
            path.lineTo(7.4f * u, 10.8f * u)
            path.lineTo(12.6f * u, 15.8f * u)
            path.moveTo(7.8f * u, 10.8f * u)
            path.lineTo(15.6f * u, 10.8f * u)
            path.quadTo(20.6f * u, 10.8f * u, 20.6f * u, 15.8f * u)
            path.lineTo(20.6f * u, 18.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawCalendarCheck(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.9f * u
            rect.set(3.4f * u, 5.0f * u, 20.6f * u, 20.2f * u)
            canvas.drawRoundRect(rect, 1.8f * u, 1.8f * u, strokePaint)
            path.reset()
            path.moveTo(7.6f * u, 3.0f * u)
            path.lineTo(7.6f * u, 6.8f * u)
            path.moveTo(16.4f * u, 3.0f * u)
            path.lineTo(16.4f * u, 6.8f * u)
            path.moveTo(3.6f * u, 9.2f * u)
            path.lineTo(20.4f * u, 9.2f * u)
            path.moveTo(8.0f * u, 14.6f * u)
            path.lineTo(10.8f * u, 17.4f * u)
            path.lineTo(16.4f * u, 11.8f * u)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawContactXRay(canvas: Canvas, u: Float) {
            strokePaint.strokeWidth = 1.9f * u
            canvas.drawCircle(9.2f * u, 8.2f * u, 3.2f * u, strokePaint)
            path.reset()
            path.moveTo(3.4f * u, 19.2f * u)
            path.cubicTo(3.4f * u, 14.6f * u, 15.0f * u, 14.6f * u, 15.0f * u, 19.2f * u)
            path.moveTo(15.6f * u, 7.6f * u)
            path.lineTo(20.8f * u, 7.6f * u)
            path.moveTo(16.6f * u, 11.8f * u)
            path.lineTo(20.8f * u, 11.8f * u)
            path.moveTo(17.4f * u, 16.0f * u)
            path.lineTo(20.8f * u, 16.0f * u)
            canvas.drawPath(path, strokePaint)
        }

        private class GlyphConstantState(
            private val glyph: Glyph,
            @param:ColorInt private val baseColor: Int,
        ) : ConstantState() {
            override fun newDrawable(): Drawable = BB10GlyphDrawable(glyph, baseColor)

            override fun getChangingConfigurations(): Int = 0
        }
    }
}
