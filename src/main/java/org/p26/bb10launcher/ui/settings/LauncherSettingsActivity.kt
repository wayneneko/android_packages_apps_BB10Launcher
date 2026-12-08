/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.settings

import android.content.Intent
import android.content.pm.LauncherApps
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.CompoundButtonCompat
import org.p26.bb10launcher.BB10LauncherApplication
import org.p26.bb10launcher.LauncherActivity
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubLedAndAlertController
import org.p26.bb10launcher.hub.mail.MailHubController
import org.p26.bb10launcher.model.GridSpec
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.util.IconPackManager
import org.p26.bb10launcher.util.SystemActions
import kotlin.math.roundToInt

/**
 * Clean BB10-styled Settings screen for unified BB10 UI Mode, Home/Active Frames, BlackBerry Hub,
 * App Grid (including third-party ADW/Nova Icon Pack switching), Bottom Bar shortcuts, Hidden Apps
 * restoration, and Default Home switching.
 */
class LauncherSettingsActivity : AppCompatActivity() {

    private val app: BB10LauncherApplication
        get() = application as BB10LauncherApplication

    private lateinit var container: LinearLayout
    private var bb10UiModeSwitch: SwitchCompat? = null
    private var updatingBb10UiSwitch: Boolean = false
    private var activeIconPackDialog: AlertDialog? = null

