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
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import kotlin.math.roundToInt

/**
 * Authentic BlackBerry 10 OS 10.3 (Passport Screenshots 1, 4, 5) Hub Bottom Action Bar.
 *
 * Modes:
 * - Normal mode: Frosted `52dp + bottomInsetPx` strip with `1px` top hairline and 5 slots:
 *     1) Far-left (`54dp`): `HAMBURGER` (`☰`) + `R.drawable.ic_bb10_splat` Red Splat `*` badge.
 *     2) Inner-left: `PRIORITY_ARROW` + `R.string.hub_bar_priority` (tinted `#0092CC` when active).
 *     3) Center Signature Action: `52dp` solid `#0092CC` circle protruding `16dp` above the bar's
 *        top edge with white `COMPOSE` glyph, and `R.string.hub_bar_compose` label underneath.
 *     4) Inner-right: `SEARCH` + `R.string.hub_bar_search`.
 *     5) Far-right (`54dp`): `OVERFLOW_DOTS` (`⋮`).
 * - Compact mode (Screenshot 5, keyboard / instant-reply active): Hides the middle strip & labels,
 *   showing only compact translucent corner `☰` (left) and `⋮` (right) buttons.
 * - Multi-select mode: Crisp BB10 multi-select strip `[Cancel] | [Mark as Read] | [Delete (N)]`.
 */
class HubBottomActionBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Listener {
        fun onDrawerClicked()
        fun onPriorityClicked()
        fun onComposeClicked()
        fun onSearchClicked()
        fun onOverflowClicked()
        fun onMultiSelectMarkRead()
        fun onMultiSelectDelete()
        fun onMultiSelectCancel()
    }

    var listener: Listener? = null

    private val d: Float = resources.displayMetrics.density

    val barStripHeightPx: Int = dp(55.5f)
    val topOverhangPx: Int = dp(18.5f)

    private val cornerSlotWidthPx: Int = dp(55.5f)
    private val centerComposeSlotWidthPx: Int = dp(76f)
    private val composeCircleSizePx: Int = dp(55.5f)
    private val compactButtonHeightPx: Int = dp(46f)

    private var bottomInsetPx: Int = 0
    private var hasUnseenSplat: Boolean = false
    private var priorityActive: Boolean = false
    private var compactMode: Boolean = false
    private var multiSelectActive: Boolean = false
    private var selectedCount: Int = 0

    // Backdrop strip (bottom 52dp + bottomInsetPx) with 1px top border hairline
    private val barBackdrop: FrameLayout

    // Normal 5-slot mode views
    private val normalRow: LinearLayout
    private val normalDrawerSplat: ImageView
    private val prioritySlot: LinearLayout
    private val priorityIconView: ImageView
    private val priorityLabelView: TextView
    private val composeSlot: LinearLayout
    private val composeCircle: FrameLayout

    // Compact corner mode views (Screenshot 5)
    private val compactCornersContainer: FrameLayout
    private val compactLeftBtn: FrameLayout
    private val compactRightBtn: FrameLayout
    private val compactDrawerSplat: ImageView

    // Multi-select mode views
    private val multiSelectRow: LinearLayout
    private val multiMarkReadBtn: LinearLayout
    private val multiDeleteBtn: LinearLayout
    private val multiDeleteIconView: ImageView
    private val multiDeleteLabelView: TextView

    init {
        clipChildren = false
        clipToPadding = false
        isClickable = false

        val barBgColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_bg)
        val borderColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_border)
        val normalIconColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_icon)
        val normalTextColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_text)
        val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
        val accentDarkColor = ContextCompat.getColor(context, R.color.bb10_accent_dark)

        // 1. Frosted bottom backdrop strip + 1px top hairline
        barBackdrop = FrameLayout(context).apply {
            setBackgroundColor(barBgColor)
            isClickable = true
        }
        val topHairline = View(context).apply {
            setBackgroundColor(borderColor)
        }
        barBackdrop.addView(
            topHairline,
            LayoutParams(LayoutParams.MATCH_PARENT, 1, Gravity.TOP),
        )
        addView(
            barBackdrop,
            LayoutParams(LayoutParams.MATCH_PARENT, barStripHeightPx, Gravity.BOTTOM),
        )

        // 2. Normal 5-slot row inside the 52dp strip
        normalRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Slot 1: Far-left 54dp Hamburger + Red Splat badge
        val drawerSlot = FrameLayout(context).apply {
            background = createSlotFeedbackDrawable(accentColor)
            contentDescription = context.getString(R.string.cd_hub_drawer)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onDrawerClicked()
            }
        }
        val drawerIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.HAMBURGER, normalIconColor),
            )
        }
        drawerSlot.addView(
            drawerIcon,
            LayoutParams(dp(26f), dp(26f), Gravity.CENTER),
        )
        normalDrawerSplat = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_splat)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = GONE
            translationX = dp(9.5f).toFloat()
            translationY = (-dp(8.5f)).toFloat()
        }
        drawerSlot.addView(
            normalDrawerSplat,
            LayoutParams(dp(17f), dp(17f), Gravity.CENTER),
        )
        normalRow.addView(
            drawerSlot,
            LinearLayout.LayoutParams(cornerSlotWidthPx, LinearLayout.LayoutParams.MATCH_PARENT),
        )

        // Slot 2: Inner-left Priority Arrow + label
        prioritySlot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = createSlotFeedbackDrawable(accentColor)
            contentDescription = context.getString(R.string.hub_bar_priority)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onPriorityClicked()
            }
        }
        priorityIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.PRIORITY_ARROW, normalIconColor),
            )
        }
        prioritySlot.addView(
            priorityIconView,
            LinearLayout.LayoutParams(dp(24f), dp(24f)).apply {
                topMargin = dp(11f)
            },
        )
        priorityLabelView = TextView(context).apply {
            text = context.getString(R.string.hub_bar_priority)
            setTextColor(normalTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2f), 0, dp(2f), 0)
        }
        prioritySlot.addView(
            priorityLabelView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(3.5f)
            },
        )
        normalRow.addView(
            prioritySlot,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
        )

        // Slot 3 placeholder reserving space for the protruding center Compose signature button
        val centerSpacer = View(context)
        normalRow.addView(
            centerSpacer,
            LinearLayout.LayoutParams(centerComposeSlotWidthPx, LinearLayout.LayoutParams.MATCH_PARENT),
        )

        // Slot 4: Inner-right Search icon + label
        val searchSlot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = createSlotFeedbackDrawable(accentColor)
            contentDescription = context.getString(R.string.hub_bar_search)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onSearchClicked()
            }
        }
        val searchIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.SEARCH, normalIconColor),
            )
        }
        searchSlot.addView(
            searchIcon,
            LinearLayout.LayoutParams(dp(24f), dp(24f)).apply {
                topMargin = dp(11f)
            },
        )
        val searchLabel = TextView(context).apply {
            text = context.getString(R.string.hub_bar_search)
            setTextColor(normalTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2f), 0, dp(2f), 0)
        }
        searchSlot.addView(
            searchLabel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(3.5f)
            },
        )
        normalRow.addView(
            searchSlot,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
        )

        // Slot 5: Far-right 55.5dp Overflow vertical dots
        val overflowSlot = FrameLayout(context).apply {
            background = createSlotFeedbackDrawable(accentColor)
            contentDescription = context.getString(R.string.cd_hub_more)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onOverflowClicked()
            }
        }
        val overflowIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.OVERFLOW_DOTS, normalIconColor),
            )
        }
        overflowSlot.addView(
            overflowIcon,
            LayoutParams(dp(26f), dp(26f), Gravity.CENTER),
        )
        normalRow.addView(
            overflowSlot,
            LinearLayout.LayoutParams(cornerSlotWidthPx, LinearLayout.LayoutParams.MATCH_PARENT),
        )

        addView(
            normalRow,
            LayoutParams(LayoutParams.MATCH_PARENT, barStripHeightPx, Gravity.BOTTOM),
        )

        // 3. Center Signature Action Button (52dp #0092CC circle protruding 16dp above strip + label below)
        composeSlot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            contentDescription = context.getString(R.string.hub_bar_compose)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onComposeClicked()
            }
        }
        composeCircle = FrameLayout(context).apply {
            background = createComposeCircleDrawable(accentColor, accentDarkColor)
            elevation = 3f * d
            isDuplicateParentStateEnabled = true
        }
        val composeIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.COMPOSE, Color.WHITE),
            )
            isDuplicateParentStateEnabled = true
        }
        composeCircle.addView(
            composeIcon,
            LayoutParams(dp(26f), dp(26f), Gravity.CENTER),
        )
        composeSlot.addView(
            composeCircle,
            LinearLayout.LayoutParams(composeCircleSizePx, composeCircleSizePx),
        )
        val composeLabel = TextView(context).apply {
            text = context.getString(R.string.hub_bar_compose)
            setTextColor(normalTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(2f), 0, dp(2f), 0)
            isDuplicateParentStateEnabled = true
        }
        composeSlot.addView(
            composeLabel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(1.5f)
            },
        )
        addView(
            composeSlot,
            LayoutParams(
                centerComposeSlotWidthPx,
                topOverhangPx + barStripHeightPx,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ),
        )

        // 4. Compact Corner Mode (Screenshot 5: translucent corner ☰ and ⋮ buttons only)
        compactCornersContainer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            isClickable = false
            visibility = GONE
        }

        compactLeftBtn = FrameLayout(context).apply {
            background = createCompactCornerDrawable(
                bgColor = barBgColor,
                borderColor = borderColor,
                accentColor = accentColor,
                isLeftCorner = true,
            )
            contentDescription = context.getString(R.string.cd_hub_drawer)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onDrawerClicked()
            }
        }
        val compactDrawerIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.HAMBURGER, normalIconColor),
            )
        }
        compactLeftBtn.addView(
            compactDrawerIcon,
            LayoutParams(dp(24f), dp(24f), Gravity.CENTER),
        )
        compactDrawerSplat = ImageView(context).apply {
            setImageResource(R.drawable.ic_bb10_splat)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = GONE
            translationX = dp(8.5f).toFloat()
            translationY = (-dp(7.5f)).toFloat()
        }
        compactLeftBtn.addView(
            compactDrawerSplat,
            LayoutParams(dp(17f), dp(17f), Gravity.CENTER),
        )
        compactCornersContainer.addView(
            compactLeftBtn,
            LayoutParams(cornerSlotWidthPx, compactButtonHeightPx, Gravity.BOTTOM or Gravity.START),
        )

        compactRightBtn = FrameLayout(context).apply {
            background = createCompactCornerDrawable(
                bgColor = barBgColor,
                borderColor = borderColor,
                accentColor = accentColor,
                isLeftCorner = false,
            )
            contentDescription = context.getString(R.string.cd_hub_more)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onOverflowClicked()
            }
        }
        val compactOverflowIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.OVERFLOW_DOTS, normalIconColor),
            )
        }
        compactRightBtn.addView(
            compactOverflowIcon,
            LayoutParams(dp(24f), dp(24f), Gravity.CENTER),
        )
        compactCornersContainer.addView(
            compactRightBtn,
            LayoutParams(cornerSlotWidthPx, compactButtonHeightPx, Gravity.BOTTOM or Gravity.END),
        )

        addView(
            compactCornersContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.BOTTOM),
        )

        // 5. Multi-select action bar: [Cancel] | [Mark as Read] | [Delete (selectedCount)]
        multiSelectRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
        }

        val cancelCell = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = createSlotFeedbackDrawable(accentColor)
            setPadding(dp(8f), 0, dp(8f), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onMultiSelectCancel()
            }
        }
        val cancelLabel = TextView(context).apply {
            text = context.getString(R.string.action_cancel)
            setTextColor(normalTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        cancelCell.addView(cancelLabel)
        multiSelectRow.addView(
            cancelCell,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.85f),
        )

        multiSelectRow.addView(createVerticalDivider(borderColor))

        multiMarkReadBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = createSlotFeedbackDrawable(accentColor)
            setPadding(dp(8f), 0, dp(8f), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (selectedCount > 0) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    listener?.onMultiSelectMarkRead()
                }
            }
        }
        val multiMarkReadIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.MARK_READ, normalIconColor),
            )
        }
        multiMarkReadBtn.addView(
            multiMarkReadIcon,
            LinearLayout.LayoutParams(dp(20f), dp(20f)).apply {
                marginEnd = dp(5f)
            },
        )
        val multiMarkReadLabel = TextView(context).apply {
            text = context.getString(R.string.hub_action_mark_read)
            setTextColor(normalTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        multiMarkReadBtn.addView(multiMarkReadLabel)
        multiSelectRow.addView(
            multiMarkReadBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.15f),
        )

        multiSelectRow.addView(createVerticalDivider(borderColor))

        multiDeleteBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = createSlotFeedbackDrawable(accentColor)
            setPadding(dp(8f), 0, dp(8f), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (selectedCount > 0) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    listener?.onMultiSelectDelete()
                }
            }
        }
        multiDeleteIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.TRASH, normalIconColor),
            )
        }
        multiDeleteBtn.addView(
            multiDeleteIconView,
            LinearLayout.LayoutParams(dp(20f), dp(20f)).apply {
                marginEnd = dp(5f)
            },
        )
        multiDeleteLabelView = TextView(context).apply {
            text = context.getString(R.string.hub_action_delete)
            setTextColor(normalTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        multiDeleteBtn.addView(multiDeleteLabelView)
        multiSelectRow.addView(
            multiDeleteBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.15f),
        )

        addView(
            multiSelectRow,
            LayoutParams(LayoutParams.MATCH_PARENT, barStripHeightPx, Gravity.BOTTOM),
        )

        syncMultiSelectControls()
        syncModeVisibility()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = topOverhangPx + barStripHeightPx + bottomInsetPx
        val resolvedHeight = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST -> minOf(desiredHeight, MeasureSpec.getSize(heightMeasureSpec))
            else -> desiredHeight
        }
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(resolvedHeight, MeasureSpec.EXACTLY),
        )
    }

    /**
     * Applies strictly the system `navigationBars()` bottom inset (NEVER `ime()` bottom inset!)
     * so secondary overlay sheets or hardware-keyboard IME strips can never leave the Hub bottom
     * action bar elevated.
     */
    fun applyBottomInset(navBarBottomInsetPx: Int) {
        val clamped = navBarBottomInsetPx.coerceAtLeast(0)
        if (this.bottomInsetPx == clamped) return
        this.bottomInsetPx = clamped

        val stripTotalHeight = barStripHeightPx + clamped

        (barBackdrop.layoutParams as? LayoutParams)?.let { lp ->
            lp.height = stripTotalHeight
            barBackdrop.layoutParams = lp
        }

        (normalRow.layoutParams as? LayoutParams)?.let { lp ->
            lp.height = stripTotalHeight
            normalRow.layoutParams = lp
        }
        normalRow.setPadding(0, 0, 0, clamped)

        (composeSlot.layoutParams as? LayoutParams)?.let { lp ->
            lp.bottomMargin = clamped
            composeSlot.layoutParams = lp
        }

        (compactLeftBtn.layoutParams as? LayoutParams)?.let { lp ->
            lp.bottomMargin = clamped
            compactLeftBtn.layoutParams = lp
        }
        (compactRightBtn.layoutParams as? LayoutParams)?.let { lp ->
            lp.bottomMargin = clamped
            compactRightBtn.layoutParams = lp
        }

        (multiSelectRow.layoutParams as? LayoutParams)?.let { lp ->
            lp.height = stripTotalHeight
            multiSelectRow.layoutParams = lp
        }
        multiSelectRow.setPadding(0, 0, 0, clamped)

        requestLayout()
    }

    fun bindState(hasUnseenSplat: Boolean, priorityActive: Boolean) {
        if (this.hasUnseenSplat != hasUnseenSplat) {
            this.hasUnseenSplat = hasUnseenSplat
            val splatVis = if (hasUnseenSplat) VISIBLE else GONE
            normalDrawerSplat.visibility = splatVis
            compactDrawerSplat.visibility = splatVis
        }

        if (this.priorityActive != priorityActive) {
            this.priorityActive = priorityActive
            val iconColor = ContextCompat.getColor(
                context,
                if (priorityActive) R.color.bb10_accent else R.color.bb10_hub_bottom_bar_icon,
            )
            val labelColor = ContextCompat.getColor(
                context,
                if (priorityActive) R.color.bb10_accent else R.color.bb10_hub_bottom_bar_text,
            )
            priorityIconView.setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.PRIORITY_ARROW, iconColor),
            )
            priorityLabelView.setTextColor(labelColor)
            priorityLabelView.typeface = Typeface.create(
                Typeface.DEFAULT,
                if (priorityActive) Typeface.BOLD else Typeface.NORMAL,
            )
            prioritySlot.isSelected = priorityActive
        }
    }

    fun resetRestingPosition() {
        animate().cancel()
        if (translationY != 0f) {
            translationY = 0f
        }
    }

    fun setCompactMode(compact: Boolean) {
        if (this.compactMode == compact) return
        this.compactMode = compact
        syncModeVisibility()
    }

    fun setMultiSelectMode(active: Boolean, selectedCount: Int) {
        val safeCount = selectedCount.coerceAtLeast(0)
        val modeChanged = this.multiSelectActive != active
        val countChanged = this.selectedCount != safeCount
        if (!modeChanged && !countChanged) return

        this.multiSelectActive = active
        this.selectedCount = safeCount

        if (countChanged || modeChanged) {
            syncMultiSelectControls()
        }
        if (modeChanged) {
            syncModeVisibility()
        }
    }

    private fun syncMultiSelectControls() {
        val hasSelection = selectedCount > 0
        val normalIconColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_icon)
        val normalTextColor = ContextCompat.getColor(context, R.color.bb10_hub_bottom_bar_text)
        val deleteActiveColor = ContextCompat.getColor(context, R.color.bb10_splat_red)

        multiMarkReadBtn.isEnabled = hasSelection
        multiMarkReadBtn.alpha = if (hasSelection) 1f else 0.42f

        multiDeleteBtn.isEnabled = hasSelection
        multiDeleteBtn.alpha = if (hasSelection) 1f else 0.42f

        val deleteColor = if (hasSelection) deleteActiveColor else normalIconColor
        val deleteLabelColor = if (hasSelection) deleteActiveColor else normalTextColor
        multiDeleteIconView.setImageDrawable(
            HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.TRASH, deleteColor),
        )
        multiDeleteLabelView.setTextColor(deleteLabelColor)
        val baseDeleteText = context.getString(R.string.hub_action_delete)
        multiDeleteLabelView.text = if (hasSelection) {
            "$baseDeleteText ($selectedCount)"
        } else {
            baseDeleteText
        }
    }

    private fun syncModeVisibility() {
        when {
            multiSelectActive -> {
                barBackdrop.visibility = VISIBLE
                multiSelectRow.visibility = VISIBLE
                normalRow.visibility = GONE
                composeSlot.visibility = GONE
                compactCornersContainer.visibility = GONE
            }
            compactMode -> {
                barBackdrop.visibility = GONE
                multiSelectRow.visibility = GONE
                normalRow.visibility = GONE
                composeSlot.visibility = GONE
                compactCornersContainer.visibility = VISIBLE
            }
            else -> {
                barBackdrop.visibility = VISIBLE
                normalRow.visibility = VISIBLE
                composeSlot.visibility = VISIBLE
                multiSelectRow.visibility = GONE
                compactCornersContainer.visibility = GONE
            }
        }
    }

    private fun createVerticalDivider(color: Int): View {
        return View(context).apply {
            setBackgroundColor(color)
            layoutParams = LinearLayout.LayoutParams(1, dp(28f))
        }
    }

    private fun createSlotFeedbackDrawable(accentColor: Int): Drawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(0x220092CC)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(0x180092CC)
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

    private fun createComposeCircleDrawable(accentColor: Int, accentDarkColor: Int): Drawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accentDarkColor)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accentDarkColor)
            setStroke(maxOf(1, dp(2f)), Color.WHITE)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accentColor)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(StateSet.WILD_CARD, normal)
        }
    }

    private fun createCompactCornerDrawable(
        bgColor: Int,
        borderColor: Int,
        accentColor: Int,
        isLeftCorner: Boolean,
    ): Drawable {
        val r = dp(4f).toFloat()
        val radii = if (isLeftCorner) {
            floatArrayOf(0f, 0f, r, r, 0f, 0f, 0f, 0f)
        } else {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, 0f, 0f)
        }

        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(accentColor)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(bgColor)
            setStroke(maxOf(1, dp(1.5f)), accentColor)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(bgColor)
            setStroke(1, borderColor)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(StateSet.WILD_CARD, normal)
        }
    }

    private fun dp(value: Float): Int = (value * d).roundToInt()
}
