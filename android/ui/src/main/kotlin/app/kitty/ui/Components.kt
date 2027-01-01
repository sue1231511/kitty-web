package app.kitty.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import app.kitty.ui.ShellStyle as S

@Composable
fun Modifier.kittyClick(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    return background(if (pressed) Kitty.colors.ink.copy(S.pressed) else Color.Transparent)
        .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
}

@Composable
fun KittyHeader(title: String, status: String?, onMenu: () -> Unit, dot: Color? = null,
                compact: Boolean = false, actions: @Composable RowScope.() -> Unit = {},
                onBack: (() -> Unit)? = null) {
    val c = Kitty.colors
    BoxWithConstraints(Modifier.fillMaxWidth().background(c.paper)) {
        val titleWidth = maxWidth * S.maxTitle
        Column {
            Row(Modifier.fillMaxWidth().then(if (compact) Modifier.heightIn(min = S.headerCompact)
                else Modifier.padding(vertical = S.headerInset)).padding(start = S.headerSlot, end = S.headerGap),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.headerGap)) {
                if (onBack != null) KittyBackButton(onBack)
                else Box(Modifier.size(S.headerTarget).clip(S.actionShape).kittyClick(onClick = onMenu)
                    .semantics { contentDescription = "打开侧栏" }, contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(S.menuIcon)) {
                        val scale = size.width / 24f
                        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(c.ink2,
                            Offset(x1 * scale, y1 * scale), Offset(x2 * scale, y2 * scale), S.menuStroke * scale, StrokeCap.Round)
                        line(4f, 7f, 20f, 7f); line(4f, 12f, 14f, 12f); line(4f, 17f, 20f, 17f)
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(title, Modifier.widthIn(max = titleWidth), style = S.title, color = c.ink,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (status != null) Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(S.statusGap)) {
                        if (dot != null) Canvas(Modifier.size(S.statusSize)) {
                            if (dot == c.riverText) drawCircle(dot.copy(.2f), size.width)
                            drawCircle(dot)
                        }
                        Text(status, style = S.status, color = if (dot == c.ink3) c.ink3 else c.ink2,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                actions()
            }
            KittyDivider()
        }
    }
}

/** 顶栏与侧栏小页共用的返回键：34 的槽位里一枚 22 线稿箭头。 */
@Composable
fun KittyBackButton(onBack: () -> Unit) {
    val c = Kitty.colors
    Box(Modifier.size(S.headerTarget).clip(S.actionShape).kittyClick(onClick = onBack)
        .semantics { contentDescription = "返回" }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(S.menuIcon)) {
            val scale = size.width / 24f
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(c.ink2,
                Offset(x1 * scale, y1 * scale), Offset(x2 * scale, y2 * scale), S.menuStroke * scale, StrokeCap.Round)
            line(19f, 12f, 5f, 12f); line(12f, 5f, 5f, 12f); line(12f, 19f, 5f, 12f)
        }
    }
}

@Composable
fun KittyDivider() = Spacer(Modifier.fillMaxWidth().height(S.line).background(Kitty.colors.line))

@Composable
fun KittyButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier,
                enabled: Boolean = true, primary: Boolean = false, danger: Boolean = false) {
    val c = Kitty.colors
    val bg = when { danger -> c.bad.copy(S.errorFill); primary -> c.river; else -> Color.Transparent }
    val fg = when { danger -> c.bad; primary -> c.riverInk; else -> c.riverText }
    Box(modifier.alpha(if (enabled) 1f else S.disabled).clip(S.actionShape).background(bg)
        .then(if (danger) Modifier.border(S.line, c.bad.copy(S.errorLine), S.actionShape) else Modifier)
        .kittyClick(enabled, onClick).padding(S.actionInset), contentAlignment = Alignment.Center) {
        Text(text, color = fg, style = S.action)
    }
}

@Composable
fun KittyPopup(expanded: Boolean, onDismiss: () -> Unit, minWidth: Dp, content: @Composable ColumnScope.() -> Unit) {
    if (!expanded) return
    val c = Kitty.colors
    // 卡片四周先让出阴影要用的出血，定位时再扣掉，卡片落点和不留出血时一样。
    val density = androidx.compose.ui.platform.LocalDensity.current
    val left = with(density) { S.menuBleedLeft.roundToPx() }
    val top = with(density) { S.menuBleedTop.roundToPx() }
    val right = with(density) { S.menuBleedRight.roundToPx() }
    val bottom = with(density) { S.menuBleedBottom.roundToPx() }
    val margin = with(density) { S.menuInset.roundToPx() }
    val position = remember(margin, left, top, right, bottom) { object : PopupPositionProvider {
        override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                                       popupContentSize: IntSize): IntOffset {
            val width = popupContentSize.width - left - right
            val height = popupContentSize.height - top - bottom
            val maxX = windowSize.width - width - margin
            val maxY = windowSize.height - height - margin
            val x = if (anchorBounds.left <= maxX) anchorBounds.left else anchorBounds.right - width
            val above = anchorBounds.top - height - margin
            val y = if (above >= margin) above else anchorBounds.bottom + margin
            return IntOffset(x.coerceIn(margin, maxOf(margin, maxX)) - left, y.coerceIn(margin, maxOf(margin, maxY)) - top)
        }
    } }
    Popup(position, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        val fraction = remember { Animatable(0f) }
        LaunchedEffect(Unit) { fraction.animateTo(1f, tween(S.menuMs, easing = LinearOutSlowInEasing)) }
        Box(Modifier.graphicsLayer {
            // 上下出血不一样多，缩放仍以卡片自己的中心为准。
            val pivot = if (size.height > 0f) (top + (size.height - top - bottom) / 2f) / size.height else .5f
            transformOrigin = TransformOrigin(.5f, pivot)
            alpha = fraction.value
            scaleX = .96f + fraction.value * .04f; scaleY = scaleX
            translationY = S.menuShift.toPx() * (1f - fraction.value)
        }.padding(start = S.menuBleedLeft, top = S.menuBleedTop, end = S.menuBleedRight, bottom = S.menuBleedBottom)) {
            Column(Modifier.widthIn(min = minWidth).width(IntrinsicSize.Max).menuCardShadow()
                .background(c.surface, S.menuShape)
                .border(S.line, c.line, S.menuShape).padding(S.menuInset).verticalScroll(rememberScrollState()), content = content)
        }
    }
}

