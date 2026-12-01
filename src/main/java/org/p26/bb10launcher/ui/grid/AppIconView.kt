/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.grid

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.LauncherItem
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Displays a single flat App Grid item (App or 2x2 Folder tile) with BB10 10.3 styling:
 * crisp rounded-square icon, white drop-shadowed label, Lockscreen-matched `#FF3333` Red Spark
 * (`*`) unread splat badge, edit-mode jiggle animation + top-right uninstall/action badge, and
 * folder-merge drop ring.
 *
 * HWUI / Mali-G57 tile-damage & GPU texture invariants:
 * 1. [iconFrame] reserves explicit internal inset space around the `52dp` [iconImage] so BOTH the
 *    outward-protruding top-right [splatBadge] and [editBadge] (plus edit-mode jiggle rotation and
 *    [labelView] drop shadow) remain 100% inside `[0..width, 0..height]` with `clipChildren = true`
 *    and `clipToPadding = true`, eliminating partial-update tile tearing during horizontal swipes.
 * 2. [splatBadge] and [editBadge] bind pre-rasterized immutable `ARGB_8888` bitmaps instead of
 *    raw resource `VectorDrawable`s so [AppIconView] never shares a mutable native
 *    `VectorDrawable::Tree` (`mStagingProperties.setScaledSize`) with smaller Hub badges during
 *    `offscreenPageLimit = 2` horizontal page swipes.
 */
class AppIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    val iconFrame: FrameLayout
    val iconImage: ImageView
    val labelView: TextView
    val splatBadge: ImageView
    val editBadge: ImageView
    val dropTargetRing: View

    var boundItem: LauncherItem? = null
        private set

    var onEditBadgeClick: ((LauncherItem) -> Unit)? = null

    private var boundBitmap: Bitmap? = null
    private var jiggleAnimator: ObjectAnimator? = null
    private var inEditMode: Boolean = false
    private var hasUnreadState: Boolean = false
    private var dropHighlightActive: Boolean = false

    private val frameHeightPx: Int
    private val labelTopMarginPx: Int
    private val editBadgeHitSlopPx: Int
    private val defaultLabelTextColor: Int
    private val defaultLabelShadowColor: Int

    init {
        val res = resources
        val d = res.displayMetrics.density

        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        // Strictly bound RenderNode damage to [0, 0, width, height] for Mali-G57 partial updates
        clipChildren = true
        clipToPadding = true
        isFocusable = true
        isClickable = true
        setBackgroundResource(R.drawable.bg_icon_focus_selector)

        val padH = (2f * d).roundToInt()
        val padTop = (1f * d).roundToInt()
        val padBottom = (2f * d).roundToInt()
        setPadding(padH, padTop, padH, padBottom)

        LayoutInflater.from(context).inflate(R.layout.view_app_icon, this, true)
        iconFrame = findViewById(R.id.icon_frame)
        iconImage = findViewById(R.id.icon_image)
        labelView = findViewById(R.id.icon_label)
        splatBadge = findViewById(R.id.splat_badge)
        editBadge = findViewById(R.id.edit_action_badge)
        dropTargetRing = findViewById(R.id.drop_target_ring)

        val iconSizePx = res.getDimensionPixelSize(R.dimen.bb10_icon_size)
        val splatSizePx = res.getDimensionPixelSize(R.dimen.bb10_grid_splat_badge_size)
        val editSizePx = res.getDimensionPixelSize(R.dimen.bb10_grid_edit_badge_size)
        val outwardOffsetXPx = res.getDimensionPixelSize(R.dimen.bb10_grid_badge_outward_offset_x)
        val outwardOffsetYPx = res.getDimensionPixelSize(R.dimen.bb10_grid_badge_outward_offset_y)
        editBadgeHitSlopPx = res.getDimensionPixelSize(R.dimen.bb10_grid_edit_badge_hit_slop)

        // Safety buffer keeps rotated (+/-1.7 deg) outward badges strictly inside iconFrame
        val jiggleSafetyPx = (2f * d).roundToInt().coerceAtLeast(2)
        val insetHPx = max(
            res.getDimensionPixelSize(R.dimen.bb10_grid_icon_inset_horizontal),
            outwardOffsetXPx + jiggleSafetyPx,
        )
        val insetTopPx = max(
            res.getDimensionPixelSize(R.dimen.bb10_grid_icon_inset_top),
            outwardOffsetYPx + jiggleSafetyPx,
        )
        val insetBottomPx = max(
            res.getDimensionPixelSize(R.dimen.bb10_grid_icon_inset_bottom),
            jiggleSafetyPx,
        )

        val frameWidthPx = iconSizePx + insetHPx * 2
        frameHeightPx = iconSizePx + insetTopPx + insetBottomPx

        iconFrame.clipChildren = true
        iconFrame.clipToPadding = true
        iconFrame.setPadding(0, 0, 0, 0)
        iconFrame.layoutParams = LayoutParams(frameWidthPx, frameHeightPx).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        iconFrame.pivotX = frameWidthPx * 0.5f
        iconFrame.pivotY = insetTopPx + iconSizePx * 0.5f

        iconImage.scaleType = ImageView.ScaleType.FIT_CENTER
        iconImage.layoutParams = FrameLayout.LayoutParams(iconSizePx, iconSizePx).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            leftMargin = insetHPx
            topMargin = insetTopPx
        }

        val maxRingExpand = min(insetHPx, min(insetTopPx, insetBottomPx))
        val ringExpandPx = (3f * d).roundToInt().coerceAtMost(maxRingExpand)
        val ringSizePx = iconSizePx + ringExpandPx * 2
        dropTargetRing.layoutParams = FrameLayout.LayoutParams(ringSizePx, ringSizePx).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            leftMargin = insetHPx - ringExpandPx
            topMargin = insetTopPx - ringExpandPx
        }

        // Position BOTH notification splat and uninstall/action badge at top-right of iconImage
        // protruding outward by (outwardOffsetXPx, outwardOffsetYPx) while staying inside iconFrame.
        val badgeRightMarginPx = (insetHPx - outwardOffsetXPx).coerceAtLeast(1)
        val badgeTopMarginPx = (insetTopPx - outwardOffsetYPx).coerceAtLeast(1)

        splatBadge.scaleType = ImageView.ScaleType.FIT_CENTER
        getOrCreateBadgeBitmap(context, R.drawable.ic_bb10_splat, splatSizePx)?.let {
            splatBadge.setImageBitmap(it)
        } ?: splatBadge.setImageDrawable(
            ContextCompat.getDrawable(context, R.drawable.ic_bb10_splat)?.mutate(),
        )
        splatBadge.layoutParams = FrameLayout.LayoutParams(splatSizePx, splatSizePx).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            rightMargin = badgeRightMarginPx
            topMargin = badgeTopMarginPx
        }

        editBadge.scaleType = ImageView.ScaleType.FIT_CENTER
        getOrCreateBadgeBitmap(context, R.drawable.ic_bb10_badge_uninstall, editSizePx)?.let {
            editBadge.setImageBitmap(it)
        } ?: editBadge.setImageDrawable(
            ContextCompat.getDrawable(context, R.drawable.ic_bb10_badge_uninstall)?.mutate(),
        )
        editBadge.layoutParams = FrameLayout.LayoutParams(editSizePx, editSizePx).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            rightMargin = badgeRightMarginPx
            topMargin = badgeTopMarginPx
        }

        defaultLabelTextColor = ContextCompat.getColor(context, R.color.bb10_icon_label)
        defaultLabelShadowColor = ContextCompat.getColor(context, R.color.bb10_icon_label_shadow)
        labelTopMarginPx = 0
        val labelPadHPx = (2f * d).roundToInt()
        val labelShadowTopPadPx = (1f * d).roundToInt().coerceAtLeast(2)
        // Reserve top & bottom space for shadowDy=1.2 + shadowRadius=3.0 so text shadow never draws out-of-bounds
        val labelShadowBottomPadPx = max(ceil(5.5f).toInt(), (2.5f * d).roundToInt())
        labelView.includeFontPadding = false
        labelView.setPadding(labelPadHPx, labelShadowTopPadPx, labelPadHPx, labelShadowBottomPadPx)
        (labelView.layoutParams as? LayoutParams)?.let { lp ->
            lp.topMargin = labelTopMarginPx
            labelView.layoutParams = lp
        }

        editBadge.setOnClickListener {
            boundItem?.let { item -> onEditBadgeClick?.invoke(item) }
        }
    }

    override fun hasOverlappingRendering(): Boolean {
        return splatBadge.visibility == VISIBLE ||
            editBadge.visibility == VISIBLE ||
            dropTargetRing.visibility == VISIBLE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST) {
            val maxH = MeasureSpec.getSize(heightMeasureSpec)
            val availLabelH = maxH - paddingTop - paddingBottom - frameHeightPx - labelTopMarginPx
            val twoLineMinH = labelView.lineHeight * 2 + labelView.paddingTop + labelView.paddingBottom
            val targetMaxLines = if (availLabelH > 0 && availLabelH < twoLineMinH) 1 else 2
            if (labelView.maxLines != targetMaxLines) {
                labelView.maxLines = targetMaxLines
            }
        } else if (labelView.maxLines != 2) {
            labelView.maxLines = 2
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(
        item: LauncherItem,
        iconBitmap: Bitmap,
        hasUnread: Boolean,
        editMode: Boolean,
        labelTextColor: Int? = null,
    ) {
        boundItem = item
        if (boundBitmap !== iconBitmap || iconImage.drawable == null) {
            boundBitmap = iconBitmap
            iconImage.setImageBitmap(iconBitmap)
        }
        if (labelView.text?.toString() != item.title) {
            labelView.text = item.title
        }
        if (labelTextColor != null) {
            labelView.setTextColor(labelTextColor)
            labelView.setShadowLayer(0f, 0f, 0f, 0)
        } else {
            labelView.setTextColor(defaultLabelTextColor)
            labelView.setShadowLayer(3.0f, 0f, 1.2f, defaultLabelShadowColor)
        }
        hasUnreadState = hasUnread
        splatBadge.visibility = if (hasUnread && !editMode) View.VISIBLE else View.GONE
        setEditMode(editMode, showDeleteBadge = item is LauncherItem.AppItem)

        // Reset highlight synchronously without spawning spurious RenderNodeAnimators on bind
        iconImage.animate().cancel()
        dropHighlightActive = false
        dropTargetRing.visibility = View.GONE
        iconImage.scaleX = 1f
        iconImage.scaleY = 1f
    }

    fun setHasUnread(hasUnread: Boolean) {
        if (hasUnreadState == hasUnread) {
            val wantVis = if (hasUnread && !inEditMode) View.VISIBLE else View.GONE
            if (splatBadge.visibility != wantVis) {
                splatBadge.visibility = wantVis
            }
            return
        }
        hasUnreadState = hasUnread
        splatBadge.visibility = if (hasUnread && !inEditMode) View.VISIBLE else View.GONE
    }

    fun setEditMode(enabled: Boolean, showDeleteBadge: Boolean = boundItem is LauncherItem.AppItem) {
        inEditMode = enabled
        editBadge.visibility = if (enabled && showDeleteBadge) View.VISIBLE else View.GONE
        if (enabled) {
            splatBadge.visibility = View.GONE
            startJiggle()
        } else {
            splatBadge.visibility = if (hasUnreadState) View.VISIBLE else View.GONE
            stopJiggle()
        }
    }

    fun setDropHighlight(active: Boolean) {
        if (dropHighlightActive == active) return
        dropHighlightActive = active
        dropTargetRing.visibility = if (active) View.VISIBLE else View.GONE
        iconImage.animate()
            .scaleX(if (active) 0.88f else 1f)
            .scaleY(if (active) 0.88f else 1f)
            .setDuration(120L)
            .start()
    }

    /**
     * Hit-tests `(x, y)` (in [AppIconView] local coordinates) against the outward-offset top-right
     * [editBadge] expanded by [editBadgeHitSlopPx] so thumb taps slightly outside the `20dp` badge
     * reliably trigger the uninstall/action menu instead of falling through or starting a drag.
     */
    fun isPointInEditBadgeHitZone(x: Float, y: Float): Boolean {
        if (!inEditMode || editBadge.visibility != VISIBLE) return false
        val badgeLeft = iconFrame.left + editBadge.left - editBadgeHitSlopPx
        val badgeTop = iconFrame.top + editBadge.top - editBadgeHitSlopPx
        val badgeRight = iconFrame.left + editBadge.right + editBadgeHitSlopPx
        val badgeBottom = iconFrame.top + editBadge.bottom + editBadgeHitSlopPx
        return x >= badgeLeft && x <= badgeRight && y >= badgeTop && y <= badgeBottom
    }

    private fun startJiggle() {
        if (jiggleAnimator?.isRunning == true) return
        val phase = if (Random.nextBoolean()) 1.7f else -1.7f
        jiggleAnimator = ObjectAnimator.ofFloat(iconFrame, View.ROTATION, -phase, phase).apply {
            duration = 135L + Random.nextLong(0, 30)
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopJiggle() {
        jiggleAnimator?.cancel()
        jiggleAnimator = null
        iconFrame.rotation = 0f
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopJiggle()
        iconImage.animate().cancel()
    }

    companion object {
        private val badgeCacheLock = Any()
        private val badgeBitmapCache = HashMap<String, Bitmap>(8)

        private fun getOrCreateBadgeBitmap(context: Context, resId: Int, rawSizePx: Int): Bitmap? {
            if (rawSizePx <= 0) return null
            val alignedSize = ((rawSizePx + 3) and -4).coerceAtLeast(4)
            val dpi = context.resources.displayMetrics.densityDpi
            val key = "$dpi:$resId:$alignedSize"
            synchronized(badgeCacheLock) {
                badgeBitmapCache[key]?.takeIf { !it.isRecycled }?.let { return it }
                val drawable = ContextCompat.getDrawable(context, resId)?.mutate() ?: return null
                val mutable = Bitmap.createBitmap(alignedSize, alignedSize, Bitmap.Config.ARGB_8888)
                mutable.eraseColor(Color.TRANSPARENT)
                val canvas = Canvas(mutable)
                drawable.setBounds(0, 0, alignedSize, alignedSize)
                drawable.draw(canvas)
                canvas.setBitmap(null)
                val immutable = try {
                    mutable.copy(Bitmap.Config.ARGB_8888, false)
                } catch (_: Exception) {
                    null
                }
                val result = if (immutable != null) {
                    if (immutable !== mutable) {
                        mutable.recycle()
                    }
                    immutable
                } else {
                    mutable
                }
                badgeBitmapCache[key] = result
                return result
            }
        }
    }
}
