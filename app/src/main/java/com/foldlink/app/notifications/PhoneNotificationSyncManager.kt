package com.foldlink.app.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.widget.Toast
import com.foldlink.app.R
import com.foldlink.app.companion.CallStatus
import com.foldlink.app.companion.CompanionNotifEvent
import com.foldlink.app.companion.NotifAccessState
import com.foldlink.app.companion.NotifActionResult
import com.foldlink.app.companion.NotifAppIcon
import com.foldlink.app.companion.PhoneCallState
import com.foldlink.app.companion.PhoneMediaMetadata
import com.foldlink.app.companion.PhoneNotifKind
import com.foldlink.app.companion.PhoneNotification
import com.foldlink.app.root.RootPrivilegeManager
import com.foldlink.app.util.DiagnosticLogBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class PhoneAppNotifGroup(
    val pkg: String,
    val appName: String,
    val notifications: List<PhoneNotification>,
    val latestWhenMs: Long
) {
    val count: Int get() = notifications.size
}

/**
 * Abstracts OS notification shade posting so [PhoneNotificationSyncManager] state,
 * per-app grouping, channel routing, call-toast suppression, and grace timers
 * can be unit-tested cleanly on JVM without Android framework mocks.
 */
interface HostNotificationShadeAdapter {
    fun ensureChannels()
    fun postNotification(
        notif: PhoneNotification,
        channelId: String,
        appIconFile: File?
    )
    fun postAppSummary(
        pkg: String,
        appName: String,
        items: List<PhoneNotification>,
        appIconFile: File?
    )
    fun cancelNotification(key: String)
    fun cancelAppSummary(pkg: String)
    fun releaseMediaSession(key: String) {}
    fun releaseAllMediaSessions() {}
}

