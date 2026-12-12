package com.foldlink.app.scrcpy

import android.content.Context
import com.foldlink.app.adb.AdbChannel
import com.foldlink.app.adb.AdbClient
import com.foldlink.app.adb.AdbTransportType
import com.foldlink.app.device.DeviceProfile
import com.foldlink.app.util.DiagnosticLogBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Dedicated persistent background audio-only scrcpy v5.0.1 bridge (`video=false, audio=true,
 * control=false, audio_source=output`).
 *
 * v4.0.0 Wi-Fi latency optimizations:
 * - Uses compressed AAC 128 kbps (`audio_codec=aac`) instead of 1,536 kbps raw PCM (12x less Wi-Fi airtime!).
 * - Connects over its own dedicated Direct LAN TCP socket on Wi-Fi (with ADB fallback) so audio
 *   NEVER competes with video frames or mouse/touch control over ADB!
 */
class ScrcpyAudioBridge(private val context: Context) : Closeable {

    private val active = AtomicBoolean(false)
    private val audioPlayer = ScrcpyAudioPlayer(
        onStopped = {
            _isStreaming.value = false
            active.set(false)
        }
    )

    private val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    @Volatile
    private var serverShellChannel: AdbChannel? = null

    @Volatile
    private var directBridgeBundle: DirectBridgeClient.DirectBridgeBundle? = null

    @Volatile
    private var audioChannel: AdbChannel? = null

    private var serverLogThread: Thread? = null
    private var startThread: Thread? = null

    fun setMuted(muted: Boolean) {
        _isMuted.value = muted
        audioPlayer.setMuted(muted)
    }

