package com.foldlink.companion

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.Log
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Phone-side NotificationListenerService that classifies, extracts, throttles, and forwards
 * active notifications to [CompanionBridgeService] on a dedicated bounded single-thread executor.
 */
class FoldLinkNotificationListener : NotificationListenerService() {

    interface BridgeHost {
        fun onNotifPost(pkg: String, appName: String, postJson: JSONObject)
        fun onNotifRemoved(key: String, pkg: String, reason: Int)
        fun onNotifSyncStart()
        fun onNotifSyncEnd(activeKeys: List<String>)
        fun onNotifAccessStateChanged(listenerGranted: Boolean)
        fun hasActiveClients(): Boolean = true
    }

    private data class ProgressSnapshot(
        val value: Int,
        val max: Int,
        val indeterminate: Boolean,
        val pct: Float,
        val contentSig: String,
        val sentAtMs: Long
    )

    private data class NotifBitmapCacheEntry(
        val smallIconResult: SmallIconResult?,
        val largeIconB64: String?,
        val bigPicB64: String?
    )

    private data class ParsedMessage(
        val sender: String,
        val text: String,
        val timeMs: Long,
        val senderIcon: Icon?
    )

    private data class SmallIconResult(
        val b64: String?,
        val isMask: Boolean
    )

    private data class MediaArtResult(
        val b64: String?,
        val hash: String
    )

    private data class ExtractedMedia(
        val title: String,
        val artist: String,
        val album: String?,
        val durationMs: Long,
        val positionMs: Long,
        val positionAgeMs: Long,
        val playbackState: Int,
        val playbackSpeed: Float,
        val actionsMask: Long,
        val artB64: String?,
        val artHash: String,
        val hasArt: Boolean,
        val artCleared: Boolean,
        val lastPositionUpdateElapsedMs: Long
    )

    private class TrackedMedia(
        val token: MediaSession.Token,
        val controller: MediaController,
        val callback: MediaController.Callback,
        @Volatile var lastSbn: StatusBarNotification,
        @Volatile var lastRankingMap: RankingMap?,
        @Volatile var lastState: Int = PlaybackState.STATE_NONE,
        @Volatile var lastSpeed: Float = 0f,
        @Volatile var lastActionsMask: Long = 0L,
        @Volatile var lastPositionMs: Long = 0L,
        @Volatile var lastPositionUpdateElapsedMs: Long = 0L
    )

    @Volatile
    private var isBound = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val actionsCache = ConcurrentHashMap<String, List<Notification.Action>>()
    private val contentIntentsCache = ConcurrentHashMap<String, PendingIntent>()
    private val postedKeys = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val progressThrottleMap = ConcurrentHashMap<String, ProgressSnapshot>()
    private val mediaDedupeMap = ConcurrentHashMap<String, String>()
    private val mediaArtHashMap = ConcurrentHashMap<String, String>()
    private val mediaControllers = ConcurrentHashMap<String, TrackedMedia>()
    private val destroyedMediaTokens = LruCache<MediaSession.Token, Boolean>(MAX_DESTROYED_TOKENS)
    private val smallIconResCache = LruCache<String, SmallIconResult>(SMALL_ICON_CACHE_SIZE)
    private val notifBitmapCache = ConcurrentHashMap<String, NotifBitmapCacheEntry>()

    private class PostedTask(val key: String, private val block: () -> Unit) : Runnable {
        override fun run() = block()
    }

