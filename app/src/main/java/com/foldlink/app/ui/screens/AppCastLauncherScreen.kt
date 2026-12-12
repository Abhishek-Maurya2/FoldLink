package com.foldlink.app.ui.screens

import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.util.LruCache
import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.SpeakerPhone
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiProtectedSetup
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.foldlink.app.BuildConfig
import com.foldlink.app.FoldLinkApplication
import com.foldlink.app.FoldLinkCoreState
import com.foldlink.app.R
import com.foldlink.app.adb.AdbTransportType
import com.foldlink.app.adb.SavedWifiEndpoint
import com.foldlink.app.clipboard.ClipboardDirection
import com.foldlink.app.clipboard.ClipboardStatusKind
import com.foldlink.app.companion.CallStatus
import com.foldlink.app.companion.PhoneCallState
import com.foldlink.app.companion.PhoneNotification
import com.foldlink.app.device.DisplayMode
import com.foldlink.app.device.FoldPosture
import com.foldlink.app.device.RemoteAppInfo
import com.foldlink.app.device.SensitiveApps
import com.foldlink.app.device.StreamSettings
import com.foldlink.app.device.VideoCodecPreference
import com.foldlink.app.i18n.AppLanguage
import com.foldlink.app.i18n.LocalStrings
import com.foldlink.app.scrcpy.ScrcpyServerDeployer
import com.foldlink.app.ui.components.NotificationCenterPanel
import com.foldlink.app.ui.theme.FoldLinkColors
import com.foldlink.app.ui.theme.SegmentedListColumn
import com.foldlink.app.ui.theme.SegmentedListItem
import com.foldlink.app.ui.theme.SegmentedListSwitchItem
import com.foldlink.app.update.UpdateStatus
import com.foldlink.app.util.DiagnosticLogBuffer
import com.foldlink.app.viewmodel.ConnectionStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private enum class DrawerOverlayPanel {
    NONE,
    OPTIONS_MENU,
    NOTIFICATIONS,
    CLIPBOARD,
    SETTINGS,
    DEVICES
}

private enum class AppDrawerFilter {
    ALL,
    FAVORITES,
    RECENTS
}

/**
 * Compact floating launcher:
 * - Multi-device dropdown switcher
 * - Live Incoming/Active Call Control Card (Answer / Hang up / Phone Speaker)
 * - Primary entries: Apps, Alerts, Mirror, Clipboard
 * - Real-icon 4-column App Drawer (Search, Recents, Favorites, Sensitive-app exclusion, Shortcuts)
 * - Persistent Phone Music & Audio control strip
 */
