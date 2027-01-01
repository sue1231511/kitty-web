package app.kitty.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import app.kitty.band.tool.bandScope
import app.kitty.ui.*
import app.kitty.ui.MessageStyle as S
import org.json.JSONObject
import java.net.URI

private val browserTools = setOf("open_url", "read_page", "get_page", "click", "type", "scroll", "screenshot", "list_tabs",
    "switch_tab", "close_tab", "go_back", "wait", "navigate", "query", "inspect", "hover", "press_key", "select_option", "drag",
    "fill", "type_text", "paste")
private val toolLabels = mapOf(
    "open_url" to "打开网页", "navigate" to "打开网页", "read_page" to "读取页面", "get_page" to "读取页面",
    "click" to "点击", "type" to "输入文字", "scroll" to "滚动页面", "screenshot" to "截图",
    "list_tabs" to "看看标签页", "switch_tab" to "切换标签页", "close_tab" to "关闭标签页",
    "go_back" to "返回上一页", "wait" to "等一下", "wait_for" to "等待页面", "task" to "浏览器任务",
    "drag" to "拖动", "hover" to "悬停", "press_key" to "按键", "select_option" to "选择选项",
    "web_search" to "搜索网页", "web_extract" to "读取网页", "run_shell" to "运行命令",
    "band_health" to "查手环", ALARM_TOOL_NAME to "设置闹钟", VIBRATION_TOOL_NAME to "手机振动"
)
private fun MessageStep.browser() = name == "browser" || name.startsWith("browser_") || name in browserTools
private fun MessageStep.ui() = result?.optJSONObject("ui") ?: use.optJSONObject("ui")

internal data class ToolDetailText(val input: String, val output: String)

internal fun MessageStep.detailText() = ToolDetailText(
    input = use.optJSONObject("input")?.toString(2) ?: use.msgString("input"),
    output = toolResultText(result),
)

private data class StepSummary(val action: String, val keyword: String = "") {
    fun label() = if (keyword.isEmpty()) action else "$action  $keyword"
}

private fun MessageStep.summary(): StepSummary {
    val tool = name.removePrefix("browser_")
    ui()?.msgString("desc")?.takeIf { it.isNotBlank() }?.let { return StepSummary(it) }
    val label = toolLabels[tool] ?: name.ifBlank { "工具" }
    val input = use.optJSONObject("input") ?: return StepSummary(label)
    // 查手环的关键词是“哪一项、哪几天”，不从别的参数里乱取
    if (tool == "band_health") return StepSummary(label, bandScope(input))
    if (tool == ALARM_TOOL_NAME) return StepSummary(label, runCatching { parseAlarm(input).time }.getOrDefault(""))
    val url = input.msgString("url")
    val subject = if (url.isNotEmpty()) runCatching {
        val uri = URI(url)
        (uri.host ?: "") + uri.path.orEmpty().takeUnless { it == "/" }.orEmpty()
    }.getOrDefault("") else {
        listOf("text", "selector", "query", "target", "device", "direction", "command", "cmd")
            .firstNotNullOfOrNull { input.msgString(it).takeIf(String::isNotBlank) }.orEmpty()
    }
    return StepSummary(label, subject.take(160).ifBlank { "" })
}

private fun MessageStep.screens(): List<JSONObject> {
    val images = result?.optJSONArray("content")?.messageObjects()?.filter { it.msgString("type") == "image" }.orEmpty()
    if (images.isNotEmpty()) return images
    val thumb = ui()?.msgString("thumb").orEmpty()
    if (!thumb.startsWith("data:image/")) return emptyList()
    return listOf(JSONObject().put("type", "image").put("source", JSONObject().put("data", thumb)))
}