    private val notifExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(EXECUTOR_QUEUE_CAPACITY),
        { r -> Thread(r, NOTIF_EXECUTOR_THREAD_NAME).apply { isDaemon = true } },
        RejectedExecutionHandler { r, executor ->
            if (!executor.isShutdown) {
                val oldestPost = executor.queue.firstOrNull { it is PostedTask }
                if (oldestPost != null) {
                    executor.queue.remove(oldestPost)
                    try {
                        executor.execute(r)
                    } catch (_: Throwable) {
                    }
                } else if (r !is PostedTask) {
                    // Never drop removals/sync/media control tasks when queue is full; run inline or wait
                    try {
                        executor.queue.put(r)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        isBound = true
        activeInstance = this
        Log.i(TAG, "NotificationListener connected")
        bridgeHost?.onNotifAccessStateChanged(true)
        requestActiveSync()
    }

    override fun onListenerDisconnected() {
        isBound = false
        if (activeInstance === this) {
            activeInstance = null
        }
        clearCaches()
        Log.i(TAG, "NotificationListener disconnected")
        bridgeHost?.onNotifAccessStateChanged(isAccessGranted(applicationContext))
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        isBound = false
        if (activeInstance === this) {
            activeInstance = null
        }
        clearCaches()
        notifExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        if (sbn == null) return
        val key = sbn.key ?: return
        val ranking = rankingMap ?: currentRankingSafe()
        if (notifExecutor.isShutdown) return
        try {
            // Coalesce pending PostedTask for the same key
            notifExecutor.queue.removeIf { it is PostedTask && it.key == key }
            notifExecutor.execute(PostedTask(key) {
                handleNotificationPosted(sbn, ranking, isSyncSnapshot = false)
            })
        } catch (_: Throwable) {
        }
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        if (sbn == null) return
        val key = sbn.key ?: return
        val pkg = sbn.packageName ?: ""
        // Drop any stale pending post for this key and serialize cache mutation on notifExecutor
        notifExecutor.queue.removeIf { it is PostedTask && it.key == key }
        submitToExecutor {
            removeCachesForKey(key)
            if (!shouldAlwaysIgnorePackage(pkg)) {
                bridgeHost?.onNotifRemoved(key, pkg, reason)
            }
        }
    }

    fun requestActiveSync() {
        submitToExecutor {
            val host = bridgeHost ?: return@submitToExecutor
            host.onNotifSyncStart()
            if (!isBound || !isSyncEffectivelyEnabled(applicationContext)) {
                host.onNotifSyncEnd(emptyList())
                return@submitToExecutor
            }
            val active = try {
                activeNotifications
            } catch (se: SecurityException) {
                Log.w(TAG, "activeNotifications failed: ${se.message}")
                null
            } catch (t: Throwable) {
                Log.w(TAG, "activeNotifications error: ${t.message}")
                null
            }
            if (active == null) {
                host.onNotifSyncEnd(emptyList())
                return@submitToExecutor
            }
            val ranking = currentRankingSafe()
            val activeKeys = ArrayList<String>(active.size)
            for (sbn in active) {
                val key = handleNotificationPosted(sbn, ranking, isSyncSnapshot = true)
                if (key != null) {
                    activeKeys.add(key)
                }
            }
            host.onNotifSyncEnd(activeKeys)
        }
    }

    fun executeAction(
        key: String,
        actionIndex: Int,
        replyText: String?,
        displayId: Int? = null
    ): Pair<Boolean, String?> {
        val actions = actionsCache[key] ?: return false to "Notification is no longer active"
        val action = actions.getOrNull(actionIndex) ?: return false to "Action index out of range"
        val pi = action.actionIntent ?: return false to "Action has no PendingIntent"
        return try {
            val showsUi = action.extras?.getBoolean("android.support.action.showsUserInterface", true) ?: true
            val optsBundle = buildActivityOptionsBundle(displayId = if (showsUi) displayId else null)
            val remoteInputs = action.remoteInputs
            if (replyText != null && !remoteInputs.isNullOrEmpty()) {
                val fillIntent = Intent()
                val results = Bundle()
                for (ri in remoteInputs) {
                    val rk = ri.resultKey
                    if (!rk.isNullOrEmpty()) {
                        results.putCharSequence(rk, replyText)
                    }
                }
                RemoteInput.addResultsToIntent(remoteInputs, fillIntent, results)
                pi.send(this, 0, fillIntent, null, null, null, optsBundle)
            } else {
                pi.send(this, 0, null, null, null, null, optsBundle)
            }
            true to null
        } catch (ce: PendingIntent.CanceledException) {
            false to "Action PendingIntent canceled"
        } catch (t: Throwable) {
            Log.w(TAG, "executeAction failed for $key#$actionIndex: ${t.message}")
            false to (t.message ?: "Failed to send action")
        }
    }

    fun dismissNotification(key: String) {
        if (!isBound || key.isBlank()) return
        try {
            cancelNotification(key)
        } catch (t: Throwable) {
            Log.w(TAG, "cancelNotification failed for $key: ${t.message}")
        }
    }

    fun openNotification(key: String, displayId: Int?): Pair<Boolean, String?> {
        val pi = contentIntentsCache[key] ?: return false to "Notification has no content intent"
        return try {
            val optsBundle = buildActivityOptionsBundle(displayId = displayId)
            pi.send(this, 0, null, null, null, null, optsBundle)
            true to null
        } catch (ce: PendingIntent.CanceledException) {
            false to "Notification intent canceled"
        } catch (t: Throwable) {
            Log.w(TAG, "openNotification failed for $key: ${t.message}")
            false to (t.message ?: "Failed to open notification")
        }
    }

    fun executeMediaControl(
        key: String,
        action: String,
        positionMs: Long?
    ): Pair<Boolean, String?> {
        if (Thread.currentThread().name == NOTIF_EXECUTOR_THREAD_NAME) {
            return executeMediaControlOnExecutor(key, action, positionMs)
        }
        if (notifExecutor.isShutdown) return false to "Notification listener shutting down"
        val resultRef = AtomicReference<Pair<Boolean, String?>>(false to "Media control timed out")
        val latch = CountDownLatch(1)
        try {
            notifExecutor.execute {
                try {
                    resultRef.set(executeMediaControlOnExecutor(key, action, positionMs))
                } finally {
                    latch.countDown()
                }
            }
            latch.await(2, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            return false to "Failed to dispatch media control"
        }
        return resultRef.get()
    }

    fun executeMediaControlAsync(
        key: String,
        action: String,
        positionMs: Long?,
        onResult: (Boolean, String?) -> Unit
    ) {
        if (notifExecutor.isShutdown) {
            onResult(false, "Notification listener shutting down")
            return
        }
        try {
            notifExecutor.execute {
                val (ok, err) = executeMediaControlOnExecutor(key, action, positionMs)
                onResult(ok, err)
            }
        } catch (_: Throwable) {
            onResult(false, "Failed to dispatch media control")
        }
    }

    private fun executeMediaControlOnExecutor(
        key: String,
        action: String,
        positionMs: Long?
    ): Pair<Boolean, String?> {
        val tracked = mediaControllers[key]
            ?: return false to "Media session is no longer active"
        val ctrl = tracked.controller
        val tc = ctrl.transportControls
        return try {
            when (action.uppercase(Locale.ROOT)) {
                "PLAY" -> {
                    tc.play()
                    true to null
                }
                "PAUSE" -> {
                    tc.pause()
                    true to null
                }
                "PLAY_PAUSE" -> {
                    val state = ctrl.playbackState?.state ?: PlaybackState.STATE_NONE
                    if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                        tc.pause()
                    } else {
                        tc.play()
                    }
                    true to null
                }
                "NEXT" -> {
                    tc.skipToNext()
                    true to null
                }
                "PREVIOUS" -> {
                    tc.skipToPrevious()
                    true to null
                }
                "STOP" -> {
                    tc.stop()
                    true to null
                }
                "SEEK" -> {
                    if (positionMs == null || positionMs < 0L) {
                        false to "Invalid seek position"
                    } else {
                        tc.seekTo(positionMs)
                        true to null
                    }
                }
                else -> false to "Unsupported media action: $action"
            }
        } catch (t: Throwable) {
            Log.w(TAG, "executeMediaControl failed for $key ($action): ${t.message}")
            false to (t.message ?: "Failed to execute media control")
        }
    }

    private fun buildActivityOptionsBundle(displayId: Int?): Bundle {
        val opts = ActivityOptions.makeBasic()
        if (displayId != null && displayId > 0) {
            opts.setLaunchDisplayId(displayId)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            opts.setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            )
        }
        return opts.toBundle()
    }

    private fun submitToExecutor(task: () -> Unit) {
        if (notifExecutor.isShutdown) return
        try {
            notifExecutor.execute(task)
        } catch (_: Throwable) {
        }
    }

    private fun currentRankingSafe(): RankingMap? {
        return try {
            currentRanking
        } catch (_: Throwable) {
            null
        }
    }

    private fun clearCaches() {
        actionsCache.clear()
        contentIntentsCache.clear()
        postedKeys.clear()
        progressThrottleMap.clear()
        mediaDedupeMap.clear()
        mediaArtHashMap.clear()
        destroyedMediaTokens.evictAll()
        smallIconResCache.evictAll()
        notifBitmapCache.clear()
        val entries = mediaControllers.values.toList()
        mediaControllers.clear()
        for (entry in entries) {
            unregisterMediaController(entry)
        }
    }

    private fun removeCachesForKey(key: String) {
        actionsCache.remove(key)
        contentIntentsCache.remove(key)
        postedKeys.remove(key)
        progressThrottleMap.remove(key)
        mediaDedupeMap.remove(key)
        mediaArtHashMap.remove(key)
        notifBitmapCache.remove(key)
        mediaControllers.remove(key)?.let { unregisterMediaController(it) }
    }

    private fun unregisterMediaController(tracked: TrackedMedia) {
        try {
            tracked.controller.unregisterCallback(tracked.callback)
        } catch (_: Throwable) {
        }
    }

    private fun shouldAlwaysIgnorePackage(pkg: String): Boolean {
        if (pkg.isBlank()) return true
        return pkg == packageName || pkg == HOST_APP_PACKAGE
    }

    /**
     * Extracts and emits a [StatusBarNotification] on [notifExecutor].
     * Returns the notification key if active/included in snapshot, or null if filtered.
     */
    private fun handleNotificationPosted(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
        isSyncSnapshot: Boolean,
        forceSilentUpdate: Boolean = false
    ): String? {
        val key = sbn.key ?: return null
        val pkg = sbn.packageName ?: return null
        if (shouldAlwaysIgnorePackage(pkg)) return null

        val n = sbn.notification ?: return null
        val ex = n.extras ?: Bundle.EMPTY

        val ranking = Ranking()
        val hasRanking = rankingMap?.getRanking(key, ranking) == true

        val isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        val isOngoing = (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR)) != 0
        val template = ex.getString(Notification.EXTRA_TEMPLATE) ?: ""

        val isCall = n.category == Notification.CATEGORY_CALL ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && template == Notification.CallStyle::class.java.name) ||
            template == "android.app.Notification\$CallStyle"
        val isCellularCall = isCall && pkg in CELLULAR_CALL_PACKAGES

        val mediaToken = extractMediaToken(ex)
        val isMediaSessionDestroyed = mediaToken != null && destroyedMediaTokens.get(mediaToken) != null
        val isMedia = !isMediaSessionDestroyed && (
            n.category == Notification.CATEGORY_TRANSPORT ||
                ex.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
                template == Notification.MediaStyle::class.java.name ||
                template.endsWith("MediaStyle")
            )

        val progressIndeterminate = ex.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        val progressMax = ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progressVal = ex.getInt(Notification.EXTRA_PROGRESS, 0)
        val hasProgress = progressIndeterminate || progressMax > 0

        // Filter noisy non-media system pinned/ongoing/silent notifications
        if ((pkg == "android" || pkg == "com.android.systemui") && !isMedia) {
            val isLowSystem = hasRanking && (ranking.importance <= NotificationManager.IMPORTANCE_LOW || ranking.isAmbient)
            if (isOngoing || isLowSystem) {
                return null
            }
        }

        // Respect blocked packages & excludeSensitive
        if (pkg in remoteBlockedPkgs) {
            return null
        }
        if (remoteExcludeSensitive && pkg in SENSITIVE_NON_CALL_PACKAGES) {
            return null
        }
        if (remoteExcludeSensitive && pkg in SENSITIVE_DIALER_PACKAGES && !isCall &&
            n.category != Notification.CATEGORY_MISSED_CALL
        ) {
            return null
        }

        // Cache actions and contentIntent even if sync is paused so existing or synced state stays consistent,
        // or return early if sync is disabled
        if (!isSyncEffectivelyEnabled(applicationContext)) {
            return null
        }

        val actionsList = buildActionsList(n, ex, isCall)
        if (actionsList.isNotEmpty()) {
            actionsCache[key] = actionsList
        } else {
            actionsCache.remove(key)
        }
        val ci = n.contentIntent
        if (ci != null) {
            contentIntentsCache[key] = ci
        } else {
            contentIntentsCache.remove(key)
        }

        val isUpdate = !isSyncSnapshot && !postedKeys.add(key)
        if (isSyncSnapshot) {
            postedKeys.add(key)
        }

        @Suppress("DEPRECATION")
        val importanceLow = if (hasRanking) {
            ranking.importance <= NotificationManager.IMPORTANCE_LOW || ranking.isAmbient
        } else {
            n.priority <= Notification.PRIORITY_LOW
        }
        val suppressedByDnd = hasRanking && !ranking.matchesInterruptionFilter()
        val onlyAlertOnceUpdate = isUpdate && (n.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0
        val groupAlertSummary = !isGroupSummary && n.groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY

        val computedSilent = importanceLow || suppressedByDnd || onlyAlertOnceUpdate || groupAlertSummary
        val isSilent = computedSilent || forceSilentUpdate

        val kind = when {
            isGroupSummary -> "SUMMARY"
            isCall -> "CALL"
            isMedia -> "MEDIA"
            hasProgress -> "PROGRESS"
            isOngoing -> "PINNED"
            computedSilent -> "SILENT"
            else -> "NORMAL"
        }

        // Extract text & styles
        val rawTitle = getCharSeq(ex, Notification.EXTRA_TITLE)
            ?: getCharSeq(ex, Notification.EXTRA_TITLE_BIG)
            ?: getCallPersonName(ex, isCall)
            ?: ""
        val rawText = getCharSeq(ex, Notification.EXTRA_TEXT) ?: ""
        val bigText = getCharSeq(ex, Notification.EXTRA_BIG_TEXT)
        val subText = getCharSeq(ex, Notification.EXTRA_SUB_TEXT)
        val summaryText = getCharSeq(ex, Notification.EXTRA_SUMMARY_TEXT)
        val title = rawTitle
        val text = rawText.ifBlank { bigText ?: "" }

        val inboxLines = extractInboxLines(ex)
        val conversationTitle = getCharSeq(ex, Notification.EXTRA_CONVERSATION_TITLE)
        val isGroupConv = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
        } else {
            ex.getBoolean("android.isGroupConversation", false)
        }
        val messages = extractMessagingMessages(ex)

        // Throttle PROGRESS updates (after extracting title/text/actions so content changes aren't suppressed)
        if (kind == "PROGRESS" && hasProgress && !isSyncSnapshot) {
            val contentSig = "$title\u0000$text\u0000${subText.orEmpty()}\u0000${actionsList.size}"
            if (!shouldEmitProgress(key, progressVal, progressMax, progressIndeterminate, contentSig)) {
                return key
            }
        }

        val hasClients = bridgeHost?.hasActiveClients() ?: true
        val appName = resolveAppName(pkg)
        val pkgCtx = createSafePackageContext(pkg)

        // Track MediaController for real media metadata, playback state, and transport controls
        val trackedMedia = updateTrackedMediaController(key, sbn, rankingMap, ex, mediaToken)
        val extractedMedia = trackedMedia?.let {
            extractMediaData(
                key = key,
                pkgCtx = pkgCtx,
                controller = it.controller,
                fallbackTitle = title,
                fallbackArtist = text,
                isSyncSnapshot = isSyncSnapshot,
                encodeArt = hasClients
            )
        }

        // Dedupe noisy MEDIA updates (including playbackState, speed, duration, actionsMask, artHash, and seek jumps)
        if (kind == "MEDIA") {
            val actionSig = actionsList.joinToString("|") { it.title?.toString().orEmpty() }
            val mediaSig = if (extractedMedia != null) {
                buildString {
                    append(title).append('\u0000')
                    append(text).append('\u0000')
                    append(subText).append('\u0000')
                    append(bigText).append('\u0000')
                    append(actionSig).append('\u0000')
                    append(isOngoing).append('\u0000')
                    append(extractedMedia.title).append('\u0000')
                    append(extractedMedia.artist).append('\u0000')
                    append(extractedMedia.album.orEmpty()).append('\u0000')
                    append(extractedMedia.durationMs).append('\u0000')
                    append(extractedMedia.playbackState).append('\u0000')
                    append(extractedMedia.playbackSpeed).append('\u0000')
                    append(extractedMedia.actionsMask).append('\u0000')
                    append(extractedMedia.artHash)
                }
            } else {
                "$title\u0000$text\u0000$subText\u0000$bigText\u0000$actionSig\u0000$isOngoing"
            }
            val prevSig = mediaDedupeMap[key]
            val seekJumped = extractedMedia != null && trackedMedia != null && isSeekJump(
                lastState = trackedMedia.lastState,
                lastSpeed = trackedMedia.lastSpeed,
                lastPosMs = trackedMedia.lastPositionMs,
                lastUpdateElapsedMs = trackedMedia.lastPositionUpdateElapsedMs,
                newState = extractedMedia.playbackState,
                newPosMs = extractedMedia.positionMs,
                newUpdateElapsedMs = extractedMedia.lastPositionUpdateElapsedMs
            )
            if (!isSyncSnapshot && prevSig == mediaSig && !seekJumped) {
                return key
            }
            mediaDedupeMap[key] = mediaSig
        }

        if (extractedMedia != null && trackedMedia != null) {
            trackedMedia.lastState = extractedMedia.playbackState
            trackedMedia.lastSpeed = extractedMedia.playbackSpeed
            trackedMedia.lastActionsMask = extractedMedia.actionsMask
            trackedMedia.lastPositionMs = extractedMedia.positionMs
            trackedMedia.lastPositionUpdateElapsedMs = extractedMedia.lastPositionUpdateElapsedMs
            if (extractedMedia.artHash.isNotEmpty()) {
                mediaArtHashMap[key] = extractedMedia.artHash
            } else {
                mediaArtHashMap.remove(key)
        notifBitmapCache.remove(key)
            }
        } else {
            mediaArtHashMap.remove(key)
        notifBitmapCache.remove(key)
        }

        // Images (all bounded & safely recycled; skipped when no clients are connected or cached on media callback)
        val smallIconResult: SmallIconResult?
        val largeIconB64: String?
        val bigPicB64: String?
        if (!hasClients) {
            smallIconResult = null
            largeIconB64 = null
            bigPicB64 = null
        } else {
            val cachedBmps = if (forceSilentUpdate) notifBitmapCache[key] else null
            if (cachedBmps != null) {
                smallIconResult = cachedBmps.smallIconResult
                largeIconB64 = cachedBmps.largeIconB64
                bigPicB64 = cachedBmps.bigPicB64
            } else {
                smallIconResult = n.smallIcon?.let { encodeSmallIcon(pkg, pkgCtx, it) }
                val callPersonIcon = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    getCallPerson(ex, isCall)?.icon
                } else {
                    null
                }
                val largeIconSource = n.getLargeIcon()
                    ?: callPersonIcon
                    ?: messages.lastOrNull { it.senderIcon != null }?.senderIcon
                largeIconB64 = largeIconSource?.let { encodeLargeIcon(pkgCtx, it) }
                bigPicB64 = extractAndEncodeBigPicture(pkgCtx, ex)
                notifBitmapCache[key] = NotifBitmapCacheEntry(smallIconResult, largeIconB64, bigPicB64)
            }
        }
        val senderIconByRef = IdentityHashMap<Icon, String?>()
        val senderIconByKey = HashMap<String, String?>()

