package app.kitty.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import app.kitty.ui.*
import app.kitty.ui.MessageStyle as S
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.math.cos

private class TurnCache {
    var previous: List<MessageTurn> = emptyList()
    var window: ThreadWindow? = null
}

private fun List<ThreadRow>.gap(index: Int): Dp {
    val previous = getOrNull(index - 1) ?: return 0.dp
    val row = this[index]
    val turn = row.turn
    return when {
        row.bubble < 0 && !row.dots -> 0.dp // Action padding belongs to the row itself.
        turn == null || previous.turn !== turn -> S.turnGap
        turn.bubbles.getOrNull(row.bubble)?.piece is MessagePiece.Secret -> 10.dp
        turn.bubbles.getOrNull(row.bubble)?.piece is MessagePiece.Tools ||
            turn.bubbles.getOrNull(previous.bubble)?.piece is MessagePiece.Tools -> S.toolGap
        else -> S.bubbleGap
    }
}

private fun ThreadWindow.anchor(state: LazyListState, density: Density): ThreadAnchor? {
    val item = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index >= maxOf(start, state.firstVisibleItemIndex) }
        ?: return null
    val index = item.index - start
    val row = rows.getOrNull(index) ?: return null
    if (row.key != item.key || row.dots) return null
    return ThreadAnchor(row.key, -item.offset - with(density) { rows.gap(index).roundToPx() })
}

