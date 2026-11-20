/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.content.ComponentName
import android.os.UserHandle

/**
 * Represents a resolved launchable application activity installed on the device.
 */
data class AppEntry(
    val componentName: ComponentName,
    val userHandle: UserHandle,
    val userSerial: Long,
    val label: String,
    val isSystemApp: Boolean,
) {
    val packageName: String get() = componentName.packageName

    /** Stable serialization key across reboots. */
    val key: String get() = "${componentName.flattenToShortString()}#$userSerial"
}

/**
 * An item occupying a single slot in the flat BB10 App Grid.
 */
sealed class LauncherItem {
    abstract val id: String
    abstract val title: String

    data class AppItem(
        val appKey: String,
        val entry: AppEntry,
    ) : LauncherItem() {
        override val id: String get() = "app:$appKey"
        override val title: String get() = entry.label
    }

    data class FolderItem(
        val folderId: String,
        override val title: String,
        val apps: List<AppItem>,
    ) : LauncherItem() {
        override val id: String get() = "folder:$folderId"
    }
}

/**
 * A single page in the flat App Grid (Index 2+ in BB10 horizontal flow).
 */
data class GridPage(
    val pageIndex: Int,
    val items: List<LauncherItem>,
)

data class GridSpec(
    val columns: Int,
    val rows: Int,
) {
    val capacity: Int get() = columns * rows

    companion object {
        val CLASSIC_5X4 = GridSpec(5, 4)
        val LARGE_4X4 = GridSpec(4, 4)
        val COMPACT_5X5 = GridSpec(5, 5)
        val TALL_4X5 = GridSpec(4, 5)

        fun fromKey(key: String?): GridSpec = when (key) {
            "4x4" -> LARGE_4X4
            "5x5" -> COMPACT_5X5
            "4x5" -> TALL_4X5
            else -> CLASSIC_5X4
        }
    }

    fun toKey(): String = "${columns}x${rows}"
}
