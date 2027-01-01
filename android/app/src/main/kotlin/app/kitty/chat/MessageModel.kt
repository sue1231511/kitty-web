package app.kitty.chat

import org.json.JSONArray
import org.json.JSONObject

private val quoted = Regex("^> 引用：([^\\n「]{1,12})说「([^\\n]*)」(?:\\n\\n|\\n|$)")
private val fileHeader = Regex("^【文件：(.+?)】\\r?\\n")
private const val SELECTED = "_kittySelectedBubble"
// 有独立气泡或填密钥卡的调用不重复显示为步骤。
private val hiddenTools = setOf("draw_image", "send_sticker", "vault_request")

internal fun JSONArray.messageObjects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject.msgString(key: String): String = if (isNull(key)) "" else optString(key).orEmpty()
private fun JSONObject.blocks(): List<JSONObject> = when (val raw = opt("content")) {
    is JSONArray -> raw.messageObjects()
    is String -> listOf(JSONObject().put("type", "text").put("text", raw))
    else -> emptyList()
}
private fun JSONObject.visibleText() = msgString("type") == "text" && !optBoolean("ctx") && msgString("text").isNotEmpty()
private fun JSONObject.plainMessage() = blocks().filter { it.visibleText() }.joinToString("\n\n") { it.msgString("text") }

/** Keep the actual old prefix when editing, including old one-newline quotes. */
fun existingQuotePrefix(message: JSONObject): String = quoted.find(message.plainMessage())?.value.orEmpty()
fun editableText(message: JSONObject): String = message.plainMessage().replaceFirst(quoted, "")

internal sealed interface MessagePiece {
    data class Text(val body: String, val citation: String? = null) : MessagePiece
    data class File(val name: String) : MessagePiece
    data class Picture(val block: JSONObject) : MessagePiece
    data class Call(val call: JSONObject) : MessagePiece
    data class Tools(val steps: List<MessageStep>) : MessagePiece
    data class Secret(val request: SecretRequest) : MessagePiece
}

internal data class SecretRequest(
    val name: String, val label: String, val note: String, val at: Long,
    val domain: String = "", val requestId: String? = null
) {
    val title get() = label.ifBlank { name }
}

