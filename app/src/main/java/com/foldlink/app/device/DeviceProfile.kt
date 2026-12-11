package com.foldlink.app.device

import com.foldlink.app.adb.AdbClient
import com.foldlink.app.adb.AdbTransportType

enum class FoldPosture(val label: String) {
    UNKNOWN("Desconocido"),
    FOLDED("Plegado (Cubierta)"),
    HALF_OPENED("Flex / Semiabierto"),
    UNFOLDED("Desplegado (Interna)")
}

enum class DisplayMode(
    val id: String,
    val title: String,
    val shortTitle: String,
    val subtitle: String,
    val usesVirtualDisplay: Boolean
) {
    NATIVE_MIRROR(
        id = "mirror",
        title = "Duplicar pantalla",
        shortTitle = "Duplicar",
        subtitle = "Refleja la pantalla física activa (cambia sola al plegar o desplegar)",
        usesVirtualDisplay = false
    ),
    SMARTPHONE_PORTRAIT(
        id = "smartphone",
        title = "Vertical smartphone",
        shortTitle = "Vertical",
        subtitle = "Pantalla exterior tipo teléfono sin escritorio DeX",
        usesVirtualDisplay = true
    ),
    FOLD_INNER_LANDSCAPE(
        id = "fold_inner",
        title = "Apaisado Fold 4:3",
        shortTitle = "Fold 4:3",
        subtitle = "Pantalla grande interna estilo tablet/Fold sin escritorio DeX",
        usesVirtualDisplay = true
    ),
    FREEFORM_APP(
        id = "freeform",
        title = "Adaptar a ventana",
        shortTitle = "Adaptar",
        subtitle = "Rellena toda la ventana sin barras negras con escala nativa del Googlebook",
        usesVirtualDisplay = true
    ),
    DESKTOP_DEX(
        id = "desktop_dex",
        title = "Samsung DeX",
        shortTitle = "DeX",
        subtitle = "Escritorio completo con barra de tareas y ventanas libres",
        usesVirtualDisplay = true
    )
}

enum class VideoCodecPreference(val scrcpyName: String, val label: String) {
    H264("h264", "H.264 (Máxima compatibilidad)"),
    H265("h265", "H.265 / HEVC (Mejor calidad/Wi-Fi)")
}

/**
 * Mode 4 Samsung DeX resolution profiles (exact requirements: 1920x1080/160,
 * 1920x1200/160, 2560x1440/240, and fit-to-Googlebook).
 */
enum class DesktopResolutionPreset(val label: String, val width: Int, val height: Int, val dpi: Int) {
    AUTO_WINDOW("Ajustar a Googlebook", 1920, 1080, 160),
    FHD_1080P("1920×1080 (160 dpi)", 1920, 1080, 160),
    WUXGA_1200P("1920×1200 (160 dpi)", 1920, 1200, 160),
    QHD_1440P("2560×1440 (240 dpi)", 2560, 1440, 240)
}

data class StreamSettings(
    val codec: VideoCodecPreference = VideoCodecPreference.H264,
    val maxFps: Int = 60,
    val bitRateMbps: Int = 8,
    val audioEnabled: Boolean = true,
    val turnScreenOffOnMirror: Boolean = false,
    val turnScreenOffOnApps: Boolean = false,
    val stayAwake: Boolean = true,
    val desktopPreset: DesktopResolutionPreset = DesktopResolutionPreset.FHD_1080P,
    val autoSyncClipboard: Boolean = true,
    val hidePhoneSoftKeyboard: Boolean = true,
    val maxSimultaneousWindows: Int = 3,
    val excludeSensitiveApps: Boolean = true,
    val emulateTouchForMouse: Boolean = false,
    val castAodOnPhone: Boolean = true,
    val lowLatencyWifiMode: Boolean = true,
    val directLanTurbo: Boolean = true,
    val autoConnectKnownDevices: Boolean = true,
    val syncNotifications: Boolean = true,
    val syncNotificationsToSystemShade: Boolean = true,
    val languageCode: String = "auto"
)