@Composable
internal fun MessageThread(
    messages: List<JSONObject>, api: KittyApi, busy: Boolean,
    onAction: (String, JSONObject) -> Unit, onSelect: (Long) -> Unit,
    modifier: Modifier = Modifier, bottomSpace: Dp = 0.dp, wide: Boolean = false,
    // 和「MCP 与保险柜」管理页共用的那一份；不给（预览）就自己拿一份
    shared: SecretVault? = null,
    hasOlder: Boolean = false, loadingOlder: Boolean = false, onLoadOlder: () -> Unit = {},
    olderEnabled: Boolean = true, bookmark: ThreadBookmark? = null
) {
    val media = remember(api) { MessageMedia(api) }
    val vault = shared ?: remember(api) { SecretVault(api) }
    val cache = remember(api) { TurnCache() }
    val callToolName = AppConfig.current.callToolName
    val turns = remember(messages, cache, callToolName) { messageTurns(messages, cache.previous, callToolName) }
    val rows = remember(turns, busy) { threadRows(turns, busy) }
    val window = remember(rows, hasOlder, loadingOlder) { ThreadWindow(rows, hasOlder || loadingOlder) }
    val density = LocalDensity.current
    fun locate(anchor: ThreadAnchor?) = window.locate(anchor) { with(density) { rows.gap(it).roundToPx() } }
    // Restore only a row still present in this session's recent window. Never fetch to restore.
    val restored = remember { locate(bookmark?.anchor) }
    val inspection = LocalInspectionMode.current
    val state = rememberLazyListState(if (inspection) 0 else restored?.index ?: window.end, restored?.offset ?: 0)
    val scope = rememberCoroutineScope()
    var touching by remember { mutableStateOf(false) }
    var following by remember { mutableStateOf(restored == null) }
    SideEffect {
        val old = cache.window
        // Read the *current* visible row, not where the drag was when the request began.
        // Explicitly map it before remeasurement: a page can exceed LazyColumn's key cache.
        if (old != null && old !== window && window.needsAnchor(old, following, state.canScrollBackward)) {
            locate(old.anchor(state, density))?.let {
                following = false
                state.requestScrollToItem(it.index, it.offset)
            }
        }
        cache.previous = turns
        cache.window = window
    }
    DisposableEffect(state, bookmark) {
        onDispose { bookmark?.anchor = if (following) null else cache.window?.anchor(state, density) }
    }
    val gesture = remember { OlderGesture() }
    val enabled = hasOlder && !loadingOlder && olderEnabled && !inspection
    val canLoad by rememberUpdatedState(enabled)
    val loadingPage by rememberUpdatedState(loadingOlder)
    val load by rememberUpdatedState(onLoadOlder)
    val paging = remember(state, density) {
        val threshold = with(density) { S.jump.roundToPx() }
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val dy = consumed.y + available.y
                if (dy == 0f) return Offset.Zero
                val nearStart = state.firstVisibleItemIndex == 0 ||
                    (state.firstVisibleItemIndex == 1 && state.firstVisibleItemScrollOffset <= threshold)
                if (gesture.scroll(source == NestedScrollSource.UserInput, dy > 0, nearStart, canLoad)) load()
                return Offset.Zero
            }
        }
    }
    // Anchor the *end* rather than repeatedly scrolling to the start of a growing bubble.
    // Observe layout changes too: media decoding, text reflow and IME resize don't change ids.
    LaunchedEffect(state, inspection) {
        if (inspection) return@LaunchedEffect
        snapshotFlow {
            val info = state.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            ScrollPosition(state.isScrollInProgress, touching, state.canScrollForward, info.totalItemsCount,
                last?.index, last?.size, info.viewportEndOffset - info.afterContentPadding, following)
        }.collect { position ->
            when {
                position.scrolling -> following = !position.canAdvance
                position.touching -> Unit
                !position.canAdvance -> following = true
                position.follow && position.count > 0 -> state.scrollToItem(position.count - 1, 0)
            }
        }
    }
    val jump by remember { derivedStateOf { !following && state.canScrollForward } }
    val c = Kitty.colors
    BoxWithConstraints(modifier) {
        val bubbleWidth = maxWidth * S.bubbleFraction
        // 消息列已经扣过两边的留白；密钥条按屏宽而非列宽取 85%。
        val secretWidth = minOf(maxWidth, (maxWidth + ChatStyle.gutter * 2) * .85f, S.assistantMax)
        val imageWidth = minOf(maxWidth * S.imageFraction, S.imageMax)
        LazyColumn(
            Modifier.fillMaxSize().nestedScroll(paging).pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    gesture.begin(loadingPage)
                    touching = true
                    try {
                        do { val event = awaitPointerEvent(PointerEventPass.Final) } while (event.changes.any { it.pressed })
                    } finally { touching = false }
                }
            }, state = state, verticalArrangement = Arrangement.Top,
            contentPadding = PaddingValues(top = if (wide) S.wideTop else S.top, bottom = bottomSpace)
        ) {
            if (window.header) item("thread-older") {
                Box(Modifier.fillMaxWidth().height(S.jump), contentAlignment = Alignment.Center) {
                    Text(if (loadingOlder) "正在加载更早的消息…" else "查看更早的消息",
                        Modifier.messageClick(S.actionShape, enabled = enabled, onClick = onLoadOlder)
                            .padding(horizontal = S.bubbleX, vertical = S.bubbleY),
                        style = S.quote, color = if (enabled) c.riverText else c.ink3)
                }
            }
            itemsIndexed(rows, key = { _, row -> row.key }, contentType = { _, row -> when {
                row.dots -> "typing"
                row.bubble < 0 -> "actions"
                else -> "bubble"
            } }) { index, row ->
                val turn = row.turn
                val bubble = turn?.bubbles?.getOrNull(row.bubble)
                val piece = bubble?.piece
                val gap = rows.gap(index)
                when {
                    row.dots -> BubbleRow(false, gap, bubbleWidth) { TypingDots() }
                    turn == null -> Unit
                    bubble == null -> TurnActions(turn, busy, onAction, onSelect)
                    piece is MessagePiece.Tools -> MessageTools(piece.steps, media, busy, Modifier.padding(top = gap))
                    else -> {
                        val limit = when {
                            piece is MessagePiece.Picture && piece.block.msgString("type") != "sticker" -> imageWidth
                            piece is MessagePiece.Secret -> secretWidth
                            turn.user -> minOf(bubbleWidth, S.userMax)
                            else -> minOf(bubbleWidth, S.assistantMax)
                        }
                        BubbleRow(turn.user, gap, limit) { MessageContent(turn, bubble, media, vault, scope, busy, onAction) }
                    }
                }
            }
            // Stable end anchor even when a single message exceeds the viewport.
            item("thread-end") { Spacer(Modifier.height(0.dp)) }
        }
        Spacer(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(S.fade)
            .background(Brush.verticalGradient(listOf(c.paper.copy(0f), c.paper))))
        if (rows.isEmpty() && !window.header) {
            Text("今天想说点什么？", Modifier.align(Alignment.Center).padding(bottom = bottomSpace),
                style = S.empty, color = c.ink3)
        }
        if (jump) {
            Box(Modifier.align(Alignment.BottomCenter).padding(bottom = bottomSpace + S.jumpGap).size(S.jump)
                .background(c.surface, CircleShape).border(ShellStyle.line, c.line, CircleShape)
                .messageClick(CircleShape) { scope.launch { state.scrollToItem(window.end); following = true } }
                .semantics { contentDescription = "回到底部" }, contentAlignment = Alignment.Center) {
                MessageGlyph(MessageIcon.Down)
            }
        }
    }
}

