package app.kitty.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceProtocolTest {
    private fun ring(id: String, until: Long = 5000) = JSONObject().put("id", id).put("type", "ring")
        .put("reason", "测试").put("expires_at", until)
    private fun end(id: String, result: String) = JSONObject().put("type", "ring-end").put("id", id).put("result", result)

    @Test fun embeddedVoiceUsesOnlyTheConfiguredOriginAndKeepsPathAndQuery() {
        val target = voiceTarget("https://Voice.example.invalid:8443/room?mode=small")!!
        assertEquals("https://voice.example.invalid:8443/room/?mode=small&autostart=1", target.page)
        assertEquals("https://voice.example.invalid:8443", target.origin)
        assertTrue(target.matchesOrigin(target.origin)); assertTrue(target.matchesOrigin(target.origin + "/"))
        for (value in listOf("https://voice.example.invalid", "https://voice.example.invalid:8444",
            "http://voice.example.invalid:8443", "https://voice.example.invalid.evil.invalid:8443",
            target.origin + "/room", target.origin + "@evil.invalid")) assertFalse(target.matchesOrigin(value))
        val standard = voiceTarget("https://voice.example.invalid:443")!!
        assertEquals("https://voice.example.invalid", standard.origin)
        assertEquals("https://voice.example.invalid/?autostart=1", standard.page)
    }

    @Test fun localWrapperRejectsUnsafeEndpointsAndNeverInterpolatesConfig() {
        for (url in listOf("", "javascript:alert(1)", "http://voice.example.invalid", "https://u:p@voice.example.invalid",
            "https://appassets.androidplatform.net/room", "https://voice.example.invalid:70000",
            "https://voice.example.invalid/</script>")) assertNull(voiceTarget(url))
        val target = voiceTarget("https://voice.example.invalid/a';alert(1);//?x=%3C/script%3E")!!
        assertEquals("https://voice.example.invalid", target.origin)
        assertFalse(VOICE_PANEL.contains("voice.example.invalid"))
        assertTrue(VOICE_PANEL.contains("event.origin !== originAllowed"))
        assertTrue(VOICE_PANEL.contains("event.source !== frame.contentWindow"))
    }

    @Test fun clockSkewAndExpiredRings() {
        val inbox = RingInbox()
        inbox.receive(ring("expired"), 5000)
        assertNull(inbox.current)
        inbox.snapshot(0, JSONObject().put("now", 1000).put("ring", ring("live").put("status", "ringing")), 9000)
        assertEquals(4000L, inbox.remaining(inbox.current!!, 9000))
        inbox.snapshot(inbox.revision, JSONObject().put("ring", JSONObject.NULL), 9500)
        assertNull(inbox.current)
    }

    @Test fun pushWinsAgainstSlowStartupAndDelayedEnd() {
        val inbox = RingInbox()
        inbox.receive(ring("a"), 100)
        inbox.snapshot(0, JSONObject().put("ring", JSONObject.NULL), 200)
        assertEquals("a", inbox.current?.id)
        inbox.receive(ring("b"), 300)
        inbox.receive(end("a", "declined"), 400)
        assertEquals("b", inbox.current?.id)
        val version = inbox.revision
        inbox.receive(end("b", "missed"), 500)
        inbox.snapshot(version, JSONObject().put("ring", ring("b").put("status", "ringing")), 600)
        inbox.receive(ring("b"), 700)
        assertNull(inbox.current)
    }

    @Test fun answeredBroadcastDoesNotEndVoiceAndDuplicateHangupIsIgnored() {
        val inbox = RingInbox()
        inbox.receive(ring("a"), 1000)
        inbox.close("a")
        inbox.receive(end("a", "answered"), 1100)
        val call = VoiceSession("a", answered = 1300)
        call.event("connected", 2800)
        inbox.receive(end("a", "answered"), 2900)
        assertNull(inbox.current)
        val report = call.finish(4800)!!
        assertEquals("/api/ring/a/end", report.path)
        assertEquals(4, report.body.getInt("duration_s"))
        assertEquals(1, report.body.length())
        assertNull(call.finish(5100))
    }

    @Test fun connectedOverridesReadyAndUnderTwoSecondsIsCancelled() {
        val call = VoiceSession("a", "session")
        call.event("ready", 100)
        call.event("connected", 5000)
        val report = call.finish(6999)!!
        assertEquals("/api/call/out", report.path)
        assertEquals("session", report.body.getString("session_id"))
        assertTrue(report.body.getString("cid").startsWith("call-"))
        assertEquals("cancelled", report.body.getString("result"))
        assertFalse(report.body.has("duration_s"))
    }

    @Test fun duplicateEventsDoNotRestartTimerAndReadyIsFallback() {
        for (event in listOf("ready", "connected")) {
            val call = VoiceSession("a")
            call.event(event, 0)
            call.event(event, 1000)
            val report = call.finish(2000)!!
            assertEquals("ended", report.body.getString("result"))
            assertEquals(2, report.body.getInt("duration_s"))
            assertNull(call.finish(3000))
        }
    }

    @Test fun noReadyOrBlockedMicrophoneNeverReportsConnected() {
        assertEquals("cancelled", VoiceSession("a").finish(15000)!!.body.getString("result"))
        val call = VoiceSession("b")
        call.event("ready", 50)
        assertEquals("cancelled", call.finish(6000, failed = true)!!.body.getString("result"))
    }
}