@Composable
internal fun MessageTools(steps: List<MessageStep>, media: MessageMedia, busy: Boolean, modifier: Modifier = Modifier) {
    val c = Kitty.colors
    var expanded by rememberSaveable { mutableStateOf(false) }
    val running = steps.firstOrNull { busy && it.pending }
    val errors = steps.count { it.failed }
    val summary = when {
        running != null -> "正在${running.summary().label()}…"
        steps.all { it.browser() } -> "已浏览网页"
        else -> "用了 ${steps.size} 个工具"
    } + if (errors > 0) "（$errors 步没成功）" else ""
    val angle by animateFloatAsState(if (expanded) S.summaryRotation else 0f, tween(S.expandMs), label = "工具组")
    Column(modifier, verticalArrangement = Arrangement.spacedBy(S.groupTop)) {
        Row(Modifier.messageClick(S.outputShape) { expanded = !expanded }.padding(vertical = S.summaryY),
            horizontalArrangement = Arrangement.spacedBy(S.summaryGap), verticalAlignment = Alignment.CenterVertically) {
            if (running != null) MessageSpinner(S.toolSpinner, S.toolStroke, S.toolMs)
            Text(summary, Modifier.weight(1f, fill = false), color = c.ink2, style = S.summary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            MessageGlyph(MessageIcon.Down, c.ink2, Modifier.size(S.summaryIcon).rotate(angle))
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().clip(S.groupShape).background(c.surface.copy(S.groupFill))
                .border(ShellStyle.line, c.line, S.groupShape)) {
                steps.forEachIndexed { index, step ->
                    if (index > 0) KittyDivider()
                    key(step.use.msgString("id"), index) { ToolDetails(step, media, busy) }
                }
            }
        } else {
            val last = remember(steps) { steps.asReversed().firstNotNullOfOrNull { it.screens().lastOrNull() } }
            if (last != null) MediaBubble(last, media, { expanded = true }, thumbnail = true)
        }
    }
}

@Composable
private fun ToolDetails(step: MessageStep, media: MessageMedia, busy: Boolean) {
    var open by rememberSaveable { mutableStateOf(false) }
    val c = Kitty.colors
    val icon = when {
        step.name == "run_shell" -> MessageIcon.Shell
        step.name == "band_health" -> MessageIcon.Band
        step.name.contains("screenshot") -> MessageIcon.Photo
        step.browser() || step.name.startsWith("web_") -> MessageIcon.Globe
        else -> MessageIcon.Tool
    }
    val angle by animateFloatAsState(if (open) S.stepRotation else 0f, tween(S.expandMs), label = "步骤")
    val summary = remember(step) { step.summary() }
    Row(Modifier.fillMaxWidth().messageClick(RectangleShape) { open = !open }.heightIn(min = S.stepHeight)
        .padding(horizontal = S.stepX, vertical = S.stepY), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(S.stepGap)) {
        MessageGlyph(icon, if (step.failed) c.bad else c.ink2, Modifier.size(S.stepIcon))
        val gap = with(LocalDensity.current) { S.step.fontSize.toDp() * S.keywordGapEm }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
            Text(summary.action, color = c.ink2, style = S.step, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (summary.keyword.isNotEmpty()) Text(summary.keyword, color = c.ink, style = S.step,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        when {
            busy && step.pending -> MessageSpinner(S.toolSpinner, S.toolStroke, S.toolMs)
            step.failed -> MessageGlyph(MessageIcon.Close, c.bad, Modifier.size(S.statusIcon))
            else -> MessageGlyph(MessageIcon.Check, c.ok, Modifier.size(S.statusIcon))
        }
        MessageGlyph(MessageIcon.Right, c.ink2, Modifier.size(S.stepArrow).rotate(angle))
    }
    if (!open) return
    Column(Modifier.padding(start = S.detailStart, end = S.stepX, bottom = S.detailBottom),
        verticalArrangement = Arrangement.spacedBy(S.detailGap)) {
        val details = remember(step) { step.detailText() }
        ToolText("${step.name} · 参数", details.input)
        ToolText(if (step.failed) "执行失败" else "结果", details.output, step.failed)
        for (image in remember(step) { step.screens() }) MediaBubble(image, media, { open = false }, detail = true)
    }
}

@Composable
private fun ToolText(label: String, text: String, failed: Boolean = false) {
    if (text.isBlank()) return
    val c = Kitty.colors
    Text(label, style = S.detailLabel, color = if (failed) c.bad else c.ink2)
    Text(text, Modifier.fillMaxWidth().heightIn(max = S.outputMax).clip(S.outputShape).background(c.paper)
        .verticalScroll(rememberScrollState()).padding(horizontal = S.outputX, vertical = S.outputY),
        style = S.output, color = c.ink)
}
