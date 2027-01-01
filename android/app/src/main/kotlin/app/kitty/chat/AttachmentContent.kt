package app.kitty.chat

import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

data class Attachment(val name: String, val blocks: JSONArray, val size: Long? = null)

internal const val ATTACHMENT_IMAGES = 10
internal const val ATTACHMENT_CHARS = 200_000
internal const val ATTACHMENT_BYTES = 20 * 1024 * 1024
internal const val TOO_MANY_IMAGES = "一次最多带 10 张图"
internal const val CONTENT_TOO_LARGE = "消息和附件合计超过 20 MB，请分开发送"

internal val attachmentTextExt = Regex(
    """\.(txt|md|markdown|csv|tsv|json|jsonl|log|ya?ml|toml|ini|conf|cfg|env|xml|html?|css|scss|less|js|mjs|cjs|jsx|ts|tsx|vue|svelte|py|rb|php|java|kt|swift|go|rs|c|h|cpp|hpp|cc|cs|m|sh|bash|zsh|ps1|bat|sql|srt|vtt|lrc|tex|rtf|gradle|properties|dockerfile|gitignore)$""",
    RegexOption.IGNORE_CASE
)
internal val attachmentImageExt = Regex("""\.(png|jpe?g|gif|webp|bmp)$""", RegexOption.IGNORE_CASE)
private val textMime = Regex("json|xml|javascript|yaml|csv")

internal enum class AttachmentKind { IMAGE, ZIP, TEXT, UNSUPPORTED }

internal fun attachmentKind(name: String, mime: String): AttachmentKind = when {
    mime.startsWith("image/") || attachmentImageExt.containsMatchIn(name) -> AttachmentKind.IMAGE
    name.endsWith(".zip", true) || "zip" in mime -> AttachmentKind.ZIP
    mime.startsWith("text/") || attachmentTextExt.containsMatchIn(name) || textMime.containsMatchIn(mime) -> AttachmentKind.TEXT
    else -> AttachmentKind.UNSUPPORTED
}

private fun textBlock(text: String) = JSONObject().put("type", "text").put("text", text)

internal fun fileAttachment(name: String, size: Long?, body: String) =
    Attachment(name, JSONArray().put(textBlock("【文件：$name】\n$body")), size)

internal fun jpegAttachment(name: String, base64: String): Attachment {
    val source = JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", base64)
    return Attachment(name, JSONArray().put(JSONObject().put("type", "image").put("source", source)))
}

internal fun readTextAttachment(name: String, size: Long?, input: InputStream): Attachment {
    // 只保留前 20 万个 UTF-16 单元，但与 File.text() 一样检查整个文件的 NUL。
    val text = StringBuilder()
    val buf = CharArray(8192)
    var first = true
    var cut = false
    input.reader(Charsets.UTF_8).use { reader ->
        while (true) {
            val n = reader.read(buf)
            if (n < 0) break
            val start = if (first && n > 0 && buf[0] == '\uFEFF') 1 else 0
            first = false
            for (i in start until n) require(buf[i] != '\u0000') { "看起来不是文字文件" }
            val keep = minOf(n - start, ATTACHMENT_CHARS - text.length)
            text.append(buf, start, keep)
            if (keep < n - start) cut = true
        }
    }
    val note = if (cut) "\n（文件太长，只带了前 $ATTACHMENT_CHARS 个字）" else ""
    return fileAttachment(name, size, "```\n$text\n```$note")
}

internal fun Attachment.imageCount() = (0 until blocks.length()).count {
    blocks.optJSONObject(it)?.optString("type") == "image"
}

// 10-sync.js / flushBatch：每句先展开附件，再追加未去掉首尾空白的正文。
fun composeContent(text: String, items: List<Attachment>): JSONArray {
    val result = JSONArray()
    var images = 0
    var bytes = 2L // []，请求中其余字段由网络层检查
    fun append(block: JSONObject) {
        when (block.opt("type")) {
            "text" -> {
                val value = block.opt("text") as? String
                require(!value.isNullOrBlank()) { "文字内容不能为空" }
                require(value.length <= ATTACHMENT_BYTES) { CONTENT_TOO_LARGE }
            }
            "image" -> {
                require(++images <= ATTACHMENT_IMAGES) { TOO_MANY_IMAGES }
                val source = block.optJSONObject("source")
                require(source?.opt("type") == "base64" &&
                    source.optString("media_type").startsWith("image/") &&
                    !(source.opt("data") as? String).isNullOrBlank()) { "图片内容无效" }
            }
            else -> throw IllegalArgumentException("不支持的附件内容")
        }
        bytes += block.toString().toByteArray(Charsets.UTF_8).size + if (result.length() > 0) 1 else 0
        require(bytes <= ATTACHMENT_BYTES) { CONTENT_TOO_LARGE }
        result.put(block)
    }
    for (item in items) {
        require(item.blocks.length() > 0) { "附件内容为空" }
        for (i in 0 until item.blocks.length()) {
            append(item.blocks.optJSONObject(i) ?: throw IllegalArgumentException("附件格式无效"))
        }
    }
    if (text.isNotBlank()) append(textBlock(text))
    require(result.length() > 0) { "没有要发送的内容" }
    return result
}
