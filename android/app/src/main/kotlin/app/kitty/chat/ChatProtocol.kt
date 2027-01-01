package app.kitty.chat

import app.kitty.band.tool.bandDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

internal fun serverAddress(raw: String): String {
    val value = raw.trim().trimEnd('/')
    val uri = runCatching { URI(value) }.getOrNull()
    require(uri != null && uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
        uri.rawUserInfo == null && uri.rawFragment == null && uri.rawQuery == null &&
        (uri.port == -1 || uri.port in 1..65535) && uri.normalize() == uri &&
        uri.path.none { it == '\\' || it.isISOControl() } &&
        uri.path.split('/').none { it == "." || it == ".." }) {
        "请填写完整的 HTTPS 服务器地址，不含账号、参数或片段"
    }
    return value
}

internal suspend fun verifyRestoredLogin(client: KittyApi) {
    when (client.request("/api/me").opt("ok")) {
        true -> return
        false -> throw ApiError(401, "登录已过期")
        else -> throw java.io.IOException("未能确认登录状态")
    }
}

internal fun JSONArray.rows() = List(length()) { getJSONObject(it) }
internal fun chatText(value: String) = JSONObject().put("type", "text").put("text", value)
internal fun localMessage(role: String, blocks: JSONArray, id: Long? = null) = JSONObject()
    .put("role", role).put("content", blocks).put("id", id).put("live", true)
    .put("created_at", System.currentTimeMillis())

internal data class Outbound(
    val blocks: JSONArray, val parent: Long?, val root: Boolean = false,
    val regenerate: Boolean = false, val cid: String = UUID.randomUUID().toString(),
    val results: JSONArray? = null, val edit: Boolean = false
) {
    val hasToolResults: Boolean get() = (results?.length() ?: 0) > 0

    fun body(session: String?, allow: Boolean): JSONObject = JSONObject().apply {
        put("client", "web")
        put("session_id", session)
        if (allow) put("tools", JSONArray(CLIENT_TOOLS.map { it() }))
        if (regenerate) {
            put("parent_id", requireNotNull(parent))
            put("regenerate", true)
        } else {
            require(blocks.length() > 0 || hasToolResults)
            put("client_msg_id", cid)
            if (blocks.length() > 0) put("content", blocks)
            // 普通消息由服务端接到发送时的叶子，不能沿用入队时的父节点。
            if (hasToolResults) {
                put("parent_id", requireNotNull(parent))
                put("tool_results", results)
            } else if (edit) {
                put("edit", true)
                put("parent_id", parent ?: JSONObject.NULL)
            }
        }
    }
    fun display(): JSONArray = JSONArray().also { array ->
        results?.rows()?.forEach { r -> array.put(JSONObject().put("type", "tool_result")
            .put("tool_use_id", r.getString("tool_use_id")).put("content", r.get("content"))
            .put("is_error", r.optBoolean("is_error"))) }
        blocks.rows().forEach { array.put(it) }
    }
}

/** 在手机上执行的工具：发请求时把定义报给服务器，服务器按名字把调用交回来。 */
internal val CLIENT_TOOLS: List<() -> JSONObject> = listOf(::shellDefinition, ::bandDefinition, ::alarmDefinition, ::vibrationDefinition)

/** 报给服务器的那些名字。只认这些，别的工具（服务器自己的）不在这里执行。 */
internal val CLIENT_TOOL_NAMES: Set<String> by lazy { CLIENT_TOOLS.map { it().getString("name") }.toSet() }

// Compare the actual login instances, not the server address or even the token string.
internal fun canUseClientTools(
    client: KittyApi, current: KittyApi?, authenticated: Boolean, stopped: Boolean
): Boolean = authenticated && !stopped && client === current

internal fun toolsForClient(frame: StreamFrame, names: Set<String> = CLIENT_TOOL_NAMES): List<JSONObject> {
    if (frame.duplicate || frame.stopReason != "tool_use") return emptyList()
    return frame.blocks.rows().drop(frame.roundStart).filter {
        it.streamString("type") == "tool_use" && it.streamString("name") in names &&
            !it.streamString("id").isNullOrBlank() && it.getString("id") !in frame.serverDone
    }.distinctBy { it.getString("id") }
}

/** A server-only round needs no POST. An interjection is a new user message, not an empty tool reply. */
internal fun followUp(frame: StreamFrame, pending: List<JSONArray>, results: JSONArray): Outbound? {
    if (frame.duplicate || (pending.isEmpty() && results.length() == 0)) return null
    val replies = results.takeIf { it.length() > 0 }
    return Outbound(mergeBlocks(pending), replies?.let { checkNotNull(frame.latestParent) }, results = replies)
}

internal fun stoppedToolRecord(
    session: String, frame: StreamFrame, tools: List<JSONObject>, results: JSONArray
): JSONObject {
    val answered = results.rows().mapNotNull { it.streamString("tool_use_id") }.toMutableSet()
    for (tool in tools) {
        val id = tool.getString("id")
        if (answered.add(id)) results.put(toolAnswer(id, "${AppConfig.current.userRef}停止了这一步", true))
    }
    return Outbound(JSONArray(), checkNotNull(frame.latestParent), results = results)
        .body(session, false).put("no_reply", true)
}

internal fun toolAnswer(id: String, content: String, error: Boolean) = JSONObject()
    .put("tool_use_id", id).put("content", JSONArray().put(chatText(content))).put("is_error", error)

internal fun nextFlush(lastSend: Long, lastEdit: Long, typing: Boolean): Long =
    minOf(lastSend + 120_000, maxOf(lastSend, lastEdit) + 5_000).let {
        if (typing) lastSend + 120_000 else it
    }

internal fun mergeBlocks(items: List<JSONArray>) = JSONArray().apply {
    items.forEach { part -> part.rows().forEach { put(it) } }
}

internal suspend fun streamWithRetry(
    regenerate: Boolean, received: () -> Boolean,
    pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    request: suspend () -> StreamFrame
): StreamFrame {
    val delays = longArrayOf(1500, 3000, 5000, 8000)
    var attempt = 0
    while (true) {
        try { return request() }
        catch (e: java.io.IOException) {
            if (received() || regenerate || attempt >= delays.size) throw e
            pause(delays[attempt++])
        }
    }
}

internal data class Conversation(val id: String, val title: String)
internal fun conversations(data: JSONObject) = data.getJSONArray("sessions").rows().map { row ->
    val id = row.getString("id")
    require(id.matches(Regex("[0-9a-f-]{36}")))
    Conversation(id, row.optString("title", "新对话"))
}
