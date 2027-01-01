package app.kitty.band

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kitty.ui.Brand
import app.kitty.ui.DeviceStyle
import app.kitty.ui.Kitty
import app.kitty.ui.KittyButton
import app.kitty.ui.KittyHeader
import app.kitty.ui.ShellStyle
import app.kitty.ui.kittyClick

internal object BandStyle {
    val fieldShape = RoundedCornerShape(8.dp)
    val fieldInset = PaddingValues(horizontal = 9.dp, vertical = 6.dp)
    // 13 取自 #shell-box 的字号，行高取 body 的 1.65；单行输入框默认会裁掉行高，所以显式保留。
    val fieldText = DeviceStyle.hint.copy(fontSize = 13.sp, lineHeight = 21.45f.sp,
        lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.None))
    // 11.5 × 1.5
    val smallHint = DeviceStyle.detail.copy(lineHeight = 17.25f.sp)
    const val checkViewport = 24f
    const val checkStroke = 1.8f
    val forgetShape = RoundedCornerShape(9.dp)
    val forgetInset = 14.dp
    val forgetMinHeight = 40.dp
    val arrow = 13.dp
}

/** 手环页：已配对时也可以离线查看本机同步的健康记录。 */
@Composable
fun BandContent(
    state: BandState,
    onBack: () -> Unit,
    onConnect: () -> Unit,
    onSync: () -> Unit,
    onDisconnect: () -> Unit,
    onSearch: () -> Unit,
    onSelect: (String) -> Unit,
    onKey: (String) -> Unit,
    onToggleKey: () -> Unit,
    onForget: () -> Unit,
    onSaveKey: (String) -> Unit = {},
    health: @Composable () -> Unit = {},
) {
    val c = Kitty.colors
    val s = DeviceStyle
    Column(
        Modifier.fillMaxSize().background(c.paper)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        KittyHeader(
            title = "手环", status = state.status, onMenu = onBack, onBack = onBack,
            // 文字和颜色都由 BandPolicy 按同一个状态算出来，断线时不会一个说连着一个变红
            dot = when (state.level) {
                BandLevel.OK -> c.ok
                BandLevel.BUSY -> c.riverText
                BandLevel.BAD -> c.bad
                BandLevel.IDLE -> c.ink3
            },
        )
        Column(Modifier.padding(horizontal = s.horizontal).widthIn(max = s.maxWidth).fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = s.sectionGap),
            ) {
                if (state.paired) {
                    Paired(state, onConnect, onSync, onDisconnect, onKey, onToggleKey, onSaveKey)
                    Spacer(Modifier.height(s.sectionGap))
                    health()
                    HorizontalDivider(thickness = s.line, color = c.line)
                    ForgetRow(onForget)
                } else {
                    Pairing(state, onConnect, onSearch, onSelect, onKey, onToggleKey)
                }
            }
        }
    }
}

/** 密钥输入行：默认是密码圆点，右边一个显示/隐藏。 */
@Composable
private fun KeyField(state: BandState, onKey: (String) -> Unit, onToggleKey: () -> Unit) {
    val c = Kitty.colors
    val s = DeviceStyle
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(s.gap)) {
        BasicTextField(
            state.key, onKey,
            Modifier.weight(1f).background(c.surface, BandStyle.fieldShape)
                .border(s.line, if (focused) c.river else c.line, BandStyle.fieldShape).padding(BandStyle.fieldInset),
            singleLine = true, cursorBrush = SolidColor(c.riverText),
            textStyle = BandStyle.fieldText.copy(color = c.ink),
            visualTransformation = if (state.showKey) VisualTransformation.None else PasswordVisualTransformation(),
            interactionSource = source,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    if (state.key.isEmpty()) Text("0x 开头的 32 位十六进制", style = BandStyle.fieldText, color = c.ink3)
                    inner()
                }
            },
        )
        KittyButton(if (state.showKey) "隐藏" else "显示", onToggleKey)
    }
}

