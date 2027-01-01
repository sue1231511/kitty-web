package app.kitty.chat

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

// /api/sync 和事件只给在线台数；零台和还没拿到状态不同。
internal fun JSONObject.onlineComputerCount(): Int? =
    opt("devices_online")?.toString()?.toIntOrNull()?.takeIf { it >= 0 }

internal data class RemoteComputer(val name: String, val online: Boolean?)

/** 和网页一样，打开侧栏时才补设备名。两份快照不一致时，不猜是哪台在线。 */
internal suspend fun remoteComputers(onlineCount: Int?, get: suspend (String) -> JSONObject): List<RemoteComputer> {
    val data = try { get("/api/devices") }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { return emptyList() }
    val devices = data.optJSONArray("devices")?.messageObjects().orEmpty()
    val consistent = onlineCount == devices.count { it.opt("online") == true }
    return devices.mapNotNull { device ->
        val name = device.streamString("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val online = when {
            onlineCount == 0 -> false
            consistent -> device.opt("online") as? Boolean
            else -> null
        }
        RemoteComputer(name, online)
    }
}

internal const val PAGE_SIZE = 40
internal fun pageUrl(id: String) = "/api/sessions/$id/messages?limit=$PAGE_SIZE"

internal data class MessagePath(val rows: List<JSONObject>, val sig: String, val hasMore: Boolean = false) {
    constructor(data: JSONObject) : this(data.getJSONArray("messages").rows(), data.optString("sig"), data.optBoolean("has_more"))

    // Only extend the exact same branch. A changed leaf can still be a normal append.
    fun prepend(data: JSONObject): MessagePath? {
        val first = rows.firstOrNull() ?: return null
        if (data.optBoolean("reset")) return null
        val previous = MessagePath(data)
        if (previous.rows.isEmpty() || previous.rows.last().messageId("id") != first.messageId("parent_id")) return null
        if (!previous.rows.zipWithNext().all { (a, b) -> a.messageId("id") == b.messageId("parent_id") }) return null
        return copy(rows = previous.rows + rows, hasMore = previous.hasMore)
    }
}

// sig 的前半是整棵树的节点数，不是当前分支的长度；后半才是当前分支末条的 id。
private data class PathStamp(val count: Long, val leaf: Long)
private fun stamp(sig: String?): PathStamp? {
    val count = sig?.substringBefore(':', "")?.toLongOrNull() ?: return null
    val leaf = sig.substringAfter(':').toLongOrNull() ?: return null
    return if (count > 0 && leaf > 0) PathStamp(count, leaf) else null
}

internal fun canAppend(out: Outbound, path: List<JSONObject>): Boolean {
    if (out.edit || out.regenerate) return false
    val leaf = path.lastOrNull()?.messageId("id") ?: return false
    return !out.hasToolResults || out.parent == leaf
}

/** 只复用已落库的前缀。切分支或增量不连续时重新取末页。 */
internal suspend fun syncPath(
    id: String, path: List<JSONObject>, sig: String?, expected: String? = null, hasOlder: Boolean = false,
    get: suspend (String) -> JSONObject
): MessagePath {
    val url = pageUrl(id)
    suspend fun full() = MessagePath(get(url))
    val old = stamp(sig) ?: return full()
    if (path.lastOrNull()?.messageId("id") != old.leaf || old.count < path.size) return full()
    if (expected != null) {
        val hint = stamp(expected) ?: return full()
        if (hint.count <= old.count || hint.leaf <= old.leaf) return full()
    }
    // 服务端可能往末条工具调用里原地补图、表情或审批卡片，连这条一起刷新。
    val refreshLast = path.last().optJSONArray("content")?.messageObjects()?.any {
        it.optString("type") == "tool_use"
    } == true
    val prefix = if (refreshLast) path.dropLast(1) else path
    val after = prefix.lastOrNull()?.messageId("id")?.takeIf { it > 0 } ?: return full()
    val data = get("$url&after=$after")
    if (data.optBoolean("reset")) return full()
    val updated = stamp(data.optString("sig")) ?: return full()
    val added = data.optJSONArray("messages") ?: return full()
    val growth = added.length() - (path.size - prefix.size)
    if (growth < 0 || updated.count - old.count != growth.toLong()) return full()
    var parent = after
    val tail = ArrayList<JSONObject>(added.length())
    for (i in 0 until added.length()) {
        val row = added.optJSONObject(i) ?: return full()
        val next = row.messageId("id") ?: return full()
        if (next <= parent || row.messageId("parent_id") != parent) return full()
        if (i == 0 && refreshLast && next != old.leaf) return full()
        tail.add(row)
        parent = next
    }
    if (parent != updated.leaf) return full()
    return MessagePath(prefix + tail, data.getString("sig"), hasOlder)
}

