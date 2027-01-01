package app.kitty.chat

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class OutboxRestartTest {
    @Test fun restartKeepsExplicitEditsAndToolTurnsDistinctFromOrdinarySends() {
        val app = RuntimeEnvironment.getApplication()
        val key = KeyGenerator.getInstance("AES").generateKey()
        fun reopen() = Outbox(app, ChatVault(app, key), "turns")
        val plain = Outbound(JSONArray().put(chatText("新消息")), 3787)
        val turns = listOf(plain, plain.copy(cid = "edit", edit = true),
            plain.copy(cid = "root", parent = null, root = true, edit = true),
            plain.copy(cid = "tool", parent = 3825, results = JSONArray().put(toolAnswer("x", "完成", false))))
        reopen().save(turns.map { Delivery("turns", "s", it, 5000, sealed = true) })
        val rows = reopen().load()
        assertEquals(turns.map { it.cid }, rows.map { it.out.cid })
        assertEquals(listOf(false, true, true, false), rows.map { it.out.edit })
        assertNull(rows[0].out.parent); assertTrue(rows[2].out.root)
        val bodies = rows.map { it.body("turns", false) }
        assertTrue(bodies.all { it.getString("session_id") == "s" })
        assertFalse(bodies[0].has("parent_id")); assertFalse(bodies[0].has("edit"))
        assertTrue(bodies[1].getBoolean("edit")); assertEquals(3787L, bodies[1].getLong("parent_id"))
        assertTrue(bodies[2].getBoolean("edit")); assertTrue(bodies[2].has("parent_id")); assertTrue(bodies[2].isNull("parent_id"))
        assertFalse(bodies[3].has("edit")); assertEquals(3825L, bodies[3].getLong("parent_id"))
        assertEquals(1, bodies[3].getJSONArray("tool_results").length())
        reopen().save(emptyList())
    }

    @Test fun killDuringMergeThenRestartBeforeAndAfterAcknowledgement() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val key = KeyGenerator.getInstance("AES").generateKey()
        fun reopen() = Outbox(app, ChatVault(app, key), "localtest")
        val raw = Delivery("localtest", null, Outbound(JSONArray(), null), 0)
            .append(JSONArray().put(chatText("第一句")), 1000)
            .append(composeContent("第二句", listOf(fileAttachment("note.txt", 1, "x"))), 3000)
        reopen().save(listOf(raw))
        val row = reopen().load().single()
        assertEquals(8000L, row.due)
        assertFalse(row.attempted)
        assertEquals(raw.out.blocks.toString(), row.out.blocks.toString())
        val calls = mutableListOf<String>()
        val api = KittyApi("https://example.invalid", "mock") { url ->
            calls += url.path
            FakeApi(url, if (url.path == "/api/chat") "event: kitty_meta\ndata: {\"session_id\":\"s\",\"user_message_id\":5}\n\n" else
                """{"state":"completed","session_id":"s","user_message_id":5}""")
        }
        val sender = reopen()
        val queue = sender.load().map { it.copy(sealed = true, attempted = true) }
        sender.save(queue)
        try {
            sendOrResume(api, row, row.body(row.owner, false), false, {}) { ack ->
                sender.save(queue.received(row.out.cid, ack.sessionId!!, ack.userId!!))
            }
            fail("missing saved event")
        } catch (_: java.io.EOFException) { }
        val recovered = reopen().load().single()
        assertEquals(raw.out.cid, recovered.out.cid)
        assertEquals(5L, recovered.receivedId)
        assertEquals("s", recovered.session)
        val done = sendOrResume(api, recovered, recovered.body(row.owner, false), recovered.attempted, {}) {}
        assertEquals("completed", done.deliveryState)
        assertEquals(listOf("/api/chat", "/api/chat/status"), calls)
        reopen().save(emptyList())
        assertTrue(reopen().load().isEmpty())
    }
}
