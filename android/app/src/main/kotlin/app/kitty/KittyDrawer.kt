package app.kitty

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import app.kitty.chat.AppConfig
import app.kitty.chat.ConfigAvatar
import app.kitty.chat.ChatModel
import app.kitty.chat.Conversation
import app.kitty.chat.RemoteComputer
import app.kitty.chat.remoteComputers
import app.kitty.chat.VaultPanel
import app.kitty.ui.*
import app.kitty.ui.ShellStyle as S

@Composable
internal fun KittyDrawer(model: ChatModel, onTerminal: () -> Unit, onDevice: () -> Unit, onBand: () -> Unit,
                         content: @Composable (open: () -> Unit) -> Unit) {
    val c = Kitty.colors
    val focus = LocalFocusManager.current
    val state = rememberLazyListState()
    var tools by remember { mutableStateOf(false) }
    val close = { model.sidebar = false }
    val show = model.sidebar
    val reveal by animateFloatAsState(if (show) 1f else 0f,
        animationSpec = tween(S.drawerMs, easing = CubicBezierEasing(.2f, .8f, .2f, 1f)), label = "会话抽屉")
    Box(Modifier.fillMaxSize().background(c.paper)) {
        Box(if (show) Modifier.clearAndSetSemantics {} else Modifier) {
            content { focus.clearFocus(); tools = false; model.sidebar = true }
        }
        if (show || reveal > 0f) {
            var rename by remember { mutableStateOf<Conversation?>(null) }
            var delete by remember { mutableStateOf<Conversation?>(null) }
            var exit by remember { mutableStateOf(false) }
            val client = model.api?.takeIf { model.authenticated && !model.disconnected }
            val count = model.onlineComputers.takeIf { client != null }
            var computers by remember(client, count) { mutableStateOf(emptyList<RemoteComputer>()) }
            LaunchedEffect(show, client, count) {
                if (show && client != null) computers = remoteComputers(count) { client.request(it) }
            }
            val footer: @Composable () -> Unit = {
                DrawerFooter({ model.vaultOpen = true }, { exit = true }, count, computers)
            }
            DrawerSheet(reveal, close) {
                if (tools) DrawerTools(
                    onBack = { tools = false },
                    onTerminal = { close(); onTerminal() },
                    onDevice = { close(); onDevice() },
                    onBand = { close(); onBand() },
                    footer = footer)
                else DrawerContent(
                    list = state, sessions = model.sessions, current = model.sid, enabled = !model.locked,
                    onIdentity = { tools = true },
                    onNewChat = { close(); model.open(null) }, onOpen = { close(); model.open(it) },
                    onRename = { rename = it }, onDelete = { delete = it },
                    footer = footer)
            }
            rename?.let { item -> KittyEditDialog("重命名会话", item.title, false, { rename = null }) {
                model.rename(item, it); rename = null
            } }
            delete?.let { item -> KittyConfirm("删除会话", "删除“${item.title}”后，网页版也会同步删除。", "删除", { delete = null }) {
                model.delete(item); delete = null
            } }
            if (exit) KittyConfirm("退出登录", "确定退出当前账号吗？", "退出登录", { exit = false }) {
                exit = false; model.logout()
            }
        }
        // 「MCP 与保险柜」管理页盖在最上面（自己的窗口），侧栏留着不动，关掉它就回到侧栏——和网页一样
        model.api?.let { client ->
            if (model.vaultOpen) VaultPanel(client.base, client.token,
                onAuthExpired = { if (model.api === client) model.logout(expired = true) },
                onDismiss = { model.vaultOpen = false })
        }
    }
    BackHandler(show) { if (tools) tools = false else close() }
}

/** 遮罩加面板。预览直接传 reveal = 1，不经过动画和 ChatModel。 */
@Composable
internal fun DrawerSheet(reveal: Float, onClose: () -> Unit, body: @Composable () -> Unit) {
    val c = Kitty.colors
    Box(Modifier.fillMaxSize().background(c.mask.copy(S.drawerScrim * reveal))
        .clickable(interactionSource = null, indication = null, onClickLabel = "关闭侧栏", onClick = onClose))
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
        val width = minOf(maxWidth * S.drawerFraction, S.drawerWidth)
        Box(Modifier.width(width).fillMaxHeight().graphicsLayer { translationX = (reveal - 1f) * size.width }
            .dropShadow(RectangleShape, S.drawerShadow).background(c.side)
            .drawBehind { val x = size.width - S.line.toPx() / 2; drawLine(c.line, Offset(x,0f),Offset(x,size.height),S.line.toPx()) }
            .semantics { paneTitle = "会话" }
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical))) { body() }
    }
}