class PhoneNotificationSyncManager(
    private val context: Context?,
    private val fallbackAppIconFileProvider: (String) -> File? = { null },
    private val onSendAction: (key: String, actionIndex: Int, replyText: String?) -> Unit = { _, _, _ -> },
    private val onSendDismiss: (key: String) -> Unit = {},
    private val onSendConfig: (enabled: Boolean, excludeSensitive: Boolean, cachedIconPkgs: Collection<String>) -> Unit = { _, _, _ -> },
    private val onRequestSync: () -> Unit = {},
    private val onMediaControl: (key: String, action: String, positionMs: Long?) -> Unit = { _, _, _ -> },
    private val shadeAdapter: HostNotificationShadeAdapter =
        if (context != null) AndroidHostNotificationShadeAdapter(context, onMediaControl) else NoOpHostNotificationShadeAdapter,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val disconnectGraceMs: Long = DISCONNECT_GRACE_MS,
    private val onSendActionWithDisplay: ((key: String, actionIndex: Int, replyText: String?, displayId: Int?) -> Unit)? = null,
    private val activeDisplayIdProvider: () -> Int? = { null }
) {

    private val lock = Any()
    private val notifIconsDir: File? = context?.let { File(it.cacheDir, "notif_icons").apply { mkdirs() } }
    private val activeMap = LinkedHashMap<String, PhoneNotification>()
    private val shadePostedKeys = HashSet<String>()
    private val shadePostedSummaries = HashSet<String>()
    private val pendingSummaryPkgs = HashSet<String>()
    private val programmaticCancels = ConcurrentHashMap<String, Long>()
    private val optimisticActionBackups = ConcurrentHashMap<String, PhoneNotification>()
    private val cachedIconFiles = ConcurrentHashMap<String, File>()
    private val appNamesByPkg = ConcurrentHashMap<String, String>()
    private val syncSnapshotKeys = HashSet<String>()

    private var inSyncBatch = false
    private var disconnectGraceJob: Job? = null

    @Volatile
    var syncEnabled: Boolean = true
        private set

    @Volatile
    var syncToSystemShade: Boolean = true
        private set

    @Volatile
    var excludeSensitive: Boolean = true
        private set

    @Volatile
    private var callStatus: CallStatus = CallStatus()

    private val _activeNotifications = MutableStateFlow<List<PhoneNotification>>(emptyList())
    val activeNotifications: StateFlow<List<PhoneNotification>> = _activeNotifications.asStateFlow()

    private val _groupedNotifications = MutableStateFlow<List<PhoneAppNotifGroup>>(emptyList())
    val groupedNotifications: StateFlow<List<PhoneAppNotifGroup>> = _groupedNotifications.asStateFlow()

    private val _accessState = MutableStateFlow(NotifAccessState())
    val accessState: StateFlow<NotifAccessState> = _accessState.asStateFlow()

    private val _cachedIconRevision = MutableStateFlow(0)
    val cachedIconRevision: StateFlow<Int> = _cachedIconRevision.asStateFlow()

    private val _actionErrors = MutableSharedFlow<NotifActionResult>(extraBufferCapacity = 8)
    val actionErrors: SharedFlow<NotifActionResult> = _actionErrors.asSharedFlow()

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    init {
        shadeAdapter.ensureChannels()
        preloadCachedIcons()
    }

    private fun preloadCachedIcons() {
        val dir = notifIconsDir ?: return
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".png") && file.length() > 0L) {
                val pkg = file.name.removeSuffix(".png")
                cachedIconFiles[pkg] = file
            }
        }
    }

    fun getCachedIconPackages(): Set<String> = cachedIconFiles.keys.toSet()

    fun resolveAppIconFile(pkg: String): File? {
        val safePkg = sanitizePkgFileName(pkg)
        cachedIconFiles[pkg]?.takeIf { it.exists() && it.length() > 0L }?.let { return it }
        cachedIconFiles[safePkg]?.takeIf { it.exists() && it.length() > 0L }?.let { return it }
        val localFile = notifIconsDir?.let { File(it, "$safePkg.png") }
        if (localFile != null && localFile.exists() && localFile.length() > 0L) {
            cachedIconFiles[pkg] = localFile
            return localFile
        }
        return fallbackAppIconFileProvider(pkg)?.takeIf { it.exists() && it.length() > 0L }
    }

    fun loadAppIconBitmap(pkg: String): Bitmap? {
        val file = resolveAppIconFile(pkg) ?: return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Exception) {
            null
        }
    }

    fun updateSyncSettings(
        enabled: Boolean,
        toSystemShade: Boolean,
        excludeSensitiveApps: Boolean,
        pushToCompanion: Boolean = true
    ) {
        val prevEnabled = syncEnabled
        val prevToShade = syncToSystemShade
        syncEnabled = enabled
        syncToSystemShade = toSystemShade
        excludeSensitive = excludeSensitiveApps

        if (!enabled) {
            clearAllNotificationsAndShade()
        } else if (prevToShade && !toSystemShade) {
            clearAllShadeNotificationsOnly()
        } else if (!prevToShade && toSystemShade) {
            repostAllActiveToShade()
        }

        if (pushToCompanion) {
            onSendConfig(enabled, excludeSensitiveApps, getCachedIconPackages())
            if (!prevEnabled && enabled) {
                onRequestSync()
            }
        }
    }

    fun onCompanionConnected() {
        disconnectGraceJob?.cancel()
        disconnectGraceJob = null
        onSendConfig(syncEnabled, excludeSensitive, getCachedIconPackages())
        if (syncEnabled) {
            onRequestSync()
        }
    }

    fun onCompanionDisconnected() {
        disconnectGraceJob?.cancel()
        disconnectGraceJob = scope.launch {
            delay(disconnectGraceMs)
            clearAllNotificationsAndShade()
        }
    }

    fun onCallStatusChanged(status: CallStatus) {
        callStatus = status
        if (shouldSuppressCellularCallToast(status)) {
            synchronized(lock) {
                val cellularKeys = activeMap.values
                    .filter { it.isCellularCall }
                    .map { it.key }
                cellularKeys.forEach { key ->
                    if (shadePostedKeys.remove(key)) {
                        markProgrammaticCancel(key)
                        shadeAdapter.cancelNotification(key)
                    }
                }
                val touchedPkgs = activeMap.values.filter { it.isCellularCall }.map { it.pkg }.toSet()
                touchedPkgs.forEach { refreshShadeSummaryLocked(it) }
            }
        }
    }

    fun handleCompanionEvent(event: CompanionNotifEvent) {
        when (event) {
            is CompanionNotifEvent.AppIcon -> saveAppIcon(event.icon)
            is CompanionNotifEvent.SyncStart -> {
                synchronized(lock) {
                    inSyncBatch = true
                    syncSnapshotKeys.clear()
                    pendingSummaryPkgs.clear()
                }
            }

            is CompanionNotifEvent.Post -> handlePost(event.notification)
            is CompanionNotifEvent.Removed -> handleRemoved(event.removed.key)
            is CompanionNotifEvent.SyncEnd -> handleSyncEnd(event.activeKeys)
            is CompanionNotifEvent.ActionResult -> {
                if (event.result.ok) {
                    optimisticActionBackups.remove(event.result.key)
                } else {
                    DiagnosticLogBuffer.w(
                        TAG,
                        "NOTIF_ACTION failed key=${event.result.key}: ${event.result.error ?: "unknown"}"
                    )
                    val backup = optimisticActionBackups.remove(event.result.key)
                    if (backup != null) {
                        synchronized(lock) {
                            if (activeMap.containsKey(event.result.key)) {
                                activeMap[event.result.key] = backup
                                publishStatesLocked()
                                if (syncEnabled && syncToSystemShade && !shouldSuppressInShade(backup)) {
                                    postChildAndSummaryLocked(backup)
                                }
                            }
                        }
                    }
                    _actionErrors.tryEmit(event.result)
                    context?.let { ctx ->
                        val msg = event.result.error?.takeIf { it.isNotBlank() }
                            ?: "Notification action failed"
                        mainHandler.post {
                            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            is CompanionNotifEvent.AccessState -> {
                _accessState.value = event.state
            }
        }
    }

    fun triggerActionFromShade(key: String, actionIndex: Int, replyText: String?) {
        val showsUi = synchronized(lock) {
            activeMap[key]?.actions?.firstOrNull { it.index == actionIndex }?.showsUi == true
        }
        val displayId = if (showsUi) activeDisplayIdProvider() else null
        if (onSendActionWithDisplay != null) {
            onSendActionWithDisplay.invoke(key, actionIndex, replyText, displayId)
        } else {
            onSendAction(key, actionIndex, replyText)
        }
        if (!replyText.isNullOrBlank()) {
            // Re-post optimistically with silent flag so Android's inline RemoteInput spinner stops.
            synchronized(lock) {
                val existing = activeMap[key] ?: return@synchronized
                optimisticActionBackups.putIfAbsent(key, existing)
                val updatedMessages = if (existing.messages.isNotEmpty()) {
                    existing.messages + com.foldlink.app.companion.NotifMessageEntry(
                        sender = "Me",
                        text = replyText,
                        timeMs = System.currentTimeMillis()
                    )
                } else {
                    existing.messages
                }
                val updated = existing.copy(
                    isSilent = true,
                    isSyncSnapshot = true,
                    messages = updatedMessages
                )
                activeMap[key] = updated
                publishStatesLocked()
                if (syncEnabled && syncToSystemShade && !shouldSuppressInShade(updated)) {
                    postChildAndSummaryLocked(updated)
                }
            }
        }
    }

    fun triggerMediaControl(key: String, action: String, positionMs: Long? = null) {
        onMediaControl(key, action, positionMs)
    }

    fun onDestroy() {
        disconnectGraceJob?.cancel()
        disconnectGraceJob = null
        synchronized(lock) {
            activeMap.clear()
            clearAllShadeNotificationsLocked()
            publishStatesLocked()
        }
        shadeAdapter.releaseAllMediaSessions()
    }

    fun dismissFromInApp(key: String) {
        removeInternal(key, sendToCompanion = true)
    }

    fun dismissFromShade(key: String) {
        if (consumeProgrammaticCancel(key)) {
            return
        }
        removeInternal(key, sendToCompanion = true)
    }

    private fun markProgrammaticCancel(key: String) {
        val now = System.currentTimeMillis()
        if (programmaticCancels.size > 128) {
            programmaticCancels.entries.removeIf { (_, ts) -> (now - ts) > PROGRAMMATIC_CANCEL_TTL_MS }
        }
        programmaticCancels[key] = now
    }

    private fun consumeProgrammaticCancel(key: String): Boolean {
        val ts = programmaticCancels.remove(key) ?: return false
        return (System.currentTimeMillis() - ts) <= PROGRAMMATIC_CANCEL_TTL_MS
    }

    fun dismissAppGroupFromShade(pkg: String) {
        val keysToDismiss = synchronized(lock) {
            activeMap.values.filter { it.pkg == pkg }.map { it.key }
        }
        keysToDismiss.forEach { key ->
            removeInternal(key, sendToCompanion = true)
        }
    }

    private fun saveAppIcon(icon: NotifAppIcon) {
        appNamesByPkg[icon.pkg] = icon.appName
        val dir = notifIconsDir ?: return
        if (icon.iconB64.isBlank()) return
        try {
            val bytes = Base64.decode(icon.iconB64, Base64.DEFAULT)
            if (bytes.isNotEmpty()) {
                val file = File(dir, "${sanitizePkgFileName(icon.pkg)}.png")
                file.writeBytes(bytes)
                cachedIconFiles[icon.pkg] = file
                _cachedIconRevision.value++
            }
        } catch (e: Exception) {
            DiagnosticLogBuffer.w(TAG, "Failed saving notif icon for ${icon.pkg}: ${e.message}")
        }
    }

    private fun handlePost(notif: PhoneNotification) {
        if (!syncEnabled) return
        if (notif.isGroupSummary || notif.kind == PhoneNotifKind.SUMMARY) {
            return
        }
        appNamesByPkg[notif.pkg] = notif.appName

        synchronized(lock) {
            if (inSyncBatch && notif.isSyncSnapshot) {
                syncSnapshotKeys.add(notif.key)
            }
            val prev = activeMap[notif.key]
            val resolvedMedia = if (notif.media != null &&
                notif.media.artB64 == null &&
                !notif.media.artCleared &&
                notif.media.hasArt != false &&
                prev?.media?.artB64 != null
            ) {
                notif.media.copy(artB64 = prev.media.artB64, hasArt = true)
            } else {
                notif.media
            }
            val resolvedNotif = if (resolvedMedia !== notif.media) {
                notif.copy(media = resolvedMedia)
            } else {
                notif
            }

            activeMap[notif.key] = resolvedNotif
            programmaticCancels.remove(notif.key)
            publishStatesLocked()

            if (syncToSystemShade && !shouldSuppressInShade(resolvedNotif)) {
                if (prev?.media != null && resolvedNotif.media == null) {
                    shadeAdapter.releaseMediaSession(notif.key)
                }
                postChildAndSummaryLocked(resolvedNotif)
            } else {
                shadeAdapter.releaseMediaSession(notif.key)
                if (shadePostedKeys.remove(notif.key)) {
                    markProgrammaticCancel(notif.key)
                    shadeAdapter.cancelNotification(notif.key)
                    refreshShadeSummaryLocked(notif.pkg)
                }
            }
        }
    }

    private fun handleRemoved(key: String) {
        removeInternal(key, sendToCompanion = false)
    }

    private fun handleSyncEnd(activeKeys: List<String>) {
        val keepSet = activeKeys.toHashSet()
        synchronized(lock) {
            inSyncBatch = false
            syncSnapshotKeys.clear()
            pendingSummaryPkgs.clear()
            val staleKeys = activeMap.keys.filter { it !in keepSet }
            val touchedPkgs = HashSet<String>()
            staleKeys.forEach { key ->
                val removed = activeMap.remove(key)
                removed?.let { touchedPkgs.add(it.pkg) }
                if (shadePostedKeys.remove(key)) {
                    markProgrammaticCancel(key)
                    shadeAdapter.cancelNotification(key)
                } else if (removed?.media != null) {
                    shadeAdapter.releaseMediaSession(key)
                }
            }
            if (staleKeys.isNotEmpty()) {
                publishStatesLocked()
            }
            if (syncEnabled && syncToSystemShade) {
                touchedPkgs.forEach { pkg -> refreshShadeSummaryLocked(pkg) }
            }
        }
    }

    private fun removeInternal(key: String, sendToCompanion: Boolean) {
        synchronized(lock) {
            optimisticActionBackups.remove(key)
            val removed = activeMap.remove(key)
            val hadShade = shadePostedKeys.remove(key)
            if (hadShade) {
                markProgrammaticCancel(key)
                shadeAdapter.cancelNotification(key)
            } else if (removed?.media != null) {
                shadeAdapter.releaseMediaSession(key)
            }
            if (removed != null) {
                publishStatesLocked()
                refreshShadeSummaryLocked(removed.pkg)
            }
        }
        if (sendToCompanion) {
            onSendDismiss(key)
        }
    }

    private fun clearAllNotificationsAndShade() {
        synchronized(lock) {
            activeMap.clear()
            clearAllShadeNotificationsLocked()
            publishStatesLocked()
        }
    }

    private fun clearAllShadeNotificationsOnly() {
        synchronized(lock) {
            clearAllShadeNotificationsLocked()
        }
    }

    private fun clearAllShadeNotificationsLocked() {
        val keys = shadePostedKeys.toList()
        shadePostedKeys.clear()
        pendingSummaryPkgs.clear()
        keys.forEach { key ->
            markProgrammaticCancel(key)
            shadeAdapter.cancelNotification(key)
        }
        val pkgs = shadePostedSummaries.toList()
        shadePostedSummaries.clear()
        pkgs.forEach { pkg ->
            shadeAdapter.cancelAppSummary(pkg)
        }
        shadeAdapter.releaseAllMediaSessions()
    }

    private fun shadePriorityScore(notif: PhoneNotification): Int {
        return when {
            notif.kind == PhoneNotifKind.CALL -> 4
            isMediaNotification(notif) -> 3
            !notif.isSilent && !notif.isSyncSnapshot -> 2
            else -> 1
        }
    }

    private fun repostAllActiveToShade() {
        synchronized(lock) {
            val items = activeMap.values
                .filter { !shouldSuppressInShade(it) }
                .sortedWith(
                    compareByDescending<PhoneNotification> { shadePriorityScore(it) }
                        .thenByDescending { it.whenMs }
                )
                .take(MAX_SHADE_NOTIFICATIONS)
            items.forEach { notif ->
                val channelId = selectChannelId(notif)
                val appIconFile = resolveAppIconFile(notif.pkg)
                shadePostedKeys.add(notif.key)
                if (!isMediaNotification(notif)) {
                    // Post/update the per-app group summary BEFORE the child so Android GroupHelper
                    // never sees 4+ unsummarized children in a burst and auto-bundles them under "l".
                    refreshShadeSummaryLocked(notif.pkg)
                }
                shadeAdapter.postNotification(notif, channelId, appIconFile)
            }
        }
    }

    private fun postChildAndSummaryLocked(notif: PhoneNotification) {
        if (notif.key !in shadePostedKeys && (shadePostedKeys.size + shadePostedSummaries.size) >= MAX_SHADE_NOTIFICATIONS) {
            val victim = shadePostedKeys
                .mapNotNull { activeMap[it] }
                .filter { it.kind != PhoneNotifKind.CALL && !isMediaNotification(it) }
                .minWithOrNull(compareBy<PhoneNotification> { shadePriorityScore(it) }.thenBy { it.whenMs })
            if (victim != null && shadePriorityScore(notif) >= shadePriorityScore(victim)) {
                if (shadePostedKeys.remove(victim.key)) {
                    markProgrammaticCancel(victim.key)
                    shadeAdapter.cancelNotification(victim.key)
                    refreshShadeSummaryLocked(victim.pkg)
                }
            } else if (shadePriorityScore(notif) <= 1) {
                return
            }
        }
        val channelId = selectChannelId(notif)
        val appIconFile = resolveAppIconFile(notif.pkg)
        shadePostedKeys.add(notif.key)
        if (!isMediaNotification(notif)) {
            // Always post/update the per-app summary BEFORE the child notification, even during
            // bulk reconnect sync, so Android never auto-groups synced notifications under one banner.
            refreshShadeSummaryLocked(notif.pkg)
        }
        shadeAdapter.postNotification(notif, channelId, appIconFile)
    }

    private fun refreshShadeSummaryLocked(pkg: String) {
        val itemsForPkg = activeMap.values
            .filter { it.pkg == pkg && it.key in shadePostedKeys && !isMediaNotification(it) }
            .sortedByDescending { it.whenMs }
        if (itemsForPkg.isEmpty()) {
            if (shadePostedSummaries.remove(pkg)) {
                shadeAdapter.cancelAppSummary(pkg)
            }
        } else {
            val appName = itemsForPkg.first().appName.ifBlank { appNamesByPkg[pkg] ?: pkg }
            shadeAdapter.postAppSummary(
                pkg = pkg,
                appName = appName,
                items = itemsForPkg,
                appIconFile = resolveAppIconFile(pkg)
            )
            shadePostedSummaries.add(pkg)
        }
    }

    private fun shouldSuppressInShade(notif: PhoneNotification): Boolean {
        return notif.isCellularCall && shouldSuppressCellularCallToast(callStatus)
    }

    private fun shouldSuppressCellularCallToast(status: CallStatus): Boolean {
        return status.state != PhoneCallState.IDLE && status.callAccessGranted
    }

    private fun publishStatesLocked() {
        val sorted = activeMap.values
            .sortedWith(compareByDescending<PhoneNotification> { it.whenMs }.thenBy { it.key })
        _activeNotifications.value = sorted
        _groupedNotifications.value = groupByApp(sorted)
    }

    companion object {
        private const val TAG = "PhoneNotifSync"
        const val DISCONNECT_GRACE_MS = 12_000L
        private const val MAX_SHADE_NOTIFICATIONS = 44
        private const val PROGRAMMATIC_CANCEL_TTL_MS = 15_000L

        const val CHANNEL_NORMAL = "foldlink_phone_normal"
        const val CHANNEL_SILENT = "foldlink_phone_silent"
        const val CHANNEL_MEDIA = "foldlink_phone_media"
        const val CHANNEL_PROGRESS = "foldlink_phone_progress"
        const val CHANNEL_ONGOING = "foldlink_phone_ongoing"
        const val CHANNEL_CALLS = "foldlink_phone_calls"

        const val MEDIA_ACTION_PLAY = "PLAY"
        const val MEDIA_ACTION_PAUSE = "PAUSE"
        const val MEDIA_ACTION_PLAY_PAUSE = "PLAY_PAUSE"
        const val MEDIA_ACTION_NEXT = "NEXT"
        const val MEDIA_ACTION_PREVIOUS = "PREVIOUS"
        const val MEDIA_ACTION_STOP = "STOP"
        const val MEDIA_ACTION_SEEK = "SEEK"

        fun isMediaNotification(notif: PhoneNotification): Boolean {
            return notif.kind == PhoneNotifKind.MEDIA || notif.media != null
        }

        fun groupKeyForPackage(pkg: String): String = "fl_app:$pkg"

        fun summaryTagForPackage(pkg: String): String = "fl_summary:$pkg"

        fun stableChildNotificationId(key: String): Int {
            return (key.hashCode() and 0x7FFFFFFF).coerceAtLeast(1000)
        }

        fun stableSummaryNotificationId(pkg: String): Int {
            return ("summary:$pkg".hashCode() and 0x7FFFFFFF).coerceAtLeast(1000)
        }

        fun selectChannelId(notif: PhoneNotification): String {
            return when {
                notif.kind == PhoneNotifKind.CALL && !notif.isSilent && !notif.isSyncSnapshot -> CHANNEL_CALLS
                notif.kind == PhoneNotifKind.MEDIA -> CHANNEL_MEDIA
                notif.kind == PhoneNotifKind.PROGRESS -> CHANNEL_PROGRESS
                notif.kind == PhoneNotifKind.PINNED || notif.isOngoing -> CHANNEL_ONGOING
                notif.isSilent || notif.isSyncSnapshot || notif.kind == PhoneNotifKind.SILENT -> CHANNEL_SILENT
                else -> CHANNEL_NORMAL
            }
        }

        fun groupByApp(notifications: List<PhoneNotification>): List<PhoneAppNotifGroup> {
            if (notifications.isEmpty()) return emptyList()
            return notifications
                .groupBy { it.pkg }
                .map { (pkg, items) ->
                    val sortedItems = items.sortedWith(
                        compareByDescending<PhoneNotification> { it.whenMs }.thenBy { it.key }
                    )
                    PhoneAppNotifGroup(
                        pkg = pkg,
                        appName = sortedItems.firstOrNull { it.appName.isNotBlank() }?.appName ?: pkg,
                        notifications = sortedItems,
                        latestWhenMs = sortedItems.maxOfOrNull { it.whenMs } ?: 0L
                    )
                }
                .sortedByDescending { it.latestWhenMs }
        }

        fun sanitizePkgFileName(pkg: String): String {
            return pkg.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        }
    }
}

private object NoOpHostNotificationShadeAdapter : HostNotificationShadeAdapter {
    override fun ensureChannels() {}
    override fun postNotification(notif: PhoneNotification, channelId: String, appIconFile: File?) {}
    override fun postAppSummary(pkg: String, appName: String, items: List<PhoneNotification>, appIconFile: File?) {}
    override fun cancelNotification(key: String) {}
    override fun cancelAppSummary(pkg: String) {}
}

class AndroidHostNotificationShadeAdapter(
    private val context: Context,
    private val onMediaControl: (key: String, action: String, positionMs: Long?) -> Unit = { _, _, _ -> }
) : HostNotificationShadeAdapter {

    private val nm: NotificationManager?
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    private val activeMediaSessions = ConcurrentHashMap<String, MediaSession>()
    private val mediaSessionLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun preferSmallIconExtras(substituteAppName: String? = null): Bundle {
        return Bundle().apply {
            putBoolean("android.app.preferSmallIcon", true)
            if (!substituteAppName.isNullOrBlank() &&
                RootPrivilegeManager.hasSubstituteNotifNamePermission(context)
            ) {
                putString("android.substName", substituteAppName)
            }
        }
    }

    override fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = nm ?: return
        val channels = listOf(
            NotificationChannel(
                PhoneNotificationSyncManager.CHANNEL_NORMAL,
                "Phone Notifications",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Standard notifications mirrored from your connected phone"
            },
            NotificationChannel(
                PhoneNotificationSyncManager.CHANNEL_SILENT,
                "Phone Silent Notifications",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Silent and low-priority phone notifications"
            },
            NotificationChannel(
                PhoneNotificationSyncManager.CHANNEL_MEDIA,
                "Phone Media Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Media playback controls mirrored from your phone"
            },
            NotificationChannel(
                PhoneNotificationSyncManager.CHANNEL_PROGRESS,
                "Phone Downloads & Progress",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Downloads, uploads, and progress indicators from your phone"
            },
            NotificationChannel(
                PhoneNotificationSyncManager.CHANNEL_ONGOING,
                "Phone Ongoing Activities",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Pinned and ongoing status notifications from your phone"
            },
            NotificationChannel(
                PhoneNotificationSyncManager.CHANNEL_CALLS,
                "Phone Calls (VoIP & Cellular)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Incoming and active call alerts from your phone"
            }
        )
        manager.createNotificationChannels(channels)
    }

    override fun postNotification(
        notif: PhoneNotification,
        channelId: String,
        appIconFile: File?
    ) {
        val manager = nm ?: return
        if (!canPostNotifications(manager)) return

        val smallBmp = decodeBase64Bitmap(notif.smallIconB64)
        val media = notif.media
        if (media != null) {
            postMediaNotification(manager, notif, media, channelId, smallBmp)
            return
        }
        releaseMediaSession(notif.key)

        val largeBmp = decodeBase64Bitmap(notif.largeIconB64)
        val bigPicBmp = decodeBoundedBigPicture(notif.bigPicB64, maxWidth = 450, maxHeight = 250)

        val hasSubstName = RootPrivilegeManager.hasSubstituteNotifNamePermission(context)
        val builder = Notification.Builder(context, channelId)
            .apply {
                if (!hasSubstName) setSubText(notif.appName)
            }
            .setContentTitle(notif.title.ifBlank { notif.appName })
            .setContentText(notif.text.ifBlank { notif.bigText ?: "" })
            .setShowWhen(notif.showWhen)
            .setUsesChronometer(notif.chronometer)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && notif.chronometer) {
                    setChronometerCountDown(notif.chronometerCountDown)
                }
            }
            .setOngoing(notif.isOngoing)
            .setAutoCancel(!notif.isOngoing)
            .setOnlyAlertOnce(notif.isSilent || notif.isSyncSnapshot)
            .setVisibility(
                when (notif.visibility) {
                    Notification.VISIBILITY_SECRET -> Notification.VISIBILITY_SECRET
                    Notification.VISIBILITY_PRIVATE -> Notification.VISIBILITY_PRIVATE
                    else -> Notification.VISIBILITY_PUBLIC
                }
            )
            .setContentIntent(buildTapPendingIntent(notif.key, notif.pkg, notif.appName))
            .setDeleteIntent(buildDismissPendingIntent(notif.key))
            .addExtras(preferSmallIconExtras(notif.appName))

        if (!PhoneNotificationSyncManager.isMediaNotification(notif)) {
            builder.setGroup(PhoneNotificationSyncManager.groupKeyForPackage(notif.pkg))
        }
        if (notif.whenMs > 0L) {
            builder.setWhen(notif.whenMs)
        }
        if (notif.accentColor != 0) {
            builder.setColor(notif.accentColor)
        }
        if (smallBmp != null) {
            builder.setSmallIcon(Icon.createWithBitmap(smallBmp))
        } else {
            builder.setSmallIcon(R.drawable.ic_notif_phone_fallback)
        }
        if (largeBmp != null && notif.messages.isEmpty()) {
            builder.setLargeIcon(largeBmp)
        }
        if (notif.progress != null) {
            builder.setProgress(notif.progress.max, notif.progress.value, notif.progress.indeterminate)
        }

        applyStyle(builder, notif, bigPicBmp, largeBmp)
        attachActions(builder, notif)

        try {
            manager.notify(
                notif.key,
                PhoneNotificationSyncManager.stableChildNotificationId(notif.key),
                builder.build()
            )
        } catch (_: SecurityException) {
        } catch (e: Exception) {
            DiagnosticLogBuffer.w("PhoneNotifSync", "notify failed for ${notif.key}: ${e.message}")
        }
    }

    private fun postMediaNotification(
        manager: NotificationManager,
        notif: PhoneNotification,
        media: PhoneMediaMetadata,
        channelId: String,
        smallBmp: Bitmap?
    ) {
        val artBmp = decodeBase64Bitmap(media.artB64) ?: decodeBase64Bitmap(notif.largeIconB64)
        val titleText = media.title.ifBlank { notif.title.ifBlank { notif.appName } }
        val artistText = media.artist.ifBlank { notif.text.ifBlank { notif.bigText ?: "" } }

        val session = synchronized(mediaSessionLock) {
            activeMediaSessions[notif.key] ?: MediaSession(context, "FoldLinkMedia:${notif.key.hashCode()}").also { s ->
                s.setCallback(object : MediaSession.Callback() {
                    override fun onPlay() {
                        onMediaControl(notif.key, PhoneNotificationSyncManager.MEDIA_ACTION_PLAY, null)
                    }

                    override fun onPause() {
                        onMediaControl(notif.key, PhoneNotificationSyncManager.MEDIA_ACTION_PAUSE, null)
                    }

                    override fun onSkipToNext() {
                        onMediaControl(notif.key, PhoneNotificationSyncManager.MEDIA_ACTION_NEXT, null)
                    }

                    override fun onSkipToPrevious() {
                        onMediaControl(notif.key, PhoneNotificationSyncManager.MEDIA_ACTION_PREVIOUS, null)
                    }

                    override fun onStop() {
                        onMediaControl(notif.key, PhoneNotificationSyncManager.MEDIA_ACTION_STOP, null)
                    }

                    override fun onSeekTo(pos: Long) {
                        onMediaControl(notif.key, PhoneNotificationSyncManager.MEDIA_ACTION_SEEK, pos)
                    }
                }, mainHandler)
                activeMediaSessions[notif.key] = s
            }
        }

        val metaBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, titleText)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artistText)
        if (!media.album.isNullOrBlank()) {
            metaBuilder.putString(MediaMetadata.METADATA_KEY_ALBUM, media.album)
        }
        if (media.durationMs > 0L) {
            metaBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, media.durationMs)
        }
        if (artBmp != null) {
            metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artBmp)
        }
        session.setMetadata(metaBuilder.build())

        val updateTime = (SystemClock.elapsedRealtime() - media.positionAgeMs.coerceAtLeast(0L))
            .coerceAtLeast(0L)
        val pb = PlaybackState.Builder()
            .setActions(media.actionsMask)
            .setState(media.playbackState, media.positionMs, media.playbackSpeed, updateTime)
            .build()
        session.setPlaybackState(pb)
        session.isActive = (media.playbackState == PlaybackState.STATE_PLAYING ||
            media.playbackState == PlaybackState.STATE_BUFFERING)

        val hasSubstName = RootPrivilegeManager.hasSubstituteNotifNamePermission(context)
        val builder = Notification.Builder(context, channelId)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .apply {
                if (!hasSubstName) setSubText(notif.appName)
            }
            .setContentTitle(titleText)
            .setContentText(artistText)
            .setShowWhen(false)
            .setOngoing(notif.isOngoing)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setVisibility(
                when (notif.visibility) {
                    Notification.VISIBILITY_SECRET -> Notification.VISIBILITY_SECRET
                    Notification.VISIBILITY_PRIVATE -> Notification.VISIBILITY_PRIVATE
                    else -> Notification.VISIBILITY_PUBLIC
                }
            )
            .setContentIntent(buildTapPendingIntent(notif.key, notif.pkg, notif.appName))
            .setDeleteIntent(buildDismissPendingIntent(notif.key))
            .addExtras(preferSmallIconExtras(notif.appName))

        if (notif.accentColor != 0) {
            builder.setColor(notif.accentColor)
        }
        if (smallBmp != null) {
            builder.setSmallIcon(Icon.createWithBitmap(smallBmp))
        } else {
            builder.setSmallIcon(R.drawable.ic_notif_phone_fallback)
        }
        if (artBmp != null) {
            builder.setLargeIcon(artBmp)
        }

        val attachedCount = if (notif.actions.isNotEmpty()) {
            attachActions(builder, notif, maxActions = 5)
        } else {
            attachSyntheticMediaActions(builder, notif, media)
        }

        val mediaStyle = Notification.MediaStyle()
            .setMediaSession(session.sessionToken)
        val compactCount = minOf(attachedCount, 3)
        if (compactCount > 0) {
            val compactIndices = IntArray(compactCount) { it }
            mediaStyle.setShowActionsInCompactView(*compactIndices)
        }
        builder.setStyle(mediaStyle)

        try {
            manager.notify(
                notif.key,
                PhoneNotificationSyncManager.stableChildNotificationId(notif.key),
                builder.build()
            )
        } catch (_: SecurityException) {
        } catch (e: Exception) {
            DiagnosticLogBuffer.w("PhoneNotifSync", "media notify failed for ${notif.key}: ${e.message}")
        }
    }

    override fun postAppSummary(
        pkg: String,
        appName: String,
        items: List<PhoneNotification>,
        appIconFile: File?
    ) {
        val manager = nm ?: return
        if (!canPostNotifications(manager) || items.isEmpty()) return

        val firstSmallBmp = items.firstNotNullOfOrNull { decodeBase64Bitmap(it.smallIconB64) }
        val appIconBmp = decodeFileBitmap(appIconFile)
        val previewText = if (items.size == 1) {
            val only = items.first()
            listOf(only.title, only.text).filter { it.isNotBlank() }.joinToString(": ").ifBlank { appName }
        } else {
            "${items.size} notifications"
        }

        val inboxStyle = Notification.InboxStyle().setBigContentTitle(appName)
        items.take(6).forEach { item ->
            val line = listOf(item.title, item.text).filter { it.isNotBlank() }.joinToString(": ")
            if (line.isNotBlank()) {
                inboxStyle.addLine(line)
            }
        }

        val hasSubstName = RootPrivilegeManager.hasSubstituteNotifNamePermission(context)
        val builder = Notification.Builder(context, PhoneNotificationSyncManager.CHANNEL_SILENT)
            .setContentTitle(appName)
            .setContentText(previewText)
            .apply {
                if (!hasSubstName) setSubText(appName)
            }
            .setGroup(PhoneNotificationSyncManager.groupKeyForPackage(pkg))
            .setGroupSummary(true)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setStyle(inboxStyle)
            .setContentIntent(buildTapPendingIntent(items.first().key, pkg, appName))
            .setDeleteIntent(buildDismissAppGroupPendingIntent(pkg))
            .addExtras(preferSmallIconExtras(appName))

        if (firstSmallBmp != null) {
            builder.setSmallIcon(Icon.createWithBitmap(firstSmallBmp))
        } else {
            builder.setSmallIcon(R.drawable.ic_notif_phone_fallback)
        }
        if (appIconBmp != null) {
            builder.setLargeIcon(appIconBmp)
        }

        try {
            manager.notify(
                PhoneNotificationSyncManager.summaryTagForPackage(pkg),
                PhoneNotificationSyncManager.stableSummaryNotificationId(pkg),
                builder.build()
            )
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    override fun cancelNotification(key: String) {
        releaseMediaSession(key)
        try {
            nm?.cancel(key, PhoneNotificationSyncManager.stableChildNotificationId(key))
        } catch (_: Exception) {
        }
    }

    override fun cancelAppSummary(pkg: String) {
        try {
            nm?.cancel(
                PhoneNotificationSyncManager.summaryTagForPackage(pkg),
                PhoneNotificationSyncManager.stableSummaryNotificationId(pkg)
            )
        } catch (_: Exception) {
        }
    }

    override fun releaseMediaSession(key: String) {
        val session = synchronized(mediaSessionLock) {
            activeMediaSessions.remove(key)
        } ?: return
        try {
            session.isActive = false
        } catch (_: Exception) {
        }
        try {
            session.release()
        } catch (_: Exception) {
        }
    }

    override fun releaseAllMediaSessions() {
        val sessions = synchronized(mediaSessionLock) {
            val values = activeMediaSessions.values.toList()
            activeMediaSessions.clear()
            values
        }
        sessions.forEach { session ->
            try {
                session.isActive = false
            } catch (_: Exception) {
            }
            try {
                session.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun canPostNotifications(manager: NotificationManager): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
        }
        return true
    }

    private fun applyStyle(
        builder: Notification.Builder,
        notif: PhoneNotification,
        bigPicBmp: Bitmap?,
        largeBmp: Bitmap?
    ) {
        when {
            notif.messages.isNotEmpty() -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val user = Person.Builder().setName("Me").build()
                    val style = Notification.MessagingStyle(user)
                        .setGroupConversation(notif.isGroupConv)
                    val convTitle = notif.conversationTitle ?: notif.title.takeIf { it.isNotBlank() }
                    if (!convTitle.isNullOrBlank()) {
                        style.setConversationTitle(convTitle)
                    }
                    notif.messages.forEach { m ->
                        val senderName = m.sender.ifBlank { notif.title.ifBlank { notif.appName } }
                        val senderBmp = decodeBase64Bitmap(m.senderIconB64)
                            ?: if (m.sender != "Me") largeBmp else null
                        val personBuilder = Person.Builder().setName(senderName)
                        if (senderBmp != null) {
                            personBuilder.setIcon(Icon.createWithBitmap(senderBmp))
                        }
                        val senderPerson = personBuilder.build()
                        val ts = if (m.timeMs > 0L) m.timeMs else notif.whenMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                        style.addMessage(m.text, ts, senderPerson)
                    }
                    builder.setStyle(style)
                } else {
                    @Suppress("DEPRECATION")
                    val style = Notification.MessagingStyle("Me")
                    val convTitle = notif.conversationTitle ?: notif.title.takeIf { it.isNotBlank() }
                    if (!convTitle.isNullOrBlank()) {
                        @Suppress("DEPRECATION")
                        style.setConversationTitle(convTitle)
                    }
                    notif.messages.forEach { m ->
                        val ts = if (m.timeMs > 0L) m.timeMs else notif.whenMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                        @Suppress("DEPRECATION")
                        style.addMessage(m.text, ts, m.sender.ifBlank { notif.title.ifBlank { notif.appName } })
                    }
                    builder.setStyle(style)
                }
            }

            bigPicBmp != null -> {
                val style = Notification.BigPictureStyle()
                    .bigPicture(bigPicBmp)
                if (notif.title.isNotBlank()) {
                    style.setBigContentTitle(notif.title)
                }
                val summary = notif.bigText ?: notif.text
                if (summary.isNotBlank()) {
                    style.setSummaryText(summary)
                }
                builder.setStyle(style)
            }

            !notif.bigText.isNullOrBlank() -> {
                val style = Notification.BigTextStyle()
                    .bigText(notif.bigText)
                if (notif.title.isNotBlank()) {
                    style.setBigContentTitle(notif.title)
                }
                builder.setStyle(style)
            }

            notif.inboxLines.isNotEmpty() -> {
                val style = Notification.InboxStyle()
                if (notif.title.isNotBlank()) {
                    style.setBigContentTitle(notif.title)
                }
                notif.inboxLines.take(7).forEach { line ->
                    style.addLine(line)
                }
                builder.setStyle(style)
            }
        }
    }

    private fun attachActions(
        builder: Notification.Builder,
        notif: PhoneNotification,
        maxActions: Int = 3
    ): Int {
        var count = 0
        notif.actions.take(maxActions).forEach { action ->
            val ri = action.remoteInput
            val intent = Intent(context, NotificationActionReceiver::class.java).apply {
                this.action = NotificationActionReceiver.ACTION_NOTIF_ACTION
                data = Uri.fromParts("foldlink-action", "${notif.key}:${action.index}", null)
                putExtra(NotificationActionReceiver.EXTRA_KEY, notif.key)
                putExtra(NotificationActionReceiver.EXTRA_ACTION_INDEX, action.index)
                if (ri != null) {
                    putExtra(NotificationActionReceiver.EXTRA_RESULT_KEY, ri.resultKey)
                }
            }
            val flags = if (ri != null) {
                PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            }
            val requestCode = (notif.key to action.index).hashCode()
            val pending = PendingIntent.getBroadcast(context, requestCode, intent, flags)
            val actionBmp = decodeBase64Bitmap(action.iconB64)
            val icon = if (actionBmp != null) {
                Icon.createWithBitmap(actionBmp)
            } else {
                Icon.createWithResource(
                    context,
                    if (ri != null) android.R.drawable.ic_menu_send else android.R.drawable.ic_menu_view
                )
            }
            val actionBuilder = Notification.Action.Builder(icon, action.title, pending)
            if (ri != null) {
                val remoteInput = RemoteInput.Builder(ri.resultKey)
                    .setLabel(ri.label.ifBlank { action.title })
                    .apply {
                        if (ri.choices.isNotEmpty()) {
                            setChoices(ri.choices.toTypedArray())
                        }
                    }
                    .build()
                actionBuilder.addRemoteInput(remoteInput)
            }
            builder.addAction(actionBuilder.build())
            count++
        }
        return count
    }

    private fun attachSyntheticMediaActions(
        builder: Notification.Builder,
        notif: PhoneNotification,
        media: PhoneMediaMetadata
    ): Int {
        var count = 0
        val mask = media.actionsMask
        if (mask == 0L || (mask and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L) {
            builder.addAction(
                buildMediaControlAction(
                    key = notif.key,
                    mediaAction = PhoneNotificationSyncManager.MEDIA_ACTION_PREVIOUS,
                    title = "Previous",
                    iconRes = android.R.drawable.ic_media_previous
                )
            )
            count++
        }
        val isPlayingOrBuffering = media.playbackState == PlaybackState.STATE_PLAYING ||
            media.playbackState == PlaybackState.STATE_BUFFERING
        if (isPlayingOrBuffering) {
            builder.addAction(
                buildMediaControlAction(
                    key = notif.key,
                    mediaAction = PhoneNotificationSyncManager.MEDIA_ACTION_PAUSE,
                    title = "Pause",
                    iconRes = android.R.drawable.ic_media_pause
                )
            )
            count++
        } else {
            builder.addAction(
                buildMediaControlAction(
                    key = notif.key,
                    mediaAction = PhoneNotificationSyncManager.MEDIA_ACTION_PLAY,
                    title = "Play",
                    iconRes = android.R.drawable.ic_media_play
                )
            )
            count++
        }
        if (mask == 0L || (mask and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L) {
            builder.addAction(
                buildMediaControlAction(
                    key = notif.key,
                    mediaAction = PhoneNotificationSyncManager.MEDIA_ACTION_NEXT,
                    title = "Next",
                    iconRes = android.R.drawable.ic_media_next
                )
            )
            count++
        }
        return count
    }

    private fun buildMediaControlAction(
        key: String,
        mediaAction: String,
        title: String,
        iconRes: Int
    ): Notification.Action {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_NOTIF_MEDIA_CONTROL
            data = Uri.fromParts("foldlink-media", "$key:$mediaAction", null)
            putExtra(NotificationActionReceiver.EXTRA_KEY, key)
            putExtra(NotificationActionReceiver.EXTRA_MEDIA_ACTION, mediaAction)
        }
        val requestCode = "$key:media:$mediaAction".hashCode()
        val pending = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(
            Icon.createWithResource(context, iconRes),
            title,
            pending
        ).build()
    }

    private fun buildTapPendingIntent(key: String, pkg: String, appName: String): PendingIntent {
        val intent = Intent(context, NotificationTapActivity::class.java).apply {
            data = Uri.fromParts("foldlink-tap", key, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(NotificationTapActivity.EXTRA_NOTIF_KEY, key)
            putExtra(NotificationTapActivity.EXTRA_PACKAGE_NAME, pkg)
            putExtra(NotificationTapActivity.EXTRA_APP_NAME, appName)
        }
        return PendingIntent.getActivity(
            context,
            key.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildDismissPendingIntent(key: String): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_NOTIF_DISMISSED
            data = Uri.fromParts("foldlink-dismiss", key, null)
            putExtra(NotificationActionReceiver.EXTRA_KEY, key)
        }
        return PendingIntent.getBroadcast(
            context,
            "$key:dismiss".hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildDismissAppGroupPendingIntent(pkg: String): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_NOTIF_DISMISS_APP
            data = Uri.fromParts("foldlink-dismiss-app", pkg, null)
            putExtra(NotificationActionReceiver.EXTRA_PKG, pkg)
        }
        return PendingIntent.getBroadcast(
            context,
            "summary_dismiss:$pkg".hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun decodeBoundedBigPicture(b64: String?, maxWidth: Int, maxHeight: Int): Bitmap? {
        if (b64.isNullOrBlank()) return null
        return try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sampleSize = 1
            if (bounds.outWidth > maxWidth || bounds.outHeight > maxHeight) {
                var halfW = bounds.outWidth / 2
                var halfH = bounds.outHeight / 2
                while ((halfW / sampleSize) >= maxWidth && (halfH / sampleSize) >= maxHeight) {
                    sampleSize *= 2
                }
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val w = decoded.width
            val h = decoded.height
            if (w <= maxWidth && h <= maxHeight) {
                return if (decoded.config == Bitmap.Config.RGB_565) {
                    decoded
                } else {
                    decoded.copy(Bitmap.Config.RGB_565, false).also { decoded.recycle() }
                }
            }
            val scale = minOf(maxWidth.toFloat() / w, maxHeight.toFloat() / h)
            val targetW = (w * scale).toInt().coerceAtLeast(1)
            val targetH = (h * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            if (scaled !== decoded) decoded.recycle()
            if (scaled.config == Bitmap.Config.RGB_565) {
                scaled
            } else {
                scaled.copy(Bitmap.Config.RGB_565, false).also { scaled.recycle() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeBase64Bitmap(b64: String?): Bitmap? {
        if (b64.isNullOrBlank()) return null
        return try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (bytes.isEmpty()) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeFileBitmap(file: File?): Bitmap? {
        if (file == null || !file.exists() || file.length() <= 0L) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Exception) {
            null
        }
    }
}
