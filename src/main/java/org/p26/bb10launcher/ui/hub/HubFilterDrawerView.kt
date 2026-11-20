/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubFilter
import org.p26.bb10launcher.hub.HubUiState
import org.p26.bb10launcher.util.IconLoader

/**
 * Authentic BlackBerry 10 Hub dark slide-in left Accounts & Views filter drawer.
 *
 * Lazily renders rows only while open (avoiding off-screen Main-thread churn) and claims parent
 * touch intercept while open so ViewPager2 cannot slide away behind the drawer.
 */
class HubFilterDrawerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var onFilterSelected: ((HubFilter) -> Unit)? = null
    var onOpenSettingsClicked: (() -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val drawerWidthPx = (244 * d).toInt()
    private val scrim: View
    private val panel: LinearLayout
    private val listContainer: LinearLayout

    private var pendingState: HubUiState? = null
    private var pendingIconLoader: IconLoader? = null
    private var needsRender: Boolean = false

    var isOpen: Boolean = false
        private set

    init {
        visibility = GONE
        isClickable = true
        isFocusable = true

        scrim = View(context).apply {
            setBackgroundColor(0x88000000.toInt())
            alpha = 0f
            setOnClickListener { close() }
        }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_drawer_bg))
            elevation = 10f * d
            translationX = -drawerWidthPx.toFloat()
            isClickable = true
        }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
        }
        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt())
        }
        scroll.addView(listContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        val footerDivider = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_drawer_divider))
        }
        panel.addView(footerDivider, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, d.toInt())))

        val settingsBtn = TextView(context).apply {
            text = context.getString(R.string.hub_drawer_settings)
            setTextColor(0xFFD8DEE9.toInt())
            textSize = 13.5f
            setPadding((16 * d).toInt(), (13 * d).toInt(), (16 * d).toInt(), (13 * d).toInt())
            isClickable = true
            isFocusable = true
            setBackgroundResource(R.drawable.bg_icon_focus_selector)
            setOnClickListener {
                close()
                onOpenSettingsClicked?.invoke()
            }
        }
        panel.addView(settingsBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        addView(panel, LayoutParams(drawerWidthPx, LayoutParams.MATCH_PARENT, Gravity.START))
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isOpen) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return super.dispatchTouchEvent(ev)
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        panel.setPadding(0, topInset, 0, bottomInset)
    }

    fun bind(state: HubUiState, iconLoader: IconLoader) {
        pendingState = state
        pendingIconLoader = iconLoader
        needsRender = true
        if (isOpen) {
            renderNow()
        }
    }

    private fun renderNow() {
        val state = pendingState ?: return
        val iconLoader = pendingIconLoader ?: return
        needsRender = false
        listContainer.removeAllViews()

        listContainer.addView(buildSectionTitle(context.getString(R.string.hub_drawer_views)))
        listContainer.addView(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_all),
                unreadCount = state.totalUnreadCount,
                stripColor = ContextCompat.getColor(context, R.color.bb10_accent),
                selected = state.activeFilter == HubFilter.All,
                iconBitmap = null,
            ) {
                selectAndClose(HubFilter.All)
            },
        )
        listContainer.addView(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_unread),
                unreadCount = state.totalUnreadCount,
                stripColor = ContextCompat.getColor(context, R.color.bb10_splat_red),
                selected = state.activeFilter == HubFilter.Unread,
                iconBitmap = null,
            ) {
                selectAndClose(HubFilter.Unread)
            },
        )
        listContainer.addView(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_notifications),
                unreadCount = state.unreadNotificationCount,
                stripColor = ContextCompat.getColor(context, R.color.bb10_hub_cat_message),
                selected = state.activeFilter == HubFilter.Notifications,
                iconBitmap = null,
            ) {
                selectAndClose(HubFilter.Notifications)
            },
        )
        listContainer.addView(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_sms),
                unreadCount = state.unreadSmsCount,
                stripColor = ContextCompat.getColor(context, R.color.bb10_hub_cat_sms),
                selected = state.activeFilter == HubFilter.Sms,
                iconBitmap = null,
            ) {
                selectAndClose(HubFilter.Sms)
            },
        )
        listContainer.addView(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_calls),
                unreadCount = state.unreadCallCount,
                stripColor = ContextCompat.getColor(context, R.color.bb10_hub_cat_missed_call),
                selected = state.activeFilter == HubFilter.Calls,
                iconBitmap = null,
            ) {
                selectAndClose(HubFilter.Calls)
            },
        )

        if (state.appSummaries.isNotEmpty()) {
            val divider = View(context).apply {
                setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_drawer_divider))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    maxOf(1, d.toInt()),
                ).apply {
                    topMargin = (8 * d).toInt()
                    bottomMargin = (4 * d).toInt()
                }
            }
            listContainer.addView(divider)
            listContainer.addView(buildSectionTitle(context.getString(R.string.hub_drawer_apps)))

            val selectedByPkg = state.activeFilter as? HubFilter.ByPackage
            for (summary in state.appSummaries) {
                val bmp = iconLoader.getPackageIcon(summary.packageName, summary.userId)
                val isSelected = selectedByPkg != null &&
                    selectedByPkg.packageName == summary.packageName &&
                    selectedByPkg.userId == summary.userId
                listContainer.addView(
                    buildFilterRow(
                        label = summary.appName,
                        unreadCount = summary.unreadCount,
                        stripColor = ContextCompat.getColor(context, summary.category.stripColorRes),
                        selected = isSelected,
                        iconBitmap = bmp,
                    ) {
                        selectAndClose(
                            HubFilter.ByPackage(summary.packageName, summary.userId, summary.appName),
                        )
                    },
                )
            }
        }
    }

    fun open() {
        if (isOpen) return
        if (needsRender) renderNow()
        isOpen = true
        visibility = VISIBLE
        scrim.animate().cancel()
        panel.animate().cancel()
        scrim.animate().alpha(1f).setDuration(180L).start()
        panel.animate()
            .translationX(0f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        parent?.requestDisallowInterceptTouchEvent(false)
        scrim.animate().cancel()
        panel.animate().cancel()
        scrim.animate().alpha(0f).setDuration(160L).start()
        panel.animate()
            .translationX(-drawerWidthPx.toFloat())
            .setDuration(180L)
            .withEndAction { visibility = GONE }
            .start()
    }

    private fun selectAndClose(filter: HubFilter) {
        onFilterSelected?.invoke(filter)
        close()
    }

    private fun buildSectionTitle(title: String): TextView {
        return TextView(context).apply {
            text = title.uppercase()
            setTextColor(ContextCompat.getColor(context, R.color.bb10_accent))
            textSize = 11f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding((16 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (6 * d).toInt())
        }
    }

    private fun buildFilterRow(
        label: String,
        unreadCount: Int,
        stripColor: Int,
        selected: Boolean,
        iconBitmap: android.graphics.Bitmap?,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(
                if (selected) ContextCompat.getColor(context, R.color.bb10_hub_drawer_selected)
                else Color.TRANSPARENT,
            )
            setPadding(0, (9 * d).toInt(), (14 * d).toInt(), (9 * d).toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        val strip = View(context).apply {
            setBackgroundColor(stripColor)
            layoutParams = LinearLayout.LayoutParams((4 * d).toInt(), (24 * d).toInt()).apply {
                marginEnd = (12 * d).toInt()
            }
        }
        row.addView(strip)

        if (iconBitmap != null) {
            val icon = ImageView(context).apply {
                setImageBitmap(iconBitmap)
                layoutParams = LinearLayout.LayoutParams((22 * d).toInt(), (22 * d).toInt()).apply {
                    marginEnd = (10 * d).toInt()
                }
            }
            row.addView(icon)
        }

        val titleTv = TextView(context).apply {
            text = label
            setTextColor(if (selected) Color.WHITE else 0xFFE2E6EE.toInt())
            textSize = 13.5f
            typeface = Typeface.create(
                Typeface.DEFAULT,
                if (selected || unreadCount > 0) Typeface.BOLD else Typeface.NORMAL,
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * d).toInt()
            }
        }
        row.addView(titleTv)

        if (unreadCount > 0) {
            val badge = TextView(context).apply {
                text = if (unreadCount > 99) "99+" else unreadCount.toString()
                setTextColor(Color.WHITE)
                textSize = 11f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_hub_unread_badge)
                setPadding((7 * d).toInt(), (1 * d).toInt(), (7 * d).toInt(), (1 * d).toInt())
            }
            row.addView(badge)
        }

        return row
    }
}
