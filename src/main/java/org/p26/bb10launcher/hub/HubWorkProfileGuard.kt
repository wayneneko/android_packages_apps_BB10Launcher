/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.util.Log

/**
 * BlackBerry Balance × Android Work Profile (`ManagedProfile` / Private Space) DLP enforcement guard.
 *
 * Ensures that merging `User 0` (Personal) and `User 10+` (Work Profile / Private Space) items into
 * a unified Hub timeline strictly honors enterprise `DevicePolicyManager` and `UserManager`
 * isolation policies while accurately excluding personal `CloneProfile` apps:
 * 1. Exact profile classification via user-scoped `UserManager.isManagedProfile` / `isPrivateProfile`.
 * 2. Cross-profile clipboard exfiltration prevention (`DISALLOW_CROSS_PROFILE_COPY_PASTE`).
 * 3. Profile-scoped clipboard writes via `Context.createContextAsUser(UserHandle.of(userId), 0)`.
 * 4. Quiet Mode / separate work challenge lock detection (`isQuietModeEnabled` / `isDeviceLocked`).
 * 5. Enterprise screenshot prevention (`DevicePolicyManager.getScreenCaptureDisabled`).
 */
object HubWorkProfileGuard {

    private const val TAG = "HubWorkProfileGuard"

    @JvmStatic
    fun isManagedOrForeignProfile(userId: Int): Boolean {
        return userId != Process.myUserHandle().identifier
    }

    /**
     * Returns `true` strictly when [userId] is an enterprise `ManagedProfile` (Work Profile) or
     * Android 15+ `PrivateProfile` (Private Space), avoiding false positives on personal
     * `CloneProfile` dual-app users.
     */
    @JvmStatic
    fun isManagedOrPrivateProfile(context: Context, userId: Int): Boolean {
        if (!isManagedOrForeignProfile(userId)) return false
        return try {
            val userCtx = context.createContextAsUser(UserHandle.of(userId), 0)
            val userUm = userCtx.getSystemService(UserManager::class.java)
            if (userUm != null) {
                userUm.isManagedProfile || userUm.isPrivateProfile
            } else {
                context.getSystemService(UserManager::class.java)?.isManagedProfile(userId) == true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fallback profile check for user $userId", e)
            runCatching {
                context.getSystemService(UserManager::class.java)?.isManagedProfile(userId) == true
            }.getOrDefault(false)
        }
    }

    /**
     * Returns `true` when [userId] belongs to a Work/Private profile whose policy prohibits copying
     * text out into the personal profile (`DISALLOW_CROSS_PROFILE_COPY_PASTE`).
     */
    @JvmStatic
    fun isCrossProfileCopyBlocked(context: Context, userId: Int): Boolean {
        if (!isManagedOrPrivateProfile(context, userId)) return false
        return try {
            val um = context.getSystemService(UserManager::class.java) ?: return false
            um.hasUserRestrictionForUser(
                UserManager.DISALLOW_CROSS_PROFILE_COPY_PASTE,
                UserHandle.of(userId),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking DISALLOW_CROSS_PROFILE_COPY_PASTE for user $userId", e)
            false
        }
    }

    /**
     * Copies [text] while respecting Work/Private Profile clipboard boundaries:
     * - Returns `false` without writing to any clipboard if [isCrossProfileCopyBlocked] or
     *   [isWorkProfileLockedOrQuiet] is active for [userId].
     * - For managed/private profiles where cross-profile copy is permitted, writes via a
     *   user-scoped context (`createContextAsUser`) so `ClipboardService` tracks the true source
     *   `userId`.
     */
    @JvmStatic
    fun copyTextRespectingProfile(
        context: Context,
        userId: Int,
        label: String,
        text: String,
    ): Boolean {
        if (text.isEmpty()) return false
        if (isCrossProfileCopyBlocked(context, userId)) {
            Log.i(TAG, "Blocked cross-profile clipboard copy for restricted user $userId")
            return false
        }
        if (isWorkProfileLockedOrQuiet(context, userId)) {
            Log.i(TAG, "Blocked clipboard copy while profile $userId is quiet or locked")
            return false
        }
        return try {
            val targetCtx = if (isManagedOrPrivateProfile(context, userId)) {
                runCatching {
                    context.createContextAsUser(UserHandle.of(userId), 0)
                }.getOrDefault(context)
            } else {
                context
            }
            val cm = targetCtx.getSystemService(ClipboardManager::class.java)
                ?: context.getSystemService(ClipboardManager::class.java)
                ?: return false
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed writing profile-scoped clipboard for user $userId", e)
            false
        }
    }

    /**
     * Returns `true` when a Work or Private profile is paused (Quiet Mode) or locked behind a
     * separate challenge (`KeyguardManager.isDeviceLocked(userId)`), indicating Hub must mask
     * sensitive message bodies and OTP codes across all surfaces until unlocked.
     */
    @JvmStatic
    fun isWorkProfileLockedOrQuiet(context: Context, userId: Int): Boolean {
        if (!isManagedOrPrivateProfile(context, userId)) return false
        val quiet = try {
            val um = context.getSystemService(UserManager::class.java)
            um?.isQuietModeEnabled(UserHandle.of(userId)) == true
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking isQuietModeEnabled for user $userId", e)
            false
        }
        if (quiet) return true

        return try {
            val km = context.getSystemService(KeyguardManager::class.java)
            km?.isDeviceLocked(userId) == true
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking isDeviceLocked for user $userId", e)
            false
        }
    }

    /**
     * Returns `true` when viewing content from [userId] requires `WindowManager.LayoutParams.FLAG_SECURE`
     * because an enterprise `DevicePolicyManager` admin disabled screen capture on that profile.
     * Non-managed profiles (such as personal `CloneProfile` apps) do not falsely trigger enterprise
     * screenshot blocks.
     */
    @JvmStatic
    fun shouldDisallowScreenshot(context: Context, userId: Int): Boolean {
        val myUserId = Process.myUserHandle().identifier
        return try {
            val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
            if (userId == myUserId) {
                return dpm.getScreenCaptureDisabled(null, myUserId)
            }
            if (!isManagedOrPrivateProfile(context, userId)) {
                return false
            }
            dpm.getScreenCaptureDisabled(null, userId) || dpm.getScreenCaptureDisabled(null, myUserId)
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking getScreenCaptureDisabled for user $userId", e)
            false
        }
    }
}
