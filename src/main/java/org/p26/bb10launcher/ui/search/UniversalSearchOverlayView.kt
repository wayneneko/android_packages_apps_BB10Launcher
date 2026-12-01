/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.search

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.annotation.ColorInt
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.SearchRepository
import org.p26.bb10launcher.model.UniversalSearchRow
import org.p26.bb10launcher.nativecore.HighlightRange
import org.p26.bb10launcher.nativecore.UniversalSearchKind
import org.p26.bb10launcher.ui.hub.HubCategoryIcons
import org.p26.bb10launcher.util.IconLoader
import java.util.Calendar
import java.util.Date
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Authentic BlackBerry 10 OS 10.3 Device Search / Instant Type-to-Search full-screen overlay.
 *
 * Engineered for first-class Zinwa P26 physical QWERTY blind-typing:
 * - Instant `< 0.6ms` synchronous cross-source results across Apps, Contacts, BlackBerry Hub,
 *   and BB10 Settings with `#0092CC` cerulean character match highlights (`titleSpans` / `subtitleSpans`).
 * - `openWithInitialText(initialText, showSoftInput = false)` focuses the input with cursor at end
 *   without popping the soft touch IME when launched from physical keyboard keys.
 * - `DPAD_DOWN` / `DPAD_UP` navigates directly across actionable rows (skipping section headers)
 *   while keeping `searchInput` focused so physical typing and Backspace continue uninterrupted;
 *   `ENTER` / `NUMPAD_ENTER` / `DPAD_CENTER` launches the currently highlighted item immediately.
 */
class UniversalSearchOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Callbacks {
        fun onLaunchApp(entry: AppEntry)
        fun onOpenContact(contactId: Long, lookupKey: String)
        fun onCallNumber(phone: String)
        fun onSendSms(phone: String)
        fun onOpenHubItemById(hubId: String)
        fun onOpenSetting(settingId: String)
        fun onVisibilityChanged(isShowing: Boolean) = Unit
    }

    var searchRepository: SearchRepository? = null
    var iconLoader: IconLoader? = null
    var callbacks: Callbacks? = null

    private var showing: Boolean = false
    val isShowing: Boolean
        get() = showing
    val isOpen: Boolean
        get() = showing

    private val d = resources.displayMetrics.density
    private val fastDecelerate = DecelerateInterpolator()

    private val backdropView: View
    private val mainColumn: LinearLayout
    private val statusBarSpacer: View
    private val headerBar: LinearLayout
    private val searchGlyphView: ImageView
    private val inputPill: LinearLayout
    private val searchInput: AppCompatEditText
    private val clearBtn: TextView
    private val headerDivider: View
    private val closeBtn: TextView
    private val accentRule: View

    private val bodyFrame: FrameLayout
    private val resultsRecycler: RecyclerView
    private val emptyStateCard: LinearLayout
    private val emptyIconView: ImageView
    private val emptyTextView: TextView

    private val layoutManager: LinearLayoutManager
    private val adapter = UniversalResultsAdapter()

    private var suppressWatcher: Boolean = false
    private var consumeNextEnterUp: Boolean = false
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var imeBottomInsetPx: Int = 0

    private var timeFormat = DateFormat.getTimeFormat(context.applicationContext)
    private var shortDateFormat = DateFormat.getDateFormat(context.applicationContext)
    private val reusableCalNow = Calendar.getInstance()
    private val reusableCalRow = Calendar.getInstance()
    private val reusableDate = Date()

    @ColorInt private var colorAccent: Int = 0
    @ColorInt private var colorHeaderBg: Int = 0
    @ColorInt private var colorHeaderDivider: Int = 0
    @ColorInt private var colorSurface: Int = 0
    @ColorInt private var colorSurfaceSelected: Int = 0
    @ColorInt private var colorSectionBg: Int = 0
    @ColorInt private var colorSectionBorderTop: Int = 0
    @ColorInt private var colorSectionBorderBottom: Int = 0
    @ColorInt private var colorSectionText: Int = 0
    @ColorInt private var colorDivider: Int = 0
    @ColorInt private var colorTriageDivider: Int = 0
    @ColorInt private var colorTextPrimary: Int = 0
    @ColorInt private var colorTextSecondary: Int = 0
    @ColorInt private var colorTextTertiary: Int = 0
    @ColorInt private var colorTimeText: Int = 0
    @ColorInt private var colorUnreadGold: Int = 0
    @ColorInt private var colorReadGray: Int = 0
    @ColorInt private var colorCallMissed: Int = 0
    @ColorInt private var colorCallAnswered: Int = 0

    init {
        visibility = GONE
        elevation = 20f * d
        isClickable = true
        isFocusable = true
        clipChildren = false
        clipToPadding = false

        refreshThemePalette()

        // 0. Translucent dark BB10 backdrop (tapping empty area dismisses Universal Search)
        backdropView = View(context).apply {
            setBackgroundColor(COLOR_BACKDROP_SCRIM)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close(animate = true)
            }
        }
        addView(backdropView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        mainColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        addView(mainColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 1. Pure #000000 top status-bar inset spacer matching BB10 OS 10.3
        statusBarSpacer = View(context).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
        }
        mainColumn.addView(
            statusBarSpacer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0),
        )

        // 2. Crisp BB10 Header Bar (R.color.bb10_hub_header_bg)
        headerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(colorHeaderBg)
            minimumHeight = dp(52f)
            isClickable = true
            setPadding(dp(12f), dp(6f), dp(6f), dp(6f))
        }

        searchGlyphView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.SEARCH, colorAccent),
            )
            layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f)).apply {
                marginEnd = dp(10f)
            }
        }

        inputPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = createInputPillBackground()
            setPadding(dp(10f), 0, dp(4f), 0)
            minimumHeight = dp(38f)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginEnd = dp(6f)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        val editText = AppCompatEditText(context).apply {
            background = null
            setTextColor(colorTextPrimary)
            setHintTextColor(colorTextTertiary)
            highlightColor = 0x330092CC
            hint = context.getString(R.string.universal_search_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            includeFontPadding = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(0, dp(7f), dp(4f), dp(7f))
            applyCeruleanCursor(this)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )

            // Re-enable soft IME automatically if the user explicitly taps the text box by touch.
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && !showSoftInputOnFocus) {
                    showSoftInputOnFocus = true
                }
                false
            }

            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        val current = s?.toString().orEmpty()
                        clearBtn.visibility = if (current.isEmpty()) GONE else VISIBLE
                        if (!suppressWatcher && showing) {
                            executeQueryAndRender(current)
                        }
                    }
                },
            )

            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_SEARCH ||
                    actionId == EditorInfo.IME_ACTION_DONE
                ) {
                    executeHighlightedOrFirstResult()
                    true
                } else {
                    false
                }
            }
        }
        searchInput = editText

        clearBtn = TextView(context).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(colorTextSecondary)
            gravity = Gravity.CENTER
            includeFontPadding = false
            visibility = GONE
            isClickable = true
            isFocusable = false
            contentDescription = context.getString(R.string.action_clear)
            background = createBorderlessRipple()
            layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                searchInput.setText("")
                searchInput.requestFocus()
            }
        }

        inputPill.addView(searchInput)
        inputPill.addView(clearBtn)

        headerDivider = View(context).apply {
            setBackgroundColor(colorHeaderDivider)
            layoutParams = LinearLayout.LayoutParams(max(1, dp(1f)), dp(22f)).apply {
                marginEnd = dp(4f)
            }
        }

        closeBtn = TextView(context).apply {
            text = context.getString(R.string.action_cancel)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(colorAccent)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = false
            contentDescription = context.getString(R.string.action_cancel)
            background = createBorderlessRipple()
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            minimumHeight = dp(38f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close(animate = true)
            }
        }

        headerBar.addView(searchGlyphView)
        headerBar.addView(inputPill)
        headerBar.addView(headerDivider)
        headerBar.addView(closeBtn)
        mainColumn.addView(
            headerBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 3. Signature 4dp #0092CC BB10 Cerulean bottom rule
        accentRule = View(context).apply {
            setBackgroundColor(colorAccent)
            isClickable = true
        }
        mainColumn.addView(
            accentRule,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                max(4, dp(4f)),
            ),
        )

        // 4. Body area (tapping uncovered backdrop space below the result sheet closes cleanly)
        bodyFrame = FrameLayout(context).apply {
            clipToPadding = false
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close(animate = true)
            }
        }
        mainColumn.addView(
            bodyFrame,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        // Opaque BB10 results sheet (WRAP_CONTENT so uncovered backdrop below remains tappable)
        layoutManager = LinearLayoutManager(context)
        resultsRecycler = RecyclerView(context).apply {
            this.layoutManager = this@UniversalSearchOverlayView.layoutManager
            this.adapter = this@UniversalSearchOverlayView.adapter
            itemAnimator = null
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            visibility = GONE
            elevation = 4f * d
            isFocusable = false
            isFocusableInTouchMode = false
            setBackgroundColor(colorSurface)
            addOnScrollListener(
                object : RecyclerView.OnScrollListener() {
                    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                        if (newState == RecyclerView.SCROLL_STATE_DRAGGING && imeBottomInsetPx > 0) {
                            hideSoftInput()
                        }
                    }
                },
            )
        }
        bodyFrame.addView(
            resultsRecycler,
            LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        // Empty-results card shown when a non-blank query returns 0 hits across all 4 sources
        emptyStateCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(colorSurface)
            setPadding(dp(18f), dp(18f), dp(18f), dp(18f))
            visibility = GONE
            isClickable = true
            elevation = 4f * d
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(colorSurface)
                setStroke(1, colorDivider)
            }
        }
        emptyIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.SEARCH, colorTextTertiary),
            )
            layoutParams = LinearLayout.LayoutParams(dp(22f), dp(22f)).apply {
                marginEnd = dp(12f)
            }
        }
        emptyTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(colorTextSecondary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }
        emptyStateCard.addView(emptyIconView)
        emptyStateCard.addView(emptyTextView)
        bodyFrame.addView(
            emptyStateCard,
            LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            applySystemInsets(bars.top, bars.bottom, ime.bottom)
            insets
        }
    }

    /**
     * Binds [SearchRepository], [IconLoader], and [Callbacks] in a single call.
     */
    fun bind(
        searchRepository: SearchRepository,
        iconLoader: IconLoader,
        callbacks: Callbacks,
    ) {
        this.searchRepository = searchRepository
        this.iconLoader = iconLoader
        this.callbacks = callbacks
    }

    @JvmOverloads
    fun configure(
        searchRepository: SearchRepository,
        iconLoader: IconLoader,
        callbacks: Callbacks? = this.callbacks,
    ) {
        this.searchRepository = searchRepository
        this.iconLoader = iconLoader
        this.callbacks = callbacks
    }

    @JvmOverloads
    fun applySystemInsets(
        topInset: Int,
        bottomInset: Int,
        imeBottomInset: Int = this.imeBottomInsetPx,
    ) {
        val clampedTop = topInset.coerceAtLeast(0)
        val clampedBottom = bottomInset.coerceAtLeast(0)
        val clampedIme = imeBottomInset.coerceAtLeast(0)
        if (clampedTop == topInsetPx &&
            clampedBottom == bottomInsetPx &&
            clampedIme == imeBottomInsetPx
        ) {
            return
        }
        topInsetPx = clampedTop
        bottomInsetPx = clampedBottom
        imeBottomInsetPx = clampedIme

        statusBarSpacer.layoutParams = statusBarSpacer.layoutParams.apply {
            height = topInsetPx
        }
        val bottomClearance = max(bottomInsetPx, imeBottomInsetPx)
        bodyFrame.setPadding(0, 0, 0, bottomClearance)
    }

    /**
     * Opens the Universal Search overlay immediately with [initialText], placing the cursor at
     * the end of `searchInput` and synchronously rendering search results on the very first frame.
     *
     * When [showSoftInput] is `false` (physical QWERTY blind-typing), `searchInput` acquires focus
     * without popping up the touch IME.
     */
    @JvmOverloads
    fun openWithInitialText(initialText: String, showSoftInput: Boolean = false) {
        cancelRunningAnimations()
        resetVisualTransforms()

        val wasShowing = showing
        showing = true
        consumeNextEnterUp = false
        visibility = VISIBLE

        if (!wasShowing) {
            timeFormat = DateFormat.getTimeFormat(context.applicationContext)
            shortDateFormat = DateFormat.getDateFormat(context.applicationContext)
            callbacks?.onVisibilityChanged(true)
        }

        searchInput.showSoftInputOnFocus = showSoftInput

        suppressWatcher = true
        searchInput.setText(initialText)
        searchInput.setSelection(initialText.length)
        clearBtn.visibility = if (initialText.isEmpty()) GONE else VISIBLE
        suppressWatcher = false

        searchInput.requestFocus()
        if (showSoftInput) {
            searchInput.post {
                if (showing && isAttachedToWindow) {
                    searchInput.requestFocus()
                    val imm = context.getSystemService(InputMethodManager::class.java)
                    imm?.showSoftInput(searchInput, 0)
                }
            }
        } else {
            hideSoftInput()
        }

        executeQueryAndRender(initialText)
    }

    @JvmOverloads
    fun open(showSoftInput: Boolean = true) {
        openWithInitialText("", showSoftInput = showSoftInput)
    }

    /**
     * Re-evaluates the current query in place (e.g., when `READ_CONTACTS` permission is granted
     * or Hub/App state updates while the overlay is visible).
     */
    fun refreshResults() {
        if (!showing) return
        executeQueryAndRender(searchInput.text?.toString().orEmpty())
    }

    /**
     * Closes the Universal Search overlay cleanly.
     */
    @JvmOverloads
    fun close(animate: Boolean = true) {
        if (!showing && visibility != VISIBLE) return
        val wasShowing = showing
        showing = false
        consumeNextEnterUp = false

        cancelRunningAnimations()
        hideSoftInput()
        searchInput.clearFocus()

        if (wasShowing) {
            callbacks?.onVisibilityChanged(false)
        }

        if (!animate || width <= 0 || height <= 0) {
            finalizeHiddenState()
            return
        }

        backdropView.animate()
            .alpha(0f)
            .setDuration(120L)
            .setInterpolator(fastDecelerate)
            .start()

        mainColumn.animate()
            .alpha(0f)
            .translationY(-dp(12f).toFloat())
            .setDuration(120L)
            .setInterpolator(fastDecelerate)
            .withEndAction {
                if (!showing) {
                    finalizeHiddenState()
                }
            }
            .start()
    }

    fun dismiss() {
        close(animate = true)
    }

    fun handleBackPress(): Boolean {
        if (!showing) return false
        close(animate = true)
        return true
    }

    // -------------------------------------------------------------------------
    // Predictive Back support
    // -------------------------------------------------------------------------

    @JvmOverloads
    fun onPredictiveBackStarted(@Suppress("UNUSED_PARAMETER") swipeEdge: Int = 0) {
        if (!showing) return
        cancelRunningAnimations()
    }

    @JvmOverloads
    fun onPredictiveBackProgressed(progress: Float, swipeEdge: Int = 0) {
        if (!showing) return
        cancelRunningAnimations()
        val p = progress.coerceIn(0f, 1f)
        val scale = 1f - 0.06f * p
        val edgeDir = if (swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
        val maxShiftX = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) * 0.08f
        mainColumn.scaleX = scale
        mainColumn.scaleY = scale
        mainColumn.translationX = edgeDir * maxShiftX * p
        mainColumn.translationY = -dp(10f) * p
        mainColumn.alpha = 1f - 0.30f * p
        backdropView.alpha = 1f - 0.55f * p
    }

    fun onPredictiveBackCancelled() {
        if (!showing) return
        cancelRunningAnimations()
        backdropView.animate()
            .alpha(1f)
            .setDuration(150L)
            .setInterpolator(fastDecelerate)
            .start()
        mainColumn.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationX(0f)
            .translationY(0f)
            .setDuration(150L)
            .setInterpolator(fastDecelerate)
            .start()
    }

    // -------------------------------------------------------------------------
    // Zinwa P26 Physical QWERTY Keyboard routing
    // -------------------------------------------------------------------------

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (showing && event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                close(animate = true)
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!showing) return super.dispatchKeyEvent(event)
        if (handleKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /**
     * Handles physical QWERTY / D-Pad navigation and Enter execution while keeping `searchInput`
     * ready for continuous blind-typing.
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!showing) return false

        when (event.keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    close(animate = true)
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (moveSelectionBy(delta = 1)) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_UP -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (moveSelectionBy(delta = -1)) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
                return true
            }

            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_CENTER,
            -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        consumeNextEnterUp = true
                        executeHighlightedOrFirstResult()
                    }
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP && consumeNextEnterUp) {
                    consumeNextEnterUp = false
                    return true
                }
                return true
            }
        }

        // If touch scrolling previously cleared EditText focus, transparently re-focus searchInput
        // so physical typing or Backspace immediately edits the query without dropping a keystroke.
        if (!searchInput.hasFocus() &&
            !event.isCtrlPressed &&
            !event.isAltPressed &&
            !event.isMetaPressed &&
            (event.keyCode == KeyEvent.KEYCODE_DEL ||
                event.keyCode == KeyEvent.KEYCODE_FORWARD_DEL ||
                event.unicodeChar != 0)
        ) {
            searchInput.showSoftInputOnFocus = false
            searchInput.requestFocus()
            searchInput.setSelection(searchInput.text?.length ?: 0)
            return searchInput.dispatchKeyEvent(event)
        }

        return false
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshThemePalette()
        applyPaletteToStaticChrome()
        searchInput.hint = context.getString(R.string.universal_search_hint)
        clearBtn.contentDescription = context.getString(R.string.action_clear)
        closeBtn.text = context.getString(R.string.action_cancel)
        closeBtn.contentDescription = context.getString(R.string.action_cancel)
        timeFormat = DateFormat.getTimeFormat(context.applicationContext)
        shortDateFormat = DateFormat.getDateFormat(context.applicationContext)
        if (showing) {
            executeQueryAndRender(searchInput.text?.toString().orEmpty())
        }
    }

    // -------------------------------------------------------------------------
    // Query execution, selection movement & action dispatch
    // -------------------------------------------------------------------------

    private fun executeQueryAndRender(rawQuery: String) {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            adapter.submitRows(emptyList(), RecyclerView.NO_POSITION)
            resultsRecycler.visibility = GONE
            emptyStateCard.visibility = GONE
            return
        }

        val rows = searchRepository?.queryUniversal(rawQuery).orEmpty()
        if (rows.isEmpty()) {
            adapter.submitRows(emptyList(), RecyclerView.NO_POSITION)
            resultsRecycler.visibility = GONE
            emptyTextView.text = context.getString(R.string.universal_search_empty, trimmed)
            emptyStateCard.visibility = VISIBLE
            return
        }

        val firstActionable = rows.indexOfFirst { it.isActionable }
        emptyStateCard.visibility = GONE
        resultsRecycler.visibility = VISIBLE
        adapter.submitRows(rows, firstActionable)
        layoutManager.scrollToPositionWithOffset(0, 0)
    }

    private fun moveSelectionBy(delta: Int): Boolean {
        val rows = adapter.rows
        if (rows.isEmpty()) return false

        val current = adapter.selectedPosition
        val nextPos = if (delta > 0) {
            val start = if (current in rows.indices) current + 1 else 0
            findActionableForward(rows, start)
        } else {
            val start = if (current in rows.indices) current - 1 else rows.lastIndex
            findActionableBackward(rows, start)
        }

        if (nextPos == RecyclerView.NO_POSITION || nextPos == current) {
            return false
        }

        adapter.updateSelectedPosition(nextPos)
        scrollSelectedPositionIntoView(nextPos, rows)
        return true
    }

    private fun findActionableForward(rows: List<UniversalSearchRow>, fromIdx: Int): Int {
        for (i in fromIdx.coerceAtLeast(0) until rows.size) {
            if (rows[i].isActionable) return i
        }
        return RecyclerView.NO_POSITION
    }

    private fun findActionableBackward(rows: List<UniversalSearchRow>, fromIdx: Int): Int {
        for (i in fromIdx.coerceAtMost(rows.lastIndex) downTo 0) {
            if (rows[i].isActionable) return i
        }
        return RecyclerView.NO_POSITION
    }

    private fun scrollSelectedPositionIntoView(pos: Int, rows: List<UniversalSearchRow>) {
        val firstActionable = findActionableForward(rows, 0)
        if (pos == firstActionable) {
            layoutManager.scrollToPositionWithOffset(0, 0)
            return
        }

        val child = layoutManager.findViewByPosition(pos)
        if (child == null) {
            resultsRecycler.scrollToPosition(pos)
            return
        }

        val topLimit = resultsRecycler.paddingTop
        val bottomLimit = resultsRecycler.height - resultsRecycler.paddingBottom
        if (child.top < topLimit) {
            val includePrecedingHeader = pos > 0 && !rows[pos - 1].isActionable
            if (includePrecedingHeader) {
                val hdr = layoutManager.findViewByPosition(pos - 1)
                if (hdr != null) {
                    resultsRecycler.scrollBy(0, hdr.top - topLimit)
                } else {
                    layoutManager.scrollToPositionWithOffset(pos - 1, 0)
                }
            } else {
                resultsRecycler.scrollBy(0, child.top - topLimit)
            }
        } else if (child.bottom > bottomLimit) {
            resultsRecycler.scrollBy(0, child.bottom - bottomLimit)
        }
    }

    private fun executeHighlightedOrFirstResult() {
        val rows = adapter.rows
        if (rows.isEmpty()) return
        val targetIdx = adapter.selectedPosition.takeIf { it in rows.indices && rows[it].isActionable }
            ?: rows.indexOfFirst { it.isActionable }
        if (targetIdx !in rows.indices) return
        executeRowAction(rows[targetIdx])
    }

    private fun executeRowAction(row: UniversalSearchRow) {
        if (!row.isActionable) return
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        val cb = callbacks
        when (row) {
            is UniversalSearchRow.SectionHeader -> Unit
            is UniversalSearchRow.AppRow -> {
                searchRepository?.recordTargetUsed(row.frecencyKey)
                close(animate = false)
                cb?.onLaunchApp(row.entry)
            }
            is UniversalSearchRow.ContactRow -> {
                searchRepository?.recordTargetUsed(row.frecencyKey)
                close(animate = false)
                cb?.onOpenContact(row.contactId, row.lookupKey)
            }
            is UniversalSearchRow.HubRow -> {
                searchRepository?.recordTargetUsed(row.frecencyKey)
                close(animate = false)
                cb?.onOpenHubItemById(row.hubId)
            }
            is UniversalSearchRow.SettingRow -> {
                searchRepository?.recordTargetUsed(row.frecencyKey)
                close(animate = false)
                cb?.onOpenSetting(row.settingId)
            }
        }
    }

    private fun executeContactCall(row: UniversalSearchRow.ContactRow) {
        if (row.phoneNumber.isBlank()) return
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        searchRepository?.recordTargetUsed(row.frecencyKey)
        val cb = callbacks
        close(animate = false)
        cb?.onCallNumber(row.phoneNumber)
    }

    private fun executeContactSms(row: UniversalSearchRow.ContactRow) {
        if (row.phoneNumber.isBlank()) return
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        searchRepository?.recordTargetUsed(row.frecencyKey)
        val cb = callbacks
        close(animate = false)
        cb?.onSendSms(row.phoneNumber)
    }

    // -------------------------------------------------------------------------
    // Adapter & ViewHolders
    // -------------------------------------------------------------------------

    private inner class UniversalResultsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        var rows: List<UniversalSearchRow> = emptyList()
            private set

        var selectedPosition: Int = RecyclerView.NO_POSITION
            private set

        init {
            setHasStableIds(true)
        }

        @SuppressLint("NotifyDataSetChanged")
        fun submitRows(newRows: List<UniversalSearchRow>, initialSelection: Int) {
            rows = newRows
            selectedPosition = initialSelection
            notifyDataSetChanged()
        }

        fun updateSelectedPosition(newPos: Int) {
            val prev = selectedPosition
            if (prev == newPos) return
            selectedPosition = newPos
            if (prev in rows.indices) {
                notifyItemChanged(prev, PAYLOAD_SELECTION)
            }
            if (newPos in rows.indices) {
                notifyItemChanged(newPos, PAYLOAD_SELECTION)
            }
        }

        override fun getItemCount(): Int = rows.size

        override fun getItemId(position: Int): Long = fnv1a64(rows[position].stableId)

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is UniversalSearchRow.SectionHeader -> VIEW_TYPE_HEADER
            is UniversalSearchRow.AppRow -> VIEW_TYPE_APP
            is UniversalSearchRow.ContactRow -> VIEW_TYPE_CONTACT
            is UniversalSearchRow.HubRow -> VIEW_TYPE_HUB
            is UniversalSearchRow.SettingRow -> VIEW_TYPE_SETTING
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return when (viewType) {
                VIEW_TYPE_HEADER -> SectionHeaderHolder(ctx)
                VIEW_TYPE_APP -> AppRowHolder(ctx)
                VIEW_TYPE_CONTACT -> ContactRowHolder(ctx)
                VIEW_TYPE_HUB -> HubRowHolder(ctx)
                else -> SettingRowHolder(ctx)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val isSelected = position == selectedPosition
            when (val row = rows[position]) {
                is UniversalSearchRow.SectionHeader -> (holder as SectionHeaderHolder).bind(row)
                is UniversalSearchRow.AppRow -> (holder as AppRowHolder).bind(row, isSelected)
                is UniversalSearchRow.ContactRow -> (holder as ContactRowHolder).bind(row, isSelected)
                is UniversalSearchRow.HubRow -> (holder as HubRowHolder).bind(row, isSelected)
                is UniversalSearchRow.SettingRow -> (holder as SettingRowHolder).bind(row, isSelected)
            }
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) {
                val isSelected = position == selectedPosition
                (holder as? SelectableRowHolder)?.bindSelectionOnly(isSelected)
                return
            }
            onBindViewHolder(holder, position)
        }
    }

    private interface SelectableRowHolder {
        fun bindSelectionOnly(isSelected: Boolean)
    }

    private inner class SectionHeaderHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val container = itemView as FrameLayout
        private val topBorder = View(ctx)
        private val titleView = TextView(ctx)
        private val bottomBorder = View(ctx)

        init {
            container.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(28f).coerceAtLeast(1),
            )
            container.isClickable = false
            container.isFocusable = false

            topBorder.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1,
                Gravity.TOP,
            )
            titleView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(14f), 0, dp(14f), 0)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            bottomBorder.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1,
                Gravity.BOTTOM,
            )

            container.addView(topBorder)
            container.addView(titleView)
            container.addView(bottomBorder)
        }

        fun bind(row: UniversalSearchRow.SectionHeader) {
            container.setBackgroundColor(colorSectionBg)
            topBorder.setBackgroundColor(colorSectionBorderTop)
            bottomBorder.setBackgroundColor(colorSectionBorderBottom)
            titleView.setTextColor(colorSectionText)
            titleView.text = when (row.kind) {
                UniversalSearchKind.APP -> context.getString(R.string.universal_search_section_apps)
                UniversalSearchKind.CONTACT -> context.getString(R.string.universal_search_section_contacts)
                UniversalSearchKind.HUB -> context.getString(R.string.universal_search_section_hub)
                UniversalSearchKind.SETTING -> context.getString(R.string.universal_search_section_settings)
            }.ifBlank { row.title }
        }
    }

    private abstract inner class BaseSelectableRowHolder(ctx: Context) :
        RecyclerView.ViewHolder(FrameLayout(ctx)),
        SelectableRowHolder {

        protected val rootFrame: FrameLayout = itemView as FrameLayout
        private val selectionBar = View(ctx)
        protected val contentRow = LinearLayout(ctx)
        private val divider = View(ctx)

        init {
            rootFrame.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            rootFrame.isClickable = true
            rootFrame.isFocusable = false
            rootFrame.foreground = createRowRipple()

            selectionBar.layoutParams = FrameLayout.LayoutParams(
                max(3, dp(3.5f)),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            )

            contentRow.apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            divider.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1,
                Gravity.BOTTOM,
            )

            rootFrame.addView(contentRow)
            rootFrame.addView(selectionBar)
            rootFrame.addView(divider)
        }

        override fun bindSelectionOnly(isSelected: Boolean) {
            rootFrame.setBackgroundColor(if (isSelected) colorSurfaceSelected else colorSurface)
            selectionBar.setBackgroundColor(colorAccent)
            selectionBar.visibility = if (isSelected) VISIBLE else GONE
            divider.setBackgroundColor(colorDivider)
        }
    }

    private inner class AppRowHolder(ctx: Context) : BaseSelectableRowHolder(ctx) {
        private val iconView = ImageView(ctx)
        private val textCol = LinearLayout(ctx)
        private val labelView = TextView(ctx)
        private val packageView = TextView(ctx)

        init {
            contentRow.minimumHeight = dp(54f)
            contentRow.setPadding(dp(14f), dp(8f), dp(14f), dp(8f))

            val iconSizePx = dp(38f)
            iconView.apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(iconSizePx, iconSizePx).apply {
                    marginEnd = dp(12f)
                }
            }

            textCol.apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }

            labelView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }

            packageView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(2f), 0, 0)
                visibility = GONE
            }

            textCol.addView(labelView)
            textCol.addView(packageView)
            contentRow.addView(iconView)
            contentRow.addView(textCol)
        }

        fun bind(row: UniversalSearchRow.AppRow, isSelected: Boolean) {
            bindSelectionOnly(isSelected)
            val loader = iconLoader
            if (loader != null) {
                iconView.setImageBitmap(loader.getAppIcon(row.entry))
            } else {
                iconView.setImageResource(R.drawable.ic_launcher_bb10)
            }

            labelView.setTextColor(colorTextPrimary)
            labelView.text = buildHighlightedText(
                text = row.label,
                spans = row.titleSpans,
                accentColor = colorAccent,
            )

            // Show highlighted package subtitle when query specifically matched package name
            if (row.subtitleSpans.isNotEmpty() && row.titleSpans.isEmpty()) {
                packageView.visibility = VISIBLE
                packageView.setTextColor(colorTextSecondary)
                packageView.text = buildHighlightedText(
                    text = row.packageName,
                    spans = row.subtitleSpans,
                    accentColor = colorAccent,
                )
            } else {
                packageView.visibility = GONE
            }

            rootFrame.setOnClickListener {
                adapter.updateSelectedPosition(bindingAdapterPosition)
                executeRowAction(row)
            }
        }
    }

    private inner class ContactRowHolder(ctx: Context) : BaseSelectableRowHolder(ctx) {
        private val iconBadge = FrameLayout(ctx)
        private val glyphView = ImageView(ctx)
        private val textCol = LinearLayout(ctx)
        private val nameView = TextView(ctx)
        private val phoneView = TextView(ctx)
        private val actionsRow = LinearLayout(ctx)
        private val actionDivider = View(ctx)
        private val callBtn = ImageButton(ctx)
        private val smsDivider = View(ctx)
        private val smsBtn = ImageButton(ctx)

        init {
            contentRow.minimumHeight = dp(56f)
            contentRow.setPadding(dp(14f), dp(7f), dp(6f), dp(7f))

            iconBadge.layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f)).apply {
                marginEnd = dp(12f)
            }
            glyphView.apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(dp(24f), dp(24f), Gravity.CENTER)
            }
            iconBadge.addView(glyphView)

            textCol.apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                ).apply {
                    marginEnd = dp(6f)
                }
            }
            nameView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            phoneView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(2f), 0, 0)
            }
            textCol.addView(nameView)
            textCol.addView(phoneView)

            actionsRow.apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            actionDivider.layoutParams = LinearLayout.LayoutParams(max(1, dp(1f)), dp(26f)).apply {
                marginEnd = dp(2f)
            }
            callBtn.apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = createBorderlessRipple()
                isFocusable = false
                val pad = dp(9f)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f))
            }
            smsDivider.layoutParams = LinearLayout.LayoutParams(max(1, dp(1f)), dp(26f)).apply {
                marginStart = dp(2f)
                marginEnd = dp(2f)
            }
            smsBtn.apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = createBorderlessRipple()
                isFocusable = false
                val pad = dp(9f)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f))
            }
            actionsRow.addView(actionDivider)
            actionsRow.addView(callBtn)
            actionsRow.addView(smsDivider)
            actionsRow.addView(smsBtn)

            contentRow.addView(iconBadge)
            contentRow.addView(textCol)
            contentRow.addView(actionsRow)
        }

        fun bind(row: UniversalSearchRow.ContactRow, isSelected: Boolean) {
            bindSelectionOnly(isSelected)

            iconBadge.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x180092CC)
            }
            glyphView.setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.VIEW_CONTACT, colorAccent),
            )

            nameView.setTextColor(colorTextPrimary)
            nameView.text = buildHighlightedText(
                text = row.displayName,
                spans = row.titleSpans,
                accentColor = colorAccent,
            )

            if (row.phoneNumber.isNotBlank()) {
                phoneView.visibility = VISIBLE
                phoneView.setTextColor(colorTextSecondary)
                phoneView.text = buildHighlightedText(
                    text = row.phoneNumber,
                    spans = row.subtitleSpans,
                    accentColor = colorAccent,
                )

                actionsRow.visibility = VISIBLE
                actionDivider.setBackgroundColor(colorTriageDivider)
                smsDivider.setBackgroundColor(colorTriageDivider)
                callBtn.contentDescription = context.getString(R.string.hub_action_call_back)
                callBtn.setImageDrawable(
                    HubCategoryIcons.createDrawable(
                        HubCategoryIcons.Glyph.CALL_OUTGOING,
                        colorCallAnswered,
                    ),
                )
                callBtn.setOnClickListener { executeContactCall(row) }

                smsBtn.contentDescription = context.getString(R.string.hub_action_send_sms)
                smsBtn.setImageDrawable(
                    HubCategoryIcons.createDrawable(
                        HubCategoryIcons.Glyph.SMS_BUBBLE,
                        colorAccent,
                    ),
                )
                smsBtn.setOnClickListener { executeContactSms(row) }
            } else {
                phoneView.visibility = GONE
                actionsRow.visibility = GONE
                callBtn.setOnClickListener(null)
                smsBtn.setOnClickListener(null)
            }

            rootFrame.setOnClickListener {
                adapter.updateSelectedPosition(bindingAdapterPosition)
                executeRowAction(row)
            }
        }
    }

    private inner class HubRowHolder(ctx: Context) : BaseSelectableRowHolder(ctx) {
        private val glyphView = ImageView(ctx)
        private val textCol = LinearLayout(ctx)
        private val headerLine = LinearLayout(ctx)
        private val titleView = TextView(ctx)
        private val timeView = TextView(ctx)
        private val snippetView = TextView(ctx)

        init {
            contentRow.minimumHeight = dp(56f)
            contentRow.setPadding(dp(14f), dp(8f), dp(14f), dp(8f))

            glyphView.apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = dp(5f)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply {
                    marginEnd = dp(12f)
                }
            }

            textCol.apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }

            headerLine.apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }

            titleView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                ).apply {
                    marginEnd = dp(8f)
                }
            }

            timeView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                includeFontPadding = false
            }

            headerLine.addView(titleView)
            headerLine.addView(timeView)

            snippetView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(2f), 0, 0)
            }

            textCol.addView(headerLine)
            textCol.addView(snippetView)
            contentRow.addView(glyphView)
            contentRow.addView(textCol)
        }

        fun bind(row: UniversalSearchRow.HubRow, isSelected: Boolean) {
            bindSelectionOnly(isSelected)

            val (glyph, tint) = resolveHubCategoryGlyphAndColor(row.category, row.isRead)
            glyphView.setImageDrawable(HubCategoryIcons.createDrawable(glyph, tint))

            val unread = !row.isRead
            val fallbackSender = row.appName.ifBlank {
                context.getString(R.string.hub_unknown_sender)
            }
            val displayTitle = row.title.ifBlank { fallbackSender }
            titleView.setTextColor(colorTextPrimary)
            titleView.setTypeface(Typeface.DEFAULT, if (unread) Typeface.BOLD else Typeface.NORMAL)
            titleView.text = buildHighlightedText(
                text = displayTitle,
                spans = if (row.title.isNotBlank()) row.titleSpans else emptyList(),
                accentColor = colorAccent,
                singleLineControlChars = true,
            )

            if (row.timestampMs > 0L) {
                timeView.visibility = VISIBLE
                timeView.setTextColor(colorTimeText)
                timeView.text = formatHubTimestamp(row.timestampMs)
            } else {
                timeView.visibility = GONE
            }

            val rawSnippet = row.snippet.ifBlank { row.appName }
            if (rawSnippet.isNotBlank()) {
                snippetView.visibility = VISIBLE
                snippetView.setTextColor(if (unread) colorTextPrimary else colorTextSecondary)
                snippetView.text = buildHighlightedText(
                    text = rawSnippet,
                    spans = if (row.snippet.isNotBlank()) row.subtitleSpans else emptyList(),
                    accentColor = colorAccent,
                    singleLineControlChars = true,
                )
            } else {
                snippetView.visibility = GONE
            }

            rootFrame.setOnClickListener {
                adapter.updateSelectedPosition(bindingAdapterPosition)
                executeRowAction(row)
            }
        }
    }

    private inner class SettingRowHolder(ctx: Context) : BaseSelectableRowHolder(ctx) {
        private val glyphView = ImageView(ctx)
        private val textCol = LinearLayout(ctx)
        private val titleView = TextView(ctx)
        private val summaryView = TextView(ctx)

        init {
            contentRow.minimumHeight = dp(56f)
            contentRow.setPadding(dp(14f), dp(8f), dp(14f), dp(8f))

            glyphView.apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = dp(6f)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply {
                    marginEnd = dp(12f)
                }
            }

            textCol.apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }

            titleView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }

            summaryView.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(2f), 0, 0)
            }

            textCol.addView(titleView)
            textCol.addView(summaryView)
            contentRow.addView(glyphView)
            contentRow.addView(textCol)
        }

        fun bind(row: UniversalSearchRow.SettingRow, isSelected: Boolean) {
            bindSelectionOnly(isSelected)

            glyphView.setImageDrawable(
                HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.SETTINGS_GEAR, colorAccent),
            )

            titleView.setTextColor(colorTextPrimary)
            titleView.text = buildHighlightedText(
                text = row.title,
                spans = row.titleSpans,
                accentColor = colorAccent,
            )

            if (row.summary.isNotBlank()) {
                summaryView.visibility = VISIBLE
                summaryView.setTextColor(colorTextSecondary)
                summaryView.text = buildHighlightedText(
                    text = row.summary,
                    spans = row.subtitleSpans,
                    accentColor = colorAccent,
                    singleLineControlChars = true,
                )
            } else {
                summaryView.visibility = GONE
            }

            rootFrame.setOnClickListener {
                adapter.updateSelectedPosition(bindingAdapterPosition)
                executeRowAction(row)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Styling, highlighting & lifecycle helpers
    // -------------------------------------------------------------------------

    private fun resolveHubCategoryGlyphAndColor(
        category: HubCategory,
        isRead: Boolean,
    ): Pair<HubCategoryIcons.Glyph, Int> {
        return when (category) {
            HubCategory.MISSED_CALL -> HubCategoryIcons.Glyph.CALL_MISSED to colorCallMissed
            HubCategory.CALL -> HubCategoryIcons.Glyph.CALL_INCOMING to colorCallAnswered
            HubCategory.SMS -> {
                HubCategoryIcons.Glyph.SMS_BUBBLE to (if (isRead) colorReadGray else colorUnreadGold)
            }
            HubCategory.MESSAGE -> {
                HubCategoryIcons.Glyph.SMS_BUBBLE to (if (isRead) colorReadGray else colorUnreadGold)
            }
            HubCategory.EMAIL -> {
                HubCategoryIcons.Glyph.EMAIL_ENVELOPE to (if (isRead) colorReadGray else colorUnreadGold)
            }
            HubCategory.BLUETOOTH -> {
                HubCategoryIcons.Glyph.BLUETOOTH to (if (isRead) colorReadGray else colorAccent)
            }
            HubCategory.DOWNLOAD -> {
                HubCategoryIcons.Glyph.DOWNLOAD to (if (isRead) colorReadGray else colorAccent)
            }
            HubCategory.SOCIAL,
            HubCategory.CALENDAR,
            HubCategory.SYSTEM,
            -> HubCategoryIcons.Glyph.BELL to (if (isRead) colorReadGray else colorUnreadGold)
        }
    }

    /**
     * Applies `#0092CC` [ForegroundColorSpan] (+ bold weight) onto UTF-16 [HighlightRange]s
     * computed by `BB10NativeCore`. When [singleLineControlChars] is enabled, `\n`, `\r`, and `\t`
     * are replaced 1-for-1 with `' '` so string length and UTF-16 offsets remain 100% invariant.
     */
    private fun buildHighlightedText(
        text: String,
        spans: List<HighlightRange>,
        @ColorInt accentColor: Int,
        singleLineControlChars: Boolean = false,
    ): CharSequence {
        if (text.isEmpty()) return ""

        val displayStr = if (singleLineControlChars && hasControlWhitespace(text)) {
            val chars = text.toCharArray()
            for (i in chars.indices) {
                val c = chars[i]
                if (c == '\n' || c == '\r' || c == '\t') {
                    chars[i] = ' '
                }
            }
            String(chars)
        } else {
            text
        }

        if (spans.isEmpty()) return displayStr

        val spannable = SpannableString(displayStr)
        val len = displayStr.length
        for (range in spans) {
            val start = range.startUtf16.coerceIn(0, len)
            val end = range.endUtf16.coerceIn(0, len)
            if (end > start) {
                spannable.setSpan(
                    ForegroundColorSpan(accentColor),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                spannable.setSpan(
                    StyleSpan(Typeface.BOLD),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        return spannable
    }

    private fun hasControlWhitespace(s: String): Boolean {
        for (i in s.indices) {
            val c = s[i]
            if (c == '\n' || c == '\r' || c == '\t') return true
        }
        return false
    }

    private fun formatHubTimestamp(timestampMs: Long): String {
        val now = System.currentTimeMillis()
        val diff = now - timestampMs
        if (diff in 0..44_999L) {
            return context.getString(R.string.hub_time_now)
        }
        reusableCalNow.timeInMillis = now
        reusableCalRow.timeInMillis = timestampMs
        val sameDay = reusableCalNow.get(Calendar.YEAR) == reusableCalRow.get(Calendar.YEAR) &&
            reusableCalNow.get(Calendar.DAY_OF_YEAR) == reusableCalRow.get(Calendar.DAY_OF_YEAR)
        reusableDate.time = timestampMs
        return if (sameDay) {
            timeFormat.format(reusableDate)
        } else {
            shortDateFormat.format(reusableDate)
        }
    }

    private fun refreshThemePalette() {
        colorAccent = ContextCompat.getColor(context, R.color.bb10_accent)
        colorHeaderBg = ContextCompat.getColor(context, R.color.bb10_hub_header_bg)
        colorHeaderDivider = ContextCompat.getColor(context, R.color.bb10_hub_header_divider)
        colorSurface = ContextCompat.getColor(context, R.color.bb10_hub_surface)
        colorSurfaceSelected = ContextCompat.getColor(context, R.color.bb10_hub_surface_selected)
        colorSectionBg = ContextCompat.getColor(context, R.color.bb10_hub_section_bg)
        colorSectionBorderTop = ContextCompat.getColor(context, R.color.bb10_hub_section_border_top)
        colorSectionBorderBottom = ContextCompat.getColor(context, R.color.bb10_hub_section_border_bottom)
        colorSectionText = ContextCompat.getColor(context, R.color.bb10_hub_section_text)
        colorDivider = ContextCompat.getColor(context, R.color.bb10_hub_divider)
        colorTriageDivider = ContextCompat.getColor(context, R.color.bb10_hub_triage_divider)
        colorTextPrimary = ContextCompat.getColor(context, R.color.bb10_hub_text_primary)
        colorTextSecondary = ContextCompat.getColor(context, R.color.bb10_hub_text_secondary)
        colorTextTertiary = ContextCompat.getColor(context, R.color.bb10_hub_text_tertiary)
        colorTimeText = ContextCompat.getColor(context, R.color.bb10_hub_time_text)
        colorUnreadGold = ContextCompat.getColor(context, R.color.bb10_hub_icon_unread_gold)
        colorReadGray = ContextCompat.getColor(context, R.color.bb10_hub_icon_read_gray)
        colorCallMissed = ContextCompat.getColor(context, R.color.bb10_hub_call_missed)
        colorCallAnswered = ContextCompat.getColor(context, R.color.bb10_hub_call_answered)
    }

    private fun applyPaletteToStaticChrome() {
        headerBar.setBackgroundColor(colorHeaderBg)
        searchGlyphView.setImageDrawable(
            HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.SEARCH, colorAccent),
        )
        inputPill.background = createInputPillBackground()
        searchInput.setTextColor(colorTextPrimary)
        searchInput.setHintTextColor(colorTextTertiary)
        applyCeruleanCursor(searchInput)
        clearBtn.setTextColor(colorTextSecondary)
        headerDivider.setBackgroundColor(colorHeaderDivider)
        closeBtn.setTextColor(colorAccent)
        accentRule.setBackgroundColor(colorAccent)
        resultsRecycler.setBackgroundColor(colorSurface)
        emptyStateCard.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(colorSurface)
            setStroke(1, colorDivider)
        }
        emptyIconView.setImageDrawable(
            HubCategoryIcons.createDrawable(HubCategoryIcons.Glyph.SEARCH, colorTextTertiary),
        )
        emptyTextView.setTextColor(colorTextSecondary)
    }

    private fun finalizeHiddenState() {
        resetVisualTransforms()
        suppressWatcher = true
        if (!searchInput.text.isNullOrEmpty()) {
            searchInput.setText("")
        }
        clearBtn.visibility = GONE
        suppressWatcher = false
        adapter.submitRows(emptyList(), RecyclerView.NO_POSITION)
        resultsRecycler.visibility = GONE
        emptyStateCard.visibility = GONE
        visibility = GONE
    }

    private fun cancelRunningAnimations() {
        backdropView.animate().cancel()
        mainColumn.animate().cancel()
    }

    private fun resetVisualTransforms() {
        backdropView.alpha = 1f
        mainColumn.alpha = 1f
        mainColumn.scaleX = 1f
        mainColumn.scaleY = 1f
        mainColumn.translationX = 0f
        mainColumn.translationY = 0f
    }

    private fun hideSoftInput() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private fun createInputPillBackground(): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * d
            setColor(colorSurface)
            setStroke(max(1, dp(1f)), colorDivider)
        }
    }

    private fun createBorderlessRipple(): Drawable {
        return RippleDrawable(ColorStateList.valueOf(0x240092CC), null, null)
    }

    private fun createRowRipple(): Drawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x220092CC), null, mask)
    }

    private fun applyCeruleanCursor(editText: EditText) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cursorDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setSize(max(2, dp(2f)), dp(18f))
                setColor(colorAccent)
            }
            editText.textCursorDrawable = cursorDrawable
        }
    }

    private fun dp(value: Float): Int = (value * d).roundToInt()

    companion object {
        private const val COLOR_BACKDROP_SCRIM = 0xBC07090D.toInt()
        private const val PAYLOAD_SELECTION = "selection"

        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_APP = 1
        private const val VIEW_TYPE_CONTACT = 2
        private const val VIEW_TYPE_HUB = 3
        private const val VIEW_TYPE_SETTING = 4

        private fun fnv1a64(s: String): Long {
            var h = -0x340d631b7bdddcdbL
            for (i in s.indices) {
                h = h xor s[i].code.toLong()
                h *= 0x100000001b3L
            }
            return h
        }
    }
}
