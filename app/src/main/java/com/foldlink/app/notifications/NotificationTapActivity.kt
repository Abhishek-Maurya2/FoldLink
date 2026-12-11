package com.foldlink.app.notifications

import android.app.Activity
import android.os.Bundle
import com.foldlink.app.FoldLinkApplication

/**
 * Trampoline-free Activity launched directly by mirrored notification contentIntents.
 * Opens or focuses the phone app inside a CastWindowActivity and fires NOTIF_OPEN once
 * the scrcpy virtual display is attached, then finishes immediately.
 */
class NotificationTapActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val controller = (application as? FoldLinkApplication)?.controller
        val key = intent?.getStringExtra(EXTRA_NOTIF_KEY)?.takeIf { it.isNotBlank() }
        val pkg = intent?.getStringExtra(EXTRA_PACKAGE_NAME)?.takeIf { it.isNotBlank() }
        val appName = intent?.getStringExtra(EXTRA_APP_NAME)?.takeIf { it.isNotBlank() }

        if (controller != null && key != null && pkg != null) {
            controller.openNotificationInWindow(
                callerContext = this,
                notifKey = key,
                packageName = pkg,
                appName = appName
            )
        }
        finish()
    }

    companion object {
        const val EXTRA_NOTIF_KEY = "extra_notif_key"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_APP_NAME = "extra_app_name"
    }
}
