/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.hub.HubWorkProfileGuard
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Authentic BlackBerry 10 OS 10.3 Press-and-Hold Right-Edge Context Action Strip with
 * Continuous Vertical Slide-to-Peek Tooltip Labels (`Video 00:34 - 00:58`).
 *
 * Visual & Interaction Contract:
 * - Full-height `56dp` dark strip (`R.color.bb10_hub_context_strip_bg`, `1px #333842` left border)
 *   anchored on `Gravity.END`, sliding in from `translationX = +stripWidth -> 0f` in `160ms`.
 * - Contextual actions built dynamically for the active [HubItem] using `22dp` white
 *   [HubCategoryIcons] glyphs; `Delete` (`TRASH`) is always anchored at the bottom slot while
 *   contextual actions stack cleanly in the upper/middle vertical column.
 * - During [handleContinuousGesture]: once the user's finger moves into the right ~45% of the
 *   screen (or slides vertically `>= 12dp` after holding), highlights the slot containing `rawY`
 *   in `#0092CC`, fires [HapticFeedbackConstants.CLOCK_TICK] on slot transitions, and renders a
 *   floating `#FF16181C` tooltip tab (`[Icon]  Action Label`, white bold `13.5sp`, `2dp` radius,
 *   `1px #3A404B` border) protruding immediately to the left of the hovered slot (`y`-centered).
 * - On `ACTION_UP`: triggers the hovered slot immediately and closes; if `hoveredIndex == -1`
 *   (stationary long-press + release), keeps the strip open so the user can tap/scrub any strip
 *   slot directly or tap outside on the left area to dismiss.
 */
class HubContextActionStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    sealed class ContextAction {
        data object ToggleRead : ContextAction()
        data object ToggleFlag : ContextAction()
        data object InlineReply : ContextAction()
        data object Forward : ContextAction()
        data object FileToFolder : ContextAction()
        data object ContactXRay : ContextAction()
        data class SetPriorityRule(val makePriority: Boolean?) : ContextAction()
        data class CopyOtp(val code: String) : ContextAction()
        data object CallNumber : ContextAction()
        data object SendSms : ContextAction()
        data object AddContact : ContextAction()
        data object ViewContact : ContextAction()
        data object MuteApp : ContextAction()
        data object SelectMore : ContextAction()
        data object Delete : ContextAction()
    }

    private data class ActionSlotSpec(
        val action: ContextAction,
        val glyph: HubCategoryIcons.Glyph,
        val label: String,
        val iconTint: Int = Color.WHITE,
    )

    private class BoundSlot(
        val spec: ActionSlotSpec,
        val view: FrameLayout,
        var topPx: Int = 0,
        var bottomPx: Int = 0,
    )

    var onActionTriggered: ((HubItem, ContextAction) -> Unit)? = null
    var onDismissed: (() -> Unit)? = null
    var priorityRuleLookup: ((HubItem) -> Boolean?)? = null

    var isOpen: Boolean = false
        private set

    val activeItemId: String?
        get() = if (isOpen) activeItem?.id else null

    private val d: Float = resources.displayMetrics.density
    private val decelerate = DecelerateInterpolator()

    private val stripWidthPx: Int = dp(56f)
    private val glyphSizePx: Int = dp(22f)
    private val tooltipIconSizePx: Int = dp(20f)
    private val idealSlotHeightPx: Int = dp(52f)
    private val minSlotHeightPx: Int = dp(30f)
    private val verticalActivateSlopPx: Float = 12f * d
    private val rightZoneJitterSlopPx: Float = 6f * d
    private val hitEdgeGracePx: Float = 8f * d

    private val accentColor: Int = ContextCompat.getColor(context, R.color.bb10_accent)

    private val stripPanel: FrameLayout
    private val slotsContainer: FrameLayout
    private val tooltipCard: LinearLayout
    private val tooltipIconView: ImageView
    private val tooltipLabelView: TextView

    private val slots = ArrayList<BoundSlot>(14)
    private val dividerViews = ArrayList<View>(14)
    private val screenLoc = IntArray(2)

    private var activeItem: HubItem? = null
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var hoveredIndex: Int = -1

    // Continuous gesture & post-release open-strip touch tracking
    private var initialHoldRawY: Float = 0f
    private var firstMoveRawX: Float = Float.NaN
    private var startedInRightZone: Boolean = false
    private var slidePeekEngaged: Boolean = false
    private var downOutsideStripWhileOpen: Boolean = false
    private var trackingDirectStripTouch: Boolean = false

    init {
        visibility = GONE
        clipChildren = false
        clipToPadding = false
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true

        // 1. Floating Slide-to-Peek Tooltip Tab protruding immediately to the left of the strip
        val tooltipBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(TOOLTIP_BG_COLOR)
            setStroke(1, TOOLTIP_BORDER_COLOR)
        }
        tooltipCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = tooltipBg
            elevation = 10f * d
            minimumHeight = dp(40f)
            setPadding(dp(12f), dp(9f), dp(14f), dp(9f))
            visibility = GONE
            isClickable = false
            isFocusable = false
        }
        tooltipIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(tooltipIconSizePx, tooltipIconSizePx).apply {
                marginEnd = dp(10f)
            }
        }
        tooltipLabelView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        tooltipCard.addView(tooltipIconView)
        tooltipCard.addView(
            tooltipLabelView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            tooltipCard,
            LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                marginStart = dp(12f)
                marginEnd = stripWidthPx
            },
        )

        // 2. Right-edge 56dp full-height dark strip with 1px #333842 left border
        stripPanel = FrameLayout(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_context_strip_bg))
            elevation = 8f * d
            translationX = stripWidthPx.toFloat()
            isClickable = true
        }
        slotsContainer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        stripPanel.addView(
            slotsContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        val leftBorder = View(context).apply {
            setBackgroundColor(STRIP_LEFT_BORDER_COLOR)
        }
        stripPanel.addView(
            leftBorder,
            LayoutParams(1, LayoutParams.MATCH_PARENT, Gravity.START),
        )

        addView(
            stripPanel,
            LayoutParams(stripWidthPx, LayoutParams.MATCH_PARENT, Gravity.END),
        )
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        val clampedTop = topInset.coerceAtLeast(0)
        val clampedBottom = bottomInset.coerceAtLeast(0)
        if (topInsetPx == clampedTop && bottomInsetPx == clampedBottom) return
        topInsetPx = clampedTop
        bottomInsetPx = clampedBottom
        if (slots.isNotEmpty()) {
            relayoutSlotBounds()
            if (hoveredIndex in slots.indices) {
                alignTooltipToSlot(slots[hoveredIndex])
            }
        }
    }

    fun showForItem(item: HubItem, initialRawY: Float) {
        val wasOpen = isOpen
        activeItem = item
        isOpen = true

        initialHoldRawY = initialRawY
        firstMoveRawX = Float.NaN
        startedInRightZone = false
        slidePeekEngaged = false
        downOutsideStripWhileOpen = false
        trackingDirectStripTouch = false
        hoveredIndex = -1
        tooltipCard.visibility = GONE

        rebuildSlotsForItem(item)
        relayoutSlotBounds()

        visibility = VISIBLE
        bringToFront()

        stripPanel.animate().cancel()
        if (!wasOpen) {
            stripPanel.translationX = stripWidthPx.toFloat()
            tooltipCard.translationX = stripWidthPx.toFloat()
        }
        stripPanel.animate()
            .translationX(0f)
            .setDuration(OPEN_DURATION_MS)
            .setInterpolator(decelerate)
            .setUpdateListener {
                tooltipCard.translationX = stripPanel.translationX
            }
            .withEndAction {
                tooltipCard.translationX = 0f
            }
            .start()
    }

    fun handleContinuousGesture(rawX: Float, rawY: Float, actionMasked: Int): Boolean {
        if (!isOpen) return false

        val viewWidth = currentViewWidth()
        getLocationOnScreen(screenLoc)
        val localX = rawX - screenLoc[0]
        val localY = rawY - screenLoc[1]

        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                initialHoldRawY = rawY
                firstMoveRawX = rawX
                trackingDirectStripTouch = localX >= viewWidth - stripWidthPx
                if (trackingDirectStripTouch) {
                    downOutsideStripWhileOpen = false
                    slidePeekEngaged = true
                    val hitIdx = findSlotIndexAtLocalY(localY)
                    setHoveredSlot(hitIdx, playHaptic = true)
                } else {
                    downOutsideStripWhileOpen = true
                    startedInRightZone = localX >= viewWidth * RIGHT_ACTIVATE_FRACTION
                    slidePeekEngaged = false
                    setHoveredSlot(-1, playHaptic = false)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (trackingDirectStripTouch) {
                    if (localX < viewWidth - stripWidthPx * DIRECT_STRIP_CANCEL_MULTIPLIER) {
                        setHoveredSlot(-1, playHaptic = false)
                    } else {
                        setHoveredSlot(findSlotIndexAtLocalY(localY), playHaptic = true)
                    }
                    return true
                }

                if (downOutsideStripWhileOpen) {
                    if (localX >= viewWidth * RIGHT_ACTIVATE_FRACTION) {
                        downOutsideStripWhileOpen = false
                        slidePeekEngaged = true
                    } else {
                        return true
                    }
                }

                if (firstMoveRawX.isNaN()) {
                    firstMoveRawX = rawX
                    startedInRightZone = localX >= viewWidth * RIGHT_ACTIVATE_FRACTION
                }

                if (!slidePeekEngaged) {
                    val dyFromHold = abs(rawY - initialHoldRawY)
                    val dxFromFirst = abs(rawX - firstMoveRawX)
                    val inRightZone = localX >= viewWidth * RIGHT_ACTIVATE_FRACTION
                    val enteredRightZone = inRightZone &&
                        (!startedInRightZone || hypot(dxFromFirst, dyFromHold) >= rightZoneJitterSlopPx)
                    val slidVertically = dyFromHold >= verticalActivateSlopPx
                    if (enteredRightZone || slidVertically) {
                        slidePeekEngaged = true
                    }
                }

                if (slidePeekEngaged) {
                    val hitIdx = findSlotIndexAtLocalY(localY)
                    setHoveredSlot(hitIdx, playHaptic = true)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val selectedIdx = hoveredIndex
                resetGestureState()

                if (selectedIdx in slots.indices) {
                    triggerSlot(slots[selectedIdx])
                } else {
                    close()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                close()
                return true
            }
        }
        return true
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        activeItem = null
        setHoveredSlot(-1, playHaptic = false)
        resetGestureState()
        parent?.requestDisallowInterceptTouchEvent(false)
        onDismissed?.invoke()

        stripPanel.animate().cancel()
        stripPanel.animate()
            .translationX(stripWidthPx.toFloat())
            .setDuration(CLOSE_DURATION_MS)
            .setInterpolator(decelerate)
            .setUpdateListener(null)
            .withEndAction {
                if (!isOpen) {
                    visibility = GONE
                }
            }
            .start()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isOpen) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (isOpen) return true
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isOpen) return false
        return handleContinuousGesture(event.rawX, event.rawY, event.actionMasked)
    }

    fun onPredictiveBackProgressed(progress: Float) {
        if (!isOpen) return
        stripPanel.animate().cancel()
        val tx = (progress.coerceIn(0f, 1f) * stripWidthPx * 0.65f).coerceIn(0f, stripWidthPx.toFloat())
        stripPanel.translationX = tx
        tooltipCard.translationX = tx
    }

    fun onPredictiveBackCancelled() {
        if (!isOpen) return
        stripPanel.animate().cancel()
        stripPanel.animate()
            .translationX(0f)
            .setDuration(130L)
            .setInterpolator(decelerate)
            .setUpdateListener {
                tooltipCard.translationX = stripPanel.translationX
            }
            .withEndAction {
                tooltipCard.translationX = 0f
            }
            .start()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isOpen && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_ESCAPE -> {
                    close()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (slots.isNotEmpty()) {
                        val next = (hoveredIndex + 1).coerceIn(0, slots.lastIndex)
                        setHoveredSlot(next, playHaptic = true)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (slots.isNotEmpty()) {
                        val prev = if (hoveredIndex <= 0) 0 else hoveredIndex - 1
                        setHoveredSlot(prev, playHaptic = true)
                        return true
                    }
                }
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_DPAD_CENTER,
                -> {
                    if (hoveredIndex in slots.indices) {
                        triggerSlot(slots[hoveredIndex])
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && slots.isNotEmpty()) {
            relayoutSlotBounds()
            if (hoveredIndex in slots.indices) {
                alignTooltipToSlot(slots[hoveredIndex])
            }
        }
    }

    override fun onDetachedFromWindow() {
        stripPanel.animate().cancel()
        super.onDetachedFromWindow()
    }

    private fun rebuildSlotsForItem(item: HubItem) {
        slots.clear()
        dividerViews.clear()
        slotsContainer.removeAllViews()

        val specs = buildActionSpecs(item)
        for ((index, spec) in specs.withIndex()) {
            val slotView = buildSlotView(spec)
            slotsContainer.addView(
                slotView,
                LayoutParams(LayoutParams.MATCH_PARENT, idealSlotHeightPx, Gravity.TOP),
            )
            slots.add(BoundSlot(spec = spec, view = slotView))

            // Add subtle 1px horizontal divider above subsequent upper slots & above bottom Delete
            if (index > 0) {
                val divider = View(context).apply {
                    setBackgroundColor(SLOT_DIVIDER_COLOR)
                }
                slotsContainer.addView(
                    divider,
                    LayoutParams(LayoutParams.MATCH_PARENT, 1, Gravity.TOP),
                )
                dividerViews.add(divider)
            }
        }
    }

    private fun buildActionSpecs(item: HubItem): List<ActionSlotSpec> {
        val result = ArrayList<ActionSlotSpec>(13)

        // 1. ToggleRead (M)
        if (!item.isRead) {
            result.add(
                ActionSlotSpec(
                    action = ContextAction.ToggleRead,
                    glyph = HubCategoryIcons.Glyph.MARK_READ,
                    label = context.getString(R.string.hub_action_mark_read),
                ),
            )
        } else {
            result.add(
                ActionSlotSpec(
                    action = ContextAction.ToggleRead,
                    glyph = HubCategoryIcons.Glyph.MARK_UNREAD,
                    label = context.getString(R.string.hub_action_mark_unread),
                ),
            )
        }

        // 1b. ToggleFlag (W)
        val flagRed = ContextCompat.getColor(context, R.color.bb10_splat_red)
        result.add(
            ActionSlotSpec(
                action = ContextAction.ToggleFlag,
                glyph = HubCategoryIcons.Glyph.FLAG,
                label = context.getString(
                    if (item.isFlagged) R.string.hub_action_unflag else R.string.hub_action_flag,
                ),
                iconTint = if (item.isFlagged) flagRed else Color.WHITE,
            ),
        )

        val workLocked = HubWorkProfileGuard.isWorkProfileLockedOrQuiet(context, item.userId)
        val copyBlocked = workLocked || HubWorkProfileGuard.isCrossProfileCopyBlocked(context, item.userId)

        // 2. CopyOtp (suppressed when Work Profile is locked/quiet or blocks cross-profile copy)
        val otp = item.otpCode
        if (!otp.isNullOrEmpty() && !copyBlocked) {
            val copyRes = if (item.isPickupCode) {
                R.string.hub_context_copy_pickup
            } else {
                R.string.hub_context_copy_otp
            }
            result.add(
                ActionSlotSpec(
                    action = ContextAction.CopyOtp(otp),
                    glyph = HubCategoryIcons.Glyph.COPY,
                    label = context.getString(copyRes, otp),
                ),
            )
        }

        // 3. InlineReply (R) & Forward (F)
        if (!workLocked &&
            (item.canInlineReply ||
                item.isNativeMail ||
                item.source == HubSource.SMS ||
                item.source == HubSource.MMS)
        ) {
            result.add(
                ActionSlotSpec(
                    action = ContextAction.InlineReply,
                    glyph = HubCategoryIcons.Glyph.REPLY_LEFT,
                    label = context.getString(R.string.hub_reply_button),
                ),
            )
        }
        if (!copyBlocked) {
            result.add(
                ActionSlotSpec(
                    action = ContextAction.Forward,
                    glyph = HubCategoryIcons.Glyph.FORWARD_RIGHT,
                    label = context.getString(R.string.hub_action_forward),
                ),
            )
        }

        // 3b. File to Folder / Archive (I)
        if (item.isNativeMail || item.source == HubSource.NOTIFICATION) {
            result.add(
                ActionSlotSpec(
                    action = ContextAction.FileToFolder,
                    glyph = HubCategoryIcons.Glyph.FOLDER,
                    label = context.getString(R.string.hub_menu_file_folder),
                ),
            )
        }

        // 3c. Contact X-Ray (透视往来)
        result.add(
            ActionSlotSpec(
                action = ContextAction.ContactXRay,
                glyph = HubCategoryIcons.Glyph.CONTACT_XRAY,
                label = context.getString(R.string.hub_action_contact_xray),
            ),
        )

        // 3d. Priority Hub manual sender rule training
        val explicitRule = priorityRuleLookup?.invoke(item)
        when {
            explicitRule == true -> {
                result.add(
                    ActionSlotSpec(
                        action = ContextAction.SetPriorityRule(false),
                        glyph = HubCategoryIcons.Glyph.PRIORITY_ARROW,
                        label = context.getString(R.string.hub_priority_rule_exclude),
                    ),
                )
            }
            explicitRule == false -> {
                result.add(
                    ActionSlotSpec(
                        action = ContextAction.SetPriorityRule(true),
                        glyph = HubCategoryIcons.Glyph.PRIORITY_ARROW,
                        label = context.getString(R.string.hub_priority_rule_add),
                    ),
                )
            }
            item.isPriority -> {
                result.add(
                    ActionSlotSpec(
                        action = ContextAction.SetPriorityRule(false),
                        glyph = HubCategoryIcons.Glyph.PRIORITY_ARROW,
                        label = context.getString(R.string.hub_priority_rule_exclude),
                    ),
                )
            }
            else -> {
                result.add(
                    ActionSlotSpec(
                        action = ContextAction.SetPriorityRule(true),
                        glyph = HubCategoryIcons.Glyph.PRIORITY_ARROW,
                        label = context.getString(R.string.hub_priority_rule_add),
                    ),
                )
            }
        }

        // 4. Contact actions (Call / SendSms / AddContact / ViewContact)
        if (!item.contactAddress.isNullOrBlank()) {
            if (!item.contactAddress.contains('@')) {
                result.add(
                    ActionSlotSpec(
                        action = ContextAction.CallNumber,
                        glyph = HubCategoryIcons.Glyph.CALL_OUTGOING,
                        label = context.getString(R.string.hub_action_call_back),
                    ),
                )
            }
            if (item.source == HubSource.CALL) {
                result.add(
                    ActionSlotSpec(
                        action = ContextAction.SendSms,
                        glyph = HubCategoryIcons.Glyph.SMS_BUBBLE,
                        label = context.getString(R.string.hub_action_send_sms),
                    ),
                )
            }
            result.add(
                ActionSlotSpec(
                    action = ContextAction.AddContact,
                    glyph = HubCategoryIcons.Glyph.ADD_CONTACT,
                    label = context.getString(R.string.hub_context_add_contact),
                ),
            )
        }

        // 5. MuteApp (for 3rd-party notifications)
        if (item.source == HubSource.NOTIFICATION && !item.isNativeMail) {
            val displayApp = item.appName.ifBlank { item.packageName }
            result.add(
                ActionSlotSpec(
                    action = ContextAction.MuteApp,
                    glyph = HubCategoryIcons.Glyph.MUTE_APP,
                    label = context.getString(R.string.hub_action_mute_app, displayApp),
                ),
            )
        }

        // 6. SelectMore
        result.add(
            ActionSlotSpec(
                action = ContextAction.SelectMore,
                glyph = HubCategoryIcons.Glyph.SELECT_MORE,
                label = context.getString(R.string.hub_menu_select_more),
            ),
        )

        // 7. Bottom-anchored Delete slot (always last)
        result.add(
            ActionSlotSpec(
                action = ContextAction.Delete,
                glyph = HubCategoryIcons.Glyph.TRASH,
                label = context.getString(R.string.hub_action_delete),
            ),
        )

        return result
    }

    private fun buildSlotView(spec: ActionSlotSpec): FrameLayout {
        val slotFrame = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = spec.label
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val matching = slots.firstOrNull { it.view === this } ?: return@setOnClickListener
                triggerSlot(matching)
            }
        }
        val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(HubCategoryIcons.createDrawable(spec.glyph, spec.iconTint))
        }
        slotFrame.addView(
            iconView,
            LayoutParams(glyphSizePx, glyphSizePx, Gravity.CENTER),
        )
        return slotFrame
    }

    private fun relayoutSlotBounds() {
        val totalCount = slots.size
        if (totalCount == 0) return

        val panelHeight = currentViewHeight().coerceAtLeast(dp(200f))
        val safeTop = topInsetPx + dp(8f)
        val safeBottom = max(safeTop + dp(120f), panelHeight - bottomInsetPx - dp(4f))
        val minDeleteGap = dp(8f)
        val availableForSlots = max(totalCount * dp(28f), safeBottom - safeTop - minDeleteGap)
        val slotHeight = (availableForSlots / totalCount).coerceIn(minSlotHeightPx, idealSlotHeightPx)

        val upperCount = totalCount - 1
        val deleteIndex = totalCount - 1

        // Anchor Delete slot at the bottom
        val deleteBottom = safeBottom
        val deleteTop = deleteBottom - slotHeight

        // Stack upper/middle actions cleanly in the upper/middle vertical column
        val upperTotalHeight = upperCount * slotHeight
        val upperRegionBottom = max(safeTop + upperTotalHeight, deleteTop - minDeleteGap)
        val extraSlack = max(0, upperRegionBottom - safeTop - upperTotalHeight)
        val upperStartTop = safeTop + (extraSlack * UPPER_COLUMN_VERTICAL_BIAS).roundToInt()

        for (i in 0 until upperCount) {
            val top = upperStartTop + i * slotHeight
            val bottom = top + slotHeight
            val slot = slots[i]
            slot.topPx = top
            slot.bottomPx = bottom
            (slot.view.layoutParams as? LayoutParams)?.let { lp ->
                lp.height = slotHeight
                lp.topMargin = top
                slot.view.layoutParams = lp
            }
            if (i > 0) {
                val div = dividerViews.getOrNull(i - 1)
                (div?.layoutParams as? LayoutParams)?.let { dlp ->
                    dlp.topMargin = top
                    div.layoutParams = dlp
                }
            }
        }

        val deleteSlot = slots[deleteIndex]
        deleteSlot.topPx = deleteTop
        deleteSlot.bottomPx = deleteBottom
        (deleteSlot.view.layoutParams as? LayoutParams)?.let { lp ->
            lp.height = slotHeight
            lp.topMargin = deleteTop
            deleteSlot.view.layoutParams = lp
        }
        if (upperCount > 0) {
            val deleteDiv = dividerViews.getOrNull(upperCount - 1)
            (deleteDiv?.layoutParams as? LayoutParams)?.let { dlp ->
                dlp.topMargin = deleteTop
                deleteDiv.layoutParams = dlp
            }
        }
    }

    private fun findSlotIndexAtLocalY(localY: Float): Int {
        val totalCount = slots.size
        if (totalCount == 0) return -1

        val upperCount = totalCount - 1
        val deleteIdx = totalCount - 1
        val deleteSlot = slots[deleteIdx]

        if (upperCount > 0) {
            val firstUpper = slots[0]
            val lastUpper = slots[upperCount - 1]
            val gapMidY = (lastUpper.bottomPx + deleteSlot.topPx) * 0.5f
            val upperRangeTop = firstUpper.topPx - hitEdgeGracePx
            val upperRangeBottom = min(lastUpper.bottomPx + hitEdgeGracePx, gapMidY)

            if (localY in upperRangeTop..upperRangeBottom) {
                val clampedY = localY.coerceIn(
                    firstUpper.topPx.toFloat(),
                    (lastUpper.bottomPx - 1).coerceAtLeast(firstUpper.topPx).toFloat(),
                )
                for (i in 0 until upperCount) {
                    val slot = slots[i]
                    if (clampedY >= slot.topPx && clampedY < slot.bottomPx) {
                        return i
                    }
                }
                return upperCount - 1
            }

            val deleteRangeTop = max(deleteSlot.topPx - hitEdgeGracePx, gapMidY)
            val deleteRangeBottom = deleteSlot.bottomPx + hitEdgeGracePx
            if (localY in deleteRangeTop..deleteRangeBottom) {
                return deleteIdx
            }
            return -1
        }

        if (localY in (deleteSlot.topPx - hitEdgeGracePx)..(deleteSlot.bottomPx + hitEdgeGracePx)) {
            return deleteIdx
        }
        return -1
    }

    private fun setHoveredSlot(newIndex: Int, playHaptic: Boolean) {
        if (newIndex == hoveredIndex) return

        if (hoveredIndex in slots.indices) {
            slots[hoveredIndex].view.setBackgroundColor(Color.TRANSPARENT)
        }

        hoveredIndex = newIndex

        if (newIndex in slots.indices) {
            val slot = slots[newIndex]
            slot.view.setBackgroundColor(accentColor)
            if (playHaptic) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            showTooltipForSlot(slot)
        } else {
            tooltipCard.visibility = GONE
        }
    }

    private fun showTooltipForSlot(slot: BoundSlot) {
        tooltipIconView.setImageDrawable(
            HubCategoryIcons.createDrawable(slot.spec.glyph, Color.WHITE),
        )
        tooltipLabelView.text = slot.spec.label
        tooltipCard.translationX = stripPanel.translationX
        alignTooltipToSlot(slot)
        tooltipCard.visibility = VISIBLE
    }

    private fun alignTooltipToSlot(slot: BoundSlot) {
        val viewW = currentViewWidth()
        val viewH = currentViewHeight()
        val maxTooltipW = max(dp(120f), viewW - stripWidthPx - dp(16f))
        tooltipCard.measure(
            MeasureSpec.makeMeasureSpec(maxTooltipW, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(dp(72f), MeasureSpec.AT_MOST),
        )
        val tipHeight = tooltipCard.measuredHeight.coerceAtLeast(dp(40f))
        val slotCenterY = (slot.topPx + slot.bottomPx) * 0.5f
        val minTop = (topInsetPx + dp(4f)).toFloat()
        val maxTop = max(minTop, (viewH - bottomInsetPx - tipHeight - dp(4f)).toFloat())
        tooltipCard.translationY = (slotCenterY - tipHeight * 0.5f).coerceIn(minTop, maxTop)
    }

    private fun triggerSlot(slot: BoundSlot) {
        val targetItem = activeItem ?: return
        val action = slot.spec.action
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        onActionTriggered?.invoke(targetItem, action)
        if (isOpen && activeItem?.id == targetItem.id) {
            close()
        }
    }

    private fun resetGestureState() {
        firstMoveRawX = Float.NaN
        startedInRightZone = false
        slidePeekEngaged = false
        downOutsideStripWhileOpen = false
        trackingDirectStripTouch = false
    }

    private fun currentViewWidth(): Int {
        return if (width > 0) width else resources.displayMetrics.widthPixels
    }

    private fun currentViewHeight(): Int {
        return if (height > 0) height else resources.displayMetrics.heightPixels
    }

    private fun dp(value: Float): Int = (value * d).roundToInt()

    companion object {
        private const val OPEN_DURATION_MS = 160L
        private const val CLOSE_DURATION_MS = 140L

        // Right ~45% of screen activates Slide-to-Peek hover (x >= 55% of width)
        private const val RIGHT_ACTIVATE_FRACTION = 0.55f
        private const val DIRECT_STRIP_CANCEL_MULTIPLIER = 1.6f
        private const val UPPER_COLUMN_VERTICAL_BIAS = 0.42f

        private const val STRIP_LEFT_BORDER_COLOR = 0xFF333842.toInt()
        private const val SLOT_DIVIDER_COLOR = 0xFF2B2F38.toInt()
        private const val TOOLTIP_BG_COLOR = 0xFF16181C.toInt()
        private const val TOOLTIP_BORDER_COLOR = 0xFF3A404B.toInt()
    }
}
