package app.kitty.chat

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeliveryStatusTest {
    private val item = Delivery("owner", "s", Outbound(JSONArray().put(chatText("消息")), 5, cid = "cid"), 999L, sealed = true)
    private fun status(state: String) = """{"state":"$state","session_id":"s","user_message_id":8}"""
    private val saved = "event: kitty_meta\ndata: {\"session_id\":\"s\",\"user_message_id\":8}\n\n: ping\n\nevent: kitty_saved\ndata: {\"message_id\":9}\n\n"

    @Test fun firstSendChecksPathAndLostReceiptNeverRepostsRunningOrFinished() = runBlocking {
        val calls = mutableListOf<String>()
        for (state in listOf("first", "running", "completed", "stopped", "missing", "failed")) {
            calls.clear()
            val api = KittyApi("https://example.invalid", "t") {
                calls += it.file
                FakeApi(it, when (it.path) {
                    "/api/chat/status" -> status(state)
                    "/api/sync" -> """{"session":{"sig":"1:5"}}"""
                    "/api/chat" -> saved
                    else -> error(it.path)
                })
            }
            val local = MessagePath(listOf(JSONObject().put("id", 5)), "1:5")
            val frame = sendOrResume(api, item, item.body("owner", false), state != "first", {}, local) {}
            val skip = state in listOf("running", "completed", "stopped")
            assertEquals(skip, frame.duplicate)
            assertEquals(if (skip) 0 else 1, calls.count { it == "/api/chat" })
            val expected = buildList {
                if (state != "first") add("/api/chat/status?client_msg_id=cid")
                if (!skip) { add(syncUrl("s")); add("/api/chat") }
            }
            assertEquals(expected, calls)
        }
    }

    @Test fun stalePathCatchesUpBeforePostingWithoutPinningNewParent() = runBlocking {
        val local = MessagePath(listOf(JSONObject().put("id", 3787)), "1:3787", true)
        val calls = mutableListOf<String>()
        var posted: FakeApi? = null
        val api = KittyApi("https://example.invalid", "t") { url ->
            calls.add(url.file)
            when (url.file) {
                syncUrl("s") -> FakeApi(url, """{"session":{"sig":"2:3825","leaf":3825}}""")
                "${pageUrl("s")}&after=3787" -> FakeApi(url, """{"messages":[{"id":3825,"parent_id":3787}],"sig":"2:3825"}""")
                "/api/chat" -> FakeApi(url, saved).also { posted = it }
                else -> error(url.file)
            }
        }
        sendOrResume(api, item, item.body("owner", false), false, {}, local, onPosting = { page ->
            assertNull(posted)
            assertEquals("2:3825", page!!.sig)
            assertEquals(listOf(3787L, 3825L), page.rows.map { it.getLong("id") })
            assertTrue(page.hasMore)
            calls.add("applied")
        }) {}
        assertEquals(listOf(syncUrl("s"), "${pageUrl("s")}&after=3787", "applied", "/api/chat"), calls)
        val body = JSONObject(posted!!.sent.toString("UTF-8"))
        assertEquals("cid", body.getString("client_msg_id"))
        assertFalse(body.has("parent_id")); assertFalse(body.has("edit"))
    }

    @Test fun busyDeletedAndUnavailableSessionsDoNotPostBlindly() = runBlocking {
        for ((data, expected) in listOf("""{"session":{"streaming":true}}""" to 409,
            """{"session":{"gone":true}}""" to 404, "{}" to 503)) {
            val api = KittyApi("https://example.invalid", "t") { url ->
                assertEquals(syncUrl("s"), url.file)
                FakeApi(url, data, if (expected == 503) 503 else 200)
            }
            try {
                sendOrResume(api, item, item.body("owner", false), false, {}) {}
                fail("不应投递")
            } catch (e: ApiError) {
                assertEquals(expected, e.status)
                if (expected == 409) assertEquals("session_busy", e.code)
            }
        }
    }

    @Test fun newSessionEditsAndToolResultsKeepOriginalTargets() = runBlocking {
        for (row in listOf(item.copy(session = null), item.copy(out = item.out.copy(edit = true)),
            item.copy(out = item.out.copy(edit = true, root = true, parent = null)),
            item.copy(out = item.out.copy(results = JSONArray().put(toolAnswer("tool", "ok", false)))),
            item.copy(out = item.out.copy(regenerate = true)))) {
            val api = KittyApi("https://example.invalid", "t") { url ->
                assertEquals("/api/chat", url.file)
                FakeApi(url, saved)
            }
            sendOrResume(api, row, row.body("owner", false), false, {}, onPosting = { assertNull(it) }) {}
        }
    }

    @Test fun restartAfterAckKeepsTheSameRequestUntilGenerationFinishes() {
        val row = listOf(item).received("cid", "s", 8).single().copy(needsRetry = true)
        val saved = row.json { error("no files") }
        val restored = Delivery.read(JSONObject(saved.toString()), "owner") { error("no files") }
        assertEquals(8L, restored.receivedId)
        assertTrue(restored.attempted && restored.needsRetry && restored.sealed)
        assertEquals(item.body("owner", false).toString(), restored.body("owner", false).toString())
        val api = KittyApi("https://example.invalid", "t") { FakeApi(it, status("completed").replace("\"s\"", "\"b\"")) }
        assertThrows(ApiError::class.java) { runBlocking { deliveryStatus(api, restored) } }
    }
}
