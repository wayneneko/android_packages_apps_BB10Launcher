/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.hub

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.CalendarContract
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCalendarEvent
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Signature BlackBerry 10 Hub pull-down schedule peek panel.
 *
 * Normally collapsed (`height = 0`); pulling down at the top of the Hub list or tapping the
 * header calendar icon smoothly reveals upcoming 7-day calendar events with UTC-correct all-day
 * formatting and cancellation-safe height animations.
 */
class HubCalendarPeekView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    var onEventClicked: ((HubCalendarEvent) -> Unit)? = null
    var onDialInClicked: ((String) -> Unit)? = null
    var onRsvpClicked: ((HubCalendarEvent, Int) -> Unit)? = null
    var onLateEmailClicked: ((HubCalendarEvent) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val maxPanelHeightPx = (340 * d).toInt()
    private val timeFormat = DateFormat.getTimeFormat(context.applicationContext)
    private val localDayFormat = SimpleDateFormat(
        DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEd"),
        Locale.getDefault(),
    )
    private val utcDayFormat = SimpleDateFormat(
        DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEd"),
        Locale.getDefault(),
    ).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private val eventsContainer: LinearLayout
    private val emptyLabel: TextView
    private var heightAnimator: ValueAnimator? = null
    private var currentEvents: List<HubCalendarEvent> = emptyList()

    var isExpanded: Boolean = false
        private set

    init {
        orientation = VERTICAL
        setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_calendar_bg))
        clipChildren = true
        clipToPadding = true
        visibility = GONE

        val titleRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * d).toInt(), (9 * d).toInt(), (14 * d).toInt(), (6 * d).toInt())
        }
        val titleText = TextView(context).apply {
            text = context.getString(R.string.hub_calendar_title)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_accent))
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val collapseHint = TextView(context).apply {
            text = "▲"
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
            textSize = 11f
            setPadding((8 * d).toInt(), (2 * d).toInt(), (4 * d).toInt(), (2 * d).toInt())
            setOnClickListener { collapse() }
        }
        titleRow.addView(titleText)
        titleRow.addView(collapseHint)
        addView(titleRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        eventsContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding((12 * d).toInt(), 0, (12 * d).toInt(), (8 * d).toInt())
        }
        addView(eventsContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        emptyLabel = TextView(context).apply {
            text = context.getString(R.string.hub_calendar_empty)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            textSize = 12.5f
            setPadding((14 * d).toInt(), (4 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
        }
        addView(emptyLabel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val bottomDivider = View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_hub_divider))
        }
        addView(bottomDivider, LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, d.toInt())))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val clampedHSpec = if (mode == MeasureSpec.UNSPECIFIED) {
            MeasureSpec.makeMeasureSpec(maxPanelHeightPx, MeasureSpec.AT_MOST)
        } else {
            val size = MeasureSpec.getSize(heightMeasureSpec).coerceAtMost(maxPanelHeightPx)
            MeasureSpec.makeMeasureSpec(size, mode)
        }
        super.onMeasure(widthMeasureSpec, clampedHSpec)
    }

    fun submitEvents(events: List<HubCalendarEvent>) {
        if (events == currentEvents) return
        currentEvents = events
        eventsContainer.removeAllViews()

        if (events.isEmpty()) {
            emptyLabel.visibility = VISIBLE
            eventsContainer.visibility = GONE
        } else {
            emptyLabel.visibility = GONE
            eventsContainer.visibility = VISIBLE
            for (event in events.take(MAX_VISIBLE_EVENTS)) {
                eventsContainer.addView(buildEventRow(event))
            }
        }

        if (isExpanded) {
            layoutParams = layoutParams.apply { height = LayoutParams.WRAP_CONTENT }
            requestLayout()
        }
    }

    fun measureTargetHeight(parentWidth: Int): Int {
        val w = parentWidth.coerceAtLeast(1)
        val prevVis = visibility
        visibility = VISIBLE
        measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(maxPanelHeightPx, MeasureSpec.AT_MOST),
        )
        val measured = measuredHeight.coerceAtMost(maxPanelHeightPx)
        visibility = prevVis
        return measured
    }

    fun setInteractiveHeight(heightPx: Int) {
        heightAnimator?.cancel()
        if (heightPx <= 0) {
            visibility = GONE
            layoutParams = layoutParams.apply { height = 0 }
            return
        }
        visibility = VISIBLE
        layoutParams = layoutParams.apply { height = heightPx.coerceAtMost(maxPanelHeightPx) }
        requestLayout()
    }

    fun expand(parentWidth: Int) {
        heightAnimator?.cancel()
        val targetH = measureTargetHeight(parentWidth).coerceAtLeast((56 * d).toInt())
        isExpanded = true
        visibility = VISIBLE
        animateHeightTo(targetH, endAsWrapContent = true)
    }

    fun collapse() {
        isExpanded = false
        heightAnimator?.cancel()
        if (visibility != VISIBLE) return
        animateHeightTo(0, endAsWrapContent = false)
    }

    fun toggle(parentWidth: Int) {
        if (isExpanded) collapse() else expand(parentWidth)
    }

    private fun animateHeightTo(targetPx: Int, endAsWrapContent: Boolean) {
        val startH = if (visibility == VISIBLE) {
            if (height > 0) height else layoutParams.height.coerceAtLeast(0)
        } else {
            0
        }
        heightAnimator = ValueAnimator.ofInt(startH, targetPx).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            var wasCanceled = false
            addUpdateListener { anim ->
                val value = anim.animatedValue as Int
                layoutParams = layoutParams.apply { height = value }
                requestLayout()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    wasCanceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (wasCanceled) return
                    if (targetPx == 0) {
                        visibility = GONE
                    } else if (endAsWrapContent) {
                        layoutParams = layoutParams.apply { height = LayoutParams.WRAP_CONTENT }
                        requestLayout()
                    }
                }
            })
            start()
        }
    }

    private fun buildEventRow(event: HubCalendarEvent): View {
        val cardCol = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding((4 * d).toInt(), (6 * d).toInt(), (4 * d).toInt(), (7 * d).toInt())
        }

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setBackgroundResource(R.drawable.bg_icon_focus_selector)
            setOnClickListener { onEventClicked?.invoke(event) }
        }

        val colorBar = View(context).apply {
            setBackgroundColor(event.calendarColor)
            layoutParams = LayoutParams((3 * d).toInt(), (32 * d).toInt()).apply {
                marginEnd = (8 * d).toInt()
            }
        }

        val timeCol = TextView(context).apply {
            text = formatEventTime(event)
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_secondary))
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LayoutParams((98 * d).toInt(), LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (8 * d).toInt()
            }
        }

        val infoCol = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = event.title.ifBlank { context.getString(R.string.hub_calendar_untitled) }
            setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_primary))
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        titleRow.addView(titleTv)

        if (event.hasConflict) {
            val conflictBadge = TextView(context).apply {
                text = context.getString(R.string.hub_calendar_conflict_badge)
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 8f * d
                    setColor(ContextCompat.getColor(context, R.color.bb10_splat_red))
                }
                setPadding((6 * d).toInt(), (1.5f * d).toInt(), (6 * d).toInt(), (1.5f * d).toInt())
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = (6 * d).toInt()
                }
            }
            titleRow.addView(conflictBadge)
        }
        infoCol.addView(titleRow)

        if (event.location.isNotEmpty()) {
            val locTv = TextView(context).apply {
                text = event.location
                setTextColor(ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary))
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            infoCol.addView(locTv)
        }

        row.addView(colorBar)
        row.addView(timeCol)
        row.addView(infoCol)
        cardCol.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Quick action chips: Conference Dial-In, Accept/Tentative/Decline RSVP, and "I'll be late"
        val chipsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = (5 * d).toInt()
                marginStart = (11 * d).toInt()
            }
        }
        val chipsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val accentColor = ContextCompat.getColor(context, R.color.bb10_accent)
        val dialIn = event.conferenceDialIn?.takeIf { it.isNotBlank() }
        if (dialIn != null) {
            chipsRow.addView(
                buildActionChip(
                    label = "📞 " + context.getString(R.string.hub_calendar_dial_in),
                    active = true,
                    activeBgColor = accentColor,
                ) {
                    onDialInClicked?.invoke(dialIn)
                },
            )
        }

        if (!event.isEnterprise) {
            val status = event.selfAttendeeStatus
            chipsRow.addView(
                buildActionChip(
                    label = "✓ " + context.getString(R.string.hub_calendar_rsvp_accept),
                    active = status == CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED,
                    activeBgColor = 0xFF15803D.toInt(),
                ) {
                    onRsvpClicked?.invoke(event, CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED)
                },
            )
            chipsRow.addView(
                buildActionChip(
                    label = "? " + context.getString(R.string.hub_calendar_rsvp_tentative),
                    active = status == CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE,
                    activeBgColor = 0xFFD97706.toInt(),
                ) {
                    onRsvpClicked?.invoke(event, CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE)
                },
            )
            chipsRow.addView(
                buildActionChip(
                    label = "✕ " + context.getString(R.string.hub_calendar_rsvp_decline),
                    active = status == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED,
                    activeBgColor = ContextCompat.getColor(context, R.color.bb10_splat_red),
                ) {
                    onRsvpClicked?.invoke(event, CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED)
                },
            )
        }

        if (!event.allDay) {
            chipsRow.addView(
                buildActionChip(
                    label = "✉ " + context.getString(R.string.hub_calendar_ill_be_late),
                    active = false,
                    activeBgColor = accentColor,
                ) {
                    onLateEmailClicked?.invoke(event)
                },
            )
        }

        chipsScroll.addView(chipsRow)
        cardCol.addView(chipsScroll)
        return cardCol
    }

    private fun buildActionChip(
        label: String,
        active: Boolean,
        activeBgColor: Int,
        onClick: () -> Unit,
    ): TextView {
        return TextView(context).apply {
            text = label
            textSize = 10.5f
            typeface = Typeface.create(
                "sans-serif-medium",
                if (active) Typeface.BOLD else Typeface.NORMAL,
            )
            setTextColor(
                if (active) Color.WHITE else ContextCompat.getColor(context, R.color.bb10_hub_text_primary),
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * d
                if (active) {
                    setColor(activeBgColor)
                } else {
                    setColor(ContextCompat.getColor(context, R.color.bb10_hub_surface))
                    setStroke(1, ContextCompat.getColor(context, R.color.bb10_hub_header_divider))
                }
            }
            setPadding((8 * d).toInt(), (3 * d).toInt(), (8 * d).toInt(), (3 * d).toInt())
            isClickable = true
            isFocusable = true
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (5 * d).toInt()
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
    }

    private fun formatEventTime(event: HubCalendarEvent): String {
        val nowLocal = Calendar.getInstance()
        val date = Date(event.beginMs)
        if (event.allDay) {
            val utcCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                timeInMillis = event.beginMs
            }
            val isToday = utcCal.get(Calendar.YEAR) == nowLocal.get(Calendar.YEAR) &&
                utcCal.get(Calendar.MONTH) == nowLocal.get(Calendar.MONTH) &&
                utcCal.get(Calendar.DAY_OF_MONTH) == nowLocal.get(Calendar.DAY_OF_MONTH)
            val dayPrefix = if (isToday) {
                context.getString(R.string.hub_date_today)
            } else {
                utcDayFormat.format(date)
            }
            return "$dayPrefix\n${context.getString(R.string.hub_calendar_all_day)}"
        }

        val localCal = Calendar.getInstance().apply { timeInMillis = event.beginMs }
        val isToday = localCal.get(Calendar.YEAR) == nowLocal.get(Calendar.YEAR) &&
            localCal.get(Calendar.DAY_OF_YEAR) == nowLocal.get(Calendar.DAY_OF_YEAR)
        val dayPrefix = if (isToday) {
            context.getString(R.string.hub_date_today)
        } else {
            localDayFormat.format(date)
        }
        val startStr = timeFormat.format(date)
        val effectiveEnd = event.endTimestampMs.takeIf { it > event.beginMs } ?: event.endMs
        val endPart = if (effectiveEnd > event.beginMs) {
            val endStr = timeFormat.format(Date(effectiveEnd))
            val mins = event.durationMinutes.takeIf { it > 0 }
                ?: ((effectiveEnd - event.beginMs) / 60_000L).toInt()
            val durStr = when {
                mins >= 60 && mins % 60 == 0 -> "${mins / 60}h"
                mins >= 60 -> "${mins / 60}h${mins % 60}m"
                mins > 0 -> "${mins}m"
                else -> ""
            }
            if (durStr.isNotEmpty()) "$startStr–$endStr ($durStr)" else "$startStr–$endStr"
        } else {
            startStr
        }
        return "$dayPrefix\n$endPart"
    }

    override fun onDetachedFromWindow() {
        heightAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val MAX_VISIBLE_EVENTS = 4
    }
}
