package com.foldlink.app.companion

import com.foldlink.app.scrcpy.ScrcpyAudioBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionClientProtocolTest {

    @Test
    fun parsesPongCallStateAndHandoffMessages() {
        val pong = CompanionClient.parseIncomingMessage(
            """{"type":"PONG","model":"SM-F971B","sdk":37,"callAccess":true}"""
        ) as CompanionMessage.Pong
        assertEquals("SM-F971B", pong.model)
        assertEquals(37, pong.sdk)
        assertTrue(pong.callAccess)
        assertNull(pong.deviceId)

        val pongWithDid = CompanionClient.parseIncomingMessage(
            """{"type":"PONG","model":"SM-F971B","sdk":37,"callAccess":false,"did":"companion-uuid-1234"}"""
        ) as CompanionMessage.Pong
        assertEquals("companion-uuid-1234", pongWithDid.deviceId)
        assertFalse(pongWithDid.callAccess)

        val ringing = CompanionClient.parseIncomingMessage(
            """{"type":"CALL_STATE","state":"RINGING","speakerOn":false,"callAccess":true}"""
        ) as CompanionMessage.CallStateUpdate
        assertEquals(PhoneCallState.RINGING, ringing.status.state)
        assertFalse(ringing.status.speakerOn)
        assertTrue(ringing.status.callAccessGranted)

        val offhook = CompanionClient.parseIncomingMessage(
            """{"type":"CALL_STATE","state":"OFFHOOK","speakerOn":true,"callAccess":true}"""
        ) as CompanionMessage.CallStateUpdate
        assertEquals(PhoneCallState.OFFHOOK, offhook.status.state)
        assertTrue(offhook.status.speakerOn)

        val actionRes = CompanionClient.parseIncomingMessage(
            """{"type":"CALL_ACTION_RESULT","action":"ANSWER","ok":true}"""
        ) as CompanionMessage.CallActionResult
        assertEquals("ANSWER", actionRes.action)
        assertTrue(actionRes.ok)

        val handoff = CompanionClient.parseIncomingMessage(
            """{"type":"FOREGROUND_APP","pkg":"com.amazon.mShop.android.shopping"}"""
        ) as CompanionMessage.ForegroundApp
        assertEquals("com.amazon.mShop.android.shopping", handoff.packageName)
    }

    @Test
    fun parsesAppItemAndAudioBridgeCommandCleanly() {
        val app = CompanionClient.parseIncomingMessage(
            """{"type":"APP","pkg":"com.spotify.music","name":"Spotify","sys":false,"icon":"iVBORw=="}"""
        ) as CompanionMessage.AppItem
        assertEquals("com.spotify.music", app.app.packageName)
        assertEquals("Spotify", app.app.name)
        assertFalse(app.app.isSystem)

        assertTrue(CompanionClient.parseIncomingMessage("""{"type":"APPS_END"}""") is CompanionMessage.AppsEnd)
        assertNull(CompanionClient.parseIncomingMessage("not-valid-json"))
        assertNull(CompanionClient.parseIncomingMessage("""{"type":"UNKNOWN"}"""))

        val audioCmd = ScrcpyAudioBridge.buildAudioServerCommand("/data/local/tmp/run.jar", "1234abcd", true)
        assertTrue(audioCmd.contains("video=false"))
        assertTrue(audioCmd.contains("audio=true"))
        assertTrue(audioCmd.contains("control=false"))
        assertTrue(audioCmd.contains("audio_source=output"))
        assertTrue(audioCmd.contains("cleanup=true"))
    }

    @Test
    fun parsesAllNotificationSyncIncomingMessages() {
        val appIcon = CompanionClient.parseIncomingMessage(
            """{"type":"NOTIF_APP_ICON","pkg":"com.whatsapp","appName":"WhatsApp","iconB64":"AQID"}"""
        ) as CompanionMessage.NotifAppIconMsg
        assertEquals("com.whatsapp", appIcon.icon.pkg)
        assertEquals("WhatsApp", appIcon.icon.appName)
        assertEquals("AQID", appIcon.icon.iconB64)

        assertTrue(CompanionClient.parseIncomingMessage("""{"type":"NOTIF_SYNC_START"}""") is CompanionMessage.NotifSyncStart)

        val postJson = """
            {
              "type": "NOTIF_POST",
              "key": "0|com.whatsapp|101|null|1001",
              "pkg": "com.whatsapp",
              "appName": "WhatsApp",
              "groupKey": "0|com.whatsapp|g:chats",
              "sortKey": "001",
              "kind": "NORMAL",
              "isSilent": false,
              "isOngoing": false,
              "isCellularCall": false,
              "isGroupSummary": false,
              "isSyncSnapshot": true,
              "whenMs": 1700000000000,
              "showWhen": true,
              "chronometer": true,
              "chronometerCountDown": true,
              "accentColor": -16711936,
              "visibility": 0,
              "title": "Alice",
              "text": "Hey there!",
              "bigText": "Hey there! Are we still on for lunch?",
              "subText": "Personal",
              "summaryText": "2 messages",
              "inboxLines": ["Line 1", "Line 2"],
              "conversationTitle": "Lunch Chat",
              "isGroupConv": true,
              "messages": [
                {"sender": "Alice", "text": "Hey!", "timeMs": 1700000000000},
                {"sender": "Bob", "text": "On my way", "timeMs": 1700000005000}
              ],
              "progress": {"val": 42, "max": 100, "indeterminate": false},
              "smallIconB64": "U01B",
              "largeIconB64": "TEFS",
              "bigPicB64": "QklH",
              "actions": [
                {
                  "index": 0,
                  "title": "Reply",
                  "iconB64": "UkVQ",
                  "semanticAction": 1,
                  "showsUi": false,
                  "remoteInput": {
                    "resultKey": "reply_text",
                    "label": "Message Alice",
                    "choices": ["OK", "On my way!"]
                  }
                },
                {
                  "index": 1,
                  "title": "Mark as read",
                  "semanticAction": 2,
                  "showsUi": false
                }
              ]
            }
        """.trimIndent()

        val post = CompanionClient.parseIncomingMessage(postJson) as CompanionMessage.NotifPost
        val n = post.notification
        assertEquals("0|com.whatsapp|101|null|1001", n.key)
        assertEquals("com.whatsapp", n.pkg)
        assertEquals("WhatsApp", n.appName)
        assertEquals("001", n.sortKey)
        assertEquals(PhoneNotifKind.NORMAL, n.kind)
        assertTrue(n.isSyncSnapshot)
        assertFalse(n.isSilent)
        assertFalse(n.smallIconIsMask)
        assertTrue(n.chronometer)
        assertTrue(n.chronometerCountDown)
        assertNull(n.media)
        assertNull(n.messages[0].senderIconB64)
        assertEquals("Lunch Chat", n.conversationTitle)
        assertTrue(n.isGroupConv)
        assertEquals(2, n.inboxLines.size)
        assertEquals(2, n.messages.size)
        assertEquals("Bob", n.messages[1].sender)
        assertEquals(42, n.progress?.value)
        assertEquals(100, n.progress?.max)
        assertFalse(n.progress!!.indeterminate)
        assertEquals("U01B", n.smallIconB64)
        assertEquals("TEFS", n.largeIconB64)
        assertEquals("QklH", n.bigPicB64)
        assertEquals(2, n.actions.size)
        assertEquals("reply_text", n.actions[0].remoteInput?.resultKey)
        assertEquals(listOf("OK", "On my way!"), n.actions[0].remoteInput?.choices)
        assertNull(n.actions[1].remoteInput)

        val removed = CompanionClient.parseIncomingMessage(
            """{"type":"NOTIF_REMOVED","key":"0|com.whatsapp|101|null|1001","pkg":"com.whatsapp","reason":2}"""
        ) as CompanionMessage.NotifRemovedMsg
        assertEquals("0|com.whatsapp|101|null|1001", removed.removed.key)
        assertEquals(2, removed.removed.reason)

        val syncEnd = CompanionClient.parseIncomingMessage(
            """{"type":"NOTIF_SYNC_END","activeKeys":["k1","k2"]}"""
        ) as CompanionMessage.NotifSyncEnd
        assertEquals(listOf("k1", "k2"), syncEnd.activeKeys)

        val actionRes = CompanionClient.parseIncomingMessage(
            """{"type":"NOTIF_ACTION_RESULT","key":"k1","ok":false,"err":"RemoteInput missing"}"""
        ) as CompanionMessage.NotifActionResultMsg
        assertFalse(actionRes.result.ok)
        assertEquals("RemoteInput missing", actionRes.result.error)

        val accessState = CompanionClient.parseIncomingMessage(
            """{"type":"NOTIF_ACCESS_STATE","listenerGranted":true,"syncEnabled":false}"""
        ) as CompanionMessage.NotifAccessStateMsg
        assertTrue(accessState.state.listenerGranted)
        assertFalse(accessState.state.syncEnabled)

        // Blank keys / invalid notification messages must safely return null
        assertNull(CompanionClient.parseIncomingMessage("""{"type":"NOTIF_POST","key":"","pkg":"com.whatsapp"}"""))
        assertNull(CompanionClient.parseIncomingMessage("""{"type":"NOTIF_REMOVED","key":""}"""))
        assertNull(CompanionClient.parseIncomingMessage("""{"type":"NOTIF_APP_ICON","pkg":""}"""))
    }

    @Test
    fun parsesMediaMetadataSmallIconMaskSenderIconsAndBuildsMediaControlCommand() {
        val mediaPostJson = """
            {
              "type": "NOTIF_POST",
              "key": "0|com.spotify.music|1|null|1001",
              "pkg": "com.spotify.music",
              "appName": "Spotify",
              "kind": "MEDIA",
              "isOngoing": true,
              "smallIconB64": "TUFTSw==",
              "smallIconIsMask": true,
              "title": "Midnight City",
              "text": "M83",
              "messages": [
                {"sender": "Alice", "text": "Listen to this", "timeMs": 1700000001000, "senderIconB64": "QVZBVEE="}
              ],
              "media": {
                "title": "Midnight City",
                "artist": "M83",
                "album": "Hurry Up, We're Dreaming",
                "durationMs": 243000,
                "positionMs": 61000,
                "positionAgeMs": 350,
                "playbackState": 3,
                "playbackSpeed": 1.0,
                "actionsMask": 822,
                "artB64": "QVJUQkE=",
                "hasArt": true,
                "artCleared": false
              }
            }
        """.trimIndent()

        val post = CompanionClient.parseIncomingMessage(mediaPostJson) as CompanionMessage.NotifPost
        val n = post.notification
        assertEquals(PhoneNotifKind.MEDIA, n.kind)
        assertTrue(n.smallIconIsMask)
        assertEquals("TUFTSw==", n.smallIconB64)
        assertEquals("QVZBVEE=", n.messages.single().senderIconB64)

        val m = n.media!!
        assertEquals("Midnight City", m.title)
        assertEquals("M83", m.artist)
        assertEquals("Hurry Up, We're Dreaming", m.album)
        assertEquals(243000L, m.durationMs)
        assertEquals(61000L, m.positionMs)
        assertEquals(350L, m.positionAgeMs)
        assertEquals(3, m.playbackState)
        assertEquals(1.0f, m.playbackSpeed)
        assertEquals(822L, m.actionsMask)
        assertEquals("QVJUQkE=", m.artB64)
        assertEquals(true, m.hasArt)
        assertFalse(m.artCleared)

        // Optional album & artB64 omitted with artCleared=true / hasArt=false
        val minimalMediaJson = """
            {
              "type": "NOTIF_POST",
              "key": "0|com.spotify.music|1|null|1001",
              "pkg": "com.spotify.music",
              "kind": "MEDIA",
              "media": {
                "title": "Track 2",
                "artist": "Artist 2",
                "durationMs": 120000,
                "positionMs": 0,
                "positionAgeMs": 0,
                "playbackState": 2,
                "playbackSpeed": 0.0,
                "actionsMask": 4,
                "hasArt": false,
                "artCleared": true
              }
            }
        """.trimIndent()
        val minimalPost = CompanionClient.parseIncomingMessage(minimalMediaJson) as CompanionMessage.NotifPost
        assertFalse(minimalPost.notification.smallIconIsMask)
        assertFalse(minimalPost.notification.chronometerCountDown)
        assertNull(minimalPost.notification.media!!.album)
        assertNull(minimalPost.notification.media!!.artB64)
        assertEquals(false, minimalPost.notification.media!!.hasArt)
        assertTrue(minimalPost.notification.media!!.artCleared)

        val playCmd = CompanionClient.buildNotifMediaControlCommand("k-media", "PLAY")
        assertEquals("NOTIF_MEDIA_CONTROL", playCmd.getString("cmd"))
        assertEquals("k-media", playCmd.getString("key"))
        assertEquals("PLAY", playCmd.getString("action"))
        assertFalse(playCmd.has("positionMs"))

        val seekCmd = CompanionClient.buildNotifMediaControlCommand("k-media", "SEEK", 45000L)
        assertEquals("NOTIF_MEDIA_CONTROL", seekCmd.getString("cmd"))
        assertEquals("SEEK", seekCmd.getString("action"))
        assertEquals(45000L, seekCmd.getLong("positionMs"))

        // Safe no-op send when disconnected
        val client = CompanionClient()
        client.sendNotifMediaControl("k-media", "PAUSE")
    }
}