/**
 * 照 CSS 的 box-shadow 叠出一片柔影（数值取自 [ShellStyle.menuShadowColor] 一组）。系统投影做不出负的扩张，
 * 同样的数值会糊成一大块灰。阴影形状是卡片按 spread 收缩、再向下挪过的圆角矩形，边缘按 blur 的高斯逐层变淡。
 * 阴影画在卡片外面：用它的地方要按 [ShellStyle.menuBleedLeft] 一组留出出血，否则会被窗口裁掉。
 */
fun Modifier.menuCardShadow(shape: RoundedCornerShape = S.menuShape): Modifier = drawBehind {
    val sigma = S.menuShadowBlur.toPx() / 2
    val inset = S.menuShadowSpread.toPx()
    val width = size.width - 2 * inset
    val height = size.height - 2 * inset
    if (width <= 0f || height <= 0f) return@drawBehind
    val radius = shape.topStart.toPx(size, this) - inset
    val step = sigma / 4
    val reach = Math.round(2.5 * sigma / step).toInt()
    val originY = inset + S.menuShadowY.toPx()
    var covered = 0f
    for (i in -reach..reach) {
        val grow = i * step
        val w = width - 2 * grow
        val h = height - 2 * grow
        if (w <= 0f || h <= 0f) continue
        // 高斯模糊后的台阶：形状外 grow 处剩 erfc 的一半，形状里面相应补足。
        val target = S.menuShadowAlpha * blurCoverage(-grow.toDouble(), S.menuShadowBlur.toPx().toDouble())
        val layer = ((target - covered) / (1 - covered)).coerceAtLeast(0f)
        drawRoundRect(S.menuShadowColor.copy(alpha = layer), Offset(inset + grow, originY + grow), Size(w, h),
            CornerRadius((radius - grow).coerceAtLeast(0f)))
        covered += (1 - covered) * layer
    }
}

/** 一个实心形状按 CSS 的 blur 模糊后，形状外 distance 处还剩多少（0 到 0.5）；CSS 的 blur 是高斯的 2σ。 */
fun blurCoverage(distance: Double, blur: Double): Float = (erfc(distance / (blur / 2 * Math.sqrt(2.0))) / 2).toFloat()

// Abramowitz & Stegun 7.1.26，绝对误差 1.5e-7，画阴影够用。
private fun erfc(x: Double): Double {
    val z = Math.abs(x)
    val t = 1 / (1 + 0.3275911 * z)
    val y = (((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592)
        * t * Math.exp(-z * z))
    return if (x >= 0) y else 2 - y
}

@Composable
fun KittyMenuItem(text: String, onClick: () -> Unit, icon: (@Composable () -> Unit)? = null,
                  compact: Boolean = false, danger: Boolean = false) {
    val c = Kitty.colors
    Row(Modifier.fillMaxWidth().clip(S.itemShape).kittyClick(onClick = onClick)
        .padding(horizontal = S.itemX, vertical = if (compact) S.compactY else S.itemY),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(S.itemGap)) {
        icon?.invoke()
        Text(text, style = S.menuText, color = if (danger) c.bad else c.ink)
    }
}

@Composable
private fun KittyDialog(title: String, onDismiss: () -> Unit, action: String, enabled: Boolean,
                        onConfirm: () -> Unit, danger: Boolean, content: @Composable () -> Unit) {
    val c = Kitty.colors
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.widthIn(max = S.panelWidth).fillMaxWidth().background(c.surface, S.panelShape)
            .border(S.line, c.line, S.panelShape).verticalScroll(rememberScrollState()).padding(S.panelInset),
            verticalArrangement = Arrangement.spacedBy(S.panelGap)) {
            Text(title, style = S.panelTitle, color = c.ink)
            content()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                KittyButton("取消", onDismiss)
                KittyButton(action, onConfirm, enabled = enabled, primary = true, danger = danger)
            }
        }
    }
}

@Composable
fun KittyConfirm(title: String, message: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    KittyDialog(title, onDismiss, action, true, onConfirm, true) {
        Text(message, style = S.panelText, color = Kitty.colors.ink2)
    }
}

@Composable
fun KittyEditDialog(title: String, initial: String, multiline: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var value by remember(initial) { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val c = Kitty.colors
    KittyDialog(title, onDismiss, if (multiline) "发送" else "保存", value.isNotBlank(), { onSave(value) }, false) {
        BasicTextField(value, { value = if (multiline) it else it.take(60) },
            Modifier.fillMaxWidth().heightIn(max = S.editorHeight).focusRequester(focus)
                .border(S.line, c.ink3, S.editorShape).padding(S.editorInset),
            textStyle = S.editorText.copy(color = c.ink), cursorBrush = SolidColor(c.riverText),
            singleLine = !multiline, minLines = if (multiline) 2 else 1, maxLines = if (multiline) 8 else 1)
        LaunchedEffect(Unit) { focus.requestFocus() }
    }
}
