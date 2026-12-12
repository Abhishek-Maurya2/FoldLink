package com.foldlink.app.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedEndpointAndAutoConnectTest {

    @Test
    fun `migrates legacy endpoints_json without id or autoConnect`() {
        val legacyJson = """
            [
              {"name":"Galaxy Z Fold 8","host":"192.168.1.42","port":38123,"isFold8":true,"ts":1700000000000},
              {"name":"Pixel 9","host":"192.168.1.77","port":5555,"isFold8":false,"ts":1690000000000}
            ]
        """.trimIndent()

        val parsed = AdbDiscoveryManager.parseSavedDevicesJson(legacyJson)
        assertEquals(2, parsed.size)

        assertEquals("192.168.1.42:38123", parsed[0].id)
        assertEquals("Galaxy Z Fold 8", parsed[0].name)
        assertEquals("192.168.1.42", parsed[0].host)
        assertEquals(38123, parsed[0].port)
        assertTrue(parsed[0].isFold8)
        assertTrue(parsed[0].autoConnect)
        assertNull(parsed[0].adbServiceName)
        assertNull(parsed[0].companionDeviceId)

        assertEquals("192.168.1.77:5555", parsed[1].id)
        assertFalse(parsed[1].isFold8)
        assertTrue(parsed[1].autoConnect)
    }

    @Test
    fun `serializes and parses upgraded SavedWifiEndpoint fields cleanly`() {
        val list = listOf(
            SavedWifiEndpoint(
                id = "R3CT80ABCDE",
                name = "Samsung Galaxy Z Fold 8",
                host = "192.168.1.50",
                port = 40123,
                isFold8 = true,
                lastConnectedMs = 1710000000000L,
                adbServiceName = "adb-R3CT80ABCDE-k9m2p1",
                companionDeviceId = "did-fold8-001",
                autoConnect = false
            )
        )

        val encoded = AdbDiscoveryManager.serializeSavedDevicesJson(list)
        val decoded = AdbDiscoveryManager.parseSavedDevicesJson(encoded)
        assertEquals(1, decoded.size)
        assertEquals(list[0], decoded[0])
    }

    @Test
    fun `upsert updates IP and port by serial id and preserves autoConnect preference`() {
        val existing = listOf(
            SavedWifiEndpoint(
                id = "R3CT80ABCDE",
                name = "Fold 8",
                host = "192.168.1.50",
                port = 38111,
                isFold8 = true,
                lastConnectedMs = 1000L,
                adbServiceName = "adb-R3CT80ABCDE-old",
                companionDeviceId = "did-1",
                autoConnect = false
            )
        )

        val updated = AdbDiscoveryManager.upsertSavedEndpoint(
            existing = existing,
            name = "Samsung Galaxy Z Fold 8",
            host = "192.168.1.99",
            port = 44222,
            isFold8 = true,
            id = "R3CT80ABCDE",
            adbServiceName = "adb-R3CT80ABCDE-new",
            companionDeviceId = null,
            nowMs = 2000L
        )

        assertEquals(1, updated.size)
        assertEquals("R3CT80ABCDE", updated[0].id)
        assertEquals("192.168.1.99", updated[0].host)
        assertEquals(44222, updated[0].port)
        assertEquals("adb-R3CT80ABCDE-new", updated[0].adbServiceName)
        assertEquals("did-1", updated[0].companionDeviceId)
        assertFalse(updated[0].autoConnect)
        assertEquals(2000L, updated[0].lastConnectedMs)
    }

    @Test
    fun `upsert upgrades legacy host-port entry when real serial becomes known`() {
        val legacy = AdbDiscoveryManager.parseSavedDevicesJson(
            """[{"name":"Fold 8","host":"192.168.1.50","port":5555,"isFold8":true,"ts":100}]"""
        )

        val upgraded = AdbDiscoveryManager.upsertSavedEndpoint(
            existing = legacy,
            name = "Samsung Galaxy Z Fold 8",
            host = "192.168.1.50",
            port = 5555,
            isFold8 = true,
            id = "R3CT80ABCDE",
            nowMs = 500L
        )

        assertEquals(1, upgraded.size)
        assertEquals("R3CT80ABCDE", upgraded[0].id)
        assertTrue(SavedWifiEndpoint.isRealSerial(upgraded[0].id, upgraded[0].host, upgraded[0].port))
    }

    @Test
    fun `never matches unknown devices and respects global and per-device toggles`() {
        val unknownAdb = listOf(
            DiscoveredWifiDevice("adb-UNKNOWN99-xyz", "192.168.1.200", 39999, isPairingService = false)
        )
        val saved = listOf(
            SavedWifiEndpoint(
                id = "R3CT80ABCDE",
                name = "Fold 8",
                host = "192.168.1.50",
                port = 38123,
                autoConnect = true
            )
        )

        assertNull(
            KnownDeviceMatcher.findBestCandidate(
                savedEndpoints = emptyList(),
                wifiConnectDevices = unknownAdb,
                companionDevices = emptyList(),
                autoConnectKnownDevices = true
            )
        )
        assertNull(
            KnownDeviceMatcher.findBestCandidate(
                savedEndpoints = saved,
                wifiConnectDevices = unknownAdb,
                companionDevices = emptyList(),
                autoConnectKnownDevices = true
            )
        )
        assertNull(
            KnownDeviceMatcher.findBestCandidate(
                savedEndpoints = saved,
                wifiConnectDevices = listOf(
                    DiscoveredWifiDevice("adb-R3CT80ABCDE-abc", "192.168.1.88", 41111, isPairingService = false)
                ),
                companionDevices = emptyList(),
                autoConnectKnownDevices = false
            )
        )
        assertNull(
            KnownDeviceMatcher.findBestCandidate(
                savedEndpoints = listOf(saved[0].copy(autoConnect = false)),
                wifiConnectDevices = listOf(
                    DiscoveredWifiDevice("adb-R3CT80ABCDE-abc", "192.168.1.88", 41111, isPairingService = false)
                ),
                companionDevices = emptyList(),
                autoConnectKnownDevices = true
            )
        )
    }

    @Test
    fun `matches by multi-signal priority and rejects conflicting identities at same host`() {
        val saved = listOf(
            SavedWifiEndpoint(
                id = "R3CT80ABCDE",
                name = "Fold 8",
                host = "192.168.1.50",
                port = 38123,
                adbServiceName = "adb-R3CT80ABCDE-exact",
                companionDeviceId = "did-fold8",
                autoConnect = true
            )
        )

        // Signal 1: exact adbServiceName beats Signal 4 host match
        val exactServiceMatch = KnownDeviceMatcher.findBestCandidate(
            savedEndpoints = saved,
            wifiConnectDevices = listOf(
                DiscoveredWifiDevice("custom-adb", "192.168.1.50", 38123, isPairingService = false),
                DiscoveredWifiDevice("adb-R3CT80ABCDE-exact", "192.168.1.90", 40001, isPairingService = false)
            ),
            companionDevices = emptyList(),
            autoConnectKnownDevices = true
        )
        assertNotNull(exactServiceMatch)
        assertEquals(KnownDeviceMatcher.SIGNAL_ADB_SERVICE_NAME, exactServiceMatch!!.matchSignal)
        assertEquals("192.168.1.90", exactServiceMatch.host)

        // Signal 2: serial prefix match across rotated service suffix and DHCP IP change
        val serialPrefixMatch = KnownDeviceMatcher.findBestCandidate(
            savedEndpoints = saved,
            wifiConnectDevices = listOf(
                DiscoveredWifiDevice("adb-R3CT80ABCDE-rotated", "192.168.1.91", 40002, isPairingService = false)
            ),
            companionDevices = emptyList(),
            autoConnectKnownDevices = true
        )
        assertNotNull(serialPrefixMatch)
        assertEquals(KnownDeviceMatcher.SIGNAL_SERIAL_PREFIX, serialPrefixMatch!!.matchSignal)
        assertEquals(40002, serialPrefixMatch.port)

        // Signal 3: correlated _foldlink-companion._tcp. did at new host
        val companionDidMatch = KnownDeviceMatcher.findBestCandidate(
            savedEndpoints = saved,
            wifiConnectDevices = listOf(
                DiscoveredWifiDevice("custom-service", "192.168.1.92", 40003, isPairingService = false)
            ),
            companionDevices = listOf(
                DiscoveredWifiDevice(
                    serviceName = "FoldLink-Companion",
                    host = "192.168.1.92",
                    port = 27185,
                    isPairingService = false,
                    companionDeviceId = "did-fold8"
                )
            ),
            autoConnectKnownDevices = true
        )
        assertNotNull(companionDidMatch)
        assertEquals(KnownDeviceMatcher.SIGNAL_COMPANION_DID, companionDidMatch!!.matchSignal)

        // Contradiction guard: another phone reusing old saved host must NOT match
        val conflictingPhoneAtOldIp = KnownDeviceMatcher.findBestCandidate(
            savedEndpoints = saved,
            wifiConnectDevices = listOf(
                DiscoveredWifiDevice("adb-OTHERPHONE-xyz", "192.168.1.50", 38123, isPairingService = false)
            ),
            companionDevices = emptyList(),
            autoConnectKnownDevices = true
        )
        assertNull(conflictingPhoneAtOldIp)
    }

    @Test
    fun `parses ipv4 and ipv6 host-port strings safely`() {
        assertEquals("192.168.1.50" to 38123, KnownDeviceMatcher.parseHostPort("192.168.1.50:38123"))
        assertEquals("fe80::1" to 38123, KnownDeviceMatcher.parseHostPort("[fe80::1]:38123"))
        assertEquals("fe80::1" to 5555, KnownDeviceMatcher.parseHostPort("fe80::1:5555"))
        assertNull(KnownDeviceMatcher.parseHostPort("192.168.1.50"))
        assertNull(KnownDeviceMatcher.parseHostPort("192.168.1.50:99999"))
    }

    @Test
    fun `backoff tracker separates pairing cooldown from port-specific retry backoff`() {
        val tracker = CandidateBackoffTracker(baseBackoffMs = 2_000L, maxBackoffMs = 60_000L, pairingCooldownMs = 300_000L)
        assertTrue(tracker.canAttempt("dev1", 38123, nowMs = 1_000L))

        // Transient failure backs off on the same port, but resets on a new port
        tracker.recordFailure("dev1", 38123, pairingRequired = false, nowMs = 1_000L)
        assertFalse(tracker.canAttempt("dev1", 38123, nowMs = 2_500L))
        assertEquals(3_000L, tracker.nextAllowedAtMs("dev1", 38123, nowMs = 2_500L))
        assertTrue(tracker.canAttempt("dev1", 38123, nowMs = 3_000L))

        tracker.recordFailure("dev1", 38123, pairingRequired = false, nowMs = 3_000L)
        assertFalse(tracker.canAttempt("dev1", 38123, nowMs = 3_500L))
        assertTrue(tracker.canAttempt("dev1", 40000, nowMs = 3_500L))

        // Pairing failure applies candidate-level cooldown across port changes and resetTransientBackoffs()
        tracker.recordFailure("dev1", 38123, pairingRequired = true, nowMs = 4_000L)
        assertFalse(tracker.canAttempt("dev1", 38123, nowMs = 100_000L))
        assertFalse(tracker.canAttempt("dev1", 40000, nowMs = 100_000L))

        tracker.resetTransientBackoffs()
        assertFalse(tracker.canAttempt("dev1", 40000, nowMs = 100_000L))
        assertTrue(tracker.canAttempt("dev1", 40000, nowMs = 304_000L))

        // recordSuccess / resetCandidate clears pairing cooldown immediately
        tracker.recordFailure("dev1", 38123, pairingRequired = true, nowMs = 400_000L)
        assertFalse(tracker.canAttempt("dev1", 38123, nowMs = 410_000L))
        tracker.recordSuccess("dev1")
        assertTrue(tracker.canAttempt("dev1", 38123, nowMs = 410_000L))
    }
}
