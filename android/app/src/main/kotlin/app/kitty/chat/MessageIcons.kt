package app.kitty.chat

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import app.kitty.ui.*
import app.kitty.ui.MessageStyle as S

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.messageClick(shape: Shape, enabled: Boolean = true, label: String? = null,
    onLongClick: (() -> Unit)? = null, onClick: () -> Unit): Modifier {
    val c = Kitty.colors
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val focused by source.collectIsFocusedAsState()
    val target = drawWithContent {
        drawContent()
        if (focused) {
            val line = S.focusWidth.toPx()
            inset(-S.focusGap.toPx() - line / 2) {
                drawOutline(shape.createOutline(size, layoutDirection, this), c.sun, style = Stroke(line))
            }
        }
    }.clip(shape).drawWithContent {
        drawContent()
        if (pressed) drawRect(c.ink.copy(ShellStyle.pressed))
    }
    return if (onLongClick == null) target.clickable(source, indication = null, enabled = enabled,
        role = Role.Button, onClickLabel = label, onClick = onClick)
    else target.combinedClickable(interactionSource = source, indication = null, enabled = enabled,
        role = Role.Button, onClickLabel = label, onLongClick = onLongClick, onClick = onClick)
}

@Composable
internal fun MessageSpinner(diameter: Dp = S.spinner, stroke: Dp = S.spinnerStroke, period: Int = S.spinnerMs,
    tint: Color = Kitty.colors.riverText) {
    val rotation = rememberInfiniteTransition(label = "等待").animateFloat(0f, 360f,
        infiniteRepeatable(tween(period, easing = LinearEasing)), label = "旋转")
    Canvas(Modifier.size(diameter)) {
        val line = stroke.toPx()
        inset(line / 2) { drawArc(tint, rotation.value, S.spinnerArc, false, style = Stroke(line, cap = StrokeCap.Round)) }
    }
}

internal enum class MessageIcon {
    Copy, Edit, Repeat, Reply, Left, Right, Up, Down, Check, Close, Tool, File, Globe, Shell, Band, Phone, Photo, Key
}

@Composable
internal fun MessageGlyph(icon: MessageIcon, tint: Color = Kitty.colors.ink2, modifier: Modifier = Modifier.size(S.icon)) {
    Canvas(modifier) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(ShellStyle.menuStroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun line(vararg points: Int) {
                val p = Path().apply {
                    moveTo(points[0].toFloat(), points[1].toFloat())
                    for (i in 2 until points.size step 2) lineTo(points[i].toFloat(), points[i + 1].toFloat())
                }
                drawPath(p, tint, style = stroke)
            }
            fun frame(x: Float, y: Float, w: Float, h: Float) =
                drawRoundRect(tint, Offset(x, y), Size(w, h), CornerRadius(2.5f), style = stroke)
            when (icon) {
                MessageIcon.Copy -> {
                    frame(8.5f, 8.5f, 11.5f, 11.5f)
                    drawPath(Path().apply {
                        moveTo(8f, 15.5f); lineTo(6f, 15.5f); quadraticTo(4f, 15.5f, 4f, 13.5f)
                        lineTo(4f, 6f); quadraticTo(4f, 4f, 6f, 4f); lineTo(13.5f, 4f)
                        quadraticTo(15.5f, 4f, 15.5f, 6f); lineTo(15.5f, 8f)
                    }, tint, style = stroke)
                }
                MessageIcon.Edit -> { line(4,20,8,20,20,8,16,4,4,16,4,20); line(13,7,17,11) }
                MessageIcon.Repeat -> {
                    drawArc(tint, 206f, 306f, false, Offset(4f, 4f), Size(16f,16f), style = stroke)
                    line(5,4,5,9,10,9)
                }
                MessageIcon.Reply -> {
                    line(10,7,5,12,10,17)
                    drawPath(Path().apply {
                        moveTo(5f,12f); lineTo(13f,12f); quadraticTo(20f,12f,20f,19f)
                    }, tint, style = stroke)
                }
                MessageIcon.Left -> line(15,6,9,12,15,18)
                MessageIcon.Right -> line(9,6,15,12,9,18)
                MessageIcon.Up -> line(6,15,12,9,18,15)
                MessageIcon.Down -> line(6,9,12,15,18,9)
                MessageIcon.Check -> line(5,12,10,17,19,8)
                MessageIcon.Close -> { line(6,6,18,18); line(18,6,6,18) }
                MessageIcon.File -> {
                    line(5,3,14,3,19,8,19,21,5,21,5,3); line(14,3,14,8,19,8)
                    line(9,13,15,13); line(9,17,13,17)
                }
                MessageIcon.Tool -> line(14,4,17,3,15,7,17,9,21,7,20,11,17,13,14,13,7,20,4,20,4,17,11,10,11,7,14,4)
                MessageIcon.Globe -> {
                    drawCircle(tint, 9f, Offset(12f,12f), style = stroke)
                    drawOval(tint, Offset(8f,3f), Size(8f,18f), style = stroke); line(3,12,21,12)
                }
                MessageIcon.Shell -> { frame(2f,4f,20f,16f); line(6,9,9,12,6,15); line(12,15,17,15) }
                // 手环：中间是表体，上下两条表带
                MessageIcon.Band -> {
                    frame(7f,8f,10f,8f)
                    drawPath(Path().apply {
                        moveTo(9.5f,8f); lineTo(9.5f,4f); quadraticTo(9.5f,2.5f,11f,2.5f); lineTo(13f,2.5f)
                        quadraticTo(14.5f,2.5f,14.5f,4f); lineTo(14.5f,8f)
                        moveTo(9.5f,16f); lineTo(9.5f,20f); quadraticTo(9.5f,21.5f,11f,21.5f); lineTo(13f,21.5f)
                        quadraticTo(14.5f,21.5f,14.5f,20f); lineTo(14.5f,16f)
                    }, tint, style = stroke)
                }
                MessageIcon.Phone -> {
                    drawPath(Path().apply {
                        moveTo(7f,3f); lineTo(10f,8f); lineTo(8f,10f); quadraticTo(10f,14f,14f,16f)
                        lineTo(16f,14f); lineTo(21f,17f); lineTo(19f,21f)
                        cubicTo(12f,21f,3f,12f,3f,5f); close()
                    }, tint, style = stroke)
                }
                MessageIcon.Photo -> {
                    frame(3f,5f,18f,14f); line(4,16,9,11,13,15,16,12,21,17)
                    drawCircle(tint, 1.5f, Offset(15f,9f))
                }
                // 钥匙：左下一个环，一根斜柄，柄上两个齿（照网页 ICON_KEY）
                MessageIcon.Key -> {
                    drawCircle(tint, 4f, Offset(8f,15f), style = stroke)
                    drawPath(Path().apply {
                        moveTo(10.8f,12.2f); lineTo(19.5f,3.5f)
                        moveTo(16f,7f); lineTo(19f,10f)
                        moveTo(14f,9f); lineTo(16f,11f)
                    }, tint, style = stroke)
                }
            }
        }
    }
}