@Composable
fun AppCastLauncherScreen(
    state: FoldLinkCoreState,
    loadIconBitmap: (String?) -> Bitmap?,
    onConnectUsb: (UsbDevice) -> Unit,
    onConnectWifi: (String, Int) -> Unit,
    onPairWifi: (String, Int, String) -> Unit,
    onSwitchUsbToWifi: () -> Unit,
    onDisconnect: () -> Unit,
    onRemoveSaved: (SavedWifiEndpoint) -> Unit,
    onToggleSavedAutoConnect: (String, Boolean) -> Unit,
    onRefreshDiscovery: () -> Unit,
    onRefreshApps: () -> Unit,
    onLaunchApp: (RemoteAppInfo, DisplayMode?) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onPinShortcut: (RemoteAppInfo) -> Unit,
    onLaunchScreenMode: (DisplayMode) -> Unit,
    onPushClipboard: (Boolean) -> Unit,
    onPullClipboard: () -> Unit,
    onSendCustomClipboard: (String, Boolean) -> Unit,
    onCopyClipboardToHost: (String) -> Unit,
    onClearClipboardHistory: () -> Unit,
    onToggleAudioMuted: () -> Unit,
    onRestartAudio: () -> Unit,
    onSendMediaKey: (Int) -> Unit,
    onAnswerCall: () -> Unit,
    onEndCall: () -> Unit,
    onToggleCallSpeaker: () -> Unit,
    loadNotifAppIconBitmap: (String) -> Bitmap? = { null },
    onOpenNotification: (PhoneNotification) -> Unit = {},
    onSendNotifAction: (key: String, actionIndex: Int, replyText: String?) -> Unit = { _, _, _ -> },
    onMediaControl: (key: String, action: String, positionMs: Long?) -> Unit = { _, _, _ -> },
    onDismissNotification: (key: String) -> Unit = {},
    onRefreshNotifications: () -> Unit = {},
    notifIconRevision: Int = 0,
    onCopyDiagnostics: () -> String,
    onUpdateSettings: ((StreamSettings) -> StreamSettings) -> Unit,
    onClearBanners: () -> Unit
) {
    val s = LocalStrings.current
    val appContext = LocalContext.current.applicationContext
    val appController = remember(appContext) { (appContext as? FoldLinkApplication)?.controller }
    var searchQuery by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(false) }
    var drawerFilter by remember { mutableStateOf(AppDrawerFilter.ALL) }
    var activeOverlay by remember { mutableStateOf(DrawerOverlayPanel.NONE) }
    var showDeviceSwitcherDropdown by remember { mutableStateOf(false) }

    val connected = state.connectionStatus == ConnectionStatus.CONNECTED && state.deviceProfile != null

    LaunchedEffect(connected) {
        if (connected && activeOverlay == DrawerOverlayPanel.DEVICES) {
            activeOverlay = DrawerOverlayPanel.NONE
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(FoldLinkColors.LauncherBg)
    ) {
        state.errorMessage?.let { err ->
            CompactBanner(text = err, isError = true, onDismiss = onClearBanners)
        } ?: state.statusMessage?.let { info ->
            CompactBanner(text = info, isError = false, onDismiss = onClearBanners)
        }

        if (!connected || activeOverlay == DrawerOverlayPanel.DEVICES) {
            CompactSetupView(
                state = state,
                showBackToDrawer = connected,
                onBackToDrawer = { activeOverlay = DrawerOverlayPanel.NONE },
                onRefreshDiscovery = onRefreshDiscovery,
                onConnectUsb = onConnectUsb,
                onConnectWifi = onConnectWifi,
                onPairWifi = onPairWifi,
                onRemoveSaved = onRemoveSaved,
                onToggleSavedAutoConnect = onToggleSavedAutoConnect,
                onDisconnect = onDisconnect,
                onSelectLanguage = { lang -> onUpdateSettings { it.copy(languageCode = lang.code) } }
            )
            return
        }

        val profile = state.deviceProfile!!

        // ---- MULTI-DEVICE SOURCE SELECTOR BAR ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(FoldLinkColors.SidebarBg)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Box {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showDeviceSwitcherDropdown = true }
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(FoldLinkColors.SuccessGreen)
                    )
                    Text(
                        text = profile.displayTitle,
                        color = FoldLinkColors.TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Icon(
                        Icons.Rounded.KeyboardArrowDown,
                        contentDescription = s.switchPhoneDesc,
                        tint = FoldLinkColors.TextSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }

                DropdownMenu(
                    expanded = showDeviceSwitcherDropdown,
                    onDismissRequest = { showDeviceSwitcherDropdown = false }
                ) {
                    state.usbDevices.forEach { dev ->
                        DropdownMenuItem(
                            text = { Text("USB: ${dev.displayName}", fontSize = 12.5.sp) },
                            leadingIcon = { Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                showDeviceSwitcherDropdown = false
                                onConnectUsb(dev.device)
                            }
                        )
                    }
                    state.wifiConnectDevices.forEach { dev ->
                        DropdownMenuItem(
                            text = { Text("Wi-Fi: ${dev.serviceName} (${dev.host})", fontSize = 12.5.sp) },
                            leadingIcon = { Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                showDeviceSwitcherDropdown = false
                                onConnectWifi(dev.host, dev.port)
                            }
                        )
                    }
                    state.savedEndpoints.forEach { ep ->
                        DropdownMenuItem(
                            text = { Text("${ep.name} (${ep.host}:${ep.port})", fontSize = 12.5.sp) },
                            leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                showDeviceSwitcherDropdown = false
                                onConnectWifi(ep.host, ep.port)
                            }
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(s.managePairAnother, fontSize = 12.5.sp) },
                        onClick = {
                            showDeviceSwitcherDropdown = false
                            activeOverlay = DrawerOverlayPanel.DEVICES
                        }
                    )
                }
            }

            val transportShort = if (profile.transportType == AdbTransportType.USB) "USB-C" else "Wi-Fi"
            val transportIcon = if (profile.transportType == AdbTransportType.USB) Icons.Rounded.Usb else Icons.Rounded.Wifi
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = transportIcon,
                    contentDescription = null,
                    tint = FoldLinkColors.PrimaryCyan,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = if (state.activeCastWindowCount > 0) {
                        "$transportShort • ${state.activeCastWindowCount}"
                    } else {
                        transportShort
                    },
                    color = FoldLinkColors.TextSecondary,
                    fontSize = 10.5.sp
                )
            }
        }

        // ---- LIVE CALL CONTROL CARD (only shown when phone is ringing or in a call) ----
        AnimatedVisibility(visible = state.callStatus.state != PhoneCallState.IDLE) {
            CallControlCard(
                callStatus = state.callStatus,
                onAnswer = onAnswerCall,
                onEnd = onEndCall,
                onToggleSpeaker = onToggleCallSpeaker
            )
        }

        // ---- TOP SEARCH PILL + SETTINGS GEAR ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = FoldLinkColors.SearchPillBg,
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(start = 13.dp, end = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = s.searchAppsPlaceholder,
                        tint = FoldLinkColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )

                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = s.searchAppsPlaceholder,
                                color = FoldLinkColors.TextSecondary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = {
                                searchQuery = it
                                if (activeOverlay != DrawerOverlayPanel.NONE) {
                                    activeOverlay = DrawerOverlayPanel.NONE
                                }
                            },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = FoldLinkColors.TextPrimary,
                                fontSize = 13.sp
                            ),
                            cursorBrush = SolidColor(FoldLinkColors.PrimaryCyan),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    if (searchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = { searchQuery = "" },
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = s.clearDesc,
                                tint = FoldLinkColors.TextSecondary,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(
                                if (activeOverlay == DrawerOverlayPanel.OPTIONS_MENU) FoldLinkColors.PrimaryCyan.copy(alpha = 0.25f)
                                else FoldLinkColors.ChevronCircleBg
                            )
                            .clickable {
                                activeOverlay = if (activeOverlay == DrawerOverlayPanel.OPTIONS_MENU) {
                                    DrawerOverlayPanel.NONE
                                } else {
                                    DrawerOverlayPanel.OPTIONS_MENU
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (activeOverlay == DrawerOverlayPanel.OPTIONS_MENU) {
                                Icons.Rounded.KeyboardArrowUp
                            } else {
                                Icons.Rounded.KeyboardArrowDown
                            },
                            contentDescription = s.optionsDesc,
                            tint = if (activeOverlay == DrawerOverlayPanel.OPTIONS_MENU) {
                                FoldLinkColors.PrimaryCyan
                            } else {
                                FoldLinkColors.TextPrimary
                            },
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // Notifications Bell with live M3E BadgedBox + FilledTonalIconButton
            val notifCount = state.phoneNotifications.size
            val showNotifWarn = state.companionConnected && !state.notifAccessState.listenerGranted
            BadgedBox(
                badge = {
                    if (notifCount > 0 || showNotifWarn) {
                        Badge(
                            containerColor = if (notifCount > 0) FoldLinkColors.PrimaryCyan else FoldLinkColors.FoldGold,
                            contentColor = Color(0xFF062E6F)
                        ) {
                            Text(if (notifCount > 99) "99+" else if (notifCount > 0) notifCount.toString() else "!")
                        }
                    }
                }
            ) {
                FilledTonalIconButton(
                    onClick = {
                        activeOverlay = if (activeOverlay == DrawerOverlayPanel.NOTIFICATIONS) {
                            DrawerOverlayPanel.NONE
                        } else {
                            DrawerOverlayPanel.NOTIFICATIONS
                        }
                    },
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = if (activeOverlay == DrawerOverlayPanel.NOTIFICATIONS) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            FoldLinkColors.SearchPillBg
                        },
                        contentColor = if (activeOverlay == DrawerOverlayPanel.NOTIFICATIONS) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            FoldLinkColors.TextPrimary
                        }
                    ),
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Notifications,
                        contentDescription = s.notificationsCenterTitle,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }

            // Settings gear
            FilledTonalIconButton(
                onClick = {
                    activeOverlay = if (activeOverlay == DrawerOverlayPanel.SETTINGS) {
                        DrawerOverlayPanel.NONE
                    } else {
                        DrawerOverlayPanel.SETTINGS
                    }
                },
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = if (activeOverlay == DrawerOverlayPanel.SETTINGS) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        FoldLinkColors.SearchPillBg
                    },
                    contentColor = if (activeOverlay == DrawerOverlayPanel.SETTINGS) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        FoldLinkColors.TextPrimary
                    }
                ),
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = s.settingsDesc,
                    modifier = Modifier.size(19.dp)
                )
            }
        }

        // ---- OVERLAY PANELS ----
        AnimatedVisibility(visible = activeOverlay == DrawerOverlayPanel.OPTIONS_MENU) {
            QuickOptionsPanel(
                state = state,
                showSystemApps = showSystemApps,
                onToggleSystemApps = { showSystemApps = !showSystemApps },
                onLaunchMode = { mode ->
                    activeOverlay = DrawerOverlayPanel.NONE
                    onLaunchScreenMode(mode)
                },
                onSwitchUsbToWifi = onSwitchUsbToWifi,
                onOpenClipboard = { activeOverlay = DrawerOverlayPanel.CLIPBOARD },
                onOpenSettings = { activeOverlay = DrawerOverlayPanel.SETTINGS },
                onOpenDevices = { activeOverlay = DrawerOverlayPanel.DEVICES },
                onRefreshApps = {
                    activeOverlay = DrawerOverlayPanel.NONE
                    onRefreshApps()
                },
                onDisconnect = onDisconnect
            )
        }

        AnimatedVisibility(visible = activeOverlay == DrawerOverlayPanel.CLIPBOARD) {
            CompactClipboardPanel(
                state = state,
                onClose = { activeOverlay = DrawerOverlayPanel.NONE },
                onToggleAutoSync = { v -> onUpdateSettings { it.copy(autoSyncClipboard = v) } },
                onPushClipboard = onPushClipboard,
                onPullClipboard = onPullClipboard,
                onSendCustomText = onSendCustomClipboard,
                onCopyToHost = onCopyClipboardToHost,
                onClear = onClearClipboardHistory
            )
        }

        AnimatedVisibility(visible = activeOverlay == DrawerOverlayPanel.SETTINGS) {
            CompactSettingsPanel(
                state = state,
                onClose = { activeOverlay = DrawerOverlayPanel.NONE },
                onRefreshApps = {
                    activeOverlay = DrawerOverlayPanel.NONE
                    onRefreshApps()
                },
                onOpenDevices = { activeOverlay = DrawerOverlayPanel.DEVICES },
                onCopyDiagnostics = onCopyDiagnostics,
                onCheckForUpdates = { appController?.checkForUpdates() },
                onDownloadUpdate = { appController?.downloadAndInstallUpdate() },
                onInstallUpdate = { appController?.installDownloadedUpdate() },
                onSaveUpdateToken = { token -> appController?.saveGitHubUpdateToken(token) },
                getSavedUpdateToken = { appController?.getSavedGitHubUpdateToken().orEmpty() },
                onUpdate = onUpdateSettings
            )
        }

        // ---- MAIN APPS DRAWER OR NOTIFICATIONS TAB ----
        if (activeOverlay == DrawerOverlayPanel.NONE ||
            activeOverlay == DrawerOverlayPanel.OPTIONS_MENU ||
            activeOverlay == DrawerOverlayPanel.NOTIFICATIONS
        ) {
            val selectedTabIndex = if (activeOverlay == DrawerOverlayPanel.NOTIFICATIONS) 1 else 0
            PrimaryTabRow(
                selectedTabIndex = selectedTabIndex,
                containerColor = FoldLinkColors.SidebarBg,
                contentColor = FoldLinkColors.PrimaryCyan
            ) {
                Tab(
                    selected = selectedTabIndex == 0,
                    onClick = { activeOverlay = DrawerOverlayPanel.NONE },
                    text = { Text(s.filterAll, fontSize = 12.5.sp, maxLines = 1) },
                    icon = { Icon(Icons.Rounded.Apps, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                Tab(
                    selected = selectedTabIndex == 1,
                    onClick = { activeOverlay = DrawerOverlayPanel.NOTIFICATIONS },
                    text = {
                        val count = state.phoneNotifications.size
                        Text(
                            if (count > 0) "${s.notificationsCenterTitle} ($count)" else s.notificationsCenterTitle,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    icon = { Icon(Icons.Rounded.Notifications, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
            }
            if (activeOverlay == DrawerOverlayPanel.NOTIFICATIONS) {
                NotificationCenterPanel(
                    state = state,
                    loadNotifAppIconBitmap = loadNotifAppIconBitmap,
                    onOpenNotification = onOpenNotification,
                    onSendAction = onSendNotifAction,
                    onDismissNotification = onDismissNotification,
                    onRefreshNotifications = onRefreshNotifications,
                    onMediaControl = onMediaControl,
                    cachedIconRevision = notifIconRevision,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AppDrawerFilter.entries.forEach { f ->
                        val filterLabel = when (f) {
                            AppDrawerFilter.ALL -> s.filterAll
                            AppDrawerFilter.FAVORITES -> s.filterFavorites
                            AppDrawerFilter.RECENTS -> s.filterRecents
                        }
                        FilterChip(
                            selected = drawerFilter == f,
                            onClick = { drawerFilter = f },
                            label = { Text(filterLabel, fontSize = 11.5.sp) },
                            modifier = Modifier.height(30.dp)
                        )
                    }
                }

                val filteredApps = remember(
                    state.installedApps,
                    state.recentPackages,
                    searchQuery,
                    showSystemApps,
                    drawerFilter,
                    state.settings.excludeSensitiveApps
                ) {
                    val q = searchQuery.trim()
                    val base = state.installedApps.filter { app ->
                        val excludedSensitive = state.settings.excludeSensitiveApps && SensitiveApps.isSensitive(app.packageName)
                        val matchesSys = showSystemApps || !app.isSystem || app.isPinned
                        val matchesQ = q.isEmpty() ||
                            app.name.contains(q, ignoreCase = true) ||
                            app.packageName.contains(q, ignoreCase = true)
                        !excludedSensitive && matchesSys && matchesQ
                    }
                    when (drawerFilter) {
                        AppDrawerFilter.ALL -> base
                        AppDrawerFilter.FAVORITES -> base.filter { it.isPinned }
                        AppDrawerFilter.RECENTS -> {
                            val map = base.associateBy { it.packageName }
                            state.recentPackages.mapNotNull { map[it] }
                        }
                    }
                }

                val recentStripApps = remember(state.installedApps, state.recentPackages, state.settings.excludeSensitiveApps) {
                    val map = state.installedApps.associateBy { it.packageName }
                    state.recentPackages
                        .filterNot { state.settings.excludeSensitiveApps && SensitiveApps.isSensitive(it) }
                        .mapNotNull { map[it] }
                        .take(6)
                }

                if (drawerFilter == AppDrawerFilter.ALL && searchQuery.isBlank() && recentStripApps.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = s.recentsHeader,
                            color = FoldLinkColors.TextSecondary,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            recentStripApps.forEach { app ->
                                RecentChipTile(
                                    app = app,
                                    loadIconBitmap = loadIconBitmap,
                                    onClick = { onLaunchApp(app, null) }
                                )
                            }
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (state.isLoadingApps && filteredApps.isEmpty()) {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                color = FoldLinkColors.PrimaryCyan,
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(30.dp)
                            )
                            Text(
                                s.loadingApps,
                                color = FoldLinkColors.TextSecondary,
                                fontSize = 13.sp
                            )
                        }
                    } else if (filteredApps.isEmpty()) {
                        Text(
                            text = when (drawerFilter) {
                                AppDrawerFilter.FAVORITES -> s.emptyFavorites
                                AppDrawerFilter.RECENTS -> s.emptyRecents
                                AppDrawerFilter.ALL -> s.emptyApps
                            },
                            color = FoldLinkColors.TextSecondary,
                            fontSize = 12.5.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp)
                        )
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(4),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(filteredApps, key = { it.packageName }) { app ->
                                AppCastIconTile(
                                    app = app,
                                    loadIconBitmap = loadIconBitmap,
                                    onOpenDefault = { onLaunchApp(app, null) },
                                    onToggleFavorite = { onToggleFavorite(app.packageName) },
                                    onPinShortcut = { onPinShortcut(app) }
                                )
                            }
                        }
                    }
                }
            }

            // ---- PERSISTENT PHONE MUSIC / AUDIO CONTROL STRIP ----
            HorizontalDivider(color = FoldLinkColors.BorderSubtle.copy(alpha = 0.5f))
            PhoneAudioMediaStrip(
                audioStreaming = state.audioStreaming,
                audioMuted = state.audioMuted,
                onToggleMute = {
                    if (!state.audioStreaming) onRestartAudio() else onToggleAudioMuted()
                },
                onPrev = { onSendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS) },
                onPlayPause = { onSendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) },
                onNext = { onSendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT) }
            )

            // ---- TRANSVERSAL BOTTOM BAR: Apps | Alerts | Mirror | Clipboard ----
            HorizontalDivider(color = FoldLinkColors.BorderSubtle.copy(alpha = 0.6f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(FoldLinkColors.SidebarBg)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                BottomQuickPill(
                    icon = Icons.Rounded.Apps,
                    label = s.tabApps,
                    accent = FoldLinkColors.PrimaryCyan,
                    selected = activeOverlay == DrawerOverlayPanel.NONE,
                    modifier = Modifier.weight(1f),
                    onClick = { activeOverlay = DrawerOverlayPanel.NONE }
                )
                BottomQuickPill(
                    icon = Icons.Rounded.Notifications,
                    label = if (state.phoneNotifications.isNotEmpty()) {
                        "${s.tabNotifications} (${state.phoneNotifications.size})"
                    } else {
                        s.tabNotifications
                    },
                    accent = FoldLinkColors.PrimaryCyan,
                    selected = activeOverlay == DrawerOverlayPanel.NOTIFICATIONS,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        activeOverlay = if (activeOverlay == DrawerOverlayPanel.NOTIFICATIONS) {
                            DrawerOverlayPanel.NONE
                        } else {
                            DrawerOverlayPanel.NOTIFICATIONS
                        }
                    }
                )
                BottomQuickPill(
                    icon = Icons.Rounded.PhoneAndroid,
                    label = s.tabMirror,
                    accent = FoldLinkColors.TextPrimary,
                    selected = false,
                    modifier = Modifier.weight(1f),
                    onClick = { onLaunchScreenMode(DisplayMode.NATIVE_MIRROR) }
                )
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (activeOverlay == DrawerOverlayPanel.CLIPBOARD) FoldLinkColors.PrimaryCyan.copy(alpha = 0.22f)
                            else FoldLinkColors.SearchPillBg
                        )
                        .clickable {
                            activeOverlay = if (activeOverlay == DrawerOverlayPanel.CLIPBOARD) {
                                DrawerOverlayPanel.NONE
                            } else {
                                DrawerOverlayPanel.CLIPBOARD
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.ContentPaste,
                        contentDescription = s.clipboardLabel,
                        tint = FoldLinkColors.PrimaryCyan,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CallControlCard(
    callStatus: CallStatus,
    onAnswer: () -> Unit,
    onEnd: () -> Unit,
    onToggleSpeaker: () -> Unit
) {
    val s = LocalStrings.current
    val ringing = callStatus.state == PhoneCallState.RINGING
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (ringing) Color(0xFF064E3B) else Color(0xFF1E3A8A),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.Call, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (ringing) s.incomingCallBanner else s.activeCallBanner,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Text(
                        text = s.callAudioHint,
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 10.5.sp
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (ringing) {
                    Button(
                        onClick = onAnswer,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Call, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(s.answerCall, fontSize = 12.sp, color = Color.White)
                    }
                } else {
                    OutlinedButton(
                        onClick = onToggleSpeaker,
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.5f)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            Icons.Rounded.SpeakerPhone,
                            contentDescription = null,
                            tint = if (callStatus.speakerOn) Color(0xFF34D399) else Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            if (callStatus.speakerOn) s.speakerOn else s.phoneSpeaker,
                            fontSize = 12.sp,
                            color = Color.White
                        )
                    }
                }
                Button(
                    onClick = onEnd,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444)),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.CallEnd, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (ringing) s.rejectCall else s.hangUpCall, fontSize = 12.sp, color = Color.White)
                }
            }
        }
    }
}

