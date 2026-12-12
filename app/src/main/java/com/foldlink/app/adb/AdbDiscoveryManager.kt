package com.foldlink.app.adb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.foldlink.app.util.DiagnosticLogBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

data class DiscoveredUsbDevice(
    val device: UsbDevice,
    val displayName: String,
    val manufacturer: String,
    val hasPermission: Boolean,
    val isSamsung: Boolean
)

data class DiscoveredWifiDevice(
    val serviceName: String,
    val host: String,
    val port: Int,
    val isPairingService: Boolean,
    val companionDeviceId: String? = null,
    val model: String? = null
)

data class SavedWifiEndpoint(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val isFold8: Boolean = false,
    val lastConnectedMs: Long = System.currentTimeMillis(),
    val adbServiceName: String? = null,
    val companionDeviceId: String? = null,
    val autoConnect: Boolean = true
) {
    companion object {
        fun isRealSerial(id: String?, host: String, port: Int): Boolean {
            val clean = id?.trim().orEmpty()
            if (clean.isBlank()) return false
            if (clean == "$host:$port" || clean == "[$host]:$port") return false
            return !clean.contains(':')
        }
    }
}

/**
 * Discovers Android devices automatically via USB-C (UsbManager) and Wi-Fi mDNS:
 *  - _adb-tls-connect._tcp. (Wireless Debugging dynamic ports)
 *  - _adb-tls-pairing._tcp. (6-digit pairing ports)
 *  - _foldlink-companion._tcp. (FoldLink Companion app on the phone)
 *
 * Uses modern NsdManager.registerServiceInfoCallback on Android 14+ (API 34+) to avoid
 * deprecated resolveService races on Android 17 / Googlebook OS (fixes F5).
 */
