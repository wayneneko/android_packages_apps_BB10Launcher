/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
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
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubFilter
import org.p26.bb10launcher.hub.HubUiState
import org.p26.bb10launcher.hub.mail.MailHubController
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.BELL
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.BLUETOOTH
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.CALL_BIDIR
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.EMAIL_ENVELOPE
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.FLAG
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.HUB_STACK
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.PAPERCLIP
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.PRIORITY_ARROW
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.SETTINGS_GEAR
import org.p26.bb10launcher.ui.hub.HubCategoryIcons.Glyph.SMS_BUBBLE
import org.p26.bb10launcher.util.IconLoader
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Authentic BlackBerry 10 OS 10.3 Left Account & Category Push-Drawer
 * (calibrated 1:1 to Passport Screenshot 2 `IMG_20261124_220459_102155.png` and Video `00:08–00:12`).
 *
 * Visuals & Push-Transition Mechanics:
 * - Pure `#FF000000` pitch-black left panel (`56%` width when laid out, fallback `252dp`),
 *   `1px #222222` row dividers, and a top one-handed thumb reachability spacer (`110dp + topInset`).
 * - Synchronously drives `onDrawerProgressChanged(openFraction, pushOffsetPx)` during both finger
 *   drags and settle animations so `HubPageView` pushes `contentColumn` right and dims it `0..22%`.
 * - Fires `onDrawerOpenedSeen` once per open cycle as soon as `openFraction >= 0.35f` so the
 *   bottom-bar `☰` Red Splat (`*`) clears immediately upon opening the drawer.
 * - Supports leftward swipe anywhere on the open drawer or tapping the right peeked area (`scrim`)
 *   to glide smoothly closed.
 */
class HubFilterDrawerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var onFilterSelected: ((HubFilter) -> Unit)? = null
    var onAppPackageLongPressed: ((packageName: String, userId: Int, appName: String) -> Unit)? = null
    var onOpenAttachmentsClicked: (() -> Unit)? = null
    var onOpenMailAccountsClicked: (() -> Unit)? = null
    var onOpenSettingsClicked: (() -> Unit)? = null
    var onDrawerProgressChanged: ((openFraction: Float, pushOffsetPx: Float) -> Unit)? = null
    var onDrawerOpenedSeen: (() -> Unit)? = null

    var isOpen: Boolean = false
        private set

    var currentOpenFraction: Float = 0f
        private set

    private val d: Float = resources.displayMetrics.density
    private val fallbackDrawerWidthPx: Int = (281.5f * d).roundToInt()
    private val baseTopSpacerPx: Int = (119f * d).roundToInt()
    private val minRowHeightPx: Int = (50f * d).roundToInt()
    private val rowDividerHeightPx: Int = maxOf(2, (0.77f * d).roundToInt())
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val decelerate = DecelerateInterpolator()

    private val pureBlackColor: Int = ContextCompat.getColor(context, R.color.bb10_hub_drawer_bg)
    private val selectedRowColor: Int = ContextCompat.getColor(context, R.color.bb10_hub_drawer_selected)
    private val selectedRowPressedColor: Int = ContextCompat.getColor(context, R.color.bb10_accent_dark)
    private val dividerColor: Int = ContextCompat.getColor(context, R.color.bb10_hub_drawer_divider)
    private val accentColor: Int = ContextCompat.getColor(context, R.color.bb10_accent)

    private var drawerWidthPx: Int = fallbackDrawerWidthPx
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0

    private val scrim: View
    private val panel: LinearLayout
    private val scrollView: ScrollView
    private val listContainer: LinearLayout
    private var topSpacerView: View? = null

    private var pendingState: HubUiState? = null
    private var pendingIconLoader: IconLoader? = null
    private var needsRender: Boolean = false
    private var hasRenderedOnce: Boolean = false
    private var seenFiredForCurrentOpen: Boolean = false

    private var progressAnimator: ValueAnimator? = null
    private var velocityTracker: VelocityTracker? = null
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var dragStartFraction: Float = 0f
    private var isSelfDragging: Boolean = false

    init {
        visibility = GONE
        isClickable = true
        isFocusable = true

        // Right peeked area hit target (HubPageView handles 0..22% dim on contentColumn via push callback)
        scrim = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            alpha = 0f
            setOnClickListener { close() }
        }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pureBlackColor)
            translationX = -drawerWidthPx.toFloat()
            isClickable = true
        }

        scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            setBackgroundColor(pureBlackColor)
            clipToPadding = false
        }

        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pureBlackColor)
        }

        scrollView.addView(
            listContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        panel.addView(
            scrollView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        addView(panel, LayoutParams(drawerWidthPx, LayoutParams.MATCH_PARENT, Gravity.START))
    }

    fun drawerPanelWidth(): Int {
        val laidOutWidth = when {
            width > 0 -> width
            (parent as? View)?.width ?: 0 > 0 -> (parent as View).width
            else -> 0
        }
        return if (laidOutWidth > 0) {
            (laidOutWidth * PANEL_WIDTH_FRACTION).roundToInt().coerceAtLeast(1)
        } else {
            fallbackDrawerWidthPx
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val specW = MeasureSpec.getSize(widthMeasureSpec)
        val targetW = if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && specW > 0) {
            (specW * PANEL_WIDTH_FRACTION).roundToInt().coerceAtLeast(1)
        } else {
            drawerPanelWidth()
        }
        if (targetW != drawerWidthPx || panel.layoutParams.width != targetW) {
            drawerWidthPx = targetW
            panel.layoutParams = panel.layoutParams.apply { width = targetW }
            panel.translationX = -targetW * (1f - currentOpenFraction)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (visibility == VISIBLE && (isOpen || currentOpenFraction > 0f)) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != VISIBLE) return super.onInterceptTouchEvent(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                dragStartFraction = currentOpenFraction
                isSelfDragging = false
                resetVelocityTracker(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                if (isSelfDragging) return true
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (dx < -touchSlop && abs(dx) > abs(dy) * HORIZONTAL_SWIPE_DOMINANCE) {
                    isSelfDragging = true
                    progressAnimator?.cancel()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                isSelfDragging = false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != VISIBLE) return super.onTouchEvent(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                dragStartFraction = currentOpenFraction
                isSelfDragging = false
                resetVelocityTracker(ev)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!isSelfDragging && dx < -touchSlop && abs(dx) > abs(dy) * HORIZONTAL_SWIPE_DOMINANCE) {
                    isSelfDragging = true
                    progressAnimator?.cancel()
                }
                if (isSelfDragging) {
                    val w = drawerPanelWidth().coerceAtLeast(1).toFloat()
                    val nextFraction = (dragStartFraction + dx / w).coerceIn(0f, 1f)
                    applyFraction(nextFraction)
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                recycleVelocityTracker()

                if (isSelfDragging) {
                    isSelfDragging = false
                    if (needsRender) renderNow()
                    val closeFlingThreshold = -FLING_VELOCITY_DP_PER_SEC * d
                    if (vx < closeFlingThreshold || currentOpenFraction < (1f - SETTLE_OPEN_FRACTION)) {
                        close()
                    } else {
                        open()
                    }
                    return true
                }
                if (ev.x > drawerPanelWidth() * currentOpenFraction) {
                    close()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                if (isSelfDragging) {
                    isSelfDragging = false
                    if (needsRender) renderNow()
                    if (currentOpenFraction < 0.5f) {
                        close()
                    } else {
                        open()
                    }
                    return true
                }
            }
        }
        return super.onTouchEvent(ev)
    }

    fun applySystemInsets(topInset: Int, bottomInset: Int) {
        topInsetPx = topInset.coerceAtLeast(0)
        bottomInsetPx = bottomInset.coerceAtLeast(0)
        panel.setPadding(0, 0, 0, bottomInsetPx)
        topSpacerView?.let { spacer ->
            val targetH = baseTopSpacerPx + topInsetPx
            val lp = spacer.layoutParams
            if (lp != null && lp.height != targetH) {
                lp.height = targetH
                spacer.layoutParams = lp
            }
        }
    }

    fun bind(state: HubUiState, iconLoader: IconLoader) {
        pendingState = state
        pendingIconLoader = iconLoader
        needsRender = true
        if ((isOpen || visibility == VISIBLE) && !isSelfDragging) {
            renderNow()
        }
    }

    fun refreshDynamicEntries() {
        needsRender = true
        if ((isOpen || visibility == VISIBLE) && !isSelfDragging) {
            renderNow()
        }
    }

    fun setInteractiveDragFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        progressAnimator?.cancel()
        ensureRendered()
        if (visibility != VISIBLE) {
            visibility = VISIBLE
        }
        syncPanelWidth()
        applyFraction(clamped)
    }

    fun settleInteractiveDrag(velocityX: Float) {
        val flingThreshold = FLING_VELOCITY_DP_PER_SEC * d
        val shouldOpen = velocityX >= -flingThreshold &&
            (currentOpenFraction >= SETTLE_OPEN_FRACTION || velocityX > flingThreshold)
        if (shouldOpen) {
            open()
        } else {
            close()
        }
    }

    fun open() {
        ensureRendered()
        isSelfDragging = false
        isOpen = true
        if (visibility != VISIBLE) {
            visibility = VISIBLE
        }
        syncPanelWidth()

        if (currentOpenFraction >= 0.999f && progressAnimator?.isRunning != true) {
            applyFraction(1f)
            return
        }
        animateToFraction(target = 1f, hideOnEnd = false)
    }

    fun close() {
        if (!isOpen && visibility != VISIBLE && currentOpenFraction <= 0f) return
        isOpen = false
        isSelfDragging = false
        recycleVelocityTracker()
        parent?.requestDisallowInterceptTouchEvent(false)

        if (currentOpenFraction <= 0.001f) {
            progressAnimator?.cancel()
            applyFraction(0f)
            visibility = GONE
            seenFiredForCurrentOpen = false
            return
        }
        animateToFraction(target = 0f, hideOnEnd = true)
    }

    override fun onDetachedFromWindow() {
        progressAnimator?.cancel()
        recycleVelocityTracker()
        super.onDetachedFromWindow()
    }

    private fun ensureRendered() {
        if (needsRender || !hasRenderedOnce) {
            renderNow()
        }
    }

    private fun syncPanelWidth(): Int {
        val w = drawerPanelWidth()
        if (w != drawerWidthPx || panel.layoutParams.width != w) {
            drawerWidthPx = w
            panel.layoutParams = panel.layoutParams.apply { width = w }
        }
        return w
    }

    private fun applyFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val w = drawerPanelWidth()
        currentOpenFraction = clamped
        panel.translationX = -w * (1f - clamped)
        scrim.alpha = clamped

        val pushOffsetPx = w * clamped
        onDrawerProgressChanged?.invoke(clamped, pushOffsetPx)

        if (clamped >= SEEN_TRIGGER_FRACTION && !seenFiredForCurrentOpen) {
            seenFiredForCurrentOpen = true
            onDrawerOpenedSeen?.invoke()
        }
    }

    private fun animateToFraction(target: Float, hideOnEnd: Boolean) {
        progressAnimator?.cancel()
        val start = currentOpenFraction.coerceIn(0f, 1f)
        val distance = abs(target - start)
        if (distance <= 0.001f) {
            applyFraction(target)
            if (hideOnEnd) {
                visibility = GONE
                seenFiredForCurrentOpen = false
            }
            return
        }

        val baseDuration = if (target > start) OPEN_DURATION_MS else CLOSE_DURATION_MS
        val duration = (baseDuration * distance).toLong().coerceIn(MIN_ANIM_DURATION_MS, baseDuration)

        progressAnimator = ValueAnimator.ofFloat(start, target).apply {
            this.duration = duration
            interpolator = decelerate
            var wasCanceled = false
            addUpdateListener { anim ->
                val value = anim.animatedValue as Float
                applyFraction(value)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    wasCanceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (wasCanceled) return
                    applyFraction(target)
                    if (hideOnEnd) {
                        visibility = GONE
                        seenFiredForCurrentOpen = false
                    }
                }
            })
            start()
        }
    }

    private fun renderNow() {
        val state = pendingState ?: return
        val iconLoader = pendingIconLoader ?: return
        needsRender = false
        hasRenderedOnce = true

        val savedScrollY = scrollView.scrollY
        listContainer.removeAllViews()

        // Top one-handed thumb reachability spacer (~20% screen height: 110dp + topInset)
        val spacer = View(context).apply {
            setBackgroundColor(pureBlackColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                baseTopSpacerPx + topInsetPx,
            )
        }
        topSpacerView = spacer
        listContainer.addView(spacer)
        listContainer.addView(createHorizontalDivider())

        // 1. Hub (All)
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_all),
                subtitle = null,
                glyph = HUB_STACK,
                iconBitmap = null,
                unreadCount = state.totalUnreadCount,
                hasUnseen = false,
                selected = state.activeFilter == HubFilter.All,
            ) {
                selectAndClose(HubFilter.All)
            },
        )

        // 2. Priority Hub
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_priority),
                subtitle = null,
                glyph = PRIORITY_ARROW,
                iconBitmap = null,
                unreadCount = state.unreadPriorityCount,
                hasUnseen = false,
                selected = state.activeFilter == HubFilter.Priority,
            ) {
                selectAndClose(HubFilter.Priority)
            },
        )

        // 2b. Flagged (已标旗)
        val flagSelected = state.activeFilter == HubFilter.Flagged
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_flagged),
                subtitle = null,
                glyph = FLAG,
                glyphTint = if (!flagSelected && state.flaggedCount > 0) {
                    ContextCompat.getColor(context, R.color.bb10_splat_red)
                } else {
                    Color.WHITE
                },
                iconBitmap = null,
                unreadCount = state.flaggedCount,
                hasUnseen = false,
                selected = flagSelected,
            ) {
                selectAndClose(HubFilter.Flagged)
            },
        )

        // 2c. Global Attachment View (全局附件视图)
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_drawer_attachments),
                subtitle = null,
                glyph = PAPERCLIP,
                iconBitmap = null,
                unreadCount = 0,
                hasUnseen = false,
                selected = state.activeFilter == HubFilter.Attachments,
            ) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close()
                onOpenAttachmentsClicked?.invoke()
            },
        )

        // 3. Notifications (通知)
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_notifications),
                subtitle = null,
                glyph = BELL,
                iconBitmap = null,
                unreadCount = state.unreadNotificationCount,
                hasUnseen = state.hasUnseenNotifications,
                selected = state.activeFilter == HubFilter.Notifications,
            ) {
                selectAndClose(HubFilter.Notifications)
            },
        )

        // 4. Text Messages / SMS (信息)
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_sms),
                subtitle = null,
                glyph = SMS_BUBBLE,
                iconBitmap = null,
                unreadCount = state.unreadSmsCount,
                hasUnseen = state.hasUnseenSms,
                selected = state.activeFilter == HubFilter.Sms,
            ) {
                selectAndClose(HubFilter.Sms)
            },
        )

        // 5. Calls (通话 / 全部)
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_filter_calls),
                subtitle = context.getString(R.string.hub_filter_calls_sub),
                glyph = CALL_BIDIR,
                iconBitmap = null,
                unreadCount = state.unreadCallCount,
                hasUnseen = state.hasUnseenCalls,
                selected = state.activeFilter == HubFilter.Calls,
            ) {
                selectAndClose(HubFilter.Calls)
            },
        )

        // 6. Conditional Bluetooth (蓝牙)
        if (state.showBluetoothTab) {
            addRowWithDivider(
                buildFilterRow(
                    label = context.getString(R.string.hub_filter_bluetooth),
                    subtitle = null,
                    glyph = BLUETOOTH,
                    iconBitmap = null,
                    unreadCount = state.unreadBluetoothCount,
                    hasUnseen = state.hasUnseenBluetooth,
                    selected = state.activeFilter == HubFilter.Bluetooth,
                ) {
                    selectAndClose(HubFilter.Bluetooth)
                },
            )
        }

        // 7. Native Phase 2 Email Accounts (IMAP / POP3 / JMAP)
        val mailController = MailHubController.getInstance(context)
        val mailAccounts = mailController.getAccounts()
        if (mailAccounts.isNotEmpty()) {
            val mailItems = mailController.mailItems.value
            val selectedMailAcc = state.activeFilter as? HubFilter.MailAccount
            for (acc in mailAccounts) {
                val accPrefix = "mail:${acc.id}:"
                val accUnread = mailItems.count { !it.isRead && it.id.startsWith(accPrefix) }
                val accUnseen = mailItems.any { it.isUnseen && !it.isRead && it.id.startsWith(accPrefix) }
                val isSelected = selectedMailAcc?.accountId == acc.id
                val accLabel = acc.displayName.ifBlank { acc.email }
                val accSub = acc.email.takeIf { !it.equals(accLabel, ignoreCase = true) }
                addRowWithDivider(
                    buildFilterRow(
                        label = accLabel,
                        subtitle = accSub,
                        glyph = EMAIL_ENVELOPE,
                        glyphTint = if (isSelected) Color.WHITE else acc.colorArgb,
                        iconBitmap = null,
                        unreadCount = accUnread,
                        hasUnseen = accUnseen,
                        selected = isSelected,
                    ) {
                        selectAndClose(
                            HubFilter.MailAccount(
                                accountId = acc.id,
                                displayName = accLabel,
                                colorArgb = acc.colorArgb,
                            ),
                        )
                    },
                )
            }
        }

        // 8. Dynamic per-app account rows
        val filteredSummaries = if (mailAccounts.isNotEmpty()) {
            state.appSummaries.filterNot { it.packageName == context.packageName }
        } else {
            state.appSummaries
        }
        if (filteredSummaries.isNotEmpty()) {
            val selectedByPkg = state.activeFilter as? HubFilter.ByPackage
            for (summary in filteredSummaries) {
                val bmp = iconLoader.getPackageIcon(summary.packageName, summary.userId)
                val isSelected = selectedByPkg != null &&
                    selectedByPkg.packageName == summary.packageName &&
                    selectedByPkg.userId == summary.userId
                addRowWithDivider(
                    buildFilterRow(
                        label = summary.appName,
                        subtitle = null,
                        glyph = null,
                        iconBitmap = bmp,
                        unreadCount = summary.unreadCount,
                        hasUnseen = summary.hasUnseen,
                        selected = isSelected,
                        onLongClick = {
                            onAppPackageLongPressed?.invoke(
                                summary.packageName,
                                summary.userId,
                                summary.appName,
                            )
                        },
                    ) {
                        selectAndClose(
                            HubFilter.ByPackage(summary.packageName, summary.userId, summary.appName),
                        )
                    },
                )
            }
        }

        // 9. Email Accounts Management & Hub Settings
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_drawer_email_accounts),
                subtitle = null,
                glyph = EMAIL_ENVELOPE,
                glyphTint = accentColor,
                iconBitmap = null,
                unreadCount = 0,
                hasUnseen = false,
                selected = false,
            ) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close()
                onOpenMailAccountsClicked?.invoke()
            },
        )
        addRowWithDivider(
            buildFilterRow(
                label = context.getString(R.string.hub_drawer_settings),
                subtitle = null,
                glyph = SETTINGS_GEAR,
                iconBitmap = null,
                unreadCount = 0,
                hasUnseen = false,
                selected = false,
            ) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close()
                onOpenSettingsClicked?.invoke()
            },
        )

        if (savedScrollY > 0) {
            scrollView.post { scrollView.scrollTo(0, savedScrollY) }
        }
    }

    private fun addRowWithDivider(row: View) {
        listContainer.addView(
            row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        listContainer.addView(createHorizontalDivider())
    }

    private fun selectAndClose(filter: HubFilter) {
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        pendingState?.let { current ->
            if (current.activeFilter != filter) {
                pendingState = current.copy(activeFilter = filter)
                renderNow()
            }
        }
        onFilterSelected?.invoke(filter)
        close()
    }

    private fun buildFilterRow(
        label: String,
        subtitle: String?,
        glyph: Glyph?,
        glyphTint: Int = Color.WHITE,
        iconBitmap: Bitmap?,
        unreadCount: Int,
        hasUnseen: Boolean,
        selected: Boolean,
        onLongClick: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = minRowHeightPx
            background = createRowBackground(selected)
            setPadding(dp(12f), 0, dp(14f), 0)
            clipChildren = false
            clipToPadding = false
            isClickable = true
            isLongClickable = onLongClick != null
            isFocusable = true
            contentDescription = if (subtitle != null) "$label, $subtitle" else label
            setOnClickListener { onClick() }
            if (onLongClick != null) {
                setOnLongClickListener {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onLongClick()
                    true
                }
            }
        }

        // Left icon container + optional top-right BB10 Red Splat (*)
        val iconFrame = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(dp(33f), dp(33f)).apply {
                marginEnd = dp(11f)
            }
        }

        val iconSize = dp(27f)
        val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            when {
                glyph != null -> setImageDrawable(HubCategoryIcons.createDrawable(glyph, glyphTint))
                iconBitmap != null -> setImageBitmap(iconBitmap)
            }
        }
        iconFrame.addView(
            iconView,
            LayoutParams(iconSize, iconSize, Gravity.CENTER),
        )

        if (hasUnseen) {
            val splatView = ImageView(context).apply {
                setImageResource(R.drawable.ic_bb10_splat)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            iconFrame.addView(
                splatView,
                LayoutParams(dp(16f), dp(16f), Gravity.TOP or Gravity.END).apply {
                    topMargin = -dp(1f)
                    marginEnd = -dp(2f)
                },
            )
        }
        row.addView(iconFrame)

        // Label column (primary title + optional 2nd-line subtitle e.g. Calls -> All / 全部)
        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }

        val titleTv = TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17.5f)
            typeface = if (selected || unreadCount > 0) {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            } else {
                Typeface.DEFAULT
            }
            includeFontPadding = false
            isFallbackLineSpacing = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textColumn.addView(titleTv)

        if (!subtitle.isNullOrEmpty()) {
            val subTv = TextView(context).apply {
                text = subtitle
                setTextColor(if (selected) SUBTITLE_SELECTED_COLOR else SUBTITLE_UNSELECTED_COLOR)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
                includeFontPadding = false
                isFallbackLineSpacing = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(2f)
                }
            }
            textColumn.addView(subTv)
        }
        row.addView(textColumn)

        // Unread count oval pill (selected #005A80 dark-cyan or #1C1C1C charcoal with 1px #333333 stroke)
        if (unreadCount > 0) {
            val badge = TextView(context).apply {
                text = if (unreadCount > 999) "999+" else unreadCount.toString()
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isFallbackLineSpacing = false
                minWidth = dp(30f)
                minimumHeight = dp(24f)
                setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
                background = createCountPillDrawable(selected)
            }
            row.addView(
                badge,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        return row
    }

    private fun createRowBackground(selected: Boolean): Drawable {
        val baseColor = if (selected) selectedRowColor else pureBlackColor
        val pressedColor = if (selected) selectedRowPressedColor else ROW_PRESSED_DARK_COLOR

        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(pressedColor)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(if (selected) selectedRowColor else 0x260092CC)
            setStroke(maxOf(1, dp(1.5f)), if (selected) Color.WHITE else accentColor)
        }
        val idle = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(baseColor)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(StateSet.WILD_CARD, idle)
        }
    }

    private fun createCountPillDrawable(selected: Boolean): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * d
            if (selected) {
                setColor(PILL_SELECTED_BG_COLOR)
            } else {
                setColor(PILL_UNSELECTED_BG_COLOR)
                setStroke(1, PILL_UNSELECTED_STROKE_COLOR)
            }
        }
    }

    private fun createHorizontalDivider(): View {
        return View(context).apply {
            setBackgroundColor(dividerColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                rowDividerHeightPx,
            )
        }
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
        private const val PANEL_WIDTH_FRACTION = 0.508f
        private const val SEEN_TRIGGER_FRACTION = 0.35f
        private const val SETTLE_OPEN_FRACTION = 0.36f
        private const val FLING_VELOCITY_DP_PER_SEC = 450f
        private const val HORIZONTAL_SWIPE_DOMINANCE = 1.15f

        private const val OPEN_DURATION_MS = 200L
        private const val CLOSE_DURATION_MS = 180L
        private const val MIN_ANIM_DURATION_MS = 85L

        private const val SUBTITLE_UNSELECTED_COLOR = 0xFF8E8E8E.toInt()
        private const val SUBTITLE_SELECTED_COLOR = 0xFFD8F0FA.toInt()
        private const val ROW_PRESSED_DARK_COLOR = 0xFF1A1E24.toInt()

        private const val PILL_SELECTED_BG_COLOR = 0xFF005A80.toInt()
        private const val PILL_UNSELECTED_BG_COLOR = 0xFF1C1C1C.toInt()
        private const val PILL_UNSELECTED_STROKE_COLOR = 0xFF333333.toInt()
    }
}