internal fun secretRequest(block: JSONObject): SecretRequest? {
    val name = block.streamString("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val id = block.secretRequestId()
    val domain = vaultDomain(block.streamString("domain").orEmpty())
    // 只有旧卡可以没有域名；损坏的新卡不能退回无 request_id 的普通存储。
    if ((block.has("request_id") || block.has("domain")) && (id == null || domain == null)) return null
    return SecretRequest(name, block.streamString("label").orEmpty().trim(), block.streamString("note").orEmpty().trim(),
        block.optLong("at"), domain.orEmpty(), id)
}

/** 只有旧卡按名字、绑定域名和更新时间判断；新卡单独查服务端状态。 */
internal fun secretStored(vault: List<VaultKey>, request: SecretRequest): Boolean = vault.any {
    request.requestId == null && it.name == request.name && it.domain.isNotEmpty() &&
        (request.domain.isEmpty() || request.domain == it.domain) && (request.at <= 0 || it.updatedAt >= request.at)
}

internal data class MessageStep(val use: JSONObject, val result: JSONObject?, val live: Boolean) {
    val name get() = use.msgString("name")
    val failed get() = result?.optBoolean("is_error") == true || use.optBoolean("is_error") || use.msgString("status") == "error"
    val pending get() = live && result == null && !failed && use.msgString("status") !in setOf("done", "success")
}

internal fun MessagePiece.bubbleText(): String = when (this) {
    is MessagePiece.Text -> visibleMarkdown(body)
    is MessagePiece.File -> "[文件：$name]"
    is MessagePiece.Picture -> when (block.msgString("type")) {
        "sticker" -> "[表情包" + block.msgString("desc").let { if (it.isEmpty()) "" else "：$it" } + "]"
        "gen_image" -> {
            val title = block.msgString("title").let { if (it.isEmpty()) "" else "《$it》" }
            val desc = block.msgString("prompt").let { if (it.isEmpty()) "" else "：$it" }
            "[你画的图$title$desc]"
        }
        else -> "[图片]"
    }
    else -> ""
}

internal fun JSONObject.selectedBubble(piece: MessagePiece): JSONObject {
    // Keep original id/role/content for the host. Never write UI metadata into the history.
    val copy = JSONObject()
    keys().forEach { key -> copy.put(key, opt(key)) }
    return copy.put(SELECTED, piece.bubbleText())
}

/** A quote from the menu refers to exactly one bubble, not the whole assistant turn. */
fun quoteText(message: JSONObject): String {
    val shown = if (message.has(SELECTED)) message.msgString(SELECTED) else {
        message.blocks().asSequence().flatMap { pieces(it, message.msgString("role") == "user").asSequence() }
            .map { it.bubbleText() }.firstOrNull { it.isNotBlank() }.orEmpty()
    }
    val line = shown.replace(Regex("[\\s\\p{Z}]+"), " ").trim()
    if (line.isBlank()) return ""
    val short = if (line.length > 200) line.take(if (line[199].isHighSurrogate()) 199 else 200) + "…" else line
    val config = AppConfig.current
    val who = if (message.msgString("role") == "user") config.userName else config.assistantName
    return "> 引用：${who}说「$short」\n\n"
}

private fun textPiece(raw: String): MessagePiece.Text {
    val q = quoted.find(raw) ?: return MessagePiece.Text(raw)
    return MessagePiece.Text(raw.drop(q.value.length), "${q.groupValues[1]}：${q.groupValues[2]}")
}

private fun pieces(block: JSONObject, user: Boolean): List<MessagePiece> {
    return when (block.msgString("type")) {
        "text" -> {
            if (block.optBoolean("ctx")) return block.optJSONObject("call")?.let { listOf(MessagePiece.Call(it)) }.orEmpty()
            val raw = block.msgString("text")
            if (raw.isBlank()) return emptyList()
            if (!user) return splitMessageChunks(raw).map(::textPiece)
            val file = fileHeader.find(raw)
            if (file != null) return listOf(MessagePiece.File(file.groupValues[1]))
            listOf(textPiece(raw))
        }
        "image", "sticker", "gen_image" -> listOf(MessagePiece.Picture(block))
        // 密钥填写卡片只认助手消息里的，没有名字的块不画。
        "secret_req" -> if (user) emptyList() else listOfNotNull(secretRequest(block)?.let { MessagePiece.Secret(it) })
        else -> emptyList()
    }
}

internal data class MessageBubble(val source: JSONObject, val piece: MessagePiece)
internal data class MessageTurn(
    val key: String, val user: Boolean, val call: Boolean, val messages: List<JSONObject>, val bubbles: List<MessageBubble>,
    val callToolName: String
) {
    val first get() = messages.first()
    val timestamp get() = messages.last().optLong("created_at")
    // 用户组底栏操作最后一条，气泡菜单操作原消息；助手重新生成仍从轮次起点分支。
    fun actionTarget(bubble: MessageBubble? = null): JSONObject =
        if (user) bubble?.source ?: messages.last() else first
    fun copyText(): String = messages.filter { (it.msgString("role") == "user") == user }
        .flatMap { it.blocks() }.filter { it.visibleText() }
        .map { it.msgString("text").replaceFirst(quoted, "") }.filter { it.isNotEmpty() }.joinToString("\n\n")
}

/** A user tool_result isn't a new user turn. It completes an earlier use, even if text
 * or another use separates them. Resolve by id, not by the result's display position. */
internal fun messageTurns(
    messages: List<JSONObject>, previous: List<MessageTurn> = emptyList(),
    callToolName: String = AppConfig.current.callToolName
): List<MessageTurn> {
    val hiddenCall = callToolName.takeIf { it.isNotBlank() }
    val turns = mutableListOf<MessageTurn>()
    var offset = 0
    for (turn in previous.dropLast(1)) {
        // 工具过滤已经体现在缓存的气泡中，配置变化时不能复用旧前缀。
        if (turn.callToolName != callToolName) break
        if (turn.messages.indices.any { messages.getOrNull(offset + it) !== turn.messages[it] }) break
        turns += turn
        offset += turn.messages.size
    }
    // 重建交界处的轮次：切换版本可能接续上一组，下一条用户消息也可能带回工具结果。
    if (turns.isNotEmpty()) offset -= turns.removeAt(turns.lastIndex).messages.size
    val remaining = messages.drop(offset).map { it to it.blocks() }
    val results = mutableMapOf<String, JSONObject>()
    for ((_, blocks) in remaining) for (b in blocks) {
        if (b.msgString("type") == "tool_result" && b.msgString("tool_use_id").isNotEmpty()) results[b.msgString("tool_use_id")] = b
    }
    var user = false
    var call = false
    var group = mutableListOf<JSONObject>()
    var bubbles = mutableListOf<MessageBubble>()
    val steps = mutableListOf<MessageStep>()
    fun flushSteps() {
        if (steps.isEmpty()) return
        bubbles += MessageBubble(group.first(), MessagePiece.Tools(steps.toList()))
        steps.clear()
    }
    fun finish() {
        flushSteps()
        if (group.isNotEmpty()) {
            val first = group.first()
            val id = first.msgString("id").ifBlank { "local-${turns.size}" }
            turns += MessageTurn("${first.msgString("role")}:$id", user, call, group, bubbles, callToolName)
            group = mutableListOf()
            bubbles = mutableListOf()
        }
    }
    for ((m, blocks) in remaining) {
        val userText = m.msgString("role") == "user" && blocks.any { it.visibleText() || it.msgString("type") == "image" }
        val phone = blocks.firstOrNull { it.optBoolean("ctx") && it.optJSONObject("call") != null }?.optJSONObject("call")
        // 仅同侧的普通消息可续组。纯工具结果归助手，通话无论方向都独占一组。
        if (call || phone != null || user != userText) finish()
        user = if (phone != null) phone.msgString("dir") == "out" else userText
        call = phone != null
        group += m
        val assistant = m.msgString("role") == "assistant"
        for (block in blocks) {
            val type = block.msgString("type")
            // 单独的 tool_result 属于助手轮次，但消息角色仍然是 user，不能夹带可点击卡片。
            if (!assistant && type == "secret_req") continue
            if (type == "tool_use") {
                val name = block.msgString("name")
                if (name in hiddenTools || name == hiddenCall) continue
                steps += MessageStep(block, results[block.msgString("id")], m.optBoolean("live"))
            } else {
                for (piece in pieces(block, user)) {
                    flushSteps()
                    bubbles += MessageBubble(m, piece)
                }
            }
        }
    }
    finish()
    return turns
}

internal fun toolResultText(result: JSONObject?): String = when (val content = result?.opt("content")) {
    is JSONArray -> (0 until content.length()).mapNotNull { index ->
        when (val entry = content.opt(index)) {
            is String -> entry
            is JSONObject -> if (entry.msgString("type") == "text") entry.msgString("text") else null
            else -> null
        }
    }.joinToString("\n")
    is String -> content
    is JSONObject -> content.toString(2)
    else -> ""
}

