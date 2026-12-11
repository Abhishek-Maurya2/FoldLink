package com.foldlink.app

import android.app.ActivityManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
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
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FilterNone
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.PhonelinkLock
import androidx.compose.material.icons.rounded.PhonelinkRing
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.SpeakerPhone
import androidx.compose.material.icons.rounded.TabletMac
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface as M3Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.foldlink.app.companion.CallStatus
import com.foldlink.app.companion.PhoneCallState
import com.foldlink.app.device.DesktopResolutionPreset
import com.foldlink.app.device.DeviceInspector
import com.foldlink.app.device.DeviceProfile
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
 * - Mode 1 & 2: Individual Phone Apps (Portrait / Fold-Tablet 4:3 / Fit, --no-vd-system-decorations)
 * - Mode 3: Physical Screen Mirror (auto fold/unfold + manual display selector + hardware keys)
 * - Mode 4: Samsung DeX / Android Desktop Mode (single desktop window with resolution profiles)
 */
class CastWindowActivity : ComponentActivity() {

    private lateinit var controller: FoldLinkController

    private var windowKey: String = "default"
    private var windowTitle: String = "FoldLink"
    private var packageNameArg: String? = null
    private var iconPathArg: String? = null

    private var currentMode by mutableStateOf(DisplayMode.SMARTPHONE_PORTRAIT)
    private var isLoading by mutableStateOf(true)
    private var waitingForDexPhoneUnlock by mutableStateOf(false)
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
    private var isPhoneCastAodActive by mutableStateOf(false)
    private var dexFreeformEnabled by mutableStateOf(true)
    private var showTopBar by mutableStateOf(true)
    private var selectedMirrorDisplayId by mutableStateOf<Int?>(null)
    private var selectedDexPreset by mutableStateOf(DesktopResolutionPreset.FHD_1080P)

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
    private var resizeJob: Job? = null
    private var secureCheckJob: Job? = null
    private var dexUnlockPollJob: Job? = null
    private var dexAodRestoreJob: Job? = null
    private var notifOpenJob: Job? = null

    private val pendingNotifKey = AtomicReference<String?>(null)

    private fun hostDensityDpi(): Int = resources.displayMetrics.densityDpi

