package com.foldlink.app

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowInsetsController
import androidx.core.view.WindowCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.HeadsetOff
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PhonelinkLock
import androidx.compose.material.icons.rounded.PhonelinkRing
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.SpeakerPhone
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface as M3Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.foldlink.app.companion.CallStatus
import com.foldlink.app.companion.PhoneCallState
import com.foldlink.app.device.DisplayMode
import com.foldlink.app.device.RemoteDisplayInfo
import com.foldlink.app.device.VirtualDisplaySpec
import com.foldlink.app.i18n.AppLanguage
import com.foldlink.app.i18n.LocalStrings
import com.foldlink.app.i18n.stringsFor
import com.foldlink.app.input.DesktopInputMapper
import com.foldlink.app.scrcpy.ScrcpyProtocol
import com.foldlink.app.scrcpy.ScrcpySession
import com.foldlink.app.ui.components.InteractivePhoneSurfaceView
import com.foldlink.app.ui.components.PhoneVideoSurface
import com.foldlink.app.ui.theme.ExpressiveIconButtonGroup
import com.foldlink.app.ui.theme.ExpressiveIconGroupAction
import com.foldlink.app.ui.theme.FoldLinkColors
import com.foldlink.app.ui.theme.FoldLinkTheme
import com.foldlink.app.util.DiagnosticLogBuffer
import com.foldlink.app.viewmodel.ConnectionStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent, resizable desktop window hosting:
 * - [DisplayMode.FREEFORM_APP]: Individual Phone Apps in freely resizable windows (--no-vd-system-decorations)
 * - [DisplayMode.NATIVE_MIRROR]: Physical Screen Mirror (auto fold/unfold + manual display selector + hardware keys)
 */
class CastWindowActivity : ComponentActivity() {

    private lateinit var controller: FoldLinkController

    private var windowKey: String = "default"
    private var windowTitle: String = "FoldLink"
    private var packageNameArg: String? = null
    private var iconPathArg: String? = null

    private var currentMode by mutableStateOf(DisplayMode.FREEFORM_APP)
    private var isLoading by mutableStateOf(true)
    private var hasRenderedFirstFrame by mutableStateOf(false)
    private var showProtectedContentHint by mutableStateOf(false)
    private var infoToastBanner by mutableStateOf<String?>(null)
    private var errorText by mutableStateOf<String?>(null)
    private var videoWidth by mutableIntStateOf(1248)
    private var videoHeight by mutableIntStateOf(1972)
    private var liveFps by mutableIntStateOf(0)
    private var liveDecodeMs by mutableIntStateOf(0)
    private var usingDirectLan by mutableStateOf(false)
    private var isMuted by mutableStateOf(false)
    private var isAudioActiveOnThisWindow by mutableStateOf(true)
    private var isPhoneScreenOff by mutableStateOf(false)
    private var showTopBar by mutableStateOf(true)
    private var captionBarHeightPx by mutableIntStateOf(0)
    private var captionStartPadPx by mutableIntStateOf(0)
    private var captionEndPadPx by mutableIntStateOf(0)
    private var selectedMirrorDisplayId by mutableStateOf<Int?>(null)

    @Volatile
    private var session: ScrcpySession? = null

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var surfaceViewRef: InteractivePhoneSurfaceView? = null

    private var hasStartedInitialSession = false
    private var viewportW = 0
    private var viewportH = 0
    private var lastSyncedViewportW = 0
    private var lastSyncedViewportH = 0
    private var activeSessionDpi = 0
    private var startSessionJob: Job? = null
    private var resizeJob: Job? = null
    private var secureCheckJob: Job? = null
    private var notifOpenJob: Job? = null

    private val pendingNotifKey = AtomicReference<String?>(null)

    private fun hostDensityDpi(): Int = resources.displayMetrics.densityDpi

