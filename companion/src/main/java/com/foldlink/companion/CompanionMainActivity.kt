package com.foldlink.companion

import android.Manifest
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Companion app installed on the Galaxy Z Fold 8 (or any Android phone):
 * - Official PackageManager app icons
 * - Answer / Hang up / Speakerphone call control from Googlebook OS
 * - Mobile handoff ("Relevo con el móvil")
 */
class CompanionMainActivity : ComponentActivity() {

    private var resumeTick by mutableIntStateOf(0)
    private var userStoppedService = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userStoppedService = savedInstanceState?.getBoolean(KEY_USER_STOPPED_SERVICE, false) ?: false

        val needsNotifPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsNotifPermission) {
            if (savedInstanceState == null) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
            }
        } else {
            requestBatteryOptimizationExemptionIfNeeded()
        }

        if (!userStoppedService) {
            startBridgeService()
        }
        val updateManager = CompanionUpdateManager(this)
        setContent {
            CompanionExpressiveTheme {
                val tick = resumeTick
                val s = remember(tick) { CompanionI18n.current() }
                val running by CompanionBridgeService.serviceRunning.collectAsState()
                val clients by CompanionBridgeService.connectedClientsCount.collectAsState()
                val callGranted = remember(tick) { isCallControlGranted() }
                val usageGranted = remember(tick) { isUsageAccessEnabled() }
                val notifGranted = remember(tick) { FoldLinkNotificationListener.isAccessGranted(this) }
                var notifSyncEnabled by remember(tick) {
                    mutableStateOf(FoldLinkNotificationListener.isLocalSyncEnabled(this))
                }
                val ip = remember(tick) { getLocalIpv4(s.wifiNotDetected) }
                val uiScope = rememberCoroutineScope()
                var updateState by remember { mutableStateOf(updateManager.initialState()) }

                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalLayoutDirection provides
                        if (s.isRtl) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
                ) {
                    CompanionUi(
                        strings = s,
                        deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                        ipAddress = ip,
                        running = running,
                        connectedClients = clients,
                        callGranted = callGranted,
                        usageGranted = usageGranted,
                        notifGranted = notifGranted,
                        notifSyncEnabled = notifSyncEnabled,
                        onStartStop = {
                            if (running) {
                                userStoppedService = true
                                stopService(Intent(this, CompanionBridgeService::class.java))
                            } else {
                                userStoppedService = false
                                startBridgeService()
                            }
                        },
                        onRequestCallPermissions = {
                            requestPermissions(
                                arrayOf(
                                    Manifest.permission.READ_PHONE_STATE,
                                    Manifest.permission.ANSWER_PHONE_CALLS
                                ),
                                REQ_CALL_PERMISSIONS
                            )
                        },
                        onOpenUsageSettings = {
                            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        },
                        onOpenNotifListenerSettings = {
                            openNotificationListenerSettings()
                        },
                        onToggleNotifSync = { enabled ->
                            notifSyncEnabled = enabled
                            FoldLinkNotificationListener.setLocalSyncEnabled(this, enabled)
                            CompanionBridgeService.notifyNotifSyncChanged(this)
                        },
                        onOpenDevOptions = {
                            try {
                                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                            } catch (_: Exception) {
                            }
                        },
                        updateState = updateState,
                        savedToken = updateManager.getSavedToken(),
                        onCheckUpdates = {
                            if (updateState.status != CompanionUpdateStatus.CHECKING &&
                                updateState.status != CompanionUpdateStatus.DOWNLOADING
                            ) {
                                updateState = updateState.copy(status = CompanionUpdateStatus.CHECKING, errorMessage = null)
                                uiScope.launch {
                                    updateState = updateManager.checkForUpdates()
                                }
                            }
                        },
                        onDownloadAndInstall = {
                            if (updateState.status != CompanionUpdateStatus.DOWNLOADING) {
                                uiScope.launch {
                                    val result = updateManager.downloadPendingApk(updateState) { progress ->
                                        updateState = progress
                                    }
                                    updateState = result
                                    if (result.status == CompanionUpdateStatus.READY_TO_INSTALL && result.downloadedApkPath != null) {
                                        val nextStatus = updateManager.launchInstaller(result.downloadedApkPath)
                                        updateState = result.copy(status = nextStatus)
                                    }
                                }
                            }
                        },
                        onInstallDownloaded = {
                            val path = updateState.downloadedApkPath
                            if (path != null) {
                                val nextStatus = updateManager.launchInstaller(path)
                                updateState = updateState.copy(status = nextStatus)
                            }
                        },
                        onSaveUpdateToken = { token ->
                            updateManager.saveToken(token)
                            updateState = updateState.copy(hasSavedToken = token.trim().isNotBlank())
                        }
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_USER_STOPPED_SERVICE, userStoppedService)
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
        if (!userStoppedService) {
            startBridgeService()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        resumeTick++
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            requestBatteryOptimizationExemptionIfNeeded()
        }
        if (!userStoppedService) {
            startBridgeService()
        }
    }

    private fun requestBatteryOptimizationExemptionIfNeeded() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_PROMPTED, false)) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                prefs.edit().putBoolean(KEY_BATTERY_PROMPTED, true).apply()
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun startBridgeService() {
        val intent = Intent(this, CompanionBridgeService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun openNotificationListenerSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val detailIntent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                    putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(this@CompanionMainActivity, FoldLinkNotificationListener::class.java)
                            .flattenToString()
                    )
                }
                startActivity(detailIntent)
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (_: Exception) {
        }
    }

    private fun isCallControlGranted(): Boolean {
        val read = checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val answer = checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        return read && answer
    }

    @Suppress("DEPRECATION")
    private fun isUsageAccessEnabled(): Boolean {
        return try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
            } else {
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    private fun getLocalIpv4(fallback: String): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
        } catch (_: Exception) {
        }
        return fallback
    }

    companion object {
        private const val PREFS_NAME = "foldlink_companion_prefs"
        private const val KEY_BATTERY_PROMPTED = "battery_prompted"
        private const val KEY_USER_STOPPED_SERVICE = "user_stopped_service"
        private const val REQ_POST_NOTIFICATIONS = 1001
        private const val REQ_CALL_PERMISSIONS = 1002
    }
}

