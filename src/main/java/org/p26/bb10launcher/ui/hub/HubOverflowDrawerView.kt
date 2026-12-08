/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.StateSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Authentic BlackBerry 10 OS 10.3 Right Overflow Menu Drawer
 * (`IMG_20261124_220511_102151.png` + Video `00:04`, `01:00`, `01:01`).
 *
 * Visuals & Mechanics:
 * - Does NOT dim and does NOT push the left side: left ~44.6% is a transparent tap-to-close hit
 *   area; right ~55.4% (`panelWidth`) is pure `#FF000000` black with a subtle `12dp` left-edge
 *   drop shadow, top black spacer (`~44dp`), `1px #222222` dividers, and 8 `48dp` rows featuring
 *   white `HubCategoryIcons` glyphs, white `14sp` labels, and `#9E9E9E` `11sp` P26 physical
 *   keyboard shortcut badges in the upper-right corner.
 * - Supports 1-finger and 2-finger rightward drag/swipe to slide the drawer closed smoothly
 *   (`Video 01:01`), claiming `parent?.requestDisallowInterceptTouchEvent(true)` while open.
 */
class HubOverflowDrawerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    enum class Action {
        GO_TOP,
        GO_BOTTOM,
        MARK_ALL_READ,
        COMPOSE,
        SEARCH,
        ATTACHMENTS,
        EMAIL_ACCOUNTS,
        SETTINGS,
        REFRESH,
        SELECT_MORE,
    }

    private data class MenuRowSpec(
        @param:StringRes val labelRes: Int,
        val glyph: HubCategoryIcons.Glyph,
        val shortcut: String,
        val action: Action,
    )

    var onActionSelected: ((Action) -> Unit)? = null
    var onOpenStateChanged: ((Boolean) -> Unit)? = null

    var isOpen: Boolean = false
        private set

    private val d: Float = resources.displayMetrics.density
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val flingCloseVelocityPxPerSec: Float = 520f * d
    private val decelerate = DecelerateInterpolator()

    private val shadowWidthPx: Int = dp(7.5f)
    private val topSpacerHeightPx: Int = dp(64f)
    private val rowHeightPx: Int = dp(50f)
    private val rowDividerHeightPx: Int = maxOf(2, (0.77f * d).roundToInt())

    private var currentPanelWidthPx: Int =
        (resources.displayMetrics.widthPixels * PANEL_WIDTH_FRACTION).roundToInt().coerceAtLeast(dp(180f))

    private val tapDismissBackdrop: View
    private val drawerSheet: LinearLayout
    private val panel: LinearLayout
    private val scrollView: ScrollView

    private var velocityTracker: VelocityTracker? = null
    private var lastCentroidX: Float = 0f
    private var lastCentroidY: Float = 0f
    private var accumDx: Float = 0f
    private var accumDy: Float = 0f
    private var isDraggingRight: Boolean = false

    init {
        visibility = GONE
        isClickable = true
        isFocusable = false

        val pureBlack = ContextCompat.getColor(context, R.color.bb10_hub_drawer_bg)
        val dividerColor = ContextCompat.getColor(context, R.color.bb10_hub_drawer_divider)
        val selectedColor = ContextCompat.getColor(context, R.color.bb10_hub_drawer_selected)
        val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)

        // Left ~44.6% transparent tap-to-close hit area (zero dim scrim)
        tapDismissBackdrop = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { close() }
        }
        addView(
            tapDismissBackdrop,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        // Sliding right sheet: [12dp left-edge drop shadow] + [55.4% pure-black menu panel]
        drawerSheet = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            isClickable = false
            translationX = (currentPanelWidthPx + shadowWidthPx).toFloat()
        }

        val leftDropShadow = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x00000000, 0x1E000000, 0x58000000),
            )
            isClickable = false
        }
        drawerSheet.addView(
            leftDropShadow,
            LinearLayout.LayoutParams(shadowWidthPx, LinearLayout.LayoutParams.MATCH_PARENT),
        )

        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pureBlack)
            isClickable = true
        }

        scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Top ~44dp pure-black spacer
        val topSpacer = View(context).apply {
            setBackgroundColor(pureBlack)
        }
        listContainer.addView(
            topSpacer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, topSpacerHeightPx),
        )

        // Top 1px #222222 divider
        listContainer.addView(createHorizontalDivider(dividerColor))

        val specs = listOf(
            MenuRowSpec(
                labelRes = R.string.hub_menu_go_top,
                glyph = HubCategoryIcons.Glyph.GO_TOP,
                shortcut = "T",
                action = Action.GO_TOP,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_menu_go_bottom,
                glyph = HubCategoryIcons.Glyph.GO_BOTTOM,
                shortcut = "B",
                action = Action.GO_BOTTOM,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_action_mark_all_read,
                glyph = HubCategoryIcons.Glyph.MARK_READ,
                shortcut = "M",
                action = Action.MARK_ALL_READ,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_bar_compose,
                glyph = HubCategoryIcons.Glyph.COMPOSE,
                shortcut = "C",
                action = Action.COMPOSE,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_bar_search,
                glyph = HubCategoryIcons.Glyph.SEARCH,
                shortcut = "S",
                action = Action.SEARCH,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_drawer_attachments,
                glyph = HubCategoryIcons.Glyph.PAPERCLIP,
                shortcut = "A",
                action = Action.ATTACHMENTS,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_drawer_email_accounts,
                glyph = HubCategoryIcons.Glyph.EMAIL_ENVELOPE,
                shortcut = "",
                action = Action.EMAIL_ACCOUNTS,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_drawer_settings,
                glyph = HubCategoryIcons.Glyph.SETTINGS_GEAR,
                shortcut = "",
                action = Action.SETTINGS,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_menu_refresh,
                glyph = HubCategoryIcons.Glyph.REFRESH,
                shortcut = "",
                action = Action.REFRESH,
            ),
            MenuRowSpec(
                labelRes = R.string.hub_menu_select_more,
                glyph = HubCategoryIcons.Glyph.SELECT_MORE,
                shortcut = "",
                action = Action.SELECT_MORE,
            ),
        )

        for (spec in specs) {
            listContainer.addView(
                buildMenuRow(
                    spec = spec,
                    selectedColor = selectedColor,
                    accentColor = accentColor,
                ),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, rowHeightPx),
            )
            listContainer.addView(createHorizontalDivider(dividerColor))
        }

        scrollView.addView(
            listContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        panel.addView(
            scrollView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        drawerSheet.addView(
            panel,
            LinearLayout.LayoutParams(currentPanelWidthPx, LinearLayout.LayoutParams.MATCH_PARENT),
        )

        addView(
            drawerSheet,
            LayoutParams(
                currentPanelWidthPx + shadowWidthPx,
                LayoutParams.MATCH_PARENT,
                Gravity.END,
            ),
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalWidth = MeasureSpec.getSize(widthMeasureSpec)
        if (totalWidth > 0) {
            val targetPanelWidth = (totalWidth * PANEL_WIDTH_FRACTION)
                .roundToInt()
                .coerceAtLeast(dp(180f))
            if (targetPanelWidth != currentPanelWidthPx) {
                val wasClosed = !isOpen
                currentPanelWidthPx = targetPanelWidth
                (panel.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    lp.width = targetPanelWidth
                    panel.layoutParams = lp
                }
                (drawerSheet.layoutParams as? LayoutParams)?.let { lp ->
                    lp.width = targetPanelWidth + shadowWidthPx
                    drawerSheet.layoutParams = lp
                }
                if (wasClosed) {
                    drawerSheet.translationX = closedTranslationX()
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        panel.setPadding(0, topInset.coerceAtLeast(0), 0, bottomInset.coerceAtLeast(0))
    }

    fun open() {
        if (isOpen) return
        isOpen = true
        isDraggingRight = false
        visibility = VISIBLE
        scrollView.scrollTo(0, 0)
        onOpenStateChanged?.invoke(true)

        drawerSheet.animate().cancel()
        if (drawerSheet.translationX <= 1f) {
            drawerSheet.translationX = closedTranslationX()
        }
        drawerSheet.animate()
            .translationX(0f)
            .setDuration(OPEN_DURATION_MS)
            .setInterpolator(decelerate)
            .withEndAction(null)
            .start()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        isDraggingRight = false
        recycleVelocityTracker()
        parent?.requestDisallowInterceptTouchEvent(false)
        onOpenStateChanged?.invoke(false)

        val targetTx = closedTranslationX()
        val remainingFraction = if (targetTx > 0f) {
            ((targetTx - drawerSheet.translationX) / targetTx).coerceIn(0f, 1f)
        } else {
            1f
        }
        val duration = (CLOSE_DURATION_MS * remainingFraction).toLong().coerceIn(90L, CLOSE_DURATION_MS)

        drawerSheet.animate().cancel()
        drawerSheet.animate()
            .translationX(targetTx)
            .setDuration(duration)
            .setInterpolator(decelerate)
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
        if (!isOpen) return super.onInterceptTouchEvent(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetVelocityTracker(ev)
                lastCentroidX = centroidX(ev)
                lastCentroidY = centroidY(ev)
                accumDx = 0f
                accumDy = 0f
                isDraggingRight = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                velocityTracker?.addMovement(ev)
                lastCentroidX = centroidX(ev)
                lastCentroidY = centroidY(ev)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                velocityTracker?.addMovement(ev)
                lastCentroidX = centroidX(ev, ev.actionIndex)
                lastCentroidY = centroidY(ev, ev.actionIndex)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val cx = centroidX(ev)
                val cy = centroidY(ev)
                val stepDx = cx - lastCentroidX
                val stepDy = cy - lastCentroidY
                lastCentroidX = cx
                lastCentroidY = cy
                accumDx += stepDx
                accumDy += stepDy

                if (!isDraggingRight &&
                    accumDx > touchSlop &&
                    accumDx > abs(accumDy) * 1.1f
                ) {
                    isDraggingRight = true
                    drawerSheet.animate().cancel()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDraggingRight = false
                recycleVelocityTracker()
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isOpen) return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetVelocityTracker(ev)
                lastCentroidX = centroidX(ev)
                lastCentroidY = centroidY(ev)
                accumDx = 0f
                accumDy = 0f
                isDraggingRight = false
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                velocityTracker?.addMovement(ev)
                lastCentroidX = centroidX(ev)
                lastCentroidY = centroidY(ev)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                velocityTracker?.addMovement(ev)
                lastCentroidX = centroidX(ev, ev.actionIndex)
                lastCentroidY = centroidY(ev, ev.actionIndex)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val cx = centroidX(ev)
                val cy = centroidY(ev)
                val stepDx = cx - lastCentroidX
                val stepDy = cy - lastCentroidY
                lastCentroidX = cx
                lastCentroidY = cy
                accumDx += stepDx
                accumDy += stepDy

                if (!isDraggingRight &&
                    accumDx > touchSlop &&
                    accumDx > abs(accumDy) * 1.1f
                ) {
                    isDraggingRight = true
                    drawerSheet.animate().cancel()
                }

                if (isDraggingRight) {
                    val nextTx = (drawerSheet.translationX + stepDx)
                        .coerceIn(0f, closedTranslationX())
                    drawerSheet.translationX = nextTx
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                recycleVelocityTracker()

                if (isDraggingRight) {
                    isDraggingRight = false
                    val shouldClose = drawerSheet.translationX > currentPanelWidthPx * 0.26f ||
                        vx > flingCloseVelocityPxPerSec
                    if (shouldClose) {
                        close()
                    } else {
                        snapOpen()
                    }
                } else if (ev.x < width - currentPanelWidthPx) {
                    close()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                if (isDraggingRight) {
                    isDraggingRight = false
                    if (drawerSheet.translationX > currentPanelWidthPx * 0.5f) {
                        close()
                    } else {
                        snapOpen()
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    fun onPredictiveBackProgressed(progress: Float) {
        if (!isOpen || isDraggingRight) return
        drawerSheet.animate().cancel()
        val maxTx = closedTranslationX()
        drawerSheet.translationX = (progress.coerceIn(0f, 1f) * maxTx * 0.55f).coerceIn(0f, maxTx)
    }

    fun onPredictiveBackCancelled() {
        if (!isOpen || isDraggingRight) return
        snapOpen()
    }

    override fun onDetachedFromWindow() {
        drawerSheet.animate().cancel()
        recycleVelocityTracker()
        super.onDetachedFromWindow()
    }

    private fun snapOpen() {
        drawerSheet.animate().cancel()
        drawerSheet.animate()
            .translationX(0f)
            .setDuration(160L)
            .setInterpolator(decelerate)
            .withEndAction(null)
            .start()
    }

    private fun buildMenuRow(
        spec: MenuRowSpec,
        selectedColor: Int,
        accentColor: Int,
    ): FrameLayout {
        val labelText = context.getString(spec.labelRes)
        val row = FrameLayout(context).apply {
            background = createRowSelectorDrawable(selectedColor, accentColor)
            contentDescription = if (spec.shortcut.isNotEmpty()) {
                "$labelText (${spec.shortcut})"
            } else {
                labelText
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close()
                onActionSelected?.invoke(spec.action)
            }
        }

        val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(HubCategoryIcons.createDrawable(spec.glyph, Color.WHITE))
        }
        row.addView(
            iconView,
            LayoutParams(dp(27f), dp(27f), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                marginStart = dp(15f)
            },
        )

        val titleView = TextView(context).apply {
            text = labelText
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            titleView,
            LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            ).apply {
                marginStart = dp(56.5f)
                marginEnd = if (spec.shortcut.isNotEmpty()) dp(28f) else dp(14f)
            },
        )

        if (spec.shortcut.isNotEmpty()) {
            val shortcutBadge = TextView(context).apply {
                text = spec.shortcut
                setTextColor(SHORTCUT_BADGE_COLOR)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                includeFontPadding = false
                isFallbackLineSpacing = false
            }
            row.addView(
                shortcutBadge,
                LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    topMargin = dp(5f)
                    marginEnd = dp(8f)
                },
            )
        }

        return row
    }

    private fun createHorizontalDivider(color: Int): View {
        return View(context).apply {
            setBackgroundColor(color)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                rowDividerHeightPx,
            )
        }
    }

    private fun createRowSelectorDrawable(selectedColor: Int, accentColor: Int): Drawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(selectedColor)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(0x330092CC)
            setStroke(maxOf(1, dp(1.5f)), accentColor)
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

    private fun closedTranslationX(): Float = (currentPanelWidthPx + shadowWidthPx).toFloat()

    private fun centroidX(ev: MotionEvent, excludeIndex: Int = -1): Float {
        var sum = 0f
        var count = 0
        for (i in 0 until ev.pointerCount) {
            if (i == excludeIndex) continue
            sum += ev.getX(i)
            count++
        }
        return if (count > 0) sum / count else ev.x
    }

    private fun centroidY(ev: MotionEvent, excludeIndex: Int = -1): Float {
        var sum = 0f
        var count = 0
        for (i in 0 until ev.pointerCount) {
            if (i == excludeIndex) continue
            sum += ev.getY(i)
            count++
        }
        return if (count > 0) sum / count else ev.y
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

    private fun dp(value: Float): Int = (value * d).roundToInt()

    companion object {
        private const val PANEL_WIDTH_FRACTION = 0.554f
        private const val OPEN_DURATION_MS = 200L
        private const val CLOSE_DURATION_MS = 180L
        private const val SHORTCUT_BADGE_COLOR = 0xFFB1B1B1.toInt()
    }
}
