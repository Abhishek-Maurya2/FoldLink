package com.foldlink.app.adb

data class MatchedWifiCandidate(
    val host: String,
    val port: Int,
    val savedEndpoint: SavedWifiEndpoint,
    val discoveredDevice: DiscoveredWifiDevice,
    val matchSignal: Int
)

/**
 * Pure matching, endpoint parsing, and exponential backoff helpers for known-device auto-connect.
 */
object KnownDeviceMatcher {

    const val SIGNAL_ADB_SERVICE_NAME = 1
    const val SIGNAL_SERIAL_PREFIX = 2
    const val SIGNAL_COMPANION_DID = 3
    const val SIGNAL_EXACT_HOST = 4

    fun parseHostPort(endpointLabel: String): Pair<String, Int>? {
        val trimmed = endpointLabel.trim()
        val idx = trimmed.lastIndexOf(':')
        if (idx <= 0 || idx >= trimmed.length - 1) return null
        val rawHost = trimmed.substring(0, idx).trim()
        val host = if (rawHost.startsWith("[") && rawHost.endsWith("]") && rawHost.length > 2) {
            rawHost.substring(1, rawHost.length - 1)
        } else {
            rawHost
        }
        val port = trimmed.substring(idx + 1).trim().toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return host to port
    }

    fun extractAdbSerialFromServiceName(serviceName: String): String? {
        if (!serviceName.startsWith("adb-", ignoreCase = true)) return null
        val rest = serviceName.substring(4)
        val lastDash = rest.lastIndexOf('-')
        if (lastDash <= 0) return null
        val serial = rest.substring(0, lastDash).trim()
        if (serial.isBlank() || serial.equals("tls", ignoreCase = true)) return null
        return serial
    }

    fun findBestCandidate(
        savedEndpoints: List<SavedWifiEndpoint>,
        wifiConnectDevices: List<DiscoveredWifiDevice>,
        companionDevices: List<DiscoveredWifiDevice>,
        autoConnectKnownDevices: Boolean,
        preferredSavedId: String? = null,
        preferredHost: String? = null,
        canAttempt: (SavedWifiEndpoint, DiscoveredWifiDevice) -> Boolean = { _, _ -> true }
    ): MatchedWifiCandidate? {
        if (!autoConnectKnownDevices) return null
        val eligibleSaved = savedEndpoints
            .filter { it.autoConnect }
            .sortedWith(
                compareByDescending<SavedWifiEndpoint> {
                    (preferredSavedId != null && it.id == preferredSavedId) ||
                        (preferredHost != null && it.host == preferredHost)
                }.thenByDescending { it.lastConnectedMs }
            )
        if (eligibleSaved.isEmpty() || wifiConnectDevices.isEmpty()) return null

        val companionByHost = companionDevices.groupBy { it.host }

        val candidates = mutableListOf<MatchedWifiCandidate>()
        for (saved in eligibleSaved) {
            val savedHasRealSerial = SavedWifiEndpoint.isRealSerial(saved.id, saved.host, saved.port)
            for (dev in wifiConnectDevices) {
                if (dev.isPairingService || dev.port !in 1..65535) continue
                if (!canAttempt(saved, dev)) continue

                val signal = matchSignal(
                    saved = saved,
                    savedHasRealSerial = savedHasRealSerial,
                    dev = dev,
                    companionsAtHost = companionByHost[dev.host].orEmpty()
                )
                if (signal != null) {
                    candidates.add(
                        MatchedWifiCandidate(
                            host = dev.host,
                            port = dev.port,
                            savedEndpoint = saved,
                            discoveredDevice = dev,
                            matchSignal = signal
                        )
                    )
                }
            }
        }

        return candidates.minWithOrNull(
            compareBy<MatchedWifiCandidate> { it.matchSignal }
                .thenByDescending {
                    (preferredSavedId != null && it.savedEndpoint.id == preferredSavedId) ||
                        (preferredHost != null && it.savedEndpoint.host == preferredHost)
                }
                .thenByDescending { it.savedEndpoint.lastConnectedMs }
        )
    }