        // Actions
        val actionsJson = JSONArray()
        for ((index, action) in actionsList.withIndex()) {
            val actionTitle = action.title?.toString()?.trim().orEmpty()
            val actionIconB64 = if (hasClients) {
                action.getIcon()?.let { encodeActionIcon(pkgCtx, it) }
            } else {
                null
            }
            val semanticAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                action.semanticAction
            } else {
                0
            }
            val showsUi = action.extras?.getBoolean("android.support.action.showsUserInterface", true) ?: true
            val actionObj = JSONObject().apply {
                put("index", index)
                put("title", actionTitle)
                if (!actionIconB64.isNullOrEmpty()) put("iconB64", actionIconB64)
                put("semanticAction", semanticAction)
                put("showsUi", showsUi)
                val ri = action.remoteInputs?.firstOrNull()
                val rk = ri?.resultKey
                if (ri != null && !rk.isNullOrEmpty()) {
                    put("remoteInput", JSONObject().apply {
                        put("resultKey", rk)
                        put("label", ri.label?.toString().orEmpty())
                        val choicesArr = JSONArray()
                        ri.choices?.forEach { ch ->
                            val cs = ch?.toString()?.trim()
                            if (!cs.isNullOrEmpty()) choicesArr.put(cs)
                        }
                        put("choices", choicesArr)
                    })
                }
            }
            actionsJson.put(actionObj)
        }

        val whenMs = n.`when`.takeIf { it > 0L } ?: sbn.postTime
        val showWhen = ex.getBoolean(Notification.EXTRA_SHOW_WHEN, true)
        val chronometer = ex.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val chronometerCountDown = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ex.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
        } else {
            ex.getBoolean("android.chronometerCountDown", false)
        }

        if (!hasClients) {
            return key
        }

        val postJson = JSONObject().apply {
            put("type", "NOTIF_POST")
            put("key", key)
            put("pkg", pkg)
            put("appName", appName)
            put("groupKey", sbn.groupKey ?: pkg)
            n.sortKey?.let { put("sortKey", it) }
            put("kind", kind)
            put("isSilent", isSilent)
            put("isOngoing", isOngoing)
            put("isCellularCall", isCellularCall)
            put("isGroupSummary", isGroupSummary)
            put("isSyncSnapshot", isSyncSnapshot)
            put("whenMs", whenMs)
            put("showWhen", showWhen)
            put("chronometer", chronometer)
            put("chronometerCountDown", chronometerCountDown)
            put("accentColor", n.color)
            put("visibility", n.visibility)
            put("title", title)
            put("text", text)
            if (!bigText.isNullOrEmpty()) put("bigText", bigText)
            if (!subText.isNullOrEmpty()) put("subText", subText)
            if (!summaryText.isNullOrEmpty()) put("summaryText", summaryText)

            val inboxArr = JSONArray()
            inboxLines.forEach { inboxArr.put(it) }
            put("inboxLines", inboxArr)

            if (!conversationTitle.isNullOrEmpty()) put("conversationTitle", conversationTitle)
            put("isGroupConv", isGroupConv)

            val msgsArr = JSONArray()
            for (m in messages) {
                val senderIconB64 = if (hasClients) {
                    m.senderIcon?.let {
                        resolveSenderAvatarB64(pkg, pkgCtx, it, senderIconByRef, senderIconByKey)
                    }
                } else {
                    null
                }
                msgsArr.put(JSONObject().apply {
                    put("sender", m.sender)
                    put("text", m.text)
                    put("timeMs", m.timeMs)
                    if (!senderIconB64.isNullOrEmpty() && senderIconB64 != largeIconB64) {
                        put("senderIconB64", senderIconB64)
                    }
                })
            }
            put("messages", msgsArr)

            if (hasProgress) {
                put("progress", JSONObject().apply {
                    put("val", progressVal)
                    put("max", progressMax)
                    put("indeterminate", progressIndeterminate)
                })
            }

            if (extractedMedia != null) {
                put("media", JSONObject().apply {
                    put("title", extractedMedia.title)
                    put("artist", extractedMedia.artist)
                    if (!extractedMedia.album.isNullOrEmpty()) {
                        put("album", extractedMedia.album)
                    }
                    put("durationMs", extractedMedia.durationMs)
                    put("positionMs", extractedMedia.positionMs)
                    put("positionAgeMs", extractedMedia.positionAgeMs)
                    put("playbackState", extractedMedia.playbackState)
                    put("playbackSpeed", extractedMedia.playbackSpeed.toDouble())
                    put("actionsMask", extractedMedia.actionsMask)
                    put("hasArt", extractedMedia.hasArt)
                    if (extractedMedia.artCleared) {
                        put("artCleared", true)
                    }
                    if (!extractedMedia.artB64.isNullOrEmpty()) {
                        put("artB64", extractedMedia.artB64)
                    }
                })
            }

            if (!smallIconResult?.b64.isNullOrEmpty()) {
                put("smallIconB64", smallIconResult!!.b64)
                put("smallIconIsMask", smallIconResult.isMask)
            } else {
                put("smallIconIsMask", false)
            }
            if (!largeIconB64.isNullOrEmpty()) put("largeIconB64", largeIconB64)
            if (!bigPicB64.isNullOrEmpty()) put("bigPicB64", bigPicB64)
            put("actions", actionsJson)
        }

        bridgeHost?.onNotifPost(pkg, appName, postJson)
        return key
    }

    private fun shouldEmitProgress(
        key: String,
        value: Int,
        max: Int,
        indeterminate: Boolean,
        contentSig: String
    ): Boolean {
        val now = System.currentTimeMillis()
        val pct = if (!indeterminate && max > 0) (value * 100f) / max else -1f
        val prev = progressThrottleMap[key]
        val enteredBoundary = !indeterminate && max > 0 && prev != null && (
            (value == 0 && prev.value != 0) ||
                (value >= max && prev.value < prev.max)
            )
        val shouldEmit = prev == null ||
            enteredBoundary ||
            contentSig != prev.contentSig ||
            indeterminate != prev.indeterminate ||
            max != prev.max ||
            (now - prev.sentAtMs) >= PROGRESS_THROTTLE_MS ||
            (pct >= 0f && prev.pct >= 0f && abs(pct - prev.pct) >= PROGRESS_MIN_DELTA_PCT)

        if (shouldEmit) {
            progressThrottleMap[key] = ProgressSnapshot(value, max, indeterminate, pct, contentSig, now)
        }
        return shouldEmit
    }

    private fun getCharSeq(ex: Bundle, key: String): String? {
        return try {
            ex.getCharSequence(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildActionsList(
        n: Notification,
        ex: Bundle,
        isCall: Boolean
    ): List<Notification.Action> {
        val base = n.actions?.toList().orEmpty()
        if (!isCall) return base
        val out = ArrayList<Notification.Action>(base.size + 3)
        out.addAll(base)
        val existingIntents = HashSet<PendingIntent>(base.size)
        for (a in base) {
            a.actionIntent?.let { existingIntents.add(it) }
        }
        val callSpecs = listOf(
            Triple(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Notification.EXTRA_ANSWER_INTENT else "android.answerIntent",
                "Answer",
                true
            ),
            Triple(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Notification.EXTRA_DECLINE_INTENT else "android.declineIntent",
                "Decline",
                false
            ),
            Triple(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Notification.EXTRA_HANG_UP_INTENT else "android.hangUpIntent",
                "Hang up",
                false
            )
        )
        for ((extraKey, title, showsUi) in callSpecs) {
            val pi = getParcelableCompat(ex, extraKey, PendingIntent::class.java) ?: continue
            if (!existingIntents.add(pi)) continue
            @Suppress("DEPRECATION")
            val action = Notification.Action.Builder(null, title, pi)
                .addExtras(Bundle().apply { putBoolean("android.support.action.showsUserInterface", showsUi) })
                .build()
            out.add(action)
        }
        return out
    }

    private fun <T : Parcelable> getParcelableCompat(ex: Bundle, key: String, clazz: Class<T>): T? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ex.getParcelable(key, clazz)
            } else {
                @Suppress("DEPRECATION")
                val raw = ex.getParcelable<Parcelable>(key)
                if (clazz.isInstance(raw)) clazz.cast(raw) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun getCallPerson(ex: Bundle, isCall: Boolean): android.app.Person? {
        if (!isCall || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Notification.EXTRA_CALL_PERSON
        } else {
            "android.callPerson"
        }
        return getParcelableCompat(ex, key, android.app.Person::class.java)
    }

    private fun getCallPersonName(ex: Bundle, isCall: Boolean): String? {
        if (!isCall || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return getCallPerson(ex, isCall)?.name?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun getMessagingPerson(ex: Bundle): android.app.Person? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return getParcelableCompat(ex, Notification.EXTRA_MESSAGING_PERSON, android.app.Person::class.java)
    }

    private fun extractInboxLines(ex: Bundle): List<String> {
        return try {
            val arr = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) ?: return emptyList()
            arr.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .take(MAX_INBOX_LINES)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun extractMessagingMessages(ex: Bundle): List<ParsedMessage> {
        val raw: Array<Parcelable>? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ex.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java)
            } else {
                @Suppress("DEPRECATION")
                ex.getParcelableArray(Notification.EXTRA_MESSAGES)
            }
        } catch (_: Throwable) {
            null
        }
        if (raw.isNullOrEmpty()) return emptyList()

        val selfPerson = getMessagingPerson(ex)
        val selfName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            selfPerson?.name?.toString()?.trim().orEmpty()
        } else {
            ""
        }
        val selfIcon = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) selfPerson?.icon else null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val parsed = Notification.MessagingStyle.Message.getMessagesFromBundleArray(raw)
                if (!parsed.isNullOrEmpty()) {
                    return parsed.takeLast(MAX_MESSAGING_MESSAGES).map { msg ->
                        @Suppress("DEPRECATION")
                        val legacySender = msg.sender?.toString()?.trim()
                        val sender = msg.senderPerson?.name?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                            ?: legacySender?.takeIf { it.isNotEmpty() }
                            ?: selfName
                        ParsedMessage(
                            sender = sender,
                            text = msg.text?.toString()?.trim().orEmpty(),
                            timeMs = msg.timestamp,
                            senderIcon = msg.senderPerson?.icon ?: if (sender == selfName) selfIcon else null
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        }

        // API 26-29 / fallback bundle extraction
        val out = ArrayList<ParsedMessage>(raw.size)
        for (p in raw) {
            val b = p as? Bundle ?: continue
            val text = b.getCharSequence("text")?.toString()?.trim().orEmpty()
            val time = b.getLong("time", 0L)
            var sender = b.getCharSequence("sender")?.toString()?.trim().orEmpty()
            var senderIcon: Icon? = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                val person = b.getParcelable("sender_person") as? android.app.Person
                if (person != null) {
                    if (sender.isEmpty()) sender = person.name?.toString()?.trim().orEmpty()
                    senderIcon = person.icon
                }
            }
            if (sender.isEmpty() && selfName.isNotEmpty()) {
                sender = selfName
                if (senderIcon == null) senderIcon = selfIcon
            }
            out.add(ParsedMessage(sender = sender, text = text, timeMs = time, senderIcon = senderIcon))
        }
        return out.takeLast(MAX_MESSAGING_MESSAGES)
    }

    private fun resolveAppName(pkg: String): String {
        return try {
            val pm = packageManager
            val ai = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(ai).toString().trim().ifBlank { pkg }
        } catch (_: Throwable) {
            pkg
        }
    }

    private fun createSafePackageContext(pkg: String): Context {
        return try {
            createPackageContext(pkg, 0)
        } catch (_: Throwable) {
            this
        }
    }

    private fun loadIconDrawableSafe(pkgCtx: Context, icon: Icon): Drawable? {
        return try {
            icon.loadDrawable(pkgCtx)
        } catch (_: Throwable) {
            if (pkgCtx !== this) {
                try {
                    icon.loadDrawable(this)
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
        }
    }

    private fun decodeIconToBoundedBitmap(
        pkgCtx: Context,
        icon: Icon,
        targetW: Int,
        targetH: Int,
        exactSquare: Boolean
    ): Pair<Bitmap, Boolean>? {
        // Pre-sample URI icons to prevent OOM on huge photos before loadDrawable
        val isUriIcon = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && (
            icon.type == Icon.TYPE_URI ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && icon.type == Icon.TYPE_URI_ADAPTIVE_BITMAP)
            )
        if (isUriIcon) {
            val sampled = decodeSampledUri(pkgCtx, icon.uri, targetW, targetH)
            if (sampled != null) {
                if (!exactSquare && sampled.width <= targetW && sampled.height <= targetH) {
                    return sampled to true
                }
                return try {
                    scaleBitmapToFit(sampled, targetW, targetH, exactSquare) to true
                } finally {
                    sampled.recycle()
                }
            }
        }

        val drawable = loadIconDrawableSafe(pkgCtx, icon) ?: return null
        return drawableToBoundedBitmap(drawable, targetW, targetH, exactSquare)
    }

    private fun decodeSampledUri(
        pkgCtx: Context,
        uri: android.net.Uri,
        maxW: Int,
        maxH: Int
    ): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            pkgCtx.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var inSampleSize = 1
            while ((bounds.outWidth / inSampleSize) > maxW * 2 ||
                (bounds.outHeight / inSampleSize) > maxH * 2
            ) {
                inSampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            pkgCtx.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalizeBitmapForRead(bmp: Bitmap): Pair<Bitmap, Boolean>? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bmp.config == Bitmap.Config.HARDWARE) {
            val copy = try {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            } ?: return null
            return copy to true
        }
        return bmp to false
    }

    private fun drawableToBoundedBitmap(
        drawable: Drawable,
        maxW: Int,
        maxH: Int,
        exactSquare: Boolean
    ): Pair<Bitmap, Boolean>? {
        if (drawable is BitmapDrawable) {
            val raw = drawable.bitmap ?: return null
            val (src, srcOwned) = normalizeBitmapForRead(raw) ?: return null
            if (!exactSquare && src.width <= maxW && src.height <= maxH) {
                return src to srcOwned
            }
            return try {
                val scaled = scaleBitmapToFit(src, maxW, maxH, exactSquare)
                scaled to true
            } finally {
                if (srcOwned && !src.isRecycled) src.recycle()
            }
        }

        val w: Int
        val h: Int
        if (exactSquare) {
            w = maxW
            h = maxH
        } else {
            val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: maxW
            val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: maxH
            val scale = minOf(1f, maxW.toFloat() / iw, maxH.toFloat() / ih)
            w = (iw * scale).roundToInt().coerceIn(1, maxW)
            h = (ih * scale).roundToInt().coerceIn(1, maxH)
        }
        return try {
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.eraseColor(0)
            val canvas = Canvas(out)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(canvas)
            out to true
        } catch (_: Throwable) {
            null
        }
    }

    private fun scaleBitmapToFit(
        src: Bitmap,
        maxW: Int,
        maxH: Int,
        exactSquare: Boolean
    ): Bitmap {
        val targetW: Int
        val targetH: Int
        if (exactSquare) {
            targetW = maxW
            targetH = maxH
        } else {
            val scale = minOf(1f, maxW.toFloat() / src.width, maxH.toFloat() / src.height)
            targetW = (src.width * scale).roundToInt().coerceIn(1, maxW)
            targetH = (src.height * scale).roundToInt().coerceIn(1, maxH)
        }
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        out.eraseColor(0)
        val canvas = Canvas(out)
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(
            src,
            null,
            android.graphics.Rect(0, 0, targetW, targetH),
            paint
        )
        return out
    }

    private fun extractMediaToken(ex: Bundle): MediaSession.Token? {
        return getParcelableCompat(ex, Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
    }

    private fun updateTrackedMediaController(
        key: String,
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
        ex: Bundle,
        preExtractedToken: MediaSession.Token? = extractMediaToken(ex)
    ): TrackedMedia? {
        val token = preExtractedToken

        if (token == null || destroyedMediaTokens.get(token) != null) {
            mediaControllers.remove(key)?.let { unregisterMediaController(it) }
            return null
        }

        val existing = mediaControllers[key]
        if (existing != null && existing.token == token) {
            existing.lastSbn = sbn
            existing.lastRankingMap = rankingMap
            return existing
        }

        if (existing != null) {
            mediaControllers.remove(key, existing)
            unregisterMediaController(existing)
        }

        val controller = try {
            MediaController(this, token)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to create MediaController for $key: ${t.message}")
            return null
        }

        val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                submitToExecutor {
                    val tracked = mediaControllers[key]
                    if (tracked == null || tracked.callback !== this) return@submitToExecutor
                    if (!shouldEmitForPlaybackState(tracked, state)) return@submitToExecutor
                    handleNotificationPosted(
                        tracked.lastSbn,
                        tracked.lastRankingMap,
                        isSyncSnapshot = false,
                        forceSilentUpdate = true
                    )
                }
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                submitToExecutor {
                    val tracked = mediaControllers[key]
                    if (tracked == null || tracked.callback !== this) return@submitToExecutor
                    handleNotificationPosted(
                        tracked.lastSbn,
                        tracked.lastRankingMap,
                        isSyncSnapshot = false,
                        forceSilentUpdate = true
                    )
                }
            }

            override fun onSessionDestroyed() {
                submitToExecutor {
                    val tracked = mediaControllers[key]
                    if (tracked == null || tracked.callback !== this) return@submitToExecutor
                    destroyedMediaTokens.put(tracked.token, true)
                    mediaControllers.remove(key, tracked)
                    unregisterMediaController(tracked)
                    mediaArtHashMap.remove(key)
        notifBitmapCache.remove(key)
                    mediaDedupeMap.remove(key)
                    if (key in postedKeys) {
                        handleNotificationPosted(
                            tracked.lastSbn,
                            tracked.lastRankingMap,
                            isSyncSnapshot = false,
                            forceSilentUpdate = true
                        )
                    }
                }
            }
        }

        val tracked = TrackedMedia(
            token = token,
            controller = controller,
            callback = callback,
            lastSbn = sbn,
            lastRankingMap = rankingMap
        )
        mediaControllers[key] = tracked
        try {
            controller.registerCallback(callback, mainHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "registerCallback failed for $key: ${t.message}")
            mediaControllers.remove(key, tracked)
            return null
        }
        return tracked
    }

    private fun shouldEmitForPlaybackState(
        tracked: TrackedMedia,
        state: PlaybackState?
    ): Boolean {
        val newState = state?.state ?: PlaybackState.STATE_NONE
        val newSpeed = state?.playbackSpeed ?: 0f
        val newActions = state?.actions ?: 0L
        val newPos = state?.position?.takeIf { it >= 0L } ?: 0L
        val newUpdateElapsed = state?.lastPositionUpdateTime ?: 0L

        if (newState != tracked.lastState ||
            newSpeed != tracked.lastSpeed ||
            newActions != tracked.lastActionsMask
        ) {
            return true
        }
        if (tracked.lastPositionUpdateElapsedMs == 0L && newUpdateElapsed > 0L) {
            return true
        }
        return isSeekJump(
            lastState = tracked.lastState,
            lastSpeed = tracked.lastSpeed,
            lastPosMs = tracked.lastPositionMs,
            lastUpdateElapsedMs = tracked.lastPositionUpdateElapsedMs,
            newState = newState,
            newPosMs = newPos,
            newUpdateElapsedMs = newUpdateElapsed
        )
    }

    private fun isSeekJump(
        lastState: Int,
        lastSpeed: Float,
        lastPosMs: Long,
        lastUpdateElapsedMs: Long,
        newState: Int,
        newPosMs: Long,
        newUpdateElapsedMs: Long
    ): Boolean {
        if (lastUpdateElapsedMs <= 0L || newUpdateElapsedMs <= 0L) return false
        val expectedPos = if (lastState == PlaybackState.STATE_PLAYING &&
            newState == PlaybackState.STATE_PLAYING
        ) {
            val dt = (newUpdateElapsedMs - lastUpdateElapsedMs).coerceAtLeast(0L)
            lastPosMs + (dt * lastSpeed).toLong()
        } else {
            lastPosMs
        }
        return abs(newPosMs - expectedPos) > MEDIA_SEEK_JUMP_THRESHOLD_MS
    }

    private fun extractMediaData(
        key: String,
        pkgCtx: Context,
        controller: MediaController,
        fallbackTitle: String,
        fallbackArtist: String,
        isSyncSnapshot: Boolean,
        encodeArt: Boolean = true
    ): ExtractedMedia {
        val metadata = try {
            controller.metadata
        } catch (_: Throwable) {
            null
        }
        val pb = try {
            controller.playbackState
        } catch (_: Throwable) {
            null
        }

        val mediaTitle = try {
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackTitle
        } catch (_: Throwable) {
            fallbackTitle
        }
        val mediaArtist = try {
            metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackArtist
        } catch (_: Throwable) {
            fallbackArtist
        }
        val mediaAlbum = try {
            metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
        val durationMs = try {
            (metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        }

        val playbackState = pb?.state ?: PlaybackState.STATE_NONE
        val playbackSpeed = pb?.playbackSpeed ?: 0f
        val actionsMask = pb?.actions ?: 0L
        val positionMs = pb?.position?.takeIf { it >= 0L } ?: 0L
        val lastUpdateElapsed = pb?.lastPositionUpdateTime ?: 0L
        val positionAgeMs = if (lastUpdateElapsed > 0L) {
            (SystemClock.elapsedRealtime() - lastUpdateElapsed).coerceAtLeast(0L)
        } else {
            0L
        }

        val artResult = if (encodeArt) {
            extractAndEncodeMediaArt(pkgCtx, metadata)
        } else {
            MediaArtResult(null, "")
        }
        val prevArtHash = mediaArtHashMap[key]
        val hasArt = artResult.hash.isNotEmpty()
        val artCleared = !prevArtHash.isNullOrEmpty() && !hasArt
        val artB64ToSend = if (artResult.b64 != null &&
            (isSyncSnapshot || artResult.hash != prevArtHash)
        ) {
            artResult.b64
        } else {
            null
        }

        return ExtractedMedia(
            title = mediaTitle,
            artist = mediaArtist,
            album = mediaAlbum,
            durationMs = durationMs,
            positionMs = positionMs,
            positionAgeMs = positionAgeMs,
            playbackState = playbackState,
            playbackSpeed = playbackSpeed,
            actionsMask = actionsMask,
            artB64 = artB64ToSend,
            artHash = artResult.hash,
            hasArt = hasArt,
            artCleared = artCleared,
            lastPositionUpdateElapsedMs = lastUpdateElapsed
        )
    }

    private fun extractAndEncodeMediaArt(pkgCtx: Context, metadata: MediaMetadata?): MediaArtResult {
        if (metadata == null) return MediaArtResult(null, "")
        var sourceBmp: Bitmap? = null
        var sourceOwned = false
        var scaledBmp: Bitmap? = null
        try {
            val rawBmp = try {
                metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
                    ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            } catch (_: Throwable) {
                null
            }
            val normRaw = rawBmp?.let { normalizeBitmapForRead(it) }
            if (normRaw != null) {
                sourceBmp = normRaw.first
                sourceOwned = normRaw.second
            } else {
                val uriStr = try {
                    metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)?.takeIf { it.isNotBlank() }
                        ?: metadata.getString(MediaMetadata.METADATA_KEY_ART_URI)?.takeIf { it.isNotBlank() }
                        ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)?.takeIf { it.isNotBlank() }
                } catch (_: Throwable) {
                    null
                }
                if (uriStr != null) {
                    val sampled = decodeSampledUri(
                        pkgCtx,
                        android.net.Uri.parse(uriStr),
                        MEDIA_ART_MAX_SIZE,
                        MEDIA_ART_MAX_SIZE
                    )
                    if (sampled != null && !sampled.isRecycled && sampled.width > 0 && sampled.height > 0) {
                        sourceBmp = sampled
                        sourceOwned = true
                    }
                }
            }

            val src = sourceBmp ?: return MediaArtResult(null, "")
            val target = if (src.width <= MEDIA_ART_MAX_SIZE && src.height <= MEDIA_ART_MAX_SIZE) {
                src
            } else {
                scaledBmp = scaleBitmapToFit(
                    src,
                    MEDIA_ART_MAX_SIZE,
                    MEDIA_ART_MAX_SIZE,
                    exactSquare = false
                )
                scaledBmp
            }

            val fmt = webpFormat()
            var bytes = compressToBytes(target, fmt, 80) ?: return MediaArtResult(null, "")
            var b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            if (b64.length > MEDIA_ART_MAX_B64_CHARS) {
                bytes = compressToBytes(target, fmt, 55) ?: return MediaArtResult(null, "")
                b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                if (b64.length > MEDIA_ART_MAX_B64_CHARS) {
                    return MediaArtResult(null, "")
                }
            }
            return MediaArtResult(b64 = b64, hash = sha256Hex(bytes))
        } catch (_: Throwable) {
            return MediaArtResult(null, "")
        } finally {
            if (scaledBmp != null && !scaledBmp.isRecycled) scaledBmp.recycle()
            if (sourceOwned && sourceBmp != null && !sourceBmp.isRecycled) sourceBmp.recycle()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append("0123456789abcdef"[v ushr 4])
                sb.append("0123456789abcdef"[v and 0x0F])
            }
            sb.toString()
        } catch (_: Throwable) {
            bytes.contentHashCode().toString()
        }
    }

    private fun resolveSenderAvatarB64(
        pkg: String,
        pkgCtx: Context,
        icon: Icon,
        byRef: IdentityHashMap<Icon, String?>,
        byKey: HashMap<String, String?>
    ): String? {
        if (byRef.containsKey(icon)) {
            return byRef[icon]
        }
        val key = iconDedupeKey(pkg, icon)
        if (key != null && byKey.containsKey(key)) {
            val cached = byKey[key]
            byRef[icon] = cached
            return cached
        }
        val encoded = encodeSenderAvatar(pkgCtx, icon)
        byRef[icon] = encoded
        if (key != null) {
            byKey[key] = encoded
        }
        return encoded
    }

    private fun iconDedupeKey(pkg: String, icon: Icon): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            when (icon.type) {
                Icon.TYPE_RESOURCE -> {
                    val resPkg = icon.resPackage
                    if (!resPkg.isNullOrBlank()) "res:$pkg:$resPkg:${icon.resId}" else null
                }
                Icon.TYPE_URI -> "uri:${icon.uri}"
                else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    icon.type == Icon.TYPE_URI_ADAPTIVE_BITMAP
                ) {
                    "uri:${icon.uri}"
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun encodeSenderAvatar(pkgCtx: Context, icon: Icon): String? {
        val pair = decodeIconToBoundedBitmap(
            pkgCtx,
            icon,
            SENDER_AVATAR_MAX_SIZE,
            SENDER_AVATAR_MAX_SIZE,
            exactSquare = false
        ) ?: return null
        val (bmp, owned) = pair
        var circleBmp: Bitmap? = null
        return try {
            circleBmp = cropBitmapToCircle(bmp, SENDER_AVATAR_MAX_SIZE)
            val fmt = webpFormat()
            var b64 = compressToBase64(circleBmp, fmt, 80)
            if (b64 != null && b64.length <= SENDER_AVATAR_MAX_B64_CHARS) return b64
            b64 = compressToBase64(circleBmp, fmt, 55)
            if (b64 != null && b64.length <= SENDER_AVATAR_MAX_B64_CHARS) b64 else null
        } finally {
            if (circleBmp != null && circleBmp !== bmp && !circleBmp.isRecycled) circleBmp.recycle()
            if (owned && !bmp.isRecycled) bmp.recycle()
        }
    }

    private fun cropBitmapToCircle(src: Bitmap, maxSize: Int): Bitmap {
        val side = minOf(src.width, src.height).coerceAtLeast(1)
        val outSize = minOf(maxSize, side).coerceAtLeast(1)
        val out = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        out.eraseColor(0)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val radius = outSize / 2f
        canvas.drawCircle(radius, radius, radius, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        val left = (src.width - side) / 2
        val top = (src.height - side) / 2
        canvas.drawBitmap(
            src,
            Rect(left, top, left + side, top + side),
            Rect(0, 0, outSize, outSize),
            paint
        )
        return out
    }

    private fun encodeSmallIcon(pkg: String, pkgCtx: Context, icon: Icon): SmallIconResult {
        val resCacheKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            icon.type == Icon.TYPE_RESOURCE
        ) {
            val resPkg = try {
                icon.resPackage
            } catch (_: Throwable) {
                null
            }
            if (!resPkg.isNullOrBlank()) "$pkg:$resPkg:${icon.resId}" else null
        } else {
            null
        }

        if (resCacheKey != null) {
            smallIconResCache.get(resCacheKey)?.let { return it }
        }

        val pair = decodeIconToBoundedBitmap(
            pkgCtx,
            icon,
            SMALL_ICON_SIZE,
            SMALL_ICON_SIZE,
            exactSquare = true
        ) ?: return SmallIconResult(b64 = null, isMask = false)
        val (bmp, owned) = pair
        var maskBmp: Bitmap? = null
        val result = try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            var hasTransparency = false
            var hasVisiblePixel = false
            for (p in pixels) {
                val alpha = (p ushr 24) and 0xFF
                if (alpha < 250) hasTransparency = true
                if (alpha > 0) hasVisiblePixel = true
                if (hasTransparency && hasVisiblePixel) break
            }
            if (!hasTransparency || !hasVisiblePixel) {
                SmallIconResult(b64 = null, isMask = false)
            } else {
                for (i in pixels.indices) {
                    val alpha = (pixels[i] ushr 24) and 0xFF
                    pixels[i] = (alpha shl 24) or 0x00FFFFFF
                }
                maskBmp = if (owned && bmp.isMutable) {
                    bmp.setPixels(pixels, 0, w, 0, 0, w, h)
                    bmp
                } else {
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                        setPixels(pixels, 0, w, 0, 0, w, h)
                    }
                }
                val b64 = compressToBase64(maskBmp, Bitmap.CompressFormat.PNG, 90)
                if (!b64.isNullOrEmpty()) {
                    SmallIconResult(b64 = b64, isMask = true)
                } else {
                    SmallIconResult(b64 = null, isMask = false)
                }
            }
        } catch (_: Throwable) {
            SmallIconResult(b64 = null, isMask = false)
        } finally {
            if (maskBmp != null && maskBmp !== bmp && !maskBmp.isRecycled) maskBmp.recycle()
            if (owned && !bmp.isRecycled) bmp.recycle()
        }

        if (resCacheKey != null) {
            smallIconResCache.put(resCacheKey, result)
        }
        return result
    }

    private fun encodeActionIcon(pkgCtx: Context, icon: Icon): String? {
        val pair = decodeIconToBoundedBitmap(
            pkgCtx,
            icon,
            ACTION_ICON_SIZE,
            ACTION_ICON_SIZE,
            exactSquare = true
        ) ?: return null
        val (bmp, owned) = pair
        return try {
            compressToBase64(bmp, Bitmap.CompressFormat.PNG, 90)
        } finally {
            if (owned && !bmp.isRecycled) bmp.recycle()
        }
    }

    private fun encodeLargeIcon(pkgCtx: Context, icon: Icon): String? {
        val pair = decodeIconToBoundedBitmap(
            pkgCtx,
            icon,
            LARGE_ICON_MAX_SIZE,
            LARGE_ICON_MAX_SIZE,
            exactSquare = false
        ) ?: return null
        val (bmp, owned) = pair
        var downscaled: Bitmap? = null
        return try {
            val fmt = webpFormat()
            var b64 = compressToBase64(bmp, fmt, 80)
            if (b64 != null && b64.length <= LARGE_ICON_MAX_B64_CHARS) return b64

            b64 = compressToBase64(bmp, fmt, 55)
            if (b64 != null && b64.length <= LARGE_ICON_MAX_B64_CHARS) return b64

            downscaled = scaleBitmapToFit(bmp, 96, 96, exactSquare = false)
            b64 = compressToBase64(downscaled, fmt, 55)
            if (b64 != null && b64.length <= LARGE_ICON_MAX_B64_CHARS) b64 else null
        } finally {
            if (downscaled != null && !downscaled.isRecycled) downscaled.recycle()
            if (owned && !bmp.isRecycled) bmp.recycle()
        }
    }

    private fun extractAndEncodeBigPicture(pkgCtx: Context, ex: Bundle): String? {
        var sourceBmp: Bitmap? = null
        var sourceOwned = false
        var scaledBmp: Bitmap? = null
        var fallbackScaledBmp: Bitmap? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val picIcon = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        ex.getParcelable(Notification.EXTRA_PICTURE_ICON, Icon::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        ex.getParcelable(Notification.EXTRA_PICTURE_ICON) as? Icon
                    }
                } catch (_: Throwable) {
                    null
                }
                if (picIcon != null) {
                    val decoded = decodeIconToBoundedBitmap(
                        pkgCtx,
                        picIcon,
                        BIG_PIC_MAX_W,
                        BIG_PIC_MAX_H,
                        exactSquare = false
                    )
                    if (decoded != null) {
                        sourceBmp = decoded.first
                        sourceOwned = decoded.second
                    }
                }
            }

            if (sourceBmp == null) {
                val rawBmp = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        ex.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        ex.getParcelable(Notification.EXTRA_PICTURE) as? Bitmap
                    }
                } catch (_: Throwable) {
                    null
                }
                val normRaw = rawBmp?.let { normalizeBitmapForRead(it) }
                if (normRaw != null) {
                    sourceBmp = normRaw.first
                    sourceOwned = normRaw.second
                }
            }

            val src = sourceBmp ?: return null
            val target = if (src.width <= BIG_PIC_MAX_W && src.height <= BIG_PIC_MAX_H) {
                src
            } else {
                scaledBmp = scaleBitmapToFit(src, BIG_PIC_MAX_W, BIG_PIC_MAX_H, exactSquare = false)
                scaledBmp
            }

            val fmt = webpFormat()
            var b64 = compressToBase64(target, fmt, 75) ?: return null
            if (b64.length <= BIG_PIC_TARGET_B64_CHARS) return b64

            b64 = compressToBase64(target, fmt, 50) ?: return null
            if (b64.length <= BIG_PIC_TARGET_B64_CHARS) return b64

            fallbackScaledBmp = scaleBitmapToFit(target, 480, 270, exactSquare = false)
            b64 = compressToBase64(fallbackScaledBmp, fmt, 50) ?: return null
            return if (b64.length <= BIG_PIC_HARD_DROP_B64_CHARS) b64 else null
        } catch (_: Throwable) {
            return null
        } finally {
            if (fallbackScaledBmp != null && !fallbackScaledBmp.isRecycled) fallbackScaledBmp.recycle()
            if (scaledBmp != null && !scaledBmp.isRecycled) scaledBmp.recycle()
            if (sourceOwned && sourceBmp != null && !sourceBmp.isRecycled) sourceBmp.recycle()
        }
    }

    private fun webpFormat(): Bitmap.CompressFormat {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
    }

    private fun compressToBytes(
        bmp: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int
    ): ByteArray? {
        if (bmp.isRecycled) return null
        return try {
            val out = ByteArrayOutputStream(4096)
            if (!bmp.compress(format, quality, out)) return null
            out.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    private fun compressToBase64(
        bmp: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int
    ): String? {
        val bytes = compressToBytes(bmp, format, quality) ?: return null
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    companion object {
        private const val TAG = "FoldLinkNotifListener"
        private const val PREFS_NAME = "foldlink_companion_prefs"
        const val KEY_NOTIF_SYNC_ENABLED = "notif_sync_enabled"

        private const val HOST_APP_PACKAGE = "com.foldlink.app"
        private const val NOTIF_EXECUTOR_THREAD_NAME = "FoldLinkCompanion-Notif"
        private const val EXECUTOR_QUEUE_CAPACITY = 128

        private const val SMALL_ICON_SIZE = 48
        private const val SMALL_ICON_CACHE_SIZE = 128
        private const val ACTION_ICON_SIZE = 32
        private const val SENDER_AVATAR_MAX_SIZE = 64
        private const val SENDER_AVATAR_MAX_B64_CHARS = 8 * 1024
        private const val LARGE_ICON_MAX_SIZE = 128
        private const val LARGE_ICON_MAX_B64_CHARS = 16 * 1024
        private const val MEDIA_ART_MAX_SIZE = 180
        private const val MEDIA_ART_MAX_B64_CHARS = 24 * 1024
        private const val MEDIA_SEEK_JUMP_THRESHOLD_MS = 2000L
        private const val MAX_DESTROYED_TOKENS = 64
        private const val BIG_PIC_MAX_W = 640
        private const val BIG_PIC_MAX_H = 360
        private const val BIG_PIC_TARGET_B64_CHARS = 48 * 1024
        private const val BIG_PIC_HARD_DROP_B64_CHARS = 64 * 1024

        private const val MAX_INBOX_LINES = 7
        private const val MAX_MESSAGING_MESSAGES = 6
        private const val PROGRESS_THROTTLE_MS = 500L
        private const val PROGRESS_MIN_DELTA_PCT = 2.0f

        private val CELLULAR_CALL_PACKAGES = setOf(
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.android.server.telecom",
            "com.android.phone"
        )

        private val SENSITIVE_NON_CALL_PACKAGES = setOf(
            "com.android.settings",
            "com.sec.android.app.camera",
            "com.google.android.GoogleCamera",
            "com.android.camera",
            "com.android.camera2",
            "org.codeaurora.snapcam"
        )

        private val SENSITIVE_DIALER_PACKAGES = setOf(
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.google.android.dialer",
            "com.android.dialer",
            "com.android.incallui",
            "com.android.server.telecom",
            "com.android.phone"
        )

        @Volatile
        private var activeInstance: FoldLinkNotificationListener? = null

        @Volatile
        private var bridgeHost: BridgeHost? = null

        @Volatile
        private var remoteSyncEnabled: Boolean = true

        @Volatile
        private var remoteExcludeSensitive: Boolean = true

        @Volatile
        private var remoteBlockedPkgs: Set<String> = emptySet()

        fun setBridgeHost(host: BridgeHost?) {
            bridgeHost = host
        }

        fun updateRemoteConfig(
            enabled: Boolean,
            excludeSensitive: Boolean,
            blockedPkgs: Set<String> = emptySet()
        ) {
            remoteSyncEnabled = enabled
            remoteExcludeSensitive = excludeSensitive
            remoteBlockedPkgs = blockedPkgs
        }

        fun isLocalSyncEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(KEY_NOTIF_SYNC_ENABLED, true)
        }

        fun setLocalSyncEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_NOTIF_SYNC_ENABLED, enabled)
                .apply()
        }

        fun isSyncEffectivelyEnabled(context: Context): Boolean {
            return isLocalSyncEnabled(context) && remoteSyncEnabled
        }

        fun isAccessGranted(context: Context): Boolean {
            val cn = ComponentName(context, FoldLinkNotificationListener::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm != null) {
                    return try {
                        nm.isNotificationListenerAccessGranted(cn)
                    } catch (_: Throwable) {
                        false
                    }
                }
            }
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners"
                ) ?: return false
                enabled.split(':').any { entry ->
                    ComponentName.unflattenFromString(entry.trim()) == cn
                }
            } catch (_: Throwable) {
                false
            }
        }

        fun requestActiveSync() {
            val inst = activeInstance
            if (inst != null) {
                inst.requestActiveSync()
            } else {
                bridgeHost?.onNotifSyncStart()
                bridgeHost?.onNotifSyncEnd(emptyList())
            }
        }

        fun executeAction(
            key: String,
            actionIndex: Int,
            replyText: String?,
            displayId: Int? = null
        ): Pair<Boolean, String?> {
            val inst = activeInstance ?: return false to "Notification listener not connected"
            return inst.executeAction(key, actionIndex, replyText, displayId)
        }

        fun dismissNotification(key: String) {
            activeInstance?.dismissNotification(key)
        }

        fun openNotification(key: String, displayId: Int?): Pair<Boolean, String?> {
            val inst = activeInstance ?: return false to "Notification listener not connected"
            return inst.openNotification(key, displayId)
        }

        fun executeMediaControl(
            key: String,
            action: String,
            positionMs: Long?
        ): Pair<Boolean, String?> {
            val inst = activeInstance ?: return false to "Notification listener not connected"
            return inst.executeMediaControl(key, action, positionMs)
        }

        fun executeMediaControl(
            key: String,
            action: String,
            positionMs: Long?,
            onResult: (Boolean, String?) -> Unit
        ) {
            val inst = activeInstance
            if (inst == null) {
                onResult(false, "Notification listener not connected")
                return
            }
            inst.executeMediaControlAsync(key, action, positionMs, onResult)
        }
    }
}
