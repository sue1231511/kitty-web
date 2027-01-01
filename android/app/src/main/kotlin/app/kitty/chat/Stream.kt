package app.kitty.chat

import java.io.BufferedReader
import java.io.EOFException
import java.io.IOException
import java.util.Collections
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One request's display history. Only blocks at or after roundStart belong to the current round. */
class StreamFrame(
    val sessionId: String? = null,
    val userId: Long? = null,
    val savedId: Long? = null,
    blocks: JSONArray = JSONArray(),
    val stopReason: String? = null,
    serverDone: Set<String> = emptySet(),
    val duplicate: Boolean = false,
    val roundStart: Int = 0,
    val toolId: Long? = null,
    val roundParent: Long? = userId,
    val retracted: Boolean = false,
    val deliveryState: String? = null
) {
    // Tool results are separate user nodes. Never display their id on an assistant bubble.
    val latestParent: Long? get() = toolId ?: savedId ?: userId

    // org.json containers are mutable. Neither the producer nor a renderer owns this copy.
    private val snapshot = copyArray(blocks)
    val blocks: JSONArray get() = copyArray(snapshot)
    val serverDone: Set<String> = Collections.unmodifiableSet(LinkedHashSet(serverDone))
}

private fun copyArray(source: JSONArray) = JSONArray().apply {
    for (i in 0 until source.length()) put(copyValue(source.get(i)))
}

private fun copyValue(value: Any): Any = when (value) {
    is JSONArray -> copyArray(value)
    is JSONObject -> JSONObject().apply {
        for (key in value.keys()) put(key, copyValue(value.get(key)))
    }
    else -> value
}

internal fun JSONObject.streamString(key: String): String? =
    (opt(key) as? String)?.takeIf { it.isNotEmpty() }

internal fun JSONObject.messageId(key: String): Long? = opt(key)?.toString()?.toLongOrNull()

internal fun duplicateFrame(data: JSONObject): StreamFrame {
    if (!data.optBoolean("duplicate")) throw IOException("聊天接口没有返回事件流或重复消息确认")
    return StreamFrame(data.streamString("session_id"), data.messageId("user_message_id"), duplicate = true,
        deliveryState = data.streamString("state"))
}

/** Decode complete SSE records, not TCP chunks. A message_stop is NOT the end of /api/chat. */
internal suspend fun readChatStream(
    reader: BufferedReader,
    onLine: () -> Unit = {},
    onFrame: suspend (StreamFrame) -> Unit
): StreamFrame {
    val state = ChatStreamState()
    var last: StreamFrame? = null
    readEvents(reader, onLine) { name, data ->
        val event = try { JSONObject(data) } catch (_: JSONException) { null }
        if (event == null && (name.startsWith("kitty_") || name == "error")) throw IOException("聊天事件格式无效")
        if (event != null && state.accept(name, event)) {
            val frame = state.frame()
            onFrame(frame)
            last = frame
        }
    }
    state.checkFinished()
    return last ?: throw EOFException("没有收到聊天数据")
}

/**
 * 逐条交出完整的 SSE 记录（事件名和拼好的 data），不按网络块切。`: ping`、id、retry 和不认识的行一律忽略。
 * onLine 每读到一行调一次，包括心跳：调用方据此知道连接还活着。
 */
internal suspend fun readEvents(
    reader: BufferedReader,
    onLine: () -> Unit = {},
    onEvent: suspend (String, String) -> Unit
) {
    var first = true
    var name = ""
    val data = StringBuilder()
    while (true) {
        currentCoroutineContext().ensureActive()
        val raw = reader.readLine()
        onLine()
        val line = if (first) raw?.removePrefix("\uFEFF") else raw
        first = false
        if (line.isNullOrEmpty()) {
            if (data.isNotEmpty()) onEvent(name, data.toString())
            if (line == null) break
            name = ""
            data.setLength(0)
        } else if (line.startsWith("event:")) {
            name = line.substring(6).trim()
        } else if (line.startsWith("data:")) {
            if (data.isNotEmpty()) data.append('\n')
            data.append(line.substring(5).removePrefix(" "))
            if (data.length > 20 * 1024 * 1024) throw IOException("聊天事件过大")
        }
    }
}

/** 服务器推送断了以后过多久再连：半秒起、每次翻倍、最长五秒。 */
internal fun eventsDelay(retries: Int): Long = minOf(5_000L, 500L shl retries.coerceIn(0, 4))

/** 兜底轮询的间隔：推送连着时 15 秒，没连上时照旧（另一边在写 0.8 秒，平时 3 秒）。 */
internal fun pollDelay(eventsUp: Boolean, remote: Boolean): Long = when {
    eventsUp -> 15_000
    remote -> 800
    else -> 3_000
}

/**
 * 本机这根流该不该悄悄掐掉：服务器说这一轮早写完了（不在回复、记录也变了），它却四秒一点动静没有，
 * 说明已经卡死。只有在真正读着流的时候才算，本机跑工具的那段空档不算。
 */
internal fun streamStalled(streaming: Boolean, stopped: Boolean, gone: Boolean, serverStreaming: Boolean,
                           sigChanged: Boolean, idleMs: Long): Boolean =
    streaming && !stopped && !gone && !serverStreaming && sigChanged && idleMs > 4_000

/** 回到前台时，本机的流已经这么久没动静也当它断了。 */
internal const val RESUME_STALL_MS = 20_000L

