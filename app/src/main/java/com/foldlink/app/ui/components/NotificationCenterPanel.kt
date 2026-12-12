package com.foldlink.app.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.session.PlaybackState
import android.util.Base64
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.foldlink.app.FoldLinkCoreState
import com.foldlink.app.companion.NotifAction
import com.foldlink.app.companion.PhoneNotifKind
import com.foldlink.app.companion.PhoneNotification
import com.foldlink.app.i18n.LocalStrings
import com.foldlink.app.notifications.PhoneAppNotifGroup
import com.foldlink.app.notifications.PhoneNotificationSyncManager
import com.foldlink.app.ui.screens.AppMonogramBadge
import com.foldlink.app.ui.theme.FoldLinkColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * In-app 2-level Notification Center grouping all phone notifications under FoldLink:
 * Level 1: Phone App (app icon + name + count)
 * Level 2: Individual Notifications / Conversations (type badge, timestamp, rich text/messages,
 *          images, progress bar, action buttons, inline reply, tap-to-open, dismiss).
 */
@Composable
fun NotificationCenterPanel(
    state: FoldLinkCoreState,
    loadNotifAppIconBitmap: (String) -> Bitmap?,
    onOpenNotification: (PhoneNotification) -> Unit,
    onSendAction: (key: String, actionIndex: Int, replyText: String?) -> Unit,
    onDismissNotification: (key: String) -> Unit,
    onRefreshNotifications: () -> Unit,
    onMediaControl: (key: String, action: String, positionMs: Long?) -> Unit = { _, _, _ -> },
    cachedIconRevision: Int = 0,
    modifier: Modifier = Modifier
) {
    val s = LocalStrings.current
    val collapsedGroups = remember { mutableStateMapOf<String, Boolean>() }
    val groups = state.phoneNotificationGroups
    val totalCount = state.phoneNotifications.size

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = s.notificationsCenterTitle,
                    color = FoldLinkColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                if (totalCount > 0) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = FoldLinkColors.PrimaryCyan.copy(alpha = 0.2f)
                    ) {
                        Text(
                            text = totalCount.toString(),
                            color = FoldLinkColors.PrimaryCyan,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                        )
                    }
                }
            }

            TextButton(
                onClick = onRefreshNotifications,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(28.dp)
            ) {
                Icon(
                    Icons.Rounded.Refresh,
                    contentDescription = s.notificationsRefresh,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(s.notificationsRefresh, fontSize = 11.sp)
            }
        }

        if (state.companionConnected && !state.notifAccessState.listenerGranted) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = FoldLinkColors.FoldGold.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, FoldLinkColors.FoldGold.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = FoldLinkColors.FoldGold,
                        modifier = Modifier.size(17.dp)
                    )
                    Text(
                        text = s.notificationsListenerMissingBanner,
                        color = FoldLinkColors.TextPrimary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }
        }

        if (!state.settings.syncNotifications) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = FoldLinkColors.SurfaceCard,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Rounded.NotificationsOff,
                        contentDescription = null,
                        tint = FoldLinkColors.TextSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = s.notificationsSyncPaused,
                        color = FoldLinkColors.TextSecondary,
                        fontSize = 11.5.sp
                    )
                }
            }
        }

        if (groups.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(
                        Icons.Rounded.NotificationsNone,
                        contentDescription = null,
                        tint = FoldLinkColors.TextSecondary.copy(alpha = 0.65f),
                        modifier = Modifier.size(34.dp)
                    )
                    Text(
                        text = s.notificationsEmpty,
                        color = FoldLinkColors.TextSecondary,
                        fontSize = 12.5.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(groups, key = { it.pkg }) { group ->
                    val isExpanded = collapsedGroups[group.pkg] != true
                    PhoneAppNotificationGroupCard(
                        group = group,
                        cachedIconRevision = cachedIconRevision,
                        expanded = isExpanded,
                        onToggleExpanded = {
                            collapsedGroups[group.pkg] = isExpanded
                        },
                        loadNotifAppIconBitmap = loadNotifAppIconBitmap,
                        onOpenNotification = onOpenNotification,
                        onSendAction = onSendAction,
                        onDismissNotification = onDismissNotification,
                        onMediaControl = onMediaControl
                    )
                }
            }
        }
    }
}