@Composable
private fun CompanionExpressiveTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFF8AB4F8),
            onPrimary = Color(0xFF062E6F),
            primaryContainer = Color(0xFF0842A0),
            onPrimaryContainer = Color(0xFFD3E3FD),
            background = Color(0xFF12151B),
            surface = Color(0xFF1C2029),
            surfaceContainer = Color(0xFF1F2430),
            surfaceContainerHigh = Color(0xFF282E3D),
            onSurface = Color(0xFFE8EAED),
            onSurfaceVariant = Color(0xFF9AA0A6)
        ),
        content = content
    )
}

@Composable
private fun CompanionUi(
    strings: CompanionStrings,
    deviceName: String,
    ipAddress: String,
    running: Boolean,
    connectedClients: Int,
    callGranted: Boolean,
    usageGranted: Boolean,
    notifGranted: Boolean,
    notifSyncEnabled: Boolean,
    onStartStop: () -> Unit,
    onRequestCallPermissions: () -> Unit,
    onOpenUsageSettings: () -> Unit,
    onOpenNotifListenerSettings: () -> Unit,
    onToggleNotifSync: (Boolean) -> Unit,
    onOpenDevOptions: () -> Unit,
    updateState: CompanionUpdateState,
    savedToken: String,
    onCheckUpdates: () -> Unit,
    onDownloadAndInstall: () -> Unit,
    onInstallDownloaded: () -> Unit,
    onSaveUpdateToken: (String) -> Unit
) {
    var showTokenDialog by remember { mutableStateOf(false) }
    var tokenDraft by remember(savedToken) { mutableStateOf(savedToken) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF12151B))
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(modifier = Modifier.height(12.dp))
        Text(strings.title, color = Color(0xFFE8EAED), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text(
            "$deviceName • $ipAddress:${CompanionBridgeService.PORT}",
            color = Color(0xFF8AB4F8),
            fontSize = 13.sp
        )

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF1C2029),
            border = BorderStroke(1.dp, if (connectedClients > 0) Color(0xFF34D399) else Color(0xFF343B4B)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = when {
                        connectedClients > 0 -> "${strings.connectedToHost} ($connectedClients)"
                        running -> strings.waitingConnection
                        else -> strings.serviceStopped
                    },
                    color = Color(0xFFE8EAED),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
                Button(onClick = onStartStop, modifier = Modifier.fillMaxWidth()) {
                    Text(if (running) strings.stopBridge else strings.startBridge)
                }
            }
        }

        val allPermissionsGranted = callGranted && usageGranted && notifGranted
        val grantedCount = listOf(callGranted, usageGranted, notifGranted).count { it }
        var permissionsExpanded by remember(allPermissionsGranted) { mutableStateOf(!allPermissionsGranted) }
        val singleShape = RoundedCornerShape(22.dp)
        val topShape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 6.dp, bottomEnd = 6.dp)
        val midShape = RoundedCornerShape(6.dp)
        val botShape = RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 22.dp, bottomEnd = 22.dp)
        val itemColors = ListItemDefaults.colors(containerColor = Color(0xFF1F2430))

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            ListItem(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(if (permissionsExpanded) topShape else singleShape)
                    .clickable { permissionsExpanded = !permissionsExpanded },
                colors = itemColors,
                leadingContent = {
                    Icon(
                        imageVector = if (allPermissionsGranted) Icons.Rounded.VerifiedUser else Icons.Rounded.Security,
                        contentDescription = null,
                        tint = if (allPermissionsGranted) Color(0xFF34D399) else Color(0xFF8AB4F8)
                    )
                },
                headlineContent = {
                    Text(
                        text = if (allPermissionsGranted) "All permissions granted" else "Permissions required",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.5.sp
                    )
                },
                supportingContent = {
                    Text(
                        text = "$grantedCount/3 enabled • Tap to ${if (permissionsExpanded) "collapse" else "view"}",
                        fontSize = 11.5.sp
                    )
                },
                trailingContent = {
                    Icon(
                        imageVector = if (permissionsExpanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null
                    )
                }
            )
            AnimatedVisibility(visible = permissionsExpanded) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    ListItem(
                        modifier = Modifier.fillMaxWidth().clip(midShape),
                        colors = itemColors,
                        headlineContent = { Text(strings.callPermTitle, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp) },
                        supportingContent = { Text(strings.callPermSubtitle, fontSize = 11.5.sp) },
                        trailingContent = {
                            if (callGranted) {
                                FilledTonalButton(onClick = onRequestCallPermissions) { Text(strings.enabledOk, fontSize = 12.sp) }
                            } else {
                                Button(onClick = onRequestCallPermissions) { Text(strings.allowCallControl, fontSize = 12.sp) }
                            }
                        }
                    )
                    ListItem(
                        modifier = Modifier.fillMaxWidth().clip(midShape),
                        colors = itemColors,
                        headlineContent = { Text(strings.handoffTitle, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp) },
                        supportingContent = { Text(strings.handoffSubtitle, fontSize = 11.5.sp) },
                        trailingContent = {
                            if (usageGranted) {
                                FilledTonalButton(onClick = onOpenUsageSettings) { Text(strings.enabledOk, fontSize = 12.sp) }
                            } else {
                                Button(onClick = onOpenUsageSettings) { Text(strings.enableUsageAccess, fontSize = 12.sp) }
                            }
                        }
                    )
                    ListItem(
                        modifier = Modifier.fillMaxWidth().clip(botShape),
                        colors = itemColors,
                        headlineContent = { Text(strings.notifPermTitle, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp) },
                        supportingContent = { Text(strings.notifPermSubtitle, fontSize = 11.5.sp) },
                        trailingContent = {
                            if (notifGranted) {
                                FilledTonalButton(onClick = onOpenNotifListenerSettings) { Text(strings.enabledOk, fontSize = 12.sp) }
                            } else {
                                Button(onClick = onOpenNotifListenerSettings) { Text(strings.enableNotifAccess, fontSize = 12.sp) }
                            }
                        }
                    )
                }
            }
        }

        ListItem(
            modifier = Modifier.fillMaxWidth().clip(singleShape),
            colors = itemColors,
            headlineContent = { Text(strings.notifSyncToggleLabel, fontWeight = FontWeight.Medium, fontSize = 13.sp) },
            trailingContent = {
                Switch(checked = notifSyncEnabled, onCheckedChange = onToggleNotifSync)
            }
        )

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF1C2029),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("App Update", color = Color(0xFFE8EAED), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("v${updateState.currentVersion}", color = Color(0xFF8AB4F8), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
                val statusText = when (updateState.status) {
                    CompanionUpdateStatus.IDLE -> "Check GitHub Releases for Companion updates."
                    CompanionUpdateStatus.CHECKING -> "Checking for updates..."
                    CompanionUpdateStatus.UP_TO_DATE -> "You are up to date (${updateState.latestVersion ?: "v${updateState.currentVersion}"})."
                    CompanionUpdateStatus.UPDATE_AVAILABLE -> "Update available: ${updateState.latestVersion}"
                    CompanionUpdateStatus.DOWNLOADING -> "Downloading update: ${updateState.downloadProgressPercent}%"
                    CompanionUpdateStatus.READY_TO_INSTALL -> "Update downloaded and ready to install."
                    CompanionUpdateStatus.NEEDS_INSTALL_PERMISSION -> "Allow \"Install unknown apps\" permission, then tap Install."
                    CompanionUpdateStatus.ERROR -> updateState.errorMessage ?: "Update failed."
                }
                Text(
                    statusText,
                    color = if (updateState.status == CompanionUpdateStatus.ERROR) Color(0xFFF28B82) else Color(0xFF9AA0A6),
                    fontSize = 12.sp
                )
                if (updateState.status == CompanionUpdateStatus.DOWNLOADING) {
                    LinearProgressIndicator(
                        progress = { (updateState.downloadProgressPercent.coerceIn(0, 100)) / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (updateState.status) {
                        CompanionUpdateStatus.UPDATE_AVAILABLE -> {
                            Button(onClick = onDownloadAndInstall) {
                                Text("Download & Install")
                            }
                        }
                        CompanionUpdateStatus.READY_TO_INSTALL,
                        CompanionUpdateStatus.NEEDS_INSTALL_PERMISSION -> {
                            Button(onClick = onInstallDownloaded) {
                                Text("Install")
                            }
                        }
                        else -> {
                            OutlinedButton(
                                onClick = onCheckUpdates,
                                enabled = updateState.status != CompanionUpdateStatus.CHECKING &&
                                    updateState.status != CompanionUpdateStatus.DOWNLOADING
                            ) {
                                Text("Check for Updates")
                            }
                        }
                    }
                    OutlinedButton(onClick = { showTokenDialog = true }) {
                        Text(if (updateState.hasSavedToken) "Token Saved" else "GitHub Token")
                    }
                }
            }
        }
    }

    if (showTokenDialog) {
        AlertDialog(
            onDismissRequest = { showTokenDialog = false },
            title = { Text("GitHub PAT (Optional)") },
            text = {
                OutlinedTextField(
                    value = tokenDraft,
                    onValueChange = { tokenDraft = it },
                    label = { Text("Personal Access Token") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    onSaveUpdateToken(tokenDraft)
                    showTokenDialog = false
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (updateState.hasSavedToken) {
                        TextButton(onClick = {
                            tokenDraft = ""
                            onSaveUpdateToken("")
                            showTokenDialog = false
                        }) {
                            Text("Clear", color = Color(0xFFF28B82))
                        }
                    }
                    TextButton(onClick = { showTokenDialog = false }) {
                        Text("Cancel")
                    }
                }
            }
        )
    }
}
