package com.foldlink.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.foldlink.app.device.RemoteAppInfo
import com.foldlink.app.i18n.AppLanguage
import com.foldlink.app.i18n.LocalStrings
import com.foldlink.app.i18n.stringsFor
import com.foldlink.app.ui.screens.AppCastLauncherScreen
import com.foldlink.app.ui.theme.FoldLinkTheme
import com.foldlink.app.viewmodel.ConnectionStatus

/**
 * Compact floating launcher window with Apps, Mirror,
 * multi-device switcher, persistent phone music/audio controls, live call control
 * (Answer / Hang up / Speaker), pinned shortcut deep-linking, and diagnostics.
 */
class MainActivity : ComponentActivity() {

    private lateinit var controller: FoldLinkController
    private var pendingShortcutApp by mutableStateOf<RemoteAppInfo?>(null)
    private var batteryPrompted = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        requestBatteryOptimizationExemptionIfNeeded()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = (application as FoldLinkApplication).controller

        val uiPrefs = getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
        batteryPrompted = (savedInstanceState?.getBoolean(STATE_BATTERY_PROMPTED, false) == true) ||
            uiPrefs.getBoolean(KEY_BATTERY_PROMPTED, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                if (savedInstanceState == null) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            } else {
                requestBatteryOptimizationExemptionIfNeeded()
            }
        } else {
            requestBatteryOptimizationExemptionIfNeeded()
        }
        startKeepAliveService()

        val handledIntent = handleIncomingIntent(intent)
        if (!handledIntent) {
            controller.tryAutoReconnectIfConfigured()
        }

        setContent {
            val state by controller.state.collectAsStateWithLifecycle()
            val notifIconRevision by controller.notificationSyncManager.cachedIconRevision.collectAsStateWithLifecycle()
            val resolvedLang = AppLanguage.resolve(state.settings.languageCode)
            val appStrings = stringsFor(resolvedLang)
            val layoutDirection = if (resolvedLang.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr

            CompositionLocalProvider(
                LocalStrings provides appStrings,
                LocalLayoutDirection provides layoutDirection
            ) {
                FoldLinkTheme {
                    LaunchedEffect(state.connectionStatus, pendingShortcutApp) {
                        val pending = pendingShortcutApp
                        if (pending != null && state.connectionStatus == ConnectionStatus.CONNECTED) {
                            pendingShortcutApp = null
                            controller.launchAppInWindow(this@MainActivity, pending, mode = null)
                        }
                    }

                    AppCastLauncherScreen(
                        state = state,
                        loadIconBitmap = controller::loadAppIconBitmap,
                        onConnectUsb = controller::connectUsbDevice,
                        onConnectWifi = { host, port -> controller.connectWifi(host, port, silentFailure = false) },
                        onPairWifi = controller::pairWifiDevice,
                        onSwitchUsbToWifi = controller::switchCurrentUsbToWifi,
                        onDisconnect = controller::disconnect,
                        onRemoveSaved = controller::removeSavedEndpoint,
                        onToggleSavedAutoConnect = controller::setSavedDeviceAutoConnect,
                        onRefreshDiscovery = controller::refreshDiscovery,
                        onRefreshApps = { controller.refreshApps(forceRefreshIcons = true) },
                        onLaunchApp = { app, mode -> controller.launchAppInWindow(this, app, mode) },
                        onToggleFavorite = controller::toggleFavoriteApp,
                        onPinShortcut = { app -> controller.pinAppShortcut(this, app) },
                        onLaunchScreenMode = { mode -> controller.launchScreenModeInWindow(this, mode) },
                        onPushClipboard = controller::pushClipboardToPhone,
                        onPullClipboard = controller::pullClipboardFromPhone,
                        onSendCustomClipboard = controller::sendTextToPhoneClipboard,
                        onCopyClipboardToHost = controller::copyHistoryToHost,
                        onClearClipboardHistory = controller::clearClipboardHistory,
                        onToggleAudioMuted = controller::toggleAudioMuted,
                        onRestartAudio = controller::restartAudioBridge,
                        onSendMediaKey = controller::sendMediaKey,
                        onAnswerCall = controller::answerPhoneCall,
                        onEndCall = controller::endPhoneCall,
                        onToggleCallSpeaker = controller::toggleCallSpeaker,
                        loadNotifAppIconBitmap = controller::loadNotifAppIconBitmap,
                        onOpenNotification = { notif ->
                            controller.openNotificationInWindow(
                                callerContext = this@MainActivity,
                                notifKey = notif.key,
                                packageName = notif.pkg,
                                appName = notif.appName
                            )
                        },
                        onSendNotifAction = controller::sendInAppNotifAction,
                        onMediaControl = controller::sendInAppMediaControl,
                        onDismissNotification = controller::dismissInAppNotification,
                        onRefreshNotifications = controller::requestNotifSyncRefresh,
                        notifIconRevision = notifIconRevision,
                        onCopyDiagnostics = controller::copyDiagnosticsToClipboard,
                        onUpdateSettings = controller::updateSettings,
                        onClearBanners = controller::clearBanners
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_BATTERY_PROMPTED, batteryPrompted)
    }

    override fun onResume() {
        super.onResume()
        startKeepAliveService()
        controller.onHostAppResumed()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            controller.clipboardSyncManager.syncHostClipboardIfChanged()
        }
    }

    private fun startKeepAliveService() {
        val intent = Intent(this, HostKeepAliveService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun requestBatteryOptimizationExemptionIfNeeded() {
        if (batteryPrompted) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                batteryPrompted = true
                getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_BATTERY_PROMPTED, true)
                    .apply()
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } catch (_: Exception) {
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.action == ACTION_LAUNCH_SHORTCUT) {
            val pkg = intent.getStringExtra(CastWindowActivity.EXTRA_PACKAGE_NAME)
            val title = intent.getStringExtra(CastWindowActivity.EXTRA_TITLE) ?: pkg.orEmpty()
            val iconPath = intent.getStringExtra(CastWindowActivity.EXTRA_ICON_PATH)
            if (!pkg.isNullOrBlank()) {
                val app = RemoteAppInfo(name = title, packageName = pkg, isSystem = false, iconPath = iconPath)
                if (controller.state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                    controller.launchAppInWindow(this, app, mode = null)
                } else {
                    pendingShortcutApp = app
                    controller.tryAutoReconnectIfConfigured()
                }
                return true
            }
            return false
        }

        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return false
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
        if (device != null) {
            controller.refreshDiscovery()
            controller.connectUsbDevice(device)
            return true
        }
        return false
    }

    companion object {
        const val ACTION_LAUNCH_SHORTCUT = "com.foldlink.app.LAUNCH_SHORTCUT"
        private const val PREFS_UI = "foldlink_ui_prefs"
        private const val KEY_BATTERY_PROMPTED = "battery_optimization_prompted"
        private const val STATE_BATTERY_PROMPTED = "state_battery_prompted"
    }
}