    private fun matchSignal(
        saved: SavedWifiEndpoint,
        savedHasRealSerial: Boolean,
        dev: DiscoveredWifiDevice,
        companionsAtHost: List<DiscoveredWifiDevice>
    ): Int? {
        // (1) Exact adbServiceName match
        if (!saved.adbServiceName.isNullOrBlank() && dev.serviceName == saved.adbServiceName) {
            return SIGNAL_ADB_SERVICE_NAME
        }

        // (2) Serial prefix match when saved.id is a real serial
        if (savedHasRealSerial && dev.serviceName.startsWith("adb-${saved.id}-", ignoreCase = true)) {
            return SIGNAL_SERIAL_PREFIX
        }

        // Guard against connecting to a different phone that reused an old IP
        val advertisedSerial = extractAdbSerialFromServiceName(dev.serviceName)
        if (savedHasRealSerial && advertisedSerial != null && !advertisedSerial.equals(saved.id, ignoreCase = true)) {
            return null
        }

        // (3) Correlated _foldlink-companion._tcp. entry at the same host with matching companionDeviceId
        val savedDid = saved.companionDeviceId?.takeIf { it.isNotBlank() }
        if (savedDid != null) {
            if (companionsAtHost.any { it.companionDeviceId == savedDid }) {
                return SIGNAL_COMPANION_DID
            }
            val companionDidsAtHost = companionsAtHost.mapNotNull { it.companionDeviceId?.takeIf(String::isNotBlank) }
            if (companionDidsAtHost.isNotEmpty() && savedDid !in companionDidsAtHost) {
                return null
            }
        }

        // (4) Exact host match
        if (saved.host == dev.host) {
            return SIGNAL_EXACT_HOST
        }

        return null
    }
}

class CandidateBackoffTracker(
    private val baseBackoffMs: Long = 2_000L,
    private val maxBackoffMs: Long = 60_000L,
    private val pairingCooldownMs: Long = 5 * 60_000L
) {
    private data class AttemptState(
        val port: Int,
        val failureCount: Int = 0,
        val nextAllowedAtMs: Long = 0L,
        val pairingCooldownUntilMs: Long = 0L
    )

    private val states = HashMap<String, AttemptState>()

    @Synchronized
    fun canAttempt(candidateKey: String, port: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        val state = states[candidateKey] ?: return true
        if (state.port != port) {
            states.remove(candidateKey)
            return true
        }
        if (nowMs < state.pairingCooldownUntilMs) return false
        if (nowMs < state.nextAllowedAtMs) return false
        return true
    }

    @Synchronized
    fun recordSuccess(candidateKey: String) {
        states.remove(candidateKey)
    }

    @Synchronized
    fun recordFailure(
        candidateKey: String,
        port: Int,
        pairingRequired: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val prev = states[candidateKey]?.takeIf { it.port == port }
        if (pairingRequired) {
            states[candidateKey] = AttemptState(
                port = port,
                failureCount = (prev?.failureCount ?: 0) + 1,
                nextAllowedAtMs = nowMs + pairingCooldownMs,
                pairingCooldownUntilMs = nowMs + pairingCooldownMs
            )
            return
        }
        val nextFailures = (prev?.failureCount ?: 0) + 1
        val shift = (nextFailures - 1).coerceIn(0, 5)
        val delayMs = minOf(maxBackoffMs, baseBackoffMs * (1L shl shift))
        states[candidateKey] = AttemptState(
            port = port,
            failureCount = nextFailures,
            nextAllowedAtMs = nowMs + delayMs,
            pairingCooldownUntilMs = prev?.pairingCooldownUntilMs ?: 0L
        )
    }

    @Synchronized
    fun resetCandidate(candidateKey: String) {
        states.remove(candidateKey)
    }

    @Synchronized
    fun resetAll() {
        states.clear()
    }
}
