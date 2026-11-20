/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.grid

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.LauncherItem
import kotlin.random.Random

/**
 * Displays a single flat App Grid item (App or 2x2 Folder tile) with BB10 10.3 styling:
 * crisp rounded-square icon, white drop-shadowed label, iconic red '*' splat unread badge,
 * edit-mode jiggle animation + action badge, and folder-merge drop ring.
 */
class AppIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    val iconFrame: View
    val iconImage: ImageView
    val labelView: TextView
    val splatBadge: ImageView
    val editBadge: ImageView
    val dropTargetRing: View

    var boundItem: LauncherItem? = null
        private set

    var onEditBadgeClick: ((LauncherItem) -> Unit)? = null

    private var jiggleAnimator: ObjectAnimator? = null
    private var inEditMode: Boolean = false
    private var hasUnreadState: Boolean = false

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        clipToPadding = false
        isFocusable = true
        isClickable = true
        setBackgroundResource(R.drawable.bg_icon_focus_selector)

        val padH = (2 * resources.displayMetrics.density).toInt()
        val padV = (4 * resources.displayMetrics.density).toInt()
        setPadding(padH, padV, padH, padV)

        LayoutInflater.from(context).inflate(R.layout.view_app_icon, this, true)
        iconFrame = findViewById(R.id.icon_frame)
        iconImage = findViewById(R.id.icon_image)
        labelView = findViewById(R.id.icon_label)
        splatBadge = findViewById(R.id.splat_badge)
        editBadge = findViewById(R.id.edit_action_badge)
        dropTargetRing = findViewById(R.id.drop_target_ring)

        editBadge.setOnClickListener {
            boundItem?.let { item -> onEditBadgeClick?.invoke(item) }
        }
    }

    fun bind(
        item: LauncherItem,
        iconBitmap: Bitmap,
        hasUnread: Boolean,
        editMode: Boolean,
        labelTextColor: Int? = null,
    ) {
        boundItem = item
        iconImage.setImageBitmap(iconBitmap)
        labelView.text = item.title
        if (labelTextColor != null) {
            labelView.setTextColor(labelTextColor)
            labelView.setShadowLayer(0f, 0f, 0f, 0)
        }
        hasUnreadState = hasUnread
        splatBadge.visibility = if (hasUnread && !editMode) View.VISIBLE else View.GONE
        setEditMode(editMode, showDeleteBadge = item is LauncherItem.AppItem)
        setDropHighlight(false)
    }

    fun setHasUnread(hasUnread: Boolean) {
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
        dropTargetRing.visibility = if (active) View.VISIBLE else View.GONE
        iconImage.animate()
            .scaleX(if (active) 0.88f else 1f)
            .scaleY(if (active) 0.88f else 1f)
            .setDuration(120L)
            .start()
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
    }
}
