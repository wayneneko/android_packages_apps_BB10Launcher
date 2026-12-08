/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.StateSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubSource
import org.p26.bb10launcher.hub.HubWorkProfileGuard
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Authentic Dual-Mode BlackBerry 10 OS 10.3 Right-Edge Context Menu (`PEEK_STRIP`, `SCRUB_ITEM`,
 * and `EXPANDED_FULL_MENU`), working uniformly for both Hub message rows and date section headers:
 *
 * 1. [MenuMode.PEEK_STRIP] (Initial Long-Press Hold):
 *    Slides in ONLY the narrow `58dp` dark vertical icon strip (`hoveredIndex = -1`, no premature
 *    floating callout pill) while recording `(longPressRawX, longPressRawY)`.
 * 2. [MenuMode.SCRUB_ITEM] (Hold + Move Finger onto Right Strip):
 *    Entered only when the user moves onto the right strip zone (`localX >= width - 76dp`; if the
 *    hold started inside that right `76dp` zone, requires movement `hypot(dx, dy) >= touchSlop`
 *    first). Highlights the hovered slot in `#0092CC`, fires [HapticFeedbackConstants.CLOCK_TICK],
 *    and pops out the crisp leftward-protruding BB10 item callout pill (`弹出具体菜单项`). Dragging
 *    left off the strip (`localX < width - 96dp`) hides the callout; releasing over a hovered slot
 *    executes it and closes.
 * 3. [MenuMode.EXPANDED_FULL_MENU] (Immediate Release After Long-Press Without Entering Strip):
 *    When `ACTION_UP` arrives in [MenuMode.PEEK_STRIP] with total drift `< 36dp`, expands smoothly
 *    from the `58dp` strip out to `~58%` screen width (`260ms`) with a `#66000000` left dim scrim,
 *    header (`title/sender` or `date label` + `2dp #0092CC` accent rule), and full clickable action
 *    list (`localized action label` + `right-aligned action icon`). Supports item tap, scrim tap,
 *    `1:1` horizontal swipe-right dismiss, and Android predictive gesture-back.
 */
class HubContextActionStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    enum class MenuMode {
        CLOSED,
        PEEK_STRIP,
        SCRUB_ITEM,
        EXPANDED_FULL_MENU,
    }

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
        data class MarkPriorRead(val cutoffTimestampMs: Long) : ContextAction()
        data class DeletePrior(val cutoffTimestampMs: Long) : ContextAction()
    }

    private sealed class MenuTarget {
        abstract val highlightId: String?
        abstract val headerTitle: String
        abstract val headerSubtitle: String?

        data class Message(
            val item: HubItem,
            override val headerTitle: String,
            override val headerSubtitle: String?,
        ) : MenuTarget() {
            override val highlightId: String = item.id
        }

        data class DateSection(
            val cutoffTimestampMs: Long,
            val label: String,
            override val highlightId: String?,
        ) : MenuTarget() {
            override val headerTitle: String = label
            override val headerSubtitle: String? = null
        }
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
    var onDateHeaderActionTriggered: ((Long, ContextAction) -> Unit)? = null
    var onDismissed: (() -> Unit)? = null
    var priorityRuleLookup: ((HubItem) -> Boolean?)? = null

    var mode: MenuMode = MenuMode.CLOSED
        private set

    val isOpen: Boolean
        get() = mode != MenuMode.CLOSED

    val activeItemId: String?
        get() = if (isOpen) activeTarget?.highlightId else null

    private val d: Float = resources.displayMetrics.density
    private val touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val flingCloseVelocityPxPerSec: Float = 520f * d
    private val enterInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val exitInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    private val stripWidthPx: Int = dp(62.5f)
    private val stripEnterZoneWidthPx: Float = 82f * d
    private val stripScrubZoneWidthPx: Float = 104f * d
    private val expandReleaseMaxDriftPx: Float = 36f * d
    private val shadowWidthPx: Int = dp(7.5f)
    private val glyphSizePx: Int = dp(27f)
    private val tooltipIconSizePx: Int = dp(25f)
    private val idealSlotHeightPx: Int = dp(51f)
    private val minSlotHeightPx: Int = dp(30f)
    private val hitEdgeGracePx: Float = 8f * d
    private val expandedRowMinHeightPx: Int = dp(50f)
    private val menuDividerHeightPx: Int = max(2, (0.77f * d).roundToInt())

    private var currentExpandedWidthPx: Int = computeExpandedWidthPx(resources.displayMetrics.widthPixels)

    private val accentColor: Int = ContextCompat.getColor(context, R.color.bb10_accent)
    private val panelBgColor: Int = ContextCompat.getColor(context, R.color.bb10_hub_context_strip_bg)

    private val dimScrimView: View
    private val expandedDrawerSheet: LinearLayout
    private val expandedPanel: LinearLayout
    private val expandedPanelContent: LinearLayout
    private val expandedHeaderTitleView: TextView
    private val expandedHeaderSubtitleView: TextView
    private val expandedScrollView: ScrollView
    private val expandedListContainer: LinearLayout
    private val expandedRowViews = ArrayList<View>(14)

    private val stripPanel: FrameLayout
    private val slotsContainer: FrameLayout
    private val tooltipCard: LinearLayout
    private val tooltipIconView: ImageView
    private val tooltipLabelView: TextView

    private val slots = ArrayList<BoundSlot>(14)
    private val dividerViews = ArrayList<View>(14)
    private val screenLoc = IntArray(2)

    private var activeTarget: MenuTarget? = null
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var hoveredIndex: Int = -1

    // Hold-to-scrub & release-to-expand state
    private var longPressRawX: Float = Float.NaN
    private var longPressRawY: Float = 0f
    private var startedInStripZone: Boolean = false

    // Expanded drawer 1:1 rightward swipe-dismiss tracking
    private var velocityTracker: VelocityTracker? = null
    private var drawerTouchDownX: Float = 0f
    private var drawerTouchDownY: Float = 0f
    private var drawerLastTouchX: Float = 0f
    private var drawerLastTouchY: Float = 0f
    private var isDraggingExpandedRight: Boolean = false

    init {
        visibility = GONE
        clipChildren = false
        clipToPadding = false
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true

        // 1. Subtle #66000000 left-side dim scrim for EXPANDED_FULL_MENU
        dimScrimView = View(context).apply {
            setBackgroundColor(EXPANDED_SCRIM_COLOR)
            alpha = 0f
            visibility = GONE
            isClickable = true
            isFocusable = false
            setOnClickListener {
                if (mode == MenuMode.EXPANDED_FULL_MENU) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    close()
                }
            }
        }
        addView(
            dimScrimView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        // 2. Expanded ~58% Width BB10 Right Context Menu Drawer (Mode 3: EXPANDED_FULL_MENU)
        expandedDrawerSheet = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = GONE
            elevation = 10f * d
            isClickable = false
            translationX = (currentExpandedWidthPx + shadowWidthPx).toFloat()
        }
        val leftDropShadow = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x00000000, 0x22000000, 0x62000000),
            )
            isClickable = false
        }
        expandedDrawerSheet.addView(
            leftDropShadow,
            LinearLayout.LayoutParams(shadowWidthPx, LinearLayout.LayoutParams.MATCH_PARENT),
        )

        expandedPanel = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(EXPANDED_DRAWER_BG_COLOR)
            isClickable = true
        }
        val expandedLeftBorder = View(context).apply {
            setBackgroundColor(STRIP_LEFT_BORDER_COLOR)
        }
        expandedPanel.addView(
            expandedLeftBorder,
            LinearLayout.LayoutParams(1, LinearLayout.LayoutParams.MATCH_PARENT),
        )

        expandedPanelContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        val headerBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(11f))
        }
        expandedHeaderTitleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isFallbackLineSpacing = false
        }
        expandedHeaderSubtitleView = TextView(context).apply {
            setTextColor(EXPANDED_HEADER_SUBTITLE_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isFallbackLineSpacing = false
            visibility = GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(3f)
            }
        }
        headerBlock.addView(expandedHeaderTitleView)
        headerBlock.addView(expandedHeaderSubtitleView)
        expandedPanelContent.addView(
            headerBlock,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val headerAccentRule = View(context).apply {
            setBackgroundColor(accentColor)
        }
        expandedPanelContent.addView(
            headerAccentRule,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                max(2, dp(2.5f)),
            ),
        )

        expandedScrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }
        expandedListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        expandedScrollView.addView(
            expandedListContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        expandedPanelContent.addView(
            expandedScrollView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        expandedPanel.addView(expandedPanelContent)
        expandedDrawerSheet.addView(
            expandedPanel,
            LinearLayout.LayoutParams(currentExpandedWidthPx, LinearLayout.LayoutParams.MATCH_PARENT),
        )
        addView(
            expandedDrawerSheet,
            LayoutParams(
                currentExpandedWidthPx + shadowWidthPx,
                LayoutParams.MATCH_PARENT,
                Gravity.END,
            ),
        )

        // 3. Floating Specific Item Callout Pill (Mode 2: SCRUB_ITEM — "弹出具体菜单项")
        val tooltipBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2.5f * d
            setColor(TOOLTIP_BG_COLOR)
            setStroke(max(1, dp(1f)), accentColor)
        }
        tooltipCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = tooltipBg
            elevation = 12f * d
            minimumHeight = dp(48f)
            setPadding(dp(13f), 0, 0, 0)
            visibility = GONE
            isClickable = false
            isFocusable = false
        }
        tooltipIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(tooltipIconSizePx, tooltipIconSizePx).apply {
                topMargin = dp(10f)
                bottomMargin = dp(10f)
                marginEnd = dp(11f)
            }
        }
        tooltipLabelView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isFallbackLineSpacing = false
            setPadding(0, dp(10f), dp(14f), dp(10f))
        }
        val tooltipRightAccentBar = View(context).apply {
            setBackgroundColor(accentColor)
            layoutParams = LinearLayout.LayoutParams(max(3, dp(2.5f)), LinearLayout.LayoutParams.MATCH_PARENT)
        }
        tooltipCard.addView(tooltipIconView)
        tooltipCard.addView(
            tooltipLabelView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        tooltipCard.addView(tooltipRightAccentBar)
        addView(
            tooltipCard,
            LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                marginStart = dp(12f)
                marginEnd = stripWidthPx + dp(4f)
            },
        )

        // 4. Narrow Right-Edge 58dp Dark Vertical Icon Strip (Mode 1: PEEK_STRIP & Mode 2: SCRUB_ITEM)
        stripPanel = FrameLayout(context).apply {
            setBackgroundColor(panelBgColor)
            elevation = 11f * d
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

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalW = MeasureSpec.getSize(widthMeasureSpec)
        if (totalW > 0) {
            syncExpandedDrawerWidth(totalW)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        val clampedTop = topInset.coerceAtLeast(0)
        val clampedBottom = bottomInset.coerceAtLeast(0)
        val changed = topInsetPx != clampedTop || bottomInsetPx != clampedBottom
        topInsetPx = clampedTop
        bottomInsetPx = clampedBottom
        expandedPanelContent.setPadding(0, topInsetPx, 0, bottomInsetPx)
        if (changed && slots.isNotEmpty()) {
            relayoutSlotBounds()
            if (mode == MenuMode.SCRUB_ITEM && hoveredIndex in slots.indices) {
                alignTooltipToSlot(slots[hoveredIndex])
            }
        }
    }

    fun showForItem(item: HubItem, initialRawY: Float) {
        showForItem(item, Float.NaN, initialRawY)
    }

    fun showForItem(item: HubItem, initialRawX: Float, initialRawY: Float) {
        val (title, subtitle) = resolveItemHeaderStrings(item)
        showForTarget(
            target = MenuTarget.Message(
                item = item,
                headerTitle = title,
                headerSubtitle = subtitle,
            ),
            initialRawX = initialRawX,
            initialRawY = initialRawY,
        )
    }

    fun showForDateHeader(
        cutoffTimestampMs: Long,
        label: String,
        highlightId: String?,
        initialRawX: Float,
        initialRawY: Float,
    ) {
        showForTarget(
            target = MenuTarget.DateSection(
                cutoffTimestampMs = cutoffTimestampMs,
                label = label,
                highlightId = highlightId,
            ),
            initialRawX = initialRawX,
            initialRawY = initialRawY,
        )
    }

    private fun showForTarget(
        target: MenuTarget,
        initialRawX: Float,
        initialRawY: Float,
    ) {
        val wasStripAlreadyVisible =
            (mode == MenuMode.PEEK_STRIP || mode == MenuMode.SCRUB_ITEM) &&
                stripPanel.visibility == VISIBLE

        cancelAllAnimations()
        recycleVelocityTracker()
        isDraggingExpandedRight = false

        activeTarget = target
        mode = MenuMode.PEEK_STRIP

        longPressRawX = initialRawX
        longPressRawY = initialRawY
        if (!initialRawX.isNaN()) {
            val viewW = currentViewWidth()
            val (initLocalX, _) = resolveLocalCoords(initialRawX, initialRawY)
            startedInStripZone = initLocalX >= viewW - stripEnterZoneWidthPx
        } else {
            startedInStripZone = false
        }

        hoveredIndex = -1
        tooltipCard.visibility = GONE
        dimScrimView.alpha = 0f
        dimScrimView.visibility = GONE
        expandedDrawerSheet.visibility = GONE
        expandedDrawerSheet.translationX = expandedClosedTranslationX()

        syncExpandedDrawerWidth(currentViewWidth())
        rebuildMenuForTarget(target)
        relayoutSlotBounds()

        visibility = VISIBLE

        stripPanel.visibility = VISIBLE
        stripPanel.alpha = 1f
        if (!wasStripAlreadyVisible) {
            stripPanel.translationX = stripWidthPx.toFloat()
            tooltipCard.translationX = stripWidthPx.toFloat()
        }
        stripPanel.animate()
            .translationX(0f)
            .setDuration(OPEN_STRIP_DURATION_MS)
            .setInterpolator(enterInterpolator)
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
        if (mode == MenuMode.EXPANDED_FULL_MENU) {
            return false
        }

        val viewWidth = currentViewWidth()
        val (localX, localY) = resolveLocalCoords(rawX, rawY)

        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                longPressRawX = rawX
                longPressRawY = rawY
                startedInStripZone = localX >= viewWidth - stripEnterZoneWidthPx
                if (localX >= viewWidth - stripWidthPx) {
                    mode = MenuMode.SCRUB_ITEM
                    setHoveredSlot(findSlotIndexAtLocalY(localY), playHaptic = true)
                } else {
                    mode = MenuMode.PEEK_STRIP
                    setHoveredSlot(-1, playHaptic = false)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (longPressRawX.isNaN()) {
                    longPressRawX = rawX
                    startedInStripZone = localX >= viewWidth - stripEnterZoneWidthPx
                }

                if (mode == MenuMode.PEEK_STRIP) {
                    val dx = rawX - longPressRawX
                    val dy = rawY - longPressRawY
                    val drift = hypot(dx, dy)
                    val inStripEnterZone = localX >= viewWidth - stripEnterZoneWidthPx
                    val pullingAwayLeft =
                        startedInStripZone && dx < -touchSlopPx * 0.5f && abs(dx) > abs(dy)
                    if (inStripEnterZone && drift >= touchSlopPx && !pullingAwayLeft) {
                        mode = MenuMode.SCRUB_ITEM
                    }
                }

                if (mode == MenuMode.SCRUB_ITEM) {
                    if (localX >= viewWidth - stripScrubZoneWidthPx) {
                        val hitIdx = findSlotIndexAtLocalY(localY)
                        setHoveredSlot(hitIdx, playHaptic = true)
                    } else {
                        setHoveredSlot(-1, playHaptic = false)
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                when (mode) {
                    MenuMode.PEEK_STRIP -> {
                        val originX = if (longPressRawX.isNaN()) rawX else longPressRawX
                        val drift = hypot(rawX - originX, rawY - longPressRawY)
                        if (drift < expandReleaseMaxDriftPx) {
                            transitionToExpandedFullMenu()
                        } else {
                            close()
                        }
                    }

                    MenuMode.SCRUB_ITEM -> {
                        if (localX < viewWidth - stripScrubZoneWidthPx) {
                            setHoveredSlot(-1, playHaptic = false)
                        }
                        val selectedIdx = hoveredIndex
                        if (selectedIdx in slots.indices) {
                            triggerAction(slots[selectedIdx].spec.action)
                        } else {
                            close()
                        }
                    }

                    MenuMode.EXPANDED_FULL_MENU,
                    MenuMode.CLOSED,
                    -> Unit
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

    private fun transitionToExpandedFullMenu() {
        if (!isOpen || activeTarget == null) return
        val viewW = currentViewWidth()
        syncExpandedDrawerWidth(viewW)

        val visibleStripW = (stripWidthPx - stripPanel.translationX)
            .coerceIn(0f, stripWidthPx.toFloat())
        val startTx = (currentExpandedWidthPx - visibleStripW).coerceAtLeast(0f)

        setHoveredSlot(-1, playHaptic = false)
        resetGestureState()
        cancelAllAnimations()

        mode = MenuMode.EXPANDED_FULL_MENU
        expandedScrollView.scrollTo(0, 0)
        if (!hasFocus()) {
            requestFocus()
        }

        dimScrimView.alpha = 0f
        dimScrimView.visibility = VISIBLE

        expandedDrawerSheet.translationX = startTx
        expandedPanelContent.alpha = 0f
        expandedDrawerSheet.visibility = VISIBLE

        expandedDrawerSheet.animate()
            .translationX(0f)
            .setDuration(EXPAND_FULL_MENU_DURATION_MS)
            .setInterpolator(enterInterpolator)
            .withEndAction(null)
            .start()

        expandedPanelContent.animate()
            .alpha(1f)
            .setStartDelay(25L)
            .setDuration(EXPAND_FULL_MENU_DURATION_MS - 35L)
            .setInterpolator(enterInterpolator)
            .start()

        dimScrimView.animate()
            .alpha(1f)
            .setDuration(EXPAND_FULL_MENU_DURATION_MS)
            .setInterpolator(enterInterpolator)
            .start()

        stripPanel.animate()
            .alpha(0f)
            .setDuration(140L)
            .setInterpolator(enterInterpolator)
            .setUpdateListener(null)
            .withEndAction {
                if (mode == MenuMode.EXPANDED_FULL_MENU) {
                    stripPanel.visibility = GONE
                }
            }
            .start()
    }

    fun close() {
        if (!isOpen) return
        val closingMode = mode
        mode = MenuMode.CLOSED
        activeTarget = null
        setHoveredSlot(-1, playHaptic = false)
        resetGestureState()
        isDraggingExpandedRight = false
        recycleVelocityTracker()
        parent?.requestDisallowInterceptTouchEvent(false)
        cancelAllAnimations()
        onDismissed?.invoke()

        if (closingMode == MenuMode.EXPANDED_FULL_MENU) {
            stripPanel.visibility = GONE
            stripPanel.alpha = 0f
            val targetTx = expandedClosedTranslationX()
            val remainingFraction = if (targetTx > 0f) {
                ((targetTx - expandedDrawerSheet.translationX) / targetTx).coerceIn(0f, 1f)
            } else {
                1f
            }
            val duration = (CLOSE_EXPANDED_DURATION_MS * remainingFraction)
                .toLong()
                .coerceIn(95L, CLOSE_EXPANDED_DURATION_MS)

            dimScrimView.animate()
                .alpha(0f)
                .setDuration(duration)
                .setInterpolator(exitInterpolator)
                .start()

            expandedDrawerSheet.animate()
                .translationX(targetTx)
                .setDuration(duration)
                .setInterpolator(exitInterpolator)
                .withEndAction {
                    if (!isOpen) {
                        resetClosedVisualsImmediate()
                    }
                }
                .start()
        } else {
            expandedDrawerSheet.visibility = GONE
            dimScrimView.visibility = GONE
            stripPanel.animate()
                .translationX(stripWidthPx.toFloat())
                .setDuration(CLOSE_STRIP_DURATION_MS)
                .setInterpolator(exitInterpolator)
                .setUpdateListener(null)
                .withEndAction {
                    if (!isOpen) {
                        resetClosedVisualsImmediate()
                    }
                }
                .start()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!isOpen) return false
        parent?.requestDisallowInterceptTouchEvent(true)
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!isOpen) return super.onInterceptTouchEvent(ev)

        if (mode == MenuMode.PEEK_STRIP || mode == MenuMode.SCRUB_ITEM) {
            return true
        }

        // In EXPANDED_FULL_MENU, let taps & vertical scrolling flow to child rows / dimScrimView
        // unless the user drags horizontally rightward to swipe-dismiss the drawer 1:1.
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetVelocityTracker(ev)
                drawerTouchDownX = ev.x
                drawerTouchDownY = ev.y
                drawerLastTouchX = ev.x
                drawerLastTouchY = ev.y
                isDraggingExpandedRight = false
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.x - drawerTouchDownX
                val dy = ev.y - drawerTouchDownY
                drawerLastTouchX = ev.x
                drawerLastTouchY = ev.y
                if (!isDraggingExpandedRight &&
                    dx > touchSlopPx &&
                    dx > abs(dy) * 1.1f
                ) {
                    isDraggingExpandedRight = true
                    cancelAllAnimations()
                    settleExpandedVisualLayerAfterCancel()
                    return true
                }
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL,
            -> {
                isDraggingExpandedRight = false
                recycleVelocityTracker()
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isOpen) return false

        if (mode == MenuMode.PEEK_STRIP || mode == MenuMode.SCRUB_ITEM) {
            return handleContinuousGesture(event.rawX, event.rawY, event.actionMasked)
        }

        // Mode 3: EXPANDED_FULL_MENU 1:1 horizontal swipe-right dismiss
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetVelocityTracker(event)
                drawerTouchDownX = event.x
                drawerTouchDownY = event.y
                drawerLastTouchX = event.x
                drawerLastTouchY = event.y
                isDraggingExpandedRight = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val stepDx = event.x - drawerLastTouchX
                drawerLastTouchX = event.x
                drawerLastTouchY = event.y

                if (!isDraggingExpandedRight) {
                    val dx = event.x - drawerTouchDownX
                    val dy = event.y - drawerTouchDownY
                    if (dx > touchSlopPx && dx > abs(dy) * 1.1f) {
                        isDraggingExpandedRight = true
                        cancelAllAnimations()
                        settleExpandedVisualLayerAfterCancel()
                    }
                }

                if (isDraggingExpandedRight) {
                    val maxTx = expandedClosedTranslationX().coerceAtLeast(1f)
                    val nextTx = (expandedDrawerSheet.translationX + stepDx).coerceIn(0f, maxTx)
                    expandedDrawerSheet.translationX = nextTx
                    dimScrimView.alpha = (1f - nextTx / maxTx).coerceIn(0f, 1f)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                recycleVelocityTracker()

                if (isDraggingExpandedRight) {
                    isDraggingExpandedRight = false
                    val shouldClose = vx > flingCloseVelocityPxPerSec ||
                        (vx >= -flingCloseVelocityPxPerSec &&
                            expandedDrawerSheet.translationX > currentExpandedWidthPx * 0.25f)
                    if (shouldClose) {
                        close()
                    } else {
                        snapExpandedOpen()
                    }
                } else if (event.x < currentViewWidth() - currentExpandedWidthPx) {
                    close()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                if (isDraggingExpandedRight) {
                    isDraggingExpandedRight = false
                    if (expandedDrawerSheet.translationX > currentExpandedWidthPx * 0.5f) {
                        close()
                    } else {
                        snapExpandedOpen()
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun onPredictiveBackProgressed(progress: Float) {
        if (!isOpen) return
        val clamped = progress.coerceIn(0f, 1f)
        if (mode == MenuMode.EXPANDED_FULL_MENU) {
            if (isDraggingExpandedRight) return
            cancelAllAnimations()
            settleExpandedVisualLayerAfterCancel()
            val maxTx = expandedClosedTranslationX().coerceAtLeast(1f)
            val tx = (clamped * maxTx * 0.65f).coerceIn(0f, maxTx)
            expandedDrawerSheet.translationX = tx
            dimScrimView.alpha = (1f - tx / maxTx).coerceIn(0f, 1f)
        } else {
            stripPanel.animate().cancel()
            val tx = (clamped * stripWidthPx * 0.65f).coerceIn(0f, stripWidthPx.toFloat())
            stripPanel.translationX = tx
            tooltipCard.translationX = tx
        }
    }

    fun onPredictiveBackCancelled() {
        if (!isOpen) return
        if (mode == MenuMode.EXPANDED_FULL_MENU) {
            if (!isDraggingExpandedRight) {
                snapExpandedOpen()
            }
        } else {
            stripPanel.animate().cancel()
            stripPanel.animate()
                .translationX(0f)
                .setDuration(140L)
                .setInterpolator(enterInterpolator)
                .setUpdateListener {
                    tooltipCard.translationX = stripPanel.translationX
                }
                .withEndAction {
                    tooltipCard.translationX = 0f
                }
                .start()
        }
    }

    override fun focusSearch(focused: View?, direction: Int): View {
        val candidate = super.focusSearch(focused, direction)
        if (!isOpen) {
            return candidate ?: (focused ?: this)
        }
        if (candidate != null && isDescendantOfThis(candidate)) {
            return candidate
        }
        return focused?.takeIf { isDescendantOfThis(it) }
            ?: expandedRowViews.firstOrNull()?.takeIf { mode == MenuMode.EXPANDED_FULL_MENU }
            ?: this
    }

    private fun isDescendantOfThis(view: View): Boolean {
        var cur: View? = view
        while (cur != null) {
            if (cur === this) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun ensureExpandedRowVisible(row: View) {
        val viewportH = expandedScrollView.height
        if (viewportH <= 0) return
        val curY = expandedScrollView.scrollY
        if (row.top < curY) {
            expandedScrollView.smoothScrollTo(0, row.top)
        } else if (row.bottom > curY + viewportH) {
            expandedScrollView.smoothScrollTo(0, row.bottom - viewportH)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isOpen && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_ESCAPE -> {
                    close()
                    return true
                }

                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_TAB,
                -> {
                    return true
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (mode == MenuMode.EXPANDED_FULL_MENU) {
                        if (expandedRowViews.isNotEmpty()) {
                            val currentFocused = findFocus()
                            val curIdx = expandedRowViews.indexOf(currentFocused)
                            val nextIdx = if (curIdx < 0) {
                                0
                            } else {
                                (curIdx + 1).coerceAtMost(expandedRowViews.lastIndex)
                            }
                            expandedRowViews[nextIdx].let { target ->
                                target.requestFocus()
                                ensureExpandedRowVisible(target)
                            }
                        }
                        return true
                    } else if (slots.isNotEmpty()) {
                        mode = MenuMode.SCRUB_ITEM
                        val next = (hoveredIndex + 1).coerceIn(0, slots.lastIndex)
                        setHoveredSlot(next, playHaptic = true)
                        return true
                    }
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (mode == MenuMode.EXPANDED_FULL_MENU) {
                        if (expandedRowViews.isNotEmpty()) {
                            val currentFocused = findFocus()
                            val curIdx = expandedRowViews.indexOf(currentFocused)
                            val prevIdx = if (curIdx < 0) {
                                expandedRowViews.lastIndex
                            } else {
                                (curIdx - 1).coerceAtLeast(0)
                            }
                            expandedRowViews[prevIdx].let { target ->
                                target.requestFocus()
                                ensureExpandedRowVisible(target)
                            }
                        }
                        return true
                    } else if (slots.isNotEmpty()) {
                        mode = MenuMode.SCRUB_ITEM
                        val prev = if (hoveredIndex <= 0) 0 else hoveredIndex - 1
                        setHoveredSlot(prev, playHaptic = true)
                        return true
                    }
                }

                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_DPAD_CENTER,
                -> {
                    if (mode != MenuMode.EXPANDED_FULL_MENU && hoveredIndex in slots.indices) {
                        triggerAction(slots[hoveredIndex].spec.action)
                        return true
                    }
                }
            }
        }
        if (isOpen && event.action == KeyEvent.ACTION_UP) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_TAB,
                -> return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            syncExpandedDrawerWidth(w)
            if (slots.isNotEmpty()) {
                relayoutSlotBounds()
                if (mode == MenuMode.SCRUB_ITEM && hoveredIndex in slots.indices) {
                    alignTooltipToSlot(slots[hoveredIndex])
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        val wasOpen = isOpen
        cancelAllAnimations()
        recycleVelocityTracker()
        isDraggingExpandedRight = false
        setHoveredSlot(-1, playHaptic = false)
        resetGestureState()
        if (wasOpen) {
            mode = MenuMode.CLOSED
            activeTarget = null
            parent?.requestDisallowInterceptTouchEvent(false)
            onDismissed?.invoke()
        }
        resetClosedVisualsImmediate()
        super.onDetachedFromWindow()
    }

    private fun resetClosedVisualsImmediate() {
        expandedDrawerSheet.visibility = GONE
        expandedDrawerSheet.translationX = expandedClosedTranslationX()
        dimScrimView.visibility = GONE
        dimScrimView.alpha = 0f
        stripPanel.visibility = GONE
        stripPanel.translationX = stripWidthPx.toFloat()
        tooltipCard.visibility = GONE
        visibility = GONE
    }

    private fun settleExpandedVisualLayerAfterCancel() {
        stripPanel.visibility = GONE
        stripPanel.alpha = 0f
        expandedPanelContent.alpha = 1f
    }

    private fun snapExpandedOpen() {
        cancelAllAnimations()
        settleExpandedVisualLayerAfterCancel()
        expandedDrawerSheet.animate()
            .translationX(0f)
            .setDuration(170L)
            .setInterpolator(enterInterpolator)
            .start()
        dimScrimView.animate()
            .alpha(1f)
            .setDuration(170L)
            .setInterpolator(enterInterpolator)
            .start()
    }

    private fun cancelAllAnimations() {
        stripPanel.animate().setUpdateListener(null).withEndAction(null).cancel()
        expandedDrawerSheet.animate().withEndAction(null).cancel()
        expandedPanelContent.animate().cancel()
        dimScrimView.animate().cancel()
    }

    private fun syncExpandedDrawerWidth(totalWidth: Int) {
        if (totalWidth <= 0) return
        val targetW = computeExpandedWidthPx(totalWidth)
        if (targetW != currentExpandedWidthPx) {
            val closedOrNotExpanded = mode != MenuMode.EXPANDED_FULL_MENU
            currentExpandedWidthPx = targetW
            (expandedPanel.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = targetW
                expandedPanel.layoutParams = lp
            }
            (expandedDrawerSheet.layoutParams as? LayoutParams)?.let { lp ->
                lp.width = targetW + shadowWidthPx
                expandedDrawerSheet.layoutParams = lp
            }
            if (closedOrNotExpanded) {
                expandedDrawerSheet.translationX = expandedClosedTranslationX()
            }
        }
    }

    private fun computeExpandedWidthPx(totalWidth: Int): Int {
        return (totalWidth * EXPANDED_WIDTH_FRACTION)
            .roundToInt()
            .coerceAtLeast(dp(210f))
    }

    private fun expandedClosedTranslationX(): Float {
        return (currentExpandedWidthPx + shadowWidthPx).toFloat()
    }

    private fun resolveItemHeaderStrings(item: HubItem): Pair<String, String?> {
        val isCallRow = item.source == HubSource.CALL ||
            item.category == HubCategory.MISSED_CALL ||
            item.category == HubCategory.CALL
        val primary = item.title.ifBlank {
            item.appName.ifBlank {
                context.getString(
                    if (isCallRow) R.string.hub_unknown_caller else R.string.hub_unknown_sender,
                )
            }
        }
        val secondaryCandidate = item.subText.trim().takeIf { it.isNotEmpty() && it != primary }
            ?: item.body.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?.takeIf { it != primary }
        return primary to secondaryCandidate
    }

    private fun rebuildMenuForTarget(target: MenuTarget) {
        slots.clear()
        dividerViews.clear()
        slotsContainer.removeAllViews()
        expandedRowViews.clear()
        expandedListContainer.removeAllViews()

        expandedHeaderTitleView.text = target.headerTitle
        val subtitle = target.headerSubtitle
        if (!subtitle.isNullOrBlank()) {
            expandedHeaderSubtitleView.text = subtitle
            expandedHeaderSubtitleView.visibility = VISIBLE
        } else {
            expandedHeaderSubtitleView.text = ""
            expandedHeaderSubtitleView.visibility = GONE
        }

        val specs = when (target) {
            is MenuTarget.Message -> buildMessageActionSpecs(target.item)
            is MenuTarget.DateSection -> buildDateHeaderActionSpecs(target.cutoffTimestampMs)
        }

        for ((index, spec) in specs.withIndex()) {
            val slotView = buildSlotView(spec)
            slotsContainer.addView(
                slotView,
                LayoutParams(LayoutParams.MATCH_PARENT, idealSlotHeightPx, Gravity.TOP),
            )
            slots.add(BoundSlot(spec = spec, view = slotView))

            if (index > 0) {
                val divider = View(context).apply {
                    setBackgroundColor(SLOT_DIVIDER_COLOR)
                }
                slotsContainer.addView(
                    divider,
                    LayoutParams(LayoutParams.MATCH_PARENT, menuDividerHeightPx, Gravity.TOP),
                )
                dividerViews.add(divider)
            }

            val expandedRow = buildExpandedMenuRow(spec)
            expandedRowViews.add(expandedRow)
            expandedListContainer.addView(
                expandedRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            expandedListContainer.addView(
                View(context).apply {
                    setBackgroundColor(EXPANDED_ROW_DIVIDER_COLOR)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        menuDividerHeightPx,
                    )
                },
            )
        }
    }

    private fun buildDateHeaderActionSpecs(cutoffTimestampMs: Long): List<ActionSlotSpec> {
        return listOf(
            ActionSlotSpec(
                action = ContextAction.MarkPriorRead(cutoffTimestampMs),
                glyph = HubCategoryIcons.Glyph.MARK_READ,
                label = context.getString(R.string.hub_menu_mark_prior_read),
            ),
            ActionSlotSpec(
                action = ContextAction.DeletePrior(cutoffTimestampMs),
                glyph = HubCategoryIcons.Glyph.TRASH,
                label = context.getString(R.string.hub_menu_delete_prior),
            ),
        )
    }

    private fun buildMessageActionSpecs(item: HubItem): List<ActionSlotSpec> {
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

        // 4. Contact actions (Call / SendSms / AddContact)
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
                triggerAction(spec.action)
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

    private fun buildExpandedMenuRow(spec: ActionSlotSpec): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = expandedRowMinHeightPx
            background = createExpandedRowSelector()
            contentDescription = spec.label
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                triggerAction(spec.action)
            }
        }

        val labelView = TextView(context).apply {
            text = spec.label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isFallbackLineSpacing = false
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginEnd = dp(12f)
            }
        }

        val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(HubCategoryIcons.createDrawable(spec.glyph, spec.iconTint))
            layoutParams = LinearLayout.LayoutParams(glyphSizePx, glyphSizePx)
        }

        row.addView(labelView)
        row.addView(iconView)
        return row
    }

    private fun createExpandedRowSelector(): Drawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(accentColor)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(0x380092CC)
            setStroke(max(1, dp(1.5f)), accentColor)
        }
        val idle = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.TRANSPARENT)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(StateSet.WILD_CARD, idle)
        }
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

        // Anchor Delete / DeletePrior slot at the bottom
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

        if (newIndex in slots.indices && mode == MenuMode.SCRUB_ITEM) {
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
            HubCategoryIcons.createDrawable(slot.spec.glyph, slot.spec.iconTint),
        )
        tooltipLabelView.text = slot.spec.label
        tooltipCard.translationX = stripPanel.translationX
        alignTooltipToSlot(slot)
        tooltipCard.visibility = VISIBLE
    }

    private fun alignTooltipToSlot(slot: BoundSlot) {
        val viewW = currentViewWidth()
        val viewH = currentViewHeight()
        val maxTooltipW = max(dp(120f), viewW - stripWidthPx - dp(20f))
        tooltipLabelView.maxWidth = max(dp(72f), maxTooltipW - dp(48f))
        tooltipCard.measure(
            MeasureSpec.makeMeasureSpec(maxTooltipW, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(dp(84f), MeasureSpec.AT_MOST),
        )
        val tipHeight = tooltipCard.measuredHeight.coerceAtLeast(dp(48f))
        val slotCenterY = (slot.topPx + slot.bottomPx) * 0.5f
        val minTop = (topInsetPx + dp(4f)).toFloat()
        val maxTop = max(minTop, (viewH - bottomInsetPx - tipHeight - dp(4f)).toFloat())
        tooltipCard.translationY = (slotCenterY - tipHeight * 0.5f).coerceIn(minTop, maxTop)
    }

    private fun triggerAction(action: ContextAction) {
        val target = activeTarget ?: return
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        close()
        when (target) {
            is MenuTarget.Message -> onActionTriggered?.invoke(target.item, action)
            is MenuTarget.DateSection -> onDateHeaderActionTriggered?.invoke(target.cutoffTimestampMs, action)
        }
    }

    private fun resolveLocalCoords(rawX: Float, rawY: Float): Pair<Float, Float> {
        val anchorView: View = if (width > 0 && height > 0) {
            this
        } else {
            (parent as? View) ?: this
        }
        anchorView.getLocationOnScreen(screenLoc)
        return (rawX - screenLoc[0]) to (rawY - screenLoc[1])
    }

    private fun resetGestureState() {
        longPressRawX = Float.NaN
        longPressRawY = 0f
        startedInStripZone = false
    }

    private fun resetVelocityTracker(ev: MotionEvent) {
        velocityTracker?.clear() ?: run {
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(ev)
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun currentViewWidth(): Int {
        if (width > 0) return width
        val parentW = (parent as? View)?.width ?: 0
        return if (parentW > 0) parentW else resources.displayMetrics.widthPixels
    }

    private fun currentViewHeight(): Int {
        if (height > 0) return height
        val parentH = (parent as? View)?.height ?: 0
        return if (parentH > 0) parentH else resources.displayMetrics.heightPixels
    }

    private fun dp(value: Float): Int = (value * d).roundToInt()

    companion object {
        private const val OPEN_STRIP_DURATION_MS = 180L
        private const val CLOSE_STRIP_DURATION_MS = 160L
        private const val EXPAND_FULL_MENU_DURATION_MS = 260L
        private const val CLOSE_EXPANDED_DURATION_MS = 220L

        private const val EXPANDED_WIDTH_FRACTION = 0.554f
        private const val UPPER_COLUMN_VERTICAL_BIAS = 0.42f

        private const val EXPANDED_SCRIM_COLOR = 0x66000000
        private const val EXPANDED_DRAWER_BG_COLOR = 0xFF14161A.toInt()
        private const val EXPANDED_HEADER_SUBTITLE_COLOR = 0xFFA2AAB5.toInt()
        private const val EXPANDED_ROW_DIVIDER_COLOR = 0xFF222222.toInt()
        private const val STRIP_LEFT_BORDER_COLOR = 0xFF333842.toInt()
        private const val SLOT_DIVIDER_COLOR = 0xFF222222.toInt()
        private const val TOOLTIP_BG_COLOR = 0xFF14161A.toInt()
    }
}
