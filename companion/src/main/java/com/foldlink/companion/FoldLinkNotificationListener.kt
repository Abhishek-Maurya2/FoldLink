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
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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
    }

    private data class ProgressSnapshot(
        val value: Int,
        val max: Int,
        val indeterminate: Boolean,
        val pct: Float,
        val sentAtMs: Long
    )

    private data class ParsedMessage(
        val sender: String,
        val text: String,
        val timeMs: Long,
        val senderIcon: Icon?
    )

    @Volatile
    private var isBound = false

    private val actionsCache = ConcurrentHashMap<String, List<Notification.Action>>()
    private val contentIntentsCache = ConcurrentHashMap<String, PendingIntent>()
    private val postedKeys = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val progressThrottleMap = ConcurrentHashMap<String, ProgressSnapshot>()
    private val mediaDedupeMap = ConcurrentHashMap<String, String>()

    private class PostedTask(private val block: () -> Unit) : Runnable {
        override fun run() = block()
    }

    private val notifExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(EXECUTOR_QUEUE_CAPACITY),
        { r -> Thread(r, "FoldLinkCompanion-Notif").apply { isDaemon = true } },
        RejectedExecutionHandler { r, executor ->
            if (!executor.isShutdown) {
                val oldestPost = executor.queue.firstOrNull { it is PostedTask }
                if (oldestPost != null) {
                    executor.queue.remove(oldestPost)
                } else {
                    executor.queue.poll()
                }
                try {
                    executor.execute(r)
                } catch (_: Throwable) {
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
        val ranking = rankingMap ?: currentRankingSafe()
        if (notifExecutor.isShutdown) return
        try {
            notifExecutor.execute(PostedTask {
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
        removeCachesForKey(key)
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

    fun executeAction(key: String, actionIndex: Int, replyText: String?): Pair<Boolean, String?> {
        val actions = actionsCache[key] ?: return false to "Notification is no longer active"
        val action = actions.getOrNull(actionIndex) ?: return false to "Action index out of range"
        val pi = action.actionIntent ?: return false to "Action has no PendingIntent"
        return try {
            val optsBundle = buildActivityOptionsBundle(displayId = null)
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
    }

    private fun removeCachesForKey(key: String) {
        actionsCache.remove(key)
        contentIntentsCache.remove(key)
        postedKeys.remove(key)
        progressThrottleMap.remove(key)
        mediaDedupeMap.remove(key)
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
        isSyncSnapshot: Boolean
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

        val isMedia = n.category == Notification.CATEGORY_TRANSPORT ||
            ex.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            template == Notification.MediaStyle::class.java.name ||
            template.endsWith("MediaStyle")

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

        val actionsList = n.actions?.toList().orEmpty()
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
        val isSilent = isSyncSnapshot || computedSilent

        val kind = when {
            isGroupSummary -> "SUMMARY"
            isCall -> "CALL"
            isMedia -> "MEDIA"
            hasProgress -> "PROGRESS"
            isOngoing -> "PINNED"
            isSilent -> "SILENT"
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

        // Throttle PROGRESS updates
        if (kind == "PROGRESS" && hasProgress && !isSyncSnapshot) {
            if (!shouldEmitProgress(key, progressVal, progressMax, progressIndeterminate)) {
                return key
            }
        }

        // Dedupe noisy MEDIA updates
        if (kind == "MEDIA" && !isSyncSnapshot) {
            val actionSig = actionsList.joinToString("|") { it.title?.toString().orEmpty() }
            val mediaSig = "$title\u0000$text\u0000$subText\u0000$bigText\u0000$actionSig\u0000$isOngoing"
            val prevSig = mediaDedupeMap[key]
            if (prevSig == mediaSig) {
                return key
            }
            mediaDedupeMap[key] = mediaSig
        }

        val appName = resolveAppName(pkg)
        val pkgCtx = createSafePackageContext(pkg)

        // Images (all bounded & safely recycled)
        val smallIconB64 = n.smallIcon?.let { encodeSmallIcon(pkgCtx, it) }
        val largeIconSource = n.getLargeIcon() ?: messages.lastOrNull { it.senderIcon != null }?.senderIcon
        val largeIconB64 = largeIconSource?.let { encodeLargeIcon(pkgCtx, it) }
        val bigPicB64 = extractAndEncodeBigPicture(pkgCtx, ex)

        // Actions
        val actionsJson = JSONArray()
        for ((index, action) in actionsList.withIndex()) {
            val actionTitle = action.title?.toString()?.trim().orEmpty()
            val actionIconB64 = action.getIcon()?.let { encodeActionIcon(pkgCtx, it) }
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
                msgsArr.put(JSONObject().apply {
                    put("sender", m.sender)
                    put("text", m.text)
                    put("timeMs", m.timeMs)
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

            if (!smallIconB64.isNullOrEmpty()) put("smallIconB64", smallIconB64)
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
        indeterminate: Boolean
    ): Boolean {
        val now = System.currentTimeMillis()
        val pct = if (!indeterminate && max > 0) (value * 100f) / max else -1f
        val prev = progressThrottleMap[key]
        val isBoundary = !indeterminate && max > 0 && (value == 0 || value >= max)
        val shouldEmit = prev == null ||
            isBoundary ||
            indeterminate != prev.indeterminate ||
            max != prev.max ||
            (now - prev.sentAtMs) >= PROGRESS_THROTTLE_MS ||
            (pct >= 0f && prev.pct >= 0f && abs(pct - prev.pct) >= PROGRESS_MIN_DELTA_PCT)

        if (shouldEmit) {
            progressThrottleMap[key] = ProgressSnapshot(value, max, indeterminate, pct, now)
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

    private fun getCallPersonName(ex: Bundle, isCall: Boolean): String? {
        if (!isCall || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            val person = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ex.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
            } else {
                @Suppress("DEPRECATION")
                ex.getParcelable(Notification.EXTRA_CALL_PERSON) as? android.app.Person
            }
            person?.name?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val parsed = Notification.MessagingStyle.Message.getMessagesFromBundleArray(raw)
                if (!parsed.isNullOrEmpty()) {
                    return parsed.takeLast(MAX_MESSAGING_MESSAGES).map { msg ->
                        @Suppress("DEPRECATION")
                        val legacySender = msg.sender?.toString()?.trim()
                        val sender = msg.senderPerson?.name?.toString()?.trim()
                            ?: legacySender
                            ?: ""
                        ParsedMessage(
                            sender = sender,
                            text = msg.text?.toString()?.trim().orEmpty(),
                            timeMs = msg.timestamp,
                            senderIcon = msg.senderPerson?.icon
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

    private fun drawableToBoundedBitmap(
        drawable: Drawable,
        maxW: Int,
        maxH: Int,
        exactSquare: Boolean
    ): Pair<Bitmap, Boolean>? {
        if (drawable is BitmapDrawable) {
            val src = drawable.bitmap
            if (src == null || src.isRecycled || src.width <= 0 || src.height <= 0) return null
            if (!exactSquare && src.width <= maxW && src.height <= maxH) {
                return src to false
            }
            val scaled = scaleBitmapToFit(src, maxW, maxH, exactSquare)
            return scaled to true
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

    private fun encodeSmallIcon(pkgCtx: Context, icon: Icon): String? {
        val pair = decodeIconToBoundedBitmap(
            pkgCtx,
            icon,
            SMALL_ICON_SIZE,
            SMALL_ICON_SIZE,
            exactSquare = true
        ) ?: return null
        val (bmp, owned) = pair
        return try {
            compressToBase64(bmp, Bitmap.CompressFormat.PNG, 90)
        } finally {
            if (owned && !bmp.isRecycled) bmp.recycle()
        }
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
                if (rawBmp != null && !rawBmp.isRecycled && rawBmp.width > 0 && rawBmp.height > 0) {
                    sourceBmp = rawBmp
                    sourceOwned = false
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

    private fun compressToBase64(
        bmp: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int
    ): String? {
        if (bmp.isRecycled) return null
        return try {
            val out = ByteArrayOutputStream(4096)
            if (!bmp.compress(format, quality, out)) return null
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "FoldLinkNotifListener"
        private const val PREFS_NAME = "foldlink_companion_prefs"
        const val KEY_NOTIF_SYNC_ENABLED = "notif_sync_enabled"

        private const val HOST_APP_PACKAGE = "com.foldlink.app"
        private const val EXECUTOR_QUEUE_CAPACITY = 128

        private const val SMALL_ICON_SIZE = 48
        private const val ACTION_ICON_SIZE = 32
        private const val LARGE_ICON_MAX_SIZE = 128
        private const val LARGE_ICON_MAX_B64_CHARS = 16 * 1024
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

        fun executeAction(key: String, actionIndex: Int, replyText: String?): Pair<Boolean, String?> {
            val inst = activeInstance ?: return false to "Notification listener not connected"
            return inst.executeAction(key, actionIndex, replyText)
        }

        fun dismissNotification(key: String) {
            activeInstance?.dismissNotification(key)
        }

        fun openNotification(key: String, displayId: Int?): Pair<Boolean, String?> {
            val inst = activeInstance ?: return false to "Notification listener not connected"
            return inst.openNotification(key, displayId)
        }
    }
}
