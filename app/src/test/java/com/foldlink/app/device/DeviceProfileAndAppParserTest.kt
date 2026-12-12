package com.foldlink.app.device

import com.foldlink.app.adb.AdbTransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileAndAppParserTest {

    private fun sampleZFold8() = DeviceProfile(
        serial = "R5CX8000001",
        manufacturer = "samsung",
        model = "SM-F976B",
        marketingName = "Galaxy Z Fold8",
        deviceCode = "q8q",
        androidRelease = "17",
        sdkInt = 37,
        oneUiVersion = "9.0",
        isSamsung = true,
        isZFold8 = true,
        isFoldable = true,
        supportsDex = true,
        physicalWidth = 1848,
        physicalHeight = 2448,
        physicalDensity = 400,
        foldedWidth = 1248,
        foldedHeight = 1972,
        foldedDensity = 420,
        unfoldedWidth = 2448,
        unfoldedHeight = 1848,
        unfoldedDensity = 400,
        foldPosture = FoldPosture.UNFOLDED,
        transportType = AdbTransportType.USB,
        endpointLabel = "Galaxy Z Fold8",
        ipAddress = "192.168.1.45"
    )

    @Test
    fun displayModeContainsOnlyFreeformAppAndNativeMirror() {
        assertEquals(listOf(DisplayMode.FREEFORM_APP, DisplayMode.NATIVE_MIRROR), DisplayMode.entries)

        val fold8 = sampleZFold8()
        val settings = StreamSettings()

        assertNull(fold8.resolveVirtualDisplaySpec(DisplayMode.NATIVE_MIRROR, settings))

        val freeform = fold8.resolveVirtualDisplaySpec(DisplayMode.FREEFORM_APP, settings, 900, 1200)!!
        assertFalse("Freeform app mode must pass --no-vd-system-decorations", freeform.systemDecorations)
        assertTrue(freeform.flexDisplay)
        assertFalse("tierBadge must not advertise DeX", fold8.tierBadge.contains("DEX", ignoreCase = true))
    }

    @Test
    fun lowLatencyWifiModeCapsLongDimensionAt1920Vs2560OnUsb() {
        val fold8Usb = sampleZFold8().copy(transportType = AdbTransportType.USB)
        val fold8Wifi = sampleZFold8().copy(transportType = AdbTransportType.WIFI_TLS)
        val settings = StreamSettings(lowLatencyWifiMode = true)

        val usbSpec = fold8Usb.resolveVirtualDisplaySpec(
            mode = DisplayMode.FREEFORM_APP,
            settings = settings,
            viewportWidthPx = 2560,
            viewportHeightPx = 1600,
            hostDensityDpi = 240,
            hostScreenWidthPx = 2560,
            hostScreenHeightPx = 1600
        )!!
        assertEquals(2560, usbSpec.width)
        assertEquals(1600, usbSpec.height)
        assertEquals(240, usbSpec.dpi)

        val wifiSpec = fold8Wifi.resolveVirtualDisplaySpec(
            mode = DisplayMode.FREEFORM_APP,
            settings = settings,
            viewportWidthPx = 2560,
            viewportHeightPx = 1600,
            hostDensityDpi = 240,
            hostScreenWidthPx = 2560,
            hostScreenHeightPx = 1600
        )!!
        assertEquals(1920, wifiSpec.width)
        assertEquals(1200, wifiSpec.height)
        assertEquals(180, wifiSpec.dpi)
        assertTrue(
            "Pixel count should drop on low-latency Wi-Fi vs USB",
            (wifiSpec.width * wifiSpec.height) < (usbSpec.width * usbSpec.height)
        )

        val wifiFallback = fold8Wifi.resolveVirtualDisplaySpec(DisplayMode.FREEFORM_APP, settings)!!
        assertEquals(1440, wifiFallback.width)
        assertEquals(900, wifiFallback.height)
    }

    @Test
    fun freeformModeMatchesGooglebookFhdAndHidpiWithNativeOneToOneScale() {
        val fold8Wifi = sampleZFold8().copy(transportType = AdbTransportType.WIFI_TLS)
        val settings = StreamSettings(lowLatencyWifiMode = true)

        // 1. FHD 16:10/16:9 Googlebook (1920x1040 viewport @ 160 dpi): pixel-perfect 1:1, ZERO black bars!
        val fhdSpec = fold8Wifi.resolveVirtualDisplaySpec(
            mode = DisplayMode.FREEFORM_APP,
            settings = settings,
            viewportWidthPx = 1920,
            viewportHeightPx = 1040,
            hostDensityDpi = 160
        )!!
        assertEquals(1920, fhdSpec.width)
        assertEquals(1040, fhdSpec.height)
        assertEquals(160, fhdSpec.dpi)
        assertFalse(fhdSpec.systemDecorations)
        assertTrue(fhdSpec.flexDisplay)

        // 2. HiDPI QHD Googlebook (2560x1440 viewport @ 240 dpi -> 1707x960 dp):
        // Virtual display caps at 1920x1088 on Wi-Fi and scales DPI to 180 -> 1707x967 dp (exact 1:1!)
        val hidpiSpec = fold8Wifi.resolveVirtualDisplaySpec(
            mode = DisplayMode.FREEFORM_APP,
            settings = settings,
            viewportWidthPx = 2560,
            viewportHeightPx = 1440,
            hostDensityDpi = 240
        )!!
        assertEquals(1920, hidpiSpec.width)
        assertEquals(1088, hidpiSpec.height)
        assertEquals(180, hidpiSpec.dpi)
        val vdWidthDp = hidpiSpec.width * 160f / hidpiSpec.dpi
        val hostWidthDp = 2560f * 160f / 240f
        assertTrue("Logical dp width must match native Googlebook within 2%", kotlin.math.abs(vdWidthDp - hostWidthDp) < 25f)
    }

    @Test
    fun universalResizeInvariantDpiAllowsZeroRestartResizingAcrossAllWindowSizes() {
        val fold8Wifi = sampleZFold8().copy(transportType = AdbTransportType.WIFI_TLS)
        val settings = StreamSettings(lowLatencyWifiMode = true)

        // QHD HiDPI Googlebook (2560x1600 @ 240 dpi): universal DPI MUST be 180 across EVERY window size!
        val portraitSized = fold8Wifi.resolveVirtualDisplaySpec(
            DisplayMode.FREEFORM_APP, settings, 705, 1110, 240, 2560, 1600
        )!!
        val freeHalf = fold8Wifi.resolveVirtualDisplaySpec(
            DisplayMode.FREEFORM_APP, settings, 1280, 1500, 240, 2560, 1600
        )!!
        val freeMax = fold8Wifi.resolveVirtualDisplaySpec(
            DisplayMode.FREEFORM_APP, settings, 2560, 1500, 240, 2560, 1600
        )!!

        // 100% IDENTICAL DPI -> ZERO session restarts, ZERO app reloads!
        assertEquals(180, portraitSized.dpi)
        assertEquals(portraitSized.dpi, freeHalf.dpi)
        assertEquals(portraitSized.dpi, freeMax.dpi)

        // Portrait-sized window stays in smartphone dp width (<500dp) and maximized hits 1:1 native 1707dp!
        val floatWidthDp = portraitSized.width * 160f / portraitSized.dpi
        assertTrue("Floating phone width must stay < 500dp, got $floatWidthDp", floatWidthDp in 420f..500f)
        val maxWidthDp = freeMax.width * 160f / freeMax.dpi
        assertTrue("Maximized width must match native 1707dp within 2%, got $maxWidthDp", kotlin.math.abs(maxWidthDp - 1706.7f) < 25f)

        // FHD Googlebook (1920x1080 @ 160 dpi): universal DPI MUST be 160 everywhere (pixel-for-pixel 1:1!)
        val fhdVert = fold8Wifi.resolveVirtualDisplaySpec(
            DisplayMode.FREEFORM_APP, settings, 470, 740, 160, 1920, 1080
        )!!
        val fhdMax = fold8Wifi.resolveVirtualDisplaySpec(
            DisplayMode.FREEFORM_APP, settings, 1920, 1040, 160, 1920, 1080
        )!!
        assertEquals(160, fhdVert.dpi)
        assertEquals(160, fhdMax.dpi)
        assertTrue(fhdVert.width >= 320)
        assertEquals(1920, fhdMax.width)
        assertEquals(1040, fhdMax.height)
    }

    @Test
    fun parsePhoneLockStateHasZeroFalsePositivesOnNavBarShowingTrue() {
        // Unlocked phone with decoy NavBar showing=true MUST return false!
        val unlockedDump = """
            deviceLocked=0
            isStatusBarKeyguard=false
            mShowingLockscreen=false
            mNavigationBar showing=true
        """.trimIndent()
        assertFalse(DeviceInspector.parsePhoneLockState(unlockedDump))

        // Genuinely locked phone (TrustManager deviceLocked=1 or Keyguard active) MUST return true!
        assertTrue(DeviceInspector.parsePhoneLockState("deviceLocked=1\nisStatusBarKeyguard=false"))
        assertTrue(DeviceInspector.parsePhoneLockState("deviceLocked=0\nisStatusBarKeyguard=true"))
        assertTrue(DeviceInspector.parsePhoneLockState("mShowingLockscreen=true"))
    }

    @Test
    fun sensitiveAppsFilterExcludesPhoneCameraSettingsByDefault() {
        assertTrue(SensitiveApps.isSensitive("com.samsung.android.dialer"))
        assertTrue(SensitiveApps.isSensitive("com.sec.android.app.camera"))
        assertTrue(SensitiveApps.isSensitive("com.android.settings"))
        assertFalse(SensitiveApps.isSensitive("com.whatsapp"))
        assertFalse(SensitiveApps.isSensitive("com.amazon.mShop.android.shopping"))
    }

    @Test
    fun parsesDisplayListForMirrorManualSelector() {
        val sample = """
            mDisplayId=0
            DisplayDeviceInfo{"Built-in Screen": uniqueId="local:0"}
            mDisplayId=1
            DisplayDeviceInfo{"Cover Screen": uniqueId="local:1"}
        """.trimIndent()
        val displays = DeviceInspector.parseDisplayList(sample)
        assertEquals(2, displays.size)
        assertEquals(0, displays[0].id)
        assertEquals(1, displays[1].id)
    }

    @Test
    fun primaryDisplayFocusIgnoresVirtualDisplaysAndMatchesPhysicalDisplayZero() {
        val sampleDumpsys = """
            Display: mDisplayId=0 (size 1248x1972)
              mCurrentFocus=Window{abc u0 com.sec.android.app.launcher/com.sec.android.app.launcher.activities.LauncherActivity}
              mFocusedApp=ActivityRecord{def u0 com.sec.android.app.launcher/.Launcher t1}
            Display: mDisplayId=36 (size 1088x2400)
              mCurrentFocus=Window{ghi u0 com.sec.android.app.popupcalculator/com.sec.android.app.popupcalculator.Calculator}
              mFocusedApp=ActivityRecord{jkl u0 com.sec.android.app.popupcalculator/.Calculator t99}
        """.trimIndent()

        // Calculator is ONLY on virtual display #36 -> MUST NOT trigger mobile handoff!
        assertFalse(DeviceInspector.parsePrimaryDisplayFocus(sampleDumpsys, "com.sec.android.app.popupcalculator"))
        // Launcher is genuinely on physical Display #0 -> DOES match!
        assertTrue(DeviceInspector.parsePrimaryDisplayFocus(sampleDumpsys, "com.sec.android.app.launcher"))
    }

    @Test
    fun parsesScrcpyListAppsIncludingWrappedLines() {
        val sampleOutput = """
            List of apps:
             * Settings                       com.android.settings
             * Samsung Notes                  com.samsung.android.app.notes
             - WhatsApp                       com.whatsapp
             - Very Long Application Name That Exceeds Thirty Characters
                                              com.example.verylongapp
        """.trimIndent()

        val apps = DeviceAppRepository.parseScrcpyAppList(sampleOutput, setOf("com.whatsapp"))
        assertEquals(4, apps.size)
        assertEquals("com.android.settings", apps[0].packageName)
        assertTrue(apps[0].isSystem)
        assertEquals("com.whatsapp", apps[2].packageName)
        assertTrue(apps[2].isPinned)
        assertEquals("com.example.verylongapp", apps[3].packageName)
        assertEquals("Very Long Application Name That Exceeds Thirty Characters", apps[3].name)
    }

    @Test
    fun parsesAgentCatalogWithRealPngIcons() {
        val labelB64 = java.util.Base64.getEncoder().encodeToString("WhatsApp".toByteArray())
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val iconB64 = java.util.Base64.getEncoder().encodeToString(fakePng)
        val sample = "FLIC1|0|com.whatsapp|$labelB64|$iconB64\nFLIC_END\n"

        var savedBytes: ByteArray? = null
        val apps = DeviceAppRepository.parseAgentCatalog(sample, setOf("com.whatsapp")) { pkg, bytes ->
            savedBytes = bytes
            "/cache/$pkg.png"
        }

        assertEquals(1, apps.size)
        assertEquals("WhatsApp", apps[0].name)
        assertEquals("com.whatsapp", apps[0].packageName)
        assertEquals("/cache/com.whatsapp.png", apps[0].iconPath)
        assertEquals(4, savedBytes?.size)
    }
}
