package com.foldlink.app.scrcpy

import android.content.Context
import android.os.Process
import android.view.KeyEvent
import android.view.Surface
import com.foldlink.app.adb.AdbChannel
import com.foldlink.app.adb.AdbClient
import com.foldlink.app.adb.AdbTransportType
import com.foldlink.app.device.DeviceProfile
import com.foldlink.app.device.DisplayMode
import com.foldlink.app.device.StreamSettings
import com.foldlink.app.device.VirtualDisplaySpec
import com.foldlink.app.input.RemoteInputSink
import com.foldlink.app.util.DiagnosticLogBuffer
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Orchestrates an ultra-low-latency scrcpy v5.0.1 mirroring / Virtual Display session.
 *
 * v4.0.0 Zero-Latency Turbo Engine:
 * - Over Wi-Fi, automatically establishes dedicated raw LAN TCP sockets via FoldLink DirectBridge
 *   (bypassing ADB TLS stop-and-wait A_WRTE/A_OKAY framing and eliminating video/control contention),
 *   with automatic fallback to ADB tunneling if direct LAN TCP is unavailable.
 * - Tunes hardware encoder with max-bframes=0, i-frame-interval=2, keep_active=true, log_level=warn.
 * - Coalesces queued ACTION_MOVE and burst ACTION_SCROLL packets in controlWriteThread at
 *   THREAD_PRIORITY_URGENT_DISPLAY so input NEVER lags behind after Wi-Fi jitter.
 */
