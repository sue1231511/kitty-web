package app.kitty.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatSyncTest {
    private val url = "/api/sessions/s/messages?limit=40"
    private fun row(id: Long, parent: Long? = null, block: JSONObject = chatText("正文")) = JSONObject()
        .put("id", id).put("parent_id", parent ?: JSONObject.NULL).put("content", JSONArray().put(block))
    private fun payload(sig: String, vararg rows: JSONObject) = JSONObject()
        .put("sig", sig).put("messages", JSONArray(rows.toList()))
    private val old = listOf(row(2, block = JSONObject().put("type", "image")), row(7, 2))

    @Test fun syncDistinguishesOfflineFromUnknownAndKeepsTheOnlineCount() {
        assertEquals(0, JSONObject("""{"devices_online":0}""").onlineComputerCount())
        assertEquals(2, JSONObject("""{"devices_online":2,"session":{"streaming":false}}""").onlineComputerCount())
        for (invalid in listOf("{}", """{"devices_online":null}""", """{"devices_online":-1}""", """{"devices_online":true}""")) {
            assertNull(JSONObject(invalid).onlineComputerCount())
        }
    }

    @Test fun drawerReadsNamesAndPerComputerStatusWithoutDeviceManagement() = runBlocking {
        val calls = mutableListOf<String>()
        val computers = remoteComputers(1) { url ->
            calls += url
            JSONObject("""{"devices":[{"name":" 书房电脑 ","online":false,"last_seen":123},
                {"name":"笔记本","online":true},null,{"name":null},{"name":" "}]}""")
        }
        assertEquals(listOf("/api/devices"), calls)
        assertEquals(listOf(RemoteComputer("书房电脑", false), RemoteComputer("笔记本", true)), computers)
    }

    @Test fun deviceSnapshotCannotOverrideSyncOrGuessWhichComputerIsOnline() = runBlocking {
        val data = JSONObject("""{"devices":[{"name":"A","online":true},{"name":"B","online":true}]}""")
        assertEquals(listOf(false, false), remoteComputers(0) { data }.map { it.online })
        for (count in listOf(null, 1)) {
            assertEquals(listOf(RemoteComputer("A", null), RemoteComputer("B", null)), remoteComputers(count) { data })
        }
    }

    @Test fun deviceLookupCanFailIndependentlyButDoesNotSwallowDrawerCancellation() = runBlocking {
        assertTrue(remoteComputers(1) { throw java.io.IOException() }.isEmpty())
        assertTrue(remoteComputers(0) { JSONObject("""{"devices":[]}""") }.isEmpty())
        assertTrue(remoteComputers(null) { JSONObject() }.isEmpty())
        try {
            remoteComputers(1) { throw CancellationException("closed") }
            fail("关闭抽屉应取消设备查询")
        } catch (e: CancellationException) { assertEquals("closed", e.message) }
    }

    @Test fun bothSyncAndFinalReceiptReuseHistoryWithGapsAndOtherBranches() = runBlocking {
        for (expected in listOf(null, "6:21")) {
            val calls = mutableListOf<String>()
            val result = syncPath("s", old, "4:7", expected) {
                calls += it
                payload("6:21", row(12, 7), row(21, 12))
            }
            assertEquals(listOf("$url&after=7"), calls)
            assertEquals("6:21", result.sig)
            assertSame(old.first(), result.rows.first())
            assertEquals(listOf(2L, 7L, 12L, 21L), result.rows.map { it.messageId("id") })
        }
    }

    @Test fun noChangeIsNotAReasonToRedownloadHistory() = runBlocking {
        val result = syncPath("s", old, "4:7") { assertEquals("$url&after=7", it); payload("4:7") }
        assertEquals(old, result.rows)
    }

    @Test fun ordinarySendReconcilesFromOriginalTailEvenWithoutAnExplicitParent() = runBlocking {
        val send = Outbound(JSONArray().put(chatText("新消息")), null)
        val path = listOf(row(3787), row(3825, 3787))
        assertFalse(canAppend(send, emptyList()))
        for (out in listOf(send, send.copy(parent = 3787), send.copy(root = true))) {
            val base = "40:3825".takeIf { canAppend(out, path) }
            val updated = syncPath("s", path, base) {
                assertEquals("$url&after=3825", it)
                payload("42:3827", row(3826, 3825), row(3827, 3826))
            }
            assertSame(path.last(), updated.rows[1])
            assertEquals(listOf(3787L, 3825L, 3826L, 3827L), updated.rows.map { it.messageId("id") })
        }
        val tool = send.copy(parent = 3825, results = JSONArray().put(toolAnswer("x", "完成", false)))
        assertTrue(canAppend(tool, path)); assertFalse(canAppend(tool.copy(parent = 3787), path))
    }

    @Test fun regenerateEditAndBranchSelectionUseCompleteHistory() = runBlocking {
        val send = Outbound(JSONArray(), 7)
        assertTrue(canAppend(send, old))
        for (out in listOf(send.copy(regenerate = true), send.copy(edit = true), send.copy(parent = 2, edit = true),
            send.copy(parent = null, root = true, edit = true))) {
            val base = "4:7".takeIf { canAppend(out, old) }
            assertNull(base)
            syncPath("s", old, base) { assertEquals(url, it); payload("5:15", old[0], row(15, 2)) }
        }
        for (hint in listOf("4:4", "4:17", "5:3", "unknown")) {
            syncPath("s", old, "4:7", hint) { assertEquals(url, it); payload("4:4", row(4)) }
        }
        Unit
    }

    @Test fun mismatchedOrIncompleteAppendFetchesWholeBranch() = runBlocking {
        for (bad in listOf(payload("5:9", row(9, 2)), payload("5:9"), payload("6:9", row(9, 7)),
            payload("5:10", row(9, 7)), payload("6:11", row(9, 7), row(11, 7)),
            payload("6:9", row(9, 7), row(9, 9)), payload("5:9", *old.toTypedArray(), row(9, 7)),
            payload("?", row(9, 7)), JSONObject().put("sig", "5:9"))) {
            val calls = mutableListOf<String>()
            val result = syncPath("s", old, "4:7") {
                calls += it
                if (it == url) payload("5:9", old.first(), row(9, 2)) else bad
            }
            assertEquals(listOf("$url&after=7", url), calls)
            assertEquals(listOf(2L, 9L), result.rows.map { it.messageId("id") })
        }
    }

    @Test fun refreshMutableToolTailWithoutRedownloadingOlderPictures() = runBlocking {
        val tool = row(7, 2, JSONObject().put("type", "tool_use"))
        val updated = row(7, 2, JSONObject().put("type", "sticker"))
        val result = syncPath("s", listOf(old.first(), tool), "4:7") {
            assertEquals("$url&after=2", it)
            payload("5:9", updated, row(9, 7))
        }
        assertSame(old.first(), result.rows.first())
        assertSame(updated, result.rows[1])
    }

    @Test fun pagesMustJoinAtTheExpectedParentAndPreserveTheTail() = runBlocking {
        val page = MessagePath(listOf(row(7, 2), row(9, 7)), "6:9", true)
        assertNull(page.prepend(payload("6:9", row(4))))
        assertNull(page.prepend(payload("6:9", row(2)).put("reset", true)))
        val combined = page.prepend(payload("6:9", row(2)))!!
        assertFalse(combined.hasMore)
        assertEquals(listOf(2L, 7L, 9L), combined.rows.map { it.messageId("id") })
        val next = syncPath("s", page.rows, page.sig, "7:14", page.hasMore) { payload("7:14", row(14, 9)) }
        assertTrue(next.hasMore)
        assertEquals(3, next.rows.size)
    }

    private fun push(text: String, parent: Long = 12) = JSONObject().put("streaming", true)
        .put("leaf", parent).put("live", text)
    private fun frame(text: String) = StreamFrame("s", 12, blocks = JSONArray().put(chatText(text)))
    private fun JSONArray.texts() = rows().filter { it.optString("type") == "text" }.map { it.getString("text") }

    @Test fun earlySnapshotWaitsForReceiptThenBridgesSlowerStreamWithoutDuplicates() {
        val seen = mutableListOf<List<String>>()
        val reply = LiveReply { _, blocks -> seen += blocks.texts() }
        reply.push(push("你好"))
        assertTrue(seen.isEmpty())
        reply.accept(StreamFrame("s", 12))
        assertEquals(listOf("你好"), seen.last())
        val slow = frame("你")
        reply.accept(slow)
        assertEquals(listOf("你"), slow.blocks.texts())
        reply.push(push("你好呀"))
        reply.push(push("你好"))
        reply.accept(frame("你好"))
        reply.accept(frame("你好呀！"))
        reply.push(push("你好呀"))
        assertEquals(listOf("你好", "你好", "你好呀", "你好呀", "你好呀！", "你好呀！"), seen.map { it.single() })
    }

    @Test fun unrelatedOrFinishedSnapshotsNeverReplaceRealFrames() {
        var text = ""
        val reply = LiveReply { _, blocks -> text = blocks.texts().joinToString() }
        reply.push(push("旧消息", 5))
        reply.accept(frame("本轮"))
        reply.push(push("本轮串了", 9))
        reply.push(push("本轮结束").put("streaming", false))
        reply.push(push("本轮删除").put("gone", true))
        reply.push(push("不同开头"))
        assertEquals("本轮", text)
        reply.accept(StreamFrame("s", 12, savedId = 15, blocks = JSONArray().put(chatText("已存"))))
        reply.push(push("已存旧推送"))
        assertEquals("已存", text)
    }

    @Test fun coalescedFinalPushCanFillShortReplyButNotAnotherBranch() = runBlocking {
        var shown = JSONArray()
        val reply = LiveReply { _, blocks -> shown = blocks }
        val done = push("", 18).put("streaming", false).put("sig", "6:18")
        reply.accept(StreamFrame("s", 12))
        reply.catchUp(done) { payload("6:18", row(18, 8).put("role", "assistant")) }
        assertTrue(shown.texts().isEmpty())
        reply.catchUp(done) { parent ->
            assertEquals(12L, parent)
            payload("6:18", row(18, parent, chatText("好呀")).put("role", "assistant"))
        }
        assertEquals(listOf("好呀"), shown.texts())
        reply.accept(frame("好"))
        assertEquals(listOf("好呀"), shown.texts())
        reply.accept(StreamFrame("s", 12, savedId = 18, blocks = JSONArray().put(chatText("好呀"))))
        reply.catchUp(done) { error("已收回执不再补取") }
        assertEquals(listOf("好呀"), shown.texts())
    }

    @Test fun roundAndRetractKeepToolsAndOnlyExtendCurrentText() = runBlocking {
        val events = listOf(
            "kitty_meta" to """{"session_id":"s","user_message_id":12,"parent_id":12}""",
            "content_block_start" to """{"index":0,"content_block":{"type":"text","text":"前文"}}""",
            "content_block_start" to """{"index":1,"content_block":{"type":"tool_use","id":"x"}}""",
            "content_block_stop" to """{"index":1}""",
            "kitty_saved" to """{"message_id":13,"stop_reason":"tool_use","server_tools":true}""",
            "kitty_tool_result" to """{"tool_use_id":"x"}""",
            "kitty_tool_saved" to """{"message_id":14}""",
            "kitty_round" to "{}",
            "kitty_retract" to "{}",
            "content_block_start" to """{"index":0,"content_block":{"type":"text","text":"完成"}}""",
            "kitty_saved" to """{"message_id":15,"stop_reason":"end_turn"}"""
        )
        val wire = events.joinToString("") { (name, data) -> "event: $name\ndata: $data\n\n" }
        var shown = JSONArray()
        val reply = LiveReply { _, blocks -> shown = blocks }
        var checked = false
        val last = readChatStream(wire.reader().buffered()) { f ->
            reply.accept(f)
            if (f.roundStart > 0 && f.blocks.length() == f.roundStart && !f.retracted) {
                reply.push(push("上一轮"))
                reply.push(push("接着说", 14))
                assertEquals(listOf("前文", "接着说"), shown.texts())
                assertEquals("tool_use", shown.getJSONObject(1).getString("type"))
                assertEquals("tool_result", shown.getJSONObject(2).getString("type"))
                checked = true
            }
            if (f.retracted) assertEquals(listOf("前文"), shown.texts())
        }
        assertTrue(checked)
        assertEquals(listOf("前文", "完成"), last.blocks.texts())
    }
}
