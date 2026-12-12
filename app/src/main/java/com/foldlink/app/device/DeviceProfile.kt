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
    FREEFORM_APP(
        id = "freeform",
        title = "Adaptar a ventana",
        shortTitle = "Adaptar",
        subtitle = "Rellena toda la ventana sin barras negras con escala nativa del Googlebook",
        usesVirtualDisplay = true
    ),
    NATIVE_MIRROR(
        id = "mirror",
        title = "Duplicar pantalla",
        shortTitle = "Duplicar",
        subtitle = "Refleja la pantalla física activa (cambia sola al plegar o desplegar)",
        usesVirtualDisplay = false
    )
}

enum class VideoCodecPreference(val scrcpyName: String, val label: String) {
    H264("h264", "H.264 (Máxima compatibilidad)"),
    H265("h265", "H.265 / HEVC (Mejor calidad/Wi-Fi)")
}

data class StreamSettings(
    val codec: VideoCodecPreference = VideoCodecPreference.H264,
    val maxFps: Int = 60,
    val bitRateMbps: Int = 8,
    val audioEnabled: Boolean = true,
    val turnScreenOffOnMirror: Boolean = false,
    val turnScreenOffOnApps: Boolean = false,
    val stayAwake: Boolean = true,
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
            isZFold8 -> "Z FOLD 8 • ONE UI ${oneUiVersion ?: "9"}"
            isSamsung && oneUiVersion != null -> "ONE UI $oneUiVersion"
            else -> "ANDROID $androidRelease"
        }

    val recommendedMaxFps: Int
        get() = if (isZFold8) 120 else 60

    /**
     * Resolves virtual display parameters per mode:
     * - FREEFORM_APP sets systemDecorations = false (--no-vd-system-decorations) and flexDisplay = true,
     *   matching the exact Googlebook viewport aspect ratio (ZERO black bars) and resize-invariant DPI.
     * - NATIVE_MIRROR mirrors the active physical display directly (`null`).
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

            DisplayMode.FREEFORM_APP -> {
                if (universalDpi != null && viewportWidthPx >= 240 && viewportHeightPx >= 240) {
                    val (w, h) = scaleProportionally(
                        rawW = viewportWidthPx * universalScale,
                        rawH = viewportHeightPx * universalScale,
                        minShort = 320,
                        maxLong = maxLong
                    )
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
        }
    }

    companion object {
        fun align8(v: Int): Int = ((v.coerceAtLeast(320) + 4) / 8) * 8

        fun align16(v: Int): Int = ((v.coerceAtLeast(320) + 8) / 16) * 16

        fun scaleProportionally(
            rawW: Float,
            rawH: Float,
            minShort: Int = 320,
            maxLong: Int = 2048
        ): Pair<Int, Int> {
            val safeW = rawW.coerceAtLeast(1f)
            val safeH = rawH.coerceAtLeast(1f)
            val shortDim = minOf(safeW, safeH)
            val longDim = maxOf(safeW, safeH)
            var scale = 1f
            if (shortDim < minShort) {
                scale = minShort.toFloat() / shortDim
            }
            if (longDim * scale > maxLong) {
                scale = maxLong.toFloat() / longDim
            }
            val w = align16((safeW * scale).toInt().coerceIn(minShort, maxLong))
            val h = align16((safeH * scale).toInt().coerceIn(minShort, maxLong))
            return w to h
        }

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
            return scaleProportionally(
                rawW = viewportW * scale,
                rawH = viewportH * scale,
                minShort = 320,
                maxLong = maxDim
            )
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
            append("echo \"BOOTSERIAL=\$(getprop ro.boot.serialno)\";")
            append("echo \"ANDROIDID=\$(settings get secure android_id 2>/dev/null | head -n 1)\";")
            append("echo \"REL=\$(getprop ro.build.version.release)\";")
            append("echo \"SDK=\$(getprop ro.build.version.sdk)\";")
            append("echo \"ONEUI=\$(getprop ro.build.version.oneui)\";")
            append("echo \"DEX=\$(pm list features 2>/dev/null | grep -i desktopmode | head -n 1)\";")
            append("echo \"HINGE=\$(pm list features 2>/dev/null | grep -i hinge_angle | head -n 1)\";")
            append("echo \"WMSIZE=\$( (wm size 2>/dev/null | grep -i 'Physical size' || wm size 2>/dev/null) | head -n 1 )\";")
            append("echo \"WMDENS=\$( (wm density 2>/dev/null | grep -i 'Physical density' || wm density 2>/dev/null) | head -n 1 )\";")
            append("echo \"STATE=\$(cmd device_state print-state 2>/dev/null | head -n 1)\";")
            append("echo \"IP=\$(ip -f inet route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if(\$i==\"src\"){print \$(i+1); exit}}')\";")
            append("echo \"IP2=\$(ip -f inet addr show scope global 2>/dev/null | awk '/inet / {print \$2}' | cut -d/ -f1 | head -n 1)\";")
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
        val serial = listOf(
            props["SERIAL"],
            props["BOOTSERIAL"],
            props["ANDROIDID"]
        ).firstOrNull { !it.isNullOrBlank() && !it.equals("unknown", ignoreCase = true) && !it.equals("null", ignoreCase = true) }
            ?: "${mfg}_${model}_${deviceCode}".replace(Regex("[^a-zA-Z0-9._-]"), "_")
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
        val ip = listOf(props["IP"], props["IP2"])
            .firstOrNull { !it.isNullOrBlank() && it.contains(".") }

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
                "dumpsys window displays 2>/dev/null | grep -E 'Display: mDisplayId=|mCurrentFocus=|mFocusedApp='"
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