data class VirtualDisplaySpec(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val systemDecorations: Boolean,
    val flexDisplay: Boolean
)

data class RemoteDisplayInfo(
    val id: Int,
    val label: String
)

data class DeviceProfile(
    val serial: String,
    val manufacturer: String,
    val model: String,
    val marketingName: String,
    val deviceCode: String,
    val androidRelease: String,
    val sdkInt: Int,
    val oneUiVersion: String?,
    val isSamsung: Boolean,
    val isZFold8: Boolean,
    val isFoldable: Boolean,
    val supportsDex: Boolean,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val physicalDensity: Int,
    val foldedWidth: Int = 1248,
    val foldedHeight: Int = 1972,
    val foldedDensity: Int = 420,
    val unfoldedWidth: Int = 2448,
    val unfoldedHeight: Int = 1848,
    val unfoldedDensity: Int = 400,
    val foldPosture: FoldPosture,
    val transportType: AdbTransportType,
    val endpointLabel: String,
    val ipAddress: String?
) {
    val displayTitle: String
        get() = when {
            isZFold8 -> "Samsung Galaxy Z Fold 8"
            marketingName.isNotBlank() -> marketingName
            model.contains(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model".trim()
        }

    val tierBadge: String
        get() = when {
            isZFold8 -> "Z FOLD 8 • ONE UI ${oneUiVersion ?: "9"} • DEX"
            isSamsung && supportsDex && isFoldable -> "GALAXY FOLD • DEX"
            isSamsung && supportsDex -> "SAMSUNG DEX"
            isFoldable -> "ANDROID PLEGABLE"
            else -> "ANDROID $androidRelease"
        }

    val recommendedMaxFps: Int
        get() = if (isZFold8) 120 else 60

    /**
     * Resolves virtual display parameters per mode:
     * - Mode 1 & 2 individual app modes ALWAYS set systemDecorations = false
     *   (--no-vd-system-decorations) so Samsung DeX never appears inside app windows (F6).
     * - When `hostDensityDpi > 0` (real Googlebook OS DisplayMetrics), calibrates DPI so apps
     *   render at true native laptop proportions instead of oversized phone/tablet scaling.
     * - FREEFORM_APP ("Adaptar") matches exact Googlebook viewport aspect ratio (ZERO black bars!)
     *   and exact 1:1 physical Googlebook DPI (`hostDensityDpi * (targetW / viewportW)`).
     * - Mode 4 (DESKTOP_DEX) is the ONLY mode with systemDecorations = true.
     */
    fun resolveVirtualDisplaySpec(
        mode: DisplayMode,
        settings: StreamSettings,
        viewportWidthPx: Int = 0,
        viewportHeightPx: Int = 0,
        hostDensityDpi: Int = 0,
        hostScreenWidthPx: Int = 0,
        hostScreenHeightPx: Int = 0
    ): VirtualDisplaySpec? {
        val useLowLatencyScale = settings.lowLatencyWifiMode && transportType != AdbTransportType.USB
        val validHostDpi = hostDensityDpi.takeIf { it in 100..480 }
        val maxLong = if (useLowLatencyScale) 1920 else 2560
        val hostLong = maxOf(hostScreenWidthPx, hostScreenHeightPx).takeIf { it >= 640 } ?: 0
        val universalScale = if (hostLong > 0) {
            (maxLong.toFloat() / hostLong.toFloat()).coerceAtMost(1f)
        } else {
            0f
        }
        val universalDpi = if (validHostDpi != null && universalScale > 0f) {
            (validHostDpi * universalScale).toInt().coerceIn(120, 240)
        } else {
            null
        }

        return when (mode) {
            DisplayMode.NATIVE_MIRROR -> null

            DisplayMode.SMARTPHONE_PORTRAIT -> {
                val phoneRatio = minOf(foldedWidth, foldedHeight).toFloat() /
                    maxOf(foldedWidth, foldedHeight).toFloat().coerceAtLeast(1f)
                if (universalDpi != null && viewportWidthPx >= 240 && viewportHeightPx >= 240) {
                    // Resize-invariant Googlebook DPI! Same DPI as Fold 4:3 and Adaptar so dragging or
                    // maximizing resizes LIVE via VirtualDisplay.resize() with ZERO session restart!
                    val targetH = align16((viewportHeightPx * universalScale).toInt().coerceIn(480, maxLong))
                    val maxPhoneWidthPx = align16(((480f * universalDpi) / 160f).toInt().coerceAtLeast(368))
                    val viewportRatio = viewportWidthPx.toFloat() / viewportHeightPx.toFloat()
                    val rawW = if (viewportRatio <= 0.78f) {
                        (viewportWidthPx * universalScale).toInt()
                    } else {
                        (targetH * phoneRatio).toInt()
                    }
                    val targetW = align16(rawW.coerceIn(320, minOf(maxPhoneWidthPx, maxLong)))
                    VirtualDisplaySpec(
                        width = targetW,
                        height = targetH,
                        dpi = universalDpi,
                        systemDecorations = false,
                        flexDisplay = true
                    )
                } else {
                    val baseW = minOf(foldedWidth, foldedHeight).coerceIn(720, 1440)
                    val baseH = maxOf(foldedWidth, foldedHeight).coerceIn(1280, 2400)
                    val baseDpi = foldedDensity.coerceIn(320, 480)
                    val scale = if (useLowLatencyScale && baseH > 1344) 1312f / baseH.toFloat() else 1f
                    val w = align16((baseW * scale).toInt().coerceIn(576, 1440))
                    val h = align16((baseH * scale).toInt().coerceIn(960, 2400))
                    val defaultDpi = (baseDpi * scale).toInt().coerceIn(220, 480)
                    val dpi = if (validHostDpi != null && viewportHeightPx >= 320) {
                        val hostScaled = (validHostDpi * (h.toFloat() / viewportHeightPx.toFloat())).toInt()
                        val minPhoneDpi = ((w * 160f) / 520f).toInt()
                        hostScaled.coerceIn(minPhoneDpi.coerceAtLeast(180), defaultDpi)
                    } else {
                        defaultDpi
                    }
                    VirtualDisplaySpec(
                        width = w,
                        height = h,
                        dpi = dpi,
                        systemDecorations = false,
                        flexDisplay = true
                    )
                }
            }

            DisplayMode.FOLD_INNER_LANDSCAPE -> {
                val foldRatio = maxOf(unfoldedWidth, unfoldedHeight).toFloat() /
                    minOf(unfoldedWidth, unfoldedHeight).toFloat().coerceAtLeast(1f)
                if (universalDpi != null && viewportWidthPx >= 240 && viewportHeightPx >= 240) {
                    val maxW = (viewportWidthPx * universalScale).toInt().coerceIn(480, maxLong)
                    val maxH = (viewportHeightPx * universalScale).toInt().coerceIn(480, maxLong)
                    val fitW: Int
                    val fitH: Int
                    if (maxW.toFloat() / maxH.toFloat() >= foldRatio) {
                        fitH = align16(maxH)
                        fitW = align16((fitH * foldRatio).toInt().coerceIn(480, maxLong))
                    } else {
                        fitW = align16(maxW)
                        fitH = align16((fitW / foldRatio).toInt().coerceIn(480, maxLong))
                    }
                    VirtualDisplaySpec(
                        width = fitW,
                        height = fitH,
                        dpi = universalDpi,
                        systemDecorations = false,
                        flexDisplay = true
                    )
                } else {
                    val baseW = maxOf(unfoldedWidth, unfoldedHeight).coerceIn(1280, 2560)
                    val baseH = minOf(unfoldedWidth, unfoldedHeight).coerceIn(960, 2160)
                    val baseDpi = unfoldedDensity.coerceIn(280, 440)
                    val scale = if (useLowLatencyScale && baseW > 1664) 1600f / baseW.toFloat() else 1f
                    val w = align16((baseW * scale).toInt().coerceIn(1024, 2560))
                    val h = align16((baseH * scale).toInt().coerceIn(768, 2160))
                    val defaultDpi = (baseDpi * scale).toInt().coerceIn(200, 440)
                    val dpi = if (validHostDpi != null && viewportHeightPx >= 320) {
                        val hostScaled = (validHostDpi * (h.toFloat() / viewportHeightPx.toFloat())).toInt()
                        hostScaled.coerceIn(150, 230)
                    } else {
                        defaultDpi
                    }
                    VirtualDisplaySpec(
                        width = w,
                        height = h,
                        dpi = dpi,
                        systemDecorations = false,
                        flexDisplay = true
                    )
                }
            }

            DisplayMode.FREEFORM_APP -> {
                if (universalDpi != null && viewportWidthPx >= 240 && viewportHeightPx >= 240) {
                    val w = align16((viewportWidthPx * universalScale).toInt().coerceIn(320, maxLong))
                    val h = align16((viewportHeightPx * universalScale).toInt().coerceIn(320, maxLong))
                    VirtualDisplaySpec(
                        width = w,
                        height = h,
                        dpi = universalDpi,
                        systemDecorations = false,
                        flexDisplay = true
                    )
                } else {
                    val (w, h) = if (viewportWidthPx >= 240 && viewportHeightPx >= 240) {
                        scaleViewportToVirtualDisplay(viewportWidthPx, viewportHeightPx, maxDim = maxLong)
                    } else {
                        if (useLowLatencyScale) 1440 to 900 else 1920 to 1200
                    }
                    val dpi = if (validHostDpi != null && viewportWidthPx >= 240) {
                        val ratio = w.toFloat() / viewportWidthPx.toFloat()
                        (validHostDpi * ratio).toInt().coerceIn(120, 240)
                    } else {
                        if (useLowLatencyScale) {
                            if (w > h) 160 else 210
                        } else {
                            if (w > h) 200 else 260
                        }
                    }
                    VirtualDisplaySpec(
                        width = w,
                        height = h,
                        dpi = dpi,
                        systemDecorations = false,
                        flexDisplay = true
                    )
                }
            }

            DisplayMode.DESKTOP_DEX -> {
                val preset = settings.desktopPreset
                val (w, h, dpi) = if (preset == DesktopResolutionPreset.AUTO_WINDOW &&
                    viewportWidthPx >= 640 && viewportHeightPx >= 480
                ) {
                    // Snap to standard Samsung DeX external-monitor resolutions so One UI 9
                    // always attaches wallpaper, taskbar, clock, Wi-Fi, and Apps menu cleanly.
                    val ratio = viewportWidthPx.toFloat() / viewportHeightPx.toFloat()
                    if (useLowLatencyScale) {
                        if (ratio >= 1.72f) Triple(1920, 1080, 160) else Triple(1920, 1200, 160)
                    } else {
                        if (ratio >= 1.72f) Triple(2560, 1440, 240) else Triple(2560, 1600, 240)
                    }
                } else {
                    Triple(preset.width, preset.height, preset.dpi)
                }
                VirtualDisplaySpec(
                    width = w,
                    height = h,
                    dpi = dpi,
                    systemDecorations = true,
                    flexDisplay = false
                )
            }
        }
    }

    companion object {
        fun align8(v: Int): Int = ((v.coerceAtLeast(320) + 4) / 8) * 8

        fun align16(v: Int): Int = ((v.coerceAtLeast(320) + 8) / 16) * 16

        fun scaleViewportToVirtualDisplay(
            viewportW: Int,
            viewportH: Int,
            maxDim: Int = 2048
        ): Pair<Int, Int> {
            val minLongDim = 800f
            val currentLong = maxOf(viewportW, viewportH).toFloat().coerceAtLeast(1f)
            val scale = when {
                currentLong > maxDim -> maxDim.toFloat() / currentLong
                currentLong < minLongDim -> minLongDim / currentLong
                else -> 1f
            }
            val w = align16((viewportW * scale).toInt().coerceIn(320, maxDim))
            val h = align16((viewportH * scale).toInt().coerceIn(320, maxDim))
            return w to h
        }
    }
}

/**
 * Sensitive system apps excluded by default in App Cast mode (Cast My Apps parity).
 * User can toggle showing them from FoldLink Settings.
 */
object SensitiveApps {
    private val EXCLUDED_PACKAGES = setOf(
        // Phone / Dialer
        "com.samsung.android.dialer",
        "com.samsung.android.incallui",
        "com.google.android.dialer",
        "com.android.dialer",
        "com.android.phone",
        // Camera
        "com.sec.android.app.camera",
        "com.google.android.GoogleCamera",
        "com.android.camera",
        "com.android.camera2",
        "org.codeaurora.snapcam",
        // Settings
        "com.android.settings"
    )

    fun isSensitive(packageName: String): Boolean {
        return packageName in EXCLUDED_PACKAGES
    }
}

object DeviceInspector {
    private val FOLD8_PATTERNS = listOf(
        "fold8", "fold 8", "sm-f976", "sm-f978", "sm-f971", "q8q", "q8m"
    )
    private val FOLD_PATTERNS = listOf(
        "fold", "sm-f9", "pixel fold", "felix", "comet", "open", "magic v", "find n", "mix fold"
    )

    fun inspect(client: AdbClient): DeviceProfile {
        val script = buildString {
            append("echo \"MFG=\$(getprop ro.product.manufacturer)\";")
            append("echo \"MODEL=\$(getprop ro.product.model)\";")
            append("echo \"MARKET=\$(getprop ro.product.marketname)\";")
            append("echo \"MARKET2=\$(getprop ro.config.marketing_name)\";")
            append("echo \"DEVICE=\$(getprop ro.product.device)\";")
            append("echo \"SERIAL=\$(getprop ro.serialno)\";")
            append("echo \"REL=\$(getprop ro.build.version.release)\";")
            append("echo \"SDK=\$(getprop ro.build.version.sdk)\";")
            append("echo \"ONEUI=\$(getprop ro.build.version.oneui)\";")
            append("echo \"DEX=\$(pm list features 2>/dev/null | grep -i desktopmode | head -n 1)\";")
            append("echo \"HINGE=\$(pm list features 2>/dev/null | grep -i hinge_angle | head -n 1)\";")
            append("echo \"WMSIZE=\$(wm size 2>/dev/null | tail -n 1)\";")
            append("echo \"WMDENS=\$(wm density 2>/dev/null | tail -n 1)\";")
            append("echo \"STATE=\$(cmd device_state print-state 2>/dev/null | head -n 1)\";")
            append("echo \"IP=\$(ip -f inet addr show wlan0 2>/dev/null | awk '/inet / {print \$2}' | cut -d/ -f1 | head -n 1)\";")
        }

        val raw = try {
            client.shell(script)
        } catch (_: Exception) {
            ""
        }

        val props = mutableMapOf<String, String>()
        raw.lineSequence().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) {
                props[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
        }

        val mfg = props["MFG"].orEmpty().ifBlank { "Android" }
        val model = props["MODEL"].orEmpty().ifBlank { client.endpointLabel }
        val market = props["MARKET"].orEmpty().ifBlank { props["MARKET2"].orEmpty() }
        val deviceCode = props["DEVICE"].orEmpty()
        val serial = props["SERIAL"].orEmpty().ifBlank { client.endpointLabel }
        val release = props["REL"].orEmpty().ifBlank { "15+" }
        val sdk = props["SDK"]?.toIntOrNull() ?: 34
        val oneUiRaw = props["ONEUI"]?.toIntOrNull()
        val oneUiFormatted = oneUiRaw?.takeIf { it > 0 }?.let {
            val major = it / 10000
            val minor = (it % 10000) / 100
            "$major.$minor"
        }

        val combined = "$mfg $model $market $deviceCode".lowercase()
        val isSamsung = mfg.contains("samsung", ignoreCase = true) || oneUiRaw != null
        val isZFold8 = isSamsung && FOLD8_PATTERNS.any { combined.contains(it) }
        val hasHingeFeature = !props["HINGE"].isNullOrBlank()
        val isFoldable = isZFold8 || hasHingeFeature || FOLD_PATTERNS.any { combined.contains(it) }
        val supportsDex = isZFold8 ||
            !props["DEX"].isNullOrBlank() ||
            (isSamsung && (combined.contains("sm-s9") || combined.contains("sm-f9") || combined.contains("sm-x")))

        val (physW, physH) = parseWmSize(props["WMSIZE"].orEmpty())
        val physDensity = parseWmDensity(props["WMDENS"].orEmpty())
        val posture = parseFoldPosture(props["STATE"].orEmpty(), isFoldable, physW, physH)
        val ip = props["IP"]?.takeIf { it.isNotBlank() && it.contains(".") }

        // Seed folded / unfolded profiles from real observed wm size & wm density when available
        var foldedW = 1248
        var foldedH = 1972
        var foldedDpi = 420
        var unfoldedW = 2448
        var unfoldedH = 1848
        var unfoldedDpi = 400

        if (physW > 0 && physH > 0) {
            val ratio = minOf(physW, physH).toFloat() / maxOf(physW, physH).toFloat()
            if (isFoldable && (posture == FoldPosture.UNFOLDED || ratio >= 0.72f)) {
                unfoldedW = maxOf(physW, physH)
                unfoldedH = minOf(physW, physH)
                unfoldedDpi = physDensity
            } else {
                foldedW = minOf(physW, physH)
                foldedH = maxOf(physW, physH)
                foldedDpi = physDensity
            }
        }

        return DeviceProfile(
            serial = serial,
            manufacturer = mfg,
            model = model,
            marketingName = market,
            deviceCode = deviceCode,
            androidRelease = release,
            sdkInt = sdk,
            oneUiVersion = oneUiFormatted,
            isSamsung = isSamsung,
            isZFold8 = isZFold8,
            isFoldable = isFoldable,
            supportsDex = supportsDex,
            physicalWidth = physW,
            physicalHeight = physH,
            physicalDensity = physDensity,
            foldedWidth = foldedW,
            foldedHeight = foldedH,
            foldedDensity = foldedDpi,
            unfoldedWidth = unfoldedW,
            unfoldedHeight = unfoldedH,
            unfoldedDensity = unfoldedDpi,
            foldPosture = posture,
            transportType = client.transportType,
            endpointLabel = client.endpointLabel,
            ipAddress = ip
        )
    }

    fun queryFoldPostureAndDisplay(client: AdbClient, isFoldable: Boolean): Triple<FoldPosture, Pair<Int, Int>, Int> {
        return try {
            val out = client.shell("cmd device_state print-state 2>/dev/null; wm size 2>/dev/null; wm density 2>/dev/null")
            val lines = out.lines()
            val stateLine = lines.firstOrNull().orEmpty()
            val sizeLine = lines.lastOrNull { it.contains("size:", ignoreCase = true) }.orEmpty()
            val densityLine = lines.lastOrNull { it.contains("density:", ignoreCase = true) }.orEmpty()
            val (w, h) = parseWmSize(sizeLine)
            val d = parseWmDensity(densityLine)
            val posture = parseFoldPosture(stateLine, isFoldable, w, h)
            Triple(posture, w to h, d)
        } catch (_: Exception) {
            Triple(FoldPosture.UNKNOWN, 0 to 0, 0)
        }
    }

    /**
     * Lists physical/logical displays on the phone for Mode 3 manual display selector
     * if automatic fold/unfold detection fails.
     */
    fun listDisplays(client: AdbClient): List<RemoteDisplayInfo> {
        return try {
            val raw = client.shell("dumpsys display 2>/dev/null | grep -E 'mDisplayId=|DisplayDeviceInfo' | head -n 30")
            parseDisplayList(raw)
        } catch (_: Exception) {
            listOf(RemoteDisplayInfo(0, "Pantalla principal (ID 0)"))
        }
    }

    /**
     * Checks whether the phone's Keyguard / lockscreen is currently locked using unambiguous
     * Android TrustManager & WindowManager flags (0% false positives from StatusBar/NavBar showing=true).
     */
    fun isPhoneLocked(client: AdbClient): Boolean {
        return try {
            val raw = client.shell(
                "timeout 2 dumpsys trust 2>/dev/null | grep -m1 \"deviceLocked=\"; " +
                    "timeout 2 dumpsys window policy 2>/dev/null | grep -m1 \"isStatusBarKeyguard=\"; " +
                    "timeout 2 dumpsys window 2>/dev/null | grep -m1 \"mShowingLockscreen=\""
            )
            parsePhoneLockState(raw)
        } catch (_: Exception) {
            false
        }
    }

    fun parsePhoneLockState(raw: String): Boolean {
        if (raw.isBlank()) return false
        return raw.contains("mShowingLockscreen=true", ignoreCase = true) ||
            raw.contains("isStatusBarKeyguard=true", ignoreCase = true) ||
            raw.contains("deviceLocked=1", ignoreCase = true)
    }

    /**
     * Checks via dumpsys window displays whether [packageName] is currently the focused app
     * specifically on physical Display #0 (ignoring virtual displays created by scrcpy).
     */
    fun isPackageFocusedOnPrimaryDisplay(client: AdbClient, packageName: String): Boolean {
        return try {
            val raw = client.shell(
                "dumpsys window displays 2>/dev/null | grep -E 'Display: mDisplayId=|mCurrentFocus=|mFocusedApp=' | head -n 40"
            )
            parsePrimaryDisplayFocus(raw, packageName)
        } catch (_: Exception) {
            false
        }
    }

    fun parsePrimaryDisplayFocus(raw: String, packageName: String): Boolean {
        var inDisplayZero = false
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.contains("Display: mDisplayId=")) {
                inDisplayZero = trimmed.contains("mDisplayId=0") && !Regex("mDisplayId=0\\d").containsMatchIn(trimmed)
                continue
            }
            if (inDisplayZero && (trimmed.startsWith("mCurrentFocus=") || trimmed.startsWith("mFocusedApp="))) {
                if (trimmed.contains("$packageName/")) {
                    return true
                }
            }
        }
        return false
    }

    fun parseDisplayList(raw: String): List<RemoteDisplayInfo> {
        val ids = LinkedHashMap<Int, String>()
        val idRegex = Regex("mDisplayId=(\\d+)")
        raw.lineSequence().forEach { line ->
            val m = idRegex.find(line)
            if (m != null) {
                val id = m.groupValues[1].toIntOrNull() ?: return@forEach
                ids.putIfAbsent(id, if (id == 0) "Pantalla principal (ID 0)" else "Pantalla $id")
            }
        }
        if (ids.isEmpty()) {
            ids[0] = "Pantalla principal (ID 0)"
        }
        return ids.entries.map { (id, label) -> RemoteDisplayInfo(id, label) }
    }

    fun parseWmSize(line: String): Pair<Int, Int> {
        val regex = Regex("(\\d+)x(\\d+)")
        val m = regex.find(line) ?: return 1080 to 2400
        return (m.groupValues[1].toIntOrNull() ?: 1080) to (m.groupValues[2].toIntOrNull() ?: 2400)
    }

    fun parseWmDensity(line: String): Int {
        val regex = Regex("(\\d+)")
        return regex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 420
    }

    private fun parseFoldPosture(state: String, isFoldable: Boolean, w: Int, h: Int): FoldPosture {
        if (!isFoldable) return FoldPosture.UNKNOWN
        val lower = state.lowercase()
        return when {
            lower.contains("close") || lower.contains("folded") -> FoldPosture.FOLDED
            lower.contains("half") || lower.contains("tent") || lower.contains("flex") -> FoldPosture.HALF_OPENED
            lower.contains("open") -> FoldPosture.UNFOLDED
            w > 0 && h > 0 -> {
                val ratio = minOf(w, h).toFloat() / maxOf(w, h).toFloat()
                if (ratio >= 0.72f) FoldPosture.UNFOLDED else FoldPosture.FOLDED
            }

            else -> FoldPosture.UNKNOWN
        }
    }
}