/** 合并等待、等待回执和回复期间都要托住后台连接。 */
internal fun needsHold(inForeground: Boolean, replying: Boolean, authenticated: Boolean, queued: Boolean = false) =
    (replying || queued) && !inForeground && authenticated

private class ChatStreamState {
    private var sessionId: String? = null
    private var userId: Long? = null
    private var roundParent: Long? = null
    private var retracted = false
    private var savedId: Long? = null
    private var stopReason: String? = null
    private var error: String? = null
    private var toolId: Long? = null
    private var needsToolReceipt = false
    private val history = mutableListOf<JSONObject>()
    private val current = sortedMapOf<Int, JSONObject>()
    private val results = mutableListOf<JSONObject>()
    private val inputs = mutableMapOf<Int, StringBuilder>()
    private val done = linkedSetOf<String>()
    private val roundDone = linkedSetOf<String>()

    fun frame(): StreamFrame {
        val blocks = JSONArray()
        for (b in history) blocks.put(b)
        for (b in current.values) blocks.put(b)
        for (b in results) blocks.put(b)
        return StreamFrame(sessionId, userId, savedId, blocks, stopReason, done + roundDone,
            roundStart = history.size, toolId = toolId, roundParent = roundParent, retracted = retracted)
    }

    fun checkFinished() {
        error?.let { throw ApiError(502, it, sessionId, userId) }
        // A previous round's save or an upstream message_stop is not a persistence receipt.
        if (savedId == null || (needsToolReceipt && toolId == null) ||
            (stopReason == "tool_use" && inputs.keys.any { current[it]?.streamString("name") in CLIENT_TOOL_NAMES })) {
            throw EOFException("聊天连接中断，请同步会话")
        }
    }

    // Return true only when there is something new for the UI.
    fun accept(name: String, event: JSONObject): Boolean {
        val kind = if (name.startsWith("kitty_") || name == "error") name else event.streamString("type") ?: name
        val index = event.optInt("index", -1)
        retracted = kind == "kitty_retract"
        when (kind) {
            "kitty_meta" -> {
                sessionId = event.streamString("session_id")
                userId = event.messageId("user_message_id")
                roundParent = event.messageId("parent_id") ?: userId
            }
            "kitty_saved" -> {
                savedId = event.messageId("message_id")?.takeIf { it > 0 }
                stopReason = event.streamString("stop_reason") ?: stopReason
                toolId = null
                needsToolReceipt = event.optBoolean("server_tools") && stopReason == "tool_use"
            }
            "kitty_tool_result" -> {
                val id = event.streamString("tool_use_id") ?: return false
                roundDone.add(id)
                results.add(event.put("type", "tool_result"))
            }
            "kitty_media" -> {
                val media = event.optJSONObject("block") ?: return false
                if (media.streamString("type") == "tool_use") return false
                results.add(media)
            }
            "kitty_tool_saved" -> {
                // May be the final receipt (e.g. send_sticker), or followed by another round.
                needsToolReceipt = true
                toolId = event.messageId("message_id")?.takeIf { it > 0 && savedId != null }
            }
            "kitty_round", "kitty_retract" -> {
                // The web UI keeps earlier DOM nodes on round, removes only this attempt on retract.
                if (kind == "kitty_round") {
                    checkFinished()
                    roundParent = toolId
                    history.addAll(current.values)
                    history.addAll(results)
                    done.addAll(roundDone)
                }
                current.clear()
                inputs.clear()
                results.clear()
                roundDone.clear()
                savedId = null
                stopReason = null
                toolId = null
                needsToolReceipt = false
                error = null
            }
            "content_block_start" -> {
                if (index < 0) return false
                val block = event.optJSONObject("content_block") ?: return false
                current[index] = block
                inputs.remove(index)
                when (block.streamString("type")) {
                    "text" -> block.put("text", block.streamString("text").orEmpty())
                    "thinking" -> block.put("thinking", block.streamString("thinking").orEmpty())
                    "tool_use" -> {
                        inputs[index] = StringBuilder()
                        if (block.optJSONObject("input") == null) block.put("input", JSONObject())
                    }
                }
            }
            "content_block_delta" -> {
                val block = current[index] ?: return false
                val delta = event.optJSONObject("delta") ?: return false
                val key = when (delta.streamString("type")) {
                    "text_delta" -> "text"
                    "thinking_delta" -> "thinking"
                    "signature_delta" -> "signature"
                    "input_json_delta" -> {
                        inputs[index]?.append(delta.streamString("partial_json").orEmpty())
                        return false
                    }
                    else -> return false
                }
                block.put(key, block.streamString(key).orEmpty() + delta.streamString(key).orEmpty())
            }
            "content_block_stop" -> {
                val json = inputs.remove(index) ?: return false
                if (json.isNotEmpty()) {
                    val input = try { JSONObject(json.toString()) } catch (_: JSONException) { JSONObject() }
                    current[index]?.put("input", input)
                }
            }
            "message_delta" -> stopReason = event.optJSONObject("delta")?.streamString("stop_reason")
                ?: return false
            "error" -> {
                // The server can retract an image rejection and retry in this same stream.
                error = event.optJSONObject("error")?.streamString("message")
                    ?: event.streamString("error") ?: "上游出错"
                return false
            }
            else -> return false
        }
        return true
    }
}
