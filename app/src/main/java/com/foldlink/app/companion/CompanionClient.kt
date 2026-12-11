package com.foldlink.app.companion

import com.foldlink.app.util.DiagnosticLogBuffer
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

enum class PhoneCallState {
    IDLE,
    RINGING,
    OFFHOOK
}

data class CallStatus(
    val state: PhoneCallState = PhoneCallState.IDLE,
    val speakerOn: Boolean = false,
    val callAccessGranted: Boolean = false
)

data class CompanionAppEntry(
    val packageName: String,
    val name: String,
    val isSystem: Boolean,
    val iconBase64: String
)

sealed class CompanionMessage {
    data class Pong(
        val model: String,
        val sdk: Int,
        val callAccess: Boolean,
        val deviceId: String? = null
    ) : CompanionMessage()
    data class AppItem(val app: CompanionAppEntry) : CompanionMessage()
    data object AppsEnd : CompanionMessage()
    data class CallStateUpdate(val status: CallStatus) : CompanionMessage()
    data class CallActionResult(val action: String, val ok: Boolean) : CompanionMessage()
    data class ForegroundApp(val packageName: String) : CompanionMessage()
}

/**
 * LAN TCP client on Googlebook OS connecting to FoldLink Companion (:companion) running on the
 * Galaxy Z Fold 8 / Android phone (port 27185). Provides official PackageManager icons,
 * live call state + Answer/End/Speaker control, and foreground-app handoff events.
 */
class CompanionClient {

    private val running = AtomicBoolean(false)
    private val writeLock = Any()

    @Volatile
    private var targetHost: String? = null

    @Volatile
    private var targetPort: Int = DEFAULT_PORT

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var writer: BufferedWriter? = null

    private var workerThread: Thread? = null

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _callStatus = MutableStateFlow(CallStatus())
    val callStatus: StateFlow<CallStatus> = _callStatus.asStateFlow()

    private val _remoteDeviceId = MutableStateFlow<String?>(null)
    val remoteDeviceId: StateFlow<String?> = _remoteDeviceId.asStateFlow()

    private val _foregroundAppEvents = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val foregroundAppEvents: SharedFlow<String> = _foregroundAppEvents.asSharedFlow()

    private val _appsCatalogEvents = MutableSharedFlow<List<CompanionAppEntry>>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val appsCatalogEvents: SharedFlow<List<CompanionAppEntry>> = _appsCatalogEvents.asSharedFlow()

    fun connect(host: String, port: Int = DEFAULT_PORT) {
        val clean = host.trim()
        if (clean.isBlank()) return
        if (running.get() && targetHost == clean && targetPort == port && _isConnected.value) return
        disconnect()
        targetHost = clean
        targetPort = port
        running.set(true)

        workerThread = Thread({
            runLoop(clean, port)
        }, "FoldLink-CompanionClient").apply {
            isDaemon = true
            start()
        }
    }

    fun disconnect() {
        running.set(false)
        targetHost = null
        closeSocket()
        workerThread?.interrupt()
        workerThread = null
        _isConnected.value = false
        _callStatus.value = CallStatus()
        _remoteDeviceId.value = null
    }

    fun requestApps() {
        sendCommand(JSONObject().apply { put("cmd", "GET_APPS") })
    }

    fun requestCallState() {
        sendCommand(JSONObject().apply { put("cmd", "GET_CALL_STATE") })
    }

    fun sendAnswerCall() {
        sendCommand(JSONObject().apply { put("cmd", "ANSWER_CALL") })
    }

    fun sendEndCall() {
        sendCommand(JSONObject().apply { put("cmd", "END_CALL") })
    }

    fun sendSetCallSpeaker(enabled: Boolean) {
        sendCommand(JSONObject().apply {
            put("cmd", "SET_CALL_SPEAKER")
            put("enabled", enabled)
        })
    }

    fun sendShowCastAod(hostName: String, statusLine: String) {
        sendCommand(JSONObject().apply {
            put("cmd", "SET_CAST_AOD")
            put("host", hostName)
            put("status", statusLine)
        })
    }

    fun sendHideCastAod() {
        sendCommand(JSONObject().apply {
            put("cmd", "HIDE_CAST_AOD")
        })
    }

