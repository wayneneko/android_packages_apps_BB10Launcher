/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.content.ComponentName
import android.graphics.Bitmap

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
)
