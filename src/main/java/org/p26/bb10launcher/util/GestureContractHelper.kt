/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.util

import android.content.ComponentName
import android.content.Intent
import android.graphics.RectF
import android.os.Bundle
import android.os.Message
import android.os.RemoteException
import android.os.UserHandle
import android.util.Log

/**
 * Implements Android's `gesture_nav_contract_v1` handshake so that when swiping up from any app
 * to BB10Launcher, QuickStep's FallbackSwipeHandler smoothly spring-shrinks the closing app window
 * directly into its target Active Frame card slot on our Home screen.
 */
object GestureContractHelper {

    private const val TAG = "GestureContractHelper"
    private const val EXTRA_GESTURE_CONTRACT = "gesture_nav_contract_v1"
    private const val EXTRA_ICON_POSITION = "gesture_nav_contract_icon_position"
    private const val EXTRA_REMOTE_CALLBACK = "android.intent.extra.REMOTE_CALLBACK"
    private const val EXTRA_ENABLE_GESTURE_CONTRACT = "gesture_nav_contract_enable"

    data class PendingContract(
        val componentName: ComponentName,
        val userHandle: UserHandle,
        val callbackMessage: Message,
    ) {
        fun sendTargetPosition(screenRect: RectF) {
            if (screenRect.isEmpty) return
            val result = Bundle().apply {
                putParcelable(EXTRA_ICON_POSITION, screenRect)
            }
            val reply = Message.obtain().apply {
                copyFrom(callbackMessage)
                data = result
            }
            try {
                reply.replyTo?.send(reply)
            } catch (e: RemoteException) {
                Log.w(TAG, "Failed to send Active Frame target RectF", e)
            }
        }
    }

    fun consumeFromIntent(intent: Intent?): PendingContract? {
        if (intent == null) return null
        val extras = intent.getBundleExtra(EXTRA_GESTURE_CONTRACT) ?: return null
        intent.removeExtra(EXTRA_GESTURE_CONTRACT)

        if (!extras.getBoolean(EXTRA_ENABLE_GESTURE_CONTRACT, true)) return null

        val cn = extras.getParcelable(Intent.EXTRA_COMPONENT_NAME, ComponentName::class.java)
        val user = extras.getParcelable(Intent.EXTRA_USER, UserHandle::class.java)
        val callback = extras.getParcelable(EXTRA_REMOTE_CALLBACK, Message::class.java)

        if (cn != null && user != null && callback?.replyTo != null) {
            return PendingContract(cn, user, callback)
        }
        return null
    }
}