/** 每个 /chat 请求独享。live 是本轮累计的纯文字，只作显示，不碰真实帧、回执或工具参数。 */
internal class LiveReply(private val display: (StreamFrame, JSONArray) -> Unit) {
    private var frame: StreamFrame? = null
    private var leaf: Long? = null
    private var text = ""

    fun push(session: JSONObject) {
        if (!session.optBoolean("streaming") || session.optBoolean("gone")) return
        val parent = session.messageId("leaf")?.takeIf { it > 0 } ?: return
        offer(parent, session.streamString("live") ?: return)
    }

    // 短回复可能在两次推送之间就存好了。只补直属于本轮的纯文字，工具仍由原流处理。
    suspend fun catchUp(session: JSONObject, fetch: suspend (Long) -> JSONObject) {
        val current = frame ?: return
        val parent = current.roundParent ?: return
        if (current.savedId != null || session.optBoolean("streaming") || session.optBoolean("gone")) return
        val end = session.messageId("leaf") ?: return
        if (end <= parent) return
        val data = fetch(parent)
        if (data.streamString("sig") != session.streamString("sig")) return
        val row = data.optJSONArray("messages")?.takeIf { it.length() == 1 }?.optJSONObject(0) ?: return
        if (row.messageId("id") != end || row.messageId("parent_id") != parent || row.optString("role") != "assistant") return
        val blocks = row.optJSONArray("content")?.messageObjects() ?: return
        if (blocks.any { it.optString("type") == "tool_use" }) return
        val saved = blocks.filter { it.optString("type") == "text" && !it.optBoolean("ctx") }
            .mapNotNull { it.streamString("text") }.joinToString("\n\n")
        if (saved.isNotBlank()) offer(parent, saved)
    }

    private fun offer(parent: Long, live: String) {
        val current = frame
        // 推送可能比 kitty_meta 先到。未收到本次请求的父节点回执前只暂存，不上屏。
        if (current != null && (current.savedId != null || current.roundParent != parent)) return
        if (parent == leaf && !live.startsWith(text)) return
        if (parent == leaf && live.length <= text.length) return
        leaf = parent
        text = live
        if (current != null) paint(current)
    }

    fun accept(next: StreamFrame) {
        if (next.retracted || next.savedId != null || next.roundParent != leaf) text = ""
        frame = next
        paint(next)
    }

    private fun paint(current: StreamFrame) {
        val blocks = current.blocks // StreamFrame 给的是副本
        if (text.isNotEmpty()) {
            val parts = blocks.rows().drop(current.roundStart).filter {
                it.optString("type") == "text" && !it.optBoolean("ctx") && !it.isNull("text")
            }
            val local = parts.map { it.getString("text") }.filter { it.isNotEmpty() }.joinToString("\n\n")
            if (!text.startsWith(local) || local.length >= text.length) text = ""
            else {
                val last = parts.lastOrNull()
                if (last != null && last === blocks.optJSONObject(blocks.length() - 1) && last.getString("text").isNotEmpty()) {
                    last.put("text", last.getString("text") + text.drop(local.length))
                } else blocks.put(chatText(text.drop(local.length)))
            }
        }
        display(current, blocks)
    }
}
