package app.kitty.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView
import app.kitty.terminal.runtime.TerminalService
import app.kitty.terminal.runtime.TerminalService.State
import app.kitty.ui.*

@Composable
fun TerminalScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val bridge = remember(context) { TerminalBridge(context) }
    DisposableEffect(bridge) {
        bridge.connect()
        onDispose { bridge.disconnect() }
    }
    TerminalContent(onBack) {
        when (val state = bridge.state) {
            is State.Active -> key(state.session) {
                val colors = Kitty.colors
                val fontPx = with(LocalDensity.current) { TerminalStyle.gridText.fontSize.roundToPx() }
                TerminalPane(bridge.ctrl, bridge.alt, bridge::key) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { bridge.createView(it, state.session, fontPx) },
                        onReset = null,
                        onRelease = bridge::release,
                        update = { bridge.setColors(it, colors) },
                    )
                }
            }
            is State.Starting -> TerminalMessage(state.message)
            is State.Exited -> TerminalMessage("会话已结束（退出码 ${state.code}）", "重新打开终端", bridge::connect)
            is State.Failed -> TerminalMessage("终端启动失败\n${state.reason}", "重试", bridge::connect, failed = true)
        }
    }
}

@Composable
internal fun TerminalContent(onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().background(Kitty.colors.paper)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
    ) {
        KittyHeader(title = "终端", status = null, onMenu = onBack, compact = true, onBack = onBack)
        content()
    }
}

@Composable
internal fun ColumnScope.TerminalPane(
    ctrl: Boolean, alt: Boolean, onKey: (String) -> Unit, grid: @Composable () -> Unit,
) {
    val s = TerminalStyle
    Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = s.gridHorizontal, vertical = s.gridVertical)) {
        grid()
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth().background(Kitty.colors.side)
            .padding(horizontal = s.keyBarHorizontal, vertical = s.keyBarVertical),
    ) {
        val minKey = with(LocalDensity.current) { s.keyMinWidth.toDp() }
        val minRow = minKey * shortcuts.size + s.keyGap * shortcuts.lastIndex
        Row(
            Modifier.horizontalScroll(rememberScrollState()).width(maxOf(maxWidth, minRow)),
            horizontalArrangement = Arrangement.spacedBy(s.keyGap),
        ) {
            shortcuts.forEach { (label, description) ->
                val active = (label == "Ctrl" && ctrl) || (label == "Alt" && alt)
                Shortcut(label, description, active, Modifier.weight(1f)) { onKey(label) }
            }
        }
    }
}

private val shortcuts = listOf(
    "Esc" to "退出键", "Tab" to "制表键", "Ctrl" to "控制键", "Alt" to "交替键",
    "←" to "向左", "↑" to "向上", "↓" to "向下", "→" to "向右", "粘贴" to "粘贴",
)

