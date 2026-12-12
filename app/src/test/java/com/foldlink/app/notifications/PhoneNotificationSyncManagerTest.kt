package com.foldlink.app.notifications

import com.foldlink.app.companion.CallStatus
import com.foldlink.app.companion.CompanionNotifEvent
import com.foldlink.app.companion.NotifRemoved
import com.foldlink.app.companion.PhoneCallState
import com.foldlink.app.companion.PhoneMediaMetadata
import com.foldlink.app.companion.PhoneNotifKind
import com.foldlink.app.companion.PhoneNotification
import com.foldlink.app.device.StreamSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneNotificationSyncManagerTest {

    private class RecordingShadeAdapter : HostNotificationShadeAdapter {
        var channelsEnsured = false
        val postedChildren = linkedMapOf<String, Pair<PhoneNotification, String>>()
        val postedSummaries = linkedMapOf<String, List<PhoneNotification>>()
        val cancelledKeys = mutableListOf<String>()
        val cancelledSummaryPkgs = mutableListOf<String>()
        val activeMediaSessionKeys = linkedSetOf<String>()
        val releasedMediaKeys = mutableListOf<String>()
        var releaseAllMediaCalls = 0

        override fun ensureChannels() {
            channelsEnsured = true
        }

        override fun postNotification(notif: PhoneNotification, channelId: String, appIconFile: File?) {
            postedChildren[notif.key] = notif to channelId
            if (notif.media != null) {
                activeMediaSessionKeys.add(notif.key)
            } else {
                releaseMediaSession(notif.key)
            }
        }

        override fun postAppSummary(pkg: String, appName: String, items: List<PhoneNotification>, appIconFile: File?) {
            postedSummaries[pkg] = items
        }

        override fun cancelNotification(key: String) {
            releaseMediaSession(key)
            postedChildren.remove(key)
            cancelledKeys.add(key)
        }

        override fun cancelAppSummary(pkg: String) {
            postedSummaries.remove(pkg)
            cancelledSummaryPkgs.add(pkg)
        }

        override fun releaseMediaSession(key: String) {
            if (activeMediaSessionKeys.remove(key)) {
                releasedMediaKeys.add(key)
            }
        }

        override fun releaseAllMediaSessions() {
            releaseAllMediaCalls++
            releasedMediaKeys.addAll(activeMediaSessionKeys)
            activeMediaSessionKeys.clear()
        }
    }

    private fun sampleNotif(
        key: String,
        pkg: String,
        appName: String,
        kind: PhoneNotifKind = PhoneNotifKind.NORMAL,
        isSilent: Boolean = false,
        isOngoing: Boolean = false,
        isCellularCall: Boolean = false,
        isGroupSummary: Boolean = false,
        isSyncSnapshot: Boolean = false,
        whenMs: Long = 1000L,
        media: PhoneMediaMetadata? = null
    ) = PhoneNotification(
        key = key,
        pkg = pkg,
        appName = appName,
        kind = kind,
        isSilent = isSilent,
        isOngoing = isOngoing,
        isCellularCall = isCellularCall,
        isGroupSummary = isGroupSummary,
        isSyncSnapshot = isSyncSnapshot,
        whenMs = whenMs,
        title = "Title $key",
        text = "Body $key",
        media = media
    )

    @Test
    fun streamSettingsNotificationDefaultsAreEnabled() {
        val defaults = StreamSettings()
        assertTrue(defaults.syncNotifications)
        assertTrue(defaults.syncNotificationsToSystemShade)
    }

    @Test
    fun groupsNotificationsPerPhoneAppSeparatelyAndCleansUpSummary() {
        val scope = TestScope()
        val shade = RecordingShadeAdapter()
        val dismissedKeys = mutableListOf<String>()
        val manager = PhoneNotificationSyncManager(
            context = null,
            onSendDismiss = { dismissedKeys.add(it) },
            shadeAdapter = shade,
            scope = scope
        )

        assertTrue(shade.channelsEnsured)

        // Post 2 WhatsApp chats + 1 YouTube notification + 1 WhatsApp group summary (must be ignored)
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(
                sampleNotif("wa-summary", "com.whatsapp", "WhatsApp", kind = PhoneNotifKind.SUMMARY, isGroupSummary = true, whenMs = 5000L)
            )
        )
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(sampleNotif("wa-1", "com.whatsapp", "WhatsApp", whenMs = 2000L))
        )
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(sampleNotif("wa-2", "com.whatsapp", "WhatsApp", whenMs = 4000L))
        )
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(sampleNotif("yt-1", "com.google.android.youtube", "YouTube", whenMs = 3000L))
        )

        // Two separate app groups (NOT a single mega-group)
        val groups = manager.groupedNotifications.value
        assertEquals(2, groups.size)
        assertEquals("com.whatsapp", groups[0].pkg)
        assertEquals(2, groups[0].count)
        assertEquals("com.google.android.youtube", groups[1].pkg)
        assertEquals(1, groups[1].count)

        assertEquals("fl_app:com.whatsapp", PhoneNotificationSyncManager.groupKeyForPackage("com.whatsapp"))
        assertEquals("fl_app:com.google.android.youtube", PhoneNotificationSyncManager.groupKeyForPackage("com.google.android.youtube"))
        assertFalse(shade.postedChildren.containsKey("wa-summary"))
        assertEquals(2, shade.postedSummaries["com.whatsapp"]?.size)
        // Single-item app group also posts its own per-app summary so AOSP GroupHelper never auto-bundles separate apps
        assertEquals(1, shade.postedSummaries["com.google.android.youtube"]?.size)

        // Remove YouTube notification -> WhatsApp stays intact
        manager.handleCompanionEvent(
            CompanionNotifEvent.Removed(com.foldlink.app.companion.NotifRemoved("yt-1", "com.google.android.youtube", 1))
        )
        assertFalse(shade.postedSummaries.containsKey("com.google.android.youtube"))
        assertEquals(1, manager.groupedNotifications.value.size)

        // Programmatic cancel from NOTIF_REMOVED must NOT echo NOTIF_DISMISS back to phone
        manager.dismissFromShade("yt-1")
        assertTrue(dismissedKeys.isEmpty())

        // User swipe from shade DOES send NOTIF_DISMISS; 1 remaining item keeps WhatsApp summary with size 1
        manager.dismissFromShade("wa-1")
        assertEquals(listOf("wa-1"), dismissedKeys)
        assertEquals(1, manager.groupedNotifications.value.first().count)
        assertEquals(1, shade.postedSummaries["com.whatsapp"]?.size)

        // Dismissing the last item cleans up the WhatsApp summary completely
        manager.dismissFromShade("wa-2")
        assertEquals(listOf("wa-1", "wa-2"), dismissedKeys)
        assertTrue(manager.groupedNotifications.value.isEmpty())
        assertFalse(shade.postedSummaries.containsKey("com.whatsapp"))
    }

    @Test
    fun routesNotificationKindsToDedicatedChannels() {
        assertEquals(
            PhoneNotificationSyncManager.CHANNEL_NORMAL,
            PhoneNotificationSyncManager.selectChannelId(sampleNotif("n", "pkg", "App"))
        )
        assertEquals(
            PhoneNotificationSyncManager.CHANNEL_SILENT,
            PhoneNotificationSyncManager.selectChannelId(sampleNotif("s", "pkg", "App", isSilent = true))
        )
        assertEquals(
            PhoneNotificationSyncManager.CHANNEL_SILENT,
            PhoneNotificationSyncManager.selectChannelId(sampleNotif("snap", "pkg", "App", isSyncSnapshot = true))
        )
        assertEquals(
            PhoneNotificationSyncManager.CHANNEL_MEDIA,
            PhoneNotificationSyncManager.selectChannelId(sampleNotif("m", "pkg", "App", kind = PhoneNotifKind.MEDIA))
        )
        assertEquals(
            PhoneNotificationSyncManager.CHANNEL_PROGRESS,
            PhoneNotificationSyncManager.selectChannelId(sampleNotif("p", "pkg", "App", kind = PhoneNotifKind.PROGRESS))
        )
        assertEquals(
            PhoneNotificationSyncManager.CHANNEL_ONGOING,
            PhoneNotificationSyncManager.selectChannelId(sampleNotif("o", "pkg", "App", kind = PhoneNotifKind.PINNED, isOngoing = true))
        )
        assertEquals(
            PhoneNotificationSyncManager.CHANNEL_CALLS,
            PhoneNotificationSyncManager.selectChannelId(sampleNotif("c", "pkg", "App", kind = PhoneNotifKind.CALL))
        )
    }

    @Test
    fun suppressesCellularCallShadeToastDuringActiveControlledCallAndHonorsGraceTimer() {
        val scope = TestScope()
        val shade = RecordingShadeAdapter()
        val manager = PhoneNotificationSyncManager(
            context = null,
            shadeAdapter = shade,
            scope = scope,
            disconnectGraceMs = 12_000L
        )

        manager.onCallStatusChanged(CallStatus(state = PhoneCallState.RINGING, speakerOn = false, callAccessGranted = true))

        // Cellular dialer toast suppressed in OS shade, VoIP call toast still posted
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(
                sampleNotif("cell-1", "com.android.incallui", "Phone", kind = PhoneNotifKind.CALL, isCellularCall = true)
            )
        )
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(
                sampleNotif("voip-1", "com.whatsapp", "WhatsApp", kind = PhoneNotifKind.CALL, isCellularCall = false)
            )
        )

        assertFalse(shade.postedChildren.containsKey("cell-1"))
        assertTrue(shade.postedChildren.containsKey("voip-1"))

        // Sync end prunes stale keys
        manager.handleCompanionEvent(CompanionNotifEvent.SyncStart)
        manager.handleCompanionEvent(CompanionNotifEvent.SyncEnd(listOf("voip-1")))
        assertEquals(1, manager.activeNotifications.value.size)

        // Disconnect starts 12s grace timer: notifications stay alive before 12s, cleared after 12s
        manager.onCompanionDisconnected()
        scope.advanceTimeBy(11_000L)
        scope.runCurrent()
        assertEquals(1, manager.activeNotifications.value.size)
        assertTrue(shade.postedChildren.containsKey("voip-1"))

        scope.advanceTimeBy(1_500L)
        scope.runCurrent()
        assertTrue(manager.activeNotifications.value.isEmpty())
        assertTrue(shade.postedChildren.isEmpty())
        assertTrue(shade.postedSummaries.isEmpty())
    }

    @Test
    fun exemptsMediaFromShadeSummaryAndCleansUpMediaSessionsAcrossAllLifecyclePaths() {
        val scope = TestScope()
        val shade = RecordingShadeAdapter()
        val mediaCommands = mutableListOf<Triple<String, String, Long?>>()
        val manager = PhoneNotificationSyncManager(
            context = null,
            onMediaControl = { key, action, pos -> mediaCommands.add(Triple(key, action, pos)) },
            shadeAdapter = shade,
            scope = scope,
            disconnectGraceMs = 5_000L
        )

        val spotifyMedia = PhoneMediaMetadata(
            title = "Midnight City",
            artist = "M83",
            album = "Hurry Up",
            durationMs = 240_000L,
            positionMs = 15_000L,
            positionAgeMs = 100L,
            playbackState = 3,
            playbackSpeed = 1f,
            actionsMask = 518L,
            artB64 = "QVJU"
        )
        val mediaNotif = sampleNotif(
            key = "sp-1",
            pkg = "com.spotify.music",
            appName = "Spotify",
            kind = PhoneNotifKind.MEDIA,
            isOngoing = true,
            media = spotifyMedia
        )
        assertTrue(PhoneNotificationSyncManager.isMediaNotification(mediaNotif))

        manager.handleCompanionEvent(CompanionNotifEvent.Post(mediaNotif))
        assertEquals(PhoneNotificationSyncManager.CHANNEL_MEDIA, shade.postedChildren["sp-1"]?.second)
        assertTrue(shade.activeMediaSessionKeys.contains("sp-1"))
        // MEDIA notifications are exempt from per-app shade summary grouping
        assertFalse(shade.postedSummaries.containsKey("com.spotify.music"))
        // In-app NotificationCenterPanel still groups all active notifications
        assertEquals(1, manager.groupedNotifications.value.size)

        // Same track update preserving art (hasArt = true) retains cached album art
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(
                mediaNotif.copy(media = spotifyMedia.copy(positionMs = 30_000L, playbackState = 2, artB64 = null, hasArt = true))
            )
        )
        assertEquals("QVJU", shade.postedChildren["sp-1"]?.first?.media?.artB64)

        // New track without art (hasArt = false / artCleared = true) clears stale album art
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(
                mediaNotif.copy(media = spotifyMedia.copy(title = "Reunion", positionMs = 0L, playbackState = 3, artB64 = null, hasArt = false, artCleared = true))
            )
        )
        assertEquals(null, shade.postedChildren["sp-1"]?.first?.media?.artB64)

        // Posting a single non-media notification posts its own per-app summary (preventing cross-app bundling), still excluding media
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(
                sampleNotif("sp-alert", "com.spotify.music", "Spotify", kind = PhoneNotifKind.NORMAL)
            )
        )
        assertEquals(listOf("sp-alert"), shade.postedSummaries["com.spotify.music"]?.map { it.key })

        // Media control forwarding
        manager.triggerMediaControl("sp-1", PhoneNotificationSyncManager.MEDIA_ACTION_SEEK, 60_000L)
        assertEquals(listOf(Triple("sp-1", "SEEK", 60_000L)), mediaCommands)

        // 1) Update with media == null releases MediaSession
        manager.handleCompanionEvent(
            CompanionNotifEvent.Post(mediaNotif.copy(kind = PhoneNotifKind.NORMAL, media = null))
        )
        assertFalse(shade.activeMediaSessionKeys.contains("sp-1"))
        assertTrue(shade.releasedMediaKeys.contains("sp-1"))

        // 2) NOTIF_REMOVED releases MediaSession
        manager.handleCompanionEvent(CompanionNotifEvent.Post(mediaNotif))
        assertTrue(shade.activeMediaSessionKeys.contains("sp-1"))
        manager.handleCompanionEvent(CompanionNotifEvent.Removed(NotifRemoved("sp-1", "com.spotify.music", 1)))
        assertFalse(shade.activeMediaSessionKeys.contains("sp-1"))

        // 3) NOTIF_SYNC_END pruning releases MediaSession
        manager.handleCompanionEvent(CompanionNotifEvent.Post(mediaNotif))
        assertTrue(shade.activeMediaSessionKeys.contains("sp-1"))
        manager.handleCompanionEvent(CompanionNotifEvent.SyncStart)
        manager.handleCompanionEvent(CompanionNotifEvent.SyncEnd(listOf("sp-alert")))
        assertFalse(shade.activeMediaSessionKeys.contains("sp-1"))

        // 4) Shade swipe releases MediaSession
        manager.handleCompanionEvent(CompanionNotifEvent.Post(mediaNotif))
        assertTrue(shade.activeMediaSessionKeys.contains("sp-1"))
        manager.dismissFromShade("sp-1")
        assertFalse(shade.activeMediaSessionKeys.contains("sp-1"))

        // 5) syncDisabled releases all MediaSessions
        manager.handleCompanionEvent(CompanionNotifEvent.Post(mediaNotif))
        assertTrue(shade.activeMediaSessionKeys.contains("sp-1"))
        manager.updateSyncSettings(enabled = false, toSystemShade = true, excludeSensitiveApps = true, pushToCompanion = false)
        assertTrue(shade.activeMediaSessionKeys.isEmpty())

        // 6) Disconnect grace expiry releases all MediaSessions
        manager.updateSyncSettings(enabled = true, toSystemShade = true, excludeSensitiveApps = true, pushToCompanion = false)
        manager.handleCompanionEvent(CompanionNotifEvent.Post(mediaNotif))
        assertTrue(shade.activeMediaSessionKeys.contains("sp-1"))
        manager.onCompanionDisconnected()
        scope.advanceTimeBy(5_500L)
        scope.runCurrent()
        assertTrue(shade.activeMediaSessionKeys.isEmpty())

        // 7) onDestroy releases all MediaSessions and clears active state
        manager.handleCompanionEvent(CompanionNotifEvent.Post(mediaNotif))
        assertTrue(shade.activeMediaSessionKeys.contains("sp-1"))
        manager.onDestroy()
        assertTrue(shade.activeMediaSessionKeys.isEmpty())
        assertTrue(manager.activeNotifications.value.isEmpty())
        assertTrue(shade.releaseAllMediaCalls >= 2)
    }
}
