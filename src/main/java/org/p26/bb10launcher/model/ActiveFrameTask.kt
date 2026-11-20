/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.content.ComponentName
import android.graphics.Bitmap

/**
 * Represents a live recent task rendered as a BlackBerry 10 Active Frame card on Home.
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
    val topContentInsetPx: Int,
    val fallbackColor: Int,
    val isLocked: Boolean,
)