private val DrawerSlot = S.headerSlot - S.drawerX

@Composable
internal fun DrawerContent(list: LazyListState, sessions: List<Conversation>, current: String?, enabled: Boolean,
                            onIdentity: () -> Unit, onNewChat: () -> Unit, onOpen: (String) -> Unit,
                            onRename: (Conversation) -> Unit, onDelete: (Conversation) -> Unit,
                            footer: @Composable () -> Unit) {
    val c = Kitty.colors
    val top: @Composable () -> Unit = {
        // 与 KittyHeader 同结构：槽位 34 加上下内距 8，下面的分隔线才和顶栏分隔线等高。
        Row(Modifier.fillMaxWidth().padding(start = DrawerSlot).clip(S.actionShape).kittyClick(onClick = onIdentity)
            .padding(vertical = S.headerInset),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.headerGap)) {
            Box(Modifier.size(S.headerTarget), contentAlignment = Alignment.Center) {
                ConfigAvatar(Modifier.size(S.drawerIdentity))
            }
            Column {
                Text(AppConfig.current.assistantName, style = S.drawerName, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                AppConfig.current.assistantTagline.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = S.drawerHint, color = c.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        KittyDivider(); Spacer(Modifier.height(S.menuInset))
        Row(Modifier.fillMaxWidth().heightIn(min = S.drawerRow).clip(S.editorShape)
            .kittyClick(enabled, onNewChat).padding(horizontal = S.itemX),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.headerInset)) {
            Icon(painterResource(R.drawable.write), null, Modifier.size(S.drawerIcon), tint = c.riverText)
            Text("新对话", style = S.drawerText, fontWeight = FontWeight.SemiBold, color = c.ink)
        }
        Spacer(Modifier.height(S.menuInset))
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(start = S.drawerX, end = S.drawerX, bottom = S.drawerX)) {
        val short = maxHeight < S.drawerShort
        Column(Modifier.fillMaxSize()) {
            if (!short) top()
            LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(S.drawerRowGap)) {
                if (short) item { Column { top() } }
                items(sessions, key = { "session:${it.id}" }) { item ->
                    SessionItem(item, item.id == current, enabled, { onOpen(item.id) },
                        { onRename(item) }, { onDelete(item) })
                }
                if (short) item { Column { footer() } }
            }
            if (!short) footer()
        }
    }
}

/** 头像行后面的小页：返回、终端、设备、手环。与列表共用面板和底部图标行。 */
@Composable
internal fun DrawerTools(onBack: () -> Unit, onTerminal: () -> Unit, onDevice: () -> Unit, onBand: () -> Unit,
                         footer: @Composable () -> Unit) {
    val c = Kitty.colors
    val head: @Composable ColumnScope.() -> Unit = {
        Row(Modifier.fillMaxWidth().padding(start = DrawerSlot).padding(vertical = S.headerInset),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.headerGap)) {
            KittyBackButton(onBack)
            Column {
                Text(AppConfig.current.assistantName, style = S.drawerName, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // 只为和身份行等高，让分隔线继续对齐顶栏；不显示也不读屏。
                if (AppConfig.current.assistantTagline.isNotBlank()) Text(AppConfig.current.assistantTagline,
                    style = S.drawerHint, color = Color.Transparent, maxLines = 1, modifier = Modifier.clearAndSetSemantics {})
            }
        }
        KittyDivider(); Spacer(Modifier.height(S.menuInset))
        ToolRow(Page.TERMINAL.icon, Page.TERMINAL.label, onTerminal)
        ToolRow(Page.DEVICE.icon, Page.DEVICE.label, onDevice)
        ToolRow(Page.BAND.icon, Page.BAND.label, onBand)
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(start = S.drawerX, end = S.drawerX, bottom = S.drawerX)) {
        val short = maxHeight < S.drawerShort
        if (short) Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { head(); footer() }
        else Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f)) { head() }
            footer()
        }
    }
}

@Composable
private fun ToolRow(icon: Int, label: String, onClick: () -> Unit) {
    val c = Kitty.colors
    Row(Modifier.fillMaxWidth().heightIn(min = S.drawerRow).clip(S.actionShape)
        .kittyClick(onClick = onClick).padding(horizontal = S.itemX),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.headerInset)) {
        Icon(painterResource(icon), null, Modifier.size(S.drawerIcon), tint = c.ink2)
        Text(label, Modifier.weight(1f), style = S.drawerText, color = c.ink2)
    }
}

