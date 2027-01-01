package app.kitty.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThreadPagingTest {
    private fun message(id: Int?, text: String, role: String = "assistant") = JSONObject()
        .put("role", role).put("id", id).put("content", text).put("live", id == null)

    @Test fun initialLayoutAndProgrammaticScrollDoNotRequestHistory() {
        val gesture = OlderGesture()
        assertFalse(gesture.scroll(false, true, true, true))
        gesture.begin(false)
        assertFalse(gesture.scroll(true, false, true, true))
        assertFalse(gesture.scroll(false, true, true, true))
    }

    @Test fun dragAndItsFlingCanOnlyLoadOnePageEvenAfterFastCompletion() {
        val gesture = OlderGesture()
        gesture.begin(false)
        assertFalse(gesture.scroll(true, true, false, true))
        assertTrue(gesture.scroll(false, true, true, true))
        assertFalse(gesture.scroll(false, true, true, true))
        assertFalse(gesture.scroll(true, true, true, true))
        gesture.begin(false)
        assertTrue(gesture.scroll(true, true, true, true))
    }

    @Test fun loadingOrUnavailablePageRequiresANewGesture() {
        val gesture = OlderGesture()
        gesture.begin(true)
        assertFalse(gesture.scroll(true, true, true, true))
        gesture.begin(false)
        assertFalse(gesture.scroll(true, true, true, false))
        assertFalse(gesture.scroll(true, true, true, true))
        gesture.begin(false)
        assertTrue(gesture.scroll(true, true, true, true))
    }

    @Test fun prependAcrossAssistantTurnKeepsKeysAndCompensatesForHeaderAndGap() {
        val recent = listOf(message(101, "甲\n\n乙"), message(102, "丙"))
        val old = ThreadWindow(threadRows(messageTurns(recent), false), true)
        val previous = (1..100).map { message(it, "旧消息") }
        val full = ThreadWindow(threadRows(messageTurns(previous + recent), false), false)
        assertEquals(old.rows.map { it.key }, full.rows.takeLast(old.rows.size).map { it.key })
        assertEquals(old.rows.size + 1, old.end)
        assertEquals(full.rows.size, full.end)
        val anchor = ThreadAnchor(old.rows.first().key, -38)
        assertEquals(ThreadPosition(100, -34), full.locate(anchor) { 4 })
        assertEquals(ThreadPosition(101, 21), full.locate(ThreadAnchor(old.rows[1].key, 17)) { 4 })
        assertNull(old.locate(ThreadAnchor(full.rows.first().key, 0)) { 0 })
    }

    @Test fun prependAcrossUserGroupKeepsAnchorAndOneActionRowForTheLastMessage() {
        val recent = listOf(message(2, "乙", "user"), message(3, "丙", "user"))
        val old = ThreadWindow(threadRows(messageTurns(recent), false), true)
        val full = ThreadWindow(threadRows(messageTurns(listOf(message(1, "甲", "user")) + recent), false), false)
        assertEquals(listOf("bubble:1:0", "bubble:2:0", "bubble:3:0", "actions:3"), full.rows.map { it.key })
        assertEquals(old.rows.map { it.key }, full.rows.drop(1).map { it.key })
        assertEquals(ThreadPosition(1, 11), full.locate(ThreadAnchor(old.rows.first().key, 7)) { 4 })
        val turn = full.rows.last().turn!!
        assertSame(recent.last(), turn.actionTarget())
        assertEquals("甲\n\n乙\n\n丙", turn.copyText())
    }

    @Test fun pendingUsersKeepDistinctKeysWhenJoiningASavedUserMessage() {
        val pending = listOf(message(null, "乙", "user"), message(null, "丙", "user"))
        val old = threadRows(messageTurns(pending), true)
        val saved = message(1, "甲", "user")
        val full = threadRows(messageTurns(listOf(saved) + pending), true)
        assertEquals(old.map { it.key }, full.drop(1).map { it.key })
        assertEquals(full.size, full.map { it.key }.distinct().size)
        assertTrue(full.last().dots)
        val turn = full.single { it.bubble < 0 && !it.dots }.turn!!
        assertTrue(turn.actionTarget().isNull("id"))
        assertSame(saved, turn.actionTarget(turn.bubbles.first()))
        assertSame(pending.first(), turn.actionTarget(turn.bubbles[1]))
    }

    @Test fun pendingAndLiveTailKeepTheirKeysWithoutMovingTypingIndicator() {
        val recent = listOf(message(4, "问", "user"), message(null, "回复"),
            message(null, "待发一", "user"), message(null, "待发二", "user"))
        val old = threadRows(messageTurns(recent), true)
        val full = threadRows(messageTurns(listOf(message(3, "前文")) + recent), true)
        assertEquals(old.map { it.key }, full.takeLast(old.size).map { it.key })
        assertEquals(full.size, full.map { it.key }.distinct().size)
        assertFalse(full.any { it.dots })
        val waiting = threadRows(messageTurns(recent.take(1)), true)
        assertTrue(waiting.last().dots)
        assertEquals(1, waiting.count { it.dots })
    }

    @Test fun shortPagePrependPreservesReadingButAckAndJumpKeepFollowing() {
        val recent = ThreadWindow(threadRows(messageTurns(listOf(message(2, "最近"))), false), true)
        val expanded = ThreadWindow(threadRows(messageTurns(listOf(message(1, "之前"), message(2, "最近"))), false), false)
        assertTrue(expanded.needsAnchor(recent, following = true, canScrollBackward = false))
        assertTrue(expanded.needsAnchor(recent, following = false, canScrollBackward = true))
        assertFalse(expanded.needsAnchor(recent, following = true, canScrollBackward = true))
        val pending = ThreadWindow(threadRows(messageTurns(listOf(message(null, "待发", "user"))), false), false)
        val ack = ThreadWindow(threadRows(messageTurns(listOf(message(1, "待发", "user"))), true), false)
        assertFalse(ack.needsAnchor(pending, following = true, canScrollBackward = false))
    }

    @Test fun adjacentToolsMergeWithoutLosingBoundaryKey() {
        fun tool(id: Int) = message(id, "").put("content", JSONArray().put(JSONObject()
            .put("type", "tool_use").put("id", "use-$id").put("name", "run_shell")))
        val recent = listOf(tool(2), message(3, "文字"))
        val old = threadRows(messageTurns(recent), false)
        val full = threadRows(messageTurns(listOf(tool(1)) + recent), false)
        assertEquals(old.map { it.key }, full.map { it.key })
    }
}
