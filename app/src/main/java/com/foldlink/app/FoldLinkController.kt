package com.foldlink.app

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.usb.UsbDevice
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.foldlink.app.adb.AdbClient
import com.foldlink.app.adb.AdbDiscoveryManager
import com.foldlink.app.adb.AdbKeyManager
import com.foldlink.app.adb.AdbTransportType
import com.foldlink.app.adb.CandidateBackoffTracker
import com.foldlink.app.adb.DiscoveredUsbDevice
import com.foldlink.app.adb.DiscoveredWifiDevice
import com.foldlink.app.adb.KnownDeviceMatcher
import com.foldlink.app.adb.SavedWifiEndpoint
import com.foldlink.app.adb.UsbAdbClient
import com.foldlink.app.adb.WifiAdbClient
import com.foldlink.app.clipboard.ClipboardHistoryItem
import com.foldlink.app.clipboard.ClipboardStatusKind
import com.foldlink.app.clipboard.ClipboardSyncManager
import com.foldlink.app.companion.CallStatus
import com.foldlink.app.companion.CompanionClient
import com.foldlink.app.companion.NotifAccessState
import com.foldlink.app.companion.PhoneCallState
import com.foldlink.app.companion.PhoneNotification
import com.foldlink.app.device.DeviceAppRepository
import com.foldlink.app.device.DeviceInspector
import com.foldlink.app.device.DeviceProfile
import com.foldlink.app.device.DisplayMode
import com.foldlink.app.update.AppUpdateManager
import com.foldlink.app.update.AppUpdateState
import com.foldlink.app.update.UpdateStatus
import com.foldlink.app.device.FoldPosture
import com.foldlink.app.device.RemoteAppInfo
import com.foldlink.app.device.RemoteDisplayInfo
import com.foldlink.app.device.StreamSettings
import com.foldlink.app.device.VideoCodecPreference
import com.foldlink.app.i18n.AppLanguage
import com.foldlink.app.i18n.AppStrings
import com.foldlink.app.i18n.stringsForCode
import com.foldlink.app.notifications.PhoneAppNotifGroup
import com.foldlink.app.notifications.PhoneNotificationSyncManager
import com.foldlink.app.root.RootPrivilegeManager
import com.foldlink.app.root.RootPrivilegeStatus
import com.foldlink.app.scrcpy.ScrcpyAudioBridge
import com.foldlink.app.scrcpy.ScrcpySession
import com.foldlink.app.util.DiagnosticLogBuffer
import com.foldlink.app.viewmodel.ConnectionStatus
import io.github.muntashirakon.adb.AdbPairingRequiredException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class FoldLinkCoreState(
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val isPairingInProgress: Boolean = false,
    val pairingMessage: String? = null,
    val deviceProfile: DeviceProfile? = null,
    val settings: StreamSettings = StreamSettings(),
    val usbDevices: List<DiscoveredUsbDevice> = emptyList(),
    val wifiConnectDevices: List<DiscoveredWifiDevice> = emptyList(),
    val wifiPairingDevices: List<DiscoveredWifiDevice> = emptyList(),
    val companionDevices: List<DiscoveredWifiDevice> = emptyList(),
    val savedEndpoints: List<SavedWifiEndpoint> = emptyList(),
    val installedApps: List<RemoteAppInfo> = emptyList(),
    val recentPackages: List<String> = emptyList(),
    val isLoadingApps: Boolean = false,
    val catalogDiagnostic: String = "",
    val clipboardHistory: List<ClipboardHistoryItem> = emptyList(),
    val clipboardStatus: String = "Ready to sync",
    val clipboardStatusKind: ClipboardStatusKind = ClipboardStatusKind.READY,
    val activeCastWindowCount: Int = 0,
    val companionConnected: Boolean = false,
    val callStatus: CallStatus = CallStatus(),
    val audioStreaming: Boolean = false,
    val audioMuted: Boolean = false,
    val remoteDisplays: List<RemoteDisplayInfo> = listOf(RemoteDisplayInfo(0, "Display 0")),
    val phoneNotifications: List<PhoneNotification> = emptyList(),
    val phoneNotificationGroups: List<PhoneAppNotifGroup> = emptyList(),
    val notifAccessState: NotifAccessState = NotifAccessState(),
    val updateState: AppUpdateState = AppUpdateState(),
    val rootStatus: RootPrivilegeStatus = RootPrivilegeStatus()
)

/**
 * Process-wide coordinator shared between the compact App Cast launcher (MainActivity),
 * every independent resizable Googlebook OS window (CastWindowActivity), the persistent
 * background phone-audio stream (ScrcpyAudioBridge), and FoldLink Companion (icons,
 * call control, mobile handoff).
 */
