package app.kitty.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneLinkTest {
    private val api = KittyApi("https://chat.example.invalid", "fixture-token") { error("offline") }
    private val request = phoneRequest(api)
    private val hello = phoneHello("fixture-model", "0.2.0").toString()

    private class Socket(private val req: Request, val listener: WebSocketListener) : WebSocket {
        val sent = mutableListOf<JSONObject>()
        var cancelled = false
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { sent.add(JSONObject(text)); return true }
        override fun send(bytes: ByteString): Boolean = error("binary frame")
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
        fun open() = listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
            .code(101).message("Switching Protocols").build())
        fun fail() = listener.onFailure(this, IOException("offline"), null)
        fun message(text: String) = listener.onMessage(this, text)
        fun call(id: String, name: String = "vibrate") = message(JSONObject().put("type", "call")
            .put("id", id).put("name", name).put("input", JSONObject().put("duration_ms", 100)).toString())
    }

    private class Sockets : WebSocket.Factory {
        val all = mutableListOf<Socket>()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            Socket(request, listener).also(all::add)
        val last get() = all.last()
    }

    private fun TestScope.connection(sockets: Sockets, action: suspend (String, String?, JSONObject?) -> JSONObject =
        { id, _, _ -> toolAnswer(id, "ok", false) }) = PhoneConnection(backgroundScope, sockets, request, hello, { currentTime }, action)

    @Test fun incomingCallsAreNotToolRpcAndOldSocketsCannotDismissThem() = runTest {
        val sockets = Sockets()
        val rings = mutableListOf<String>()
        var opens = 0
        val link = PhoneConnection(backgroundScope, sockets, request, hello, { currentTime },
            { _, _, _ -> error("不是工具调用") }, { rings.add(it.getString("type")) }, { opens++ })
        link.start()
        val old = sockets.last
        old.open(); old.message("""{"type":"ring","id":"a"}"""); runCurrent()
        assertEquals(1, old.sent.size)
        link.networkRestored()
        sockets.last.open(); old.message("""{"type":"ring-end","id":"a"}"""); runCurrent()
        assertEquals(listOf("ring"), rings)
        sockets.last.message("""{"type":"ring-end","id":"a","result":"answered"}"""); runCurrent()
        assertEquals(listOf("ring", "ring-end"), rings)
        assertEquals(2, opens)
        link.stop()
    }

    @Test fun handshakeUsesApiLoginAndUnchangedDeviceDefinitions() = runTest {
        val sockets = Sockets()
        val link = connection(sockets)
        link.start(); link.start()
        val socket = sockets.all.single()
        assertEquals("https://chat.example.invalid/ws/phone", socket.request().url.toString()) // OkHttp normalizes wss
        assertEquals("Bearer fixture-token", socket.request().header("Authorization"))
        socket.open(); runCurrent()
        val greeting = socket.sent.single()
        assertEquals("hello", greeting.getString("type"))
        assertEquals("fixture-model", greeting.getString("device"))
        assertEquals("0.2.0", greeting.getString("app_version"))
        assertFalse(greeting.toString().contains(api.token))
        val defs = greeting.getJSONArray("tools").rows().associateBy { it.getString("name") }
        assertEquals(setOf("run_shell", "set_alarm", "vibrate", "band_health"), defs.keys)
        val chat = CLIENT_TOOLS.map { it() }.associateBy { it.getString("name") }
        for ((name, definition) in defs) assertEquals(chat.getValue(name).toString(), definition.toString())
        assertTrue("run_shell" in chat)
        link.stop()
    }

    @Test fun concurrentCallsFinishOutOfOrderAndKeepPinging() = runTest {
        val sockets = Sockets()
        val link = connection(sockets) { id, _, input ->
            assertEquals(100, input!!.getInt("duration_ms"))
            if (id == "slow") delay(25_000)
            if (id == "bad") error("fixture")
            toolAnswer(id, "answer-$id", false)
        }
        link.start(); val ws = sockets.last; ws.open()
        ws.call("slow"); ws.call("fast"); ws.call("bad"); ws.message("""{"type":"ping"}"""); runCurrent()
        assertEquals(listOf("fast", "bad"), ws.sent.filter { it.has("id") }.map { it.getString("id") })
        assertTrue(ws.sent.single { it.optString("id") == "bad" }.getBoolean("is_error"))
        assertEquals(1, ws.sent.count { it.getString("type") == "pong" })
        advanceTimeBy(20_000); runCurrent()
        assertEquals("ping", ws.sent.last().getString("type"))
        ws.message("""{"type":"pong"}""")
        advanceTimeBy(5000); runCurrent()
        val result = ws.sent.last()
        assertEquals("result", result.getString("type")); assertEquals("slow", result.getString("id"))
        assertEquals("answer-slow", result.getJSONArray("content").getJSONObject(0).getString("text"))
        assertFalse(result.has("tool_use_id")); assertFalse(result.getBoolean("is_error"))
        link.stop()
    }

    @Test fun backoffCapsAtSixtyAndRestoredNetworkCancelsPendingRetry() = runTest {
        val sockets = Sockets(); val link = connection(sockets)
        link.start()
        for (wait in listOf(1, 2, 4, 8, 16, 32, 60, 60)) {
            val old = sockets.last
            old.fail(); old.fail(); runCurrent()
            advanceTimeBy(wait * 1000L - 1); runCurrent(); assertSame(old, sockets.last)
            advanceTimeBy(1); runCurrent(); assertNotSame(old, sockets.last)
        }
        sockets.last.fail(); runCurrent(); val count = sockets.all.size
        link.networkRestored(); assertEquals(count + 1, sockets.all.size)
        val fresh = sockets.last
        advanceTimeBy(60_000); runCurrent(); assertSame(fresh, sockets.last)
        fresh.open(); runCurrent(); fresh.fail(); runCurrent(); advanceTimeBy(1000); runCurrent()
        assertNotSame(fresh, sockets.last)
        link.stop()
    }

    @Test fun logoutAndReplacementInvalidateOldCallbacksAndPendingCalls() = runTest {
        val sockets = Sockets(); val link = connection(sockets) { id, _, _ -> delay(1000); toolAnswer(id, "done", false) }
        link.start(); val old = sockets.last; old.open(); old.call("a"); runCurrent()
        link.networkRestored(); val fresh = sockets.last; fresh.open(); old.fail(); old.call("late"); runCurrent()
        assertTrue(old.cancelled); assertFalse(fresh.cancelled)
        advanceTimeBy(1500); runCurrent()
        assertEquals(1, old.sent.size); assertEquals(1, fresh.sent.size)
        fresh.call("b"); runCurrent(); link.stop(); fresh.fail(); link.networkRestored()
        advanceTimeBy(180_000); runCurrent()
        assertTrue(fresh.cancelled); assertEquals(1, fresh.sent.size); assertEquals(2, sockets.all.size)
    }

    @Test fun supersededConnectionDoesNotDisplaceTheNewPhone() = runTest {
        val sockets = Sockets(); val link = connection(sockets)
        link.start(); val ws = sockets.last; ws.open(); runCurrent()
        ws.listener.onClosing(ws, 4002, "replaced"); runCurrent()
        ws.listener.onClosed(ws, 4002, "replaced"); link.networkRestored()
        advanceTimeBy(120_000); runCurrent()
        assertTrue(ws.cancelled)
        assertEquals(1, sockets.all.size)
    }

    @Test fun longCallTimesOutByIdWithoutBlockingOtherCalls() = runTest {
        val sockets = Sockets()
        val link = connection(sockets) { id, _, _ ->
            if (id == "slow") delay(200_000)
            toolAnswer(id, "ok", false)
        }
        link.start(); val ws = sockets.last; ws.open(); ws.call("slow"); runCurrent()
        repeat(8) {
            advanceTimeBy(20_000); ws.message("""{"type":"ping"}"""); runCurrent()
        }
        ws.call("fast"); runCurrent()
        advanceTimeBy(20_000); runCurrent()
        val results = ws.sent.filter { it.getString("type") == "result" }
        assertEquals(listOf("fast", "slow"), results.map { it.getString("id") })
        assertEquals(listOf(false, true), results.map { it.getBoolean("is_error") })
        assertFalse(ws.cancelled)
        link.stop()
    }

    @Test fun silentPeerReconnectsAndImageBlocksAreForwardedById() = runTest {
        val sockets = Sockets(); val link = connection(sockets)
        link.start(); val ws = sockets.last; ws.open(); runCurrent()
        advanceTimeBy(61_000); runCurrent()
        assertTrue(ws.cancelled); assertEquals(2, sockets.all.size)
        link.stop()
        val image = JSONObject("""{"type":"image","source":{"type":"base64","media_type":"image/png","data":"AA=="}}""")
        val answer = toolAnswer("screen", "图片", false)
        answer.getJSONArray("content").put(image)
        val frame = phoneResult(answer)
        assertEquals("screen", frame.getString("id"))
        assertEquals(image.toString(), frame.getJSONArray("content").getJSONObject(1).toString())
    }
}

