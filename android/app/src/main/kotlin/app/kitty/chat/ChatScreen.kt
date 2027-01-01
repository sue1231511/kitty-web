package app.kitty.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import app.kitty.ui.*
import app.kitty.ui.ChatStyle as S
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun LoginForm(m: ChatModel) {
    val c = Kitty.colors
    var password by remember { mutableStateOf("") }
    val login = { m.login(password) }
    val titleInset = with(LocalDensity.current) { S.loginTitle.fontSize.toDp() * S.loginTitle.letterSpacing.value }
    Column(Modifier.fillMaxSize().background(c.paper).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
        .verticalScroll(rememberScrollState()).padding(S.loginMargin),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Column(Modifier.widthIn(max = S.loginWidth).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(S.loginGap)) {
            val config = AppConfig.current
            ConfigAvatar(Modifier.padding(bottom = S.logoExtra).size(S.loginLogo))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(config.appTitle, Modifier.padding(start = titleInset), style = S.loginTitle, color = c.ink)
                if (config.loginSubtitle.isNotBlank()) Text(config.loginSubtitle,
                    Modifier.padding(top = S.taglineGap, bottom = S.taglineExtra), style = S.tagline, color = c.ink2)
            }
            LoginField("服务器地址", m.server, { m.changeServer(it); password = "" }, !m.loading)
            LoginField(config.loginPlaceholder, password, { password = it }, !m.loading, login)
            Box(Modifier.fillMaxWidth().keyboardOutline().clip(S.loginShape).background(c.ink)
                .kittyClick(!m.loading, login).padding(S.loginY), contentAlignment = Alignment.Center) {
                Text(if (m.loading) "正在${config.loginButton}…" else config.loginButton, style = S.loginAction, color = c.paper)
            }
            if (m.notice.isNotBlank()) Text(m.notice, style = S.loginError, color = c.bad, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun LoginField(label: String, value: String, update: (String) -> Unit, enabled: Boolean, submit: (() -> Unit)? = null) {
    val c = Kitty.colors
    var focused by remember { mutableStateOf(false) }
    val secret = submit != null
    BasicTextField(value, update, Modifier.fillMaxWidth().semantics { contentDescription = label }
        .onFocusChanged { focused = it.isFocused }.background(c.surface, S.loginShape)
        .border(S.line, if (focused) c.river else c.line, S.loginShape).padding(horizontal = S.loginX, vertical = S.loginY),
        enabled = enabled, singleLine = true, cursorBrush = SolidColor(c.riverText),
        textStyle = S.input.copy(textAlign = TextAlign.Center, color = if (secret) c.ink else c.ink2),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = if (secret) KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
            else KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        keyboardActions = KeyboardActions(onDone = { submit?.invoke() }), decorationBox = { inner ->
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (value.isEmpty()) Text(label, style = S.input, color = c.ink3)
                inner()
            }
        })
}

@Composable
internal fun ChatScreen(model: ChatModel, onMenu: () -> Unit) {
    val api = model.api ?: return
    val c = Kitty.colors
    val replying = model.busy || model.remote
    val status = when {
        model.disconnected -> "连接中断，正在重连"
        model.remote -> "${AppConfig.current.assistantName}在另一边回复"
        model.busy -> "正在回复…"
        model.online == true -> "在线 · 电脑已连上"
        model.online == false -> "电脑没连上，不能开网页"
        else -> "正在同步…"
    }
    val dot = when {
        model.disconnected -> c.ink3
        replying -> c.riverText
        model.online == true -> c.ok
        else -> c.ink3
    }
    var quoteImage by remember(model.sid) { mutableStateOf<String?>(null) }
    ChatContent(title = model.title, status = status, dot = dot, onMenu = onMenu, actions = {
        NewChat { model.open(null) }
        if (AppConfig.current.voiceUrl.isNotBlank()) Box(Modifier.height(ShellStyle.headerTarget), contentAlignment = Alignment.Center) {
            Box(Modifier.requiredSize(S.headerAction)) {
                ChatButton("打电话", S.headerAction, onClick = {
                    model.getApplication<KittyApplication>().calls.dial(api, model.sid)
                }) { MessageGlyph(MessageIcon.Phone, c.ink2, Modifier.size(S.headerIcon)) }
            }
        }
    }, session = model.sid, messages = model.messages, api = api, replying = replying, loading = model.loading,
        onAction = { action, message ->
            if (action == "quote") quoteImage = inlineQuoteImage(message)
            model.action(action, message)
        }, onSelect = model::select, vault = model.secrets, hasOlder = model.hasOlder,
        loadingOlder = model.loadingOlder, onLoadOlder = model::loadOlder,
        olderEnabled = model.authenticated && !model.busy) { available ->
        val ready = !model.loading && !model.processing && !model.retryable && !model.savingMessage
        Composer(available, model.draft, model::updateDraft, submit = {
            model.submit()
            if (model.quote.isBlank()) quoteImage = null
        }, stop = model::stop,
            busy = replying, loading = model.loading, ready = ready, processing = model.processing,
            quote = model.quote, quoteImage = quoteImage, clearQuote = { model.quote = ""; quoteImage = null },
            attachments = model.attachments, onAttachments = { model.attachments = it },
            status = { SendStatus(model) }, picker = { expanded, dismiss ->
                AttachmentPicker(model.attachments, { model.attachments = it }, { model.notice = it }, ready,
                    onWorking = { model.processing = it }, expanded = expanded, dismiss = dismiss)
            })
    }
    model.editing?.let { message ->
        KittyEditDialog("编辑消息", editableText(message), multiline = true,
            onDismiss = model::cancelEdit, onSave = model::submitEdit)
    }
}

// A selected bubble carries its text, not an image index. Never substitute a different photo
// from a multi-photo message, or fetch a remote image just to decorate the reply bar.
private fun inlineQuoteImage(message: JSONObject): String? {
    val picture = message.optJSONArray("content")?.messageObjects()?.filter { it.msgString("type") == "image" }?.singleOrNull()
        ?: return null
    if (!quoteText(message).endsWith("说「[图片]」\n\n")) return null
    return picture.optJSONObject("source")?.msgString("data")?.takeIf { it.isNotBlank() }
}

@Composable
internal fun NewChat(onClick: () -> Unit) {
    val ink = Kitty.colors.ink2
    // Extend the action into the header padding without making the whole header taller.
    Box(Modifier.height(ShellStyle.headerTarget), contentAlignment = Alignment.Center) {
        Box(Modifier.requiredSize(S.headerAction)) {
            ChatButton("新对话", S.headerAction, onClick = onClick) { PlusGlyph(ink, Modifier.size(S.headerIcon)) }
        }
    }
}

@Composable
internal fun ChatContent(
    title: String, status: String, dot: Color, onMenu: () -> Unit, actions: @Composable RowScope.() -> Unit,
    session: String?, messages: List<JSONObject>, api: KittyApi, replying: Boolean, loading: Boolean,
    onAction: (String, JSONObject) -> Unit, onSelect: (Long) -> Unit, vault: SecretVault? = null,
    hasOlder: Boolean = false, loadingOlder: Boolean = false, onLoadOlder: () -> Unit = {},
    olderEnabled: Boolean = true, composer: @Composable (Dp) -> Unit
) {
    val bookmarks = remember(api) { mutableMapOf<String, ThreadBookmark>() }
    val bookmark = remember(bookmarks, session) { session?.let { bookmarks.getOrPut(it) { ThreadBookmark() } } }
    val c = Kitty.colors
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime.getBottom(density) > 0
    val safe = with(density) { WindowInsets.safeDrawing.getBottom(this).toDp() }
    Column(Modifier.fillMaxSize().background(c.paper).windowInsetsPadding(WindowInsets.ime.only(WindowInsetsSides.Bottom))) {
        KittyHeader(title, status, onMenu, dot, actions = actions)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            val wide = maxWidth >= S.wideAt
            val bottom = when {
                keyboard -> S.phoneBottom
                wide -> maxOf(S.wideBottom, safe + S.safeGap)
                else -> maxOf(S.phoneBottom, safe + S.safeGap)
            }
            val clearance = if (wide) S.wideClearance else S.phoneClearance
            // Measure the complete overlay first, so even the first frame and IME resizes
            // give the list its actual end padding. Only the input floats above the list.
            SubcomposeLayout(Modifier.padding(horizontal = S.gutter).widthIn(max = S.columnMax).fillMaxSize()) { bounds ->
                val gap = bottom.roundToPx().coerceAtMost(bounds.maxHeight)
                val height = bounds.maxHeight - gap
                val overlay = subcompose("composer") { composer(height.toDp()) }.single()
                    .measure(bounds.copy(minHeight = 0, maxHeight = height))
                val bottomSpace = (overlay.height + gap).toDp() + clearance
                val thread = subcompose("messages") {
                    Box(Modifier.fillMaxSize()) {
                        if (messages.isEmpty() && (loading || (!replying && !hasOlder && !loadingOlder))) {
                            Box(Modifier.fillMaxSize().padding(bottom = bottomSpace), contentAlignment = Alignment.Center) {
                                if (loading) CircularProgressIndicator(Modifier.size(S.loading), color = c.riverText, strokeWidth = S.progressLine)
                                else Text("今天想说点什么？", color = c.ink3, style = S.emptyText)
                            }
                        } else key(session) {
                            MessageThread(messages, api, replying, onAction, onSelect, Modifier.fillMaxSize(),
                                bottomSpace = bottomSpace, wide = wide, shared = vault,
                                hasOlder = hasOlder, loadingOlder = loadingOlder, onLoadOlder = onLoadOlder,
                                olderEnabled = olderEnabled && !loading, bookmark = bookmark)
                        }
                    }
                }.single().measure(bounds)
                layout(bounds.maxWidth, bounds.maxHeight) {
                    thread.placeRelative(0, 0)
                    overlay.placeRelative(0, height - overlay.height, zIndex = 1f)
                }
            }
        }
    }
}

@Composable
private fun SendStatus(m: ChatModel) {
    val c = Kitty.colors
    if (m.notice.isNotBlank() || m.retryable) {
        Row(Modifier.fillMaxWidth().padding(vertical = S.statusGap).background(c.paper, S.statusShape)
            .background(c.bad.copy(S.errorFill), S.statusShape).border(S.line, c.bad.copy(S.errorLine), S.statusShape)
            .padding(horizontal = S.statusGap, vertical = S.statusPad), verticalAlignment = Alignment.CenterVertically) {
            Text(m.notice.ifBlank { "这条消息尚未确认" }, Modifier.weight(1f), color = c.bad, style = S.statusText)
            if (m.retryable) {
                KittyButton("重试", m::retry, enabled = !m.remote && !m.busy)
                KittyButton("放弃", m::dismissRetry)
            } else ChatButton("关闭提示", S.button, onClick = { m.notice = "" }) {
                MessageGlyph(MessageIcon.Close, c.ink2, Modifier.size(S.sendIcon))
            }
        }
    }
    // 排着队还没交出去的话只以气泡出现在消息里，这里不再另起一行提示（2026-12-26 用户）。
}

@Composable
internal fun Composer(
    available: Dp, draft: String, update: (String) -> Unit, submit: () -> Unit, stop: () -> Unit,
    busy: Boolean = false, loading: Boolean = false, ready: Boolean = true, processing: Boolean = false,
    quote: String = "", quoteImage: String? = null, clearQuote: () -> Unit = {},
    attachments: List<Attachment> = emptyList(), onAttachments: (List<Attachment>) -> Unit = {},
    status: @Composable () -> Unit = {}, picker: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> }
) {
    val c = Kitty.colors
    val canSend = !busy && ready && (draft.isNotBlank() || attachments.isNotEmpty())
    var focused by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val border by animateColorAsState(if (focused) c.ink3 else c.line, tween(S.focusMs), label = "输入框边线")
    val inset = S.inputPad + S.line
    val oneLine = maxOf(S.inputMin, with(LocalDensity.current) { S.input.lineHeight.toDp() } + S.inputPad * 2)
    val maxInput = (available / 2 - inset * 2).coerceIn(oneLine, maxOf(oneLine, S.inputMax))
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        // Only supplementary rows scroll away on very short screens. The editor and both
        // buttons are measured first and stay anchored to the lower edge.
        Column(Modifier.heightIn(max = (available - oneLine - inset * 2).coerceAtLeast(Dp.Hairline))
            .verticalScroll(rememberScrollState())) { status() }
        Box(Modifier.fillMaxWidth().dropShadow(S.inputShape, S.inputShadow).background(c.surface, S.inputShape)
            .border(S.line, border, S.inputShape)) {
            Column(Modifier.fillMaxWidth().clip(S.inputShape).padding(S.line)) {
                if (quote.isNotBlank() || attachments.isNotEmpty() || processing) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        if (quote.isNotBlank()) ReplyBar(quote, quoteImage, clearQuote)
                        if (attachments.isNotEmpty()) AttachmentStrip(attachments, quote.isNotBlank(), onAttachments)
                        if (processing) LinearProgressIndicator(Modifier.padding(horizontal = S.stripPad)
                            .fillMaxWidth().height(S.progressLine), color = c.riverText, trackColor = c.line)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(S.inputPad), verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(S.inputGap)) {
                    AttachmentButton(expanded && ready, ready) { expanded = !expanded }
                    BasicTextField(draft, update, Modifier.weight(1f).heightIn(min = oneLine, max = maxInput)
                        .padding(vertical = S.inputPad).onFocusChanged { focused = it.isFocused }
                        .onPreviewKeyEvent { event ->
                            if (event.key == Key.Enter && !event.isShiftPressed && event.type == KeyEventType.KeyDown && canSend) {
                                submit(); true
                            } else false
                        }, enabled = !loading, textStyle = S.input.copy(color = c.ink), cursorBrush = SolidColor(c.riverText),
                        decorationBox = { inner ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (draft.isEmpty()) Text(AppConfig.current.inputPlaceholder, style = S.input, color = c.ink3,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                inner()
                            }
                        })
                    ChatButton(if (busy) "停止生成" else "发送", S.button, busy || canSend, c.river,
                        if (busy) stop else submit) { SendGlyph(busy, c.riverInk) }
                }
            }
            // Anchor to the whole composer, not the plus button below an attachment strip.
            Box(Modifier.offset(x = S.menuLeft, y = S.menuAnchorY)) { picker(expanded && ready) { expanded = false } }
        }
    }
}