private data class ScrollPosition(val scrolling: Boolean, val touching: Boolean, val canAdvance: Boolean,
    val count: Int, val last: Int?, val height: Int?, val viewport: Int, val follow: Boolean)

@Composable
private fun BubbleRow(user: Boolean, gap: Dp, limit: Dp, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(top = gap), contentAlignment = if (user) Alignment.TopEnd else Alignment.TopStart) {
        Box(Modifier.widthIn(max = limit)) { content() }
    }
}

@Composable
private fun TypingDots() {
    val time = rememberInfiniteTransition(label = "正在回复").animateFloat(0f, S.pulseMs.toFloat(),
        infiniteRepeatable(tween(S.pulseMs, easing = LinearEasing)), label = "起伏")
    val ink = Kitty.colors.ink3
    Canvas(Modifier.padding(vertical = S.dotY).size(S.dot * 3 + S.dotGap * 2, S.dot)
        .semantics { contentDescription = "正在回复" }) {
        val radius = S.dot.toPx() / 2
        repeat(3) { i ->
            val t = (time.value + S.pulseMs - i * S.staggerMs) % S.pulseMs / S.pulseMs
            val up = if (t < S.bounceFraction) ((1 - cos(t / S.bounceFraction * 2 * Math.PI)) / 2).toFloat() else 0f
            drawCircle(ink.copy(alpha = S.dotMin + up * (1 - S.dotMin)), radius,
                Offset(radius + (S.dot + S.dotGap).toPx() * i, center.y - S.dotRise.toPx() * up))
        }
    }
}

