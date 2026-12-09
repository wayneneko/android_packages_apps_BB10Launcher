/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.app.ActivityTaskManager
import android.content.ComponentName
import android.graphics.Bitmap
import com.android.wm.shell.shared.split.SplitBounds

/**
 * Represents a live recent task rendered as a BlackBerry 10 Active Frame card on Home.
 *
 * The full [snapshot] buffer (minus only outer WM [letterboxLeftPx]..[letterboxBottomPx] bars when
 * present, never slicing app `contentInsets`) is displayed uncropped in Active Frames.
 */
data class ActiveFrameTask(
    val taskId: Int,
    val userId: Int,
    val packageName: String,
    val componentName: ComponentName,
    val title: String,
    val icon: Bitmap,
    val snapshot: Bitmap?,
    val snapshotId: Long,
    val topContentInsetPx: Int = 0,
    val letterboxLeftPx: Int = 0,
    val letterboxTopPx: Int = 0,
    val letterboxRightPx: Int = 0,
    val letterboxBottomPx: Int = 0,
    val fallbackColor: Int,
    val isLocked: Boolean,
    val isLaunchingPlaceholder: Boolean = false,
    val baseComponent: ComponentName? = null,
    val origComponent: ComponentName? = null,
    val isLauncherMainTask: Boolean = false,
    val isDocumentSubTask: Boolean = false,
    val hasMultipleLauncherActivities: Boolean = false,
    val pairedTaskId: Int = ActivityTaskManager.INVALID_TASK_ID,
    val pairedPackageName: String? = null,
    val pairedTitle: String? = null,
    val splitBounds: SplitBounds? = null,
    val isLeftTopInSplit: Boolean = false,
) {
    val isSplitPaired: Boolean
        get() = pairedTaskId != ActivityTaskManager.INVALID_TASK_ID && splitBounds != null

    /**
     * Returns `true` iff this task is the primary launcher task for [entry] (matching standard
     * Android `LauncherApps.startMainActivity` / non-BB10 UI mode task-affinity reuse), and never
     * an isolated multi-task sub-task such as a WeChat Mini Program (`AppBrandUI*` with custom
     * `taskAffinity` or `FLAG_ACTIVITY_NEW_DOCUMENT` / `FLAG_ACTIVITY_MULTIPLE_TASK`).
     */
    fun matchesMainLauncherEntry(entry: AppEntry): Boolean =
        matchesMainLauncherComponent(
            targetPackage = entry.packageName,
            targetComponent = entry.componentName,
            targetUserId = entry.userHandle.identifier,
        )

    fun matchesMainLauncherComponent(
        targetPackage: String,
        targetComponent: ComponentName,
        targetUserId: Int,
    ): Boolean {
        if (packageName != targetPackage || userId != targetUserId) return false
        if (isDocumentSubTask) return false
        if (baseComponent == targetComponent ||
            origComponent == targetComponent ||
            componentName == targetComponent
        ) {
            return true
        }
        return !hasMultipleLauncherActivities && isLauncherMainTask
    }
}
