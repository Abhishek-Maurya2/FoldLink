package com.foldlink.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight local-network foreground service on the Galaxy Z Fold 8 / Android phone.
 * Serves:
 *  - Official PackageManager app catalog + real 96x96 PNG icons
 *  - Live phone call state (RINGING / OFFHOOK / IDLE) + Answer / End / Speakerphone control
 *  - Foreground app detection via UsageStatsManager for mobile handoff ("Relevo con el móvil")
 *  - WIFI_MODE_FULL_LOW_LATENCY radio lock while Googlebook is connected
 */
class CompanionBridgeService : Service() {

    private enum class MdnsState {
        IDLE,
        REGISTERING,
        REGISTERED,
        UNREGISTERING
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var handoffThread: Thread? = null
    private var nsdManager: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private val mdnsLock = Any()
    @Volatile
    private var mdnsState = MdnsState.IDLE
    @Volatile
    private var mdnsDesired = false
    private var mdnsFailCount = 0
    private var mdnsRetryScheduled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mdnsRetryRunnable = Runnable {
        synchronized(mdnsLock) {
            mdnsRetryScheduled = false
        }
        evaluateMdnsState()
    }
    private val wakeLockRenewRunnable = Runnable {
        renewWakeLockIfNeeded()
    }
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiApReceiver: BroadcastReceiver? = null
    @Volatile
    private var softApActive = false

