package app.kitty.chat

private val rule = Regex("-{3,}|\\*{3,}|_{3,}")
private val quoteLine = Regex("> 引用：[^\\n「]{1,12}说「[^\\n]*」")
private val heading = Regex("(#{1,6})\\s+(.+)")
private val smallHeading = Regex("\\*\\*[^*\\n]{1,40}\\*\\*[:：]?")
private val listEntry = Regex("(?:([-*•·])\\s+|(\\d{1,3})(?:[.)]\\s+|[、）]\\s*))(.+)")
private val separator = Regex(":?-{2,}:?")
private val inlineMarker = Regex("`([^`\\n]+)`|\\*\\*([^*\\n]+)\\*\\*|（[^（）\\n]{1,300}）")
private fun String.newlines() = replace("\r\n", "\n").replace('\r', '\n')

/** Split assistant text only. A stream may end inside a fence or just after a heading. */
internal fun splitMessageChunks(text: String): List<String> {
    val out = mutableListOf<String>()
    var fenced = false
    val part = StringBuilder()
    fun flush() {
        val s = part.toString().trim()
        part.clear()
        if (s.isEmpty() || rule.matches(s)) return
        val prev = out.lastOrNull()
        if (prev != null && quoteLine.matches(prev)) {
            out[out.lastIndex] = "$prev\n$s"
        } else if (prev != null && (heading.matches(prev) || smallHeading.matches(prev) ||
                (listEntry.matches(s.substringBefore('\n')) && listEntry.matches(prev.substringAfterLast('\n').trim())))) {
            out[out.lastIndex] = "$prev\n\n$s"
        } else out += s
    }
    for (line in text.newlines().lineSequence()) {
        if (line.trimStart().startsWith("```")) fenced = !fenced
        if (!fenced && line.isBlank()) flush() else part.appendLine(line)
    }
    flush()
    return out
}

internal sealed interface MdBlock {
    data class Paragraph(val text: String, val heading: Int = 0) : MdBlock
    data class Entry(val marker: String, val text: String) : MdBlock
    data class Table(val rows: List<List<String>>, val header: Boolean) : MdBlock
    data class Code(val text: String) : MdBlock
    data object Rule : MdBlock
}

internal fun markdownBlocks(text: String): List<MdBlock> = buildList {
    text.newlines().split("```").forEachIndexed { index, segment ->
        if (index % 2 == 1) {
            add(MdBlock.Code(segment.substringAfter('\n').removeSuffix("\n")))
            return@forEachIndexed
        }
        val lines = segment.lines()
        var i = 0
        var order: Int? = null
        val paragraph = mutableListOf<String>()
        fun endParagraph() {
            if (paragraph.isNotEmpty()) {
                add(MdBlock.Paragraph(paragraph.joinToString("\n")))
                paragraph.clear()
            }
        }
        fun tableLine(s: String) = s.length > 2 && s.startsWith('|') && s.endsWith('|')
        while (i < lines.size) {
            val line = lines[i++].trim()
            val title = heading.matchEntire(line)
            val item = listEntry.matchEntire(line)
            if (line.isEmpty()) { endParagraph(); continue }
            if (item == null) order = null
            when {
                tableLine(line) -> {
                    endParagraph()
                    val rows = mutableListOf<List<String>>()
                    var header = false
                    i--
                    val start = i
                    while (i < lines.size && tableLine(lines[i].trim())) {
                        val row = lines[i].trim().drop(1).dropLast(1).split('|').map { it.trim() }
                        if (row.all(separator::matches)) {
                            if (i == start + 1) header = true
                        } else rows += row
                        i++
                    }
                    if (rows.isNotEmpty()) add(MdBlock.Table(rows, header))
                }
                title != null -> {
                    endParagraph()
                    add(MdBlock.Paragraph(title.groupValues[2].trimEnd('#').trimEnd(), title.groupValues[1].length))
                }
                smallHeading.matches(line) -> { endParagraph(); add(MdBlock.Paragraph(line, 4)) }
                rule.matches(line) -> { endParagraph(); add(MdBlock.Rule) }
                item != null -> {
                    endParagraph()
                    val number = item.groupValues[2].toIntOrNull()
                    order = if (number == null) null else order?.plus(1) ?: number.coerceAtLeast(1)
                    val body = buildString {
                        append(item.groupValues[3])
                        while (i < lines.size) {
                            val next = lines[i]
                            val trimmed = next.trim()
                            if (trimmed.isEmpty() || next.length - next.trimStart().length < 2 ||
                                listEntry.matches(trimmed) || heading.matches(trimmed) || tableLine(trimmed) ||
                                rule.matches(trimmed) || smallHeading.matches(trimmed)) break
                            append('\n').append(trimmed)
                            i++
                        }
                    }
                    add(MdBlock.Entry(order?.let { "$it." } ?: "•", body))
                }
                else -> paragraph += line
            }
        }
        endParagraph()
    }
}

internal enum class MdSpan { Plain, Bold, Code, Aside }

/** Rendering and single-bubble copy/quote must agree on the visible characters. */
internal fun inlineMessage(text: String, emit: (String, MdSpan) -> Unit) {
    var start = 0
    for (match in inlineMarker.findAll(text)) {
        if (match.range.first > start) emit(text.substring(start, match.range.first), MdSpan.Plain)
        when {
            match.groups[1] != null -> emit(match.groupValues[1], MdSpan.Code)
            match.groups[2] != null -> emit(match.groupValues[2], MdSpan.Bold)
            else -> emit(match.value, MdSpan.Aside)
        }
        start = match.range.last + 1
    }
    if (start < text.length) emit(text.substring(start), MdSpan.Plain)
}

internal fun visibleMarkdown(text: String): String {
    fun plain(s: String) = buildString { inlineMessage(s) { value, _ -> append(value) } }
    return markdownBlocks(text).joinToString("\n") { block ->
        when (block) {
            is MdBlock.Code -> block.text
            is MdBlock.Paragraph -> plain(block.text)
            is MdBlock.Entry -> plain(block.text)
            is MdBlock.Table -> block.rows.joinToString("\n") { row -> row.joinToString("") { plain(it) } }
            MdBlock.Rule -> ""
        }
    }.replace(Regex("\n{3,}"), "\n\n").trim()
}