    @Suppress("DEPRECATION")
    private fun hostScreenBoundsPx(): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = windowManager.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val dm = android.util.DisplayMetrics()
                windowManager.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
        } catch (_: Exception) {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private val inputMapper = DesktopInputMapper(
        sessionProvider = { session },
        onPasteRequested = { controller.clipboardSyncManager.pushCurrentHostClipboard(paste = true) },
        onCopyRequested = { isCut ->
            val key = if (isCut) ScrcpyProtocol.COPY_KEY_CUT else ScrcpyProtocol.COPY_KEY_COPY
            session?.requestPhoneClipboard(key)
        },
        onSwitchModeShortcut = { mode -> selectFormatPreset(mode) },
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
        currentMode = DisplayMode.entries.firstOrNull { it.id == modeId } ?: DisplayMode.SMARTPHONE_PORTRAIT
        windowKey = intent.getStringExtra(EXTRA_WINDOW_KEY)?.takeIf { it.isNotBlank() }
            ?: packageNameArg
            ?: "mode:${currentMode.id}"
        pendingNotifKey.set(intent.getStringExtra(EXTRA_PENDING_NOTIF_KEY)?.takeIf { it.isNotBlank() })
        selectedDexPreset = controller.state.value.settings.desktopPreset

        controller.registerWindow(windowKey, this)

        val (screenW, screenH) = hostScreenBoundsPx()
        val initialSpec = controller.state.value.deviceProfile?.resolveVirtualDisplaySpec(
            mode = currentMode,
            settings = controller.state.value.settings,
            hostDensityDpi = hostDensityDpi(),
            hostScreenWidthPx = screenW,
            hostScreenHeightPx = screenH
        )
        if (initialSpec != null) {
            videoWidth = initialSpec.width
            videoHeight = initialSpec.height
        }

        applyGooglebookTaskDescription(windowTitle, controller.loadAppIconBitmap(iconPathArg))

        setContent {
            val coreState by controller.state.collectAsState()
            val resolvedLang = AppLanguage.resolve(coreState.settings.languageCode)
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
                        deviceProfile = coreState.deviceProfile,
                        isAppWindow = !packageNameArg.isNullOrBlank(),
                        mode = currentMode,
                        dexPreset = selectedDexPreset,
                        dexFreeformEnabled = dexFreeformEnabled,
                        mirrorDisplayId = selectedMirrorDisplayId,
                        availableDisplays = coreState.remoteDisplays,
                        callStatus = coreState.callStatus,
                        isLoading = isLoading,
                        waitingForDexPhoneUnlock = waitingForDexPhoneUnlock,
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
                        isMuted = coreState.audioMuted || !coreState.audioStreaming,
                        isPhoneScreenOff = isPhoneScreenOff,
                        isPhoneCastAodActive = isPhoneCastAodActive,
                        showTopBar = showTopBar,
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
                        onSelectFormat = { target -> selectFormatPreset(target) },
                        onSelectDexPreset = { preset -> selectDexPreset(preset) },
                        onToggleDexFreeform = { toggleDexFreeformWindows() },
                        onCascadeDexWindows = { cascadeDexWindowsNow() },
                        onSelectMirrorDisplay = { dispId -> selectMirrorDisplay(dispId) },
                        onRotate = { session?.rotateDevice() },
                        onToggleMute = {
                            if (!coreState.audioStreaming) controller.restartAudioBridge()
                            else controller.toggleAudioMuted()
                        },
                        onToggleScreenOff = { togglePhoneScreenPower() },
                        onTogglePhoneCastAod = { togglePhoneCastAod() },
                        onPaste = { controller.clipboardSyncManager.pushCurrentHostClipboard(paste = true) },
                        onAnswerCall = { controller.answerPhoneCall() },
                        onEndCall = { controller.endPhoneCall() },
                        onToggleCallSpeaker = { controller.toggleCallSpeaker() },
                        onRestartSession = { startSession(currentMode) },
                        onBypassDexLockCheck = { startSession(DisplayMode.DESKTOP_DEX, bypassLockCheck = true) },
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
            active.resetVideo()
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

    /**
     * Mode 2 format switcher (Portrait / Fold-Tablet 4:3 / Fit):
     * - Uses live resizeVirtualDisplay ONLY when the target DPI matches the current VirtualDisplay
     *   (<24 dpi diff), because scrcpy's TYPE_RESIZE_DISPLAY cannot update Android VirtualDisplay DPI.
     * - When DPI changes, cleanly recreates the VirtualDisplay so text, icons, and multi-pane
     *   layouts match the exact host native scale.
     */
    private fun selectFormatPreset(targetMode: DisplayMode) {
        val profile = controller.state.value.deviceProfile
        val active = session
        val (screenW, screenH) = hostScreenBoundsPx()
        val spec = profile?.resolveVirtualDisplaySpec(
            mode = targetMode,
            settings = controller.state.value.settings,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            hostDensityDpi = hostDensityDpi(),
            hostScreenWidthPx = screenW,
            hostScreenHeightPx = screenH
        )
        val dpiCompatibleForLiveResize = spec != null &&
            activeSessionDpi > 0 &&
            kotlin.math.abs(spec.dpi - activeSessionDpi) < 24
        val s = controller.currentStrings()
        val modeLabel = s.shortModeLabel(
            targetMode,
            isSamsung = profile?.isSamsung == true,
            isFoldable = profile?.isFoldable == true
        )

        if (active != null &&
            currentMode.usesVirtualDisplay &&
            targetMode.usesVirtualDisplay &&
            currentMode != DisplayMode.DESKTOP_DEX &&
            targetMode != DisplayMode.DESKTOP_DEX &&
            spec != null &&
            dpiCompatibleForLiveResize
        ) {
            currentMode = targetMode
            resizeJob?.cancel()
            lastSyncedViewportW = viewportW
            lastSyncedViewportH = viewportH
            active.resizeVirtualDisplay(spec.width, spec.height)
            showTransientInfo(
                "${s.formatSwitchedPrefix} $modeLabel (${spec.width}×${spec.height} @ ${spec.dpi} dpi)"
            )
            return
        }

        currentMode = targetMode
        if (spec != null) {
            showTransientInfo(
                "${s.adjustingFormatPrefix} $modeLabel (${spec.width}×${spec.height} @ ${spec.dpi} dpi)..."
            )
        }
        startSession(targetMode)
    }

    private fun selectDexPreset(preset: DesktopResolutionPreset) {
        selectedDexPreset = preset
        controller.updateSettings { it.copy(desktopPreset = preset) }
        if (currentMode == DisplayMode.DESKTOP_DEX) {
            startSession(DisplayMode.DESKTOP_DEX)
        }
    }

    private fun selectMirrorDisplay(displayId: Int?) {
        selectedMirrorDisplayId = displayId
        if (currentMode == DisplayMode.NATIVE_MIRROR) {
            startSession(DisplayMode.NATIVE_MIRROR)
        }
    }

    private fun showTransientInfo(msg: String) {
        infoToastBanner = msg
        lifecycleScope.launch {
            delay(3800)
            if (infoToastBanner == msg) {
                infoToastBanner = null
            }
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

        if (currentMode == DisplayMode.SMARTPHONE_PORTRAIT ||
            currentMode == DisplayMode.FOLD_INNER_LANDSCAPE ||
            currentMode == DisplayMode.FREEFORM_APP
        ) {
            currentMode = DisplayMode.FREEFORM_APP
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
        val settings = controller.state.value.settings.copy(desktopPreset = selectedDexPreset)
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

    private fun toggleDexFreeformWindows() {
        val next = !dexFreeformEnabled
        dexFreeformEnabled = next
        val active = session
        if (active != null && currentMode == DisplayMode.DESKTOP_DEX) {
            active.setDexFreeformMode(next) { ok ->
                runOnUiThread {
                    val s = controller.currentStrings()
                    if (ok) {
                        showTransientInfo(if (next) s.desktopWindowsOn else s.desktopFullscreenOn)
                    } else if (next) {
                        showTransientInfo(s.retryingFreeform)
                    }
                }
            }
        }
    }

    private fun cascadeDexWindowsNow() {
        dexFreeformEnabled = true
        val active = session
        if (active != null && currentMode == DisplayMode.DESKTOP_DEX) {
            active.cascadeDexWindowsNow { ok ->
                runOnUiThread {
                    val s = controller.currentStrings()
                    showTransientInfo(if (ok) s.appsCascaded else s.dexWindowManagerError)
                }
            }
        }
    }

    private fun togglePhoneCastAod() {
        val next = !isPhoneCastAodActive
        isPhoneCastAodActive = next
        val profile = controller.state.value.deviceProfile
        val deviceName = profile?.displayTitle ?: "Android"
        val isSamsung = profile?.isSamsung == true
        val s = controller.currentStrings()
        controller.setPhoneCastAodVisible(
            next,
            if (isSamsung) s.aodDexActiveStatus else s.aodDesktopActiveStatus
        )
        showTransientInfo(
            if (next) s.aodEnabledOnPhone(deviceName) else s.aodHiddenOnPhone(deviceName)
        )
    }

    private fun startSession(mode: DisplayMode, bypassLockCheck: Boolean = false) {
        val client = controller.activeAdbClient
        val profile = controller.state.value.deviceProfile
        if (client == null || !client.isConnected || profile == null) {
            isLoading = false
            waitingForDexPhoneUnlock = false
            errorText = controller.currentStrings().noPhoneConnected
            return
        }

        dexUnlockPollJob?.cancel()
        dexUnlockPollJob = null
        dexAodRestoreJob?.cancel()
        dexAodRestoreJob = null
        waitingForDexPhoneUnlock = false

        lifecycleScope.launch {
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

            if (mode == DisplayMode.DESKTOP_DEX) {
                isPhoneCastAodActive = false
                withContext(Dispatchers.IO) {
                    controller.preparePhoneForDexSync(client)
                }
                if (!bypassLockCheck) {
                    val phoneLocked = withContext(Dispatchers.IO) {
                        DeviceInspector.isPhoneLocked(client)
                    }
                    if (phoneLocked) {
                        DiagnosticLogBuffer.i(TAG, "${profile.displayTitle} locked -> waiting for unlock to launch Desktop/DeX")
                        waitingForDexPhoneUnlock = true
                        isLoading = false
                        dexUnlockPollJob = lifecycleScope.launch {
                            while (!isFinishing && !isDestroyed && waitingForDexPhoneUnlock) {
                                delay(700)
                                val activeClient = controller.activeAdbClient
                                if (activeClient == null || !activeClient.isConnected) break
                                val stillLocked = withContext(Dispatchers.IO) {
                                    DeviceInspector.isPhoneLocked(activeClient)
                                }
                                if (!stillLocked) {
                                    DiagnosticLogBuffer.i(TAG, "${profile.displayTitle} unlocked -> launching Desktop/DeX automatically")
                                    waitingForDexPhoneUnlock = false
                                    startSession(DisplayMode.DESKTOP_DEX, bypassLockCheck = true)
                                    break
                                }
                            }
                        }
                        return@launch
                    }
                }
            }

            val settings = controller.state.value.settings.copy(desktopPreset = selectedDexPreset)
            val hostDpi = hostDensityDpi()
            val (screenW, screenH) = hostScreenBoundsPx()
            val vdSpec: VirtualDisplaySpec? = profile.resolveVirtualDisplaySpec(
                mode = mode,
                settings = settings,
                viewportWidthPx = viewportW,
                viewportHeightPx = viewportH,
                hostDensityDpi = hostDpi,
                hostScreenWidthPx = screenW,
                hostScreenHeightPx = screenH
            )
            activeSessionDpi = vdSpec?.dpi ?: 0
            DiagnosticLogBuffer.i(
                TAG,
                "Display calibration: mode=${mode.id} viewport=${viewportW}x$viewportH monitor=${screenW}x$screenH hostDpi=$hostDpi -> vd=${vdSpec?.width}x${vdSpec?.height}@${vdSpec?.dpi}dpi"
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
                dexFreeformWindows = dexFreeformEnabled,
                enableAudio = false,
                targetDisplayId = if (mode == DisplayMode.NATIVE_MIRROR) selectedMirrorDisplayId else null,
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
                        val wasFirst = !hasRenderedFirstFrame
                        hasRenderedFirstFrame = true
                        isLoading = false
                        showProtectedContentHint = false
                        if (wasFirst &&
                            mode == DisplayMode.DESKTOP_DEX &&
                            controller.state.value.settings.castAodOnPhone
                        ) {
                            dexAodRestoreJob?.cancel()
                            dexAodRestoreJob = lifecycleScope.launch {
                                delay(1200)
                                if (!isFinishing && !isDestroyed && session != null && currentMode == DisplayMode.DESKTOP_DEX) {
                                    val s = controller.currentStrings()
                                    controller.activatePhoneCastAodIfEnabled(
                                        if (profile.isSamsung) s.aodDexActiveStatus else s.aodDesktopActiveStatus
                                    )
                                    isPhoneCastAodActive = true
                                }
                            }
                        }
                    }
                },
                onVirtualDisplayReady = { vdId ->
                    flushPendingNotificationOpenIfReady(vdId)
                },
                onRemoteClipboard = { text ->
                    controller.clipboardSyncManager.onRemoteClipboardReceived(text)
                },
                onDexStatusHint = { hint ->
                    runOnUiThread {
                        infoToastBanner = hint
                    }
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
                    if (mode != DisplayMode.DESKTOP_DEX) {
                        controller.preparePhoneForCastSession(mode, windowTitle)
                    }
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
                lastSyncedViewportW = viewportW
                lastSyncedViewportH = viewportH
                isLoading = false
                schedulePendingNotificationOpenCheck(newSession)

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
                errorText = if (mode == DisplayMode.DESKTOP_DEX) {
                    s.desktopStartFailed(profile.isSamsung, err.message)
                } else {
                    err.message ?: s.remoteWindowError
                }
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
        if (active != null && errorText == null && !isLoading && !waitingForDexPhoneUnlock) {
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
     * Intercepts laptop touchpad two-finger scroll, external mouse wheel, and DeX desktop hover directly at Activity level.
     */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val active = session
        if (active != null && errorText == null && !waitingForDexPhoneUnlock) {
            val view = surfaceViewRef
            if (view != null && view.width > 0 && view.height > 0) {
                if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
                    val loc = IntArray(2)
                    view.getLocationInWindow(loc)
                    val clampedX = (event.x - loc[0]).coerceIn(0f, view.width.toFloat())
                    val clampedY = (event.y - loc[1]).coerceIn(0f, view.height.toFloat())
                    if (inputMapper.handleGenericMotionEventAtLocalCoords(event, clampedX, clampedY, view.width, view.height)) {
                        return true
                    }
                } else if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE &&
                    currentMode == DisplayMode.DESKTOP_DEX &&
                    !isLoading
                ) {
                    val loc = IntArray(2)
                    view.getLocationInWindow(loc)
                    val localX = event.x - loc[0]
                    val localY = event.y - loc[1]
                    if (localX >= 0f && localX <= view.width && localY >= 0f && localY <= view.height) {
                        inputMapper.handleHoverMoveAtLocalCoords(localX, localY, view.width, view.height)
                    }
                }
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (session != null && errorText == null && inputMapper.handleKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        inputMapper.reset()
        resizeJob?.cancel()
        secureCheckJob?.cancel()
        dexUnlockPollJob?.cancel()
        dexAodRestoreJob?.cancel()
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
    deviceProfile: DeviceProfile?,
    isAppWindow: Boolean,
    mode: DisplayMode,
    dexPreset: DesktopResolutionPreset,
    dexFreeformEnabled: Boolean,
    mirrorDisplayId: Int?,
    availableDisplays: List<RemoteDisplayInfo>,
    callStatus: CallStatus,
    isLoading: Boolean,
    waitingForDexPhoneUnlock: Boolean,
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
    isMuted: Boolean,
    isPhoneScreenOff: Boolean,
    isPhoneCastAodActive: Boolean,
    showTopBar: Boolean,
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
    onSelectFormat: (DisplayMode) -> Unit,
    onSelectDexPreset: (DesktopResolutionPreset) -> Unit,
    onToggleDexFreeform: () -> Unit,
    onCascadeDexWindows: () -> Unit,
    onSelectMirrorDisplay: (Int?) -> Unit,
    onRotate: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleScreenOff: () -> Unit,
    onTogglePhoneCastAod: () -> Unit,
    onPaste: () -> Unit,
    onAnswerCall: () -> Unit,
    onEndCall: () -> Unit,
    onToggleCallSpeaker: () -> Unit,
    onRestartSession: () -> Unit,
    onBypassDexLockCheck: () -> Unit,
    onDismissInfo: () -> Unit
) {
    val s = LocalStrings.current
    val isSamsung = deviceProfile?.isSamsung == true
    val isFoldable = deviceProfile?.isFoldable == true
    val deviceName = deviceProfile?.displayTitle ?: "Android"
    var showDexMenu by remember { mutableStateOf(false) }
    var showDisplayMenu by remember { mutableStateOf(false) }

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
                        .height(40.dp)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    MiniBarIcon(Icons.AutoMirrored.Rounded.ArrowBack, s.navBack, onClick = onBack)
                    if (mode == DisplayMode.NATIVE_MIRROR || mode == DisplayMode.DESKTOP_DEX) {
                        MiniBarIcon(Icons.Rounded.Home, s.navHome, onClick = onHome)
                    }
                    if (mode == DisplayMode.NATIVE_MIRROR) {
                        MiniBarIcon(Icons.Rounded.ViewAgenda, s.navRecents, onClick = onRecents)
                    }

                    Spacer(modifier = Modifier.width(3.dp))

                    when {
                        mode == DisplayMode.DESKTOP_DEX -> {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box {
                                    FormatTogglePill(
                                        icon = Icons.Rounded.DesktopWindows,
                                        label = "${s.desktopTabLabel(isSamsung)} • ${s.presetLabel(dexPreset)}",
                                        selected = true,
                                        onClick = { showDexMenu = true }
                                    )
                                    DropdownMenu(
                                        expanded = showDexMenu,
                                        onDismissRequest = { showDexMenu = false }
                                    ) {
                                        DesktopResolutionPreset.entries.forEach { preset ->
                                            DropdownMenuItem(
                                                text = { Text(s.presetLabel(preset), fontSize = 13.sp) },
                                                onClick = {
                                                    showDexMenu = false
                                                    onSelectDexPreset(preset)
                                                }
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(FoldLinkColors.SearchPillBg)
                                        .padding(2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    FormatTogglePill(
                                        icon = Icons.Rounded.PictureInPictureAlt,
                                        label = s.windowsPill,
                                        selected = dexFreeformEnabled,
                                        onClick = onToggleDexFreeform
                                    )
                                    MiniBarIcon(
                                        Icons.Rounded.FilterNone,
                                        s.cascadeWindowsDesc,
                                        onClick = onCascadeDexWindows
                                    )
                                }
                            }
                        }

                        mode == DisplayMode.NATIVE_MIRROR -> {
                            Box {
                                val currentDispLabel = if (mirrorDisplayId == null) {
                                    s.displayAuto
                                } else {
                                    "${s.displayNumberPrefix}$mirrorDisplayId"
                                }
                                FormatTogglePill(
                                    icon = Icons.Rounded.Monitor,
                                    label = currentDispLabel,
                                    selected = true,
                                    onClick = { showDisplayMenu = true }
                                )
                                DropdownMenu(
                                    expanded = showDisplayMenu,
                                    onDismissRequest = { showDisplayMenu = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(s.displayAutoFollowFold, fontSize = 13.sp) },
                                        onClick = {
                                            showDisplayMenu = false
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
                                            text = { Text(dispLabel, fontSize = 13.sp) },
                                            onClick = {
                                                showDisplayMenu = false
                                                onSelectMirrorDisplay(d.id)
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        else -> {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(FoldLinkColors.SearchPillBg)
                                    .padding(2.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                FormatTogglePill(
                                    icon = Icons.Rounded.Smartphone,
                                    label = s.formatPortraitShort,
                                    selected = mode == DisplayMode.SMARTPHONE_PORTRAIT,
                                    onClick = { onSelectFormat(DisplayMode.SMARTPHONE_PORTRAIT) }
                                )
                                FormatTogglePill(
                                    icon = Icons.Rounded.TabletMac,
                                    label = s.foldOrTabletChip(isFoldable),
                                    selected = mode == DisplayMode.FOLD_INNER_LANDSCAPE,
                                    onClick = { onSelectFormat(DisplayMode.FOLD_INNER_LANDSCAPE) }
                                )
                                FormatTogglePill(
                                    icon = Icons.Rounded.AspectRatio,
                                    label = s.formatFitShort,
                                    selected = mode == DisplayMode.FREEFORM_APP,
                                    onClick = { onSelectFormat(DisplayMode.FREEFORM_APP) }
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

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
                            overflow = TextOverflow.Clip,
                            modifier = Modifier.padding(end = 5.dp)
                        )
                    }

                    if (mode == DisplayMode.NATIVE_MIRROR) {
                        MiniBarIcon(Icons.AutoMirrored.Rounded.VolumeDown, s.volDownDesc, onClick = onVolumeDown)
                        MiniBarIcon(Icons.AutoMirrored.Rounded.VolumeUp, s.volUpDesc, onClick = onVolumeUp)
                        MiniBarIcon(Icons.Rounded.PowerSettingsNew, s.powerDesc, onClick = onPowerKey)
                        MiniBarIcon(
                            if (isPhoneScreenOff) Icons.Rounded.PhonelinkLock else Icons.Rounded.PhonelinkRing,
                            s.turnOffPhysicalScreenDesc,
                            active = isPhoneScreenOff,
                            onClick = onToggleScreenOff
                        )
                    } else {
                        MiniBarIcon(Icons.Rounded.ContentPaste, s.pasteAction, onClick = onPaste)
                        MiniBarIcon(
                            if (isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            s.phoneAudioDesc,
                            active = !isMuted,
                            onClick = onToggleMute
                        )
                        if (mode == DisplayMode.DESKTOP_DEX) {
                            MiniBarIcon(
                                if (isPhoneCastAodActive) Icons.Rounded.PhonelinkLock else Icons.Rounded.PhonelinkRing,
                                s.phoneAodDesc,
                                active = isPhoneCastAodActive,
                                onClick = onTogglePhoneCastAod
                            )
                        }
                    }
                    MiniBarIcon(Icons.Rounded.ScreenRotation, s.rotateDesc, onClick = onRotate)
                    if (isAppWindow || mode == DisplayMode.DESKTOP_DEX) {
                        MiniBarIcon(Icons.Rounded.Refresh, s.restartSessionDesc, onClick = onRestartSession)
                    }
                    MiniBarIcon(Icons.Rounded.ExpandLess, s.hideBarDesc, onClick = onToggleTopBar)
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
                    MiniBarIcon(
                        Icons.Rounded.SpeakerPhone,
                        s.phoneSpeaker,
                        active = callStatus.speakerOn,
                        onClick = onToggleCallSpeaker
                    )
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

            if (waitingForDexPhoneUnlock && !isDisconnected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xEE0B0F17)),
                    contentAlignment = Alignment.Center
                ) {
                    M3Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = FoldLinkColors.SidebarBg,
                        border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle),
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(horizontal = 28.dp, vertical = 24.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PhonelinkLock,
                                contentDescription = null,
                                tint = FoldLinkColors.PrimaryCyan,
                                modifier = Modifier.size(40.dp)
                            )
                            Text(
                                text = s.unlockPhoneTitle(deviceName),
                                color = FoldLinkColors.TextPrimary,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = if (isSamsung) s.unlockDexDesc else s.unlockDesktopDesc,
                                color = FoldLinkColors.TextSecondary,
                                fontSize = 12.5.sp,
                                textAlign = TextAlign.Center
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.padding(top = 4.dp)
                            ) {
                                CircularProgressIndicator(
                                    color = FoldLinkColors.PrimaryCyan,
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (isSamsung) s.waitingUnlockAutoDex else s.waitingUnlockAutoDesktop,
                                    color = FoldLinkColors.PrimaryCyan,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            TextButton(onClick = onBypassDexLockCheck) {
                                Text(
                                    text = s.openAnyway,
                                    color = FoldLinkColors.TextSecondary,
                                    fontSize = 12.sp
                                )
                            }
                        }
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

@Composable
private fun MiniBarIcon(
    icon: ImageVector,
    desc: String,
    active: Boolean = false,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(28.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = desc,
            tint = if (active) FoldLinkColors.PrimaryCyan else FoldLinkColors.TextSecondary,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
private fun FormatTogglePill(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val bg = if (selected) FoldLinkColors.PrimaryCyan else Color.Transparent
    val fg = if (selected) Color(0xFF062E6F) else FoldLinkColors.TextSecondary
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .clickable { onClick() }
            .padding(horizontal = 7.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(icon, contentDescription = label, tint = fg, modifier = Modifier.size(14.dp))
        Text(
            text = label,
            color = fg,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