class AdbDiscoveryManager(private val context: Context) {

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val prefs = context.getSharedPreferences("foldlink_saved_devices", Context.MODE_PRIVATE)
    private val nsdExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FoldLink-NsdCallback").apply { isDaemon = true }
    }

    private val _usbDevices = MutableStateFlow<List<DiscoveredUsbDevice>>(emptyList())
    val usbDevices: StateFlow<List<DiscoveredUsbDevice>> = _usbDevices.asStateFlow()

    private val _wifiConnectDevices = MutableStateFlow<List<DiscoveredWifiDevice>>(emptyList())
    val wifiConnectDevices: StateFlow<List<DiscoveredWifiDevice>> = _wifiConnectDevices.asStateFlow()

    private val _wifiPairingDevices = MutableStateFlow<List<DiscoveredWifiDevice>>(emptyList())
    val wifiPairingDevices: StateFlow<List<DiscoveredWifiDevice>> = _wifiPairingDevices.asStateFlow()

    private val _companionDevices = MutableStateFlow<List<DiscoveredWifiDevice>>(emptyList())
    val companionDevices: StateFlow<List<DiscoveredWifiDevice>> = _companionDevices.asStateFlow()

    private val _savedDevices = MutableStateFlow<List<SavedWifiEndpoint>>(loadSavedDevices())
    val savedDevices: StateFlow<List<SavedWifiEndpoint>> = _savedDevices.asStateFlow()

    private val mdnsLock = Any()
    private val savedLock = Any()
    private val discoveryGeneration = AtomicLong(0L)
    private data class PendingLegacyResolve(
        val serviceInfo: NsdServiceInfo,
        val isPairing: Boolean,
        val targetFlow: MutableStateFlow<List<DiscoveredWifiDevice>>,
        val generation: Long
    )
    private val legacyResolveLock = Any()
    private val legacyResolveQueue = ArrayDeque<PendingLegacyResolve>()
    private var legacyResolveInFlight = false
    private var multicastLock: WifiManager.MulticastLock? = null
    private var connectListener: NsdManager.DiscoveryListener? = null
    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var companionListener: NsdManager.DiscoveryListener? = null
    private val activeInfoCallbacks = ConcurrentHashMap<String, Any>()
    private var onUsbPermissionGranted: ((UsbDevice) -> Unit)? = null
    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = extractUsbDevice(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    refreshUsbDevices()
                    if (granted && device != null) {
                        onUsbPermissionGranted?.invoke(device)
                        onUsbPermissionGranted = null
                    }
                }

                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshUsbDevices()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    fun start() {
        registerUsbReceiver()
        refreshUsbDevices()
        startMdnsDiscovery()
    }

    fun stop() {
        stopMdnsDiscovery()
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(usbReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
    }

    private fun registerUsbReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    fun refreshUsbDevices() {
        val found = usbManager.deviceList.values
            .filter { UsbAdbClient.findAdbInterface(it) != null }
            .map { dev ->
                val mfg = dev.manufacturerName?.trim().orEmpty()
                val prod = dev.productName?.trim().orEmpty()
                val label = when {
                    prod.isNotEmpty() && mfg.isNotEmpty() && !prod.contains(mfg, ignoreCase = true) -> "$mfg $prod"
                    prod.isNotEmpty() -> prod
                    mfg.isNotEmpty() -> "$mfg Android (${dev.deviceId})"
                    else -> "Dispositivo Android USB (${dev.vendorId.toString(16)}:${dev.productId.toString(16)})"
                }
                DiscoveredUsbDevice(
                    device = dev,
                    displayName = label,
                    manufacturer = mfg,
                    hasPermission = usbManager.hasPermission(dev),
                    isSamsung = dev.vendorId == SAMSUNG_VENDOR_ID || mfg.contains("samsung", ignoreCase = true)
                )
            }
            .sortedByDescending { it.isSamsung }
        _usbDevices.update { found }
    }

    fun requestUsbPermission(device: UsbDevice, onGranted: (UsbDevice) -> Unit) {
        if (usbManager.hasPermission(device)) {
            onGranted(device)
            return
        }
        onUsbPermissionGranted = onGranted
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(context, device.deviceId, intent, flags)
        usbManager.requestPermission(device, pi)
    }

    fun getUsbManager(): UsbManager = usbManager

    fun clearDiscoveredDevices() {
        _wifiConnectDevices.update { emptyList() }
        _wifiPairingDevices.update { emptyList() }
        _companionDevices.update { emptyList() }
    }

    fun startMdnsDiscovery() {
        synchronized(mdnsLock) {
            stopMdnsDiscovery()
            try {
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiManager?.createMulticastLock("FoldLinkMdns")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                DiagnosticLogBuffer.w(TAG, "MulticastLock unavailable: ${e.message}")
            }

            val gen = discoveryGeneration.get()
            connectListener = createNsdListener(SERVICE_ADB_TLS_CONNECT, isPairing = false, targetFlow = _wifiConnectDevices, gen = gen)
            pairingListener = createNsdListener(SERVICE_ADB_TLS_PAIRING, isPairing = true, targetFlow = _wifiPairingDevices, gen = gen)
            companionListener = createNsdListener(SERVICE_FOLDLINK_COMPANION, isPairing = false, targetFlow = _companionDevices, gen = gen)

            listOf(
                Triple(SERVICE_ADB_TLS_CONNECT, connectListener) { connectListener = null },
                Triple(SERVICE_ADB_TLS_PAIRING, pairingListener) { pairingListener = null },
                Triple(SERVICE_FOLDLINK_COMPANION, companionListener) { companionListener = null }
            ).forEach { (serviceType, listener, clearListener) ->
                try {
                    nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                } catch (e: Exception) {
                    clearListener()
                    DiagnosticLogBuffer.w(TAG, "mDNS start failed ($serviceType): ${e.message}")
                }
            }
        }
    }

    fun stopMdnsDiscovery() {
        synchronized(mdnsLock) {
            discoveryGeneration.incrementAndGet()
            synchronized(legacyResolveLock) {
                legacyResolveQueue.clear()
                legacyResolveInFlight = false
            }
            listOf(connectListener, pairingListener, companionListener).forEach { l ->
                l?.let {
                    try {
                        nsdManager.stopServiceDiscovery(it)
                    } catch (_: Exception) {
                    }
                }
            }
            connectListener = null
            pairingListener = null
            companionListener = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                activeInfoCallbacks.values.forEach { cb ->
                    try {
                        nsdManager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                    } catch (_: Exception) {
                    }
                }
            }
            activeInfoCallbacks.clear()

            try {
                multicastLock?.let { if (it.isHeld) it.release() }
            } catch (_: Exception) {
            }
            multicastLock = null
            clearDiscoveredDevices()
        }
    }

    private fun createNsdListener(
        typeKey: String,
        isPairing: Boolean,
        targetFlow: MutableStateFlow<List<DiscoveredWifiDevice>>,
        gen: Long
    ): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                synchronized(mdnsLock) {
                    when (typeKey) {
                        SERVICE_ADB_TLS_CONNECT -> connectListener = null
                        SERVICE_ADB_TLS_PAIRING -> pairingListener = null
                        SERVICE_FOLDLINK_COMPANION -> companionListener = null
                    }
                }
                DiagnosticLogBuffer.w(TAG, "mDNS start failed ($serviceType): $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (discoveryGeneration.get() != gen) return
                resolveService(typeKey, serviceInfo, isPairing, targetFlow, gen)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (discoveryGeneration.get() != gen) return
                val cbKey = "$typeKey|${serviceInfo.serviceName}"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    (activeInfoCallbacks.remove(cbKey) as? NsdManager.ServiceInfoCallback)?.let { cb ->
                        try {
                            nsdManager.unregisterServiceInfoCallback(cb)
                        } catch (_: Exception) {
                        }
                    }
                }
                targetFlow.update { current ->
                    current.filterNot { it.serviceName == serviceInfo.serviceName }
                }
            }
        }
    }

    private fun extractTxtAttributes(info: NsdServiceInfo): Pair<String?, String?> {
        val attrs = try {
            info.attributes
        } catch (_: Exception) {
            null
        } ?: return null to null
        val did = attrs["did"]?.let { String(it, StandardCharsets.UTF_8) }?.trim()?.takeIf { it.isNotBlank() }
        val model = attrs["model"]?.let { String(it, StandardCharsets.UTF_8) }?.trim()?.takeIf { it.isNotBlank() }
        return did to model
    }

    private fun resolveService(
        typeKey: String,
        serviceInfo: NsdServiceInfo,
        isPairing: Boolean,
        targetFlow: MutableStateFlow<List<DiscoveredWifiDevice>>,
        gen: Long
    ) {
        if (discoveryGeneration.get() != gen) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cbKey = "$typeKey|${serviceInfo.serviceName}"
            if (activeInfoCallbacks.containsKey(cbKey)) return
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    activeInfoCallbacks.remove(cbKey)
                }

                override fun onServiceUpdated(info: NsdServiceInfo) {
                    if (discoveryGeneration.get() != gen) {
                        activeInfoCallbacks.remove(cbKey)
                        try {
                            nsdManager.unregisterServiceInfoCallback(this)
                        } catch (_: Exception) {
                        }
                        return
                    }
                    val validAddrs = info.hostAddresses.filter { candidate ->
                        !candidate.isLinkLocalAddress && candidate.hostAddress?.contains('%') != true
                    }
                    val addr = validAddrs.firstOrNull { it is Inet4Address }
                        ?: validAddrs.firstOrNull()
                        ?: return
                    val host = addr.hostAddress ?: return
                    if (host.contains('%')) return
                    val port = info.port
                    if (port <= 0) return
                    val (did, model) = extractTxtAttributes(info)
                    publishResolvedDevice(
                        serviceName = info.serviceName,
                        host = host,
                        port = port,
                        isPairing = isPairing,
                        companionDeviceId = did,
                        model = model,
                        targetFlow = targetFlow
                    )
                }

                override fun onServiceLost() {
                    activeInfoCallbacks.remove(cbKey)
                    try {
                        nsdManager.unregisterServiceInfoCallback(this)
                    } catch (_: Exception) {
                    }
                    if (discoveryGeneration.get() != gen) return
                    targetFlow.update { current ->
                        current.filterNot { it.serviceName == serviceInfo.serviceName }
                    }
                }

                override fun onServiceInfoCallbackUnregistered() {
                    activeInfoCallbacks.remove(cbKey)
                }
            }
            activeInfoCallbacks[cbKey] = callback
            try {
                nsdManager.registerServiceInfoCallback(serviceInfo, nsdExecutor, callback)
            } catch (e: Exception) {
                activeInfoCallbacks.remove(cbKey)
                DiagnosticLogBuffer.w(TAG, "registerServiceInfoCallback error: ${e.message}")
            }
        } else {
            synchronized(legacyResolveLock) {
                legacyResolveQueue.addLast(
                    PendingLegacyResolve(
                        serviceInfo = serviceInfo,
                        isPairing = isPairing,
                        targetFlow = targetFlow,
                        generation = gen
                    )
                )
            }
            drainLegacyResolveQueue()
        }
    }

    private fun drainLegacyResolveQueue() {
        while (true) {
            val next = synchronized(legacyResolveLock) {
                if (legacyResolveInFlight) return
                var candidate: PendingLegacyResolve? = null
                while (legacyResolveQueue.isNotEmpty()) {
                    val item = legacyResolveQueue.removeFirst()
                    if (discoveryGeneration.get() == item.generation) {
                        candidate = item
                        break
                    }
                }
                if (candidate == null) return
                legacyResolveInFlight = true
                candidate
            }

            @Suppress("DEPRECATION")
            try {
                nsdManager.resolveService(next.serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        synchronized(legacyResolveLock) {
                            legacyResolveInFlight = false
                        }
                        drainLegacyResolveQueue()
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        try {
                            if (discoveryGeneration.get() == next.generation) {
                                val addr = info.host
                                val rawHost = addr?.hostAddress
                                val port = info.port
                                if (addr != null &&
                                    !addr.isLinkLocalAddress &&
                                    rawHost != null &&
                                    !rawHost.contains('%') &&
                                    port > 0
                                ) {
                                    val (did, model) = extractTxtAttributes(info)
                                    publishResolvedDevice(
                                        serviceName = info.serviceName,
                                        host = rawHost,
                                        port = port,
                                        isPairing = next.isPairing,
                                        companionDeviceId = did,
                                        model = model,
                                        targetFlow = next.targetFlow
                                    )
                                }
                            }
                        } finally {
                            synchronized(legacyResolveLock) {
                                legacyResolveInFlight = false
                            }
                            drainLegacyResolveQueue()
                        }
                    }
                })
                return
            } catch (e: Exception) {
                synchronized(legacyResolveLock) {
                    legacyResolveInFlight = false
                }
                DiagnosticLogBuffer.w(TAG, "Legacy resolveService error: ${e.message}")
            }
        }
    }

    private fun publishResolvedDevice(
        serviceName: String,
        host: String,
        port: Int,
        isPairing: Boolean,
        companionDeviceId: String?,
        model: String?,
        targetFlow: MutableStateFlow<List<DiscoveredWifiDevice>>
    ) {
        val entry = DiscoveredWifiDevice(
            serviceName = serviceName,
            host = host,
            port = port,
            isPairingService = isPairing,
            companionDeviceId = companionDeviceId,
            model = model
        )
        targetFlow.update { current ->
            current.filterNot { it.serviceName == entry.serviceName || (it.host == host && it.port == port) } + entry
        }
    }

    fun saveWifiEndpoint(
        name: String,
        host: String,
        port: Int,
        isFold8: Boolean,
        id: String? = null,
        adbServiceName: String? = null,
        companionDeviceId: String? = null
    ) {
        synchronized(savedLock) {
            var latest: List<SavedWifiEndpoint> = emptyList()
            _savedDevices.update { current ->
                upsertSavedEndpoint(
                    existing = current,
                    name = name,
                    host = host,
                    port = port,
                    isFold8 = isFold8,
                    id = id,
                    adbServiceName = adbServiceName,
                    companionDeviceId = companionDeviceId
                ).also { latest = it }
            }
            persistSavedDevices(latest)
        }
    }

    fun setSavedDeviceAutoConnect(id: String, enabled: Boolean) {
        synchronized(savedLock) {
            var latest: List<SavedWifiEndpoint> = emptyList()
            _savedDevices.update { current ->
                current.map { ep ->
                    if (ep.id == id) ep.copy(autoConnect = enabled) else ep
                }.also { latest = it }
            }
            persistSavedDevices(latest)
        }
    }

    fun updateSavedCompanionDeviceId(serial: String?, host: String?, companionDeviceId: String) {
        val cleanDid = companionDeviceId.trim()
        if (cleanDid.isBlank()) return
        val cleanSerial = serial?.trim()?.takeIf { it.isNotBlank() }
        val cleanHost = host?.trim()?.takeIf { it.isNotBlank() }
        synchronized(savedLock) {
            var changed = false
            var latest: List<SavedWifiEndpoint> = emptyList()
            _savedDevices.update { current ->
                val hasSerialMatch = cleanSerial != null && current.any { it.id == cleanSerial }
                current.map { ep ->
                    val matched = if (hasSerialMatch) {
                        ep.id == cleanSerial
                    } else {
                        cleanHost != null && ep.host == cleanHost
                    }
                    if (matched && ep.companionDeviceId != cleanDid) {
                        changed = true
                        ep.copy(companionDeviceId = cleanDid)
                    } else {
                        ep
                    }
                }.also { latest = it }
            }
            if (changed) {
                persistSavedDevices(latest)
            }
        }
    }

    fun removeSavedEndpoint(endpoint: SavedWifiEndpoint) {
        synchronized(savedLock) {
            var latest: List<SavedWifiEndpoint> = emptyList()
            _savedDevices.update { current ->
                current.filterNot {
                    it.id == endpoint.id || (it.host == endpoint.host && it.port == endpoint.port)
                }.also { latest = it }
            }
            persistSavedDevices(latest)
        }
    }

    private fun loadSavedDevices(): List<SavedWifiEndpoint> {
        return parseSavedDevicesJson(prefs.getString("endpoints_json", null))
    }

    private fun persistSavedDevices(list: List<SavedWifiEndpoint>) {
        prefs.edit().putString("endpoints_json", serializeSavedDevicesJson(list)).apply()
    }

    companion object {
        private const val TAG = "AdbDiscoveryManager"
        private const val ACTION_USB_PERMISSION = "com.foldlink.app.USB_ADB_PERMISSION"
        private const val SERVICE_ADB_TLS_CONNECT = "_adb-tls-connect._tcp."
        private const val SERVICE_ADB_TLS_PAIRING = "_adb-tls-pairing._tcp."
        private const val SERVICE_FOLDLINK_COMPANION = "_foldlink-companion._tcp."
        private const val SAMSUNG_VENDOR_ID = 0x04E8

        private fun optNullableString(obj: JSONObject, key: String): String? {
            if (!obj.has(key) || obj.isNull(key)) return null
            return obj.optString(key, "").trim().takeIf { it.isNotBlank() }
        }

        fun parseSavedDevicesJson(raw: String?): List<SavedWifiEndpoint> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val host = o.optString("host", "").trim()
                        val port = o.optInt("port", 0)
                        if (host.isBlank() || port !in 1..65535) continue
                        val id = optNullableString(o, "id") ?: "$host:$port"
                        val name = o.optString("name", "Android").ifBlank { "Android" }
                        val ts = if (o.has("ts")) o.optLong("ts", 0L) else o.optLong("lastConnectedMs", 0L)
                        add(
                            SavedWifiEndpoint(
                                id = id,
                                name = name,
                                host = host,
                                port = port,
                                isFold8 = o.optBoolean("isFold8", false),
                                lastConnectedMs = ts,
                                adbServiceName = optNullableString(o, "adbServiceName"),
                                companionDeviceId = optNullableString(o, "companionDeviceId"),
                                autoConnect = o.optBoolean("autoConnect", true)
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun serializeSavedDevicesJson(list: List<SavedWifiEndpoint>): String {
            val arr = JSONArray()
            list.forEach { ep ->
                arr.put(
                    JSONObject().apply {
                        put("id", ep.id)
                        put("name", ep.name)
                        put("host", ep.host)
                        put("port", ep.port)
                        put("isFold8", ep.isFold8)
                        put("ts", ep.lastConnectedMs)
                        if (!ep.adbServiceName.isNullOrBlank()) {
                            put("adbServiceName", ep.adbServiceName)
                        }
                        if (!ep.companionDeviceId.isNullOrBlank()) {
                            put("companionDeviceId", ep.companionDeviceId)
                        }
                        put("autoConnect", ep.autoConnect)
                    }
                )
            }
            return arr.toString()
        }

        fun upsertSavedEndpoint(
            existing: List<SavedWifiEndpoint>,
            name: String,
            host: String,
            port: Int,
            isFold8: Boolean,
            id: String? = null,
            adbServiceName: String? = null,
            companionDeviceId: String? = null,
            nowMs: Long = System.currentTimeMillis()
        ): List<SavedWifiEndpoint> {
            val cleanHost = host.trim()
            val cleanId = id?.trim()?.takeIf { it.isNotBlank() } ?: "$cleanHost:$port"
            val cleanService = adbServiceName?.trim()?.takeIf { it.isNotBlank() }
            val cleanDid = companionDeviceId?.trim()?.takeIf { it.isNotBlank() }
            val incomingIsSerial = SavedWifiEndpoint.isRealSerial(cleanId, cleanHost, port)

            val matching = existing.filter { ep ->
                ep.id == cleanId ||
                    (ep.host == cleanHost && ep.port == port) ||
                    (cleanDid != null && ep.companionDeviceId == cleanDid)
            }
            val primaryMatch = matching.firstOrNull {
                SavedWifiEndpoint.isRealSerial(it.id, it.host, it.port)
            } ?: matching.firstOrNull()

            val resolvedId = when {
                incomingIsSerial -> cleanId
                primaryMatch != null && SavedWifiEndpoint.isRealSerial(primaryMatch.id, primaryMatch.host, primaryMatch.port) ->
                    primaryMatch.id
                else -> cleanId
            }

            val merged = SavedWifiEndpoint(
                id = resolvedId,
                name = name.trim().ifBlank { primaryMatch?.name ?: "Android" },
                host = cleanHost,
                port = port,
                isFold8 = isFold8 || (primaryMatch?.isFold8 == true),
                lastConnectedMs = nowMs,
                adbServiceName = cleanService ?: matching.firstNotNullOfOrNull { it.adbServiceName },
                companionDeviceId = cleanDid ?: matching.firstNotNullOfOrNull { it.companionDeviceId },
                autoConnect = primaryMatch?.autoConnect ?: true
            )

            val remaining = existing.filterNot { ep ->
                ep.id == cleanId ||
                    ep.id == resolvedId ||
                    (ep.host == cleanHost && ep.port == port) ||
                    (cleanDid != null && ep.companionDeviceId == cleanDid)
            }
            return (listOf(merged) + remaining).take(8)
        }
    }
}