    private val clients = CopyOnWriteArrayList<ClientPeer>()
    private var lowLatencyWifiLock: WifiManager.WifiLock? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null

    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FoldLinkCompanion-TelCb").apply { isDaemon = true }
    }
    private val appsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FoldLinkCompanion-Apps").apply { isDaemon = true }
    }
    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneListener: PhoneStateListener? = null

    @Volatile
    private var currentCallState: String = "IDLE"

    @Volatile
    private var companionDeviceId: String = ""

    private var wifiAdbAutoEnabler: WifiAdbAutoEnabler? = null

    private val notifBridgeHost = object : FoldLinkNotificationListener.BridgeHost {
        override fun onNotifPost(pkg: String, appName: String, postJson: JSONObject) {
            if (clients.isEmpty()) return
            val postLine = postJson.toString()
            val peers = clients.filter { !it.isClosed() }
            if (peers.isEmpty()) return

            var appIconLine: String? = null
            val needsIcon = peers.any { !it.hasKnownAppIcon(pkg) }
            if (needsIcon) {
                val iconB64 = renderPackageAppIconBase64(pkg)
                if (iconB64.isNotEmpty()) {
                    appIconLine = JSONObject().apply {
                        put("type", "NOTIF_APP_ICON")
                        put("pkg", pkg)
                        put("appName", appName)
                        put("iconB64", iconB64)
                    }.toString()
                }
            }

            for (peer in peers) {
                if (peer.isClosed()) continue
                if (peer.markAppIconKnownIfNeeded(pkg) && appIconLine != null) {
                    peer.sendLine(appIconLine)
                }
                peer.sendLine(postLine)
            }
        }

        override fun onNotifRemoved(key: String, pkg: String, reason: Int) {
            broadcastJson(JSONObject().apply {
                put("type", "NOTIF_REMOVED")
                put("key", key)
                put("pkg", pkg)
                put("reason", reason)
            })
        }

        override fun onNotifSyncStart() {
            broadcastJson(JSONObject().apply {
                put("type", "NOTIF_SYNC_START")
            })
        }

        override fun onNotifSyncEnd(activeKeys: List<String>) {
            val arr = JSONArray()
            activeKeys.forEach { arr.put(it) }
            broadcastJson(JSONObject().apply {
                put("type", "NOTIF_SYNC_END")
                put("activeKeys", arr)
            })
        }

        override fun onNotifAccessStateChanged(listenerGranted: Boolean) {
            broadcastNotifAccessState(listenerGranted)
        }

        override fun hasActiveClients(): Boolean {
            return clients.any { !it.isClosed() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        companionDeviceId = getOrCreateCompanionDeviceId()
        startForegroundWithChannel()
        startServer()
        startHandoffMonitor()
        registerCallStateMonitor()
        startMdnsNetworkMonitor()
        FoldLinkNotificationListener.setBridgeHost(notifBridgeHost)
        wifiAdbAutoEnabler = WifiAdbAutoEnabler(applicationContext).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Re-check server & call listener registration in case permissions were just granted
        startServer()
        registerCallStateMonitor()
        evaluateMdnsState()
        wifiAdbAutoEnabler?.ensureWirelessAdbEnabled()
        if (clients.isNotEmpty()) {
            broadcastNotifAccessState()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        FoldLinkNotificationListener.setBridgeHost(null)
        running.set(false)
        dismissCastAod()
        clients.forEach { it.close() }
        clients.clear()
        _connectedClientsCount.value = 0
        releaseLowLatencyWifiLock()
        releaseWakeLock()
        mainHandler.removeCallbacks(mdnsRetryRunnable)
        mainHandler.removeCallbacks(wakeLockRenewRunnable)
        unregisterCallStateMonitor()
        callbackExecutor.shutdownNow()
        appsExecutor.shutdownNow()
        stopMdnsNetworkMonitor()
        unregisterMdns()
        wifiAdbAutoEnabler?.stop()
        wifiAdbAutoEnabler = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        acceptThread?.interrupt()
        handoffThread?.interrupt()
        _serviceRunning.value = false
        super.onDestroy()
    }

    private fun getOrCreateCompanionDeviceId(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_COMPANION_DEVICE_ID, null)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_COMPANION_DEVICE_ID, created).apply()
        return created
    }

    @Synchronized
    private fun updatePowerLocks() {
        if (running.get() && clients.isNotEmpty()) {
            acquireWakeLock()
            acquireLowLatencyWifiLock()
        } else {
            releaseLowLatencyWifiLock()
            releaseWakeLock()
        }
    }

    @Synchronized
    private fun acquireLowLatencyWifiLock() {
        try {
            if (lowLatencyWifiLock?.isHeld == true) return
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val lock = wm.createWifiLock(mode, "FoldLinkCompanion:LowLatency")
            lock.setReferenceCounted(false)
            lock.acquire()
            lowLatencyWifiLock = lock
            Log.i(TAG, "WIFI_MODE_FULL_LOW_LATENCY acquired on phone")
        } catch (e: Exception) {
            Log.w(TAG, "acquireLowLatencyWifiLock skipped: ${e.message}")
        }
    }

    @Synchronized
    private fun releaseLowLatencyWifiLock() {
        try {
            if (lowLatencyWifiLock?.isHeld == true) {
                lowLatencyWifiLock?.release()
            }
        } catch (_: Exception) {
        }
        lowLatencyWifiLock = null
    }

    @Synchronized
    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = cpuWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "FoldLinkCompanion:BridgeWakeLock"
            ).apply {
                setReferenceCounted(false)
            }.also { cpuWakeLock = it }
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            mainHandler.removeCallbacks(wakeLockRenewRunnable)
            mainHandler.postDelayed(wakeLockRenewRunnable, WAKE_LOCK_RENEW_MS)
        } catch (e: Exception) {
            Log.w(TAG, "acquireWakeLock skipped: ${e.message}")
        }
    }

    @Synchronized
    private fun renewWakeLockIfNeeded() {
        mainHandler.removeCallbacks(wakeLockRenewRunnable)
        if (running.get() && clients.any { !it.isClosed() }) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }
    }

    @Synchronized
    private fun releaseWakeLock() {
        mainHandler.removeCallbacks(wakeLockRenewRunnable)
        try {
            if (cpuWakeLock?.isHeld == true) {
                cpuWakeLock?.release()
            }
        } catch (_: Exception) {
        }
        cpuWakeLock = null
    }

    private fun startForegroundWithChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "FoldLink Companion",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("FoldLink Companion")
            .setContentText(CompanionI18n.current().notifText)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(101, notif)
        }
    }

    private fun hasCallControlPermissions(): Boolean {
        val readPhone = checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val answerCalls = checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        return readPhone && answerCalls
    }

    @SuppressLint("MissingPermission")
    private fun registerCallStateMonitor() {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (telephonyCallback != null) return
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    updateAndBroadcastCallState(state)
                }
            }
            try {
                tm.registerTelephonyCallback(callbackExecutor, cb)
                telephonyCallback = cb
                updateAndBroadcastCallState(tm.callStateForSubscription)
            } catch (e: Exception) {
                Log.w(TAG, "registerTelephonyCallback failed: ${e.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            if (legacyPhoneListener != null) return
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    updateAndBroadcastCallState(state)
                }
            }
            try {
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyPhoneListener = listener
            } catch (e: Exception) {
                Log.w(TAG, "legacy PhoneStateListener failed: ${e.message}")
            }
        }
    }

    private fun unregisterCallStateMonitor() {
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let { cb ->
                try {
                    tm.unregisterTelephonyCallback(cb)
                } catch (_: Exception) {
                }
            }
            telephonyCallback = null
        } else {
            @Suppress("DEPRECATION")
            legacyPhoneListener?.let { l ->
                try {
                    tm.listen(l, PhoneStateListener.LISTEN_NONE)
                } catch (_: Exception) {
                }
            }
            legacyPhoneListener = null
        }
    }

    private fun updateAndBroadcastCallState(stateInt: Int) {
        val mapped = when (stateInt) {
            TelephonyManager.CALL_STATE_RINGING -> "RINGING"
            TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
            else -> "IDLE"
        }
        currentCallState = mapped
        broadcastJson(buildCallStateJson())
    }

    private fun isSpeakerphoneActive(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn
        }
    }

    private fun setSpeakerphone(enabled: Boolean): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enabled) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) am.setCommunicationDevice(speaker) else false
                } else {
                    am.clearCommunicationDevice()
                    true
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = enabled
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "setSpeakerphone($enabled) failed: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun answerRingingCall(): Boolean {
        if (checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val telecom = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return false
        return try {
            telecom.acceptRingingCall()
            true
        } catch (e: Exception) {
            Log.w(TAG, "acceptRingingCall failed: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun endActiveCall(): Boolean {
        if (checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val telecom = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                telecom.endCall()
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "endCall failed: ${e.message}")
            false
        }
    }

    private fun buildCallStateJson(): JSONObject {
        return JSONObject().apply {
            put("type", "CALL_STATE")
            put("state", currentCallState)
            put("speakerOn", isSpeakerphoneActive())
            put("callAccess", hasCallControlPermissions())
        }
    }

    private fun startServer() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread({
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                serverSocket = ss
                _serviceRunning.value = true
                Log.i(TAG, "Companion LAN bridge listening on port $PORT")
                while (running.get()) {
                    val sock = ss.accept()
                    clients.removeIf { it.isClosed() }
                    if (clients.size >= MAX_CLIENTS) {
                        Log.w(TAG, "Max companion clients ($MAX_CLIENTS) reached; rejecting ${sock.inetAddress?.hostAddress}")
                        try {
                            sock.close()
                        } catch (_: Exception) {
                        }
                        continue
                    }
                    val peer = ClientPeer(sock)
                    clients.add(peer)
                    _connectedClientsCount.value = clients.size
                    updatePowerLocks()
                    peer.start()
                }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "Bridge server stopped: ${e.message}")
                }
            } finally {
                running.set(false)
                _serviceRunning.value = false
                try {
                    ss?.close()
                } catch (_: Exception) {
                }
                if (serverSocket === ss) {
                    serverSocket = null
                }
            }
        }, "FoldLinkCompanion-Accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun startHandoffMonitor() {
        handoffThread = Thread({
            var lastPkg: String? = null
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            while (running.get()) {
                try {
                    Thread.sleep(1500)
                    if (clients.isEmpty() || usm == null) continue
                    val now = System.currentTimeMillis()
                    val events = usm.queryEvents(now - 2500L, now) ?: continue
                    val ev = UsageEvents.Event()
                    var latestResumed: String? = null
                    while (events.hasNextEvent()) {
                        events.getNextEvent(ev)
                        if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED && !ev.packageName.isNullOrBlank()) {
                            latestResumed = ev.packageName
                        }
                    }
                    if (latestResumed != null && latestResumed != lastPkg && latestResumed != packageName) {
                        lastPkg = latestResumed
                        broadcastJson(JSONObject().apply {
                            put("type", "FOREGROUND_APP")
                            put("pkg", latestResumed)
                        })
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                }
            }
        }, "FoldLinkCompanion-Handoff").apply {
            isDaemon = true
            start()
        }
    }

    private fun startMdnsNetworkMonitor() {
        try {
            nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
            connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            softApActive = querySoftApActive()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkTopologyChanged(restartIfRegistered = true)
                }

                override fun onLost(network: Network) {
                    onNetworkTopologyChanged(restartIfRegistered = false)
                }
            }
            networkCallback = cb
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            connectivityManager?.registerNetworkCallback(req, cb)

            val filter = IntentFilter().apply {
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction(ACTION_WIFI_AP_STATE_CHANGED)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        ACTION_WIFI_AP_STATE_CHANGED -> {
                            val apState = intent.getIntExtra("wifi_state", -1)
                            softApActive = (apState == WIFI_AP_STATE_ENABLED)
                            onNetworkTopologyChanged(restartIfRegistered = softApActive)
                        }
                        WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                            onNetworkTopologyChanged(restartIfRegistered = false)
                        }
                    }
                }
            }
            wifiApReceiver = receiver
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startMdnsNetworkMonitor failed: ${e.message}")
        }
        evaluateMdnsState()
    }

    private fun stopMdnsNetworkMonitor() {
        networkCallback?.let { cb ->
            try {
                connectivityManager?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
        wifiApReceiver?.let { r ->
            try {
                unregisterReceiver(r)
            } catch (_: Exception) {
            }
        }
        wifiApReceiver = null
    }

    private fun querySoftApActive(): Boolean {
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
            val m = wm.javaClass.getDeclaredMethod("isWifiApEnabled")
            m.isAccessible = true
            (m.invoke(wm) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isLocalNetworkAvailable(): Boolean {
        if (softApActive || querySoftApActive()) return true
        val cm = connectivityManager ?: return false
        return try {
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@any false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun onNetworkTopologyChanged(restartIfRegistered: Boolean) {
        synchronized(mdnsLock) {
            if (restartIfRegistered && mdnsState == MdnsState.REGISTERED && isLocalNetworkAvailable()) {
                // Re-register cleanly by waiting for onServiceUnregistered before registering again
                mdnsDesired = true
                unregisterMdnsLocked()
                return
            }
        }
        evaluateMdnsState()
    }

    private fun evaluateMdnsState() {
        synchronized(mdnsLock) {
            val desired = running.get() && isLocalNetworkAvailable()
            mdnsDesired = desired
            if (!desired) {
                mainHandler.removeCallbacks(mdnsRetryRunnable)
                mdnsRetryScheduled = false
                if (mdnsState == MdnsState.REGISTERED || mdnsState == MdnsState.REGISTERING) {
                    unregisterMdnsLocked()
                }
                return
            }
            if (mdnsState == MdnsState.IDLE && !mdnsRetryScheduled) {
                registerMdnsLocked()
            }
        }
    }

    private fun registerMdnsLocked() {
        val mgr = nsdManager ?: (getSystemService(Context.NSD_SERVICE) as? NsdManager)?.also { nsdManager = it }
            ?: return
        if (mdnsState != MdnsState.IDLE) return
        try {
            val info = NsdServiceInfo().apply {
                serviceName = "FoldLink-${Build.MODEL.replace(" ", "_")}"
                serviceType = SERVICE_TYPE
                port = PORT
                setAttribute("did", companionDeviceId)
                setAttribute("model", Build.MODEL)
            }
            lateinit var listener: NsdManager.RegistrationListener
            listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    synchronized(mdnsLock) {
                        if (regListener !== this) return
                        mdnsState = MdnsState.REGISTERED
                        mdnsFailCount = 0
                        Log.i(TAG, "mDNS registered: ${serviceInfo.serviceName}")
                        if (!mdnsDesired || !running.get()) {
                            unregisterMdnsLocked()
                        }
                    }
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(mdnsLock) {
                        if (regListener !== this) return
                        regListener = null
                        mdnsState = MdnsState.IDLE
                        Log.w(TAG, "mDNS registration failed: $errorCode")
                        scheduleMdnsRetryLocked(errorCode)
                    }
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    var shouldReeval = false
                    synchronized(mdnsLock) {
                        if (regListener !== this) return
                        regListener = null
                        mdnsState = MdnsState.IDLE
                        shouldReeval = mdnsDesired && running.get()
                    }
                    if (shouldReeval) {
                        evaluateMdnsState()
                    }
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    var shouldReeval = false
                    synchronized(mdnsLock) {
                        if (regListener !== this) return
                        regListener = null
                        mdnsState = MdnsState.IDLE
                        shouldReeval = mdnsDesired && running.get()
                    }
                    if (shouldReeval) {
                        evaluateMdnsState()
                    }
                }
            }
            regListener = listener
            mdnsState = MdnsState.REGISTERING
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            regListener = null
            mdnsState = MdnsState.IDLE
            Log.w(TAG, "mDNS register skipped: ${e.message}")
            scheduleMdnsRetryLocked(NsdManager.FAILURE_INTERNAL_ERROR)
        }
    }

    private fun scheduleMdnsRetryLocked(errorCode: Int) {
        if (!mdnsDesired || !running.get() || mdnsRetryScheduled) return
        mdnsFailCount = (mdnsFailCount + 1).coerceAtMost(8)
        val baseMs = if (errorCode == NsdManager.FAILURE_MAX_LIMIT) 5_000L else 1_500L
        val maxMs = if (errorCode == NsdManager.FAILURE_MAX_LIMIT) 60_000L else 30_000L
        val delayMs = minOf(maxMs, baseMs * (1L shl minOf(mdnsFailCount - 1, 4)))
        mdnsRetryScheduled = true
        mainHandler.postDelayed(mdnsRetryRunnable, delayMs)
    }

    private fun unregisterMdnsLocked() {
        val listener = regListener ?: run {
            mdnsState = MdnsState.IDLE
            return
        }
        mdnsState = MdnsState.UNREGISTERING
        try {
            nsdManager?.unregisterService(listener)
        } catch (_: Exception) {
            regListener = null
            mdnsState = MdnsState.IDLE
        }
    }

    private fun unregisterMdns() {
        synchronized(mdnsLock) {
            mdnsDesired = false
            mainHandler.removeCallbacks(mdnsRetryRunnable)
            mdnsRetryScheduled = false
            unregisterMdnsLocked()
        }
    }

    private fun broadcastJson(obj: JSONObject) {
        val line = obj.toString()
        clients.forEach { it.sendLine(line) }
    }

    private fun buildNotifAccessStateJson(
        listenerGranted: Boolean = FoldLinkNotificationListener.isAccessGranted(this)
    ): JSONObject {
        return JSONObject().apply {
            put("type", "NOTIF_ACCESS_STATE")
            put("listenerGranted", listenerGranted)
            put("syncEnabled", FoldLinkNotificationListener.isLocalSyncEnabled(this@CompanionBridgeService))
        }
    }

    private fun broadcastNotifAccessState(
        listenerGranted: Boolean = FoldLinkNotificationListener.isAccessGranted(this)
    ) {
        if (clients.isEmpty()) return
        broadcastJson(buildNotifAccessStateJson(listenerGranted))
    }

    private fun renderPackageAppIconBase64(pkg: String): String {
        val bmp = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pngOut = ByteArrayOutputStream(4096)
        return try {
            val drawable = packageManager.getApplicationIcon(pkg)
            renderDrawableToBase64Png(drawable, bmp, canvas, pngOut)
        } catch (_: Throwable) {
            ""
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private inner class ClientPeer(private val socket: Socket) {
        private val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
        private val outboundQueue = LinkedBlockingQueue<String>(OUTBOUND_QUEUE_CAPACITY)
        private val knownAppIcons = java.util.Collections.synchronizedSet(HashSet<String>())
        @Volatile
        private var closed = false
        private var writerThread: Thread? = null

        fun isClosed(): Boolean = closed || socket.isClosed

        fun hasKnownAppIcon(pkg: String): Boolean = synchronized(knownAppIcons) {
            knownAppIcons.contains(pkg)
        }

        fun markAppIconKnown(pkg: String) {
            synchronized(knownAppIcons) {
                knownAppIcons.add(pkg)
            }
        }

        fun markAppIconsKnown(pkgs: Collection<String>) {
            if (pkgs.isEmpty()) return
            synchronized(knownAppIcons) {
                knownAppIcons.addAll(pkgs)
            }
        }

        fun markAppIconKnownIfNeeded(pkg: String): Boolean = synchronized(knownAppIcons) {
            knownAppIcons.add(pkg)
        }

        fun start() {
            writerThread = Thread({
                try {
                    while (!isClosed() && running.get()) {
                        val line = outboundQueue.take()
                        if (isClosed()) break
                        writer.write(line)
                        writer.newLine()
                        if (outboundQueue.isEmpty()) {
                            writer.flush()
                        }
                    }
                } catch (_: InterruptedException) {
                } catch (_: Exception) {
                } finally {
                    close()
                }
            }, "FoldLinkCompanion-PeerWrite").apply {
                isDaemon = true
                start()
            }
            Thread({
                try {
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                    while (running.get() && !socket.isClosed) {
                        val line = reader.readLine() ?: break
                        handleCommand(line)
                    }
                } catch (_: Exception) {
                } finally {
                    close()
                    clients.remove(this)
                    _connectedClientsCount.value = clients.size
                    updatePowerLocks()
                    if (clients.isEmpty()) {
                        dismissCastAod()
                    }
                }
            }, "FoldLinkCompanion-Peer").apply {
                isDaemon = true
                start()
            }
        }

        fun sendLine(jsonLine: String) {
            if (isClosed()) return
            if (!outboundQueue.offer(jsonLine)) {
                Log.w(TAG, "Dropping slow/stalled companion peer (outbound queue full)")
                close()
            }
        }

        private fun handleCommand(raw: String) {
            val req = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return
            }
            when (req.optString("cmd")) {
                "PING" -> {
                    sendLine(JSONObject().apply {
                        put("type", "PONG")
                        put("did", companionDeviceId)
                        put("model", Build.MODEL)
                        put("sdk", Build.VERSION.SDK_INT)
                        put("callAccess", hasCallControlPermissions())
                    }.toString())
                    sendLine(buildNotifAccessStateJson().toString())
                }

                "GET_APPS" -> {
                    try {
                        appsExecutor.execute {
                            streamAppsCatalog(this)
                        }
                    } catch (_: Exception) {
                    }
                }

                "GET_CALL_STATE" -> {
                    sendLine(buildCallStateJson().toString())
                }

                "ANSWER_CALL" -> {
                    val ok = answerRingingCall()
                    sendLine(JSONObject().apply {
                        put("type", "CALL_ACTION_RESULT")
                        put("action", "ANSWER")
                        put("ok", ok)
                    }.toString())
                    broadcastJson(buildCallStateJson())
                }

                "END_CALL" -> {
                    val ok = endActiveCall()
                    sendLine(JSONObject().apply {
                        put("type", "CALL_ACTION_RESULT")
                        put("action", "END")
                        put("ok", ok)
                    }.toString())
                    broadcastJson(buildCallStateJson())
                }

                "SET_CALL_SPEAKER" -> {
                    val enabled = req.optBoolean("enabled", true)
                    val ok = setSpeakerphone(enabled)
                    sendLine(JSONObject().apply {
                        put("type", "CALL_ACTION_RESULT")
                        put("action", "SPEAKER")
                        put("ok", ok)
                    }.toString())
                    broadcastJson(buildCallStateJson())
                }

                "SET_CAST_AOD" -> {
                    val host = req.optString("host", "Googlebook").ifBlank { "Googlebook" }
                    val status = req.optString("status", "").trim()
                    updateCastAodState(active = true, hostName = host, statusLine = status)
                }

                "HIDE_CAST_AOD" -> {
                    dismissCastAod()
                }

                "NOTIF_SYNC_CONFIG" -> {
                    val enabled = req.optBoolean("enabled", true)
                    val excludeSensitive = req.optBoolean("excludeSensitive", true)
                    val cachedArr = req.optJSONArray("cachedIconPkgs")
                    if (cachedArr != null) {
                        val cached = ArrayList<String>(cachedArr.length())
                        for (i in 0 until cachedArr.length()) {
                            val p = cachedArr.optString(i).trim()
                            if (p.isNotEmpty()) cached.add(p)
                        }
                        markAppIconsKnown(cached)
                    }
                    val blockedArr = req.optJSONArray("blockedPkgs")
                    val blocked = if (blockedArr != null) {
                        HashSet<String>(blockedArr.length()).apply {
                            for (i in 0 until blockedArr.length()) {
                                val p = blockedArr.optString(i).trim()
                                if (p.isNotEmpty()) add(p)
                            }
                        }
                    } else {
                        emptySet()
                    }
                    FoldLinkNotificationListener.updateRemoteConfig(
                        enabled = enabled,
                        excludeSensitive = excludeSensitive,
                        blockedPkgs = blocked
                    )
                    sendLine(buildNotifAccessStateJson().toString())
                }

                "NOTIF_SYNC_REQUEST" -> {
                    sendLine(buildNotifAccessStateJson().toString())
                    FoldLinkNotificationListener.requestActiveSync()
                }

                "NOTIF_ACTION" -> {
                    val key = req.optString("key")
                    val actionIndex = req.optInt("actionIndex", -1)
                    val replyText = if (req.has("replyText") && !req.isNull("replyText")) {
                        req.optString("replyText")
                    } else {
                        null
                    }
                    val displayId = if (req.has("displayId") && !req.isNull("displayId")) {
                        req.optInt("displayId")
                    } else {
                        null
                    }
                    val (ok, err) = if (key.isBlank() || actionIndex < 0) {
                        false to "Invalid action parameters"
                    } else {
                        FoldLinkNotificationListener.executeAction(key, actionIndex, replyText, displayId)
                    }
                    sendLine(JSONObject().apply {
                        put("type", "NOTIF_ACTION_RESULT")
                        put("key", key)
                        put("ok", ok)
                        if (!ok && !err.isNullOrBlank()) put("err", err)
                    }.toString())
                }

                "NOTIF_DISMISS" -> {
                    val key = req.optString("key")
                    if (key.isNotBlank()) {
                        FoldLinkNotificationListener.dismissNotification(key)
                    }
                }

                "NOTIF_OPEN" -> {
                    val key = req.optString("key")
                    val displayId = if (req.has("displayId") && !req.isNull("displayId")) {
                        req.optInt("displayId")
                    } else {
                        null
                    }
                    val (ok, err) = if (key.isBlank()) {
                        false to "Missing notification key"
                    } else {
                        FoldLinkNotificationListener.openNotification(key, displayId)
                    }
                    sendLine(JSONObject().apply {
                        put("type", "NOTIF_ACTION_RESULT")
                        put("key", key)
                        put("ok", ok)
                        if (!ok && !err.isNullOrBlank()) put("err", err)
                    }.toString())
                }

                "NOTIF_MEDIA_CONTROL" -> {
                    val key = req.optString("key")
                    val action = req.optString("action")
                    val positionMs = if (req.has("positionMs") && !req.isNull("positionMs")) {
                        req.optLong("positionMs")
                    } else {
                        null
                    }
                    if (key.isBlank() || action.isBlank()) {
                        sendLine(JSONObject().apply {
                            put("type", "NOTIF_ACTION_RESULT")
                            put("key", key)
                            put("ok", false)
                            put("err", "Invalid media control parameters")
                        }.toString())
                    } else {
                        FoldLinkNotificationListener.executeMediaControl(key, action, positionMs) { ok, err ->
                            sendLine(JSONObject().apply {
                                put("type", "NOTIF_ACTION_RESULT")
                                put("key", key)
                                put("ok", ok)
                                if (!ok && !err.isNullOrBlank()) put("err", err)
                            }.toString())
                        }
                    }
                }
            }
        }

        fun close() {
            if (closed) return
            closed = true
            outboundQueue.clear()
            writerThread?.interrupt()
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun streamAppsCatalog(peer: ClientPeer) {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(intent, 0)
        val seen = HashSet<String>()

        val bmp = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pngOut = ByteArrayOutputStream(8192)

        try {
            for (ri in activities) {
                if (!running.get() || peer.isClosed()) return
                val ai = ri.activityInfo?.applicationInfo ?: continue
                val pkg = ri.activityInfo.packageName ?: continue
                if (pkg == packageName || !seen.add(pkg)) continue

                val label = try {
                    ri.loadLabel(pm).toString().trim().ifBlank { pkg }
                } catch (_: Exception) {
                    pkg
                }
                val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0

                val iconB64 = try {
                    val drawable = ri.loadIcon(pm)
                    renderDrawableToBase64Png(drawable, bmp, canvas, pngOut)
                } catch (_: Exception) {
                    ""
                }

                peer.markAppIconKnown(pkg)
                peer.sendLine(JSONObject().apply {
                    put("type", "APP")
                    put("pkg", pkg)
                    put("name", label)
                    put("sys", isSystem)
                    put("icon", iconB64)
                }.toString())
            }

            if (running.get() && !peer.isClosed()) {
                peer.sendLine(JSONObject().apply { put("type", "APPS_END") }.toString())
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun renderDrawableToBase64Png(
        drawable: Drawable,
        bmp: Bitmap,
        canvas: Canvas,
        out: ByteArrayOutputStream
    ): String {
        bmp.eraseColor(0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && drawable is AdaptiveIconDrawable) {
            val pad = -ICON_SIZE / 6
            drawable.background?.apply {
                setBounds(pad, pad, ICON_SIZE - pad, ICON_SIZE - pad)
                draw(canvas)
            }
            drawable.foreground?.apply {
                setBounds(pad, pad, ICON_SIZE - pad, ICON_SIZE - pad)
                draw(canvas)
            }
        } else {
            drawable.setBounds(0, 0, ICON_SIZE, ICON_SIZE)
            drawable.draw(canvas)
        }
        out.reset()
        if (!bmp.compress(Bitmap.CompressFormat.PNG, 90, out)) return ""
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    companion object {
        private const val TAG = "CompanionBridgeService"
        private const val CHANNEL_ID = "foldlink_companion_channel"
        private const val PREFS_NAME = "foldlink_companion_prefs"
        private const val KEY_COMPANION_DEVICE_ID = "companion_device_id"
        const val PORT = 27185
        const val SERVICE_TYPE = "_foldlink-companion._tcp."
        private const val ICON_SIZE = 96
        private const val MAX_CLIENTS = 8
        private const val OUTBOUND_QUEUE_CAPACITY = 256
        private const val WAKE_LOCK_TIMEOUT_MS = 15 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_MS = 10 * 60 * 1000L
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val WIFI_AP_STATE_ENABLED = 13

        data class CastAodState(
            val active: Boolean = false,
            val hostName: String = "Googlebook",
            val statusLine: String = "",
            val dismissNonce: Int = 0
        )

        @Volatile
        private var activeInstance: CompanionBridgeService? = null

        private val _serviceRunning = MutableStateFlow(false)
        val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

        fun notifyNotifSyncChanged(context: Context) {
            val inst = activeInstance ?: return
            inst.broadcastNotifAccessState()
            if (inst.clients.isNotEmpty()) {
                FoldLinkNotificationListener.requestActiveSync()
            }
        }

        private val _connectedClientsCount = MutableStateFlow(0)
        val connectedClientsCount: StateFlow<Int> = _connectedClientsCount.asStateFlow()

        private val _castAodState = MutableStateFlow(CastAodState())
        val castAodState: StateFlow<CastAodState> = _castAodState.asStateFlow()

        fun updateCastAodState(active: Boolean, hostName: String = "Googlebook", statusLine: String = "") {
            val prev = _castAodState.value
            _castAodState.value = prev.copy(
                active = active,
                hostName = hostName.ifBlank { "Googlebook" },
                statusLine = statusLine
            )
        }

        fun dismissCastAod() {
            val prev = _castAodState.value
            _castAodState.value = prev.copy(
                active = false,
                statusLine = "",
                dismissNonce = prev.dismissNonce + 1
            )
        }
    }
}