class FoldLinkController(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val settingsPrefs = appContext.getSharedPreferences("foldlink_settings", Context.MODE_PRIVATE)
    private val keyManager = AdbKeyManager(appContext)
    private val discoveryManager = AdbDiscoveryManager(appContext)
    val appRepository = DeviceAppRepository(appContext)
    val companionClient = CompanionClient()
    val audioBridge = ScrcpyAudioBridge(appContext)
    val notificationSyncManager: PhoneNotificationSyncManager
    private val appUpdateManager = AppUpdateManager(appContext, settingsPrefs)

    private val _state = MutableStateFlow(
        FoldLinkCoreState(
            settings = loadSettings(),
            updateState = appUpdateManager.initialState()
        )
    )
    val state: StateFlow<FoldLinkCoreState> = _state.asStateFlow()

    @Volatile
    var activeAdbClient: AdbClient? = null
        private set

    private val activeSessions = CopyOnWriteArrayList<ScrcpySession>()
    private val openWindows = ConcurrentHashMap<String, WeakReference<CastWindowActivity>>()
    private val windowLaunchTimestamps = ConcurrentHashMap<String, Long>()

    private val connectMutex = Mutex()
    private val backoffTracker = CandidateBackoffTracker()
    private val activeWifiNetworks = ConcurrentHashMap.newKeySet<Network>()
    private val networkLinkAddresses = ConcurrentHashMap<Network, List<String>>()

    @Volatile
    private var userMutedAudio = settingsPrefs.getBoolean("user_muted_audio", false)

    @Volatile
    private var lastConnectedHost: String? = null

    @Volatile
    private var lastConnectedPort: Int = 0

    @Volatile
    private var lastConnectedSerial: String? = null

    @Volatile
    private var userRequestedDisconnect = false

    private var postureAndHealthJob: Job? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var autoConnectJob: Job? = null

    @Volatile
    private var activeConnectJob: Job? = null

    @Volatile
    private var pendingConnectCloser: AutoCloseable? = null

    @Volatile
    private var activeConnectIsMdnsFallback: Boolean = false

    @Volatile
    private var activeConnectTargetPort: Int = 0

    private var mdnsRetryJob: Job? = null
    private val connectAttemptSeq = java.util.concurrent.atomic.AtomicLong(0L)

    private var networkRestartJob: Job? = null
    private var updateJob: Job? = null

    val clipboardSyncManager = ClipboardSyncManager(appContext) { text, paste ->
        activeSessions.forEach { session ->
            try {
                session.setPhoneClipboard(text, paste)
            } catch (_: Exception) {
            }
        }
    }

    init {
        notificationSyncManager = PhoneNotificationSyncManager(
            context = appContext,
            fallbackAppIconFileProvider = { pkg ->
                val serial = _state.value.deviceProfile?.serial
                if (serial != null) appRepository.findCachedIconFile(serial, pkg) else null
            },
            onSendAction = { key, actionIndex, replyText ->
                companionClient.sendNotifAction(key, actionIndex, replyText)
            },
            onSendActionWithDisplay = { key, actionIndex, replyText, displayId ->
                companionClient.sendNotifAction(key, actionIndex, replyText, displayId)
            },
            activeDisplayIdProvider = { activeCastDisplayId() },
            onSendDismiss = { key ->
                companionClient.sendNotifDismiss(key)
            },
            onSendConfig = { enabled, excludeSensitive, cachedPkgs ->
                companionClient.sendNotifSyncConfig(enabled, excludeSensitive, cachedPkgs)
            },
            onRequestSync = {
                companionClient.sendNotifSyncRequest()
            },
            onMediaControl = { key, action, positionMs ->
                companionClient.sendNotifMediaControl(key, action, positionMs)
            },
            scope = scope
        )
        notificationSyncManager.updateSyncSettings(
            enabled = _state.value.settings.syncNotifications,
            toSystemShade = _state.value.settings.syncNotificationsToSystemShade,
            excludeSensitiveApps = _state.value.settings.excludeSensitiveApps,
            pushToCompanion = false
        )

        clipboardSyncManager.autoSyncEnabled = _state.value.settings.autoSyncClipboard
        clipboardSyncManager.start()
        discoveryManager.start()
        registerNetworkCallback()

        scope.launch {
            discoveryManager.usbDevices.collect { list ->
                _state.update { it.copy(usbDevices = list) }
            }
        }
        scope.launch {
            discoveryManager.wifiConnectDevices.collect { list ->
                _state.update { it.copy(wifiConnectDevices = list) }
                attemptAutoConnectFromMdns(list)
            }
        }
        scope.launch {
            discoveryManager.wifiPairingDevices.collect { list ->
                _state.update { it.copy(wifiPairingDevices = list) }
            }
        }
        scope.launch {
            discoveryManager.companionDevices.collect { list ->
                _state.update { it.copy(companionDevices = list) }
                if (!companionClient.isConnected.value && _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                    val profile = _state.value.deviceProfile
                    val phoneIp = profile?.ipAddress ?: lastConnectedHost
                    val savedDid = profile?.serial?.let { serial ->
                        discoveryManager.savedDevices.value.firstOrNull { it.id == serial }?.companionDeviceId
                    }
                    val match = list.firstOrNull { dev ->
                        (phoneIp != null && dev.host == phoneIp) ||
                            (savedDid != null && dev.companionDeviceId == savedDid)
                    }
                    if (match != null) {
                        companionClient.connect(match.host, match.port)
                    }
                }
                attemptAutoConnectFromMdns(_state.value.wifiConnectDevices)
            }
        }
        scope.launch {
            discoveryManager.savedDevices.collect { list ->
                _state.update { it.copy(savedEndpoints = list) }
            }
        }
        scope.launch {
            clipboardSyncManager.history.collect { hist ->
                _state.update { it.copy(clipboardHistory = hist) }
            }
        }
        scope.launch {
            clipboardSyncManager.lastSyncStatus.collect { msg ->
                _state.update { it.copy(clipboardStatus = msg) }
            }
        }
        scope.launch {
            clipboardSyncManager.statusKind.collect { kind ->
                _state.update { it.copy(clipboardStatusKind = kind) }
            }
        }

        // Persistent background audio stream state
        scope.launch {
            val probed = RootPrivilegeManager.probeRootStatus(appContext)
            val resolved = if (probed.hasRoot) {
                RootPrivilegeManager.applyRootOptimizations(appContext)
            } else {
                probed
            }
            _state.update { it.copy(rootStatus = resolved) }
        }
        scope.launch {
            audioBridge.isStreaming.collect { streaming ->
                _state.update { it.copy(audioStreaming = streaming) }
            }
        }
        scope.launch {
            audioBridge.isMuted.collect { muted ->
                _state.update { it.copy(audioMuted = muted) }
            }
        }

        // Companion bridge collectors (official icons, call control, mobile handoff, notification sync)
        var wasCompanionConnected = false
        scope.launch {
            companionClient.isConnected.collect { connected ->
                _state.update { it.copy(companionConnected = connected) }
                if (connected) {
                    wasCompanionConnected = true
                    notificationSyncManager.onCompanionConnected()
                } else if (wasCompanionConnected) {
                    wasCompanionConnected = false
                    notificationSyncManager.onCompanionDisconnected()
                    val client = activeAdbClient
                    if (client != null &&
                        _state.value.connectionStatus == ConnectionStatus.CONNECTED &&
                        !userRequestedDisconnect
                    ) {
                        scope.launch {
                            if (!probeAdbClientAlive(client, 2_500L)) {
                                handleUnexpectedConnectionLoss(client, "Companion disconnected and ADB unreachable")
                            }
                        }
                    }
                }
            }
        }
        scope.launch {
            companionClient.remoteDeviceId.collect { did ->
                val cleanDid = did?.trim()?.takeIf { it.isNotBlank() } ?: return@collect
                val serial = _state.value.deviceProfile?.serial
                val host = lastConnectedHost ?: _state.value.deviceProfile?.ipAddress
                discoveryManager.updateSavedCompanionDeviceId(serial, host, cleanDid)
            }
        }
        scope.launch {
            companionClient.callStatus.collect { callStatus ->
                _state.update { it.copy(callStatus = callStatus) }
                notificationSyncManager.onCallStatusChanged(callStatus)
                // Duck/mute media audio automatically during active phone calls, restore on IDLE
                if (callStatus.state == PhoneCallState.OFFHOOK) {
                    audioBridge.setMuted(true)
                } else if (callStatus.state == PhoneCallState.IDLE) {
                    audioBridge.setMuted(userMutedAudio)
                }
            }
        }
        scope.launch {
            companionClient.notifEvents.collect { event ->
                notificationSyncManager.handleCompanionEvent(event)
            }
        }
        scope.launch {
            notificationSyncManager.activeNotifications.collect { list ->
                _state.update { it.copy(phoneNotifications = list) }
            }
        }
        scope.launch {
            notificationSyncManager.groupedNotifications.collect { groups ->
                _state.update { it.copy(phoneNotificationGroups = groups) }
            }
        }
        scope.launch {
            notificationSyncManager.accessState.collect { access ->
                _state.update { it.copy(notifAccessState = access) }
            }
        }
        scope.launch {
            companionClient.appsCatalogEvents.collect { entries ->
                val serial = _state.value.deviceProfile?.serial ?: return@collect
                val updated = withContext(Dispatchers.IO) {
                    appRepository.saveCompanionApps(serial, entries)
                }
                if (updated.isNotEmpty()) {
                    _state.update {
                        it.copy(
                            installedApps = updated,
                            isLoadingApps = false,
                            catalogDiagnostic = appRepository.lastCatalogDiagnostic
                        )
                    }
                }
            }
        }
        scope.launch {
            companionClient.foregroundAppEvents.collect { pkg ->
                handleMobileHandoff(pkg)
            }
        }
    }

    // ---- Persistent Music / Audio & Media Controls ----

    fun applyRootPrivileges() {
        scope.launch {
            val res = RootPrivilegeManager.applyRootOptimizations(appContext)
            _state.update { it.copy(rootStatus = res) }
            if (res.hasRoot && res.optimizationsApplied) {
                showToast("KernelSU root keep-alive & permissions applied")
            } else if (!res.hasRoot) {
                showToast("Grant root to FoldLink in KernelSU Manager → Superuser")
            }
        }
    }

    fun installPrivAppModule() {
        scope.launch {
            val res = RootPrivilegeManager.installPrivAppKsuModule(appContext)
            _state.update { it.copy(rootStatus = res) }
            when {
                !res.hasRoot -> showToast("Grant root to FoldLink in KernelSU Manager → Superuser")
                res.privAppModuleInstalled -> showToast("Priv-App module installed — reboot device once to activate")
                else -> showToast("Priv-App install failed: ${res.lastError ?: "unknown error"}")
            }
        }
    }

    fun toggleAudioMuted() {
        userMutedAudio = !userMutedAudio
        settingsPrefs.edit().putBoolean("user_muted_audio", userMutedAudio).apply()
        audioBridge.setMuted(userMutedAudio)
    }

    private var lowLatencyWifiLock: WifiManager.WifiLock? = null

    fun restartAudioBridge() {
        val client = activeAdbClient ?: return
        val profile = _state.value.deviceProfile ?: return
        if (!_state.value.settings.audioEnabled) {
            updateSettings { it.copy(audioEnabled = true) }
        }
        userMutedAudio = false
        settingsPrefs.edit().putBoolean("user_muted_audio", false).apply()
        audioBridge.setMuted(false)
        audioBridge.start(client, profile, useDirectLan = _state.value.settings.directLanTurbo)
    }

    @Synchronized
    private fun updateLowLatencyWifiLock() {
        val needLock = activeSessions.isNotEmpty() && activeAdbClient?.transportType != AdbTransportType.USB
        try {
            if (needLock) {
                if (lowLatencyWifiLock?.isHeld == true) return
                val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val lock = wm.createWifiLock(mode, "FoldLink:LowLatencyStream")
                lock.setReferenceCounted(false)
                lock.acquire()
                lowLatencyWifiLock = lock
                DiagnosticLogBuffer.i(TAG, "⚡ Wi-Fi Low-Latency Lock activado en Googlebook")
            } else {
                if (lowLatencyWifiLock?.isHeld == true) {
                    lowLatencyWifiLock?.release()
                }
                lowLatencyWifiLock = null
            }
        } catch (e: Exception) {
            DiagnosticLogBuffer.w(TAG, "Wi-Fi lock omitido: ${e.message}")
        }
    }

    fun sendMediaKey(keyCode: Int) {
        val client = activeAdbClient ?: return
        scope.launch(Dispatchers.IO) {
            try {
                client.shell("input keyevent $keyCode")
            } catch (e: Exception) {
                DiagnosticLogBuffer.w(TAG, "Media key $keyCode failed: ${e.message}")
            }
        }
    }

    // ---- Call Control (Answer / Hang Up / Phone Speaker) ----

    fun answerPhoneCall() {
        if (companionClient.isConnected.value && _state.value.callStatus.callAccessGranted) {
            companionClient.sendAnswerCall()
        }
        // ADB fallback ensures answering works even if Companion call permission isn't granted yet
        val client = activeAdbClient
        if (client != null && (!companionClient.isConnected.value || !_state.value.callStatus.callAccessGranted)) {
            scope.launch(Dispatchers.IO) {
                try {
                    client.shell("cmd telecom accept-ringing-call 2>/dev/null || input keyevent 79")
                } catch (e: Exception) {
                    DiagnosticLogBuffer.w(TAG, "ADB answer call failed: ${e.message}")
                }
            }
        }
    }

    fun endPhoneCall() {
        if (companionClient.isConnected.value && _state.value.callStatus.callAccessGranted) {
            companionClient.sendEndCall()
        }
        val client = activeAdbClient
        if (client != null && (!companionClient.isConnected.value || !_state.value.callStatus.callAccessGranted)) {
            scope.launch(Dispatchers.IO) {
                try {
                    client.shell("cmd telecom end-call 2>/dev/null || input keyevent 6")
                } catch (e: Exception) {
                    DiagnosticLogBuffer.w(TAG, "ADB end call failed: ${e.message}")
                }
            }
        }
    }

    fun toggleCallSpeaker() {
        val next = !_state.value.callStatus.speakerOn
        companionClient.sendSetCallSpeaker(next)
    }

    // ---- Window Lifecycle & Mobile Handoff ----

    fun activeCastDisplayId(): Int? {
        return activeSessions.lastOrNull { it.virtualDisplayId > 0 }?.virtualDisplayId
            ?: activeSessions.lastOrNull { it.displayMode == DisplayMode.NATIVE_MIRROR }?.let { 0 }
    }

    fun registerWindow(windowKey: String, activity: CastWindowActivity) {
        pruneDeadWindows()
        openWindows[windowKey] = WeakReference(activity)
        updateWindowCount()
    }

    fun unregisterWindow(windowKey: String, activity: CastWindowActivity) {
        val current = openWindows[windowKey]?.get()
        if (current == null || current === activity) {
            openWindows.remove(windowKey)
        }
        updateWindowCount()
    }

    fun registerSession(session: ScrcpySession) {
        activeSessions.add(session)
        updateLowLatencyWifiLock()
        updateWindowCount()
    }

    fun unregisterSession(session: ScrcpySession) {
        activeSessions.remove(session)
        updateLowLatencyWifiLock()
        updateWindowCount()
        if (activeSessions.isNotEmpty()) {
            syncDisplayPowerAcrossSessions()
        }
    }

    private fun pruneDeadWindows() {
        val deadKeys = openWindows.entries
            .filter { (_, ref) ->
                val act = ref.get()
                act == null || act.isFinishing || act.isDestroyed
            }
            .map { it.key }
        deadKeys.forEach { openWindows.remove(it) }
    }

    private fun updateWindowCount() {
        pruneDeadWindows()
        val count = maxOf(openWindows.size, activeSessions.size)
        _state.update { it.copy(activeCastWindowCount = count) }
    }

    /**
     * "Relevo con el móvil": closes a Googlebook window ONLY when the same app is confirmed
     * to be focused on physical Display #0 (never on scrcpy virtual displays).
     */
    private fun handleMobileHandoff(packageName: String) {
        pruneDeadWindows()
        val existing = openWindows[packageName]?.get() ?: return
        if (existing.isFinishing || existing.isDestroyed) return

        val launchedAt = windowLaunchTimestamps[packageName] ?: 0L
        if (System.currentTimeMillis() - launchedAt < 5000L) return

        val client = activeAdbClient ?: return
        scope.launch {
            val focusedOnPhysicalPhone = withContext(Dispatchers.IO) {
                DeviceInspector.isPackageFocusedOnPrimaryDisplay(client, packageName)
            }
            if (!focusedOnPhysicalPhone) return@launch

            val stillOpen = openWindows[packageName]?.get() ?: return@launch
            if (stillOpen.isFinishing || stillOpen.isDestroyed) return@launch
            val appTitle = _state.value.installedApps.firstOrNull { it.packageName == packageName }?.name
                ?: packageName
            DiagnosticLogBuffer.i(TAG, "Relevo con el móvil confirmado en Display #0 para $packageName")
            stillOpen.closeDueToMobileHandoff(appTitle)
            showToast(currentStrings().handoffClosed(appTitle))
        }
    }

    fun currentStrings(): AppStrings = stringsForCode(AppLanguage.AUTO.code)

    private fun hostDisplayName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotBlank() && !model.equals("unknown", ignoreCase = true)) {
            model.take(28)
        } else {
            "FoldLink"
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            try {
                Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
            }
        }
    }

    // ---- Auto-Reconnect & Network Monitoring ----

    private fun registerNetworkCallback() {
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    activeWifiNetworks.add(network)
                    try {
                        val lp = cm.getLinkProperties(network)
                        if (lp != null) {
                            networkLinkAddresses[network] = lp.linkAddresses
                                .filter { it.address is java.net.Inet4Address }
                                .map { it.address?.hostAddress ?: it.toString() }
                                .sorted()
                        }
                    } catch (_: Exception) {
                    }
                    scope.launch {
                        backoffTracker.resetTransientBackoffs()
                        scheduleNetworkRecovery()
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (network !in activeWifiNetworks) return
                    val newAddrs = linkProperties.linkAddresses
                        .filter { it.address is java.net.Inet4Address }
                        .map { it.address?.hostAddress ?: it.toString() }
                        .sorted()
                    val prevAddrs = networkLinkAddresses.put(network, newAddrs)
                    if (prevAddrs != null && prevAddrs != newAddrs) {
                        scope.launch {
                            scheduleNetworkRecovery()
                        }
                    }
                }

                override fun onLost(network: Network) {
                    activeWifiNetworks.remove(network)
                    networkLinkAddresses.remove(network)
                    scope.launch {
                        if (activeWifiNetworks.isEmpty()) {
                            networkRestartJob?.cancel()
                            DiagnosticLogBuffer.i(TAG, "Wi-Fi/Ethernet perdido -> limpiando descubrimiento mDNS")
                            discoveryManager.stopMdnsDiscovery()
                            backoffTracker.resetTransientBackoffs()
                            val client = activeAdbClient
                            if (client != null &&
                                client.transportType != AdbTransportType.USB &&
                                _state.value.connectionStatus == ConnectionStatus.CONNECTED &&
                                !userRequestedDisconnect
                            ) {
                                if (!probeAdbClientAlive(client, 1_500L)) {
                                    handleUnexpectedConnectionLoss(client, "Wi-Fi/Ethernet lost")
                                }
                            }
                        }
                    }
                }
            })
        } catch (e: Exception) {
            DiagnosticLogBuffer.w(TAG, "NetworkCallback unavailable: ${e.message}")
        }
    }

    private fun scheduleNetworkRecovery() {
        networkRestartJob?.cancel()
        networkRestartJob = scope.launch {
            delay(300L)
            discoveryManager.startMdnsDiscovery()
            if (!userRequestedDisconnect && _state.value.settings.autoConnectKnownDevices) {
                when (_state.value.connectionStatus) {
                    ConnectionStatus.CONNECTED -> {
                        val client = activeAdbClient
                        if (client != null && client.transportType != AdbTransportType.USB) {
                            if (!probeAdbClientAlive(client, 4_000L)) {
                                delay(400L)
                                if (!client.isConnected || !probeAdbClientAlive(client, 2_500L)) {
                                    handleUnexpectedConnectionLoss(client, "Network changed and ADB unreachable")
                                }
                            }
                        }
                    }
                    ConnectionStatus.RECONNECTING -> {
                        if (reconnectJob?.isActive != true) {
                            triggerAutoReconnect()
                        }
                    }
                    ConnectionStatus.DISCONNECTED -> {
                        if (lastConnectedHost != null || lastConnectedSerial != null) {
                            triggerAutoReconnect()
                        } else {
                            tryAutoReconnectIfConfigured()
                        }
                    }

                    else -> Unit
                }
            }
        }
    }

    private fun attemptAutoConnectFromMdns(wifiList: List<DiscoveredWifiDevice>) {
        if (userRequestedDisconnect) return
        if (!_state.value.settings.autoConnectKnownDevices) return
        if (wifiList.isEmpty()) return

        val status = _state.value.connectionStatus
        val canPreemptStaleFallback = status == ConnectionStatus.CONNECTING && activeConnectIsMdnsFallback
        if (status != ConnectionStatus.DISCONNECTED && !canPreemptStaleFallback) return
        if (!canPreemptStaleFallback &&
            (autoConnectJob?.isActive == true || reconnectJob?.isActive == true || activeConnectJob?.isActive == true || connectMutex.isLocked)
        ) {
            return
        }

        val savedEndpoints = discoveryManager.savedDevices.value
        val companionDevices = discoveryManager.companionDevices.value
        val match = KnownDeviceMatcher.findBestCandidate(
            savedEndpoints = savedEndpoints,
            wifiConnectDevices = wifiList,
            companionDevices = companionDevices,
            autoConnectKnownDevices = true,
            preferredSavedId = lastConnectedSerial,
            preferredHost = lastConnectedHost
        ) { saved, dev ->
            backoffTracker.canAttempt(saved.id, dev.port)
        }
        if (canPreemptStaleFallback) {
            if (match != null && match.port != activeConnectTargetPort) {
                DiagnosticLogBuffer.i(TAG, "mDNS resolved ${match.host}:${match.port}; preempting stale fallback :$activeConnectTargetPort")
                mdnsRetryJob?.cancel()
                mdnsRetryJob = null
                connectWifiInternal(
                    host = match.host,
                    port = match.port,
                    silentFailure = true,
                    expectedSavedDevice = match.savedEndpoint,
                    matchedDiscovery = match.discoveredDevice,
                    backoffCandidateKey = match.savedEndpoint.id
                )
            }
            return
        }
        if (match == null) {
            val gated = KnownDeviceMatcher.findBestCandidate(
                savedEndpoints = savedEndpoints,
                wifiConnectDevices = wifiList,
                companionDevices = companionDevices,
                autoConnectKnownDevices = true,
                preferredSavedId = lastConnectedSerial,
                preferredHost = lastConnectedHost
            )
            if (gated != null) {
                val nowMs = System.currentTimeMillis()
                val retryAt = backoffTracker.nextAllowedAtMs(gated.savedEndpoint.id, gated.port, nowMs)
                if (retryAt != null && retryAt > nowMs) {
                    mdnsRetryJob?.cancel()
                    mdnsRetryJob = scope.launch {
                        delay((retryAt - nowMs).coerceAtLeast(250L))
                        attemptAutoConnectFromMdns(discoveryManager.wifiConnectDevices.value)
                    }
                }
            }
            return
        }
        mdnsRetryJob?.cancel()
        mdnsRetryJob = null

        connectWifiInternal(
            host = match.host,
            port = match.port,
            silentFailure = true,
            expectedSavedDevice = match.savedEndpoint,
            matchedDiscovery = match.discoveredDevice,
            backoffCandidateKey = match.savedEndpoint.id
        )
    }

    private fun triggerAutoReconnect() {
        if (userRequestedDisconnect) return
        if (!_state.value.settings.autoConnectKnownDevices) return
        if (reconnectJob?.isActive == true) return

        val eligibleSaved = discoveryManager.savedDevices.value.filter { it.autoConnect }
        val preferredSaved = eligibleSaved.firstOrNull {
            (lastConnectedSerial != null && it.id == lastConnectedSerial) ||
                (lastConnectedHost != null && it.host == lastConnectedHost)
        } ?: eligibleSaved.firstOrNull()
        val fallbackHost = preferredSaved?.host ?: lastConnectedHost
        val fallbackPort = when {
            preferredSaved != null && preferredSaved.host == fallbackHost && preferredSaved.port in 1..65535 ->
                preferredSaved.port
            lastConnectedPort in 1..65535 -> lastConnectedPort
            else -> 0
        }
        if (preferredSaved == null && (fallbackHost.isNullOrBlank() || fallbackPort !in 1..65535)) {
            reconnectJob = scope.launch {
                connectMutex.withLock {
                    disconnectInternal(keepConnectingBanner = false, keepWindows = false)
                }
                if (!userRequestedDisconnect) {
                    _state.update {
                        it.copy(
                            connectionStatus = ConnectionStatus.DISCONNECTED,
                            statusMessage = null,
                            errorMessage = currentStrings().reconnectFailed
                        )
                    }
                }
            }
            return
        }

        reconnectJob = scope.launch {
            connectMutex.withLock {
                disconnectInternal(keepConnectingBanner = true, keepWindows = true)
            }
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.RECONNECTING,
                    statusMessage = currentStrings().reconnectingAutoShort
                )
            }
            if (discoveryManager.wifiConnectDevices.value.isEmpty()) {
                discoveryManager.startMdnsDiscovery()
            }

            for (attempt in 1..6) {
                if (userRequestedDisconnect || _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                    return@launch
                }
                delay(if (attempt == 1) 1200L else 2500L)
                if (userRequestedDisconnect || _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                    return@launch
                }

                val mdnsMatch = KnownDeviceMatcher.findBestCandidate(
                    savedEndpoints = discoveryManager.savedDevices.value,
                    wifiConnectDevices = discoveryManager.wifiConnectDevices.value,
                    companionDevices = discoveryManager.companionDevices.value,
                    autoConnectKnownDevices = _state.value.settings.autoConnectKnownDevices,
                    preferredSavedId = lastConnectedSerial,
                    preferredHost = lastConnectedHost
                ) { saved, dev ->
                    backoffTracker.canAttempt(saved.id, dev.port)
                }

                val host: String
                val port: Int
                val expectedSaved: SavedWifiEndpoint?
                val matchedDisc: DiscoveredWifiDevice?
                val backoffKey: String
                if (mdnsMatch != null) {
                    host = mdnsMatch.host
                    port = mdnsMatch.port
                    expectedSaved = mdnsMatch.savedEndpoint
                    matchedDisc = mdnsMatch.discoveredDevice
                    backoffKey = mdnsMatch.savedEndpoint.id
                } else if (preferredSaved != null &&
                    preferredSaved.port in 1..65535 &&
                    backoffTracker.canAttempt(preferredSaved.id, preferredSaved.port)
                ) {
                    host = preferredSaved.host
                    port = preferredSaved.port
                    expectedSaved = preferredSaved
                    matchedDisc = null
                    backoffKey = preferredSaved.id
                } else if (preferredSaved == null &&
                    !fallbackHost.isNullOrBlank() &&
                    fallbackPort in 1..65535 &&
                    backoffTracker.canAttempt(fallbackHost, fallbackPort)
                ) {
                    host = fallbackHost
                    port = fallbackPort
                    expectedSaved = null
                    matchedDisc = null
                    backoffKey = fallbackHost
                } else {
                    continue
                }

                DiagnosticLogBuffer.i(TAG, "Intento de reconexión #$attempt -> $host:$port")
                val ok = connectInternal(
                    progressMessage = currentStrings().reconnectingTo(host, port, attempt),
                    silentFailure = true,
                    preserveWindows = true,
                    expectedSavedDevice = expectedSaved,
                    matchedDiscovery = matchedDisc,
                    backoffCandidateKey = backoffKey,
                    backoffPort = port
                ) {
                    WifiAdbClient.connect(keyManager, host, port) { closer ->
                        pendingConnectCloser = closer
                    }
                }
                if (ok) {
                    return@launch
                }
            }

            connectMutex.withLock {
                disconnectInternal(keepConnectingBanner = false, keepWindows = false)
            }
            if (!userRequestedDisconnect) {
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.DISCONNECTED,
                        statusMessage = null,
                        errorMessage = currentStrings().reconnectFailed
                    )
                }
                if (_state.value.settings.autoConnectKnownDevices) {
                    mdnsRetryJob?.cancel()
                    mdnsRetryJob = scope.launch {
                        delay(15_000L)
                        if (!userRequestedDisconnect &&
                            _state.value.connectionStatus == ConnectionStatus.DISCONNECTED &&
                            activeWifiNetworks.isNotEmpty()
                        ) {
                            backoffTracker.resetTransientBackoffs()
                            discoveryManager.startMdnsDiscovery()
                            tryAutoReconnectIfConfigured()
                        }
                    }
                }
            }
        }
    }

    fun tryAutoReconnectIfConfigured() {
        if (userRequestedDisconnect) return
        if (!_state.value.settings.autoConnectKnownDevices) return
        if (_state.value.connectionStatus != ConnectionStatus.DISCONNECTED) return
        if (autoConnectJob?.isActive == true || reconnectJob?.isActive == true || connectMutex.isLocked) return

        autoConnectJob = scope.launch {
            discoveryManager.refreshUsbDevices()

            var waitedMs = 0L
            while (discoveryManager.wifiConnectDevices.value.isEmpty() && waitedMs < 1_800L) {
                delay(300L)
                waitedMs += 300L
            }
            if (userRequestedDisconnect ||
                !_state.value.settings.autoConnectKnownDevices ||
                _state.value.connectionStatus != ConnectionStatus.DISCONNECTED ||
                reconnectJob?.isActive == true
            ) {
                return@launch
            }

            val mdnsMatch = KnownDeviceMatcher.findBestCandidate(
                savedEndpoints = discoveryManager.savedDevices.value,
                wifiConnectDevices = discoveryManager.wifiConnectDevices.value,
                companionDevices = discoveryManager.companionDevices.value,
                autoConnectKnownDevices = true,
                preferredSavedId = lastConnectedSerial,
                preferredHost = lastConnectedHost
            ) { saved, dev ->
                backoffTracker.canAttempt(saved.id, dev.port)
            }
            if (mdnsMatch != null) {
                connectWifiInternal(
                    host = mdnsMatch.host,
                    port = mdnsMatch.port,
                    silentFailure = true,
                    expectedSavedDevice = mdnsMatch.savedEndpoint,
                    matchedDiscovery = mdnsMatch.discoveredDevice,
                    backoffCandidateKey = mdnsMatch.savedEndpoint.id
                )
                return@launch
            }

            val permittedUsb = discoveryManager.usbDevices.value.firstOrNull { it.hasPermission }
            if (permittedUsb != null) {
                connectUsbDevice(permittedUsb.device)
                return@launch
            }

            val last = discoveryManager.savedDevices.value.firstOrNull {
                it.autoConnect && it.port in 1..65535 && backoffTracker.canAttempt(it.id, it.port)
            }
            if (last != null) {
                connectWifiInternal(
                    host = last.host,
                    port = last.port,
                    silentFailure = true,
                    expectedSavedDevice = last,
                    matchedDiscovery = null,
                    backoffCandidateKey = last.id
                )
            }
        }
    }

    fun clearBanners() {
        _state.update { it.copy(errorMessage = null, statusMessage = null, pairingMessage = null) }
    }

    fun refreshDiscovery() {
        backoffTracker.resetAll()
        discoveryManager.refreshUsbDevices()
        discoveryManager.startMdnsDiscovery()
        onHostAppResumed()
    }

    fun onHostAppResumed() {
        val status = _state.value.connectionStatus
        when (status) {
            ConnectionStatus.CONNECTED -> {
                val client = activeAdbClient ?: return
                scope.launch {
                    if (!probeAdbClientAlive(client, 4_000L) && !userRequestedDisconnect) {
                        delay(400L)
                        if ((!client.isConnected || !probeAdbClientAlive(client, 2_500L)) && !userRequestedDisconnect) {
                            handleUnexpectedConnectionLoss(client, "Host resumed with stale ADB connection")
                        }
                    }
                }
            }
            ConnectionStatus.CONNECTING -> {
                if (activeConnectJob?.isActive != true && !connectMutex.isLocked) {
                    _state.update { it.copy(connectionStatus = ConnectionStatus.DISCONNECTED, statusMessage = null) }
                    if (!userRequestedDisconnect && _state.value.settings.autoConnectKnownDevices) {
                        discoveryManager.startMdnsDiscovery()
                        tryAutoReconnectIfConfigured()
                    }
                }
            }
            ConnectionStatus.RECONNECTING -> {
                if (!userRequestedDisconnect && reconnectJob?.isActive != true) {
                    triggerAutoReconnect()
                }
            }
            ConnectionStatus.DISCONNECTED -> {
                if (!userRequestedDisconnect && _state.value.settings.autoConnectKnownDevices) {
                    backoffTracker.resetTransientBackoffs()
                    discoveryManager.startMdnsDiscovery()
                    tryAutoReconnectIfConfigured()
                }
            }
            else -> Unit
        }
    }

    private fun abortPendingConnect() {
        val closer = pendingConnectCloser
        pendingConnectCloser = null
        if (closer != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    closer.close()
                } catch (_: Exception) {
                }
            }
        }
        activeConnectJob?.cancel()
        activeConnectJob = null
    }

    fun connectUsbDevice(usbDevice: UsbDevice) {
        userRequestedDisconnect = false
        autoConnectJob?.cancel()
        reconnectJob?.cancel()
        abortPendingConnect()
        discoveryManager.requestUsbPermission(usbDevice) { grantedDevice ->
            activeConnectJob = scope.launch {
                connectInternal(currentStrings().connectingUsb, silentFailure = false, preserveWindows = false) {
                    UsbAdbClient.connect(discoveryManager.getUsbManager(), grantedDevice, keyManager)
                }
            }
        }
    }

    fun connectWifi(host: String, port: Int, silentFailure: Boolean = false) {
        val cleanHost = host.trim()
        if (!silentFailure) {
            backoffTracker.resetCandidate(cleanHost)
            discoveryManager.savedDevices.value
                .filter { it.host == cleanHost }
                .forEach { backoffTracker.resetCandidate(it.id) }
        }
        val matchedDisc = discoveryManager.wifiConnectDevices.value.firstOrNull {
            it.host == cleanHost && it.port == port
        }
        val expectedSaved = discoveryManager.savedDevices.value.firstOrNull {
            it.host == cleanHost && it.port == port
        } ?: matchedDisc?.let { disc ->
            val advSerial = KnownDeviceMatcher.extractAdbSerialFromServiceName(disc.serviceName)
            discoveryManager.savedDevices.value.firstOrNull { saved ->
                (!saved.adbServiceName.isNullOrBlank() && saved.adbServiceName == disc.serviceName) ||
                    (advSerial != null && saved.id.equals(advSerial, ignoreCase = true)) ||
                    (!disc.companionDeviceId.isNullOrBlank() && saved.companionDeviceId == disc.companionDeviceId)
            }
        } ?: discoveryManager.savedDevices.value.firstOrNull { it.host == cleanHost }
        connectWifiInternal(
            host = cleanHost,
            port = port,
            silentFailure = silentFailure,
            expectedSavedDevice = expectedSaved,
            matchedDiscovery = matchedDisc,
            backoffCandidateKey = expectedSaved?.id ?: cleanHost
        )
    }

    private fun connectWifiInternal(
        host: String,
        port: Int,
        silentFailure: Boolean,
        expectedSavedDevice: SavedWifiEndpoint?,
        matchedDiscovery: DiscoveredWifiDevice?,
        backoffCandidateKey: String
    ) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank() || port !in 1..65535) {
            if (!silentFailure) {
                _state.update { it.copy(errorMessage = currentStrings().enterValidIpPort) }
            }
            return
        }
        userRequestedDisconnect = false
        if (!silentFailure) {
            autoConnectJob?.cancel()
        }
        reconnectJob?.cancel()
        abortPendingConnect()
        activeConnectIsMdnsFallback = matchedDiscovery == null && expectedSavedDevice != null
        activeConnectTargetPort = port
        activeConnectJob = scope.launch {
            connectInternal(
                progressMessage = "${currentStrings().connectingToPrefix} $cleanHost:$port...",
                silentFailure = silentFailure,
                preserveWindows = false,
                expectedSavedDevice = expectedSavedDevice,
                matchedDiscovery = matchedDiscovery,
                backoffCandidateKey = backoffCandidateKey,
                backoffPort = port
            ) {
                WifiAdbClient.connect(keyManager, cleanHost, port) { closer ->
                    pendingConnectCloser = closer
                }
            }
        }
    }

    fun pairWifiDevice(host: String, port: Int, pairingCode: String) {
        val cleanHost = host.trim()
        val cleanCode = pairingCode.filter { it.isDigit() }
        val s = currentStrings()
        if (cleanHost.isBlank() || port !in 1..65535 || cleanCode.length != 6) {
            _state.update { it.copy(errorMessage = s.checkIpPortCode) }
            return
        }
        scope.launch {
            _state.update {
                it.copy(
                    isPairingInProgress = true,
                    errorMessage = null,
                    pairingMessage = "${s.pairingWithPrefix} $cleanHost:$port..."
                )
            }
            val res = withContext(Dispatchers.IO) {
                runCatching { WifiAdbClient.pair(keyManager, cleanHost, port, cleanCode) }
            }
            res.onSuccess { ok ->
                val cur = currentStrings()
                if (ok) {
                    backoffTracker.resetAll()
                    _state.update {
                        it.copy(
                            isPairingInProgress = false,
                            pairingMessage = cur.pairedSuccess
                        )
                    }
                    discoveryManager.startMdnsDiscovery()
                } else {
                    _state.update {
                        it.copy(
                            isPairingInProgress = false,
                            errorMessage = cur.pairingCodeRejected
                        )
                    }
                }
            }.onFailure { err ->
                val cur = currentStrings()
                _state.update {
                    it.copy(
                        isPairingInProgress = false,
                        errorMessage = "${cur.pairingErrorPrefix} ${err.message}"
                    )
                }
            }
        }
    }

    fun switchCurrentUsbToWifi() {
        val client = activeAdbClient ?: return
        val profile = _state.value.deviceProfile ?: return
        if (client.transportType != AdbTransportType.USB) return

        scope.launch {
            _state.update { it.copy(statusMessage = currentStrings().enablingWifiAdb) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    client.enableTcpIp(5555)
                    profile.ipAddress
                        ?: client.shell("ip -f inet addr show wlan0 2>/dev/null | awk '/inet / {print \$2}' | cut -d/ -f1 | head -n 1")
                            .trim()
                }
            }
            result.onSuccess { ip ->
                if (ip.isNotBlank() && ip.contains('.')) {
                    delay(1200)
                    connectWifi(ip, 5555)
                } else {
                    _state.update {
                        it.copy(errorMessage = currentStrings().wifiIpNotDetected)
                    }
                }
            }.onFailure { err ->
                _state.update { it.copy(errorMessage = "${currentStrings().switchToWifiFailedPrefix} ${err.message}") }
            }
        }
    }

    fun removeSavedEndpoint(endpoint: SavedWifiEndpoint) {
        backoffTracker.resetCandidate(endpoint.id)
        discoveryManager.removeSavedEndpoint(endpoint)
    }

    fun setSavedDeviceAutoConnect(id: String, enabled: Boolean) {
        discoveryManager.setSavedDeviceAutoConnect(id, enabled)
        if (enabled && !userRequestedDisconnect && _state.value.settings.autoConnectKnownDevices) {
            tryAutoReconnectIfConfigured()
        }
    }

    private suspend fun connectInternal(
        progressMessage: String,
        silentFailure: Boolean,
        preserveWindows: Boolean,
        expectedSavedDevice: SavedWifiEndpoint? = null,
        matchedDiscovery: DiscoveredWifiDevice? = null,
        backoffCandidateKey: String? = null,
        backoffPort: Int = 0,
        connector: () -> AdbClient
    ): Boolean {
        val attemptId = connectAttemptSeq.incrementAndGet()
        val canProceed = connectMutex.withLock {
            if (userRequestedDisconnect || connectAttemptSeq.get() != attemptId) return@withLock false

            if (!preserveWindows) {
                disconnectInternal(keepConnectingBanner = true, keepWindows = false)
            }
            _state.update {
                it.copy(
                    connectionStatus = if (preserveWindows) ConnectionStatus.RECONNECTING else ConnectionStatus.CONNECTING,
                    statusMessage = progressMessage,
                    errorMessage = null
                )
            }
            true
        }
        if (!canProceed) return false

        var completedNormally = false
        try {
            val deferred = scope.async(Dispatchers.IO) {
                runCatching {
                    val client = connector()
                    pendingConnectCloser = client
                    val profile = DeviceInspector.inspect(client)
                    val displays = DeviceInspector.listDisplays(client)
                    Triple(client, profile, displays)
                }
            }
            val result = try {
                withTimeout(15_000L) {
                    deferred.await()
                }
            } catch (t: Throwable) {
                val closer = pendingConnectCloser
                pendingConnectCloser = null
                if (closer != null) {
                    scope.launch(Dispatchers.IO) {
                        try {
                            closer.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                if (t is TimeoutCancellationException) {
                    Result.failure(IOException("ADB connection timed out"))
                } else {
                    throw t
                }
            } finally {
                pendingConnectCloser = null
            }

            completedNormally = true
            return connectMutex.withLock {
            result.fold(
                onSuccess = { (client, profile, displays) ->
                    if (userRequestedDisconnect || connectAttemptSeq.get() != attemptId || !currentCoroutineContext().isActive) {
                        withContext(Dispatchers.IO) {
                            try {
                                client.close()
                            } catch (_: Exception) {
                            }
                        }
                        return@fold false
                    }

                // Verify serial when connecting to an identified saved device
                val expectedSerial = expectedSavedDevice
                    ?.takeIf { SavedWifiEndpoint.isRealSerial(it.id, it.host, it.port) }
                    ?.id
                if (expectedSerial != null) {
                    val actualSerial = profile.serial.trim()
                    val actualIsRealSerial = actualSerial.isNotBlank() &&
                        actualSerial != client.endpointLabel &&
                        !actualSerial.contains(':')
                    if (actualIsRealSerial && !actualSerial.equals(expectedSerial, ignoreCase = true)) {
                        DiagnosticLogBuffer.w(
                            TAG,
                            "Serial mismatch on ${client.endpointLabel}: expected=$expectedSerial actual=$actualSerial -> aborting"
                        )
                        withContext(Dispatchers.IO) {
                            try {
                                client.close()
                            } catch (_: Exception) {
                            }
                        }
                        if (backoffCandidateKey != null && backoffPort in 1..65535) {
                            backoffTracker.recordFailure(backoffCandidateKey, backoffPort, pairingRequired = false)
                        }
                        if (!preserveWindows) {
                            _state.update {
                                it.copy(
                                    connectionStatus = ConnectionStatus.DISCONNECTED,
                                    statusMessage = null,
                                    errorMessage = if (silentFailure) null else currentStrings().couldNotConnect
                                )
                            }
                        }
                        return@fold false
                    }
                }

                // Close any superseded client when preserving windows across reconnect
                val supersededClient = activeAdbClient
                if (supersededClient != null && supersededClient !== client) {
                    postureAndHealthJob?.cancel()
                    postureAndHealthJob = null
                    audioBridge.stop()
                    companionClient.disconnect()
                    withContext(Dispatchers.IO) {
                        try {
                            supersededClient.close()
                        } catch (_: Exception) {
                        }
                    }
                }

                activeAdbClient = client
                if (backoffCandidateKey != null) {
                    backoffTracker.recordSuccess(backoffCandidateKey)
                }
                backoffTracker.recordSuccess(profile.serial)
                DiagnosticLogBuffer.i(
                    TAG,
                    "Connected: ${profile.displayTitle} Android ${profile.androidRelease} (SDK ${profile.sdkInt}, OneUI=${profile.oneUiVersion ?: "-"}) phys=${profile.physicalWidth}x${profile.physicalHeight}@${profile.physicalDensity}dpi"
                )

                val currentSettings = _state.value.settings
                val tuned = if (profile.isZFold8 &&
                    client.transportType == AdbTransportType.USB &&
                    !settingsPrefs.contains("max_fps")
                ) {
                    currentSettings.copy(maxFps = 120, bitRateMbps = 16)
                } else {
                    currentSettings
                }

                lastConnectedSerial = profile.serial
                var connectedHost: String? = null
                var companionDidHint: String? = expectedSavedDevice?.companionDeviceId
                if (client.transportType != AdbTransportType.USB) {
                    val hostPort = KnownDeviceMatcher.parseHostPort(client.endpointLabel)
                    if (hostPort != null) {
                        val (host, port) = hostPort
                        connectedHost = host
                        lastConnectedHost = host
                        lastConnectedPort = port
                        backoffTracker.recordSuccess(host)
                        val resolvedServiceName = matchedDiscovery?.serviceName
                            ?: discoveryManager.wifiConnectDevices.value
                                .firstOrNull { it.host == host && it.port == port }
                                ?.serviceName
                        companionDidHint = discoveryManager.companionDevices.value
                            .firstOrNull { it.host == host }
                            ?.companionDeviceId
                            ?: companionDidHint
                        discoveryManager.saveWifiEndpoint(
                            name = profile.displayTitle,
                            host = host,
                            port = port,
                            isFold8 = profile.isZFold8,
                            id = profile.serial,
                            adbServiceName = resolvedServiceName,
                            companionDeviceId = companionDidHint
                        )
                    }
                } else if (!profile.ipAddress.isNullOrBlank()) {
                    lastConnectedHost = profile.ipAddress
                    connectedHost = profile.ipAddress
                }

                val cachedApps = withContext(Dispatchers.IO) {
                    appRepository.loadCachedApps(profile.serial)
                }
                val recents = appRepository.loadRecentPackages(profile.serial)

                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.CONNECTED,
                        deviceProfile = profile,
                        settings = tuned,
                        installedApps = cachedApps,
                        recentPackages = recents,
                        remoteDisplays = displays,
                        statusMessage = null,
                        errorMessage = null
                    )
                }

                pruneDeadWindows()
                if (openWindows.isNotEmpty()) {
                    DiagnosticLogBuffer.i(TAG, "Conexión restaurada -> reanudando ${openWindows.size} ventana(s)")
                    openWindows.values.forEach { ref ->
                        ref.get()?.onConnectionRestored()
                    }
                }

                // Start persistent background audio bridge (AAC 128k over Direct LAN TCP -> host speakers/BT)
                if (tuned.audioEnabled && profile.sdkInt >= 30) {
                    audioBridge.setMuted(userMutedAudio)
                    audioBridge.start(client, profile, useDirectLan = tuned.directLanTurbo)
                }

                // Grant permissions & background/battery exemptions to FoldLink Companion over ADB
                scope.launch(Dispatchers.IO) {
                    try {
                        client.shell(
                            "pm grant com.foldlink.companion android.permission.WRITE_SECURE_SETTINGS 2>/dev/null; " +
                                "dumpsys deviceidle whitelist +com.foldlink.companion 2>/dev/null; " +
                                "cmd appops set com.foldlink.companion RUN_ANY_IN_BACKGROUND allow 2>/dev/null; " +
                                "cmd appops set com.foldlink.companion RUN_IN_BACKGROUND allow 2>/dev/null; " +
                                "cmd appops set com.foldlink.companion ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null; " +
                                "if cmd notification allow_listener com.foldlink.companion/com.foldlink.companion.FoldLinkNotificationListener 2>/dev/null; then true; else " +
                                "CUR=\$(settings get secure enabled_notification_listeners 2>/dev/null); " +
                                "COMP=\"com.foldlink.companion/com.foldlink.companion.FoldLinkNotificationListener\"; " +
                                "case \"\$CUR\" in *\"\$COMP\"*) ;; \"\"|\"null\") settings put secure enabled_notification_listeners \"\$COMP\" 2>/dev/null ;; *) settings put secure enabled_notification_listeners \"\$CUR:\$COMP\" 2>/dev/null ;; esac; fi; " +
                                "true"
                        )
                        delay(500)
                        if (companionClient.isConnected.value && !_state.value.notifAccessState.listenerGranted) {
                            companionClient.sendNotifSyncRequest()
                        }
                    } catch (_: Exception) {
                    }
                }

                // Connect Companion bridge on the phone's Wi-Fi IP or correlated companion mDNS entry (never an unknown device)
                val correlatedCompanionHost = discoveryManager.companionDevices.value.firstOrNull { comp ->
                    (profile.ipAddress != null && comp.host == profile.ipAddress) ||
                        (connectedHost != null && comp.host == connectedHost) ||
                        (companionDidHint != null && comp.companionDeviceId == companionDidHint)
                }?.host
                val companionHost = connectedHost ?: profile.ipAddress ?: correlatedCompanionHost
                if (!companionHost.isNullOrBlank()) {
                    companionClient.connect(companionHost, CompanionClient.DEFAULT_PORT)
                }

                startPostureAndHealthMonitoring(profile)
                refreshApps(forceRefreshIcons = false)
                true
            },
            onFailure = { err ->
                DiagnosticLogBuffer.w(TAG, "ADB connect failed: ${err.message}")
                if (backoffCandidateKey != null && backoffPort in 1..65535) {
                    backoffTracker.recordFailure(
                        candidateKey = backoffCandidateKey,
                        port = backoffPort,
                        pairingRequired = err is AdbPairingRequiredException
                    )
                }
                val cur = currentStrings()
                val friendly = when {
                    silentFailure -> null
                    err is AdbPairingRequiredException -> cur.pairingRequiredError
                    else -> err.message ?: cur.couldNotConnect
                }
                if (!preserveWindows) {
                    _state.update {
                        it.copy(
                            connectionStatus = ConnectionStatus.DISCONNECTED,
                            statusMessage = null,
                            errorMessage = friendly
                        )
                    }
                }
                false
            }
        )
        }
        } finally {
            if (!completedNormally && !preserveWindows && connectAttemptSeq.get() == attemptId) {
                withContext(NonCancellable) {
                    if (_state.value.connectionStatus == ConnectionStatus.CONNECTING) {
                        _state.update {
                            it.copy(
                                connectionStatus = ConnectionStatus.DISCONNECTED,
                                statusMessage = null
                            )
                        }
                    }
                }
            }
            activeConnectIsMdnsFallback = false
            activeConnectTargetPort = 0
        }
    }

    fun disconnect() {
        userRequestedDisconnect = true
        connectAttemptSeq.incrementAndGet()
        autoConnectJob?.cancel()
        reconnectJob?.cancel()
        mdnsRetryJob?.cancel()
        abortPendingConnect()
        scope.launch {
            connectMutex.withLock {
                disconnectInternal(keepConnectingBanner = false, keepWindows = false)
            }
        }
    }

    private suspend fun disconnectInternal(keepConnectingBanner: Boolean, keepWindows: Boolean) {
        postureAndHealthJob?.cancel()
        postureAndHealthJob = null
        audioBridge.stop()

        val sessions = activeSessions.toList()
        activeSessions.clear()
        updateLowLatencyWifiLock()
        val oldClient = activeAdbClient
        activeAdbClient = null

        withContext(Dispatchers.IO) {
            sessions.forEach {
                try {
                    it.close()
                } catch (_: Exception) {
                }
            }
            try {
                oldClient?.close()
            } catch (_: Exception) {
            }
        }
        companionClient.disconnect()

        if (!keepWindows) {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    deviceProfile = null,
                    installedApps = emptyList(),
                    recentPackages = emptyList(),
                    activeCastWindowCount = 0,
                    audioStreaming = false,
                    callStatus = CallStatus(),
                    statusMessage = if (keepConnectingBanner) it.statusMessage else null
                )
            }
        }
    }

    fun refreshApps(forceRefreshIcons: Boolean = false) {
        val client = activeAdbClient ?: return
        val serial = _state.value.deviceProfile?.serial ?: return
        if (companionClient.isConnected.value) {
            companionClient.requestApps()
        }
        scope.launch {
            _state.update { it.copy(isLoadingApps = it.installedApps.isEmpty()) }
            val apps = withContext(Dispatchers.IO) {
                appRepository.fetchInstalledApps(client, serial, forceRefreshIcons)
            }
            if (apps.isNotEmpty()) {
                _state.update { curr ->
                    val currWithIcons = curr.installedApps.count { it.iconPath != null }
                    val newWithIcons = apps.count { it.iconPath != null }
                    val chosen = if (currWithIcons > newWithIcons && !forceRefreshIcons) curr.installedApps else apps
                    curr.copy(
                        installedApps = chosen,
                        isLoadingApps = false,
                        catalogDiagnostic = appRepository.lastCatalogDiagnostic
                    )
                }
            } else {
                _state.update { it.copy(isLoadingApps = false) }
            }
        }
    }

    fun toggleFavoriteApp(packageName: String) {
        val serial = _state.value.deviceProfile?.serial ?: return
        val updatedPins = appRepository.togglePinned(serial, packageName)
        _state.update { curr ->
            curr.copy(
                installedApps = curr.installedApps.map { app ->
                    app.copy(isPinned = app.packageName in updatedPins)
                }
            )
        }
    }

    fun loadAppIconBitmap(iconPath: String?): Bitmap? = appRepository.loadIconBitmap(iconPath)

    // ---- Phone Notification Sync Actions & Tap-to-Open ----

    fun loadNotifAppIconBitmap(packageName: String): Bitmap? {
        notificationSyncManager.loadAppIconBitmap(packageName)?.let { return it }
        val appIconPath = _state.value.installedApps.firstOrNull { it.packageName == packageName }?.iconPath
        return appRepository.loadIconBitmap(appIconPath)
    }

    fun onShadeNotifAction(key: String, actionIndex: Int, replyText: String?) {
        notificationSyncManager.triggerActionFromShade(key, actionIndex, replyText)
    }

    fun onShadeMediaControl(key: String, action: String, positionMs: Long? = null) {
        notificationSyncManager.triggerMediaControl(key, action, positionMs)
    }

    fun onShadeNotifDismissed(key: String) {
        notificationSyncManager.dismissFromShade(key)
    }

    fun onShadeNotifAppGroupDismissed(pkg: String) {
        notificationSyncManager.dismissAppGroupFromShade(pkg)
    }

    fun sendInAppNotifAction(key: String, actionIndex: Int, replyText: String? = null) {
        notificationSyncManager.triggerActionFromShade(key, actionIndex, replyText)
    }

    fun sendInAppMediaControl(key: String, action: String, positionMs: Long? = null) {
        notificationSyncManager.triggerMediaControl(key, action, positionMs)
    }

    fun onDestroy() {
        notificationSyncManager.onDestroy()
    }

    fun dismissInAppNotification(key: String) {
        notificationSyncManager.dismissFromInApp(key)
    }

    fun requestNotifSyncRefresh() {
        if (companionClient.isConnected.value) {
            companionClient.sendNotifSyncRequest()
        }
    }

    fun openNotificationInWindow(
        callerContext: Context,
        notifKey: String,
        packageName: String,
        appName: String? = null
    ) {
        val s = currentStrings()
        if (activeAdbClient == null) {
            showToast(s.connectPhoneFirst)
            if (callerContext !is MainActivity && callerContext !is CastWindowActivity) {
                runCatching {
                    callerContext.startActivity(
                        Intent(callerContext, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                    )
                }
            }
            return
        }

        pruneDeadWindows()

        val existingAppWin = openWindows[packageName]?.get()
        if (existingAppWin != null && !existingAppWin.isFinishing && !existingAppWin.isDestroyed) {
            focusWindow(callerContext, packageName, existingAppWin)
            existingAppWin.enqueuePendingNotificationOpen(notifKey)
            return
        }

        val maxWin = _state.value.settings.maxSimultaneousWindows.coerceIn(1, 5)
        if (openWindows.size >= maxWin) {
            val fallbackWinKey = "mode:${DisplayMode.NATIVE_MIRROR.id}".takeIf { wk ->
                val w = openWindows[wk]?.get()
                w != null && !w.isFinishing && !w.isDestroyed
            }
            val fallbackWin = fallbackWinKey?.let { openWindows[it]?.get() }
            if (fallbackWin != null) {
                focusWindow(callerContext, fallbackWinKey, fallbackWin)
                fallbackWin.enqueuePendingNotificationOpen(notifKey)
                return
            }
            showToast(s.maxWindowsReached(maxWin))
            return
        }

        val matchingApp = _state.value.installedApps.firstOrNull { it.packageName == packageName }
        val resolvedTitle = matchingApp?.name ?: appName?.takeIf { it.isNotBlank() } ?: packageName
        val resolvedIconPath = matchingApp?.iconPath
            ?: notificationSyncManager.resolveAppIconFile(packageName)?.absolutePath
        val serial = _state.value.deviceProfile?.serial
        if (serial != null) {
            val nextRecents = appRepository.recordRecentApp(serial, packageName)
            _state.update { it.copy(recentPackages = nextRecents) }
        }
        openCastWindow(
            callerContext = callerContext,
            windowKey = packageName,
            title = resolvedTitle,
            mode = DisplayMode.FREEFORM_APP,
            packageName = packageName,
            iconPath = resolvedIconPath,
            pendingNotifKey = notifKey
        )
    }

    private fun focusWindow(callerContext: Context, windowKey: String, existingWindow: CastWindowActivity) {
        try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.moveTaskToFront(existingWindow.taskId, ActivityManager.MOVE_TASK_WITH_HOME)
        } catch (_: Exception) {
            val refocus = Intent(callerContext, CastWindowActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(CastWindowActivity.EXTRA_WINDOW_KEY, windowKey)
            }
            callerContext.startActivity(refocus)
        }
    }

    // ---- Pinnable Desktop Shortcuts ----

    fun pinAppShortcut(callerContext: Context, app: RemoteAppInfo) {
        val s = currentStrings()
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(callerContext)) {
            showToast(s.shortcutNotSupported)
            return
        }
        val intent = Intent(callerContext, MainActivity::class.java).apply {
            action = MainActivity.ACTION_LAUNCH_SHORTCUT
            putExtra(CastWindowActivity.EXTRA_PACKAGE_NAME, app.packageName)
            putExtra(CastWindowActivity.EXTRA_TITLE, app.name)
            putExtra(CastWindowActivity.EXTRA_ICON_PATH, app.iconPath)
        }
        val bmp = loadAppIconBitmap(app.iconPath)
        val icon = if (bmp != null) {
            IconCompat.createWithBitmap(bmp)
        } else {
            IconCompat.createWithResource(callerContext, R.mipmap.ic_launcher)
        }
        val shortcut = ShortcutInfoCompat.Builder(callerContext, "foldlink_app_${app.packageName}")
            .setShortLabel(app.name.take(24))
            .setLongLabel("${app.name} (FoldLink)")
            .setIcon(icon)
            .setIntent(intent)
            .build()
        val ok = ShortcutManagerCompat.requestPinShortcut(callerContext, shortcut, null)
        if (ok) {
            showToast("${s.shortcutCreatedPrefix} ${app.name}")
        }
    }

    // ---- Independent Multi-Window Launcher ----

    fun launchAppInWindow(
        callerContext: Context,
        app: RemoteAppInfo,
        mode: DisplayMode? = null
    ) {
        val chosenMode = mode ?: DisplayMode.FREEFORM_APP
        val serial = _state.value.deviceProfile?.serial
        if (serial != null) {
            val nextRecents = appRepository.recordRecentApp(serial, app.packageName)
            _state.update { it.copy(recentPackages = nextRecents) }
        }
        openCastWindow(
            callerContext = callerContext,
            windowKey = app.packageName,
            title = app.name,
            mode = chosenMode,
            packageName = app.packageName,
            iconPath = app.iconPath
        )
    }

    fun launchScreenModeInWindow(callerContext: Context, mode: DisplayMode) {
        val profile = _state.value.deviceProfile
        val deviceName = profile?.displayTitle ?: "Android"
        val s = currentStrings()
        val title = when (mode) {
            DisplayMode.FREEFORM_APP -> "${s.tabApps} — $deviceName"
            DisplayMode.NATIVE_MIRROR -> "${s.tabMirror} — $deviceName"
        }
        openCastWindow(
            callerContext = callerContext,
            windowKey = "mode:${mode.id}",
            title = title,
            mode = mode,
            packageName = null,
            iconPath = null
        )
    }

    private fun openCastWindow(
        callerContext: Context,
        windowKey: String,
        title: String,
        mode: DisplayMode,
        packageName: String?,
        iconPath: String?,
        pendingNotifKey: String? = null
    ) {
        val s = currentStrings()
        if (activeAdbClient == null) {
            _state.update { it.copy(errorMessage = s.connectPhoneFirst) }
            return
        }

        pruneDeadWindows()

        val existingWindow = openWindows[windowKey]?.get()
        if (existingWindow != null && !existingWindow.isFinishing && !existingWindow.isDestroyed) {
            DiagnosticLogBuffer.i(TAG, "Focusing already-open window: $windowKey")
            focusWindow(callerContext, windowKey, existingWindow)
            if (!pendingNotifKey.isNullOrBlank()) {
                existingWindow.enqueuePendingNotificationOpen(pendingNotifKey)
            }
            return
        }

        val maxWin = _state.value.settings.maxSimultaneousWindows.coerceIn(1, 5)
        if (openWindows.size >= maxWin) {
            _state.update {
                it.copy(errorMessage = s.maxWindowsReached(maxWin))
            }
            return
        }

        windowLaunchTimestamps[windowKey] = System.currentTimeMillis()
        if (!packageName.isNullOrBlank()) {
            windowLaunchTimestamps[packageName] = System.currentTimeMillis()
        }

        val intent = Intent(callerContext, CastWindowActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            )
            putExtra(CastWindowActivity.EXTRA_WINDOW_KEY, windowKey)
            putExtra(CastWindowActivity.EXTRA_TITLE, title)
            putExtra(CastWindowActivity.EXTRA_MODE_ID, mode.id)
            putExtra(CastWindowActivity.EXTRA_PACKAGE_NAME, packageName)
            putExtra(CastWindowActivity.EXTRA_ICON_PATH, iconPath)
            if (!pendingNotifKey.isNullOrBlank()) {
                putExtra(CastWindowActivity.EXTRA_PENDING_NOTIF_KEY, pendingNotifKey)
            }
        }

        val dm = callerContext.resources.displayMetrics
        val density = dm.density
        val profile = _state.value.deviceProfile
        val (wDp, hDp) = when (mode) {
            DisplayMode.FREEFORM_APP -> {
                if (profile?.foldPosture == FoldPosture.UNFOLDED) {
                    val h = 680
                    val ratio = (profile.unfoldedWidth.toFloat() / profile.unfoldedHeight.toFloat().coerceAtLeast(1f))
                        .coerceIn(1.0f, 1.5f)
                    val w = ((h - 40) * ratio).toInt().coerceIn(720, 1040)
                    w to h
                } else {
                    val h = 760
                    val ratio = if (profile != null && profile.foldedHeight > 0) {
                        minOf(profile.foldedWidth, profile.foldedHeight).toFloat() /
                            maxOf(profile.foldedWidth, profile.foldedHeight).toFloat()
                    } else {
                        1248f / 1972f
                    }
                    val w = ((h - 40) * ratio).toInt().coerceIn(380, 520)
                    w to h
                }
            }

            DisplayMode.NATIVE_MIRROR -> {
                val h = 760
                val ratio = if (profile != null && profile.physicalHeight > 0) {
                    profile.physicalWidth.toFloat() / profile.physicalHeight.toFloat()
                } else {
                    1248f / 1972f
                }
                val w = ((h - 40) * ratio).toInt().coerceIn(340, 960)
                w to h
            }
        }
        val wPx = (wDp * density).toInt()
        val hPx = (hDp * density).toInt()
        val offset = ((openWindows.size % 5) * (36 * density).toInt())
        val left = ((dm.widthPixels - wPx) / 2).coerceAtLeast(80) + offset
        val top = ((dm.heightPixels - hPx) / 2).coerceAtLeast(48) + offset

        try {
            val opts = ActivityOptions.makeBasic()
                .setLaunchBounds(Rect(left, top, left + wPx, top + hPx))
            callerContext.startActivity(intent, opts.toBundle())
        } catch (_: Exception) {
            callerContext.startActivity(intent)
        }
    }

    // ---- Clipboard & Settings ----

    fun pushClipboardToPhone(paste: Boolean = false) {
        val sent = clipboardSyncManager.pushCurrentHostClipboard(paste)
        if (!sent) {
            _state.update { it.copy(statusMessage = currentStrings().clipHostEmpty) }
        }
    }

    fun pullClipboardFromPhone() {
        activeSessions.firstOrNull()?.requestPhoneClipboard()
    }

    fun sendTextToPhoneClipboard(text: String, paste: Boolean) {
        clipboardSyncManager.pushTextToPhone(text, paste)
    }

    fun copyHistoryToHost(text: String) {
        clipboardSyncManager.writeHostClipboard(text)
    }

    fun copyDiagnosticsToClipboard(): String {
        val p = _state.value.deviceProfile
        val header = buildString {
            appendLine("=== FoldLink v${BuildConfig.VERSION_NAME} Diagnostics ===")
            appendLine("Device: ${p?.displayTitle ?: "Disconnected"} | Android ${p?.androidRelease ?: "-"} (SDK ${p?.sdkInt ?: "-"}) OneUI=${p?.oneUiVersion ?: "-"}")
            appendLine("Physical: ${p?.physicalWidth ?: 0}x${p?.physicalHeight ?: 0}@${p?.physicalDensity ?: 0}dpi | Folded=${p?.foldedWidth}x${p?.foldedHeight}/${p?.foldedDensity} | Unfolded=${p?.unfoldedWidth}x${p?.unfoldedHeight}/${p?.unfoldedDensity}")
            appendLine("Transport: ${p?.transportType ?: "-"} (${p?.endpointLabel ?: "-"}) | Companion=${_state.value.companionConnected} | Audio=${_state.value.audioStreaming}")
            appendLine("Catalog: ${_state.value.catalogDiagnostic} | ActiveWindows=${_state.value.activeCastWindowCount} | Lang=${_state.value.settings.languageCode}")
            appendLine("--- Logs ---")
            append(DiagnosticLogBuffer.formatReport())
        }
        clipboardSyncManager.writeHostClipboard(header)
        showToast(currentStrings().diagLogsCopied)
        return header
    }

    fun clearClipboardHistory() {
        clipboardSyncManager.clearHistory()
    }

    fun updateSettings(transform: (StreamSettings) -> StreamSettings) {
        val prev = _state.value.settings
        val next = transform(prev)
        clipboardSyncManager.autoSyncEnabled = next.autoSyncClipboard
        persistSettings(next)
        _state.update { it.copy(settings = next) }

        if (prev.audioEnabled != next.audioEnabled) {
            val client = activeAdbClient
            val profile = _state.value.deviceProfile
            if (next.audioEnabled && client != null && profile != null) {
                audioBridge.setMuted(userMutedAudio)
                audioBridge.start(client, profile, useDirectLan = next.directLanTurbo)
            } else if (!next.audioEnabled) {
                audioBridge.stop()
            }
        }

        if (prev.turnScreenOffOnApps != next.turnScreenOffOnApps ||
            prev.turnScreenOffOnMirror != next.turnScreenOffOnMirror
        ) {
            syncDisplayPowerAcrossSessions(next)
        }

        if (!prev.autoConnectKnownDevices &&
            next.autoConnectKnownDevices &&
            !userRequestedDisconnect &&
            _state.value.connectionStatus == ConnectionStatus.DISCONNECTED
        ) {
            tryAutoReconnectIfConfigured()
        }

        if (prev.syncNotifications != next.syncNotifications ||
            prev.syncNotificationsToSystemShade != next.syncNotificationsToSystemShade ||
            prev.excludeSensitiveApps != next.excludeSensitiveApps
        ) {
            notificationSyncManager.updateSyncSettings(
                enabled = next.syncNotifications,
                toSystemShade = next.syncNotificationsToSystemShade,
                excludeSensitiveApps = next.excludeSensitiveApps,
                pushToCompanion = companionClient.isConnected.value
            )
        }
    }

    private fun computeDesiredDisplayPower(settings: StreamSettings = _state.value.settings): Boolean {
        val sessions = activeSessions.toList()
        if (sessions.isEmpty()) return true
        val mirrorWantsOff = settings.turnScreenOffOnMirror && sessions.any { it.displayMode == DisplayMode.NATIVE_MIRROR }
        val appsWantOff = settings.turnScreenOffOnApps && sessions.any { it.displayMode != DisplayMode.NATIVE_MIRROR }
        return !(mirrorWantsOff || appsWantOff)
    }

    private fun syncDisplayPowerAcrossSessions(settings: StreamSettings = _state.value.settings) {
        val powerOn = computeDesiredDisplayPower(settings)
        activeSessions.forEach { s ->
            try {
                s.setDisplayPower(powerOn)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Ensures the physical phone is awake (or showing FoldLink Companion's OLED AOD clock screen).
     * Awaits hiding Cast AOD before NATIVE_MIRROR starts, while virtual displays stay non-blocking.
     */
    suspend fun preparePhoneForCastSession(mode: DisplayMode, windowTitle: String) {
        val client = activeAdbClient ?: return
        if (!client.isConnected) return
        if (mode == DisplayMode.NATIVE_MIRROR) {
            withContext(Dispatchers.IO) {
                try {
                    val power = client.shell("timeout 3 dumpsys power 2>/dev/null | grep -m1 'mWakefulness='")
                    if (power.contains("Asleep", ignoreCase = true) ||
                        power.contains("Dozing", ignoreCase = true)
                    ) {
                        client.shell("timeout 3 input keyevent KEYCODE_WAKEUP 2>/dev/null")
                    }
                } catch (_: Exception) {
                }
            }
            return
        }
        scope.launch(Dispatchers.IO) {
            if (!_state.value.settings.turnScreenOffOnApps) {
                try {
                    val power = client.shell("timeout 3 dumpsys power 2>/dev/null | grep -m1 'mWakefulness='")
                    if (power.contains("Asleep", ignoreCase = true) || power.contains("Dozing", ignoreCase = true)) {
                        client.shell("timeout 3 input keyevent KEYCODE_WAKEUP 2>/dev/null")
                        DiagnosticLogBuffer.i(TAG, "Phone woken via KEYCODE_WAKEUP for virtual session ($windowTitle)")
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun probeAdbClientAlive(client: AdbClient, timeoutMs: Long = 4_000L): Boolean {
        if (!client.isConnected) return false
        val deferred = scope.async(Dispatchers.IO) {
            client.shell("echo FOLDLINK_OK").contains("FOLDLINK_OK")
        }
        return try {
            withTimeout(timeoutMs) {
                deferred.await()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun handleUnexpectedConnectionLoss(deadClient: AdbClient?, reason: String) {
        if (userRequestedDisconnect) return
        if (deadClient != null && activeAdbClient != null && activeAdbClient !== deadClient) return
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        DiagnosticLogBuffer.w(TAG, "ADB connection lost ($reason) -> starting auto-reconnect")
        postureAndHealthJob?.cancel()
        postureAndHealthJob = null
        if (deadClient != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    deadClient.close()
                } catch (_: Exception) {
                }
            }
        }
        triggerAutoReconnect()
    }

    private fun startPostureAndHealthMonitoring(profile: DeviceProfile) {
        postureAndHealthJob?.cancel()
        postureAndHealthJob = scope.launch(Dispatchers.IO) {
            var consecutiveFailures = 0
            while (isActive) {
                delay(if (activeSessions.isNotEmpty()) 10_000L else 6_000L)
                val client = activeAdbClient ?: break
                try {
                    if (!client.isConnected) {
                        throw IOException("ADB client disconnected")
                    }
                    if (profile.isFoldable) {
                        val deferred = scope.async(Dispatchers.IO) {
                            DeviceInspector.queryFoldPostureAndDisplay(client, true)
                        }
                        val (posture, sizePair, density) = withTimeout(5_500L) {
                            deferred.await()
                        }
                        val (w, h) = sizePair
                        _state.update { s ->
                            val curr = s.deviceProfile ?: return@update s
                            var updated = curr
                            if (posture != FoldPosture.UNKNOWN && curr.foldPosture != posture) {
                                updated = updated.copy(foldPosture = posture)
                            }
                            if (w > 0 && h > 0 && density > 0) {
                                val ratio = minOf(w, h).toFloat() / maxOf(w, h).toFloat()
                                updated = if (posture == FoldPosture.UNFOLDED || ratio >= 0.72f) {
                                    updated.copy(
                                        physicalWidth = w,
                                        physicalHeight = h,
                                        physicalDensity = density,
                                        unfoldedWidth = maxOf(w, h),
                                        unfoldedHeight = minOf(w, h),
                                        unfoldedDensity = density
                                    )
                                } else {
                                    updated.copy(
                                        physicalWidth = w,
                                        physicalHeight = h,
                                        physicalDensity = density,
                                        foldedWidth = minOf(w, h),
                                        foldedHeight = maxOf(w, h),
                                        foldedDensity = density
                                    )
                                }
                            }
                            if (updated != curr) s.copy(deviceProfile = updated) else s
                        }
                    } else {
                        val deferred = scope.async(Dispatchers.IO) {
                            client.shell("echo FOLDLINK_OK")
                        }
                        val ping = withTimeout(5_500L) {
                            deferred.await()
                        }
                        if (!ping.contains("FOLDLINK_OK")) {
                            throw IOException("Empty ADB ping response")
                        }
                    }
                    consecutiveFailures = 0
                } catch (e: Exception) {
                    consecutiveFailures++
                    val companionDown = !companionClient.isConnected.value
                    if (!client.isConnected || consecutiveFailures >= 2 || (consecutiveFailures >= 1 && companionDown)) {
                        if (!userRequestedDisconnect && isActive) {
                            withContext(Dispatchers.Main) {
                                handleUnexpectedConnectionLoss(client, e.message ?: "Health check failed")
                            }
                            break
                        }
                    }
                }
            }
        }
    }

    private fun loadSettings(): StreamSettings {
        if (!settingsPrefs.getBoolean("v533_screen_off_migrated", false)) {
            settingsPrefs.edit()
                .putBoolean("screen_off_mirror", true)
                .putBoolean("screen_off_apps", true)
                .putBoolean("v533_screen_off_migrated", true)
                .remove("cast_aod_phone")
                .commit()
        }
        val codecName = settingsPrefs.getString("codec", VideoCodecPreference.H264.name)
        val codec = VideoCodecPreference.entries.firstOrNull { it.name == codecName }
            ?: VideoCodecPreference.H264
        val langCode = settingsPrefs.getString("app_language", AppLanguage.AUTO.code) ?: AppLanguage.AUTO.code
        return StreamSettings(
            codec = codec,
            maxFps = settingsPrefs.getInt("max_fps", 60),
            bitRateMbps = settingsPrefs.getInt("bitrate_mbps", 8),
            audioEnabled = settingsPrefs.getBoolean("audio_enabled", true),
            turnScreenOffOnMirror = settingsPrefs.getBoolean("screen_off_mirror", true),
            turnScreenOffOnApps = settingsPrefs.getBoolean("screen_off_apps", true),
            stayAwake = settingsPrefs.getBoolean("stay_awake", true),
            autoSyncClipboard = settingsPrefs.getBoolean("auto_clipboard", true),
            hidePhoneSoftKeyboard = settingsPrefs.getBoolean("hide_soft_kb", true),
            maxSimultaneousWindows = settingsPrefs.getInt("max_windows", 3).coerceIn(1, 5),
            excludeSensitiveApps = settingsPrefs.getBoolean("exclude_sensitive", true),
            emulateTouchForMouse = settingsPrefs.getBoolean("emulate_touch_mouse", false),
            lowLatencyWifiMode = settingsPrefs.getBoolean("low_latency_wifi", true),
            directLanTurbo = settingsPrefs.getBoolean("direct_lan_turbo", true),
            autoConnectKnownDevices = settingsPrefs.getBoolean("auto_connect_known", true),
            syncNotifications = settingsPrefs.getBoolean("sync_notifications", true),
            syncNotificationsToSystemShade = settingsPrefs.getBoolean("sync_notifications_shade", true),
            languageCode = langCode
        )
    }

    private fun persistSettings(s: StreamSettings) {
        settingsPrefs.edit()
            .putString("codec", s.codec.name)
            .putInt("max_fps", s.maxFps)
            .putInt("bitrate_mbps", s.bitRateMbps)
            .putBoolean("audio_enabled", s.audioEnabled)
            .putBoolean("screen_off_mirror", s.turnScreenOffOnMirror)
            .putBoolean("screen_off_apps", s.turnScreenOffOnApps)
            .putBoolean("stay_awake", s.stayAwake)
            .putBoolean("auto_clipboard", s.autoSyncClipboard)
            .putBoolean("hide_soft_kb", s.hidePhoneSoftKeyboard)
            .putInt("max_windows", s.maxSimultaneousWindows)
            .putBoolean("exclude_sensitive", s.excludeSensitiveApps)
            .putBoolean("emulate_touch_mouse", s.emulateTouchForMouse)
            .putBoolean("low_latency_wifi", s.lowLatencyWifiMode)
            .putBoolean("direct_lan_turbo", s.directLanTurbo)
            .putBoolean("auto_connect_known", s.autoConnectKnownDevices)
            .putBoolean("sync_notifications", s.syncNotifications)
            .putBoolean("sync_notifications_shade", s.syncNotificationsToSystemShade)
            .putString("app_language", s.languageCode)
            .commit()
    }

    fun checkForUpdates() {
        val currentStatus = _state.value.updateState.status
        if (currentStatus == UpdateStatus.CHECKING || currentStatus == UpdateStatus.DOWNLOADING) return
        updateJob?.cancel()
        updateJob = scope.launch {
            _state.update {
                it.copy(
                    updateState = it.updateState.copy(
                        status = UpdateStatus.CHECKING,
                        errorMessage = null
                    )
                )
            }
            val result = appUpdateManager.checkForUpdates()
            _state.update { it.copy(updateState = result) }
        }
    }

    fun downloadAndInstallUpdate() {
        val current = _state.value.updateState
        if (current.status == UpdateStatus.DOWNLOADING) return
        updateJob?.cancel()
        updateJob = scope.launch {
            val result = appUpdateManager.downloadPendingApk(current) { progressState ->
                _state.update { it.copy(updateState = progressState) }
            }
            _state.update { it.copy(updateState = result) }
            if (result.status == UpdateStatus.READY_TO_INSTALL && !result.downloadedApkPath.isNullOrBlank()) {
                val launchStatus = appUpdateManager.launchInstaller(result.downloadedApkPath)
                _state.update { it.copy(updateState = it.updateState.copy(status = launchStatus)) }
            }
        }
    }

    fun installDownloadedUpdate() {
        val path = _state.value.updateState.downloadedApkPath ?: return
        val launchStatus = appUpdateManager.launchInstaller(path)
        _state.update {
            it.copy(
                updateState = it.updateState.copy(
                    status = launchStatus,
                    errorMessage = if (launchStatus == UpdateStatus.ERROR) {
                        "Downloaded APK not found. Please download again."
                    } else {
                        null
                    }
                )
            )
        }
    }

    fun saveGitHubUpdateToken(token: String) {
        appUpdateManager.saveToken(token)
        val hasToken = appUpdateManager.getSavedToken().isNotBlank()
        _state.update {
            it.copy(updateState = it.updateState.copy(hasSavedToken = hasToken))
        }
    }

    fun getSavedGitHubUpdateToken(): String = appUpdateManager.getSavedToken()

    companion object {
        private const val TAG = "FoldLinkController"
    }
}
