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
}
