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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF8AB4F8),
                    background = Color(0xFF12151B),
                    surface = Color(0xFF1C2029)
                )
            ) {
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
                        onPreviewAod = {
                            val aodIntent = Intent(this, CastAodActivity::class.java).apply {
                                putExtra(CastAodActivity.EXTRA_HOST_NAME, "FoldLink")
                                putExtra(CastAodActivity.EXTRA_STATUS_LINE, s.previewStatusLine)
                            }
                            startActivity(aodIntent)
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
    onPreviewAod: () -> Unit
) {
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

        PermissionCard(
            title = strings.callPermTitle,
            subtitle = strings.callPermSubtitle,
            granted = callGranted,
            actionLabel = if (callGranted) strings.enabledOk else strings.allowCallControl,
            onClick = onRequestCallPermissions
        )

        PermissionCard(
            title = strings.handoffTitle,
            subtitle = strings.handoffSubtitle,
            granted = usageGranted,
            actionLabel = if (usageGranted) strings.enabledOk else strings.enableUsageAccess,
            onClick = onOpenUsageSettings
        )

        NotificationSyncCard(
            title = strings.notifPermTitle,
            subtitle = strings.notifPermSubtitle,
            granted = notifGranted,
            actionLabel = if (notifGranted) strings.enabledOk else strings.enableNotifAccess,
            syncEnabled = notifSyncEnabled,
            toggleLabel = strings.notifSyncToggleLabel,
            onOpenSettings = onOpenNotifListenerSettings,
            onToggleSync = onToggleNotifSync
        )

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF1C2029),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.aodSectionTitle, color = Color(0xFFE8EAED), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(
                    strings.aodSectionBody,
                    color = Color(0xFF9AA0A6),
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onPreviewAod) {
                        Text(strings.previewAod)
                    }
                    OutlinedButton(onClick = onOpenDevOptions) {
                        Text(strings.devOptions)
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1C2029),
        border = BorderStroke(1.dp, if (granted) Color(0xFF34D399).copy(alpha = 0.5f) else Color(0xFF343B4B)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(title, color = Color(0xFFE8EAED), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
            Text(subtitle, color = Color(0xFF9AA0A6), fontSize = 12.sp)
            OutlinedButton(onClick = onClick) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun NotificationSyncCard(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    syncEnabled: Boolean,
    toggleLabel: String,
    onOpenSettings: () -> Unit,
    onToggleSync: (Boolean) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1C2029),
        border = BorderStroke(1.dp, if (granted) Color(0xFF34D399).copy(alpha = 0.5f) else Color(0xFF343B4B)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = Color(0xFFE8EAED), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(subtitle, color = Color(0xFF9AA0A6), fontSize = 12.sp)
            OutlinedButton(onClick = onOpenSettings) {
                Text(actionLabel)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = toggleLabel,
                    color = Color(0xFFE8EAED),
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f).padding(end = 12.dp)
                )
                Switch(
                    checked = syncEnabled,
                    onCheckedChange = onToggleSync
                )
            }
        }
    }
}