@Composable
private fun ReplyBar(quote: String, image: String?, close: () -> Unit) {
    val c = Kitty.colors
    Row(Modifier.fillMaxWidth().padding(start = S.quoteX, end = S.quoteX, top = S.quoteTop)
        .background(c.ink.copy(S.quoteFill), S.quoteShape)
        .padding(start = S.quoteStart, top = S.quotePad, end = S.quotePad, bottom = S.quotePad),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.quoteGap)) {
        MessageGlyph(MessageIcon.Reply, c.ink2, Modifier.size(S.quoteIcon))
        if (image != null) InlineThumbnail(image, "引用图片", Modifier.size(S.quoteThumb).clip(S.quoteThumbShape))
        Text(quote.trim().removePrefix("> "), Modifier.weight(1f), style = S.quoteText, color = c.ink2,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        ChatButton("取消引用", S.quoteClose, onClick = close) {
            MessageGlyph(MessageIcon.Close, c.ink2, Modifier.size(S.quoteCloseIcon))
        }
    }
}

@Composable
private fun Modifier.keyboardOutline(): Modifier {
    val sun = Kitty.colors.sun
    var focused by remember { mutableStateOf(false) }
    return onFocusChanged { focused = it.isFocused }.drawBehind {
        if (focused) {
            val stroke = S.focusStroke.toPx()
            val gap = S.focusOffset.toPx() + stroke / 2
            val radius = if (size.width == size.height) size.height / 2 else S.loginShape.topStart.toPx(size, this)
            drawRoundRect(sun, Offset(-gap, -gap), Size(size.width + gap * 2, size.height + gap * 2),
                CornerRadius(radius + gap), Stroke(stroke))
        }
    }
}