    private val bb10UiModeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            syncBb10UiModeSwitch()
        }
    }

    private val iconPackObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            app.syncIconPackFromSettings(forceReload = false)
            rebuildSettingsList()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)

        val root = findViewById<View>(R.id.settings_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        container = findViewById(R.id.settings_container)

        rebuildSettingsList()
        handleIconPackPickerIntentIfNeeded(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        rebuildSettingsList()
        handleIconPackPickerIntentIfNeeded(intent)
    }

    override fun onStart() {
        super.onStart()
        try {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(LauncherPrefs.SECURE_KEY_BB10_UI_ENABLED),
                false,
                bb10UiModeObserver,
            )
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(LauncherPrefs.SECURE_KEY_ICON_PACK),
                false,
                iconPackObserver,
            )
        } catch (_: Exception) {
            // Ignore if observer registration fails
        }
        syncBb10UiModeSwitch()
    }

    override fun onResume() {
        super.onResume()
        app.syncIconPackFromSettings(forceReload = false)
        if (app.prefs.isBB10UiEnabled()) {
            app.hubRepository.refreshNow()
        }
        rebuildSettingsList()
    }

    override fun onStop() {
        try {
            contentResolver.unregisterContentObserver(bb10UiModeObserver)
            contentResolver.unregisterContentObserver(iconPackObserver)
        } catch (_: Exception) {
            // Ignore
        }
        super.onStop()
    }

    override fun onDestroy() {
        activeIconPackDialog?.dismiss()
        activeIconPackDialog = null
        super.onDestroy()
    }

    private fun handleIconPackPickerIntentIfNeeded(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_ICON_PACK_PICKER, false) == true) {
            intent.removeExtra(EXTRA_OPEN_ICON_PACK_PICKER)
            showIconPackDialog()
        }
    }

    private fun syncBb10UiModeSwitch() {
        val toggle = bb10UiModeSwitch ?: return
        val enabled = app.prefs.isBB10UiEnabled()
        if (toggle.isChecked != enabled) {
            updatingBb10UiSwitch = true
            toggle.isChecked = enabled
            updatingBb10UiSwitch = false
        }
    }

    private fun rebuildSettingsList() {
        bb10UiModeSwitch = null
        container.removeAllViews()
        val prefs = app.prefs
        val allApps = app.appRepository.allApps.value

        // Section 0: Unified BB10 UI Mode
        addSectionHeader(getString(R.string.settings_section_bb10_ui))
        bb10UiModeSwitch = addSwitchItem(
            title = getString(R.string.settings_bb10_ui_mode),
            summary = getString(R.string.settings_bb10_ui_mode_summary),
            checked = prefs.isBB10UiEnabled(),
            emphasize = true,
        ) { isChecked ->
            if (!updatingBb10UiSwitch) {
                prefs.setBB10UiEnabled(isChecked)
            }
        }

        // Section 1: Home & Active Frames
        addSectionHeader(getString(R.string.settings_section_home))
        addSwitchItem(
            title = getString(R.string.settings_wallpaper_when_empty),
            summary = getString(R.string.settings_wallpaper_when_empty_summary),
            checked = prefs.showWallpaperWhenEmpty,
        ) { isChecked ->
            prefs.showWallpaperWhenEmpty = isChecked
        }
        addClickableItem(
            title = getString(R.string.menu_change_wallpaper),
            summary = getString(R.string.settings_change_wallpaper_summary),
        ) {
            SystemActions.openWallpaperPicker(this)
        }

        // Section 2: BlackBerry Hub
        addSectionHeader(getString(R.string.settings_section_hub))
        val listenerConnected = app.hubRepository.isNotificationListenerConnected()
        val listenerGranted = app.hubRepository.isNotificationListenerGranted()
        val notifAccessSummary = when {
            listenerConnected -> getString(R.string.settings_hub_notif_connected)
            listenerGranted -> getString(R.string.settings_hub_notif_granted_idle)
            else -> getString(R.string.settings_hub_notif_disabled)
        }
        addClickableItem(
            title = getString(R.string.settings_hub_notif_access),
            summary = notifAccessSummary,
        ) {
            SystemActions.openNotificationListenerSettings(this)
        }
        val mailAccountsCount = MailHubController.getInstance(this).getAccounts().size
        val mailAccountsSummary = if (mailAccountsCount <= 0) {
            getString(R.string.settings_hub_email_accounts_none)
        } else {
            getString(R.string.settings_hub_email_accounts_count, mailAccountsCount)
        }
        addClickableItem(
            title = getString(R.string.settings_hub_email_accounts),
            summary = mailAccountsSummary,
        ) {
            startActivity(
                Intent(this, LauncherActivity::class.java).apply {
                    putExtra(LauncherActivity.EXTRA_TARGET_PAGE, LauncherActivity.TARGET_HUB)
                    putExtra(EXTRA_OPEN_MAIL_ACCOUNTS, true)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
            )
            finish()
        }
        addSwitchItem(
            title = getString(R.string.settings_hub_include_sms),
            summary = getString(R.string.settings_hub_include_sms_summary),
            checked = prefs.hubIncludeSms,
        ) { isChecked ->
            prefs.hubIncludeSms = isChecked
            app.hubRepository.onPrefsChanged()
        }
        addSwitchItem(
            title = getString(R.string.settings_hub_include_calls),
            summary = getString(R.string.settings_hub_include_calls_summary),
            checked = prefs.hubIncludeCalls,
        ) { isChecked ->
            prefs.hubIncludeCalls = isChecked
            app.hubRepository.onPrefsChanged()
        }
        addSwitchItem(
            title = getString(R.string.settings_hub_include_calendar),
            summary = getString(R.string.settings_hub_include_calendar_summary),
            checked = prefs.hubIncludeCalendar,
        ) { isChecked ->
            prefs.hubIncludeCalendar = isChecked
            app.hubRepository.onPrefsChanged()
        }
        addClickableItem(
            title = getString(R.string.settings_hub_retention),
            summary = getString(R.string.settings_hub_retention_days, prefs.hubRetentionDays),
        ) {
            showHubRetentionDialog()
        }
        val mutedPkgs = prefs.hubMutedPackages
        val mutedSummary = if (mutedPkgs.isEmpty()) {
            getString(R.string.settings_hub_muted_none)
        } else {
            getString(R.string.settings_hub_muted_count, mutedPkgs.size)
        }
        addClickableItem(
            title = getString(R.string.settings_hub_muted_apps),
            summary = mutedSummary,
        ) {
            showMutedHubAppsDialog()
        }
        addClickableItem(
            title = getString(R.string.settings_hub_clear_history),
            summary = getString(R.string.settings_hub_clear_history_summary),
        ) {
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_hub_clear_history)
                .setMessage(R.string.settings_hub_clear_history_confirm)
                .setPositiveButton(R.string.action_clear) { _, _ ->
                    app.hubRepository.clearHistory()
                    Toast.makeText(this, R.string.toast_hub_history_cleared, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }

        // Section 2b: BB10 Hub Display & Actions, Pinch Filter & P26 Physical LED / Level 1 Alerts
        addSectionHeader(getString(R.string.settings_hub_section_display_actions))
        addSwitchItem(
            title = getString(R.string.settings_hub_conversation_view),
            summary = getString(R.string.settings_hub_conversation_view_summary),
            checked = prefs.hubConversationView,
        ) { isChecked ->
            prefs.hubConversationView = isChecked
            app.hubRepository.onPrefsChanged()
        }
        val previewLinesSummary = if (prefs.hubPreviewLines <= 0) {
            getString(R.string.settings_hub_preview_lines_zero)
        } else {
            getString(R.string.settings_hub_preview_lines_value, prefs.hubPreviewLines)
        }
        addClickableItem(
            title = getString(R.string.settings_hub_preview_lines),
            summary = previewLinesSummary,
        ) {
            showHubPreviewLinesDialog()
        }
        addSwitchItem(
            title = getString(R.string.settings_hub_sender_first),
            summary = getString(R.string.settings_hub_sender_first_summary),
            checked = prefs.hubSenderFirst,
        ) { isChecked ->
            prefs.hubSenderFirst = isChecked
            app.hubRepository.onPrefsChanged()
        }
        addSwitchItem(
            title = getString(R.string.settings_hub_hide_sent),
            summary = getString(R.string.settings_hub_hide_sent_summary),
            checked = prefs.hubHideSent,
        ) { isChecked ->
            prefs.hubHideSent = isChecked
            app.hubRepository.onPrefsChanged()
        }
        addSwitchItem(
            title = getString(R.string.settings_hub_hide_filed),
            summary = getString(R.string.settings_hub_hide_filed_summary),
            checked = prefs.hubHideFiled,
        ) { isChecked ->
            prefs.hubHideFiled = isChecked
            app.hubRepository.onPrefsChanged()
        }
        addSwitchItem(
            title = getString(R.string.settings_hub_return_default_idle),
            summary = getString(R.string.settings_hub_return_default_idle_summary),
            checked = prefs.hubReturnDefaultOnIdle,
        ) { isChecked ->
            prefs.hubReturnDefaultOnIdle = isChecked
            app.hubRepository.onPrefsChanged()
        }
        addClickableItem(
            title = getString(R.string.settings_hub_pinch_mode),
            summary = pinchFilterModeLabel(prefs.hubPinchFilterMode),
        ) {
            showHubPinchModeDialog()
        }
        addSwitchItem(
            title = getString(R.string.settings_hub_level1_alerts),
            summary = getString(R.string.settings_hub_level1_alerts_summary),
            checked = prefs.hubLevel1AlertsEnabled,
        ) { isChecked ->
            prefs.hubLevel1AlertsEnabled = isChecked
            app.hubRepository.onPrefsChanged()
        }
        val snappedLed = HubLedAndAlertController.snapToP26PureColor(prefs.hubLedColorHex)
        addClickableItem(
            title = getString(R.string.settings_hub_led_color),
            summary = ledColorLabel(snappedLed),
        ) {
            showHubLedColorDialog()
        }

        // Section 3: App Grid
        addSectionHeader(getString(R.string.settings_section_grid))
        val activePackSummary = IconPackManager.resolveIconPackLabel(this, prefs.iconPackPackage)
            ?: getString(R.string.settings_icon_pack_default)
        addClickableItem(
            title = getString(R.string.settings_icon_pack),
            summary = activePackSummary,
        ) {
            showIconPackDialog()
        }
        addClickableItem(
            title = getString(R.string.settings_grid_size),
            summary = gridSpecLabel(prefs.gridSpec),
        ) {
            showGridSizeDialog()
        }

        val hiddenKeys = prefs.hiddenAppKeys
        val hiddenSummary = if (hiddenKeys.isEmpty()) {
            getString(R.string.settings_hidden_apps_none)
        } else {
            getString(R.string.settings_hidden_apps_count, hiddenKeys.size)
        }
        addClickableItem(
            title = getString(R.string.settings_hidden_apps),
            summary = hiddenSummary,
        ) {
            showHiddenAppsDialog()
        }

        addClickableItem(
            title = getString(R.string.settings_reset_layout),
            summary = getString(R.string.settings_reset_layout_summary),
        ) {
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_reset_layout)
                .setMessage(R.string.settings_reset_layout_confirm)
                .setPositiveButton(R.string.action_reset) { _, _ ->
                    app.appRepository.resetLayout()
                    Toast.makeText(this, R.string.toast_layout_reset, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }

        // Section 4: Bottom Bar Shortcuts
        addSectionHeader(getString(R.string.settings_section_bottom_bar))
        addClickableItem(
            title = getString(R.string.settings_left_shortcut),
            summary = resolveShortcutName(
                prefs.leftShortcutComponent,
                getString(R.string.settings_shortcut_default_phone),
                allApps,
            ),
        ) {
            showShortcutPicker(isLeft = true)
        }
        addClickableItem(
            title = getString(R.string.settings_right_shortcut),
            summary = resolveShortcutName(
                prefs.rightShortcutComponent,
                getString(R.string.settings_shortcut_default_camera),
                allApps,
            ),
        ) {
            showShortcutPicker(isLeft = false)
        }

        // Section 5: System
        addSectionHeader(getString(R.string.settings_section_system))
        addClickableItem(
            title = getString(R.string.settings_switch_default_home),
            summary = getString(R.string.settings_switch_default_home_summary),
        ) {
            SystemActions.openDefaultHomeSettings(this)
        }
    }

    private data class IconPackOption(
        val packageName: String,
        val label: String,
        val icon: Drawable?,
    )

    private fun showIconPackDialog() {
        activeIconPackDialog?.dismiss()

        val pm = packageManager
        val installedPacks = IconPackManager.getInstalledIconPacks(this)
        val rawSelected = app.prefs.iconPackPackage.orEmpty()
        val selectedPkg = if (rawSelected.isNotEmpty() &&
            installedPacks.any { it.packageName == rawSelected }
        ) {
            rawSelected
        } else if (rawSelected.isNotEmpty() &&
            IconPackManager.isPackageInstalledAndEnabled(this, rawSelected)
        ) {
            rawSelected
        } else {
            ""
        }

        val options = ArrayList<IconPackOption>(installedPacks.size + 1)
        options.add(
            IconPackOption(
                packageName = "",
                label = getString(R.string.settings_icon_pack_default),
                icon = ContextCompat.getDrawable(this, R.drawable.ic_launcher_bb10)?.mutate(),
            ),
        )
        for (pack in installedPacks) {
            options.add(
                IconPackOption(
                    packageName = pack.packageName,
                    label = pack.label,
                    icon = pack.loadAppIcon(pm),
                ),
            )
        }

        val d = resources.displayMetrics.density
        val iconSizePx = (36f * d).roundToInt()
        val padHPx = (18f * d).roundToInt()
        val padVPx = (10f * d).roundToInt()
        val iconGapPx = (14f * d).roundToInt()
        val textPrimary = ContextCompat.getColor(this, R.color.bb10_settings_text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.bb10_settings_text_secondary)
        val accentColor = ContextCompat.getColor(this, R.color.bb10_accent)
        val radioTint = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked),
            ),
            intArrayOf(accentColor, textSecondary),
        )

        val selectableBgRes = TypedValue().let { tv ->
            if (theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                tv.resourceId
            } else {
                0
            }
        }

        val listAdapter = object : ArrayAdapter<IconPackOption>(this, 0, options) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = getItem(position)!!
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(padHPx, padVPx, padHPx, padVPx)
                    if (selectableBgRes != 0) {
                        setBackgroundResource(selectableBgRes)
                    }

                    val iconView = ImageView(context).apply {
                        id = android.R.id.icon
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        layoutParams = LinearLayout.LayoutParams(iconSizePx, iconSizePx).apply {
                            marginEnd = iconGapPx
                        }
                    }
                    val titleView = TextView(context).apply {
                        id = android.R.id.text1
                        setTextColor(textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        maxLines = 2
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f,
                        ).apply {
                            marginEnd = (10f * d).roundToInt()
                        }
                    }
                    val radio = RadioButton(context).apply {
                        id = android.R.id.checkbox
                        isClickable = false
                        isFocusable = false
                        CompoundButtonCompat.setButtonTintList(this, radioTint)
                    }
                    addView(iconView)
                    addView(titleView)
                    addView(radio)
                }

                row.findViewById<ImageView>(android.R.id.icon).setImageDrawable(item.icon)
                row.findViewById<TextView>(android.R.id.text1).text = item.label
                row.findViewById<RadioButton>(android.R.id.checkbox).isChecked =
                    (item.packageName == selectedPkg)
                return row
            }
        }

        val listView = ListView(this).apply {
            divider = null
            dividerHeight = 0
            setPadding(0, (6f * d).roundToInt(), 0, (4f * d).roundToInt())
            clipToPadding = false
        }

        if (installedPacks.isEmpty()) {
            val emptyHint = TextView(this).apply {
                text = getString(R.string.settings_icon_pack_empty_hint)
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(padHPx, (6f * d).roundToInt(), padHPx, (10f * d).roundToInt())
                isClickable = false
                isFocusable = false
            }
            listView.addFooterView(emptyHint, null, false)
        }

        listView.adapter = listAdapter

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.settings_icon_pack)
            .setView(listView)
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val chosen = options.getOrNull(position) ?: return@setOnItemClickListener
            app.applyIconPackSelection(chosen.packageName.ifEmpty { null })
            dialog.dismiss()
            rebuildSettingsList()
        }

        dialog.setOnDismissListener {
            if (activeIconPackDialog === dialog) {
                activeIconPackDialog = null
            }
        }
        activeIconPackDialog = dialog
        dialog.show()
    }

    private fun showHubRetentionDialog() {
        val options = intArrayOf(3, 7, 14, 30)
        val labels = options.map { getString(R.string.settings_hub_retention_days, it) }.toTypedArray()
        val currentIdx = options.indexOf(app.prefs.hubRetentionDays).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(R.string.settings_hub_retention)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                app.prefs.hubRetentionDays = options[which]
                app.hubRepository.onPrefsChanged()
                dialog.dismiss()
                rebuildSettingsList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showHubPreviewLinesDialog() {
        val options = intArrayOf(0, 1, 2, 3)
        val labels = options.map { count ->
            if (count == 0) {
                getString(R.string.settings_hub_preview_lines_zero)
            } else {
                getString(R.string.settings_hub_preview_lines_value, count)
            }
        }.toTypedArray()
        val currentIdx = options.indexOf(app.prefs.hubPreviewLines).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(R.string.settings_hub_preview_lines)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                app.prefs.hubPreviewLines = options[which]
                app.hubRepository.onPrefsChanged()
                dialog.dismiss()
                rebuildSettingsList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun pinchFilterModeLabel(mode: String): String = when (mode) {
        LauncherPrefs.PINCH_MODE_FLAGGED -> getString(R.string.settings_hub_pinch_flagged)
        LauncherPrefs.PINCH_MODE_PRIORITY -> getString(R.string.settings_hub_pinch_priority)
        LauncherPrefs.PINCH_MODE_SENT -> getString(R.string.settings_hub_pinch_sent)
        else -> getString(R.string.settings_hub_pinch_unread)
    }

    private fun showHubPinchModeDialog() {
        val modes = arrayOf(
            LauncherPrefs.PINCH_MODE_UNREAD,
            LauncherPrefs.PINCH_MODE_FLAGGED,
            LauncherPrefs.PINCH_MODE_PRIORITY,
            LauncherPrefs.PINCH_MODE_SENT,
        )
        val labels = modes.map { pinchFilterModeLabel(it) }.toTypedArray()
        val currentIdx = modes.indexOf(app.prefs.hubPinchFilterMode).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(R.string.settings_hub_pinch_mode)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                app.prefs.hubPinchFilterMode = modes[which]
                app.hubRepository.onPrefsChanged()
                dialog.dismiss()
                rebuildSettingsList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun ledColorLabel(color: Int): String = when (color) {
        HubLedAndAlertController.LED_BLUE -> getString(R.string.settings_led_blue)
        HubLedAndAlertController.LED_GREEN -> getString(R.string.settings_led_green)
        HubLedAndAlertController.LED_CYAN -> getString(R.string.settings_led_cyan)
        HubLedAndAlertController.LED_MAGENTA -> getString(R.string.settings_led_magenta)
        HubLedAndAlertController.LED_YELLOW -> getString(R.string.settings_led_yellow)
        HubLedAndAlertController.LED_WHITE -> getString(R.string.settings_led_white)
        else -> getString(R.string.settings_led_red)
    }

    private fun showHubLedColorDialog() {
        val colors = HubLedAndAlertController.P26_PURE_LED_COLORS
        val currentSnapped = HubLedAndAlertController.snapToP26PureColor(app.prefs.hubLedColorHex)
        val d = resources.displayMetrics.density
        val padH = (18f * d).roundToInt()
        val padV = (11f * d).roundToInt()
        val dotSize = (20f * d).roundToInt()
        val textPrimary = ContextCompat.getColor(this, R.color.bb10_settings_text_primary)
        val borderColor = ContextCompat.getColor(this, R.color.bb10_settings_divider)
        val accentColor = ContextCompat.getColor(this, R.color.bb10_accent)
        val textSecondary = ContextCompat.getColor(this, R.color.bb10_settings_text_secondary)
        val radioTint = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked),
            ),
            intArrayOf(accentColor, textSecondary),
        )

        val entries = colors.map { c -> c to ledColorLabel(c) }
        val adapter = object : ArrayAdapter<Pair<Int, String>>(this, 0, entries) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = getItem(position)!!
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(padH, padV, padH, padV)
                }
                val dot = View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(item.first)
                        setStroke(maxOf(1, d.toInt()), borderColor)
                    }
                    layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                        marginEnd = (14f * d).roundToInt()
                    }
                }
                val tv = TextView(context).apply {
                    text = item.second
                    setTextColor(textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val radio = RadioButton(context).apply {
                    isClickable = false
                    isFocusable = false
                    isChecked = item.first == currentSnapped
                    CompoundButtonCompat.setButtonTintList(this, radioTint)
                }
                row.addView(dot)
                row.addView(tv)
                row.addView(radio)
                return row
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.settings_hub_led_color)
            .setAdapter(adapter) { dialog, which ->
                app.prefs.hubLedColorHex = entries[which].first
                app.hubRepository.onPrefsChanged()
                dialog.dismiss()
                rebuildSettingsList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showMutedHubAppsDialog() {
        val muted = app.prefs.hubMutedPackages
        if (muted.isEmpty()) {
            Toast.makeText(this, R.string.settings_hub_muted_none, Toast.LENGTH_SHORT).show()
            return
        }
        val pm = packageManager
        val launcherApps = getSystemService(LauncherApps::class.java)
        val profiles = runCatching {
            launcherApps.profiles.takeIf { it.isNotEmpty() } ?: getSystemService(UserManager::class.java).userProfiles
        }.getOrDefault(emptyList())

        val entries = muted.map { pkg ->
            var resolved: String? = null
            for (user in profiles) {
                resolved = runCatching {
                    val info = launcherApps.getApplicationInfo(pkg, 0, user)
                    pm.getApplicationLabel(info).toString().trim().takeIf { it.isNotEmpty() }
                }.getOrNull()
                if (resolved != null) break
            }
            val label = resolved ?: runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
            pkg to label
        }.sortedBy { it.second }

        val labels = entries.map { it.second }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_hub_muted_apps)
            .setItems(labels) { _, which ->
                app.hubRepository.unmutePackage(entries[which].first)
                rebuildSettingsList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showGridSizeDialog() {
        val specs = listOf(
            GridSpec.CLASSIC_5X4,
            GridSpec.LARGE_4X4,
            GridSpec.COMPACT_5X5,
            GridSpec.TALL_4X5,
        )
        val labels = specs.map { gridSpecLabel(it) }.toTypedArray()
        val currentIdx = specs.indexOfFirst { it == app.prefs.gridSpec }.coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(R.string.settings_grid_size)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                app.prefs.gridSpec = specs[which]
                dialog.dismiss()
                rebuildSettingsList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showHiddenAppsDialog() {
        val hiddenKeys = app.prefs.hiddenAppKeys
        if (hiddenKeys.isEmpty()) {
            Toast.makeText(this, R.string.settings_hidden_apps_none, Toast.LENGTH_SHORT).show()
            return
        }
        val allByKey = app.appRepository.allApps.value.associateBy { it.key }
        val hiddenEntries = hiddenKeys.map { key ->
            key to (allByKey[key]?.label ?: key.substringBefore('/'))
        }.sortedBy { it.second }

        val labels = hiddenEntries.map { it.second }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_hidden_apps)
            .setItems(labels) { _, which ->
                app.appRepository.unhideApp(hiddenEntries[which].first)
                rebuildSettingsList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showShortcutPicker(isLeft: Boolean) {
        val apps = app.appRepository.allApps.value
        val labels = apps.map { it.label }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(if (isLeft) R.string.settings_left_shortcut else R.string.settings_right_shortcut)
            .setItems(labels) { _, which ->
                val entryKey = apps[which].key
                if (isLeft) {
                    app.prefs.leftShortcutComponent = entryKey
                } else {
                    app.prefs.rightShortcutComponent = entryKey
                }
                rebuildSettingsList()
            }
            .setNeutralButton(R.string.action_restore_default) { _, _ ->
                if (isLeft) {
                    app.prefs.leftShortcutComponent = null
                } else {
                    app.prefs.rightShortcutComponent = null
                }
                rebuildSettingsList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun gridSpecLabel(spec: GridSpec): String = when (spec) {
        GridSpec.LARGE_4X4 -> getString(R.string.settings_grid_4x4)
        GridSpec.COMPACT_5X5 -> getString(R.string.settings_grid_5x5)
        GridSpec.TALL_4X5 -> getString(R.string.settings_grid_4x5)
        else -> getString(R.string.settings_grid_5x4)
    }

    private fun resolveShortcutName(
        shortcutKeyOrComponent: String?,
        defaultLabel: String,
        allApps: List<org.p26.bb10launcher.model.AppEntry>,
    ): String {
        return SystemActions.resolveShortcutEntry(shortcutKeyOrComponent, allApps)?.label
            ?: defaultLabel
    }

    private fun addSectionHeader(title: String) {
        val d = resources.displayMetrics.density
        val tv = TextView(this).apply {
            text = title
            setTextColor(ContextCompat.getColor(context, R.color.bb10_accent))
            textSize = 12.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding((6 * d).toInt(), (14 * d).toInt(), (6 * d).toInt(), (6 * d).toInt())
        }
        container.addView(tv)
    }

    private fun addClickableItem(title: String, summary: String, onClick: () -> Unit) {
        val d = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_settings_card))
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(makeTitleText(title))
        row.addView(makeSummaryText(summary))
        container.addView(row, rowLayoutParams(d))
    }

    private fun addSwitchItem(
        title: String,
        summary: String,
        checked: Boolean,
        emphasize: Boolean = false,
        onChanged: (Boolean) -> Unit,
    ): SwitchCompat {
        val d = resources.displayMetrics.density
        val verticalPad = if (emphasize) (14 * d).toInt() else (12 * d).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_settings_card))
            setPadding((14 * d).toInt(), verticalPad, (14 * d).toInt(), verticalPad)
        }

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (12 * d).toInt()
            }
        }
        texts.addView(
            makeTitleText(title).apply {
                if (emphasize) {
                    textSize = 16f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                }
            },
        )
        texts.addView(makeSummaryText(summary))

        val toggle = SwitchCompat(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
        }

        row.addView(texts)
        row.addView(toggle)
        row.setOnClickListener { toggle.toggle() }
        container.addView(row, rowLayoutParams(d))
        return toggle
    }

    private fun makeTitleText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(context, R.color.bb10_settings_text_primary))
        textSize = 15f
    }

    private fun makeSummaryText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(context, R.color.bb10_settings_text_secondary))
        textSize = 12.5f
        setPadding(0, (2 * resources.displayMetrics.density).toInt(), 0, 0)
    }

    private fun rowLayoutParams(d: Float): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            bottomMargin = (1 * d).toInt()
        }
    }

    companion object {
        const val EXTRA_OPEN_ICON_PACK_PICKER = "org.p26.bb10launcher.extra.OPEN_ICON_PACK_PICKER"
        const val EXTRA_OPEN_MAIL_ACCOUNTS = "org.p26.bb10launcher.extra.OPEN_MAIL_ACCOUNTS"
    }
}
