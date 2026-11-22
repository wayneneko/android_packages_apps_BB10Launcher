/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.settings

import android.content.pm.LauncherApps
import android.graphics.Typeface
import android.os.Bundle
import android.os.UserManager
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.p26.bb10launcher.BB10LauncherApplication
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.GridSpec
import org.p26.bb10launcher.util.SystemActions

/**
 * Clean BB10-styled Settings screen for Home/Active Frames, App Grid, Bottom Bar shortcuts,
 * Hidden Apps restoration, and Default Home switching.
 */
class LauncherSettingsActivity : AppCompatActivity() {

    private val app: BB10LauncherApplication
        get() = application as BB10LauncherApplication

    private lateinit var container: LinearLayout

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
    }

    override fun onResume() {
        super.onResume()
        app.hubRepository.refreshNow()
        rebuildSettingsList()
    }

    private fun rebuildSettingsList() {
        container.removeAllViews()
        val prefs = app.prefs
        val allApps = app.appRepository.allApps.value

        // Section 1: Home & Active Frames
        addSectionHeader(getString(R.string.settings_section_home))
        addSwitchItem(
            title = getString(R.string.settings_wallpaper_when_empty),
            summary = getString(R.string.settings_wallpaper_when_empty_summary),
            checked = prefs.showWallpaperWhenEmpty,
        ) { isChecked ->
            prefs.showWallpaperWhenEmpty = isChecked
        }
        addSwitchItem(
            title = getString(R.string.settings_flow_peek_hub),
            summary = getString(R.string.settings_flow_peek_hub_summary),
            checked = prefs.flowPeekHubEnabled,
        ) { isChecked ->
            prefs.flowPeekHubEnabled = isChecked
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

        // Section 3: App Grid
        addSectionHeader(getString(R.string.settings_section_grid))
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

        // Section 3: Bottom Bar Shortcuts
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

        // Section 4: System
        addSectionHeader(getString(R.string.settings_section_system))
        addClickableItem(
            title = getString(R.string.settings_switch_default_home),
            summary = getString(R.string.settings_switch_default_home_summary),
        ) {
            SystemActions.openDefaultHomeSettings(this)
        }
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
        onChanged: (Boolean) -> Unit,
    ) {
        val d = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bb10_settings_card))
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
        }

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (12 * d).toInt()
            }
        }
        texts.addView(makeTitleText(title))
        texts.addView(makeSummaryText(summary))

        val toggle = SwitchCompat(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
        }

        row.addView(texts)
        row.addView(toggle)
        row.setOnClickListener { toggle.toggle() }
        container.addView(row, rowLayoutParams(d))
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
}