@Composable
private fun MessageContent(turn: MessageTurn, bubble: MessageBubble, media: MessageMedia, vault: SecretVault,
                           scope: kotlinx.coroutines.CoroutineScope, busy: Boolean, onAction: (String, JSONObject) -> Unit) {
    val c = Kitty.colors
    val context = LocalContext.current
    val piece = bubble.piece
    var menu by remember { mutableStateOf(false) }
    val show = { menu = true }
    val user = turn.user
    val background = when {
        user -> Modifier.background(c.bubble, S.bubbleShape)
        piece is MessagePiece.Text && !Kitty.dark -> Modifier.background(Color.White, S.bubbleShape)
        else -> Modifier.background(c.surface, S.bubbleShape).border(ShellStyle.line, c.line, S.bubbleShape)
    }
    Box {
        when (piece) {
            // 卡片自带输入框和按钮，不挂长按菜单
            is MessagePiece.Secret -> SecretCard(piece.request, vault, scope)
            is MessagePiece.Text -> Column(background.messageClick(S.bubbleShape, onLongClick = show, onClick = show)
                .padding(horizontal = S.bubbleX, vertical = S.bubbleY)) {
                if (piece.citation != null) {
                    Text(piece.citation, Modifier.clip(S.quoteShape).background(c.ink.copy(S.quoteFill))
                        .drawBehind { drawRect(c.ink.copy(S.quoteEdge), size = androidx.compose.ui.geometry.Size(S.quoteLine.toPx(), size.height)) }
                        .padding(horizontal = S.quoteX, vertical = S.quoteY), color = c.ink2, style = S.quote,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (piece.body.isNotBlank()) Spacer(Modifier.height(S.bubbleGap))
                }
                if (piece.body.isNotBlank()) MarkdownMessage(piece.body, user)
            }
            is MessagePiece.File -> {
                Row(Modifier.widthIn(max = S.fileMax).background(c.surface, S.fileShape)
                    .border(ShellStyle.line, c.line, S.fileShape).messageClick(S.fileShape, onLongClick = show, onClick = show)
                    .padding(S.filePad, S.filePad, S.fileEnd, S.filePad), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(S.fileGap)) {
                    Box(Modifier.size(S.fileBadge).background(lerp(c.surface, c.river, S.badgeTint), S.badgeShape),
                        contentAlignment = Alignment.Center) { MessageGlyph(MessageIcon.File, c.riverText) }
                    Column {
                        Text(piece.name, color = c.ink, style = S.filename, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("文件", color = c.ink2, style = S.fileInfo)
                    }
                }
            }
            is MessagePiece.Picture -> MediaBubble(piece.block, media, show)
            is MessagePiece.Call -> CallBubble(piece.call, background)
            is MessagePiece.Tools -> Unit
        }
        KittyPopup(menu, { menu = false }, ShellStyle.menuWidth) {
            val target = turn.actionTarget(bubble)
            fun choose(action: String) {
                menu = false
                when (action) {
                    "copy" -> copyMessage(context, piece.bubbleText())
                    "quote" -> onAction(action, bubble.source.selectedBubble(piece))
                    else -> onAction(action, target)
                }
            }
            if (piece !is MessagePiece.Text || piece.body.isNotBlank()) {
                ActionEntry("回复", MessageIcon.Reply) { choose("quote") }
                ActionEntry("复制", MessageIcon.Copy) { choose("copy") }
            }
            if (!busy && !target.isNull("id")) {
                if (user) {
                    ActionEntry("编辑", MessageIcon.Edit) { choose("edit") }
                    ActionEntry("重新发送", MessageIcon.Repeat) { choose("resend") }
                } else if (!target.isNull("parent_id")) ActionEntry("重新生成", MessageIcon.Repeat) { choose("regenerate") }
            }
        }
    }
}

@Composable
private fun CallBubble(call: JSONObject, background: Modifier) {
    val c = Kitty.colors
    val result = call.msgString("result")
    val label = when (result) {
        "missed" -> "未接听"
        "declined" -> "已拒绝"
        "cancelled" -> "已取消"
        else -> if (call.isNull("duration_s")) "语音通话" else {
            val t = call.optInt("duration_s").coerceAtLeast(0)
            "通话时长 " + (if (t >= 3600) "${t / 3600}:" else "") + "%02d:%02d".format(t / 60 % 60, t % 60)
        }
    }
    Row(background.padding(horizontal = S.bubbleX, vertical = S.bubbleY), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(S.bubbleY)) {
        MessageGlyph(MessageIcon.Phone, if (result in setOf("missed", "declined", "cancelled")) c.bad else c.riverText)
        Text(label, color = c.ink, style = ShellStyle.editorText)
    }
}

@Composable
private fun ActionEntry(title: String, icon: MessageIcon, onClick: () -> Unit) {
    KittyMenuItem(title, onClick, icon = { MessageGlyph(icon) }, compact = true)
}

private fun copyMessage(context: Context, text: String): Boolean {
    if (text.isBlank()) return false
    val copied = runCatching {
        context.getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(ClipData.newPlainText("消息", text))
    }.isSuccess
    if (!copied || android.os.Build.VERSION.SDK_INT < 33) {
        Toast.makeText(context, if (copied) "已复制" else "没复制成功", Toast.LENGTH_SHORT).show()
    }
    return copied
}

@Composable
private fun TurnActions(turn: MessageTurn, busy: Boolean, onAction: (String, JSONObject) -> Unit, onSelect: (Long) -> Unit) {
    val context = LocalContext.current
    val target = turn.actionTarget()
    val user = turn.user
    val canAct = !busy && !target.isNull("id")
    val c = Kitty.colors
    val tint = c.ink2.copy(S.actionAlpha)
    var copied by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(copied) { if (copied != null) { delay(S.feedbackMs); copied = null } }
    Row(Modifier.fillMaxWidth().padding(top = S.actionTop).heightIn(min = S.actionSize)
        .offset(x = if (user) 0.dp else S.actionShift),
        horizontalArrangement = Arrangement.spacedBy(S.actionGap, if (user) Alignment.End else Alignment.Start),
        verticalAlignment = Alignment.CenterVertically) {
        if (!user) VersionSwitch(target, busy, onSelect)
        if (user && turn.timestamp > 0) MessageTime(turn.timestamp, c.ink3.copy(S.actionAlpha), Modifier.weight(1f, false))
        if (user && canAct) {
            ActionButton("重新发送", MessageIcon.Repeat, tint) { onAction("resend", target) }
            ActionButton("编辑", MessageIcon.Edit, tint) { onAction("edit", target) }
        }
        if (turn.bubbles.any { it.piece is MessagePiece.Text || it.piece is MessagePiece.File }) {
            val status = when (copied) { true -> c.ok; false -> c.bad; null -> tint }
            ActionButton(if (copied == true) "已复制" else "复制", if (copied == true) MessageIcon.Check else MessageIcon.Copy, status) {
                copied = copyMessage(context, turn.copyText())
            }
        }
        if (!user && canAct && !target.isNull("parent_id")) ActionButton("重新生成", MessageIcon.Repeat, tint) { onAction("regenerate", target) }
        if (!user && turn.timestamp > 0) MessageTime(turn.timestamp, c.ink3.copy(S.actionAlpha), Modifier.weight(1f, false))
        if (user) VersionSwitch(target, busy, onSelect)
    }
}

@Composable
private fun VersionSwitch(first: JSONObject, busy: Boolean, onSelect: (Long) -> Unit) {
    val siblings = first.optJSONArray("siblings") ?: return
    if (siblings.length() < 2) return
    val current = (0 until siblings.length()).firstOrNull { siblings.optLong(it) == first.optLong("id") } ?: return
    val tint = Kitty.colors.ink2.copy(S.actionAlpha)
    ActionButton("上一个版本", MessageIcon.Left, tint, !busy && current > 0) { onSelect(siblings.getLong(current - 1)) }
    Text("${current + 1}/${siblings.length()}", Modifier.widthIn(min = S.versionCount), style = S.time,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = tint, maxLines = 1)
    ActionButton("下一个版本", MessageIcon.Right, tint, !busy && current < siblings.length() - 1) { onSelect(siblings.getLong(current + 1)) }
}

@Composable
private fun ActionButton(title: String, icon: MessageIcon, tint: Color, enabled: Boolean = true, click: () -> Unit) {
    val version = icon == MessageIcon.Left || icon == MessageIcon.Right
    Box(Modifier.size(if (version) S.versionWidth else S.actionSize, S.actionSize)
        .messageClick(S.actionShape, enabled = enabled, label = title, onClick = click)
        .semantics { contentDescription = title }, contentAlignment = Alignment.Center) {
        MessageGlyph(icon, if (enabled) tint else tint.copy(alpha = ShellStyle.disabled),
            Modifier.size(if (version) S.versionIcon else S.actionIcon))
    }
}

@Composable
private fun MessageTime(timestamp: Long, tint: Color, modifier: Modifier) {
    val inspection = LocalInspectionMode.current
    val relative by produceState(relativeTime(timestamp), timestamp, inspection) {
        if (inspection) return@produceState
        while (true) { value = relativeTime(timestamp); delay(60_000) }
    }
    Text(relative, modifier.padding(horizontal = S.timeX), color = tint, style = S.time, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

internal fun relativeTime(timestamp: Long, now: Long = System.currentTimeMillis()): String {
    val seconds = (now - timestamp) / 1000
    return when {
        seconds < 60 -> "刚刚"
        seconds < 3600 -> "${seconds / 60} 分钟前"
        seconds < 86400 -> "${seconds / 3600} 小时前"
        seconds < 30L * 86400 -> "${seconds / 86400} 天前"
        else -> Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).let { "${it.year}/${it.monthValue}/${it.dayOfMonth}" }
    }
}