@Composable
private fun Pairing(
    state: BandState, onConnect: () -> Unit, onSearch: () -> Unit,
    onSelect: (String) -> Unit, onKey: (String) -> Unit, onToggleKey: () -> Unit,
) {
    val c = Kitty.colors
    val s = DeviceStyle
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(s.gap)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("选择手环", Modifier.weight(1f), color = c.ink, style = s.heading)
            KittyButton("重新查找", onSearch)
        }
        if (state.candidates.isEmpty()) {
            Text(
                if (state.noPermission) {
                    "还没允许“附近设备”权限，看不到系统里已配对的手环。点“重新查找”会再问一次；" +
                        "不再弹的话，请到系统设置里给${Brand.current.phoneAppName}打开这项权限。"
                } else {
                    "没找到已配对的小米手环。请先在系统蓝牙里和手环配对，再回来重新查找。"
                },
                color = c.ink3, style = s.hint,
            )
        }
        state.candidates.forEachIndexed { index, band ->
            if (index > 0) HorizontalDivider(thickness = s.line, color = c.line)
            Row(
                Modifier.fillMaxWidth().heightIn(min = s.rowMinHeight).kittyClick { onSelect(band.address) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(s.rowGap),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(band.name, color = c.ink, style = s.name, maxLines = s.nameLines, overflow = TextOverflow.Ellipsis)
                    Text(band.address, color = c.ink2, style = s.detail)
                }
                Box(Modifier.size(s.iconSize)) {
                    if (band.address == state.selected) BandCheck(c.riverText)
                }
            }
        }
        Text("配对密钥", color = c.ink, style = s.heading)
        KeyField(state, onKey, onToggleKey)
        val malformed = state.key.isNotBlank() && !BandState.validKey(state.key)
        Text(
            if (malformed) "密钥应为 32 位十六进制"
            else "在 Gadgetbridge 的设备设置里找：\nAuthentication settings → Auth Key",
            color = if (malformed) c.bad else c.ink3, style = BandStyle.smallHint,
        )
        // 点了就先把手环和密钥存下来，再去鉴权（照 Gadgetbridge 存 authkey 的做法）
        KittyButton("连接并保存", onConnect, primary = true,
            enabled = state.selected != null && state.key.isNotBlank() && !malformed)
    }
}

@Composable
private fun Paired(
    state: BandState, onConnect: () -> Unit, onSync: () -> Unit, onDisconnect: () -> Unit,
    onKey: (String) -> Unit, onToggleKey: () -> Unit, onSaveKey: (String) -> Unit,
) {
    val c = Kitty.colors
    val s = DeviceStyle
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(s.smallGap)) {
        Text(state.name, color = c.ink, style = s.name)
        Text(if (state.synced.isEmpty()) "还没同步过" else "上次同步 ${state.synced}", color = c.ink2, style = s.detail)
        Row(horizontalArrangement = Arrangement.spacedBy(s.gap)) {
            when {
                state.connected -> {
                    KittyButton(if (state.syncing) "正在同步…" else "同步", onSync, enabled = !state.syncing, primary = true)
                    KittyButton("断开", onDisconnect)
                }
                // 还想连着（连接中、重连中、等蓝牙）：归常驻服务管，这里的「断开」只是取消
                state.wanted -> {
                    KittyButton(
                        when {
                            state.reconnecting -> "正在重连…"
                            state.waitingBluetooth -> "等蓝牙打开…"
                            else -> "正在连接…"
                        }, {}, enabled = false, primary = true,
                    )
                    KittyButton("断开", onDisconnect)
                }
                else -> KittyButton("连接", onConnect, primary = true)
            }
        }
        if (state.connected) state.monitoring?.let { Text(it, color = c.ink2, style = s.detail) }
        if (state.authFailed) {
            // 配过对的手环鉴权没过：还是配过对的，在这里改密钥
            Text("密钥不对。在 Gadgetbridge 的设备设置里核对 Authentication settings → Auth Key，填对后保存。", color = c.ink2, style = s.hint)
            KeyField(state, onKey, onToggleKey)
            val malformed = state.key.isNotBlank() && !BandState.validKey(state.key)
            if (malformed) Text("密钥应为 32 位十六进制", color = c.bad, style = BandStyle.smallHint)
            KittyButton("保存密钥并重连", { onSaveKey(state.key) }, primary = true, enabled = state.key.isNotBlank() && !malformed)
        }
        state.error?.let { BandError(it) }
    }
}

@Composable
private fun BandError(message: String) {
    val c = Kitty.colors
    val s = DeviceStyle
    Text(
        message, color = c.bad, style = s.hint,
        modifier = Modifier.fillMaxWidth().background(c.bad.copy(alpha = s.errorFillAlpha), s.errorShape)
            .border(s.line, c.bad.copy(alpha = s.errorLineAlpha), s.errorShape)
            .padding(horizontal = s.errorHorizontal, vertical = s.errorVertical),
    )
}

@Composable
private fun ForgetRow(onForget: () -> Unit) {
    val c = Kitty.colors
    val b = BandStyle
    Row(
        Modifier.fillMaxWidth().heightIn(min = b.forgetMinHeight).clip(b.forgetShape)
            .kittyClick(onClick = onForget).padding(horizontal = b.forgetInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("更换手环或密钥", Modifier.weight(1f), color = c.ink2, style = ShellStyle.drawerText)
        Canvas(Modifier.size(b.arrow)) {
            val scale = size.width / 24f
            drawPath(Path().apply { moveTo(9f, 5f); lineTo(16f, 12f); lineTo(9f, 19f) }, c.ink3,
                style = Stroke(1.8f * scale, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/** 选中标记：18 的线稿对勾。 */
@Composable
private fun BandCheck(color: Color) {
    val s = DeviceStyle
    Canvas(Modifier.size(s.iconSize)) {
        scale(size.width / BandStyle.checkViewport, pivot = Offset.Zero) {
            drawPath(Path().apply { moveTo(5f, 12.5f); lineTo(10f, 17.5f); lineTo(19f, 7f) }, color,
                style = Stroke(BandStyle.checkStroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
