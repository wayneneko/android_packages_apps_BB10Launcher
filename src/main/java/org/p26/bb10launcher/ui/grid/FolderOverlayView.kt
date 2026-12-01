/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.ui.grid

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.p26.bb10launcher.R
import org.p26.bb10launcher.model.AppEntry
import org.p26.bb10launcher.model.LauncherItem
import org.p26.bb10launcher.util.IconLoader

/**
 * Floating BB10-style folder panel supporting inline folder renaming (physical keyboard friendly),
 * launching contained apps, and long-pressing apps to move them back to the flat grid or uninstall.
 */
class FolderOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Callbacks {
        fun onFolderAppClicked(entry: AppEntry, sourceView: View)
        fun onFolderAppLongClicked(folderId: String, app: LauncherItem.AppItem)
        fun onFolderRenamed(folderId: String, newTitle: String)
        fun onFolderDismissed()
    }

    private val scrim: View
    private val card: View
    private val titleEdit: EditText
    private val recycler: RecyclerView

    private var openFolderId: String? = null
    private var originalTitle: String = ""
    private var callbacks: Callbacks? = null
    private var iconLoader: IconLoader? = null
    private var unreadPackages: Set<String> = emptySet()

    private val adapter = FolderAppsAdapter()

    val isOpen: Boolean
        get() = visibility == VISIBLE && openFolderId != null

    init {
        LayoutInflater.from(context).inflate(R.layout.view_folder_overlay, this, true)
        scrim = findViewById(R.id.folder_scrim)
        card = findViewById(R.id.folder_card)
        titleEdit = findViewById(R.id.folder_title_edit)
        recycler = findViewById(R.id.folder_apps_recycler)

        recycler.layoutManager = GridLayoutManager(context, 4)
        recycler.itemAnimator = null
        recycler.clipChildren = true
        recycler.clipToPadding = true
        recycler.adapter = adapter

        scrim.setOnClickListener { dismiss() }

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            val ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())
            view.setPadding(0, 0, 0, ime.bottom)
            insets
        }

        titleEdit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitRename()
                hideKeyboard()
                titleEdit.clearFocus()
                true
            } else {
                false
            }
        }
    }

    fun show(
        folder: LauncherItem.FolderItem,
        loader: IconLoader,
        unread: Set<String>,
        cb: Callbacks,
    ) {
        openFolderId = folder.folderId
        originalTitle = folder.title
        iconLoader = loader
        unreadPackages = unread
        callbacks = cb

        titleEdit.setText(folder.title)
        titleEdit.clearFocus()

        // Clamp RecyclerView height to ~58% of display height for square/tall displays
        val maxRecyclerH = (resources.displayMetrics.heightPixels * 0.52f).toInt()
        recycler.layoutParams = recycler.layoutParams.apply {
            height = if (folder.apps.size > 12) maxRecyclerH else ViewGroup.LayoutParams.WRAP_CONTENT
        }

        adapter.submitApps(folder.apps)

        scrim.animate().cancel()
        card.animate().cancel()
        visibility = VISIBLE
        scrim.alpha = 0f
        card.alpha = 0f
        card.scaleX = 0.88f
        card.scaleY = 0.88f

        scrim.animate().alpha(1f).setDuration(150L).start()
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(170L)
            .start()
    }

    fun refreshIfOpen(folder: LauncherItem.FolderItem?, unread: Set<String>) {
        if (!isOpen) return
        if (folder == null || folder.apps.isEmpty()) {
            dismiss()
            return
        }
        unreadPackages = unread
        if (!titleEdit.hasFocus() && titleEdit.text.toString() != folder.title) {
            titleEdit.setText(folder.title)
            originalTitle = folder.title
        }
        adapter.submitApps(folder.apps)
    }

    fun currentFolderId(): String? = openFolderId

    fun dismiss() {
        if (!isOpen) return
        commitRename()
        hideKeyboard()
        openFolderId = null

        scrim.animate().alpha(0f).setDuration(120L).start()
        card.animate()
            .alpha(0f)
            .scaleX(0.92f)
            .scaleY(0.92f)
            .setDuration(120L)
            .withEndAction {
                visibility = GONE
                callbacks?.onFolderDismissed()
            }
            .start()
    }

    private fun commitRename() {
        val folderId = openFolderId ?: return
        val newTitle = titleEdit.text?.toString()?.trim().orEmpty()
        if (newTitle.isNotEmpty() && newTitle != originalTitle) {
            originalTitle = newTitle
            callbacks?.onFolderRenamed(folderId, newTitle)
        }
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(titleEdit.windowToken, 0)
    }

    private inner class FolderAppsAdapter : RecyclerView.Adapter<FolderAppsAdapter.VH>() {

        private var items: List<LauncherItem.AppItem> = emptyList()

        fun submitApps(apps: List<LauncherItem.AppItem>) {
            items = apps
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = AppIconView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val app = items[position]
            val loader = iconLoader ?: return
            val labelColor = ContextCompat.getColor(context, R.color.bb10_folder_overlay_text)
            val badgeKey = "${app.entry.packageName}#${app.entry.userHandle.identifier}"
            holder.iconView.bind(
                item = app,
                iconBitmap = loader.getAppIcon(app.entry),
                hasUnread = badgeKey in unreadPackages || app.entry.packageName in unreadPackages,
                editMode = false,
                labelTextColor = labelColor,
            )
            holder.iconView.setOnClickListener {
                val cb = callbacks
                dismiss()
                cb?.onFolderAppClicked(app.entry, holder.iconView)
            }
            holder.iconView.setOnLongClickListener {
                val id = openFolderId ?: return@setOnLongClickListener false
                callbacks?.onFolderAppLongClicked(id, app)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        inner class VH(val iconView: AppIconView) : RecyclerView.ViewHolder(iconView)
    }
}
