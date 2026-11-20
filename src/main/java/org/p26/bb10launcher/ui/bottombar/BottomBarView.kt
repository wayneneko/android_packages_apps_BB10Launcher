/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.bottombar

import android.content.ComponentName
import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.core.content.ContextCompat
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.ui.pager.BB10PageIndicatorView
import org.p26.bb10launcher.util.IconLoader
import org.p26.bb10launcher.util.SystemActions

/**
 * Iconic BB10 10.3 bottom bar:
 *   [Phone (left)]   [Envelope / Home / 1 • • indicator]   [Camera (right)]
 *
 * Left & right corners default to system Dialer & Camera, and can be customized in Settings.
 */
class BottomBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    val leftButton: ImageButton
    val rightButton: ImageButton
    val pageIndicator: BB10PageIndicatorView

    init {
        LayoutInflater.from(context).inflate(R.layout.view_bottom_bar, this, true)
        leftButton = findViewById(R.id.btn_bottom_left)
        rightButton = findViewById(R.id.btn_bottom_right)
        pageIndicator = findViewById(R.id.page_indicator)
    }

    fun bindShortcuts(
        prefs: LauncherPrefs,
        allApps: List<AppEntry>,
        iconLoader: IconLoader,
    ) {
        bindCornerButton(
            button = leftButton,
            customComponent = prefs.leftShortcutComponent,
            defaultIconRes = R.drawable.ic_bb10_phone,
            allApps = allApps,
            iconLoader = iconLoader,
        ) {
            SystemActions.hapticClick(leftButton)
            SystemActions.launchDefaultPhone(context, prefs.leftShortcutComponent, leftButton)
        }

        bindCornerButton(
            button = rightButton,
            customComponent = prefs.rightShortcutComponent,
            defaultIconRes = R.drawable.ic_bb10_camera,
            allApps = allApps,
            iconLoader = iconLoader,
        ) {
            SystemActions.hapticClick(rightButton)
            SystemActions.launchDefaultCamera(context, prefs.rightShortcutComponent, rightButton)
        }
    }

    private fun bindCornerButton(
        button: ImageButton,
        customComponent: String?,
        defaultIconRes: Int,
        allApps: List<AppEntry>,
        iconLoader: IconLoader,
        onClick: () -> Unit,
    ) {
        val cn = customComponent?.let { ComponentName.unflattenFromString(it) }
        val customEntry = cn?.let { target -> allApps.firstOrNull { it.componentName == target } }

        if (customEntry != null) {
            button.setPadding(
                (6 * resources.displayMetrics.density).toInt(),
                (6 * resources.displayMetrics.density).toInt(),
                (6 * resources.displayMetrics.density).toInt(),
                (6 * resources.displayMetrics.density).toInt(),
            )
            button.setImageBitmap(iconLoader.getAppIcon(customEntry))
            button.contentDescription = customEntry.label
        } else {
            val pad = (9 * resources.displayMetrics.density).toInt()
            button.setPadding(pad, pad, pad, pad)
            button.setImageDrawable(ContextCompat.getDrawable(context, defaultIconRes))
        }
        button.setOnClickListener { onClick() }
    }
}