@Composable
private fun Shortcut(label: String, description: String, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val s = TerminalStyle
    val c = Kitty.colors
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val foreground = if (active) c.riverInk else c.ink
    Box(
        modifier.height(s.keyHeight)
            .drawBehind {
                if (focused) {
                    val stroke = s.focusWidth.toPx()
                    val outset = s.focusOffset.toPx() + stroke / 2
                    drawRoundRect(
                        c.sun, Offset(-outset, -outset), Size(size.width + outset * 2, size.height + outset * 2),
                        CornerRadius(s.keyRadius.toPx() + outset), style = Stroke(stroke),
                    )
                }
            }
            .background(if (active) c.river else c.surface, s.keyShape)
            .then(if (pressed) Modifier.background(c.ink.copy(alpha = s.pressedAlpha), s.keyShape) else Modifier)
            .semantics {
                contentDescription = description
                if (label == "Ctrl" || label == "Alt") selected = active
            }
            .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val rotation = s.arrowRotation[label]
        if (rotation == null) {
            Text(label, Modifier.clearAndSetSemantics {}, color = foreground, style = s.keyText, maxLines = 1)
        } else {
            Canvas(Modifier.size(s.iconSize).rotate(rotation)) {
                scale(size.width / s.iconViewport, pivot = Offset.Zero) {
                    drawPath(s.arrow, foreground, style = Stroke(s.iconStroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.TerminalMessage(
    message: String, action: String? = null, onClick: () -> Unit = {}, failed: Boolean = false,
) {
    val c = Kitty.colors
    val s = TerminalStyle
    Column(
        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(s.messagePadding),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(s.messageGap, Alignment.CenterVertically),
    ) {
        if (action == null) {
            CircularProgressIndicator(Modifier.size(s.progressSize), color = c.riverText, strokeWidth = s.progressStroke)
        }
        Text(message, color = if (failed) c.bad else c.ink2, style = s.message)
        if (action != null) KittyButton(text = action, onClick = onClick)
    }
}

/** UI-only callbacks are removed on disposal; the foreground service keeps its session. */
private class TerminalBridge(private val context: Context) : TermuxTerminalViewClientBase(),
    ServiceConnection, TerminalService.Listener {
    var state by mutableStateOf<State>(State.Starting("正在连接终端…"))
        private set
    var ctrl by mutableStateOf(false)
        private set
    var alt by mutableStateOf(false)
        private set
    private var bound = false
    private var connection: TerminalService.Connection? = null
    private var view: TerminalView? = null
    private var palette: KittyColors? = null
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    fun connect() {
        state = State.Starting("正在连接终端…")
        val intent = Intent(context, TerminalService::class.java)
        try {
            context.startForegroundService(intent)
            if (!bound) bound = context.bindService(intent, this, Context.BIND_AUTO_CREATE)
            check(bound) { "无法连接终端服务" }
        } catch (e: RuntimeException) {
            state = State.Failed(e.message ?: "无法启动服务")
        }
    }

    fun disconnect() {
        connection?.detach(this)
        connection = null
        if (bound) context.unbindService(this)
        bound = false
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        connection = (service as TerminalService.Connection).also { it.attach(this) }
    }

    override fun onServiceDisconnected(name: ComponentName) {
        disconnect()
        state = State.Failed("终端服务已断开")
    }

    override fun stateChanged(state: State) { this.state = state }
    override fun screenUpdated() {
        view?.let {
            it.setBackgroundColor(it.mTermSession.emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND])
            it.onScreenUpdated()
        }
    }

    fun createView(context: Context, session: TerminalSession, fontSize: Int): TerminalView {
        val terminal = TerminalView(context, null)
        view = terminal
        palette = null
        terminal.setTerminalViewClient(this)
        terminal.isFocusable = true
        terminal.isFocusableInTouchMode = true
        terminal.setTextSize(fontSize)
        terminal.attachSession(session)
        terminal.post { if (terminal.isAttachedToWindow) terminal.requestFocus() }
        return terminal
    }

    fun setColors(terminal: TerminalView, colors: KittyColors) {
        if (palette == colors) return
        palette = colors
        val defaults = TerminalColors.COLOR_SCHEME.mDefaultColors
        defaults[TextStyle.COLOR_INDEX_BACKGROUND] = colors.paper.toArgb()
        defaults[TextStyle.COLOR_INDEX_FOREGROUND] = colors.ink.toArgb()
        defaults[TextStyle.COLOR_INDEX_CURSOR] = colors.riverText.toArgb()
        colors.ansi.forEachIndexed { index, color -> defaults[index] = color.toArgb() }
        terminal.mTermSession.emulator.mColors.reset()
        terminal.setBackgroundColor(colors.paper.toArgb())
        terminal.invalidate()
    }

    fun release(terminal: TerminalView) {
        terminal.stopTextSelectionMode()
        if (view === terminal) view = null
        ctrl = false
        alt = false
    }

    override fun onSingleTapUp(e: MotionEvent) {
        val terminal = view ?: return
        terminal.requestFocus()
        terminal.post {
            if (terminal.isAttachedToWindow) {
                context.getSystemService(InputMethodManager::class.java)?.showSoftInput(terminal, 0)
            }
        }
    }

    override fun shouldEnforceCharBasedInput() = true
    override fun readControlKey() = ctrl.also { ctrl = false }
    override fun readAltKey() = alt.also { alt = false }

    fun key(label: String) {
        val terminal = view ?: return
        terminal.requestFocus()
        val code = when (label) {
            "Ctrl" -> { ctrl = !ctrl; return }
            "Alt" -> { alt = !alt; return }
            "粘贴" -> return paste()
            "Esc" -> KeyEvent.KEYCODE_ESCAPE
            "Tab" -> KeyEvent.KEYCODE_TAB
            "←" -> KeyEvent.KEYCODE_DPAD_LEFT
            "↑" -> KeyEvent.KEYCODE_DPAD_UP
            "↓" -> KeyEvent.KEYCODE_DPAD_DOWN
            "→" -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> return
        }
        terminal.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))
        terminal.onKeyUp(code, KeyEvent(KeyEvent.ACTION_UP, code))
    }

    override fun copy(text: String) {
        if (view?.hasWindowFocus() == true) clipboard?.setPrimaryClip(ClipData.newPlainText("终端", text))
    }

    override fun paste() {
        val terminal = view ?: return
        if (!terminal.hasWindowFocus()) return
        val clip = clipboard?.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).text ?: return
        terminal.mTermSession.emulator.paste(text.toString())
    }
}
