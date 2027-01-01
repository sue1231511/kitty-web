package app.kitty.chat

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 内存里假的连接：不联网，记下发出去的请求体和有没有断开。以 event: 开头的回复当作 SSE。 */
open class FakeApi(url: URL, val reply: String, val code: Int = 200) : HttpURLConnection(url) {
    val sent = ByteArrayOutputStream()
    var closed = false
    override fun getResponseCode() = code
    override fun getInputStream(): java.io.InputStream = reply.byteInputStream()
    override fun getErrorStream() = reply.byteInputStream()
    override fun getOutputStream() = sent
    override fun getContentType() = if (reply.startsWith("event:")) "text/event-stream; charset=utf-8" else "application/json"
    override fun setRequestMethod(method: String) { this.method = method }
    override fun disconnect() { closed = true }
    override fun connect() = error("测试不允许联网")
    override fun usingProxy() = false
}

class KittyApiTest {

    @Test fun restoredTokenRequiresPositiveMeAndTransportFailureIsNotExpiry() {
        fun verify(json: String, code: Int = 200) = runBlocking {
            val client = KittyApi("https://example.invalid", "candidate") {
                assertEquals("/api/me", it.path)
                FakeApi(it, json, code)
            }
            verifyRestoredLogin(client)
        }
        verify("""{"ok":true}""")
        assertEquals(401, assertThrows(ApiError::class.java) { verify("""{"ok":false}""") }.status)
        assertEquals(401, assertThrows(ApiError::class.java) { verify("{}", 401) }.status)
        assertEquals(503, assertThrows(ApiError::class.java) { verify("{}", 503) }.status)
        assertThrows(java.io.IOException::class.java) { verify("{}") }
        assertThrows(java.io.IOException::class.java) { verify("无效响应") }
    }

    @Test fun headersAndRoutes() = runBlocking {
        val calls = mutableListOf<FakeApi>()
        val api = KittyApi("https://example.invalid/kit", "local-test") { FakeApi(it, "{}").also(calls::add) }
        api.request("/api/login", "POST", JSONObject().put("password", "offline"))
        api.request("/api/sessions")
        api.request("/api/sessions/test", "PATCH", JSONObject().put("title", "新标题"))
        api.request("/api/sessions/test/select", "POST", JSONObject().put("message_id", 4))
        api.request("/api/sessions/test", "DELETE")
        api.media("/api/sticker/1")
        api.media("/api/media/2.jpg")
        api.request("/api/chat/stop", "POST", JSONObject().put("session_id", "test"))
        api.request("/api/me")
        api.request("/api/sync?session=test")
        api.request("/api/sessions/test/messages")
        api.request("/api/logout", "POST", JSONObject())
        assertNull(calls.first().getRequestProperty("Authorization"))
        assertEquals("新标题", JSONObject(calls[2].sent.toString("UTF-8")).getString("title"))
        assertEquals(4, JSONObject(calls[3].sent.toString("UTF-8")).getInt("message_id"))
        for (request in calls) {
            assertTrue(request.closed); assertFalse(request.instanceFollowRedirects)
            assertTrue(request.url.path.startsWith("/kit/api/"))
            if (request !== calls.first()) assertEquals("Bearer local-test", request.getRequestProperty("Authorization"))
            if (request.requestMethod != "GET") assertTrue(request.getRequestProperty("Content-Type").startsWith("application/json"))
        }
    }

    @Test fun sseAndJsonBothUseChatEndpoint() = runBlocking {
        val sse = "event: kitty_meta\ndata: {\"session_id\":\"mock\",\"user_message_id\":2}\n\n" +
            "event: kitty_saved\ndata: {\"message_id\":3,\"stop_reason\":\"end_turn\"}\n\n"
        val replies = ArrayDeque(listOf(sse, """{"duplicate":true,"session_id":"mock","user_message_id":2}"""))
        val api = KittyApi("https://example.invalid", "local") {
            assertEquals("/api/chat", it.path)
            FakeApi(it, replies.removeFirst())
        }
        val body = Outbound(composeContent("离线用例", emptyList()), null).body(null, false)
        val frames = mutableListOf<StreamFrame>()
        assertEquals(3L, api.stream(body) { frames.add(it) }.savedId)
        assertEquals("mock", frames.first().sessionId)
        assertTrue(api.stream(body) {}.duplicate)
    }

    @Test fun errorDoesNotLosePersistenceReceipt() {
        val api = KittyApi("https://example.invalid", "local") {
            FakeApi(it, """{"error":"模拟失败","session_id":"mock","user_message_id":12}""", 502)
        }
        val error = assertThrows(ApiError::class.java) { runBlocking { api.stream(JSONObject()) {} } }
        assertEquals(502, error.status); assertEquals(12L, error.userId); assertEquals("mock", error.sessionId)
    }

    @Test fun eventsConnectionFeedsWholeSyncRecordsAndSkipsBadOnes() = runBlocking {
        val wire = "event: sync\ndata: {\"session\":{\"live\":\"你\"}}\n\n: ping\n\n" +
            "event: sync\ndata: not-json\n\n" + "event: other\ndata: {}\n\n" +
            "event: sync\ndata: {\"sessions_sig\":\ndata: \"2\"}"
        val got = mutableListOf<JSONObject>()
        var opened = 0
        val calls = mutableListOf<FakeApi>()
        val api = KittyApi("https://example.invalid", "local") {
            assertEquals("/api/events", it.path)
            assertEquals("session=s", it.query)
            FakeApi(it, wire).also(calls::add)
        }
        var lines = 0
        api.events("s", onOpen = { opened++ }, onLine = { lines++ }) { got.add(it) }
        assertEquals(wire.count { it == '\n' } + 2, lines)
        assertEquals("text/event-stream", calls.single().getRequestProperty("Accept"))
        assertEquals("Bearer local", calls.single().getRequestProperty("Authorization"))
        assertTrue(calls.single().closed)
        assertEquals(1, opened)
        assertEquals(2, got.size)
        assertEquals("你", got[0].getJSONObject("session").getString("live"))
        assertEquals("2", got[1].getString("sessions_sig"))
        // 不带会话就没有查询参数；只有事件名没有数据的记录不算事件
        val plain = KittyApi("https://example.invalid", "local") { assertNull(it.query); FakeApi(it, "event: sync\n\n") }
        plain.events(null) { fail("空连接不该有事件") }
    }

    @Test fun eventsConnectionReportsExpiredLogin() {
        val api = KittyApi("https://example.invalid", "local") { FakeApi(it, """{"error":"请先登录"}""", 401) }
        val error = assertThrows(ApiError::class.java) { runBlocking { api.events("s") {} } }
        assertEquals(401, error.status)
    }
}
