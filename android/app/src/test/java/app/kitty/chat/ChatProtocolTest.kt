package app.kitty.chat

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatProtocolTest {
    private fun text(s: String) = JSONArray().put(chatText(s))

    @Test fun serverCannotSmuggleSecretsOrRedirect() {
        assertEquals("https://example.invalid/kit", serverAddress(" https://example.invalid/kit/ "))
        listOf("http://example.invalid", "https://a:b@example.invalid", "https://example.invalid/?password=x",
            "https://example.invalid/#f", "https://example.invalid/../x", "https://example.invalid/%2e%2e/x",
            "https://example.invalid/%5c", "file:///a", "").forEach {
            assertThrows(IllegalArgumentException::class.java) { serverAddress(it) }
        }
    }

    @Test fun ordinarySendNeverPinsTheSessionToAnOldLeafOrRoot() {
        val msg = Outbound(text("第一条"), null)
        val first = msg.body(null, false)
        assertFalse(first.has("parent_id")); assertFalse(first.has("edit"))
        assertFalse(first.has("tools")); assertFalse(first.has("session_id"))
        for (out in listOf(msg, msg.copy(parent = 3787), msg.copy(root = true),
            msg.copy(parent = 3787, results = JSONArray()))) {
            val body = out.body("s", false)
            assertFalse(body.has("parent_id")); assertFalse(body.has("edit")); assertFalse(body.has("tool_results"))
            assertEquals("s", body.getString("session_id"))
            assertEquals(msg.cid, body.getString("client_msg_id"))
        }
    }

    @Test fun editNamesItsOriginalParentOrExplicitRootButRegenerateIsNotAnEdit() {
        val msg = Outbound(text("改写"), 3787, edit = true)
        val edit = msg.body("s", false)
        assertTrue(edit.getBoolean("edit")); assertEquals(3787L, edit.getLong("parent_id"))
        assertEquals(msg.cid, edit.getString("client_msg_id"))
        val root = msg.copy(parent = null, root = true).body("s", false)
        assertTrue(root.getBoolean("edit")); assertTrue(root.has("parent_id")); assertTrue(root.isNull("parent_id"))
        val branch = Outbound(JSONArray(), 3825, regenerate = true).body("s", false)
        assertEquals(3825L, branch.getLong("parent_id")); assertTrue(branch.getBoolean("regenerate"))
        assertFalse(branch.has("edit")); assertFalse(branch.has("content")); assertFalse(branch.has("client_msg_id"))
    }

    @Test fun localToolsAndBoundedArguments() {
        val list = Outbound(text("模拟"), 20).body("s", true).getJSONArray("tools")
        assertEquals(listOf("run_shell", "band_health", "set_alarm", "vibrate"), list.rows().map { it.getString("name") })
        assertEquals(setOf("run_shell", "band_health", "set_alarm", "vibrate"), CLIENT_TOOL_NAMES)
        // 手环工具只读，查什么的选项和天数上限都在定义里
        val band = list.getJSONObject(1)
        val props = band.getJSONObject("input_schema").getJSONObject("properties")
        assertEquals(10, props.getJSONObject("what").getJSONArray("enum").length())
        assertEquals(7, props.getJSONObject("days").getInt("maximum"))
        assertFalse(band.getJSONObject("input_schema").getBoolean("additionalProperties"))
        val home = java.io.File(".").canonicalFile
        fun sample() = JSONObject().put("command", "离线样本")
        val parsed = parseShell(sample(), home)
        assertEquals(30, parsed.timeoutSeconds)
        assertEquals(home.path, parsed.cwd)
        assertEquals(120, parseShell(sample().put("timeout_seconds", 120), home).timeoutSeconds)
        for (bad in listOf(0, 121, 1.5, "30", JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) { parseShell(sample().put("timeout_seconds", bad), home) }
        }
        for (bad in listOf("", " ", "x\u0000", "x\u202E", "x".repeat(8193), "x\n".repeat(256))) {
            assertThrows(IllegalArgumentException::class.java) { parseShell(sample().put("command", bad), home) }
        }
        assertThrows(IllegalArgumentException::class.java) { parseShell(sample().put("other", true), home) }
        assertThrows(IllegalArgumentException::class.java) { parseShell(sample().put("cwd", "x\n"), home) }
    }

    @Test fun toolsFollowLoginEvenWithoutAChatPage() {
        fun login() = KittyApi("https://example.invalid", "test") { error("测试不允许联网") }
        val owner = login()
        val active = canUseClientTools(owner, owner, true, false)
        assertTrue(active)
        for (out in listOf(Outbound(text("模拟"), null), Outbound(JSONArray(), 12, regenerate = true),
            Outbound(JSONArray(), 13, results = JSONArray().put(toolAnswer("id", "完成", false))))) {
            assertEquals(CLIENT_TOOL_NAMES, out.body("s", active).getJSONArray("tools").rows().map { it.getString("name") }.toSet())
        }
        assertFalse(canUseClientTools(owner, login(), true, false))
        assertFalse(canUseClientTools(owner, null, true, false))
        assertFalse(canUseClientTools(owner, owner, false, false))
        assertFalse(canUseClientTools(owner, owner, true, true))
    }

    @Test fun stopSavesExistingResultsOnLatestNodeWithoutAnotherReply() {
        val frame = StreamFrame(savedId = 14, toolId = 15)
        val tools = listOf("one", "two").map { JSONObject().put("id", it) }
        val first = toolAnswer("one", "已完成", false)
        val body = stoppedToolRecord("s", frame, tools, JSONArray().put(first))
        assertEquals(15L, body.getLong("parent_id"))
        assertTrue(body.getBoolean("no_reply")); assertFalse(body.has("edit"))
        assertFalse(body.has("tools")); assertFalse(body.has("content"))
        val records = body.getJSONArray("tool_results").rows()
        assertEquals(2, records.size); assertSame(first, records.first())
        assertEquals("two", records.last().getString("tool_use_id"))
        assertTrue(records.last().getBoolean("is_error"))
    }

    @Test fun stoppingFillsOnlyMissingIdsEvenWhenResultsArriveOutOfOrder() {
        val tools = listOf("a", "b", "c").map { JSONObject().put("id", it) }
        val received = JSONArray().put(toolAnswer("c", "完成", false)).put(toolAnswer("a", "完成", false))
        val body = stoppedToolRecord("s", StreamFrame(savedId = 12), tools, received)
        val rows = body.getJSONArray("tool_results").rows()
        assertEquals(listOf("c", "a", "b"), rows.map { it.getString("tool_use_id") })
        assertEquals(listOf(false, false, true), rows.map { it.getBoolean("is_error") })
    }

    @Test fun noReplayOfServerOrPreviousRoundTools() {
        val blocks = JSONArray()
        for (id in listOf("prior", "server", "local", "local")) {
            blocks.put(JSONObject().put("type", "tool_use").put("id", id).put("name", "run_shell"))
        }
        blocks.put(JSONObject().put("type", "tool_use").put("id", "band").put("name", "band_health"))
        blocks.put(JSONObject().put("type", "tool_use").put("id", "other").put("name", "send_sticker"))
        fun frame(dup: Boolean) = StreamFrame(blocks = blocks, roundStart = 1, stopReason = "tool_use", duplicate = dup, serverDone = setOf("server"))
        assertTrue(toolsForClient(frame(true)).isEmpty())
        assertEquals(listOf("local", "band"), toolsForClient(frame(false)).map { it.getString("id") })
        // 只认报出去的名字；名单收窄时，不在名单里的调用不会被执行
        assertEquals(listOf("band"), toolsForClient(frame(false), setOf("band_health")).map { it.getString("id") })
    }

    @Test fun interjectionsAndToolResultsStayOnOneParent() {
        val result = toolAnswer("step", "模拟超时", true)
        val frame = StreamFrame(savedId = 3787, toolId = 3825)
        val pending = listOf(text("甲"), text("乙"))
        val plain = followUp(frame, pending, JSONArray())!!
        assertNull(plain.parent); assertFalse(plain.body("s", false).has("parent_id"))
        val out = followUp(frame, pending, JSONArray().put(result))!!
        val body = out.body("s", false)
        assertFalse(body.has("edit"))
        assertEquals(3825L, body.getLong("parent_id")); assertEquals(2, body.getJSONArray("content").length())
        assertTrue(body.getJSONArray("tool_results").getJSONObject(0).getBoolean("is_error"))
        assertEquals(listOf("tool_result", "text", "text"), out.display().rows().map { it.getString("type") })
        assertFalse(result.has("type"))
    }

    @Test fun typingWaitAndBound() {
        assertEquals(5200L, nextFlush(200, 0, false)); assertEquals(8000L, nextFlush(200, 3000, false))
        assertEquals(120200L, nextFlush(200, 5000, true)); assertEquals(120200L, nextFlush(200, 120000, false))
    }

    @Test fun retryOnlyBeforeAcknowledgement() {
        var tries = 0
        val delays = mutableListOf<Long>()
        val result = runBlocking {
            streamWithRetry(false, { false }, { delays.add(it) }) {
                if (++tries < 5) throw IOException("offline")
                StreamFrame(duplicate = true)
            }
        }
        assertTrue(result.duplicate); assertEquals(listOf(1500L, 3000L, 5000L, 8000L), delays)
        for (regenerate in listOf(false, true)) {
            tries = 0
            assertThrows(IOException::class.java) {
                runBlocking { streamWithRetry(regenerate, { !regenerate }, {}) { tries++; throw IOException() } }
            }
            assertEquals(1, tries)
        }
    }
}
