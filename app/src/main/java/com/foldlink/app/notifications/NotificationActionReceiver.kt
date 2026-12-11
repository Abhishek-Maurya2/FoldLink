package com.foldlink.app.notifications

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.foldlink.app.FoldLinkApplication

/**
 * Handles inline RemoteInput replies, action button clicks, and swipe dismissals
 * from mirrored phone notifications in the host OS shade.
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val controller = (context.applicationContext as? FoldLinkApplication)?.controller ?: return

        when (intent.action) {
            ACTION_NOTIF_ACTION -> {
                val key = intent.getStringExtra(EXTRA_KEY)?.takeIf { it.isNotBlank() } ?: return
                val actionIndex = intent.getIntExtra(EXTRA_ACTION_INDEX, -1)
                if (actionIndex < 0) return
                val resultKey = intent.getStringExtra(EXTRA_RESULT_KEY)?.takeIf { it.isNotBlank() }
                val replyText = if (resultKey != null) {
                    RemoteInput.getResultsFromIntent(intent)?.getCharSequence(resultKey)?.toString()
                } else {
                    null
                }
                controller.onShadeNotifAction(key, actionIndex, replyText)
            }

            ACTION_NOTIF_DISMISSED -> {
                val key = intent.getStringExtra(EXTRA_KEY)?.takeIf { it.isNotBlank() } ?: return
                controller.onShadeNotifDismissed(key)
            }

            ACTION_NOTIF_DISMISS_APP -> {
                val pkg = intent.getStringExtra(EXTRA_PKG)?.takeIf { it.isNotBlank() } ?: return
                controller.onShadeNotifAppGroupDismissed(pkg)
            }
        }
    }

    companion object {
        const val ACTION_NOTIF_ACTION = "com.foldlink.app.ACTION_NOTIF_ACTION"
        const val ACTION_NOTIF_DISMISSED = "com.foldlink.app.ACTION_NOTIF_DISMISSED"
        const val ACTION_NOTIF_DISMISS_APP = "com.foldlink.app.ACTION_NOTIF_DISMISS_APP"

        const val EXTRA_KEY = "extra_notif_key"
        const val EXTRA_ACTION_INDEX = "extra_action_index"
        const val EXTRA_RESULT_KEY = "extra_result_key"
        const val EXTRA_PKG = "extra_pkg"
    }
}
