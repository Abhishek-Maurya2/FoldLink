package com.foldlink.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Starts [CompanionBridgeService] and triggers Wireless ADB auto-enable after device boot
 * or app update.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        Log.i("FoldLinkBoot", "Received boot/update action: $action")
        val appCtx = context.applicationContext

        WifiAdbAutoEnabler(appCtx).ensureWirelessAdbEnabled()

        val serviceIntent = Intent(appCtx, CompanionBridgeService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(serviceIntent)
            } else {
                appCtx.startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.w("FoldLinkBoot", "startForegroundService skipped on boot: ${e.message}")
        }
    }
}