class ScrcpySession(
    private val context: Context,
    private val adbClient: AdbClient,
    private val profile: DeviceProfile,
    override val displayMode: DisplayMode,
    val settings: StreamSettings,
    private val virtualDisplaySpec: VirtualDisplaySpec?,
    private val initialAppPackage: String? = null,
    private val vdDestroyContent: Boolean = false,
    val enableAudio: Boolean = true,
    private val targetDisplayId: Int? = null,
    private val excludeDisplayIdsProvider: () -> Set<Int> = { emptySet() },
    private val shouldRestorePowerOnClose: () -> Boolean = { true },
    private val onDimensionsChanged: (width: Int, height: Int) -> Unit,
    private val onFpsUpdated: (fps: Int) -> Unit,
    private val onLatencyUpdated: (decodeMs: Int) -> Unit = {},
    private val onTransportChanged: (usingDirectLan: Boolean) -> Unit = {},
    private val onFirstFrameRendered: () -> Unit = {},
    private val onVirtualDisplayReady: (displayId: Int) -> Unit = {},
    private val onRemoteClipboard: (String) -> Unit,
    private val onSessionClosed: (reason: String?) -> Unit
) : Closeable, RemoteInputSink {

    private val closed = AtomicBoolean(false)
    private val controlQueue = LinkedBlockingQueue<ByteArray>()
    private val clipboardSeq = AtomicLong(1L)

    @Volatile
    override var videoWidth: Int = virtualDisplaySpec?.width ?: profile.physicalWidth
        private set

    @Volatile
    override var videoHeight: Int = virtualDisplaySpec?.height ?: profile.physicalHeight
        private set

    @Volatile
    var virtualDisplayId: Int = -1
        private set

    @Volatile
    var hasConfirmedServerSize: Boolean = false
        private set

    @Volatile
    var deviceScreenPowerOn: Boolean = true
        private set

    @Volatile
    var usingDirectLan: Boolean = false
        private set

    private var serverShellChannel: AdbChannel? = null
    private var directBridgeBundle: DirectBridgeClient.DirectBridgeBundle? = null
    private var videoChannel: AdbChannel? = null
    private var audioChannel: AdbChannel? = null
    private var controlChannel: AdbChannel? = null

    private val sessionMaxLong: Int = maxOf(
        if (settings.lowLatencyWifiMode && adbClient.transportType != AdbTransportType.USB) 1920 else 2560,
        virtualDisplaySpec?.width ?: 0,
        virtualDisplaySpec?.height ?: 0
    )

    private val videoDecoder = ScrcpyVideoDecoder(
        onDimensionsChanged = { w, h ->
            videoWidth = w
            videoHeight = h
            hasConfirmedServerSize = true
            onDimensionsChanged(w, h)
        },
        onFpsUpdated = onFpsUpdated,
        onLatencyUpdated = onLatencyUpdated,
        onFirstFrameRendered = onFirstFrameRendered,
        onNeedVideoReset = {
            if (!closed.get() && controlChannel != null) {
                resetVideo()
            }
        },
        onError = { msg ->
            if (!closed.get()) {
                closeWithReason(msg)
            }
        },
        maxFps = settings.maxFps,
        maxLong = sessionMaxLong
    )

    private val audioPlayer = ScrcpyAudioPlayer()
    private var controlWriteThread: Thread? = null
    private var controlReadThread: Thread? = null
    private var serverLogThread: Thread? = null

    fun attachSurface(surface: Surface?) {
        val attached = videoDecoder.setSurface(surface)
        if (attached && surface != null && !closed.get() && controlChannel != null) {
            resetVideo()
        }
    }

    fun setAudioMuted(muted: Boolean) {
        audioPlayer.setMuted(muted)
    }

    private fun launchServerProcess(
        scidHex: String,
        audioActive: Boolean,
        lastServerLog: StringBuilder
    ): AdbChannel {
        val sessionJarPath = ScrcpyServerDeployer.prepareSessionServer(context, adbClient, scidHex)
        val useCleanup = sessionJarPath != ScrcpyServerDeployer.REMOTE_SERVER_PATH
        val cmd = buildServerCommand(sessionJarPath, scidHex, audioActive, useCleanup)
        DiagnosticLogBuffer.i(
            TAG,
            "Start scrcpy v${ScrcpyServerDeployer.SERVER_VERSION} mode=${displayMode.id} app=${initialAppPackage ?: "-"} res=${videoWidth}x$videoHeight br=${effectiveBitrateMbps()}M"
        )

        val shellCh = adbClient.openStream("shell:$cmd")
        serverShellChannel = shellCh
        serverLogThread?.interrupt()
        serverLogThread = Thread({
            try {
                shellCh.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val vdId = DexDisplayHelper.parseNewDisplayIdFromServerLog(line)
                        if (vdId != null) {
                            virtualDisplayId = vdId
                            onVirtualDisplayReady(vdId)
                            DiagnosticLogBuffer.i(TAG, "[server:$scidHex] $line")
                        } else if (line.contains("ERROR", ignoreCase = true) ||
                            line.contains("Exception", ignoreCase = true) ||
                            line.contains("WARN", ignoreCase = true) ||
                            line.contains("Cannot", ignoreCase = true)
                        ) {
                            DiagnosticLogBuffer.w(TAG, "[server:$scidHex] $line")
                        }
                        synchronized(lastServerLog) {
                            if (lastServerLog.length > 2000) lastServerLog.delete(0, 600)
                            lastServerLog.append(line).append('\n')
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }, "FoldLink-ServerLog-$scidHex").apply {
            isDaemon = true
            start()
        }
        return shellCh
    }

    @Throws(IOException::class)
    fun start() {
        val scid = Random.nextInt(1, 0x7FFF_FFFE)
        val scidHex = String.format("%08x", scid)
        val audioActive = enableAudio && settings.audioEnabled && profile.sdkInt >= 30

        val lastServerLog = StringBuilder()
        val initialShellCh = launchServerProcess(scidHex, audioActive, lastServerLog)

        val expectedChannels = if (audioActive) 3 else 2
        val directIp = resolveDirectLanIp()
        val bridgeBundle = if (directIp != null && settings.directLanTurbo) {
            DirectBridgeClient.tryOpenDirectChannels(
                context = context,
                adbClient = adbClient,
                phoneIp = directIp,
                scidHex = scidHex,
                channelCount = expectedChannels
            )
        } else {
            null
        }

        val vidCh: AdbChannel
        val audCh: AdbChannel?
        val ctrlCh: AdbChannel

        if (bridgeBundle != null && bridgeBundle.channels.size == expectedChannels) {
            directBridgeBundle = bridgeBundle
            usingDirectLan = true
            onTransportChanged(true)
            vidCh = bridgeBundle.channels[0]
            if (audioActive) {
                audCh = bridgeBundle.channels[1]
                ctrlCh = bridgeBundle.channels[2]
            } else {
                audCh = null
                ctrlCh = bridgeBundle.channels[1]
            }
        } else {
            usingDirectLan = false
            onTransportChanged(false)
            val adbScidHex = if (directIp != null && settings.directLanTurbo) {
                // DirectBridge may have consumed channel 0 + dummy byte on scrcpy-server before failing;
                // restart scrcpy-server with a fresh scid for clean ADB fallback.
                try {
                    initialShellCh.close()
                } catch (_: Exception) {
                }
                synchronized(lastServerLog) { lastServerLog.clear() }
                val freshScid = Random.nextInt(1, 0x7FFF_FFFE)
                val freshHex = String.format("%08x", freshScid)
                launchServerProcess(freshHex, audioActive, lastServerLog)
                freshHex
            } else {
                scidHex
            }
            val socketName = "localabstract:scrcpy_$adbScidHex"
            vidCh = connectWithRetry(socketName, expectDummyByte = true) {
                synchronized(lastServerLog) { lastServerLog.toString().trim() }
            }
            audCh = if (audioActive) {
                connectWithRetry(socketName, expectDummyByte = false) { "" }
            } else {
                null
            }
            ctrlCh = connectWithRetry(socketName, expectDummyByte = false) { "" }
        }

        videoChannel = vidCh
        audioChannel = audCh
        controlChannel = ctrlCh

        // 1. Read 64-byte device name & 4-byte video codec ID from video socket
        val serverDeviceName = ScrcpyProtocol.readDeviceName(vidCh.inputStream)
        val videoCodecId = ScrcpyProtocol.readIntBE(vidCh.inputStream)
        DiagnosticLogBuffer.i(
            TAG,
            "Stream connected (${if (usingDirectLan) "⚡ LAN Direct" else "ADB"}): $serverDeviceName codec=0x${videoCodecId.toString(16)} initSize=${videoWidth}x$videoHeight"
        )

        // 2. Start zero-queue hardware video decoder
        videoDecoder.start(vidCh.inputStream, videoCodecId, videoWidth, videoHeight)

        // 3. Start audio player if enabled
        if (audCh != null) {
            audioPlayer.start(audCh.inputStream)
        }

        // 4. Start prioritized, coalesced bidirectional control channel
        startControlLoops(ctrlCh)

        // 5. Optionally turn off physical phone screen on native mirror or app streaming
        val shouldTurnOffScreen = (displayMode == DisplayMode.NATIVE_MIRROR && settings.turnScreenOffOnMirror) ||
            (displayMode != DisplayMode.NATIVE_MIRROR && settings.turnScreenOffOnApps)
        if (shouldTurnOffScreen) {
            setDisplayPower(false)
        }

        // 6. Launch initial app if requested (in Virtual Display mode)
        if (!initialAppPackage.isNullOrBlank()) {
            startApp(initialAppPackage)
        }
    }

    /**
     * Resolves the scrcpy VirtualDisplay ID reliably using BOTH:
     * 1. scrcpy-server stdout (`New display: ... (id=N)`), and
     * 2. Fallback `cmd display get-displays` / `dumpsys display` matching the active scrcpy virtual
     *    display dimensions (eliminates silent bailouts when stdout arrives late over Direct LAN).
     */
    fun resolveVirtualDisplayIdSync(): Int {
        var vdId = virtualDisplayId
        var waitTicks = 0
        while (vdId <= 0 && waitTicks < 12 && !closed.get()) {
            Thread.sleep(100)
            vdId = virtualDisplayId
            waitTicks++
        }
        if (vdId > 0) {
            DiagnosticLogBuffer.i(TAG, "VirtualDisplayId=#$vdId (source=server-stdout)")
            return vdId
        }

        val excludeIds = excludeDisplayIdsProvider()
        for (attempt in 1..3) {
            if (closed.get()) return -1
            try {
                val getDisplaysOut = adbClient.shell("timeout 3 cmd display get-displays 2>&1")
                val parsed = DexDisplayHelper.parseScrcpyVirtualDisplayId(
                    output = getDisplaysOut,
                    expectedW = videoWidth,
                    expectedH = videoHeight,
                    excludeIds = excludeIds
                )
                if (parsed != null && parsed > 0) {
                    virtualDisplayId = parsed
                    DiagnosticLogBuffer.i(
                        TAG,
                        "VirtualDisplayId=#$parsed (source=cmd-display, attempt=$attempt)"
                    )
                    return parsed
                }

                val dumpOut = adbClient.shell(
                    "timeout 3 dumpsys display 2>/dev/null | grep -E \"Display id|mDisplayId=|DisplayDeviceInfo|scrcpy|VIRTUAL\" | head -n 60"
                )
                val parsedDump = DexDisplayHelper.parseScrcpyVirtualDisplayId(
                    output = dumpOut,
                    expectedW = videoWidth,
                    expectedH = videoHeight,
                    excludeIds = excludeIds
                )
                if (parsedDump != null && parsedDump > 0) {
                    virtualDisplayId = parsedDump
                    DiagnosticLogBuffer.i(
                        TAG,
                        "VirtualDisplayId=#$parsedDump (source=dumpsys-display, attempt=$attempt)"
                    )
                    return parsedDump
                }
            } catch (e: Exception) {
                DiagnosticLogBuffer.w(TAG, "Display ID fallback attempt $attempt failed: ${e.message}")
            }
            if (attempt < 3) Thread.sleep(350)
        }

        DiagnosticLogBuffer.w(TAG, "Could not resolve virtualDisplayId (size=${videoWidth}x$videoHeight)")
        return -1
    }

    private fun resolveDirectLanIp(): String? {
        if (adbClient.transportType == AdbTransportType.USB) return null
        val fromEndpoint = adbClient.endpointLabel.substringBefore(':').trim()
        if (IPV4_REGEX.matches(fromEndpoint)) return fromEndpoint
        val fromProfile = profile.ipAddress?.trim()
        return fromProfile?.takeIf { IPV4_REGEX.matches(it) }
    }

    private fun effectiveBitrateMbps(): Int {
        val isWifi = adbClient.transportType != AdbTransportType.USB
        return if (isWifi && settings.lowLatencyWifiMode) {
            settings.bitRateMbps.coerceIn(4, 12)
        } else {
            settings.bitRateMbps.coerceIn(4, 32)
        }
    }

    private fun buildServerCommand(
        jarPath: String,
        scidHex: String,
        audioActive: Boolean,
        useCleanup: Boolean
    ): String {
        val args = mutableListOf(
            "CLASSPATH=$jarPath",
            "app_process", "/",
            "com.genymobile.scrcpy.Server", ScrcpyServerDeployer.SERVER_VERSION,
            "scid=$scidHex",
            "log_level=info",
            "tunnel_forward=true",
            "send_dummy_byte=true",
            "send_device_meta=true",
            "send_stream_meta=true",
            "send_frame_meta=true",
            "video=true",
            "audio=$audioActive",
            "control=true",
            "video_codec=${settings.codec.scrcpyName}",
            "video_codec_options=max-bframes:int=0,i-frame-interval:int=2",
            "audio_codec=aac",
            "audio_bit_rate=128000",
            "video_bit_rate=${effectiveBitrateMbps() * 1_000_000}",
            "max_fps=${settings.maxFps}",
            "clipboard_autosync=${settings.autoSyncClipboard}",
            "stay_awake=${settings.stayAwake}",
            "keep_active=true",
            "cleanup=$useCleanup",
            "power_on=true"
        )

        if (virtualDisplaySpec != null) {
            args.add("new_display=${virtualDisplaySpec.width}x${virtualDisplaySpec.height}/${virtualDisplaySpec.dpi}")
            args.add("vd_system_decorations=${virtualDisplaySpec.systemDecorations}")
            args.add("vd_destroy_content=$vdDestroyContent")
            if (virtualDisplaySpec.flexDisplay) {
                args.add("flex_display=true")
            }
            args.add("display_ime_policy=${if (settings.hidePhoneSoftKeyboard) "hide" else "local"}")
        } else {
            if (targetDisplayId != null && targetDisplayId >= 0) {
                args.add("display_id=$targetDisplayId")
            }
            if (adbClient.transportType != AdbTransportType.USB && settings.lowLatencyWifiMode) {
                args.add("max_size=1440")
            }
        }

        return args.joinToString(" ")
    }

    @Throws(IOException::class)
    private fun connectWithRetry(
        service: String,
        expectDummyByte: Boolean,
        serverLogProvider: () -> String
    ): AdbChannel {
        val deadline = System.currentTimeMillis() + 9_000L
        var lastErr: Exception? = null
        while (System.currentTimeMillis() < deadline && !closed.get()) {
            try {
                val ch = adbClient.openStream(service)
                if (expectDummyByte) {
                    val b = ch.inputStream.read()
                    if (b < 0) {
                        ch.close()
                        Thread.sleep(60)
                        continue
                    }
                }
                return ch
            } catch (e: Exception) {
                lastErr = e
                try {
                    Thread.sleep(80)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrumpido conectando a scrcpy-server")
                }
            }
        }
        val logSnippet = serverLogProvider().takeLast(320)
        throw IOException(
            "No se pudo conectar con scrcpy-server (${lastErr?.message ?: "timeout"}). " +
                if (logSnippet.isNotBlank()) "Log: $logSnippet" else ""
        )
    }

    private fun startControlLoops(ctrlCh: AdbChannel) {
        controlWriteThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {
            }
            val pending = ArrayList<ByteArray>(16)
            try {
                val out = BufferedOutputStream(ctrlCh.outputStream, 4096)
                while (!closed.get()) {
                    val first = controlQueue.take()
                    if (first === POISON_PILL) break
                    pending.clear()
                    pending.add(first)
                    controlQueue.drainTo(pending, 31)

                    var stopAfter = false
                    val filtered = ArrayList<ByteArray>(pending.size)
                    for (pkt in pending) {
                        if (pkt === POISON_PILL) {
                            stopAfter = true
                            break
                        }
                        filtered.add(pkt)
                    }

                    val coalesced = ScrcpyProtocol.coalesceControlBatch(filtered)
                    for (pkt in coalesced) {
                        out.write(pkt)
                    }
                    out.flush()
                    if (stopAfter) break
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    DiagnosticLogBuffer.w(TAG, "Control write ended: ${e.message}")
                }
            }
        }, "FoldLink-CtrlWrite").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }

        controlReadThread = Thread({
            try {
                val dis = DataInputStream(ctrlCh.inputStream)
                while (!closed.get()) {
                    val msg = ScrcpyProtocol.readDeviceMessage(dis)
                    when (msg) {
                        is ScrcpyProtocol.IncomingDeviceMessage.Clipboard -> {
                            onRemoteClipboard(msg.text)
                        }

                        is ScrcpyProtocol.IncomingDeviceMessage.AckClipboard -> Unit
                        is ScrcpyProtocol.IncomingDeviceMessage.UhidOutput -> Unit
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    DiagnosticLogBuffer.w(TAG, "Control read ended: ${e.message}")
                }
            }
        }, "FoldLink-CtrlRead").apply {
            isDaemon = true
            start()
        }
    }

    // ---- Public Remote Control API ----

    fun sendControl(packet: ByteArray) {
        if (!closed.get()) {
            controlQueue.offer(packet)
        }
    }

    override fun sendTouch(
        action: Int,
        pointerId: Long,
        x: Int,
        y: Int,
        pressure: Float,
        actionButton: Int,
        buttons: Int
    ) {
        val sw = videoWidth
        val sh = videoHeight
        if (sw <= 0 || sh <= 0) return
        sendControl(
            ScrcpyProtocol.encodeInjectTouchEvent(
                action = action,
                pointerId = pointerId,
                x = x.coerceIn(0, (sw - 1).coerceAtLeast(0)),
                y = y.coerceIn(0, (sh - 1).coerceAtLeast(0)),
                screenWidth = sw,
                screenHeight = sh,
                pressure = pressure,
                actionButton = actionButton,
                buttons = buttons
            )
        )
    }

    override fun sendScroll(x: Int, y: Int, hScroll: Float, vScroll: Float, buttons: Int) {
        val sw = videoWidth
        val sh = videoHeight
        if (sw <= 0 || sh <= 0) return
        sendControl(
            ScrcpyProtocol.encodeInjectScrollEvent(
                x = x.coerceIn(0, (sw - 1).coerceAtLeast(0)),
                y = y.coerceIn(0, (sh - 1).coerceAtLeast(0)),
                screenWidth = sw,
                screenHeight = sh,
                hScroll = hScroll,
                vScroll = vScroll,
                buttons = buttons
            )
        )
    }

    override fun sendKey(action: Int, keyCode: Int, repeat: Int, metaState: Int) {
        sendControl(ScrcpyProtocol.encodeInjectKeycode(action, keyCode, repeat, metaState))
    }

    override fun sendKeyPress(keyCode: Int, metaState: Int) {
        if (keyCode == KeyEvent.KEYCODE_BACK ||
            keyCode == KeyEvent.KEYCODE_HOME ||
            keyCode == KeyEvent.KEYCODE_APP_SWITCH
        ) {
            sendKey(KeyEvent.ACTION_DOWN, keyCode, 0, metaState)
            Thread({
                try {
                    Thread.sleep(25)
                } catch (_: InterruptedException) {
                }
                if (!closed.get()) {
                    sendKey(KeyEvent.ACTION_UP, keyCode, 0, metaState)
                }
            }, "scrcpy-key-up").start()
        } else {
            sendKey(KeyEvent.ACTION_DOWN, keyCode, 0, metaState)
            sendKey(KeyEvent.ACTION_UP, keyCode, 0, metaState)
        }
    }

    fun sendPowerKey() = sendKeyPress(KeyEvent.KEYCODE_POWER)

    fun sendVolumeKey(up: Boolean) = sendKeyPress(
        if (up) KeyEvent.KEYCODE_VOLUME_UP else KeyEvent.KEYCODE_VOLUME_DOWN
    )

    override fun sendText(text: String) {
        if (text.isNotEmpty()) {
            sendControl(ScrcpyProtocol.encodeInjectText(text))
        }
    }

    override fun sendBackOrWake() {
        if (displayMode.usesVirtualDisplay) {
            // On Android 14-17 virtual displays, TYPE_BACK_OR_SCREEN_ON checks PowerManager.isDisplayInteractive(vdId),
            // which can return false and inject KEYCODE_POWER instead of KEYCODE_BACK!
            // Inject direct KEYCODE_BACK with a 25ms hold so Predictive Back / OnBackInvokedDispatcher always triggers.
            DiagnosticLogBuffer.i(TAG, "Injecting direct KEYCODE_BACK on virtual display (${displayMode.id})")
            sendKeyPress(KeyEvent.KEYCODE_BACK)
        } else {
            sendControl(ScrcpyProtocol.encodeBackOrScreenOn(KeyEvent.ACTION_DOWN))
            sendControl(ScrcpyProtocol.encodeBackOrScreenOn(KeyEvent.ACTION_UP))
        }
    }

    override fun expandNotifications() {
        sendControl(ScrcpyProtocol.encodeEmpty(ScrcpyProtocol.TYPE_EXPAND_NOTIFICATION_PANEL))
    }

    fun collapsePanels() {
        sendControl(ScrcpyProtocol.encodeEmpty(ScrcpyProtocol.TYPE_COLLAPSE_PANELS))
    }

    override fun rotateDevice() {
        sendControl(ScrcpyProtocol.encodeEmpty(ScrcpyProtocol.TYPE_ROTATE_DEVICE))
    }

    fun resetVideo() {
        sendControl(ScrcpyProtocol.encodeEmpty(ScrcpyProtocol.TYPE_RESET_VIDEO))
    }

    fun setDisplayPower(on: Boolean) {
        deviceScreenPowerOn = on
        sendControl(ScrcpyProtocol.encodeSetDisplayPower(on))
    }

    fun requestPhoneClipboard(copyKey: Int = ScrcpyProtocol.COPY_KEY_NONE) {
        sendControl(ScrcpyProtocol.encodeGetClipboard(copyKey))
    }

    fun setPhoneClipboard(text: String, paste: Boolean = false) {
        val seq = clipboardSeq.getAndIncrement()
        sendControl(ScrcpyProtocol.encodeSetClipboard(seq, text, paste))
    }

    fun startApp(packageName: String) {
        sendControl(ScrcpyProtocol.encodeStartApp(packageName))
    }

    fun resizeVirtualDisplay(width: Int, height: Int) {
        if (virtualDisplaySpec?.flexDisplay == true) {
            val alignedW = (width.coerceIn(320, 2560) / 16) * 16
            val alignedH = (height.coerceIn(320, 2560) / 16) * 16
            DiagnosticLogBuffer.i(TAG, "TYPE_RESIZE_DISPLAY -> ${alignedW}x$alignedH")
            sendControl(ScrcpyProtocol.encodeResizeDisplay(alignedW, alignedH))
        }
    }

    override fun close() {
        closeWithReason(null)
    }

    private fun closeWithReason(reason: String?) {
        if (!closed.compareAndSet(false, true)) return
        if (!deviceScreenPowerOn && controlChannel != null && shouldRestorePowerOnClose()) {
            deviceScreenPowerOn = true
            controlQueue.offer(ScrcpyProtocol.encodeSetDisplayPower(true))
            controlQueue.offer(POISON_PILL)
            try {
                controlWriteThread?.join(150L)
            } catch (_: InterruptedException) {
            }
        } else {
            controlQueue.offer(POISON_PILL)
        }
        videoDecoder.stop()
        audioPlayer.stop()
        try {
            directBridgeBundle?.close()
        } catch (_: Exception) {
        }
        directBridgeBundle = null
        listOf(controlChannel, audioChannel, videoChannel, serverShellChannel).forEach { ch ->
            try {
                ch?.close()
            } catch (_: Exception) {
            }
        }
        controlWriteThread?.interrupt()
        controlReadThread?.interrupt()
        serverLogThread?.interrupt()
        onSessionClosed(reason)
    }

    companion object {
        private const val TAG = "ScrcpySession"
        private val POISON_PILL = ByteArray(0)
        private val IPV4_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
    }
}
