package app.kitty.chat

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTest {
    private fun event(name: String, json: String = "{}") = "event: $name\ndata: $json\n\n"
    private val meta = event("kitty_meta", """{"session_id":"s","user_message_id":4294967297}""")
    private val saved = event("kitty_saved", """{"message_id":9,"stop_reason":"end_turn"}""")
    private val start = event("content_block_start", """{"index":0,"content_block":{"type":"text"}}""")
    private fun text(s: String) = event("content_block_delta",
        """{"index":0,"delta":{"type":"text_delta","text":"$s"}}""")
    private fun tool(id: String, index: Int, name: String = "test") = event("content_block_start",
        """{"index":$index,"content_block":{"type":"tool_use","id":"$id","name":"$name","input":{}}}""")
    private fun stop(index: Int) = event("content_block_stop", """{"index":$index}""")
    private fun partial(index: Int, piece: String) = event("content_block_delta",
        """{"index":$index,"delta":{"type":"input_json_delta","partial_json":${JSONObject.quote(piece)}}}""")

    private fun decode(wire: String, onFrame: (StreamFrame) -> Unit = {}): StreamFrame = runBlocking {
        // Force UTF-8 sequences, delimiters and field names to cross read boundaries.
        val input = object : ByteArrayInputStream(wire.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1))
        }
        input.bufferedReader().use { readChatStream(it) { frame -> onFrame(frame) } }
    }

    @Test fun utf8BomHeartbeatMultilineAndFinalRecord() {
        val frames = mutableListOf<StreamFrame>()
        val wire = meta + ": ping\n\nid: 1\nretry: 1000\ndata: not-json\n\n" + start +
            "data: {\ndata: \"type\":\"content_block_delta\",\"index\":0,\n" +
            "data: \"delta\":{\"type\":\"text_delta\",\"text\":\"岚\"}}\n\n" +
            text("岚") + event("message_delta", """{"delta":{"stop_reason":"tool_use"}}""") +
            event("message_stop") + saved.trimEnd()
        val last = decode("\uFEFF" + wire.replace("\n", "\r\n")) { frames.add(it) }
        assertSame(last, frames.last())
        assertEquals("s", last.sessionId)
        assertEquals(4294967297L, last.userId)
        assertEquals(9L, last.savedId)
        assertEquals("end_turn", last.stopReason)
        assertEquals("岚", frames[2].blocks.getJSONObject(0).getString("text"))
        assertEquals("岚岚", last.blocks.getJSONObject(0).getString("text"))
        assertFalse(last.duplicate)
    }

    @Test fun interleavedInputsSparseIndicesAndImmutableNestedData() {
        val wire = meta + tool("b", 5) + tool("a", 2) + partial(2, "{\"x\":[") +
            partial(5, "{bad") + partial(2, "1]}") + stop(5) + stop(2) +
            event("message_delta", """{"delta":{"stop_reason":"tool_use"}}""") +
            event("kitty_saved", """{"message_id":3,"stop_reason":null}""")
        val f = decode(wire)
        assertEquals("tool_use", f.stopReason)
        val blocks = f.blocks
        assertEquals(2, blocks.length())
        assertEquals("a", blocks.getJSONObject(0).getString("id"))
        assertEquals(0, blocks.getJSONObject(1).getJSONObject("input").length())
        blocks.getJSONObject(0).getJSONObject("input").getJSONArray("x").put(0, 99)
        assertEquals(1, f.blocks.getJSONObject(0).getJSONObject("input").getJSONArray("x").getInt(0))
        val ids = mutableSetOf("a")
        val copy = StreamFrame(blocks = blocks, serverDone = ids)
        ids.clear()
        blocks.put(JSONObject())
        assertEquals(setOf("a"), copy.serverDone)
        assertEquals(2, copy.blocks.length())
    }

    private val sticker = meta + start + text("收到") + tool("s1", 1, "send_sticker") + stop(1) +
        event("kitty_saved", """{"message_id":7,"stop_reason":"tool_use","server_tools":true}""") +
        event("kitty_tool_result", """{"tool_use_id":"s1","is_error":false}""") +
        event("kitty_media", """{"block":{"type":"sticker","id":"S001"}}""")
    private val stickerReceipt = event("kitty_tool_saved", """{"message_id":4294967300}""")

    @Test fun savedStickerEofNeedsNoRetryOrEmptyReply() {
        var attempts = 0
        val frame = runBlocking {
            streamWithRetry(false, { false }, {}) { attempts++; decode(sticker + stickerReceipt) }
        }
        assertEquals(1, attempts)
        assertEquals(7L, frame.savedId)
        assertEquals(4294967300L, frame.toolId)
        assertTrue(toolsForClient(frame).isEmpty())
        assertNull(followUp(frame, emptyList(), JSONArray()))
        val pending = listOf("第一句", "第二句").map { JSONArray().put(chatText(it)) }
        val next = followUp(frame, pending, JSONArray())!!.body("s", true)
        assertFalse(next.has("tool_results"))
        assertFalse(next.has("parent_id"))
        assertEquals(listOf("第一句", "第二句"), next.getJSONArray("content").rows().map { it.getString("text") })
    }

    @Test fun stickerReceiptDoesNotMaskAnotherRoundOrFailure() {
        val wire = sticker + stickerReceipt
        val next = decode(wire + event("kitty_round") + start + text("继续") + saved)
        assertNull(next.toolId)
        assertEquals(9L, next.latestParent)
        assertEquals("继续", next.blocks.getJSONObject(next.roundStart).getString("text"))
        for (broken in listOf(sticker, sticker + event("kitty_tool_saved", """{"message_id":0}"""),
            meta + stickerReceipt, wire + event("kitty_round"), wire + event("kitty_retract"))) {
            assertThrows(EOFException::class.java) { decode(broken) }
        }
        assertThrows(ApiError::class.java) { decode(wire + event("error", """{"error":"失败"}""")) }
        val source = object : java.io.BufferedReader(wire.reader()) {
            override fun readLine(): String = super.readLine() ?: throw IOException("模拟读失败")
        }
        assertEquals("模拟读失败", assertThrows(IOException::class.java) {
            runBlocking { readChatStream(source) {} }
        }.message)
    }

    @Test fun mixedToolsOnlyReturnLocalResultsAndDoNotTrustMediaAsToolInput() {
        val frame = decode(meta + tool("s", 0, "send_sticker") + stop(0) + tool("local", 1, "run_shell") + stop(1) +
            event("kitty_saved", """{"message_id":6,"stop_reason":"tool_use"}""") +
            event("kitty_tool_result", """{"tool_use_id":"s"}""") +
            event("kitty_media", """{"block":{"type":"tool_use","name":"run_shell","id":"not-a-call"}}"""))
        val calls = toolsForClient(frame)
        assertEquals(listOf("local"), calls.map { it.getString("id") })
        val results = JSONArray().put(toolAnswer(calls.single().getString("id"), "样本", false))
        val next = followUp(frame, emptyList(), results)!!.body("s", false)
        assertEquals(6L, next.getLong("parent_id"))
        assertEquals("local", next.getJSONArray("tool_results").rows().single().getString("tool_use_id"))
        assertFalse(next.has("content"))
    }

    @Test fun foreignToolsAreDisplayedByIdAndNeverRunOnPhone() {
        val wire = meta + tool("b", 0, "browser_click") + partial(0, "{\"ref\":\"7\"}") + stop(0) +
            tool("p", 1, "vibrate") + stop(1) + tool("m", 2, "mcp_call") + stop(2) +
            tool("x", 3, "future_tool") + stop(3) +
            event("kitty_saved", """{"message_id":9,"stop_reason":"tool_use","server_tools":false}""") +
            event("kitty_tool_result", """{"tool_use_id":"m","content":"目录","is_error":false}""") +
            event("kitty_tool_result", """{"tool_use_id":"b","content":"电脑不在线","is_error":true,"ui":{"desc":"点击"}}""")
        val frame = decode(wire)
        assertEquals(listOf("p"), toolsForClient(frame).map { it.getString("id") })
        val turn = messageTurns(listOf(localMessage("assistant", frame.blocks))).single()
        val steps = (turn.bubbles.single().piece as MessagePiece.Tools).steps
        assertEquals(listOf("browser_click", "vibrate", "mcp_call", "future_tool"), steps.map { it.name })
        assertEquals("7", JSONObject(steps[0].detailText().input).getString("ref"))
        assertEquals("电脑不在线", steps[0].detailText().output)
        assertTrue(steps[0].failed)
        assertEquals("目录", steps[2].detailText().output)
        assertNull(steps[1].result)
    }

    @Test fun unknownToolWithCompleteInputNeedsNoFollowUp() {
        val frame = decode(meta + event("content_block_start", """{"index":0,"content_block":{"type":"tool_use","id":"u","name":"future_tool","input":{"tab_id":7}}}""") +
            stop(0) + event("kitty_saved", """{"message_id":9,"stop_reason":"tool_use"}"""))
        assertTrue(toolsForClient(frame).isEmpty())
        assertEquals(7, frame.blocks.getJSONObject(0).getJSONObject("input").getInt("tab_id"))
        assertNull(followUp(frame, emptyList(), JSONArray()))
        val unrecognized = decode(meta + tool("other", 0, "future_tool") +
            event("kitty_saved", """{"message_id":10,"stop_reason":"tool_use"}"""))
        assertTrue(toolsForClient(unrecognized).isEmpty())
    }

    @Test fun bandHealthCallsComeBackAsLocalTools() {
        val frame = decode(meta + tool("band", 0, "band_health") + stop(0) + tool("shell", 1, "run_shell") + stop(1) +
            event("kitty_saved", """{"message_id":6,"stop_reason":"tool_use"}"""))
        assertEquals(listOf("band", "shell"), toolsForClient(frame).map { it.getString("id") })
        assertEquals(listOf("band_health", "run_shell"), toolsForClient(frame).map { it.getString("name") })
    }

    @Test fun serverToolAndMediaSurviveRoundButRetractedAttemptDoesNot() {
        val wire = meta + tool("remote", 0) + stop(0) +
            event("kitty_saved", """{"message_id":2,"stop_reason":"tool_use","server_tools":true}""") +
            event("kitty_tool_result", """{"tool_use_id":"remote","is_error":false,"ui":{"desc":"读取页面"}}""") +
            event("kitty_media", """{"message_id":2,"block":{"type":"sticker","id":"S001"}}""") +
            event("kitty_tool_saved", """{"message_id":3}""") + event("kitty_round") +
            start + text("不支持图片") + event("error", """{"error":{"message":"不支持图片"}}""") +
            event("kitty_retract") + start + text("重试成功") + tool("client", 1) + stop(1) +
            event("kitty_saved", """{"message_id":4,"stop_reason":"tool_use"}""")
        val frames = mutableListOf<StreamFrame>()
        val f = decode(wire) { frames.add(it) }
        val b = f.blocks
        assertEquals(3, f.roundStart)
        assertEquals(5, b.length())
        assertEquals("tool_result", b.getJSONObject(1).getString("type"))
        assertEquals("读取页面", b.getJSONObject(1).getJSONObject("ui").getString("desc"))
        assertEquals("sticker", b.getJSONObject(2).getString("type"))
        assertEquals("重试成功", b.getJSONObject(3).getString("text"))
        assertEquals("client", b.getJSONObject(4).getString("id"))
        assertEquals(setOf("remote"), f.serverDone)
        assertTrue(frames.first().serverDone.isEmpty())
        assertNull(frames.first { it.roundStart > 0 }.savedId)
        assertEquals(4L, f.savedId)
    }

    @Test fun mixedToolsEndAtAssistantSaveAndKeepServerUi() {
        val f = decode(meta + tool("a", 0) + stop(0) + tool("b", 1) + stop(1) +
            event("kitty_saved", """{"message_id":2,"stop_reason":"tool_use"}""") +
            event("kitty_tool_result", """{"tool_use_id":"a","is_error":true,"ui":{}}""") +
            event("kitty_media", """{"block":{"type":"gen_image","status":"pending"}}"""))
        assertEquals(setOf("a"), f.serverDone)
        assertTrue(f.blocks.getJSONObject(2).getBoolean("is_error"))
        assertEquals("pending", f.blocks.getJSONObject(3).getString("status"))
        assertEquals(2L, f.savedId)
        assertEquals(0, f.roundStart)
    }

    @Test fun notSavedOrInterruptedContinuationIsNotSuccess() {
        for (wire in listOf("", meta + start + text("半句") + event("message_stop"),
            meta + saved + event("kitty_round") + start, meta + saved + event("kitty_tool_saved"),
            meta + tool("a", 0, "vibrate") + event("kitty_saved", """{"message_id":2,"stop_reason":"tool_use"}"""))) {
            assertThrows(EOFException::class.java) { decode(wire) }
        }
        val failure = assertThrows(ApiError::class.java) {
            decode(meta + event("error", """{"type":"error","error":{"message":"网关失败"}}""") + saved)
        }
        assertEquals("网关失败", failure.message)
        assertEquals(4294967297L, failure.userId)
        assertThrows(CancellationException::class.java) {
            decode(meta + saved) { throw CancellationException("stop") }
        }
    }

    @Test fun duplicateAndGatewayFailureCarryReceipts() {
        val data = JSONObject("""{"duplicate":true,"session_id":"s","user_message_id":12}""")
        val f = duplicateFrame(data)
        assertTrue(f.duplicate)
        assertEquals(0, f.blocks.length())
        assertEquals(12L, f.userId)
        assertNull(f.savedId)
        assertThrows(IOException::class.java) { duplicateFrame(JSONObject().put("ok", true)) }
        val error = apiFailure(502, data.put("error", "网关失败"))
        assertEquals(502, error.status)
        assertEquals("s", error.sessionId)
        assertEquals(12L, error.userId)
        assertEquals("请先登录", apiFailure(401, null).message)
        assertNull(apiFailure(401, JSONObject().put("user_message_id", JSONObject.NULL)).userId)
    }

    @Test fun urlValidationDoesNotResolveUntrustedTargets() {
        val base = "https://example.invalid/prefix"
        val path = "/api/sync?session=s"
        assertEquals(base + path, apiUrl(base, path).toExternalForm())
        for (bad in listOf("//elsewhere.invalid/api/me", "https://elsewhere.invalid/api/me",
            "/shots/x", "/api/../other", "/api/%2e%2e/other", "/api/a%5Cb", "/api/me#x")) {
            assertThrows(IllegalArgumentException::class.java) { apiUrl(base, bad) }
        }
        for (bad in listOf("http://example.invalid", "https://user@example.invalid", "$base?x")) {
            assertThrows(IllegalArgumentException::class.java) { apiUrl(bad, path) }
        }
    }
}