@Composable
internal fun ChatButton(label: String, size: Dp, enabled: Boolean = true, background: Color = Color.Transparent,
                        onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.size(size).keyboardOutline().clip(CircleShape).background(background)
        .kittyClick(enabled, onClick).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Box(Modifier.alpha(if (enabled) 1f else S.disabled)) { content() }
    }
}

@Composable
internal fun PlusGlyph(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        scale(size.minDimension / S.iconGrid, pivot = Offset.Zero) {
            drawLine(color, Offset(4f, 12f), Offset(20f, 12f), S.plusStroke, StrokeCap.Round)
            drawLine(color, Offset(12f, 4f), Offset(12f, 20f), S.plusStroke, StrokeCap.Round)
        }
    }
}

@Composable
private fun SendGlyph(stop: Boolean, color: Color) {
    Canvas(Modifier.size(if (stop) S.stopIcon else S.sendIcon)) {
        scale(size.minDimension / S.iconGrid, pivot = Offset.Zero) {
            if (stop) drawRoundRect(color, Offset(3f, 3f), Size(18f, 18f), CornerRadius(3f))
            else {
                drawLine(color, Offset(12f, 21f), Offset(12f, 3f), S.arrowStroke, StrokeCap.Round)
                drawPath(Path().apply { moveTo(4f, 11f); lineTo(12f, 3f); lineTo(20f, 11f) }, color,
                    style = Stroke(S.arrowStroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}
