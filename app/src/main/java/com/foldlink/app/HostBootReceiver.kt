package com.foldlink.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Starts [HostKeepAliveService] automatically after device reboot or app update.
 */
class HostBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        Log.i("FoldLinkHostBoot", "Received boot/update action: $action")
        val appCtx = context.applicationContext
        val serviceIntent = Intent(appCtx, HostKeepAliveService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(serviceIntent)
            } else {
                appCtx.startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.w("FoldLinkHostBoot", "startForegroundService skipped on boot: ${e.message}")
        }
    }
}
