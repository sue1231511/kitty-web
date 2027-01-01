package app.kitty.chat

import org.json.JSONObject

// A fling belongs to the drag that started it. Neither measuring the list nor receiving
// a page can arm another request, even when the entire page fits on screen.
internal class OlderGesture {
    private var armed = false
    private var requested = false

    fun begin(loading: Boolean) {
        armed = false
        requested = loading
    }

    fun scroll(userInput: Boolean, towardOlder: Boolean, nearStart: Boolean, enabled: Boolean): Boolean {
        if (userInput) armed = towardOlder
        if (!armed || !towardOlder || !nearStart || requested) return false
        requested = true
        return enabled
    }
}

internal data class ThreadAnchor(val key: String, val offset: Int)
internal data class ThreadPosition(val index: Int, val offset: Int = 0)

internal class ThreadBookmark {
    var anchor: ThreadAnchor? = null
}

internal data class ThreadRow(val key: String, val turn: MessageTurn?, val bubble: Int = -1, val dots: Boolean = false)

internal class ThreadWindow(val rows: List<ThreadRow>, val header: Boolean) {
    val start = if (header) 1 else 0
    val end = start + rows.size

    fun needsAnchor(old: ThreadWindow, following: Boolean, canScrollBackward: Boolean): Boolean {
        // A short first page can be at both ends. Only a history insertion should
        // override its normal bottom-following behavior, not an ACK or live update.
        if (following && (canScrollBackward || !old.header)) return false
        return header != old.header || (old.header && old.rows.firstOrNull()?.key != rows.firstOrNull()?.key)
    }

    // Offset is relative to the bubble, not the spacing above it. The old first row
    // can acquire a turn gap (or become part of an earlier assistant turn).
    fun locate(anchor: ThreadAnchor?, gap: (Int) -> Int): ThreadPosition? {
        if (anchor == null) return null
        val index = rows.indexOfFirst { it.key == anchor.key }
        if (index < 0) return null
        return ThreadPosition(start + index, anchor.offset + gap(index))
    }
}

internal fun threadRows(turns: List<MessageTurn>, busy: Boolean) = buildList {
    val live = turns.lastOrNull { !it.user && !it.call && it.messages.any { m -> m.optBoolean("live") } }
        ?.takeIf { candidate -> turns.dropWhile { it !== candidate }.drop(1).all { turn ->
            turn.messages.all { it.optBoolean("live") && it.isNull("id") }
        } }
        ?: turns.lastOrNull()
    val lastPiece = live?.bubbles?.lastOrNull()?.piece
    val waiting = busy && (live == null || live.user || live.call || live.messages.none { it.optBoolean("live") } ||
        lastPiece == null || lastPiece is MessagePiece.Tools && lastPiece.steps.none { it.pending })
    // Locally queued user bubbles can follow the live assistant message.
    if (waiting && live == null) add(ThreadRow("typing", null, dots = true))
    // 追加历史时，同组的首条可能变化；待发气泡也要按各自的来源定位。
    val localIds = mutableMapOf<JSONObject, String>()
    fun sourceId(message: JSONObject) = message.msgString("id").ifBlank {
        localIds.getOrPut(message) { "local-${localIds.size}" }
    }
    val parts = mutableMapOf<String, Int>()
    for (turn in turns) {
        for ((index, bubble) in turn.bubbles.withIndex()) {
            val tool = (bubble.piece as? MessagePiece.Tools)?.steps?.lastOrNull()?.use?.msgString("id")
            val source = if (!tool.isNullOrBlank()) "tool:$tool" else "bubble:${sourceId(bubble.source)}"
            val part = parts[source] ?: 0
            parts[source] = part + 1
            val key = "$source:$part"
            add(ThreadRow(key, turn, index))
        }
        if (turn.bubbles.isNotEmpty() && !turn.call) {
            add(ThreadRow("actions:${sourceId(turn.messages.last())}", turn))
        }
        if (waiting && turn === live) add(ThreadRow("typing", turn.takeIf { !it.user && !it.call && it.first.optBoolean("live") }, dots = true))
    }
}