private val notifBitmapCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
}

private val notifAppIconCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
}

@Composable
private fun rememberBase64ImageBitmap(b64: String?): ImageBitmap? {
    if (b64.isNullOrBlank()) return null
    var bitmap by remember(b64) { mutableStateOf(notifBitmapCache.get(b64)) }
    LaunchedEffect(b64) {
        if (bitmap == null) {
            val decoded = withContext(Dispatchers.Default) { decodeBase64BitmapSafe(b64) }
            if (decoded != null) {
                notifBitmapCache.put(b64, decoded)
            }
            bitmap = decoded
        }
    }
    return remember(bitmap) { bitmap?.asImageBitmap() }
}

@Composable
private fun PhoneAppNotificationGroupCard(
    group: PhoneAppNotifGroup,
    cachedIconRevision: Int = 0,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    loadNotifAppIconBitmap: (String) -> Bitmap?,
    onOpenNotification: (PhoneNotification) -> Unit,
    onSendAction: (key: String, actionIndex: Int, replyText: String?) -> Unit,
    onDismissNotification: (key: String) -> Unit,
    onMediaControl: (key: String, action: String, positionMs: Long?) -> Unit = { _, _, _ -> }
) {
    var appBmp by remember(group.pkg, cachedIconRevision) {
        mutableStateOf(notifAppIconCache.get(group.pkg))
    }
    LaunchedEffect(group.pkg, cachedIconRevision) {
        val loaded = withContext(Dispatchers.IO) {
            loadNotifAppIconBitmap(group.pkg)
        }
        if (loaded != null) {
            notifAppIconCache.put(group.pkg, loaded)
            appBmp = loaded
        }
    }
    val appImageBitmap = remember(appBmp) { appBmp?.asImageBitmap() }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = FoldLinkColors.SurfaceCard,
        border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Level 1: Phone App Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (appImageBitmap != null) {
                    Image(
                        bitmap = appImageBitmap,
                        contentDescription = group.appName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(26.dp)
                            .clip(RoundedCornerShape(7.dp))
                    )
                } else {
                    AppMonogramBadge(
                        name = group.appName,
                        packageName = group.pkg,
                        sizeDp = 26
                    )
                }

                Text(
                    text = group.appName,
                    color = FoldLinkColors.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = FoldLinkColors.SurfaceElevated
                ) {
                    Text(
                        text = group.count.toString(),
                        color = FoldLinkColors.PrimaryCyan,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }

                Icon(
                    imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = FoldLinkColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }

            // Level 2: Individual Notifications / Conversations inside this app
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HorizontalDivider(color = FoldLinkColors.BorderSubtle.copy(alpha = 0.5f))
                    group.notifications.forEach { notif ->
                        PhoneNotificationItemCard(
                            notif = notif,
                            onOpen = { onOpenNotification(notif) },
                            onSendAction = { idx, reply -> onSendAction(notif.key, idx, reply) },
                            onDismiss = { onDismissNotification(notif.key) },
                            onMediaControl = { action, pos -> onMediaControl(notif.key, action, pos) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PhoneNotificationItemCard(
    notif: PhoneNotification,
    onOpen: () -> Unit,
    onSendAction: (actionIndex: Int, replyText: String?) -> Unit,
    onDismiss: () -> Unit,
    onMediaControl: (action: String, positionMs: Long?) -> Unit = { _, _ -> }
) {
    val s = LocalStrings.current
    val media = notif.media
    val effectiveAvatarB64 = remember(notif.key, media?.artB64, notif.largeIconB64, notif.messages) {
        media?.artB64
            ?: notif.largeIconB64
            ?: notif.messages.lastOrNull { it.sender != "Me" && !it.senderIconB64.isNullOrBlank() }?.senderIconB64
    }
    val avatarBmp = rememberBase64ImageBitmap(effectiveAvatarB64)
    val bigPicBmp = rememberBase64ImageBitmap(notif.bigPicB64)

    val replyAction = remember(notif.actions) {
        notif.actions.firstOrNull { it.remoteInput != null }
    }
    val buttonActions = remember(notif.actions) {
        notif.actions.filter { it.remoteInput == null }
    }
    var showReplyInput by remember(notif.key) { mutableStateOf(false) }
    var replyDraft by remember(notif.key) { mutableStateOf("") }

    Surface(
        shape = RoundedCornerShape(11.dp),
        color = FoldLinkColors.SurfaceElevated,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Header row: type badge + subText + timestamp + open + dismiss
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val badgeLabel = kindBadgeLabel(notif)
                if (badgeLabel != null) {
                    val badgeColor = when {
                        notif.kind == PhoneNotifKind.CALL -> FoldLinkColors.SuccessGreen
                        notif.kind == PhoneNotifKind.MEDIA -> FoldLinkColors.SamsungBlue
                        notif.kind == PhoneNotifKind.PROGRESS -> FoldLinkColors.PrimaryCyan
                        notif.kind == PhoneNotifKind.PINNED || notif.isOngoing -> FoldLinkColors.FoldGold
                        else -> FoldLinkColors.TextSecondary
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = badgeColor.copy(alpha = 0.18f)
                    ) {
                        Text(
                            text = badgeLabel,
                            color = badgeColor,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }

                if (!notif.subText.isNullOrBlank()) {
                    Text(
                        text = notif.subText,
                        color = FoldLinkColors.TextSecondary,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                if (notif.whenMs > 0L && notif.showWhen) {
                    Text(
                        text = formatNotifTime(notif.whenMs),
                        color = FoldLinkColors.TextSecondary,
                        fontSize = 10.sp
                    )
                }

                IconButton(onClick = onOpen, modifier = Modifier.size(22.dp)) {
                    Icon(
                        Icons.Rounded.OpenInNew,
                        contentDescription = s.notificationsOpenInWindow,
                        tint = FoldLinkColors.PrimaryCyan,
                        modifier = Modifier.size(14.dp)
                    )
                }

                if (!notif.isOngoing) {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(22.dp)) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = s.notificationsDismiss,
                            tint = FoldLinkColors.TextSecondary,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            // Body row: optional avatar + title / messages / inbox lines / text
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.Top
            ) {
                if (avatarBmp != null) {
                    Image(
                        bitmap = avatarBmp,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(if (media != null) 42.dp else 34.dp)
                            .clip(if (media != null) RoundedCornerShape(8.dp) else CircleShape)
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    val heading = when {
                        media != null && media.title.isNotBlank() -> media.title
                        !notif.conversationTitle.isNullOrBlank() -> notif.conversationTitle
                        notif.title.isNotBlank() -> notif.title
                        else -> notif.appName
                    }
                    Text(
                        text = heading,
                        color = FoldLinkColors.TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    when {
                        media != null -> {
                            val mediaSubtitle = listOfNotNull(
                                media.artist.takeIf { it.isNotBlank() },
                                media.album?.takeIf { it.isNotBlank() }
                            ).joinToString(" • ").ifBlank { notif.text }
                            if (mediaSubtitle.isNotBlank()) {
                                Text(
                                    text = mediaSubtitle,
                                    color = FoldLinkColors.TextSecondary,
                                    fontSize = 11.5.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        notif.messages.isNotEmpty() -> {
                            notif.messages.takeLast(4).forEach { msg ->
                                val senderBmp = rememberBase64ImageBitmap(msg.senderIconB64)
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (senderBmp != null) {
                                        Image(
                                            bitmap = senderBmp,
                                            contentDescription = msg.sender.takeIf { it.isNotBlank() },
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(16.dp)
                                                .clip(CircleShape)
                                        )
                                    }
                                    if (msg.sender.isNotBlank()) {
                                        Text(
                                            text = "${msg.sender}:",
                                            color = FoldLinkColors.AccentIndigo,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                    Text(
                                        text = msg.text,
                                        color = FoldLinkColors.TextSecondary,
                                        fontSize = 11.5.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        notif.inboxLines.isNotEmpty() -> {
                            notif.inboxLines.take(5).forEach { line ->
                                Text(
                                    text = line,
                                    color = FoldLinkColors.TextSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        else -> {
                            val body = notif.bigText?.takeIf { it.isNotBlank() } ?: notif.text
                            if (body.isNotBlank()) {
                                Text(
                                    text = body,
                                    color = FoldLinkColors.TextSecondary,
                                    fontSize = 11.5.sp,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // BigPicture image preview
            if (bigPicBmp != null) {
                Image(
                    bitmap = bigPicBmp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 150.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
            }

            // Progress bar
            val prog = notif.progress
            if (prog != null) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (prog.indeterminate) {
                        LinearProgressIndicator(
                            color = FoldLinkColors.PrimaryCyan,
                            trackColor = FoldLinkColors.SurfaceCard,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                        )
                    } else {
                        val safeMax = prog.max.coerceAtLeast(1)
                        val frac = (prog.value.toFloat() / safeMax.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { frac },
                            color = FoldLinkColors.PrimaryCyan,
                            trackColor = FoldLinkColors.SurfaceCard,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                        )
                    }
                }
            }

            // Media playback progress + transport controls
            if (media != null) {
                if (media.durationMs > 0L) {
                    val frac = (media.positionMs.toFloat() / media.durationMs.toFloat()).coerceIn(0f, 1f)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        LinearProgressIndicator(
                            progress = { frac },
                            color = FoldLinkColors.SamsungBlue,
                            trackColor = FoldLinkColors.SurfaceCard,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = formatMediaDuration(media.positionMs),
                                color = FoldLinkColors.TextSecondary,
                                fontSize = 9.5.sp
                            )
                            Text(
                                text = formatMediaDuration(media.durationMs),
                                color = FoldLinkColors.TextSecondary,
                                fontSize = 9.5.sp
                            )
                        }
                    }
                }
                val isPlaying = media.playbackState == PlaybackState.STATE_PLAYING ||
                    media.playbackState == PlaybackState.STATE_BUFFERING
                val canPrev = media.actionsMask == 0L || (media.actionsMask and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L
                val canNext = media.actionsMask == 0L || (media.actionsMask and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        enabled = canPrev,
                        onClick = { onMediaControl(PhoneNotificationSyncManager.MEDIA_ACTION_PREVIOUS, null) },
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            Icons.Rounded.SkipPrevious,
                            contentDescription = "Previous",
                            tint = if (canPrev) FoldLinkColors.TextPrimary else FoldLinkColors.TextSecondary.copy(alpha = 0.4f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = FoldLinkColors.SamsungBlue.copy(alpha = 0.22f),
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable {
                                onMediaControl(
                                    if (isPlaying) PhoneNotificationSyncManager.MEDIA_ACTION_PAUSE
                                    else PhoneNotificationSyncManager.MEDIA_ACTION_PLAY,
                                    null
                                )
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (isPlaying) "Pause" else "Play",
                                tint = FoldLinkColors.SamsungBlue,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    IconButton(
                        enabled = canNext,
                        onClick = { onMediaControl(PhoneNotificationSyncManager.MEDIA_ACTION_NEXT, null) },
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            Icons.Rounded.SkipNext,
                            contentDescription = "Next",
                            tint = if (canNext) FoldLinkColors.TextPrimary else FoldLinkColors.TextSecondary.copy(alpha = 0.4f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // Action buttons + Inline reply trigger
            if (media == null && (buttonActions.isNotEmpty() || replyAction != null)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (replyAction != null) {
                        OutlinedButton(
                            onClick = { showReplyInput = !showReplyInput },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp)
                        ) {
                            Text(
                                text = replyAction.title.ifBlank { s.notificationsSendReply },
                                fontSize = 11.sp
                            )
                        }
                    }
                    buttonActions.forEach { action ->
                        NotificationActionButton(
                            action = action,
                            onClick = { onSendAction(action.index, null) }
                        )
                    }
                }
            }

            // Inline RemoteInput reply box + smart choices
            AnimatedVisibility(visible = showReplyInput && replyAction != null) {
                val ri = replyAction?.remoteInput
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (ri != null && ri.choices.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ri.choices.forEach { choice ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = FoldLinkColors.SurfaceCard,
                                    border = BorderStroke(1.dp, FoldLinkColors.BorderSubtle),
                                    modifier = Modifier.clickable {
                                        onSendAction(replyAction.index, choice)
                                        showReplyInput = false
                                    }
                                ) {
                                    Text(
                                        text = choice,
                                        color = FoldLinkColors.PrimaryCyan,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(FoldLinkColors.SurfaceCard)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (replyDraft.isEmpty()) {
                                Text(
                                    text = ri?.label?.takeIf { it.isNotBlank() } ?: s.notificationsReplyPlaceholder,
                                    color = FoldLinkColors.TextSecondary,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = replyDraft,
                                onValueChange = { replyDraft = it },
                                singleLine = true,
                                textStyle = TextStyle(
                                    color = FoldLinkColors.TextPrimary,
                                    fontSize = 12.sp
                                ),
                                cursorBrush = SolidColor(FoldLinkColors.PrimaryCyan),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        IconButton(
                            enabled = replyDraft.isNotBlank() && replyAction != null,
                            onClick = {
                                val text = replyDraft.trim()
                                val target = replyAction
                                if (text.isNotEmpty() && target != null) {
                                    onSendAction(target.index, text)
                                    replyDraft = ""
                                    showReplyInput = false
                                }
                            },
                            modifier = Modifier.size(26.dp)
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.Send,
                                contentDescription = s.notificationsSendReply,
                                tint = if (replyDraft.isNotBlank()) FoldLinkColors.PrimaryCyan else FoldLinkColors.TextSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationActionButton(
    action: NotifAction,
    onClick: () -> Unit
) {
    val iconBmp = rememberBase64ImageBitmap(action.iconB64)
    OutlinedButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
        modifier = Modifier.height(28.dp)
    ) {
        if (iconBmp != null) {
            Image(
                bitmap = iconBmp,
                contentDescription = null,
                modifier = Modifier.size(13.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
        Text(
            text = action.title,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun kindBadgeLabel(notif: PhoneNotification): String? {
    val s = LocalStrings.current
    return when {
        notif.kind == PhoneNotifKind.CALL -> s.notifKindCall
        notif.kind == PhoneNotifKind.MEDIA -> s.notifKindMedia
        notif.kind == PhoneNotifKind.PROGRESS -> s.notifKindProgress
        notif.kind == PhoneNotifKind.PINNED || notif.isOngoing -> s.notifKindOngoing
        notif.kind == PhoneNotifKind.SILENT || (notif.isSilent && !notif.isSyncSnapshot) -> s.notifKindSilent
        else -> null
    }
}

private fun formatNotifTime(whenMs: Long): String {
    if (whenMs <= 0L) return ""
    return try {
        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(whenMs))
    } catch (_: Exception) {
        ""
    }
}

private fun formatMediaDuration(durationMs: Long): String {
    val totalSec = (durationMs.coerceAtLeast(0L) / 1000L).toInt()
    val hrs = totalSec / 3600
    val mins = (totalSec % 3600) / 60
    val secs = totalSec % 60
    return if (hrs > 0) {
        String.format("%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format("%d:%02d", mins, secs)
    }
}

private fun decodeBase64BitmapSafe(b64: String?): Bitmap? {
    if (b64.isNullOrBlank()) return null
    return try {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        if (bytes.isEmpty()) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    }
}
