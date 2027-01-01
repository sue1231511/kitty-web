package app.kitty.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OutboxTest {
    private fun text(s: String) = JSONArray().put(chatText(s))
    private fun entry() = Delivery("owner", "A", Outbound(JSONArray(), null), 0).append(text("第一句"), 1000)

    @Test fun queuedAndSentUseOneTurnWithTheSameCopyText() {
        val first = entry()
        val both = first.append(text("第二句"), 3100)
        assertEquals(first.out.cid, both.out.cid)
        assertEquals(8100L, both.due)
        for (blocks in listOf(both.out.blocks, both.out.display())) {
            val turn = messageTurns(listOf(localMessage("user", blocks))).single()
            assertEquals(2, turn.bubbles.size)
            assertEquals("第一句\n\n第二句", turn.copyText())
        }
        assertThrows(IllegalStateException::class.java) { both.copy(sealed = true).append(text("新消息"), 9000) }
    }

    @Test fun restartPreservesExactContentTargetAndDeadline() {
        val blocks = composeContent("  保留首尾空格  ", listOf(jpegAttachment("图", "aGVsbG8="), fileAttachment("a.txt", 8, "文件正文")))
        val row = entry().append(blocks, 4000)
        val files = mutableListOf<String>()
        val saved = row.json { b -> files.add(b.toString()); files.lastIndex.toString() }
        assertEquals(2, files.size)
        assertFalse(saved.toString().contains("文件正文"))
        val copy = Delivery.read(JSONObject(saved.toString()), "owner") { JSONObject(files[it.toInt()]) }
        assertEquals(9000, copy.due)
        assertEquals(row.out.cid, copy.out.cid)
        assertEquals("aGVsbG8=", copy.out.blocks.getJSONObject(1).getJSONObject("source").getString("data"))
        assertEquals("【文件：a.txt】\n文件正文", copy.out.blocks.getJSONObject(2).getString("text"))
        assertEquals("  保留首尾空格  ", copy.out.blocks.getJSONObject(3).getString("text"))
        assertEquals("A", copy.body("owner", false).getString("session_id"))
        assertFalse(copy.body("owner", false).has("parent_id"))
        assertFalse(copy.body("owner", false).has("edit"))
        assertThrows(IllegalStateException::class.java) { copy.body("other", false) }
        assertThrows(IllegalStateException::class.java) { Delivery.read(saved, "other") { error("wrong owner") } }
    }

    @Test fun legacyParentAndRootDoNotImplyEditButToolResultsKeepTheirParent() {
        val row = entry()
        fun legacy() = row.json { error("no attachments") }.apply { remove("edit") }
        for (saved in listOf(legacy().put("parent", 3787), legacy().put("root", true).put("parent", JSONObject.NULL))) {
            val restored = Delivery.read(saved, "owner") { error("no attachments") }
            assertNull(restored.out.parent); assertFalse(restored.out.root); assertFalse(restored.out.edit)
            val body = restored.body("owner", false)
            assertFalse(body.has("parent_id")); assertFalse(body.has("edit"))
            assertEquals(row.out.cid, body.getString("client_msg_id"))
            assertEquals("A", body.getString("session_id"))
        }
        val tool = legacy().put("parent", 3825).put("results", JSONArray().put(toolAnswer("x", "完成", false)))
        val body = Delivery.read(tool, "owner") { error("no attachments") }.body("owner", false)
        assertEquals(3825L, body.getLong("parent_id")); assertFalse(body.has("edit"))
        assertEquals("x", body.getJSONArray("tool_results").getJSONObject(0).getString("tool_use_id"))
    }

    @Test fun newSessionDependentWaitsForItsOwnReceipt() {
        val first = entry().copy(session = null, out = Outbound(text("甲"), null), sealed = true)
        val second = entry().copy(session = null, after = first.out.cid)
        val rows = listOf(first, second)
        assertThrows(IllegalStateException::class.java) { second.body("owner", false) }
        assertSame(rows, rows.ack("foreign", "B", 10))
        assertThrows(IllegalArgumentException::class.java) { rows.ack(first.out.cid, "B", 0) }
        val remaining = rows.ack(first.out.cid, "B", 3787).single()
        assertEquals(second.out.cid, remaining.out.cid)
        assertEquals("B", remaining.session)
        assertNull(remaining.after); assertNull(remaining.out.parent); assertFalse(remaining.out.root)
        assertFalse(remaining.body("owner", false).has("parent_id"))
        assertThrows(IllegalArgumentException::class.java) { listOf(remaining).ack(second.out.cid, "A", 19) }
        assertTrue(listOf(remaining).ack(second.out.cid, "B", 19).isEmpty())
    }

    @Test fun givingUpReturnsTheTextToTheInputAndKeepsUnrelatedMessages() {
        val first = entry().copy(out = Outbound(
            composeContent("没发出去的话", listOf(jpegAttachment("图", "aGVsbG8="))), 15), sealed = true)
        val dependent = entry().copy(session = null, out = Outbound(text("跟着的话"), null), after = first.out.cid)
        val other = entry().copy(out = Outbound(text("另一句"), 15))
        val gone = listOf(first, dependent, other).abandon(first.out.cid)
        assertEquals(listOf(other), gone.remaining)
        assertEquals("没发出去的话\n\n跟着的话", gone.text)
        assertTrue(gone.images)
        val untouched = listOf(other).abandon("foreign")
        assertEquals(listOf(other), untouched.remaining)
        assertEquals("", untouched.text)
        assertFalse(untouched.images)
        val regenerate = first.copy(out = Outbound(JSONArray(), 15, regenerate = true, cid = first.out.cid))
        val nothing = listOf(regenerate).abandon(first.out.cid)
        assertEquals("", nothing.text)
        assertFalse(nothing.images)
        assertTrue(nothing.remaining.isEmpty())
    }

    @Test fun backgroundWaitAndLoginIsolation() {
        assertTrue(needsHold(false, false, true, true))
        assertFalse(needsHold(true, false, true, true))
        assertFalse(needsHold(false, false, false, true))
        fun owner(base: String, token: String) = KittyApi(base, token) { error("offline") }.ownerKey()
        assertEquals(owner("a", "one"), owner("a", "one"))
        assertNotEquals(owner("a", "one"), owner("a", "two"))
        assertNotEquals(owner("a", "one"), owner("b", "one"))
    }
}