@Composable
private fun PhoneAudioMediaStrip(
    audioStreaming: Boolean,
    audioMuted: Boolean,
    onToggleMute: () -> Unit,
    onPrev: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit
) {
    val s = LocalStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(FoldLinkColors.SurfaceCard)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.MusicNote,
            contentDescription = null,
            tint = if (audioStreaming && !audioMuted) FoldLinkColors.SuccessGreen else FoldLinkColors.TextSecondary,
            modifier = Modifier.size(15.dp)
        )
        Text(
            text = when {
                !audioStreaming -> s.audioOffTap
                audioMuted -> s.audioMuted
                else -> s.audioStreamingToHost
            },
            color = if (audioStreaming && !audioMuted) FoldLinkColors.TextPrimary else FoldLinkColors.TextSecondary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .clickable { onToggleMute() }
        )
        IconButton(onClick = onPrev, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Rounded.SkipPrevious, contentDescription = s.mediaPrevDesc, tint = FoldLinkColors.TextPrimary, modifier = Modifier.size(17.dp))
        }
        IconButton(onClick = onPlayPause, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Rounded.PlayArrow, contentDescription = s.mediaPlayPauseDesc, tint = FoldLinkColors.PrimaryCyan, modifier = Modifier.size(19.dp))
        }
        IconButton(onClick = onNext, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Rounded.SkipNext, contentDescription = s.mediaNextDesc, tint = FoldLinkColors.TextPrimary, modifier = Modifier.size(17.dp))
        }
        IconButton(onClick = onToggleMute, modifier = Modifier.size(28.dp)) {
            Icon(
                if (audioMuted || !audioStreaming) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                contentDescription = s.mutePhoneAudioDesc,
                tint = if (audioStreaming && !audioMuted) FoldLinkColors.PrimaryCyan else FoldLinkColors.TextSecondary,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

private val appIconBitmapCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
}

@Composable
private fun rememberAppIconImageBitmap(
    iconPath: String?,
    loadIconBitmap: (String?) -> Bitmap?
): ImageBitmap? {
    if (iconPath.isNullOrBlank()) return null
    var bitmap by remember(iconPath) { mutableStateOf(appIconBitmapCache.get(iconPath)) }
    LaunchedEffect(iconPath) {
        if (bitmap == null) {
            val loaded = withContext(Dispatchers.IO) { loadIconBitmap(iconPath) }
            if (loaded != null) {
                appIconBitmapCache.put(iconPath, loaded)
            }
            bitmap = loaded
        }
    }
    return remember(bitmap) { bitmap?.asImageBitmap() }
}

@Composable
private fun RecentChipTile(
    app: RemoteAppInfo,
    loadIconBitmap: (String?) -> Bitmap?,
    onClick: () -> Unit
) {
    val iconBitmap = rememberAppIconImageBitmap(app.iconPath, loadIconBitmap)
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = FoldLinkColors.SurfaceCard,
        modifier = Modifier.clickable { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (iconBitmap != null) {
                Image(
                    bitmap = iconBitmap,
                    contentDescription = app.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                )
            } else {
                AppMonogramBadge(name = app.name, packageName = app.packageName, sizeDp = 22)
            }
            Text(
                text = app.name,
                color = FoldLinkColors.TextPrimary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AppCastIconTile(
    app: RemoteAppInfo,
    loadIconBitmap: (String?) -> Bitmap?,
    onOpenDefault: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPinShortcut: () -> Unit
) {
    val s = LocalStrings.current
    var showModeMenu by remember { mutableStateOf(false) }

    val iconBitmap = rememberAppIconImageBitmap(app.iconPath, loadIconBitmap)

    Box(contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .combinedClickable(
                    onClick = onOpenDefault,
                    onLongClick = { showModeMenu = true }
                )
                .padding(vertical = 6.dp, horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box {
                if (iconBitmap != null) {
                    Image(
                        bitmap = iconBitmap,
                        contentDescription = app.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(50.dp)
                            .clip(CircleShape)
                    )
                } else {
                    AppMonogramBadge(name = app.name, packageName = app.packageName, sizeDp = 50)
                }
                if (app.isPinned) {
                    Icon(
                        Icons.Rounded.Star,
                        contentDescription = s.favoriteDesc,
                        tint = Color(0xFFFBBF24),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(14.dp)
                    )
                }
            }

            Text(
                text = app.name,
                color = FoldLinkColors.TextPrimary,
                fontSize = 11.5.sp,
                lineHeight = 14.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        DropdownMenu(
            expanded = showModeMenu,
            onDismissRequest = { showModeMenu = false }
        ) {
            DropdownMenuItem(
                text = { Text(if (app.isPinned) s.removeFromFavorites else s.addToFavorites) },
                leadingIcon = {
                    Icon(
                        if (app.isPinned) Icons.Rounded.StarOutline else Icons.Rounded.Star,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                onClick = {
                    showModeMenu = false
                    onToggleFavorite()
                }
            )
            DropdownMenuItem(
                text = { Text(s.pinShortcut) },
                leadingIcon = { Icon(Icons.Rounded.PushPin, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = {
                    showModeMenu = false
                    onPinShortcut()
                }
            )
        }
    }
}

@Composable
private fun BottomQuickPill(
    icon: ImageVector,
    label: String,
    accent: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) FoldLinkColors.PrimaryCyan.copy(alpha = 0.22f) else FoldLinkColors.SearchPillBg,
        modifier = modifier
            .height(34.dp)
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = label,
                color = FoldLinkColors.TextPrimary,
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QuickOptionsPanel(
    state: FoldLinkCoreState,
    showSystemApps: Boolean,
    onToggleSystemApps: () -> Unit,
    onLaunchMode: (DisplayMode) -> Unit,
    onSwitchUsbToWifi: () -> Unit,
    onOpenClipboard: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDevices: () -> Unit,
    onRefreshApps: () -> Unit,
    onDisconnect: () -> Unit
) {
    val s = LocalStrings.current
    val profile = state.deviceProfile ?: return
    var mirrorMenuExpanded by remember { mutableStateOf(false) }
    val arrowRotation by animateFloatAsState(
        targetValue = if (mirrorMenuExpanded) 180f else 0f,
        label = "SplitArrowRotation"
    )
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = FoldLinkColors.SurfaceCard,
        border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        profile.displayTitle,
                        color = FoldLinkColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val postureText = if (profile.isFoldable && profile.foldPosture != FoldPosture.UNKNOWN) {
                        " • ${s.postureLabel(profile.foldPosture)}"
                    } else ""
                    Text(
                        "${profile.transportType.label} • Android ${profile.androidRelease}$postureText",
                        color = FoldLinkColors.PrimaryCyan,
                        fontSize = 11.sp
                    )
                }
                FilledTonalIconButton(onClick = onRefreshApps, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Rounded.Refresh, contentDescription = s.refreshAppsDesc, modifier = Modifier.size(18.dp))
                }
            }

            if (profile.transportType == AdbTransportType.USB) {
                FilledTonalButton(
                    onClick = onSwitchUsbToWifi,
                    modifier = Modifier.fillMaxWidth().height(38.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                ) {
                    Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(s.switchUsbToWifi, fontSize = 12.sp)
                }
            }

            Box(modifier = Modifier.fillMaxWidth()) {
                SplitButtonLayout(
                    modifier = Modifier.fillMaxWidth(),
                    leadingButton = {
                        SplitButtonDefaults.LeadingButton(
                            onClick = { onLaunchMode(DisplayMode.NATIVE_MIRROR) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                Icons.Rounded.PhoneAndroid,
                                contentDescription = null,
                                modifier = Modifier.size(SplitButtonDefaults.LeadingIconSize)
                            )
                            Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                            Text(s.chipMirror, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    trailingButton = {
                        SplitButtonDefaults.TrailingButton(
                            checked = mirrorMenuExpanded,
                            onCheckedChange = { mirrorMenuExpanded = it }
                        ) {
                            Icon(
                                Icons.Rounded.KeyboardArrowDown,
                                contentDescription = s.optionsDesc,
                                modifier = Modifier
                                    .size(SplitButtonDefaults.TrailingIconSize)
                                    .graphicsLayer { rotationZ = arrowRotation }
                            )
                        }
                    }
                )
                DropdownMenu(
                    expanded = mirrorMenuExpanded,
                    onDismissRequest = { mirrorMenuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text(s.chipMirror) },
                        leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null) },
                        onClick = {
                            mirrorMenuExpanded = false
                            onLaunchMode(DisplayMode.NATIVE_MIRROR)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(s.reloadApps) },
                        leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                        onClick = {
                            mirrorMenuExpanded = false
                            onRefreshApps()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(s.disconnectDesc, color = FoldLinkColors.DangerRed) },
                        leadingIcon = { Icon(Icons.Rounded.LinkOff, contentDescription = null, tint = FoldLinkColors.DangerRed) },
                        onClick = {
                            mirrorMenuExpanded = false
                            onDisconnect()
                        }
                    )
                }
            }

            SegmentedListColumn {
                SegmentedListSwitchItem(
                    index = 0,
                    count = 1,
                    label = s.showSystemApps,
                    checked = showSystemApps,
                    onCheckedChange = { onToggleSystemApps() }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ButtonGroup(
                    modifier = Modifier.weight(1f),
                    overflowIndicator = {}
                ) {
                    clickableItem(
                        onClick = onOpenClipboard,
                        label = s.clipboardLabel,
                        weight = 1f
                    )
                    clickableItem(
                        onClick = onOpenSettings,
                        label = s.settingsLabel,
                        weight = 1f
                    )
                    clickableItem(
                        onClick = onOpenDevices,
                        label = s.devicesLabel,
                        weight = 1f
                    )
                }
                FilledTonalIconButton(
                    onClick = onDisconnect,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = FoldLinkColors.DangerRed.copy(alpha = 0.16f),
                        contentColor = FoldLinkColors.DangerRed
                    ),
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(Icons.Rounded.LinkOff, contentDescription = s.disconnectDesc, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun CompactClipboardPanel(
    state: FoldLinkCoreState,
    onClose: () -> Unit,
    onToggleAutoSync: (Boolean) -> Unit,
    onPushClipboard: (Boolean) -> Unit,
    onPullClipboard: () -> Unit,
    onSendCustomText: (String, Boolean) -> Unit,
    onCopyToHost: (String) -> Unit,
    onClear: () -> Unit
) {
    val s = LocalStrings.current
    var draft by remember { mutableStateOf("") }
    val statusText = when (state.clipboardStatusKind) {
        ClipboardStatusKind.READY -> s.clipReady
        ClipboardStatusKind.SENT -> s.clipSent
        ClipboardStatusKind.SENT_AND_PASTED -> s.clipSentAndPasted
        ClipboardStatusKind.RECEIVED -> s.clipReceived
        ClipboardStatusKind.COPIED_TO_HOST -> s.clipCopiedToHost
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(s.clipboardSyncedTitle, color = FoldLinkColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            TextButton(onClick = onClose) { Text(s.backToApps) }
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = FoldLinkColors.SurfaceCard,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.Sync, contentDescription = null, tint = FoldLinkColors.PrimaryCyan, modifier = Modifier.size(18.dp))
                    Column {
                        Text(s.autoSync, color = FoldLinkColors.TextPrimary, fontSize = 13.sp)
                        Text(statusText, color = FoldLinkColors.TextSecondary, fontSize = 11.sp)
                    }
                }
                Switch(checked = state.settings.autoSyncClipboard, onCheckedChange = onToggleAutoSync)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = { onPushClipboard(true) }, modifier = Modifier.weight(1f)) {
                Text(s.pasteOnPhone, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(onClick = onPullClipboard, modifier = Modifier.weight(1f)) {
                Text(s.pullFromPhone, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            placeholder = { Text(s.sendQuickTextPlaceholder, fontSize = 13.sp) },
            singleLine = false,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth()
        )
        if (draft.isNotEmpty()) {
            Button(
                onClick = {
                    onSendCustomText(draft, true)
                    draft = ""
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(s.sendAndPaste)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("${s.historyTitle} (${state.clipboardHistory.size})", color = FoldLinkColors.TextSecondary, fontSize = 12.sp)
            if (state.clipboardHistory.isNotEmpty()) {
                TextButton(onClick = onClear) { Text(s.clearAction, fontSize = 12.sp) }
            }
        }

        state.clipboardHistory.forEach { item ->
            val dirLabel = when (item.direction) {
                ClipboardDirection.HOST_TO_PHONE -> s.clipDirHostToPhone
                ClipboardDirection.PHONE_TO_HOST -> s.clipDirPhoneToHost
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = FoldLinkColors.SurfaceCard,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(dirLabel, color = FoldLinkColors.PrimaryCyan, fontSize = 10.sp)
                        Text(item.text, color = FoldLinkColors.TextPrimary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { onCopyToHost(item.text) }, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = s.copyAction, tint = FoldLinkColors.PrimaryCyan, modifier = Modifier.size(16.dp))
                    }
                    IconButton(onClick = { onSendCustomText(item.text, true) }, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = s.pasteAction, tint = FoldLinkColors.SamsungBlue, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CompactSettingsPanel(
    state: FoldLinkCoreState,
    onClose: () -> Unit,
    onRefreshApps: () -> Unit,
    onOpenDevices: () -> Unit,
    onCopyDiagnostics: () -> String,
    onCheckForUpdates: () -> Unit = {},
    onDownloadUpdate: () -> Unit = {},
    onInstallUpdate: () -> Unit = {},
    onSaveUpdateToken: (String) -> Unit = {},
    getSavedUpdateToken: () -> String = { "" },
    onUpdate: ((StreamSettings) -> StreamSettings) -> Unit
) {
    val s = LocalStrings.current
    val settings = state.settings
    val profile = state.deviceProfile
    val updateState = state.updateState
    var showLogConsole by remember { mutableStateOf(false) }
    var showTokenDialog by remember { mutableStateOf(false) }
    var tokenDraft by remember { mutableStateOf("") }
    var developerTapCount by remember { mutableStateOf(0) }
    val showDeveloperLogs = developerTapCount >= 5
    val diagLines by if (showLogConsole) {
        DiagnosticLogBuffer.entries.collectAsStateWithLifecycle()
    } else {
        remember { mutableStateOf(emptyList()) }
    }
    val selectedLang = AppLanguage.fromCode(settings.languageCode)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${s.settingsHeaderPrefix} • FoldLink v${BuildConfig.VERSION_NAME}",
                color = FoldLinkColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                modifier = Modifier.clickable {
                    if (developerTapCount < 5) developerTapCount++
                }
            )
            TextButton(onClick = onClose) { Text(s.backLabel) }
        }

        // Language selector (Auto system detection + 11 languages)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Rounded.Language, contentDescription = null, tint = FoldLinkColors.PrimaryCyan, modifier = Modifier.size(16.dp))
            Text(s.languageSectionLabel, color = FoldLinkColors.TextSecondary, fontSize = 12.sp)
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            AppLanguage.selectableLanguages.forEach { lang ->
                val chipLabel = if (lang == AppLanguage.AUTO) s.languageAutoLabel else lang.nativeName
                FilterChip(
                    selected = selectedLang == lang,
                    onClick = { onUpdate { it.copy(languageCode = lang.code) } },
                    label = { Text(chipLabel, fontSize = 11.5.sp) }
                )
            }
        }

        ButtonGroup(
            modifier = Modifier.fillMaxWidth(),
            overflowIndicator = {}
        ) {
            clickableItem(
                onClick = onRefreshApps,
                label = s.reloadApps,
                icon = { Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp)) },
                weight = 1f
            )
            clickableItem(
                onClick = onOpenDevices,
                label = s.devicesLabel,
                icon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null, modifier = Modifier.size(16.dp)) },
                weight = 1f
            )
        }

        Surface(
            shape = RoundedCornerShape(10.dp),
            color = FoldLinkColors.SurfaceCard,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    "${s.engineLabel} v${ScrcpyServerDeployer.SERVER_VERSION} • ${if (state.companionConnected) s.companionOk else s.noCompanion} • ${if (state.audioStreaming) s.audioOn else s.audioOff}",
                    color = FoldLinkColors.PrimaryCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (profile != null) {
                    Text(
                        "${s.realScreenPrefix}: ${profile.physicalWidth}×${profile.physicalHeight} @ ${profile.physicalDensity}dpi • Android ${profile.androidRelease}" +
                            (profile.oneUiVersion?.let { " • One UI $it" } ?: ""),
                        color = FoldLinkColors.TextSecondary,
                        fontSize = 10.5.sp
                    )
                }
                if (showDeveloperLogs && state.catalogDiagnostic.isNotBlank()) {
                    Text(state.catalogDiagnostic, color = FoldLinkColors.TextSecondary, fontSize = 10.5.sp)
                }
            }
        }

        // In-App Update Card
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = FoldLinkColors.SurfaceCard,
            border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Rounded.SystemUpdate,
                            contentDescription = null,
                            tint = FoldLinkColors.PrimaryCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "v${updateState.currentVersion.ifBlank { BuildConfig.VERSION_NAME }}",
                            color = FoldLinkColors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (updateState.hasSavedToken) {
                            Text(
                                text = "• ${s.updateTokenSaved}",
                                color = FoldLinkColors.SuccessGreen,
                                fontSize = 10.5.sp
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            tokenDraft = getSavedUpdateToken()
                            showTokenDialog = true
                        },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Key,
                            contentDescription = s.updateTokenTitle,
                            tint = if (updateState.hasSavedToken) FoldLinkColors.PrimaryCyan else FoldLinkColors.TextSecondary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }

                when (updateState.status) {
                    UpdateStatus.IDLE -> {
                        OutlinedButton(onClick = onCheckForUpdates, modifier = Modifier.fillMaxWidth()) {
                            Text(s.checkForUpdates, fontSize = 12.sp)
                        }
                    }
                    UpdateStatus.CHECKING -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(s.checkingForUpdates, color = FoldLinkColors.TextSecondary, fontSize = 11.5.sp)
                        }
                    }
                    UpdateStatus.UP_TO_DATE -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${s.upToDateLabel} (${updateState.latestVersion ?: "v${BuildConfig.VERSION_NAME}"})",
                                color = FoldLinkColors.SuccessGreen,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                            TextButton(onClick = onCheckForUpdates) {
                                Text(s.checkForUpdates, fontSize = 11.sp)
                            }
                        }
                    }
                    UpdateStatus.UPDATE_AVAILABLE -> {
                        Text(
                            text = "${s.updateAvailablePrefix} ${updateState.latestVersion.orEmpty()}",
                            color = FoldLinkColors.PrimaryCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        if (updateState.releaseNotes.isNotBlank()) {
                            Text(
                                text = updateState.releaseNotes.trim(),
                                color = FoldLinkColors.TextSecondary,
                                fontSize = 10.5.sp,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Button(onClick = onDownloadUpdate, modifier = Modifier.fillMaxWidth()) {
                            Text(s.downloadAndInstall, fontSize = 12.sp)
                        }
                    }
                    UpdateStatus.DOWNLOADING -> {
                        Text(
                            text = "${s.downloadingUpdatePrefix} ${updateState.downloadProgressPercent}%",
                            color = FoldLinkColors.PrimaryCyan,
                            fontSize = 11.5.sp
                        )
                        LinearProgressIndicator(
                            progress = { (updateState.downloadProgressPercent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    UpdateStatus.NEEDS_INSTALL_PERMISSION -> {
                        Text(
                            text = s.installPermissionHint,
                            color = FoldLinkColors.FoldGold,
                            fontSize = 11.sp
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(onClick = onInstallUpdate, modifier = Modifier.weight(1f)) {
                                Text(s.openInstallSettings, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Button(onClick = onInstallUpdate, modifier = Modifier.weight(1f)) {
                                Text(s.installApkLabel, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    UpdateStatus.READY_TO_INSTALL -> {
                        Button(onClick = onInstallUpdate, modifier = Modifier.fillMaxWidth()) {
                            Text(s.installApkLabel, fontSize = 12.sp)
                        }
                    }
                    UpdateStatus.ERROR -> {
                        Text(
                            text = updateState.errorMessage ?: "Update error",
                            color = FoldLinkColors.DangerRed,
                            fontSize = 11.sp
                        )
                        OutlinedButton(onClick = onCheckForUpdates, modifier = Modifier.fillMaxWidth()) {
                            Text(s.retryAction, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        if (showTokenDialog) {
            AlertDialog(
                onDismissRequest = { showTokenDialog = false },
                title = { Text(s.updateTokenTitle, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(s.updateTokenHint, fontSize = 11.5.sp, color = FoldLinkColors.TextSecondary)
                        OutlinedTextField(
                            value = tokenDraft,
                            onValueChange = { tokenDraft = it },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            placeholder = { Text("ghp_... / github_pat_...", fontSize = 12.sp) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            onSaveUpdateToken(tokenDraft)
                            showTokenDialog = false
                        }
                    ) {
                        Text(s.saveAction)
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (updateState.hasSavedToken) {
                            TextButton(
                                onClick = {
                                    tokenDraft = ""
                                    onSaveUpdateToken("")
                                    showTokenDialog = false
                                }
                            ) {
                                Text(s.clearTokenAction, color = FoldLinkColors.DangerRed)
                            }
                        }
                        TextButton(onClick = { showTokenDialog = false }) {
                            Text(s.cancelAction)
                        }
                    }
                }
            )
        }

        Text(
            text = "Stream Quality & Windows",
            color = MaterialTheme.colorScheme.primary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 8.dp)
        )
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = FoldLinkColors.SurfaceCard,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(s.maxFpsLabel, color = FoldLinkColors.TextSecondary, fontSize = 12.sp)
                ButtonGroup(
                    modifier = Modifier.fillMaxWidth(),
                    overflowIndicator = {}
                ) {
                    listOf(30, 60, 90, 120).forEach { fps ->
                        toggleableItem(
                            weight = 1f,
                            checked = settings.maxFps == fps,
                            onCheckedChange = { onUpdate { it.copy(maxFps = fps) } },
                            label = "$fps"
                        )
                    }
                }

                Text(s.videoCodecLabel, color = FoldLinkColors.TextSecondary, fontSize = 12.sp)
                ButtonGroup(
                    modifier = Modifier.fillMaxWidth(),
                    overflowIndicator = {}
                ) {
                    VideoCodecPreference.entries.forEach { c ->
                        toggleableItem(
                            weight = 1f,
                            checked = settings.codec == c,
                            onCheckedChange = { onUpdate { it.copy(codec = c) } },
                            label = c.scrcpyName.uppercase()
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(s.bitrateLabel, color = FoldLinkColors.TextSecondary, fontSize = 12.sp)
                    Text("${settings.bitRateMbps} Mbps", color = FoldLinkColors.PrimaryCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = settings.bitRateMbps.toFloat(),
                    onValueChange = { v -> onUpdate { it.copy(bitRateMbps = v.roundToInt()) } },
                    valueRange = 4f..32f,
                    steps = 13
                )

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(s.maxWindowsLimitLabel, color = FoldLinkColors.TextSecondary, fontSize = 12.sp)
                    Text("${settings.maxSimultaneousWindows} ${s.windowsUnit}", color = FoldLinkColors.PrimaryCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = settings.maxSimultaneousWindows.toFloat(),
                    onValueChange = { v -> onUpdate { it.copy(maxSimultaneousWindows = v.roundToInt().coerceIn(1, 5)) } },
                    valueRange = 1f..5f,
                    steps = 3
                )
            }
        }

        SegmentedListColumn(title = "Connectivity & Auto-Connect") {
            SegmentedListSwitchItem(
                index = 0,
                count = 3,
                label = s.switchDirectLan,
                checked = settings.directLanTurbo,
                leadingContent = { Icon(Icons.Rounded.Bolt, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(directLanTurbo = v) } }
            )
            SegmentedListSwitchItem(
                index = 1,
                count = 3,
                label = s.switchLowLatency,
                checked = settings.lowLatencyWifiMode,
                leadingContent = { Icon(Icons.Rounded.Speed, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(lowLatencyWifiMode = v) } }
            )
            SegmentedListSwitchItem(
                index = 2,
                count = 3,
                label = s.switchAutoConnectKnown,
                checked = settings.autoConnectKnownDevices,
                leadingContent = { Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(autoConnectKnownDevices = v) } }
            )
        }

        val audioNotifCount = if (settings.syncNotifications) 3 else 2
        SegmentedListColumn(title = "Audio & Notifications") {
            SegmentedListSwitchItem(
                index = 0,
                count = audioNotifCount,
                label = s.switchAudio,
                checked = settings.audioEnabled,
                leadingContent = { Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(audioEnabled = v) } }
            )
            SegmentedListSwitchItem(
                index = 1,
                count = audioNotifCount,
                label = s.switchSyncNotifications,
                checked = settings.syncNotifications,
                leadingContent = { Icon(Icons.Rounded.Notifications, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(syncNotifications = v) } }
            )
            if (settings.syncNotifications) {
                SegmentedListSwitchItem(
                    index = 2,
                    count = audioNotifCount,
                    label = s.switchSyncNotificationsShade,
                    checked = settings.syncNotificationsToSystemShade,
                    leadingContent = { Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    onCheckedChange = { v -> onUpdate { it.copy(syncNotificationsToSystemShade = v) } }
                )
            }
        }

        SegmentedListColumn(title = "Phone Display & Power") {
            SegmentedListSwitchItem(
                index = 0,
                count = 3,
                label = s.switchTurnScreenOff,
                checked = settings.turnScreenOffOnMirror,
                leadingContent = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(turnScreenOffOnMirror = v) } }
            )
            SegmentedListSwitchItem(
                index = 1,
                count = 3,
                label = s.switchTurnScreenOffOnApps,
                checked = settings.turnScreenOffOnApps,
                leadingContent = { Icon(Icons.Rounded.Apps, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(turnScreenOffOnApps = v) } }
            )
            SegmentedListSwitchItem(
                index = 2,
                count = 3,
                label = s.switchStayAwake,
                checked = settings.stayAwake,
                leadingContent = { Icon(Icons.Rounded.Bolt, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(stayAwake = v) } }
            )
        }

        SegmentedListColumn(title = "Input & Privacy") {
            SegmentedListSwitchItem(
                index = 0,
                count = 3,
                label = s.switchHideSoftKb,
                checked = settings.hidePhoneSoftKeyboard,
                leadingContent = { Icon(Icons.Rounded.Keyboard, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(hidePhoneSoftKeyboard = v) } }
            )
            SegmentedListSwitchItem(
                index = 1,
                count = 3,
                label = s.switchEmulateTouch,
                checked = settings.emulateTouchForMouse,
                leadingContent = { Icon(Icons.Rounded.TouchApp, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(emulateTouchForMouse = v) } }
            )
            SegmentedListSwitchItem(
                index = 2,
                count = 3,
                label = s.switchExcludeSensitive,
                checked = settings.excludeSensitiveApps,
                leadingContent = { Icon(Icons.Rounded.Security, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onCheckedChange = { v -> onUpdate { it.copy(excludeSensitiveApps = v) } }
            )
        }

        AnimatedVisibility(visible = showDeveloperLogs) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { showLogConsole = !showLogConsole }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.BugReport, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (showLogConsole) s.hideLogs else s.viewLogs, fontSize = 11.5.sp)
                    }
                    Button(onClick = { onCopyDiagnostics() }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(s.copyLogs, fontSize = 11.5.sp)
                    }
                }

                AnimatedVisibility(visible = showLogConsole) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFF0D1117),
                        border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (diagLines.isEmpty()) s.noLogsYet else diagLines.takeLast(45).joinToString("\n"),
                            color = Color(0xFFA7F3D0),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 13.sp,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
    }
}

@Composable
private fun CompactSetupView(
    state: FoldLinkCoreState,
    showBackToDrawer: Boolean,
    onBackToDrawer: () -> Unit,
    onRefreshDiscovery: () -> Unit,
    onConnectUsb: (UsbDevice) -> Unit,
    onConnectWifi: (String, Int) -> Unit,
    onPairWifi: (String, Int, String) -> Unit,
    onRemoveSaved: (SavedWifiEndpoint) -> Unit,
    onToggleSavedAutoConnect: (String, Boolean) -> Unit,
    onDisconnect: () -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit
) {
    val s = LocalStrings.current
    var showPairingForm by remember { mutableStateOf(false) }
    var showManualIp by remember { mutableStateOf(false) }
    var showLangMenu by remember { mutableStateOf(false) }

    var pairHost by remember { mutableStateOf("") }
    var pairPort by remember { mutableStateOf("") }
    var pairCode by remember { mutableStateOf("") }

    var manualHost by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf("5555") }

    var lastAutoFilledPairingService by remember { mutableStateOf<String?>(null) }
    val firstPairing = state.wifiPairingDevices.firstOrNull()
    LaunchedEffect(firstPairing?.serviceName) {
        val serviceName = firstPairing?.serviceName
        if (firstPairing != null && serviceName != lastAutoFilledPairingService) {
            lastAutoFilledPairingService = serviceName
            if (pairHost.isBlank()) pairHost = firstPairing.host
            if (pairPort.isBlank()) pairPort = firstPairing.port.toString()
            showPairingForm = true
        }
    }

    val busy = state.connectionStatus == ConnectionStatus.CONNECTING ||
        state.connectionStatus == ConnectionStatus.RECONNECTING
    val currentLangPref = AppLanguage.fromCode(state.settings.languageCode)
    val resolvedLang = AppLanguage.resolve(state.settings.languageCode)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Top utility bar: Back/Disconnect + Quick Language Picker
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showBackToDrawer) {
                TextButton(onClick = onBackToDrawer) { Text(s.backToDrawer, fontSize = 12.sp) }
            } else {
                Box {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = FoldLinkColors.SurfaceCard,
                        border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle),
                        modifier = Modifier.clickable { showLangMenu = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(Icons.Rounded.Language, contentDescription = s.languageSectionLabel, tint = FoldLinkColors.PrimaryCyan, modifier = Modifier.size(15.dp))
                            Text(
                                text = if (currentLangPref == AppLanguage.AUTO) "${resolvedLang.nativeName} (Auto)" else currentLangPref.nativeName,
                                color = FoldLinkColors.TextPrimary,
                                fontSize = 11.5.sp
                            )
                            Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = FoldLinkColors.TextSecondary, modifier = Modifier.size(14.dp))
                        }
                    }
                    DropdownMenu(
                        expanded = showLangMenu,
                        onDismissRequest = { showLangMenu = false }
                    ) {
                        AppLanguage.selectableLanguages.forEach { lang ->
                            val label = if (lang == AppLanguage.AUTO) s.languageAutoLabel else lang.nativeName
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (lang == currentLangPref) "✓ $label" else label,
                                        fontWeight = if (lang == currentLangPref) FontWeight.Bold else FontWeight.Normal,
                                        fontSize = 13.sp
                                    )
                                },
                                onClick = {
                                    showLangMenu = false
                                    onSelectLanguage(lang)
                                }
                            )
                        }
                    }
                }
            }

            if (showBackToDrawer) {
                TextButton(onClick = onDisconnect) { Text(s.disconnectLabel, color = FoldLinkColors.DangerRed, fontSize = 12.sp) }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_launcher_art),
                contentDescription = "FoldLink",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(16.dp))
            )
            Text(
                s.connectYourPhone,
                color = FoldLinkColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                textAlign = TextAlign.Center
            )
            Text(
                s.setupDescription,
                color = FoldLinkColors.TextSecondary,
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = FoldLinkColors.SurfaceCard,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(s.availableDevices, color = FoldLinkColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    IconButton(onClick = onRefreshDiscovery, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Rounded.Refresh, contentDescription = s.scanDesc, tint = FoldLinkColors.PrimaryCyan, modifier = Modifier.size(18.dp))
                    }
                }

                if (busy) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = FoldLinkColors.PrimaryCyan)
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(state.statusMessage ?: s.connectingDefault, color = FoldLinkColors.TextPrimary, fontSize = 13.sp)
                    }
                }

                val discoveredTotal = state.wifiConnectDevices.size + state.usbDevices.size
                if (discoveredTotal > 0) {
                    SegmentedListColumn {
                        state.wifiConnectDevices.forEachIndexed { idx, dev ->
                            SegmentedListItem(
                                index = idx,
                                count = discoveredTotal,
                                headline = dev.serviceName,
                                supportingText = "Wi-Fi ADB • ${dev.host}:${dev.port} (${s.recommendedTag})",
                                leadingContent = {
                                    Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(20.dp))
                                },
                                trailingContent = {
                                    Button(
                                        enabled = !busy,
                                        onClick = { onConnectWifi(dev.host, dev.port) },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text(s.connectAction, fontSize = 12.sp)
                                    }
                                },
                                containerColor = FoldLinkColors.SurfaceElevated,
                                onClick = if (!busy) ({ onConnectWifi(dev.host, dev.port) }) else null
                            )
                        }
                        state.usbDevices.forEachIndexed { idx, dev ->
                            val itemIdx = state.wifiConnectDevices.size + idx
                            SegmentedListItem(
                                index = itemIdx,
                                count = discoveredTotal,
                                headline = dev.displayName,
                                supportingText = if (dev.isSamsung) s.usbSamsungSubtitle else s.usbGenericSubtitle,
                                leadingContent = {
                                    Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(20.dp))
                                },
                                trailingContent = {
                                    if (state.wifiConnectDevices.isEmpty()) {
                                        Button(
                                            enabled = !busy,
                                            onClick = { onConnectUsb(dev.device) },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) {
                                            Text(s.connectAction, fontSize = 12.sp)
                                        }
                                    } else {
                                        FilledTonalButton(
                                            enabled = !busy,
                                            onClick = { onConnectUsb(dev.device) },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) {
                                            Text(s.connectAction, fontSize = 12.sp)
                                        }
                                    }
                                },
                                containerColor = FoldLinkColors.SurfaceElevated,
                                onClick = if (!busy) ({ onConnectUsb(dev.device) }) else null
                            )
                        }
                    }
                }

                if (state.usbDevices.isEmpty() && state.wifiConnectDevices.isEmpty() && !busy) {
                    Text(
                        s.noDevicesHint,
                        color = FoldLinkColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }

                if (state.savedEndpoints.isNotEmpty()) {
                    HorizontalDivider(color = FoldLinkColors.BorderSubtle)
                    SegmentedListColumn(title = s.savedDevices) {
                        state.savedEndpoints.forEachIndexed { idx, ep ->
                            SegmentedListItem(
                                index = idx,
                                count = state.savedEndpoints.size,
                                headline = ep.name,
                                supportingText = "${ep.host}:${ep.port} • ${s.autoConnectDeviceLabel}",
                                leadingContent = {
                                    Icon(Icons.Rounded.PhoneAndroid, contentDescription = null, modifier = Modifier.size(20.dp))
                                },
                                trailingContent = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Switch(
                                            checked = ep.autoConnect,
                                            onCheckedChange = { enabled -> onToggleSavedAutoConnect(ep.id, enabled) }
                                        )
                                        FilledTonalIconButton(
                                            onClick = { onRemoveSaved(ep) },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                contentDescription = s.deleteDesc,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                },
                                containerColor = FoldLinkColors.SurfaceElevated,
                                onClick = if (!busy) ({ onConnectWifi(ep.host, ep.port) }) else null
                            )
                        }
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = FoldLinkColors.SurfaceCard,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showPairingForm = !showPairingForm },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.WifiProtectedSetup, contentDescription = null, tint = FoldLinkColors.PrimaryCyan, modifier = Modifier.size(18.dp))
                        Text(s.pairWifiTitle, color = FoldLinkColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    Icon(
                        if (showPairingForm) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = FoldLinkColors.TextSecondary
                    )
                }

                AnimatedVisibility(visible = showPairingForm) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            s.pairWifiSteps,
                            color = FoldLinkColors.TextSecondary,
                            fontSize = 11.sp
                        )
                        OutlinedTextField(
                            value = pairHost,
                            onValueChange = { pairHost = it },
                            label = { Text(s.phoneIpLabel, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = pairPort,
                                onValueChange = { pairPort = it.filter(Char::isDigit) },
                                label = { Text(s.portLabel, fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = pairCode,
                                onValueChange = { pairCode = it.filter(Char::isDigit).take(6) },
                                label = { Text(s.codeLabel, fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Button(
                            enabled = !state.isPairingInProgress && pairHost.isNotBlank() && pairPort.isNotBlank() && pairCode.length == 6,
                            onClick = { onPairWifi(pairHost, pairPort.toIntOrNull() ?: 0, pairCode) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (state.isPairingInProgress) s.pairingProgress else s.pairPhoneButton)
                        }
                        state.pairingMessage?.let { msg ->
                            Text(msg, color = FoldLinkColors.SuccessGreen, fontSize = 11.sp)
                        }
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = FoldLinkColors.SurfaceCard,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showManualIp = !showManualIp },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(s.manualIpTitle, color = FoldLinkColors.TextSecondary, fontSize = 12.sp)
                    Icon(
                        if (showManualIp) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = FoldLinkColors.TextSecondary
                    )
                }

                AnimatedVisibility(visible = showManualIp) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = manualHost,
                            onValueChange = { manualHost = it },
                            label = { Text("IP", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1.3f)
                        )
                        OutlinedTextField(
                            value = manualPort,
                            onValueChange = { manualPort = it.filter(Char::isDigit) },
                            label = { Text(s.portLabel, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(0.8f)
                        )
                        Button(
                            enabled = !busy && manualHost.isNotBlank(),
                            onClick = { onConnectWifi(manualHost, manualPort.toIntOrNull() ?: 5555) }
                        ) {
                            Text(s.goAction)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactBanner(text: String, isError: Boolean, onDismiss: () -> Unit) {
    val s = LocalStrings.current
    val bg = if (isError) FoldLinkColors.DangerRed.copy(alpha = 0.2f) else FoldLinkColors.PrimaryCyan.copy(alpha = 0.16f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            color = FoldLinkColors.TextPrimary,
            fontSize = 11.5.sp,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onDismiss, modifier = Modifier.size(22.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = s.closeDesc, tint = FoldLinkColors.TextSecondary, modifier = Modifier.size(14.dp))
        }
    }
}
