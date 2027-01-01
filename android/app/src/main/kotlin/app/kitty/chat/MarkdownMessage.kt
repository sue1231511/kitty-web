package app.kitty.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import app.kitty.ui.*
import app.kitty.ui.MessageStyle as S

private const val CODE_PAD = "code-pad"

/** Only padding is a placeholder. Code itself remains text, so long spans can wrap. */
@Composable
private fun RichMessage(text: String, style: TextStyle, user: Boolean, modifier: Modifier = Modifier,
    softWrap: Boolean = true) {
    val c = Kitty.colors
    val codeSize = style.fontSize * S.inlineEm
    val rich = remember(text, codeSize, c) {
        buildAnnotatedString {
            inlineMessage(text) { value, kind ->
                when (kind) {
                    MdSpan.Plain -> append(value)
                    MdSpan.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(value) }
                    MdSpan.Aside -> withStyle(SpanStyle(color = c.ink2)) { append(value) }
                    MdSpan.Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = codeSize)) {
                        appendInlineContent(CODE_PAD, "\u2060")
                        append(value)
                        appendInlineContent(CODE_PAD, "\u2060")
                    }
                }
            }
        }
    }
    val spans = remember(rich) { rich.spanStyles.filter { it.item.fontFamily == FontFamily.Monospace } }
    if (spans.isEmpty()) {
        Text(rich, modifier, color = c.ink, style = style, softWrap = softWrap)
        return
    }
    val pad = with(LocalDensity.current) { S.inlineX.toSp() }
    val inline = remember(pad, codeSize) {
        mapOf(CODE_PAD to InlineTextContent(Placeholder(pad, codeSize, PlaceholderVerticalAlign.TextCenter)) { })
    }
    val layout = remember(rich) { mutableStateOf<TextLayoutResult?>(null) }
    val fill = if (user) c.ink.copy(S.userInlineFill) else c.paper
    Text(rich, modifier.drawBehind {
        val result = layout.value ?: return@drawBehind
        val height = codeSize.toPx() + S.inlineY.toPx() * 2
        val radius = CornerRadius(S.inlineRadius.toPx())
        for (span in spans) {
            val first = result.getLineForOffset(span.start)
            val last = result.getLineForOffset(span.end - 1)
            for (line in first..last) {
                val start = maxOf(span.start, result.getLineStart(line))
                val end = minOf(span.end, result.getLineEnd(line))
                if (start >= end) continue
                val bounds = result.getPathForRange(start, end).getBounds()
                val top = (result.getLineTop(line) + result.getLineBottom(line) - height) / 2
                drawRoundRect(fill, Offset(bounds.left, top), Size(bounds.width, height), radius)
            }
        }
    }, color = c.ink, style = style, softWrap = softWrap, inlineContent = inline, onTextLayout = { layout.value = it })
}

@Composable
internal fun MarkdownMessage(text: String, user: Boolean = false) {
    val blocks = remember(text) { markdownBlocks(text) }
    val c = Kitty.colors
    val body = if (user) S.userBody else S.body
    val em = with(LocalDensity.current) { body.fontSize.toDp() }
    Column {
        blocks.forEachIndexed { index, block ->
            val prev = blocks.getOrNull(index - 1)
            if (prev != null) Spacer(Modifier.height(em * when {
                prev == MdBlock.Rule || block == MdBlock.Rule -> S.ruleEm
                prev is MdBlock.Paragraph && prev.heading > 0 -> S.headingAfterEm
                block is MdBlock.Paragraph && block.heading > 0 -> S.headingBeforeEm
                prev is MdBlock.Entry && block is MdBlock.Entry -> S.itemEm
                prev is MdBlock.Entry || block is MdBlock.Entry -> S.listEm
                else -> S.paragraphEm
            }))
            when (block) {
                is MdBlock.Paragraph -> RichMessage(block.text, when (block.heading) {
                    0 -> body
                    1, 2 -> S.title
                    else -> S.heading
                }, user)
                is MdBlock.Entry -> Row {
                    Box(Modifier.widthIn(min = em * S.indentEm).padding(end = em * S.markerGapEm),
                        contentAlignment = Alignment.TopEnd) {
                        Text(block.marker, color = c.ink, style = body)
                    }
                    RichMessage(block.text, body, user)
                }
                is MdBlock.Code -> {
                    val fill = if (user) c.surface.copy(S.userCodeFill) else c.paper
                    Text(block.text, Modifier.clip(S.codeShape).background(fill).border(ShellStyle.line, c.line, S.codeShape)
                        .horizontalScroll(rememberScrollState()).padding(horizontal = S.codeX, vertical = S.codeY),
                        color = c.ink, style = S.code, softWrap = false)
                }
                is MdBlock.Table -> MessageTable(block, user)
                MdBlock.Rule -> KittyDivider()
            }
        }
    }
}

/** One measurement per cell. Ragged rows stay sparse even for malformed wide tables. */
@Composable
private fun MessageTable(table: MdBlock.Table, user: Boolean) {
    val c = Kitty.colors
    Layout(modifier = Modifier.horizontalScroll(rememberScrollState()), content = {
        table.rows.forEachIndexed { r, row ->
            val style = if (table.header && r == 0) S.table.copy(fontWeight = FontWeight.Bold) else S.table
            for (cell in row) RichMessage(cell, style, user, Modifier.padding(horizontal = S.cellX, vertical = S.cellY),
                softWrap = false)
        }
        repeat(table.rows.size - 1) { Box(Modifier.background(c.line)) }
    }) { measurables, _ ->
        val widths = IntArray(table.rows.maxOf { it.size })
        val heights = IntArray(table.rows.size)
        var idx = 0
        val cells = table.rows.mapIndexed { r, row ->
            row.indices.map { col ->
                measurables[idx++].measure(Constraints()).also {
                    widths[col] = maxOf(widths[col], it.width)
                    heights[r] = maxOf(heights[r], it.height)
                }
            }
        }
        val width = widths.sum()
        val dividers = measurables.drop(idx).map { it.measure(Constraints.fixed(width.coerceAtMost(262142), ShellStyle.line.roundToPx())) }
        layout(width, heights.sum()) {
            var top = 0
            cells.forEachIndexed { r, row ->
                var left = 0
                row.forEachIndexed { col, cell ->
                    cell.placeRelative(left + (if (col == 0) 0 else (widths[col] - cell.width) / 2), top)
                    left += widths[col]
                }
                top += heights[r]
                dividers.getOrNull(r)?.let { it.placeRelative(0, top - it.height) }
            }
        }
    }
}
