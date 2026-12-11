package com.foldlink.app.notifications

import com.foldlink.app.companion.CallStatus
import com.foldlink.app.companion.CompanionNotifEvent
import com.foldlink.app.companion.PhoneCallState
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

        override fun ensureChannels() {
            channelsEnsured = true
        }

        override fun postNotification(notif: PhoneNotification, channelId: String, appIconFile: File?) {
            postedChildren[notif.key] = notif to channelId
        }

        override fun postAppSummary(pkg: String, appName: String, items: List<PhoneNotification>, appIconFile: File?) {
            postedSummaries[pkg] = items
        }

        override fun cancelNotification(key: String) {
            postedChildren.remove(key)
            cancelledKeys.add(key)
        }

        override fun cancelAppSummary(pkg: String) {
            postedSummaries.remove(pkg)
            cancelledSummaryPkgs.add(pkg)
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
        whenMs: Long = 1000L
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
        text = "Body $key"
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
        assertEquals(1, shade.postedSummaries["com.google.android.youtube"]?.size)

        // Remove YouTube notification -> YouTube summary must be cancelled immediately while WhatsApp stays intact
        manager.handleCompanionEvent(
            CompanionNotifEvent.Removed(com.foldlink.app.companion.NotifRemoved("yt-1", "com.google.android.youtube", 1))
        )
        assertFalse(shade.postedSummaries.containsKey("com.google.android.youtube"))
        assertTrue(shade.cancelledSummaryPkgs.contains("com.google.android.youtube"))
        assertEquals(1, manager.groupedNotifications.value.size)

        // Programmatic cancel from NOTIF_REMOVED must NOT echo NOTIF_DISMISS back to phone
        manager.dismissFromShade("yt-1")
        assertTrue(dismissedKeys.isEmpty())

        // User swipe from shade DOES send NOTIF_DISMISS
        manager.dismissFromShade("wa-1")
        assertEquals(listOf("wa-1"), dismissedKeys)
        assertEquals(1, manager.groupedNotifications.value.first().count)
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
}
