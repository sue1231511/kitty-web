package app.kitty.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.keyframes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kitty.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun SecretCard(request: SecretRequest, vault: SecretVault, scope: CoroutineScope, modifier: Modifier = Modifier) {
    key(vault, request) {
        val id = request.requestId
        val stateKey = id ?: "legacy:${request.name}:${request.at}:${request.domain}"
        var retry by remember { mutableIntStateOf(0) }
        var detail by remember { mutableStateOf<SecretDetail?>(null) }
        var status by remember { mutableStateOf("loading") }
        val sending = vault.pending[stateKey] == true
        // 对同一条申请的所有副本重新核实。过期或不匹配的申请不退回旧卡表单。
        LaunchedEffect(retry, if (id == null) vault.revision else vault.requestRevision(id)) {
            if (id != null && sending) return@LaunchedEffect
            try {
                if (id == null) {
                    status = when (legacySecret(vault.names(), request)) {
                        LegacySecret.Saved -> "approved"
                        LegacySecret.Unbound -> "unbound"
                        LegacySecret.NeedsDomain -> "pending"
                    }
                } else {
                    val current = vault.secretDetail(request)
                    detail = current
                    status = current.status
                    if (current.status == "pending") {
                        delay((current.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
                        status = "expired"
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: ApiError) { status = if (id != null && e.status in listOf(404, 410)) "expired" else "failed" }
            catch (_: Exception) { status = "failed" }
        }
        val current = detail
        fun submit(value: String, domain: String) {
            if (vault.pending[stateKey] == true || status != "pending") return
            if (id != null && current?.pending(System.currentTimeMillis()) != true) return
            vault.pending[stateKey] = true
            vault.outcome.remove(stateKey)
            scope.launch {
                try {
                    val error = vault.store(request, value, domain, current)
                    if (error.isEmpty()) status = "approved" else vault.outcome[stateKey] = error
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { vault.outcome[stateKey] = "未能确认结果" }
                finally {
                    if (id == null) vault.pending.remove(stateKey) else vault.finishRequest(id)
                }
            }
        }
        val failed = vault.outcome[stateKey] != null
        LaunchedEffect(failed) {
            if (failed) { delay(600); vault.outcome.remove(stateKey) }
        }
        when (status) {
            "approved" -> SavedSecret(current?.label ?: request.title, modifier)
            "pending" -> SecretInput(current?.domain ?: request.domain, sending, failed, modifier, submit = ::submit)
            "failed", "unbound" -> SecretInput("", false, true, modifier, retry = { retry++ }, submit = { _, _ -> })
            // 作废的历史申请不再显示可填写的输入条，也不发送拒绝请求。
            else -> Unit
        }
    }
}

private val accent @Composable get() = if (Kitty.dark) Color(0xff7cc4ac) else Color(0xff2b5b4e)

@Composable
internal fun SavedSecret(name: String, modifier: Modifier = Modifier) {
    val dark = Kitty.dark
    val tint = accent
    Row(modifier.background(if (dark) Color(0xff1a2923) else Color(0xffe1ece7), CircleShape)
        .then(if (dark) Modifier.border(1.dp, Color(0xff2b443c), CircleShape) else Modifier)
        .padding(start = 7.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(17.dp)) {
            drawCircle(tint)
            scale(size.minDimension / 18f, pivot = Offset.Zero) {
                drawPath(Path().apply { moveTo(4.7f, 9f); lineTo(7.7f, 12f); lineTo(13.4f, 6.1f) },
                    Color.White, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        val style = ShellStyle.defaultText.copy(fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium,
            color = if (dark) Color(0xff8ad0b8) else Color(0xff255346))
        Row(Modifier.weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically) {
            Text(name.trim(), Modifier.weight(1f, fill = false), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("密钥已保存", style = style, maxLines = 1)
        }
    }
}

@Composable
internal fun SecretInput(domain: String, sending: Boolean, failed: Boolean, modifier: Modifier = Modifier,
                         previewValue: String = "", previewDomain: String = "", retry: (() -> Unit)? = null,
                         submit: (String, String) -> Unit) {
    // 只在当前申请的组合中保存输入，不进入草稿、聊天、日志或系统恢复数据。
    var value by remember { mutableStateOf(previewValue) }
    var host by remember(domain) { mutableStateOf(domain.ifBlank { previewDomain }) }
    val canSave = !sending && retry == null && host.isNotBlank() && value.isNotBlank()
    var visible by remember { mutableStateOf(false) }
    var invalid by remember { mutableIntStateOf(0) }
    val displacement = remember { Animatable(0f) }
    val density = LocalDensity.current.density
    LaunchedEffect(failed, invalid) {
        if (failed || invalid > 0) displacement.animateTo(0f, keyframes {
            durationMillis = 280
            0f at 0; -4f at 45; 4f at 90; -3f at 135; 3f at 180; -1f at 230; 0f at 280
        })
    }
    fun save() {
        if (sending) return
        if (retry != null) { invalid++; retry(); return }
        if (!canSave) return
        if (vaultDomain(host) == null) { invalid++; return }
        visible = false
        val input = value
        value = ""
        submit(input, host)
    }
    val dark = Kitty.dark
    val tint = accent
    Column(modifier.fillMaxWidth().graphicsLayer { translationX = displacement.value * density },
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (domain.isBlank() && retry == null) {
            InputCapsule(isDomain = true) {
                CapsuleField(host, { host = it }, Modifier.weight(1f), !sending, isDomain = true)
            }
        }
        InputCapsule(isDomain = false) {
            CapsuleField(value, { value = it }, Modifier.weight(1f), !sending && retry == null,
                visible = visible, done = ::save)
            Box(Modifier.size(39.dp, 30.dp).clip(CircleShape).kittyClick(!sending && retry == null) { visible = !visible }
                .semantics { contentDescription = if (visible) "隐藏密钥" else "显示密钥" }, contentAlignment = Alignment.Center) {
                Eye(visible, if (dark) Color(0xff84928c) else Color(0xff8a9690))
            }
            Box(Modifier.height(28.dp).clip(CircleShape).background(if (canSave) tint else tint.copy(alpha = .14f))
                .kittyClick(canSave || retry != null, ::save).padding(horizontal = 11.dp), contentAlignment = Alignment.Center) {
                Text("保存", color = if (!canSave) Kitty.colors.ink3 else if (dark) Color(0xff0d211a) else Color.White,
                    style = ShellStyle.defaultText.copy(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium), maxLines = 1)
            }
        }
    }
}

@Composable
private fun InputCapsule(isDomain: Boolean, content: @Composable RowScope.() -> Unit) {
    val dark = Kitty.dark
    val tint = accent
    val edge = if (dark) Color(0xff27312d) else Color(0xff233c32).copy(alpha = .045f)
    val shade = if (dark) Color.Black.copy(alpha = .12f) else Color(0xff1c322a).copy(alpha = .04f)
    Row(Modifier.fillMaxWidth().height(40.dp)
        .dropShadow(CircleShape, Shadow(radius = 10.dp, offset = DpOffset(0.dp, 3.dp), color = shade))
        .background(if (dark) Color(0xff17211d) else Color.White, CircleShape)
        .border(1.dp, edge, CircleShape).padding(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(30.dp).background(if (dark) Color(0xff23352e) else Color(0xffe5efea), CircleShape),
            contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(16.dp)) {
                scale(size.minDimension / 24f, pivot = Offset.Zero) {
                    if (isDomain) {
                        val stroke = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        drawCircle(tint, 9.5f, Offset(12f, 12f), style = stroke)
                        drawLine(tint, Offset(2.5f, 12f), Offset(21.5f, 12f), stroke.width)
                        drawPath(Path().apply {
                            moveTo(12f, 2.5f)
                            cubicTo(5.8f, 7.5f, 5.8f, 16.5f, 12f, 21.5f)
                            cubicTo(18.2f, 16.5f, 18.2f, 7.5f, 12f, 2.5f)
                            close()
                        }, tint, style = stroke)
                    } else {
                        val stroke = Stroke(2.1f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        drawCircle(tint, 4.6f, Offset(7.2f, 12f), style = stroke)
                        drawPath(Path().apply {
                            moveTo(11.8f, 12f); lineTo(21f, 12f); lineTo(21f, 15f)
                            moveTo(17.5f, 12f); lineTo(17.5f, 15f)
                        }, tint, style = stroke)
                    }
                }
            }
        }
        Spacer(Modifier.width(9.dp))
        content()
    }
}

@Composable
private fun CapsuleField(text: String, change: (String) -> Unit, modifier: Modifier, enabled: Boolean,
                         isDomain: Boolean = false, visible: Boolean = false, done: () -> Unit = {}) {
    val style = ShellStyle.defaultText.copy(fontSize = 14.sp, lineHeight = 20.sp,
        color = if (Kitty.dark) Color(0xffe4ece8) else Color(0xff1f2924))
    BasicTextField(text, change, modifier.semantics { contentDescription = if (isDomain) "域名" else "密钥" },
        enabled = enabled, singleLine = true, textStyle = style, cursorBrush = SolidColor(accent),
        keyboardOptions = KeyboardOptions(keyboardType = if (isDomain) KeyboardType.Uri else KeyboardType.Password,
            autoCorrect = false, imeAction = if (isDomain) ImeAction.Next else ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { done() }),
        visualTransformation = if (isDomain || visible) VisualTransformation.None else PasswordVisualTransformation(),
        decorationBox = { inner ->
            Box(Modifier.height(30.dp), contentAlignment = Alignment.CenterStart) {
                if (isDomain && text.isEmpty()) Text("域名", style = style, color = Kitty.colors.ink3, maxLines = 1)
                inner()
            }
        })
}

@Composable
private fun Eye(visible: Boolean, color: Color) {
    Canvas(Modifier.size(17.dp)) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawPath(Path().apply {
                moveTo(2f, 12f); cubicTo(5f, 6.8f, 8.4f, 5f, 12f, 5f)
                cubicTo(15.6f, 5f, 19f, 6.8f, 22f, 12f)
                cubicTo(19f, 17.2f, 15.6f, 19f, 12f, 19f)
                cubicTo(8.4f, 19f, 5f, 17.2f, 2f, 12f); close()
            }, color, style = stroke)
            drawCircle(color, 3.1f, Offset(12f, 12f), style = stroke)
            if (!visible) drawLine(color, Offset(3f, 3f), Offset(21f, 21f), stroke.width, StrokeCap.Round)
        }
    }
}