    @Suppress("DEPRECATION")
    private fun hostScreenBoundsPx(): Pair<Int, Int> {
        val raw = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = windowManager.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val dm = android.util.DisplayMetrics()
                windowManager.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
        } catch (_: Exception) {
            0 to 0
        }
        if (raw.first > 0 && raw.second > 0) return raw
        val dm = resources.displayMetrics
        if (dm.widthPixels > 0 && dm.heightPixels > 0) return dm.widthPixels to dm.heightPixels
        return 1920 to 1080
    }

    private val inputMapper = DesktopInputMapper(
        sessionProvider = { session },
        onPasteRequested = { controller.clipboardSyncManager.pushCurrentHostClipboard(paste = true) },
        onCopyRequested = { isCut ->
            val key = if (isCut) ScrcpyProtocol.COPY_KEY_CUT else ScrcpyProtocol.COPY_KEY_COPY
            session?.requestPhoneClipboard(key)
        },
        onTogglePhoneScreenShortcut = { togglePhoneScreenPower() },
        emulateTouchProvider = { controller.state.value.settings.emulateTouchForMouse }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = (application as FoldLinkApplication).controller

        windowTitle = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "FoldLink"
        packageNameArg = intent.getStringExtra(EXTRA_PACKAGE_NAME)?.takeIf { it.isNotBlank() }
        iconPathArg = intent.getStringExtra(EXTRA_ICON_PATH)?.takeIf { it.isNotBlank() }
        val modeId = intent.getStringExtra(EXTRA_MODE_ID)
        currentMode = DisplayMode.entries.firstOrNull { it.id == modeId }
            ?: if (packageNameArg != null) DisplayMode.FREEFORM_APP else DisplayMode.NATIVE_MIRROR
        windowKey = intent.getStringExtra(EXTRA_WINDOW_KEY)?.takeIf { it.isNotBlank() }
            ?: packageNameArg
            ?: "mode:${currentMode.id}"
        pendingNotifKey.set(intent.getStringExtra(EXTRA_PENDING_NOTIF_KEY)?.takeIf { it.isNotBlank() })

        controller.registerWindow(windowKey, this)

        val profile = controller.state.value.deviceProfile
        val (screenW, screenH) = hostScreenBoundsPx()
        val initialSpec = profile?.resolveVirtualDisplaySpec(
            mode = currentMode,
            settings = controller.state.value.settings,
            hostDensityDpi = hostDensityDpi(),
            hostScreenWidthPx = screenW,
            hostScreenHeightPx = screenH
        )
        if (initialSpec != null) {
            videoWidth = initialSpec.width
            videoHeight = initialSpec.height
        } else if (currentMode == DisplayMode.NATIVE_MIRROR && profile != null &&
            profile.physicalWidth > 0 && profile.physicalHeight > 0
        ) {
            videoWidth = profile.physicalWidth
            videoHeight = profile.physicalHeight
        }

        applyGooglebookTaskDescription(windowTitle, controller.loadAppIconBitmap(iconPathArg))

        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 35) {
            window.insetsController?.setSystemBarsAppearance(
                WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND,
                WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
            )
        }
        window.decorView.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val cap = insets.getInsets(android.view.WindowInsets.Type.captionBar())
                captionBarHeightPx = cap.top
                if (Build.VERSION.SDK_INT >= 35 && cap.top > 0) {
                    val rects = insets.getBoundingRects(android.view.WindowInsets.Type.captionBar())
                    var leftPad = 0
                    var rightPad = 0
                    val midX = view.width / 2
                    for (r in rects) {
                        if (r.left < midX) {
                            if (r.right > leftPad) leftPad = r.right
                        } else {
                            val fromRight = (view.width - r.left).coerceAtLeast(0)
                            if (fromRight > rightPad) rightPad = fromRight
                        }
                    }
                    captionStartPadPx = leftPad
                    captionEndPadPx = rightPad
                } else {
                    captionStartPadPx = 0
                    captionEndPadPx = 0
                }
            }
            insets
        }

        setContent {
            val coreState by controller.state.collectAsStateWithLifecycle()
            val resolvedLang = AppLanguage.resolve(null)
            val appStrings = stringsFor(resolvedLang)
            val layoutDirection = if (resolvedLang.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr

            CompositionLocalProvider(
                LocalStrings provides appStrings,
                LocalLayoutDirection provides layoutDirection
            ) {
                FoldLinkTheme {
                    val isDisconnected = coreState.connectionStatus == ConnectionStatus.DISCONNECTED ||
                        coreState.connectionStatus == ConnectionStatus.RECONNECTING

                    CastWindowContent(
                        title = windowTitle,
                        isAppWindow = !packageNameArg.isNullOrBlank(),
                        mode = currentMode,
                        mirrorDisplayId = selectedMirrorDisplayId,
                        availableDisplays = coreState.remoteDisplays,
                        callStatus = coreState.callStatus,
                        isLoading = isLoading,
                        isDisconnected = isDisconnected,
                        isReconnecting = coreState.connectionStatus == ConnectionStatus.RECONNECTING,
                        showProtectedContentHint = showProtectedContentHint,
                        infoBanner = infoToastBanner,
                        errorText = errorText,
                        videoWidth = videoWidth,
                        videoHeight = videoHeight,
                        liveFps = liveFps,
                        liveDecodeMs = liveDecodeMs,
                        usingDirectLan = usingDirectLan,
                        isPersistentAudioOn = coreState.settings.audioEnabled,
                        isMuted = coreState.audioMuted || !coreState.audioStreaming,
                        isPhoneScreenOff = isPhoneScreenOff,
                        showTopBar = showTopBar,
                        captionBarHeightPx = captionBarHeightPx,
                        captionStartPadPx = captionStartPadPx,
                        captionEndPadPx = captionEndPadPx,
                        inputMapper = inputMapper,
                        onSurfaceAvailable = { surf ->
                            activeSurface = surf
                            val existing = session
                            if (existing != null) {
                                existing.attachSurface(surf)
                            } else {
                                tryStartInitialSession()
                            }
                        },
                        onSurfaceDestroyed = {
                            activeSurface = null
                            session?.attachSurface(null)
                        },
                        onSurfaceViewRef = { view -> surfaceViewRef = view },
                        onViewportResized = { w, h -> handleWindowResize(w, h) },
                        onToggleTopBar = { showTopBar = !showTopBar },
                        onBack = { session?.sendBackOrWake() },
                        onHome = { session?.sendKeyPress(KeyEvent.KEYCODE_HOME) },
                        onRecents = { session?.sendKeyPress(KeyEvent.KEYCODE_APP_SWITCH) },
                        onVolumeDown = { session?.sendVolumeKey(up = false) },
                        onVolumeUp = { session?.sendVolumeKey(up = true) },
                        onPowerKey = { session?.sendPowerKey() },
                        onSelectMirrorDisplay = { dispId -> selectMirrorDisplay(dispId) },
                        onRotate = { session?.rotateDevice() },
                        onTogglePersistentAudio = {
                            controller.updateSettings { it.copy(audioEnabled = !it.audioEnabled) }
                        },
                        onToggleMute = { controller.toggleAudioMuted() },
                        onToggleScreenOff = { togglePhoneScreenPower() },
                        onPaste = { controller.clipboardSyncManager.pushCurrentHostClipboard(paste = true) },
                        onAnswerCall = { controller.answerPhoneCall() },
                        onEndCall = { controller.endPhoneCall() },
                        onToggleCallSpeaker = { controller.toggleCallSpeaker() },
                        onRestartSession = { startSession(currentMode) },
                        onDismissInfo = { infoToastBanner = null }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val view = surfaceViewRef
        view?.requestFocus()
        val surf = activeSurface ?: view?.currentSurface()
        val active = session
        if (active != null && surf != null && surf.isValid) {
            active.attachSurface(surf)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            surfaceViewRef?.requestFocus()
            val active = session
            if (active != null && !hasRenderedFirstFrame) {
                active.resetVideo()
            }
        }
    }

    fun onConnectionRestored() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                errorText = null
                infoToastBanner = controller.currentStrings().connectionRestored
                startSession(currentMode)
            }
        }
    }

    fun closeDueToMobileHandoff(appTitle: String) {
        runOnUiThread {
            DiagnosticLogBuffer.i(TAG, "Closing window '$appTitle' due to mobile handoff")
            finishAndRemoveTask()
        }
    }

    private fun tryStartInitialSession() {
        if (hasStartedInitialSession) return
        if (activeSurface == null) return
        if (viewportW < 200 || viewportH < 200) {
            lifecycleScope.launch {
                delay(140)
                if (!hasStartedInitialSession && activeSurface != null) {
                    hasStartedInitialSession = true
                    startSession(currentMode)
                }
            }
            return
        }
        hasStartedInitialSession = true
        startSession(currentMode)
    }

    private fun selectMirrorDisplay(displayId: Int?) {
        selectedMirrorDisplayId = displayId
        if (currentMode == DisplayMode.NATIVE_MIRROR) {
            startSession(DisplayMode.NATIVE_MIRROR)
        }
    }

    @Suppress("DEPRECATION")
    private fun applyGooglebookTaskDescription(label: String, iconBitmap: Bitmap?) {
        title = label
        try {
            val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (iconBitmap != null) {
                    ActivityManager.TaskDescription(label, iconBitmap)
                } else {
                    ActivityManager.TaskDescription(label)
                }
            } else {
                ActivityManager.TaskDescription(label, iconBitmap)
            }
            setTaskDescription(desc)
        } catch (_: Exception) {
        }
    }

    private fun togglePhoneScreenPower() {
        val s = session ?: return
        val nextOn = !s.deviceScreenPowerOn
        s.setDisplayPower(nextOn)
        isPhoneScreenOff = !nextOn
    }

    private fun handleWindowResize(widthPx: Int, heightPx: Int) {
        if (widthPx < 240 || heightPx < 240) return
        viewportW = widthPx
        viewportH = heightPx

        if (!hasStartedInitialSession && activeSurface != null) {
            tryStartInitialSession()
            return
        }

        if (session == null || lastSyncedViewportW <= 0 || lastSyncedViewportH <= 0) return

        val deltaW = kotlin.math.abs(widthPx - lastSyncedViewportW)
        val deltaH = kotlin.math.abs(heightPx - lastSyncedViewportH)
        if (deltaW < 32 && deltaH < 32) return

        val immediate = deltaW >= 200 || deltaH >= 200

        if (currentMode == DisplayMode.FREEFORM_APP) {
            scheduleResizeToViewport(widthPx, heightPx, immediate = immediate)
            return
        }
    }

    private fun scheduleResizeToViewport(widthPx: Int, heightPx: Int, immediate: Boolean = false) {
        resizeJob?.cancel()
        if (immediate) {
            dispatchResizeNow(widthPx, heightPx)
            return
        }
        resizeJob = lifecycleScope.launch {
            delay(45)
            dispatchResizeNow(widthPx, heightPx)
        }
    }

    private fun dispatchResizeNow(widthPx: Int, heightPx: Int) {
        val active = session ?: return
        val profile = controller.state.value.deviceProfile ?: return
        val settings = controller.state.value.settings
        val (screenW, screenH) = hostScreenBoundsPx()
        val spec = profile.resolveVirtualDisplaySpec(
            mode = currentMode,
            settings = settings,
            viewportWidthPx = widthPx,
            viewportHeightPx = heightPx,
            hostDensityDpi = hostDensityDpi(),
            hostScreenWidthPx = screenW,
            hostScreenHeightPx = screenH
        ) ?: return

        lastSyncedViewportW = widthPx
        lastSyncedViewportH = heightPx

        if (!spec.flexDisplay || (activeSessionDpi > 0 && kotlin.math.abs(spec.dpi - activeSessionDpi) >= 24)) {
            DiagnosticLogBuffer.i(
                TAG,
                "Resize DPI/mode recalibration (${activeSessionDpi} -> ${spec.dpi} dpi) for ${widthPx}x$heightPx"
            )
            startSession(currentMode)
        } else {
            active.resizeVirtualDisplay(spec.width, spec.height)
        }
    }

    private fun startSession(mode: DisplayMode) {
        val client = controller.activeAdbClient
        val profile = controller.state.value.deviceProfile
        if (client == null || !client.isConnected || profile == null) {
            isLoading = false
            errorText = controller.currentStrings().noPhoneConnected
            return
        }

        startSessionJob?.cancel()
        startSessionJob = lifecycleScope.launch {
            isLoading = true
            hasRenderedFirstFrame = false
            showProtectedContentHint = false
            errorText = null
            liveFps = 0
            secureCheckJob?.cancel()

            val old = session
            session = null
            if (old != null) {
                controller.unregisterSession(old)
                withContext(Dispatchers.IO) {
                    try {
                        old.close()
                    } catch (_: Exception) {
                    }
                }
            }

            val startViewportW = viewportW
            val startViewportH = viewportH
            val settings = controller.state.value.settings
            val hostDpi = hostDensityDpi()
            val (screenW, screenH) = hostScreenBoundsPx()
            val vdSpec: VirtualDisplaySpec? = profile.resolveVirtualDisplaySpec(
                mode = mode,
                settings = settings,
                viewportWidthPx = startViewportW,
                viewportHeightPx = startViewportH,
                hostDensityDpi = hostDpi,
                hostScreenWidthPx = screenW,
                hostScreenHeightPx = screenH
            )
            activeSessionDpi = vdSpec?.dpi ?: 0
            DiagnosticLogBuffer.i(
                TAG,
                "Display calibration: mode=${mode.id} viewport=${startViewportW}x$startViewportH monitor=${screenW}x$screenH hostDpi=$hostDpi -> vd=${vdSpec?.width}x${vdSpec?.height}@${vdSpec?.dpi}dpi"
            )

            val isSingleAppWindow = !packageNameArg.isNullOrBlank()
            val newSession = ScrcpySession(
                context = applicationContext,
                adbClient = client,
                profile = profile,
                displayMode = mode,
                settings = settings,
                virtualDisplaySpec = vdSpec,
                initialAppPackage = packageNameArg,
                vdDestroyContent = isSingleAppWindow,
                enableAudio = false,
                targetDisplayId = if (mode == DisplayMode.NATIVE_MIRROR) selectedMirrorDisplayId else null,
                shouldRestorePowerOnClose = { controller.state.value.activeCastWindowCount <= 1 },
                onDimensionsChanged = { w, h ->
                    runOnUiThread {
                        videoWidth = w
                        videoHeight = h
                    }
                },
                onFpsUpdated = { fps ->
                    runOnUiThread { liveFps = fps }
                },
                onLatencyUpdated = { ms ->
                    runOnUiThread { liveDecodeMs = ms }
                },
                onTransportChanged = { direct ->
                    runOnUiThread { usingDirectLan = direct }
                },
                onFirstFrameRendered = {
                    runOnUiThread {
                        hasRenderedFirstFrame = true
                        isLoading = false
                        showProtectedContentHint = false
                    }
                },
                onVirtualDisplayReady = { vdId ->
                    flushPendingNotificationOpenIfReady(vdId)
                },
                onRemoteClipboard = { text ->
                    controller.clipboardSyncManager.onRemoteClipboardReceived(text)
                },
                onSessionClosed = { reason ->
                    runOnUiThread {
                        if (session != null && !reason.isNullOrBlank()) {
                            errorText = reason
                            isLoading = false
                        }
                    }
                }
            )

            val res = withContext(Dispatchers.IO) {
                runCatching {
                    controller.preparePhoneForCastSession(mode, windowTitle)
                    val surf = activeSurface ?: surfaceViewRef?.currentSurface()
                    newSession.attachSurface(surf)
                    newSession.setAudioMuted(isMuted)
                    newSession.start()
                }
            }

            res.onSuccess {
                session = newSession
                controller.registerSession(newSession)
                if (!newSession.hasConfirmedServerSize) {
                    videoWidth = newSession.videoWidth
                    videoHeight = newSession.videoHeight
                }
                isPhoneScreenOff = !newSession.deviceScreenPowerOn
                lastSyncedViewportW = startViewportW
                lastSyncedViewportH = startViewportH
                isLoading = false
                schedulePendingNotificationOpenCheck(newSession)
                if (mode == DisplayMode.FREEFORM_APP && viewportW >= 240 && viewportH >= 240) {
                    val dw = kotlin.math.abs(viewportW - startViewportW)
                    val dh = kotlin.math.abs(viewportH - startViewportH)
                    if (dw >= 32 || dh >= 32) {
                        scheduleResizeToViewport(viewportW, viewportH, immediate = true)
                    }
                }

                secureCheckJob = lifecycleScope.launch {
                    delay(4500)
                    if (!hasRenderedFirstFrame && errorText == null && session === newSession) {
                        newSession.resetVideo()
                        delay(2000)
                        if (!hasRenderedFirstFrame && errorText == null && session === newSession) {
                            showProtectedContentHint = true
                        }
                    }
                }
            }.onFailure { err ->
                DiagnosticLogBuffer.e(TAG, "CastWindow start failed: ${err.message}")
                try {
                    newSession.close()
                } catch (_: Exception) {
                }
                isLoading = false
                val s = controller.currentStrings()
                errorText = err.message ?: s.remoteWindowError
            }
        }
    }

    /**
     * F1 FIX: Intercepts mouse clicks, trackpad taps, drags, and touch events directly at the
     * Activity level whenever the cursor lies over the video TextureView, preventing Compose
     * containers from swallowing primary clicks or EditText taps.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val active = session
        if (active != null && errorText == null && !isLoading) {
            val view = surfaceViewRef
            if (view != null && view.width > 0 && view.height > 0) {
                val loc = IntArray(2)
                view.getLocationInWindow(loc)
                val localX = ev.x - loc[0]
                val localY = ev.y - loc[1]
                val inside = localX >= 0f && localX <= view.width && localY >= 0f && localY <= view.height
                val isFinishingGesture = inputMapper.hasActiveGesture() &&
                    (ev.actionMasked == MotionEvent.ACTION_MOVE ||
                        ev.actionMasked == MotionEvent.ACTION_UP ||
                        ev.actionMasked == MotionEvent.ACTION_CANCEL)
                if (inside || isFinishingGesture) {
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN && !view.hasFocus()) {
                        view.requestFocus()
                    }
                    if (inputMapper.handleTouchEventAtLocalCoords(ev, localX, localY, view.width, view.height)) {
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Intercepts laptop touchpad two-finger scroll and external mouse wheel directly at Activity level.
     */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val active = session
        if (active != null && errorText == null) {
            val view = surfaceViewRef
            if (view != null && view.width > 0 && view.height > 0 && event.actionMasked == MotionEvent.ACTION_SCROLL) {
                val loc = IntArray(2)
                view.getLocationInWindow(loc)
                val clampedX = (event.x - loc[0]).coerceIn(0f, view.width.toFloat())
                val clampedY = (event.y - loc[1]).coerceIn(0f, view.height.toFloat())
                if (inputMapper.handleGenericMotionEventAtLocalCoords(event, clampedX, clampedY, view.width, view.height)) {
                    return true
                }
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (session != null && errorText == null && inputMapper.handleKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        inputMapper.reset()
        startSessionJob?.cancel()
        resizeJob?.cancel()
        secureCheckJob?.cancel()
        notifOpenJob?.cancel()
        controller.unregisterWindow(windowKey, this)
        val s = session
        session = null
        if (s != null) {
            controller.unregisterSession(s)
            Thread {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }.start()
        }
    }

    fun enqueuePendingNotificationOpen(notifKey: String) {
        if (notifKey.isBlank()) return
        pendingNotifKey.set(notifKey)
        val activeSession = session
        if (activeSession != null) {
            schedulePendingNotificationOpenCheck(activeSession)
        }
    }

    private fun flushPendingNotificationOpenIfReady(vdId: Int) {
        if (vdId <= 0) return
        val key = pendingNotifKey.getAndSet(null) ?: return
        notifOpenJob?.cancel()
        controller.companionClient.sendNotifOpen(key, vdId)
    }

    private fun schedulePendingNotificationOpenCheck(activeSession: ScrcpySession) {
        if (pendingNotifKey.get() == null) return
        if (currentMode == DisplayMode.NATIVE_MIRROR) {
            val key = pendingNotifKey.getAndSet(null) ?: return
            controller.companionClient.sendNotifOpen(key, selectedMirrorDisplayId)
            return
        }
        val immediateId = activeSession.virtualDisplayId
        if (immediateId > 0) {
            flushPendingNotificationOpenIfReady(immediateId)
            return
        }
        notifOpenJob?.cancel()
        notifOpenJob = lifecycleScope.launch {
            val resolvedId = withContext(Dispatchers.IO) {
                activeSession.resolveVirtualDisplayIdSync()
            }
            val stillPending = pendingNotifKey.getAndSet(null) ?: return@launch
            controller.companionClient.sendNotifOpen(
                key = stillPending,
                displayId = resolvedId.takeIf { it > 0 }
            )
        }
    }

    companion object {
        private const val TAG = "CastWindowActivity"
        const val EXTRA_WINDOW_KEY = "extra_window_key"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MODE_ID = "extra_mode_id"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_ICON_PATH = "extra_icon_path"
        const val EXTRA_PENDING_NOTIF_KEY = "extra_pending_notif_key"
    }
}

@Composable
private fun CastWindowContent(
    title: String,
    isAppWindow: Boolean,
    mode: DisplayMode,
    mirrorDisplayId: Int?,
    availableDisplays: List<RemoteDisplayInfo>,
    callStatus: CallStatus,
    isLoading: Boolean,
    isDisconnected: Boolean,
    isReconnecting: Boolean,
    showProtectedContentHint: Boolean,
    infoBanner: String?,
    errorText: String?,
    videoWidth: Int,
    videoHeight: Int,
    liveFps: Int,
    liveDecodeMs: Int,
    usingDirectLan: Boolean,
    isPersistentAudioOn: Boolean,
    isMuted: Boolean,
    isPhoneScreenOff: Boolean,
    showTopBar: Boolean,
    captionBarHeightPx: Int,
    captionStartPadPx: Int,
    captionEndPadPx: Int,
    inputMapper: DesktopInputMapper,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onSurfaceViewRef: (InteractivePhoneSurfaceView) -> Unit,
    onViewportResized: (Int, Int) -> Unit,
    onToggleTopBar: () -> Unit,
    onBack: () -> Unit,
    onHome: () -> Unit,
    onRecents: () -> Unit,
    onVolumeDown: () -> Unit,
    onVolumeUp: () -> Unit,
    onPowerKey: () -> Unit,
    onSelectMirrorDisplay: (Int?) -> Unit,
    onRotate: () -> Unit,
    onTogglePersistentAudio: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleScreenOff: () -> Unit,
    onPaste: () -> Unit,
    onAnswerCall: () -> Unit,
    onEndCall: () -> Unit,
    onToggleCallSpeaker: () -> Unit,
    onRestartSession: () -> Unit,
    onDismissInfo: () -> Unit
) {
    val s = LocalStrings.current
    val density = LocalDensity.current
    var showOverflowMenu by remember { mutableStateOf(false) }
    val captionBarDp = with(density) { captionBarHeightPx.toDp() }
    val captionStartDp = with(density) { captionStartPadPx.toDp() }
    val captionEndDp = with(density) { captionEndPadPx.toDp() }
    val inCaptionBar = captionBarHeightPx > 0

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AnimatedVisibility(visible = showTopBar) {
            M3Surface(
                color = FoldLinkColors.SidebarBg,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (inCaptionBar) captionBarDp.coerceAtLeast(38.dp) else 38.dp)
                        .padding(
                            start = if (inCaptionBar) captionStartDp + 6.dp else 8.dp,
                            end = if (inCaptionBar) captionEndDp + 6.dp else 8.dp
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val navActions = buildList {
                        add(
                            ExpressiveIconGroupAction(
                                icon = { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = s.navBack, modifier = Modifier.size(16.dp)) },
                                contentDescription = s.navBack,
                                onClick = onBack
                            )
                        )
                        if (mode == DisplayMode.NATIVE_MIRROR) {
                            add(
                                ExpressiveIconGroupAction(
                                    icon = { Icon(Icons.Rounded.Home, contentDescription = s.navHome, modifier = Modifier.size(16.dp)) },
                                    contentDescription = s.navHome,
                                    onClick = onHome
                                )
                            )
                            add(
                                ExpressiveIconGroupAction(
                                    icon = { Icon(Icons.Rounded.ViewAgenda, contentDescription = s.navRecents, modifier = Modifier.size(16.dp)) },
                                    contentDescription = s.navRecents,
                                    onClick = onRecents
                                )
                            )
                        }
                    }
                    ExpressiveIconButtonGroup(
                        items = navActions,
                        buttonHeight = 30.dp,
                        horizontalPadding = 8.dp
                    )

                    if (inCaptionBar) {
                        Text(
                            text = title,
                            color = FoldLinkColors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }

                    if (liveFps > 0 || usingDirectLan) {
                        val badge = buildString {
                            if (usingDirectLan) append("⚡LAN ")
                            if (liveFps > 0) append("${liveFps}fps")
                            if (liveDecodeMs > 0) append(" · ${liveDecodeMs}ms")
                        }.trim()
                        Text(
                            text = badge,
                            color = if (usingDirectLan) Color(0xFF34D399) else FoldLinkColors.TextSecondary,
                            fontSize = 10.sp,
                            fontWeight = if (usingDirectLan) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Clip
                        )
                    }

                    val audioActions = buildList {
                        add(
                            ExpressiveIconGroupAction(
                                icon = {
                                    Icon(
                                        if (isPersistentAudioOn) Icons.Rounded.Headphones else Icons.Rounded.HeadsetOff,
                                        contentDescription = s.phoneAudioDesc,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                contentDescription = s.phoneAudioDesc,
                                selected = isPersistentAudioOn,
                                onClick = onTogglePersistentAudio
                            )
                        )
                        if (isPersistentAudioOn) {
                            add(
                                ExpressiveIconGroupAction(
                                    icon = {
                                        Icon(
                                            if (isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                                            contentDescription = s.mutePhoneAudioDesc,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    contentDescription = s.mutePhoneAudioDesc,
                                    selected = !isMuted,
                                    onClick = onToggleMute
                                )
                            )
                        }
                    }
                    ExpressiveIconButtonGroup(
                        items = audioActions,
                        buttonHeight = 30.dp,
                        horizontalPadding = 8.dp
                    )

                    Box {
                        FilledTonalIconButton(
                            onClick = { showOverflowMenu = true },
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = s.optionsDesc, modifier = Modifier.size(16.dp))
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            if (mode == DisplayMode.NATIVE_MIRROR) {
                                DropdownMenuItem(
                                    text = { Text(s.turnOffPhysicalScreenDesc, fontSize = 13.sp) },
                                    leadingIcon = {
                                        Icon(
                                            if (isPhoneScreenOff) Icons.Rounded.PhonelinkLock else Icons.Rounded.PhonelinkRing,
                                            contentDescription = null,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        onToggleScreenOff()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(s.rotateDesc, fontSize = 13.sp) },
                                    leadingIcon = { Icon(Icons.Rounded.ScreenRotation, contentDescription = null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onRotate()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(s.volUpDesc, fontSize = 13.sp) },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onVolumeUp()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(s.volDownDesc, fontSize = 13.sp) },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.VolumeDown, contentDescription = null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onVolumeDown()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(s.powerDesc, fontSize = 13.sp) },
                                    leadingIcon = { Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onPowerKey()
                                    }
                                )
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (mirrorDisplayId == null) "✓ ${s.displayAutoFollowFold}" else s.displayAutoFollowFold,
                                            fontSize = 13.sp
                                        )
                                    },
                                    leadingIcon = { Icon(Icons.Rounded.Monitor, contentDescription = null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onSelectMirrorDisplay(null)
                                    }
                                )
                                availableDisplays.forEach { d ->
                                    val dispLabel = if (d.id == 0) {
                                        s.primaryDisplayLabel
                                    } else {
                                        "${s.displayGenericPrefix} ${d.id}"
                                    }
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (mirrorDisplayId == d.id) "✓ $dispLabel" else dispLabel,
                                                fontSize = 13.sp
                                            )
                                        },
                                        onClick = {
                                            showOverflowMenu = false
                                            onSelectMirrorDisplay(d.id)
                                        }
                                    )
                                }
                                HorizontalDivider()
                            } else {
                                DropdownMenuItem(
                                    text = { Text(s.pasteAction, fontSize = 13.sp) },
                                    leadingIcon = { Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onPaste()
                                    }
                                )
                            }
                            if (isAppWindow) {
                                DropdownMenuItem(
                                    text = { Text(s.restartSessionDesc, fontSize = 13.sp) },
                                    leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onRestartSession()
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(s.hideBarDesc, fontSize = 13.sp) },
                                leadingIcon = { Icon(Icons.Rounded.ExpandLess, contentDescription = null, modifier = Modifier.size(17.dp)) },
                                onClick = {
                                    showOverflowMenu = false
                                    onToggleTopBar()
                                }
                            )
                        }
                    }
                }
            }
        }

        // Live Call Control banner (Answer / Hang Up / Phone Speaker) inside any open window
        AnimatedVisibility(visible = callStatus.state != PhoneCallState.IDLE) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (callStatus.state == PhoneCallState.RINGING) Color(0xFF064E3B) else Color(0xFF1E3A8A)
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Rounded.Call, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                Text(
                    text = if (callStatus.state == PhoneCallState.RINGING) s.incomingCallShort else s.activeCallBanner,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (callStatus.state == PhoneCallState.RINGING) {
                    Button(
                        onClick = onAnswerCall,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text(s.answerCall, fontSize = 11.sp, color = Color.White)
                    }
                } else {
                    IconButton(
                        onClick = onToggleCallSpeaker,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SpeakerPhone,
                            contentDescription = s.phoneSpeaker,
                            tint = if (callStatus.speakerOn) FoldLinkColors.PrimaryCyan else Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Button(
                    onClick = onEndCall,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444)),
                    modifier = Modifier.height(30.dp)
                ) {
                    Icon(Icons.Rounded.CallEnd, contentDescription = s.hangUpCall, tint = Color.White, modifier = Modifier.size(14.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(s.hangUpCall, fontSize = 11.sp, color = Color.White)
                }
            }
        }

        // Info toast banner (e.g. format switched)
        AnimatedVisibility(visible = infoBanner != null) {
            infoBanner?.let { msg ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1E293B))
                        .clickable { onDismissInfo() }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(msg, color = Color(0xFF93C5FD), fontSize = 11.sp, modifier = Modifier.weight(1f))
                }
            }
        }

        // Full-bleed hardware-composited TextureView viewport
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black)
                .onSizeChanged { sz -> onViewportResized(sz.width, sz.height) },
            contentAlignment = Alignment.Center
        ) {
            PhoneVideoSurface(
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                inputMapper = inputMapper,
                onSurfaceAvailable = onSurfaceAvailable,
                onSurfaceDestroyed = onSurfaceDestroyed,
                onSurfaceViewRef = onSurfaceViewRef
            )

            if (!showTopBar) {
                M3Surface(
                    shape = RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp),
                    color = FoldLinkColors.SidebarBg.copy(alpha = 0.78f),
                    border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .clickable { onToggleTopBar() }
                ) {
                    Icon(
                        Icons.Rounded.ExpandMore,
                        contentDescription = s.showBarDesc,
                        tint = FoldLinkColors.TextSecondary,
                        modifier = Modifier
                            .padding(horizontal = 14.dp, vertical = 2.dp)
                            .size(16.dp)
                    )
                }
            }

            if (showProtectedContentHint && !isLoading && !isDisconnected && errorText == null) {
                M3Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xCC111827),
                    border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(14.dp)
                ) {
                    Text(
                        text = s.protectedContentHint,
                        color = FoldLinkColors.TextPrimary,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            if (isLoading && !isDisconnected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.72f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(color = FoldLinkColors.PrimaryCyan, strokeWidth = 3.dp)
                        Text(
                            text = s.openingTitle(title),
                            color = FoldLinkColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            if (isDisconnected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xE60B0F17)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(24.dp)
                    ) {
                        if (isReconnecting) {
                            CircularProgressIndicator(color = FoldLinkColors.PrimaryCyan, strokeWidth = 3.dp)
                        }
                        Text(
                            text = s.continueOnPhone,
                            color = FoldLinkColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (isReconnecting) s.reconnectingAuto else s.phoneDisconnectedHint,
                            color = FoldLinkColors.TextSecondary,
                            fontSize = 12.5.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            errorText?.takeIf { !isDisconnected }?.let { err ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(FoldLinkColors.CanvasBg.copy(alpha = 0.92f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Text(err, color = FoldLinkColors.TextPrimary, fontSize = 13.sp)
                        Button(onClick = onRestartSession) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(s.retryAction)
                        }
                    }
                }
            }
        }
    }
}
