package com.foldlink.app.companion

import com.foldlink.app.util.DiagnosticLogBuffer
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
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

enum class PhoneNotifKind {
    NORMAL,
    SILENT,
    MEDIA,
    CALL,
    PROGRESS,
    PINNED,
    SUMMARY
}

data class NotifMessageEntry(
    val sender: String,
    val text: String,
    val timeMs: Long,
    val senderIconB64: String? = null
)

data class PhoneMediaMetadata(
    val title: String = "",
    val artist: String = "",
    val album: String? = null,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val positionAgeMs: Long = 0L,
    val playbackState: Int = 0,
    val playbackSpeed: Float = 1f,
    val actionsMask: Long = 0L,
    val artB64: String? = null,
    val hasArt: Boolean? = null,
    val artCleared: Boolean = false
)

data class NotifProgress(
    val value: Int,
    val max: Int,
    val indeterminate: Boolean
)

data class NotifRemoteInput(
    val resultKey: String,
    val label: String,
    val choices: List<String> = emptyList()
)

data class NotifAction(
    val index: Int,
    val title: String,
    val iconB64: String? = null,
    val semanticAction: Int = 0,
    val showsUi: Boolean = false,
    val remoteInput: NotifRemoteInput? = null
)

data class PhoneNotification(
    val key: String,
    val pkg: String,
    val appName: String,
    val groupKey: String = "",
    val sortKey: String? = null,
    val kind: PhoneNotifKind = PhoneNotifKind.NORMAL,
    val isSilent: Boolean = false,
    val isOngoing: Boolean = false,
    val isCellularCall: Boolean = false,
    val isGroupSummary: Boolean = false,
    val isSyncSnapshot: Boolean = false,
    val whenMs: Long = 0L,
    val showWhen: Boolean = true,
    val chronometer: Boolean = false,
    val chronometerCountDown: Boolean = false,
    val accentColor: Int = 0,
    val visibility: Int = 0,
    val title: String = "",
    val text: String = "",
    val bigText: String? = null,
    val subText: String? = null,
    val summaryText: String? = null,
    val inboxLines: List<String> = emptyList(),
    val conversationTitle: String? = null,
    val isGroupConv: Boolean = false,
    val messages: List<NotifMessageEntry> = emptyList(),
    val progress: NotifProgress? = null,
    val smallIconB64: String? = null,
    val largeIconB64: String? = null,
    val bigPicB64: String? = null,
    val actions: List<NotifAction> = emptyList(),
    val smallIconIsMask: Boolean = false,
    val media: PhoneMediaMetadata? = null
)

data class NotifAppIcon(
    val pkg: String,
    val appName: String,
    val iconB64: String
)

data class NotifRemoved(
    val key: String,
    val pkg: String,
    val reason: Int
)

data class NotifActionResult(
    val key: String,
    val ok: Boolean,
    val error: String? = null
)

data class NotifAccessState(
    val listenerGranted: Boolean = false,
    val syncEnabled: Boolean = true
)

sealed class CompanionNotifEvent {
    data class AppIcon(val icon: NotifAppIcon) : CompanionNotifEvent()
    data object SyncStart : CompanionNotifEvent()
    data class Post(val notification: PhoneNotification) : CompanionNotifEvent()
    data class Removed(val removed: NotifRemoved) : CompanionNotifEvent()
    data class SyncEnd(val activeKeys: List<String>) : CompanionNotifEvent()
    data class ActionResult(val result: NotifActionResult) : CompanionNotifEvent()
    data class AccessState(val state: NotifAccessState) : CompanionNotifEvent()
}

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

    data class NotifAppIconMsg(val icon: NotifAppIcon) : CompanionMessage()
    data object NotifSyncStart : CompanionMessage()
    data class NotifPost(val notification: PhoneNotification) : CompanionMessage()
    data class NotifRemovedMsg(val removed: NotifRemoved) : CompanionMessage()
    data class NotifSyncEnd(val activeKeys: List<String>) : CompanionMessage()
    data class NotifActionResultMsg(val result: NotifActionResult) : CompanionMessage()
    data class NotifAccessStateMsg(val state: NotifAccessState) : CompanionMessage()
}

