package com.foldlink.companion

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Automatically enables Wireless Debugging (`adb_wifi_enabled = 1`) whenever Wi-Fi or
 * Mobile Hotspot is active, provided `WRITE_SECURE_SETTINGS` has been granted.
 */
class WifiAdbAutoEnabler(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val activeWifiNetworks = Collections.newSetFromMap(ConcurrentHashMap<Network, Boolean>())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var hotspotReceiver: BroadcastReceiver? = null
    private var adbWifiObserver: ContentObserver? = null

    @Volatile
    private var hotspotActive = false

    @Volatile
    private var started = false

    private var observerWindowStartMs = 0L
    private var observerRetryCount = 0

    private val resetObserverRunnable = Runnable {
        observerWindowStartMs = 0L
        observerRetryCount = 0
    }

    private val enableRetryRunnables = RETRY_DELAYS_MS.map {
        Runnable {
            if (started && isWifiOrHotspotActive()) {
                ensureWirelessAdbEnabled()
            }
        }
    }

    fun start() {
        if (started) {
            hotspotActive = isHotspotCurrentlyActive()
            if (isWifiOrHotspotActive()) {
                scheduleEnableWithRetry()
            } else {
                ensureWirelessAdbEnabled()
            }
            return
        }
        started = true
        registerNetworkCallback()
        registerHotspotReceiver()
        registerAdbWifiObserver()
        hotspotActive = isHotspotCurrentlyActive()
        if (isWifiOrHotspotActive()) {
            scheduleEnableWithRetry()
        } else {
            ensureWirelessAdbEnabled()
        }
    }

    fun stop() {
        if (!started) return
        started = false
        hotspotActive = false
        activeWifiNetworks.clear()
        handler.removeCallbacksAndMessages(null)
        networkCallback?.let { cb ->
            try {
                connectivityManager?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
        hotspotReceiver?.let { rx ->
            try {
                context.unregisterReceiver(rx)
            } catch (_: Exception) {
            }
        }
        hotspotReceiver = null
        adbWifiObserver?.let { obs ->
            try {
                context.contentResolver.unregisterContentObserver(obs)
            } catch (_: Exception) {
            }
        }
        adbWifiObserver = null
    }

    private fun registerNetworkCallback() {
        val cm = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                activeWifiNetworks.add(network)
                resetObserverRetryWindow()
                scheduleEnableWithRetry()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                activeWifiNetworks.add(network)
                if (linkProperties.linkAddresses.isNotEmpty()) {
                    scheduleEnableWithRetry()
                }
            }

            override fun onLost(network: Network) {
                activeWifiNetworks.remove(network)
            }
        }
        networkCallback = cb
        try {
            cm.registerNetworkCallback(request, cb)
        } catch (_: Exception) {
            networkCallback = null
        }
    }

    private fun registerHotspotReceiver() {
        val rx = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    ACTION_WIFI_AP_STATE_CHANGED -> {
                        val state = intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1)
                        if (state == WIFI_AP_STATE_ENABLED) {
                            hotspotActive = true
                            resetObserverRetryWindow()
                            scheduleEnableWithRetry()
                        } else if (
                            state == WIFI_AP_STATE_DISABLING ||
                            state == WIFI_AP_STATE_DISABLED ||
                            state == WIFI_AP_STATE_FAILED
                        ) {
                            hotspotActive = false
                        }
                    }

                    ACTION_TETHER_STATE_CHANGED -> {
                        val activeTethers = intent.getStringArrayListExtra(EXTRA_ACTIVE_TETHER)
                            ?: intent.getStringArrayListExtra(EXTRA_ACTIVE_TETHER_ALT)
                        val tetherHotspot = activeTethers?.any { isWifiApInterface(it) } == true ||
                            isHotspotCurrentlyActive()
                        hotspotActive = tetherHotspot
                        if (tetherHotspot) {
                            resetObserverRetryWindow()
                            scheduleEnableWithRetry()
                        }
                    }
                }
            }
        }
        hotspotReceiver = rx
        val filter = IntentFilter().apply {
            addAction(ACTION_WIFI_AP_STATE_CHANGED)
            addAction(ACTION_TETHER_STATE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(rx, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(rx, filter)
            }
        } catch (_: Exception) {
            hotspotReceiver = null
        }
    }

    private fun registerAdbWifiObserver() {
        if (adbWifiObserver != null) return
        val uri = Settings.Global.getUriFor(SETTING_ADB_WIFI_ENABLED) ?: return
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                onAdbWifiSettingChanged()
            }
        }
        adbWifiObserver = observer
        try {
            context.contentResolver.registerContentObserver(uri, false, observer)
        } catch (_: Exception) {
            adbWifiObserver = null
        }
    }

    private fun onAdbWifiSettingChanged() {
        if (!started || !hasWriteSecureSettings()) return
        val current = try {
            Settings.Global.getInt(context.contentResolver, SETTING_ADB_WIFI_ENABLED, 0)
        } catch (_: Exception) {
            return
        }
        if (current == 1) {
            observerRetryCount = 0
            return
        }
        if (!isWifiOrHotspotActive()) return

        val now = SystemClock.elapsedRealtime()
        if (now - observerWindowStartMs > OBSERVER_THROTTLE_WINDOW_MS) {
            observerWindowStartMs = now
            observerRetryCount = 0
        }
        if (observerRetryCount >= MAX_OBSERVER_RETRIES_PER_WINDOW) {
            return
        }
        observerRetryCount++
        scheduleEnableWithRetry()
    }

    private fun resetObserverRetryWindow() {
        handler.removeCallbacks(resetObserverRunnable)
        handler.post(resetObserverRunnable)
    }

    private fun isWifiOrHotspotActive(): Boolean = isWifiActive() || hotspotActive || isHotspotCurrentlyActive()

    private fun isWifiActive(): Boolean {
        if (activeWifiNetworks.isNotEmpty()) return true
        val cm = connectivityManager ?: return false
        val activeNet = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(activeNet)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun isHotspotCurrentlyActive(): Boolean {
        try {
            val sticky = context.registerReceiver(null, IntentFilter(ACTION_WIFI_AP_STATE_CHANGED))
            val state = sticky?.getIntExtra(EXTRA_WIFI_AP_STATE, -1) ?: -1
            if (state == WIFI_AP_STATE_ENABLED) return true
        } catch (_: Exception) {
        }
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                val enabled = wm.javaClass.getMethod("isWifiApEnabled").invoke(wm) as? Boolean
                if (enabled == true) return true
            }
        } catch (_: Exception) {
        }
        try {
            val stickyTether = context.registerReceiver(null, IntentFilter(ACTION_TETHER_STATE_CHANGED))
            val active = stickyTether?.getStringArrayListExtra(EXTRA_ACTIVE_TETHER)
                ?: stickyTether?.getStringArrayListExtra(EXTRA_ACTIVE_TETHER_ALT)
            if (!active.isNullOrEmpty() && active.any { isWifiApInterface(it) }) {
                return true
            }
        } catch (_: Exception) {
        }
        return false
    }

    private fun isWifiApInterface(iface: String): Boolean {
        return iface.contains("wlan", ignoreCase = true) || iface.contains("ap", ignoreCase = true)
    }

    private fun hasWriteSecureSettings(): Boolean {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun scheduleEnableWithRetry() {
        if (!hasWriteSecureSettings()) return
        enableRetryRunnables.forEach { handler.removeCallbacks(it) }
        // Android 14+ may ignore adb_wifi_enabled=1 if set during early Wi-Fi handshake.
        RETRY_DELAYS_MS.forEachIndexed { index, delay ->
            handler.postDelayed(enableRetryRunnables[index], delay)
        }
    }

    fun ensureWirelessAdbEnabled() {
        if (!hasWriteSecureSettings()) return
        try {
            val current = Settings.Global.getInt(context.contentResolver, SETTING_ADB_WIFI_ENABLED, 0)
            if (current != 1) {
                Settings.Global.putInt(context.contentResolver, SETTING_ADB_WIFI_ENABLED, 1)
            }
            _oemBlocked.value = false
            _lastError.value = null
        } catch (se: SecurityException) {
            Log.w(TAG, "OEM/SecurityException enabling wireless ADB: ${se.message}")
            _oemBlocked.value = true
            _lastError.value = se.message ?: "Blocked by OEM security policy"
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enable wireless ADB: ${e.message}")
            _lastError.value = e.message
        }
    }

    companion object {
        private const val TAG = "WifiAdbAutoEnabler"
        private const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
        private val RETRY_DELAYS_MS = longArrayOf(0L, 250L, 1000L, 2500L)

        private val _oemBlocked = MutableStateFlow(false)
        val oemBlocked: StateFlow<Boolean> = _oemBlocked.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val EXTRA_WIFI_AP_STATE = "wifi_state"
        private const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
        private const val EXTRA_ACTIVE_TETHER = "tetherArray"
        private const val EXTRA_ACTIVE_TETHER_ALT = "activeArray"

        private const val WIFI_AP_STATE_DISABLING = 10
        private const val WIFI_AP_STATE_DISABLED = 11
        private const val WIFI_AP_STATE_ENABLED = 13
        private const val WIFI_AP_STATE_FAILED = 14

        private const val OBSERVER_THROTTLE_WINDOW_MS = 15_000L
        private const val MAX_OBSERVER_RETRIES_PER_WINDOW = 3
    }
}
