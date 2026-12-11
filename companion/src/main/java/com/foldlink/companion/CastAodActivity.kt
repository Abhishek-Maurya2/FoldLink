package com.foldlink.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.activity.compose.setContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * OLED Always-On Display (AOD) overlay shown on the Galaxy Z Fold 8 while FoldLink is actively
 * projecting apps to Googlebook OS.
 *
 * Key properties:
 * - Uses pure #000000 OLED black + low screen brightness (4%) + periodic pixel-shift burn-in protection.
 * - Uses setShowWhenLocked(true) + setTurnScreenOn(true) + FLAG_KEEP_SCREEN_ON so Android 15–17
 *   keeps PowerManager interactive and never suspends virtual displays or drops touch/scroll input.
 * - Double-tapping anywhere dismisses AOD immediately if the user picks up their phone.
 * - Automatically closes when FoldLink disconnects or switches to physical Mirror mode.
 */
class CastAodActivity : ComponentActivity() {

    private var hideReceiverRegistered = false

    private val hideReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_HIDE_AOD) {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        configureAodWindow()
        applyIntentState(intent)
        registerHideReceiver()

        setContent {
            val aodState by CompanionBridgeService.castAodState.collectAsState()

            LaunchedEffect(aodState.dismissNonce) {
                if (aodState.dismissNonce > 0 && !aodState.active) {
                    finish()
                }
            }

            CastAodScreen(
                hostName = aodState.hostName,
                statusLine = aodState.statusLine,
                onDoubleTapExit = { finish() }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentState(intent)
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (hideReceiverRegistered) {
            try {
                unregisterReceiver(hideReceiver)
            } catch (_: Exception) {
            }
            hideReceiverRegistered = false
        }
    }

    private fun configureAodWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val params = window.attributes
        params.screenBrightness = 0.04f
        window.attributes = params

        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun applyIntentState(intent: Intent?) {
        if (intent == null) return
        val s = CompanionI18n.current()
        val host = intent.getStringExtra(EXTRA_HOST_NAME)?.takeIf { it.isNotBlank() } ?: "FoldLink"
        val status = intent.getStringExtra(EXTRA_STATUS_LINE)?.takeIf { it.isNotBlank() }
            ?: "${s.castingToPrefix} $host"
        CompanionBridgeService.updateCastAodState(
            active = true,
            hostName = host,
            statusLine = status
        )
    }

    private fun registerHideReceiver() {
        val filter = IntentFilter(ACTION_HIDE_AOD)
        ContextCompat.registerReceiver(this, hideReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        hideReceiverRegistered = true
    }

    companion object {
        const val ACTION_HIDE_AOD = "com.foldlink.companion.ACTION_HIDE_AOD"
        const val EXTRA_HOST_NAME = "host_name"
        const val EXTRA_STATUS_LINE = "status_line"
    }
}

@Composable
private fun CastAodScreen(
    hostName: String,
    statusLine: String,
    onDoubleTapExit: () -> Unit
) {
    val s = remember { CompanionI18n.current() }
    var timeText by remember { mutableStateOf("") }
    var dateText by remember { mutableStateOf("") }
    var shiftStep by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        val locale = Locale.getDefault()
        val timeFmt = SimpleDateFormat("HH:mm", locale)
        val datePattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "EEEEMMMMd")
        val dateFmt = SimpleDateFormat(datePattern, locale)
        var ticks = 0
        while (true) {
            val now = Date()
            timeText = timeFmt.format(now)
            val rawDate = dateFmt.format(now)
            dateText = rawDate.replaceFirstChar { it.uppercase(locale) }
            if (ticks > 0 && ticks % 30 == 0) {
                shiftStep = (shiftStep + 1) % BURN_IN_OFFSETS.size
            }
            ticks++
            delay(2000)
        }
    }

    val pulse = rememberInfiniteTransition(label = "aodPulse")
    val dotAlpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600),
            repeatMode = RepeatMode.Reverse
        ),
        label = "aodDotAlpha"
    )

    val (offsetX, offsetY) = BURN_IN_OFFSETS[shiftStep]
    val pillText = "${s.castingToPrefix} $hostName"

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { onDoubleTapExit() })
            }
            .padding(horizontal = 24.dp, vertical = 32.dp)
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .offset(x = offsetX.dp, y = offsetY.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = timeText.ifBlank { "--:--" },
                color = Color(0xFFE6EDF3),
                fontSize = 76.sp,
                fontWeight = FontWeight.ExtraLight,
                letterSpacing = (-2).sp
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = dateText,
                color = Color(0xFF8B949E),
                fontSize = 15.sp,
                fontWeight = FontWeight.Normal,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(34.dp))

            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color(0xFF0B1520),
                border = BorderStroke(1.dp, Color(0xFF1F3B57))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .alpha(dotAlpha)
                            .clip(CircleShape)
                            .background(Color(0xFF38BDF8))
                    )
                    Icon(
                        imageVector = Icons.Rounded.CastConnected,
                        contentDescription = null,
                        tint = Color(0xFF38BDF8),
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = pillText,
                        color = Color(0xFFDCE7F3),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (statusLine.isNotBlank() && !statusLine.equals(pillText, ignoreCase = true)) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = statusLine,
                    color = Color(0xFF64748B),
                    fontSize = 12.5.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Text(
            text = s.aodDoubleTapExit,
            color = Color(0xFF3B434D),
            fontSize = 11.5.sp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 12.dp)
        )
    }
}

private val BURN_IN_OFFSETS = listOf(
    0 to -12,
    10 to -24,
    -10 to -6,
    8 to 14,
    -12 to 8,
    0 to -2
)