/**
 * LAN TCP client on Googlebook OS connecting to FoldLink Companion (:companion) running on the
 * Galaxy Z Fold 8 / Android phone (port 27185). Provides official PackageManager icons,
 * live call state + Answer/End/Speaker control, foreground-app handoff events, and
 * bidirectional Notification Sync.
 */
class CompanionClient {

    private val running = AtomicBoolean(false)
    private val writeLock = Any()
    private val txExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "FoldLink-CompanionTx").apply {
            isDaemon = true
        }
    }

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

    private val _notifAccessState = MutableStateFlow(NotifAccessState())
    val notifAccessState: StateFlow<NotifAccessState> = _notifAccessState.asStateFlow()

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

    private val _notifEvents = MutableSharedFlow<CompanionNotifEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val notifEvents: SharedFlow<CompanionNotifEvent> = _notifEvents.asSharedFlow()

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

    fun sendNotifSyncConfig(
        enabled: Boolean,
        excludeSensitive: Boolean,
        cachedIconPkgs: Collection<String>
    ) {
        sendCommand(JSONObject().apply {
            put("cmd", "NOTIF_SYNC_CONFIG")
            put("enabled", enabled)
            put("excludeSensitive", excludeSensitive)
            put("cachedIconPkgs", JSONArray().apply {
                cachedIconPkgs.forEach { put(it) }
            })
        })
    }

    fun sendNotifSyncRequest() {
        sendCommand(JSONObject().apply {
            put("cmd", "NOTIF_SYNC_REQUEST")
        })
    }

    fun sendNotifAction(
        key: String,
        actionIndex: Int,
        replyText: String? = null,
        displayId: Int? = null
    ) {
        sendCommand(JSONObject().apply {
            put("cmd", "NOTIF_ACTION")
            put("key", key)
            put("actionIndex", actionIndex)
            if (replyText != null) {
                put("replyText", replyText)
            }
            if (displayId != null && displayId >= 0) {
                put("displayId", displayId)
            }
        })
    }

    fun sendNotifDismiss(key: String) {
        sendCommand(JSONObject().apply {
            put("cmd", "NOTIF_DISMISS")
            put("key", key)
        })
    }

    fun sendNotifOpen(key: String, displayId: Int? = null) {
        sendCommand(JSONObject().apply {
            put("cmd", "NOTIF_OPEN")
            put("key", key)
            if (displayId != null && displayId >= 0) {
                put("displayId", displayId)
            }
        })
    }

    fun sendNotifMediaControl(key: String, action: String, positionMs: Long? = null) {
        sendCommand(buildNotifMediaControlCommand(key, action, positionMs))
    }

    private fun runLoop(host: String, port: Int) {
        val pendingApps = mutableListOf<CompanionAppEntry>()
        while (running.get()) {
            try {
                val sock = Socket()
                sock.connect(InetSocketAddress(host, port), 3500)
                sock.tcpNoDelay = true
                socket = sock
                synchronized(writeLock) {
                    writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))
                }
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

                        is CompanionMessage.NotifAppIconMsg -> {
                            _notifEvents.tryEmit(CompanionNotifEvent.AppIcon(msg.icon))
                        }

                        is CompanionMessage.NotifSyncStart -> {
                            _notifEvents.tryEmit(CompanionNotifEvent.SyncStart)
                        }

                        is CompanionMessage.NotifPost -> {
                            _notifEvents.tryEmit(CompanionNotifEvent.Post(msg.notification))
                        }

                        is CompanionMessage.NotifRemovedMsg -> {
                            _notifEvents.tryEmit(CompanionNotifEvent.Removed(msg.removed))
                        }

                        is CompanionMessage.NotifSyncEnd -> {
                            _notifEvents.tryEmit(CompanionNotifEvent.SyncEnd(msg.activeKeys))
                        }

                        is CompanionMessage.NotifActionResultMsg -> {
                            _notifEvents.tryEmit(CompanionNotifEvent.ActionResult(msg.result))
                        }

                        is CompanionMessage.NotifAccessStateMsg -> {
                            _notifAccessState.value = msg.state
                            _notifEvents.tryEmit(CompanionNotifEvent.AccessState(msg.state))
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
        txExecutor.execute {
            synchronized(writeLock) {
                try {
                    val w = writer ?: return@synchronized
                    w.write(line)
                    w.newLine()
                    w.flush()
                } catch (_: Exception) {
                }
            }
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
                    val did = obj.optNullableString("did")?.trim()?.takeIf { it.isNotBlank() }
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

                "NOTIF_APP_ICON" -> {
                    val pkg = obj.optString("pkg")
                    val iconB64 = obj.optString("iconB64", "")
                    if (pkg.isBlank()) return null
                    CompanionMessage.NotifAppIconMsg(
                        NotifAppIcon(
                            pkg = pkg,
                            appName = obj.optString("appName", pkg).ifBlank { pkg },
                            iconB64 = iconB64
                        )
                    )
                }

                "NOTIF_SYNC_START" -> CompanionMessage.NotifSyncStart

                "NOTIF_POST" -> parseNotifPost(obj)?.let { CompanionMessage.NotifPost(it) }

                "NOTIF_REMOVED" -> {
                    val key = obj.optString("key")
                    if (key.isBlank()) return null
                    CompanionMessage.NotifRemovedMsg(
                        NotifRemoved(
                            key = key,
                            pkg = obj.optString("pkg", ""),
                            reason = obj.optInt("reason", 0)
                        )
                    )
                }

                "NOTIF_SYNC_END" -> {
                    val arr = obj.optJSONArray("activeKeys")
                    val keys = buildList {
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val k = arr.optString(i, "")
                                if (k.isNotBlank()) add(k)
                            }
                        }
                    }
                    CompanionMessage.NotifSyncEnd(keys)
                }

                "NOTIF_ACTION_RESULT" -> {
                    val key = obj.optString("key")
                    if (key.isBlank()) return null
                    CompanionMessage.NotifActionResultMsg(
                        NotifActionResult(
                            key = key,
                            ok = obj.optBoolean("ok", false),
                            error = obj.optNullableString("err")
                        )
                    )
                }

                "NOTIF_ACCESS_STATE" -> CompanionMessage.NotifAccessStateMsg(
                    NotifAccessState(
                        listenerGranted = obj.optBoolean("listenerGranted", false),
                        syncEnabled = obj.optBoolean("syncEnabled", true)
                    )
                )

                else -> null
            }
        }

        private fun parseNotifPost(obj: JSONObject): PhoneNotification? {
            val key = obj.optString("key")
            val pkg = obj.optString("pkg")
            if (key.isBlank() || pkg.isBlank()) return null

            val kindStr = obj.optString("kind", "NORMAL").uppercase()
            val kind = PhoneNotifKind.entries.firstOrNull { it.name == kindStr } ?: PhoneNotifKind.NORMAL

            val inboxLines = buildList {
                val arr = obj.optJSONArray("inboxLines")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val line = arr.optString(i, "")
                        if (line.isNotEmpty()) add(line)
                    }
                }
            }

            val messages = buildList {
                val arr = obj.optJSONArray("messages")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        add(
                            NotifMessageEntry(
                                sender = m.optString("sender", ""),
                                text = m.optString("text", ""),
                                timeMs = m.optLong("timeMs", 0L),
                                senderIconB64 = m.optNullableString("senderIconB64")
                            )
                        )
                    }
                }
            }

            val progressObj = obj.optJSONObject("progress")
            val progress = if (progressObj != null) {
                NotifProgress(
                    value = progressObj.optInt("val", 0),
                    max = progressObj.optInt("max", 0),
                    indeterminate = progressObj.optBoolean("indeterminate", false)
                )
            } else {
                null
            }

            val actions = buildList {
                val arr = obj.optJSONArray("actions")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val a = arr.optJSONObject(i) ?: continue
                        val riObj = a.optJSONObject("remoteInput")
                        val remoteInput = if (riObj != null) {
                            val choicesArr = riObj.optJSONArray("choices")
                            val choices = buildList {
                                if (choicesArr != null) {
                                    for (j in 0 until choicesArr.length()) {
                                        val c = choicesArr.optString(j, "")
                                        if (c.isNotEmpty()) add(c)
                                    }
                                }
                            }
                            val resultKey = riObj.optString("resultKey", "")
                            if (resultKey.isNotBlank()) {
                                NotifRemoteInput(
                                    resultKey = resultKey,
                                    label = riObj.optString("label", ""),
                                    choices = choices
                                )
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                        add(
                            NotifAction(
                                index = a.optInt("index", i),
                                title = a.optString("title", ""),
                                iconB64 = a.optNullableString("iconB64"),
                                semanticAction = a.optInt("semanticAction", 0),
                                showsUi = a.optBoolean("showsUi", false),
                                remoteInput = remoteInput
                            )
                        )
                    }
                }
            }

            val mediaObj = obj.optJSONObject("media")
            val media = if (mediaObj != null) {
                PhoneMediaMetadata(
                    title = mediaObj.optString("title", ""),
                    artist = mediaObj.optString("artist", ""),
                    album = mediaObj.optNullableString("album"),
                    durationMs = mediaObj.optLong("durationMs", 0L),
                    positionMs = mediaObj.optLong("positionMs", 0L),
                    positionAgeMs = mediaObj.optLong("positionAgeMs", 0L).coerceAtLeast(0L),
                    playbackState = mediaObj.optInt("playbackState", 0),
                    playbackSpeed = mediaObj.optDouble("playbackSpeed", 1.0).toFloat(),
                    actionsMask = mediaObj.optLong("actionsMask", 0L),
                    artB64 = mediaObj.optNullableString("artB64"),
                    hasArt = if (mediaObj.has("hasArt") && !mediaObj.isNull("hasArt")) mediaObj.optBoolean("hasArt") else null,
                    artCleared = mediaObj.optBoolean("artCleared", false)
                )
            } else {
                null
            }

            return PhoneNotification(
                key = key,
                pkg = pkg,
                appName = obj.optString("appName", pkg).ifBlank { pkg },
                groupKey = obj.optString("groupKey", ""),
                sortKey = obj.optNullableString("sortKey"),
                kind = kind,
                isSilent = obj.optBoolean("isSilent", false),
                isOngoing = obj.optBoolean("isOngoing", false),
                isCellularCall = obj.optBoolean("isCellularCall", false),
                isGroupSummary = obj.optBoolean("isGroupSummary", false),
                isSyncSnapshot = obj.optBoolean("isSyncSnapshot", false),
                whenMs = obj.optLong("whenMs", 0L),
                showWhen = obj.optBoolean("showWhen", true),
                chronometer = obj.optBoolean("chronometer", false),
                chronometerCountDown = obj.optBoolean("chronometerCountDown", false),
                accentColor = obj.optInt("accentColor", 0),
                visibility = obj.optInt("visibility", 0),
                title = obj.optString("title", ""),
                text = obj.optString("text", ""),
                bigText = obj.optNullableString("bigText"),
                subText = obj.optNullableString("subText"),
                summaryText = obj.optNullableString("summaryText"),
                inboxLines = inboxLines,
                conversationTitle = obj.optNullableString("conversationTitle"),
                isGroupConv = obj.optBoolean("isGroupConv", false),
                messages = messages,
                progress = progress,
                smallIconB64 = obj.optNullableString("smallIconB64"),
                largeIconB64 = obj.optNullableString("largeIconB64"),
                bigPicB64 = obj.optNullableString("bigPicB64"),
                actions = actions,
                smallIconIsMask = obj.optBoolean("smallIconIsMask", false),
                media = media
            )
        }

        fun buildNotifMediaControlCommand(
            key: String,
            action: String,
            positionMs: Long? = null
        ): JSONObject {
            return JSONObject().apply {
                put("cmd", "NOTIF_MEDIA_CONTROL")
                put("key", key)
                put("action", action)
                if (positionMs != null) {
                    put("positionMs", positionMs)
                }
            }
        }

        private fun JSONObject.optNullableString(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return optString(key, "").takeIf { it.isNotEmpty() }
        }
    }
}