    fun start(adbClient: AdbClient, profile: DeviceProfile, useDirectLan: Boolean = true) {
        if (profile.sdkInt < 30) {
            DiagnosticLogBuffer.w(TAG, "Audio forwarding requiere Android 11+ (SDK ${profile.sdkInt})")
            return
        }
        stop()
        if (!active.compareAndSet(false, true)) return

        startThread = Thread({
            try {
                val scid = Random.nextInt(1, 0x7FFF_FFFE)
                val scidHex = String.format("%08x", scid)
                val socketName = "localabstract:scrcpy_$scidHex"
                val jarPath = ScrcpyServerDeployer.prepareSessionServer(context, adbClient, scidHex)
                val useCleanup = jarPath != ScrcpyServerDeployer.REMOTE_SERVER_PATH
                val cmd = buildAudioServerCommand(jarPath, scidHex, useCleanup)

                DiagnosticLogBuffer.i(TAG, "Iniciando puente de audio AAC 128k (scid=$scidHex cleanup=$useCleanup)")
                val shellCh = adbClient.openStream("shell:$cmd")
                serverShellChannel = shellCh

                serverLogThread = Thread({
                    try {
                        shellCh.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (line.contains("ERROR", ignoreCase = true) || line.contains("WARN", ignoreCase = true)) {
                                    DiagnosticLogBuffer.w(TAG, "[audio:$scidHex] $line")
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }, "FoldLink-AudioSrvLog-$scidHex").apply {
                    isDaemon = true
                    start()
                }

                val directIp = if (useDirectLan && adbClient.transportType != AdbTransportType.USB) {
                    val endpointIp = adbClient.endpointLabel.substringBefore(':').trim()
                        .takeIf { IPV4_REGEX.matches(it) }
                    val profileIp = profile.ipAddress?.trim()
                        ?.takeIf { IPV4_REGEX.matches(it) }
                    endpointIp ?: profileIp
                } else {
                    null
                }

                val bundle = if (directIp != null) {
                    DirectBridgeClient.tryOpenDirectChannels(
                        context = context,
                        adbClient = adbClient,
                        phoneIp = directIp,
                        scidHex = scidHex,
                        channelCount = 1
                    )
                } else {
                    null
                }

                val audCh = if (bundle != null && bundle.channels.isNotEmpty()) {
                    directBridgeBundle = bundle
                    bundle.channels[0]
                } else if (directIp != null) {
                    // DirectBridge may have consumed scrcpy-server's socket before failing;
                    // restart scrcpy-server with a fresh scid for clean ADB fallback.
                    try {
                        shellCh.close()
                    } catch (_: Exception) {
                    }
                    serverLogThread?.interrupt()
                    val fallbackScid = Random.nextInt(1, 0x7FFF_FFFE)
                    val fallbackScidHex = String.format("%08x", fallbackScid)
                    val fallbackSocket = "localabstract:scrcpy_$fallbackScidHex"
                    val fallbackJar = ScrcpyServerDeployer.prepareSessionServer(context, adbClient, fallbackScidHex)
                    val fallbackCleanup = fallbackJar != ScrcpyServerDeployer.REMOTE_SERVER_PATH
                    val fallbackCmd = buildAudioServerCommand(fallbackJar, fallbackScidHex, fallbackCleanup)
                    val fallbackShell = adbClient.openStream("shell:$fallbackCmd")
                    serverShellChannel = fallbackShell
                    connectWithRetry(adbClient, fallbackSocket)
                } else {
                    connectWithRetry(adbClient, socketName)
                }

                if (!active.get()) {
                    audCh.close()
                    return@Thread
                }
                audioChannel = audCh

                val devName = ScrcpyProtocol.readDeviceName(audCh.inputStream)
                DiagnosticLogBuffer.i(
                    TAG,
                    "Audio AAC activo (${if (bundle != null) "⚡ LAN Direct" else "ADB"}: $devName -> Googlebook)"
                )
                audioPlayer.setMuted(_isMuted.value)
                _isStreaming.value = true
                audioPlayer.start(audCh.inputStream)
            } catch (e: Exception) {
                if (active.get()) {
                    DiagnosticLogBuffer.w(TAG, "Puente de audio detenido: ${e.message}")
                    stop()
                }
            }
        }, "FoldLink-AudioBridgeStart").apply {
            isDaemon = true
            start()
        }
    }

    @Throws(IOException::class)
    private fun connectWithRetry(adbClient: AdbClient, socketName: String): AdbChannel {
        val deadline = System.currentTimeMillis() + 8_000L
        var lastErr: Exception? = null
        while (System.currentTimeMillis() < deadline && active.get()) {
            try {
                val ch = adbClient.openStream(socketName)
                val dummy = ch.inputStream.read()
                if (dummy < 0) {
                    ch.close()
                    Thread.sleep(60)
                    continue
                }
                return ch
            } catch (e: Exception) {
                lastErr = e
                try {
                    Thread.sleep(80)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Audio bridge interrupted")
                }
            }
        }
        throw IOException("No se pudo abrir el canal de audio (${lastErr?.message ?: "timeout"})")
    }

    fun stop() {
        active.set(false)
        _isStreaming.value = false
        audioPlayer.stop()
        try {
            directBridgeBundle?.close()
        } catch (_: Exception) {
        }
        directBridgeBundle = null
        try {
            audioChannel?.close()
        } catch (_: Exception) {
        }
        audioChannel = null
        try {
            serverShellChannel?.close()
        } catch (_: Exception) {
        }
        serverShellChannel = null
        serverLogThread?.interrupt()
        startThread?.interrupt()
    }

    override fun close() {
        stop()
    }

    companion object {
        private const val TAG = "ScrcpyAudioBridge"
        private val IPV4_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")

        fun buildAudioServerCommand(jarPath: String, scidHex: String, useCleanup: Boolean): String {
            return listOf(
                "CLASSPATH=$jarPath",
                "app_process", "/",
                "com.genymobile.scrcpy.Server", ScrcpyServerDeployer.SERVER_VERSION,
                "scid=$scidHex",
                "log_level=warn",
                "tunnel_forward=true",
                "send_dummy_byte=true",
                "send_device_meta=true",
                "send_stream_meta=true",
                "send_frame_meta=true",
                "video=false",
                "audio=true",
                "control=false",
                "audio_codec=aac",
                "audio_bit_rate=128000",
                "audio_source=output",
                "cleanup=$useCleanup"
            ).joinToString(" ")
        }
    }
}