/** 远程电脑只读，设备多时只滚动名单，不把底部按钮挤出侧栏。 */
@Composable
internal fun DrawerFooter(onVault: () -> Unit, onLogout: () -> Unit, onlineCount: Int?, computers: List<RemoteComputer>) {
    val c = Kitty.colors
    Column {
        KittyDivider(); Spacer(Modifier.height(S.menuInset))
        Row(Modifier.fillMaxWidth().padding(start = DrawerSlot, end = S.itemX),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.headerGap)) {
            Box(Modifier.size(S.headerTarget), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(S.drawerGear)) {
                    val u = size.width / 24
                    drawRoundRect(c.ink2, Offset(4*u, 5*u), Size(16*u, 11*u), CornerRadius(2*u), style = Stroke(1.8f*u))
                    drawLine(c.ink2, Offset(2.5f*u, 19*u), Offset(21.5f*u, 19*u), 1.8f*u, StrokeCap.Round)
                }
            }
            Text("远程电脑", Modifier.weight(1f), style = S.drawerText, color = c.ink)
            val status = when (onlineCount) {
                null -> "状态未知"
                0 -> "${AppConfig.current.assistantName}插件离线"
                1 -> "${AppConfig.current.assistantName}插件在线"
                else -> "$onlineCount 台在线"
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.menuInset)) {
                val online = onlineCount != null && onlineCount > 0
                Canvas(Modifier.size(S.headerInset)) {
                    if (online) drawCircle(c.ok.copy(alpha = .22f), size.width * .8f)
                    drawCircle(if (online) c.ok else c.ink3, size.width * .43f)
                }
                Text(status, style = S.drawerHint, color = c.ink2)
            }
        }
        if (computers.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().heightIn(max = S.drawerRow * 2).verticalScroll(rememberScrollState())
                .padding(start = DrawerSlot + S.headerTarget + S.headerGap, end = S.itemX, bottom = S.menuInset)) {
                for (computer in computers) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.headerInset)) {
                        Text(computer.name, Modifier.weight(1f), style = S.drawerText, color = c.ink2,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (computers.size > 1 && computer.online != null) {
                            Text(if (computer.online) "在线" else "离线", style = S.drawerHint,
                                color = if (computer.online) c.ok else c.ink2)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            FootIcon(R.drawable.key, "MCP 与保险柜", Modifier.padding(start = DrawerSlot), onVault)
            FootIcon(R.drawable.logout, "退出登录", Modifier.padding(end = DrawerSlot), onLogout)
        }
    }
}

@Composable
private fun FootIcon(icon: Int, label: String, outer: Modifier, onClick: () -> Unit) {
    Box(outer.size(S.headerTarget).clip(S.actionShape).semantics { contentDescription = label }
        .kittyClick(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, Modifier.size(S.drawerGear), tint = Kitty.colors.ink2)
    }
}

@Composable
private fun SessionItem(item: Conversation, active: Boolean, enabled: Boolean, open: () -> Unit,
                        rename: () -> Unit, delete: () -> Unit) {
    val c = Kitty.colors
    var more by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = S.drawerRow).clip(S.actionShape)
        .background(if (active) c.ink.copy(S.drawerSelected) else Color.Transparent)
        .drawBehind {
            if (active) {
                val x = S.drawerActive.toPx() / 2
                drawLine(c.sun, Offset(x, S.drawerVertical.toPx()), Offset(x, size.height - S.drawerVertical.toPx()), 2 * x, StrokeCap.Round)
            }
        }.kittyClick(enabled, open).padding(start = S.itemX), verticalAlignment = Alignment.CenterVertically) {
        Text(item.title, Modifier.weight(1f), color = if (active) c.ink else c.ink2, style = S.drawerText,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box {
            Box(Modifier.size(S.headerTarget).clip(S.actionShape).semantics { contentDescription = "会话操作" }
                .kittyClick(enabled) { more = true }, contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(S.drawerIcon)) {
                    for (x in 1..3) drawCircle(c.ink3, size.width / 14, Offset(size.width * x / 4, center.y))
                }
            }
            KittyPopup(more, { more = false }, S.menuWidth) {
                KittyMenuItem("重命名", { more = false; rename() }, compact = true)
                KittyMenuItem("删除", { more = false; delete() }, compact = true, danger = true)
            }
        }
    }
}