    private fun runLoop(host: String, port: Int) {
        val pendingApps = mutableListOf<CompanionAppEntry>()
        while (running.get()) {
            try {
                val sock = Socket()
                sock.connect(InetSocketAddress(host, port), 3500)
                sock.tcpNoDelay = true
                socket = sock
                writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))
                _isConnected.value = true
                DiagnosticLogBuffer.i(TAG, "Companion conectado en $host:$port")

                sendCommand(JSONObject().apply { put("cmd", "PING") })
                sendCommand(JSONObject().apply { put("cmd", "GET_CALL_STATE") })
                sendCommand(JSONObject().apply { put("cmd", "GET_APPS") })

                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                while (running.get() && !sock.isClosed) {
                    val line = reader.readLine() ?: break
                    val msg = parseIncomingMessage(line) ?: continue
                    when (msg) {
                        is CompanionMessage.Pong -> {
                            _remoteDeviceId.value = msg.deviceId
                            _callStatus.value = _callStatus.value.copy(callAccessGranted = msg.callAccess)
                            DiagnosticLogBuffer.i(
                                TAG,
                                "Companion PONG model=${msg.model} sdk=${msg.sdk} callAccess=${msg.callAccess} did=${msg.deviceId ?: "-"}"
                            )
                        }

                        is CompanionMessage.AppItem -> {
                            pendingApps.add(msg.app)
                        }

                        is CompanionMessage.AppsEnd -> {
                            if (pendingApps.isNotEmpty()) {
                                val batch = pendingApps.toList()
                                pendingApps.clear()
                                DiagnosticLogBuffer.i(TAG, "Companion entregó ${batch.size} apps con iconos oficiales")
                                _appsCatalogEvents.tryEmit(batch)
                            }
                        }

                        is CompanionMessage.CallStateUpdate -> {
                            _callStatus.value = msg.status
                            DiagnosticLogBuffer.i(
                                TAG,
                                "Estado llamada móvil: ${msg.status.state} speaker=${msg.status.speakerOn}"
                            )
                        }

                        is CompanionMessage.CallActionResult -> {
                            DiagnosticLogBuffer.i(TAG, "Acción llamada ${msg.action}: ok=${msg.ok}")
                        }

                        is CompanionMessage.ForegroundApp -> {
                            _foregroundAppEvents.tryEmit(msg.packageName)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                pendingApps.clear()
                _isConnected.value = false
                _remoteDeviceId.value = null
                closeSocket()
            }

            if (running.get()) {
                try {
                    Thread.sleep(6000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun sendCommand(obj: JSONObject) {
        val line = obj.toString()
        Thread({
            synchronized(writeLock) {
                try {
                    val w = writer ?: return@synchronized
                    w.write(line)
                    w.newLine()
                    w.flush()
                } catch (_: Exception) {
                }
            }
        }, "FoldLink-CompanionTx").apply {
            isDaemon = true
            start()
        }
    }

    private fun closeSocket() {
        synchronized(writeLock) {
            writer = null
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
    }

    companion object {
        private const val TAG = "CompanionClient"
        const val DEFAULT_PORT = 27185

        fun parseIncomingMessage(rawJson: String): CompanionMessage? {
            val obj = try {
                JSONObject(rawJson)
            } catch (_: Exception) {
                return null
            }
            return when (obj.optString("type")) {
                "PONG" -> {
                    val did = if (!obj.has("did") || obj.isNull("did")) {
                        null
                    } else {
                        obj.optString("did", "").trim().takeIf { it.isNotBlank() }
                    }
                    CompanionMessage.Pong(
                        model = obj.optString("model", ""),
                        sdk = obj.optInt("sdk", 0),
                        callAccess = obj.optBoolean("callAccess", false),
                        deviceId = did
                    )
                }

                "APP" -> {
                    val pkg = obj.optString("pkg")
                    if (pkg.isBlank()) return null
                    CompanionMessage.AppItem(
                        CompanionAppEntry(
                            packageName = pkg,
                            name = obj.optString("name", pkg).ifBlank { pkg },
                            isSystem = obj.optBoolean("sys", false),
                            iconBase64 = obj.optString("icon", "")
                        )
                    )
                }

                "APPS_END" -> CompanionMessage.AppsEnd

                "CALL_STATE" -> {
                    val stateStr = obj.optString("state", "IDLE").uppercase()
                    val callState = when (stateStr) {
                        "RINGING" -> PhoneCallState.RINGING
                        "OFFHOOK" -> PhoneCallState.OFFHOOK
                        else -> PhoneCallState.IDLE
                    }
                    CompanionMessage.CallStateUpdate(
                        CallStatus(
                            state = callState,
                            speakerOn = obj.optBoolean("speakerOn", false),
                            callAccessGranted = obj.optBoolean("callAccess", false)
                        )
                    )
                }

                "CALL_ACTION_RESULT" -> CompanionMessage.CallActionResult(
                    action = obj.optString("action", ""),
                    ok = obj.optBoolean("ok", false)
                )

                "FOREGROUND_APP" -> {
                    val pkg = obj.optString("pkg")
                    if (pkg.isBlank()) return null
                    CompanionMessage.ForegroundApp(pkg)
                }

                else -> null
            }
        }
    }
}
