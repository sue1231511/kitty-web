package app.kitty.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager.LayoutParams
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import app.kitty.ui.Kitty
import app.kitty.ui.TataTheme

// 只有通话窗口能在锁屏上展示，不让聊天或抽屉跟着露出来。
class VoiceActivity : ComponentActivity() {
    private val calls get() = (application as KittyApplication).calls
    private var mic by mutableStateOf(false)
    private var requestedFor by mutableStateOf<VoiceSession?>(null)
    private var displayed: VoiceSession? = null
    private var pending: String? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val call = requestedFor
        requestedFor = null
        if (call != null && calls.active === call) {
            mic = granted
            if (!granted) {
                Toast.makeText(this, "这里拿不到麦克风", Toast.LENGTH_SHORT).show()
                calls.hangup(call, failed = true)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 27) window.addFlags(LayoutParams.FLAG_SHOW_WHEN_LOCKED or LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (savedInstanceState == null) consume(intent)
        setContent {
            TataTheme {
                val active = calls.active
                val ringing = calls.ringing
                val waiting = calls.answering
                SideEffect { displayed = active; pending = waiting }
                BackHandler {
                    when {
                        ringing != null -> calls.respond(ringing.id, false)
                        waiting != null -> calls.cancelAnswer()
                        active != null -> calls.hangup(active)
                        else -> finish()
                    }
                }
                Box(Modifier.fillMaxSize().background(Kitty.colors.paper)) {
                    if (active != null) key(active) {
                        if (mic) VoicePanel(active, calls)
                        else if (requestedFor == null) LaunchedEffect(active) {
                            if (calls.active !== active) return@LaunchedEffect
                            requestedFor = active
                            permission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                    if (ringing != null || waiting != null) {
                        IncomingScreen(waiting != null) { answer -> ringing?.let { calls.respond(it.id, answer) } }
                    } else if (active == null) LaunchedEffect(Unit) { finish() }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consume(intent)
    }

    private fun consume(intent: Intent) {
        val data = intent.data ?: return
        val id = data.lastPathSegment ?: return
        when (data.authority) {
            "answer" -> calls.respond(id, true)
            "decline" -> calls.respond(id, false)
        }
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            displayed?.let { calls.hangup(it) }
            if (pending != null && pending == calls.answering) calls.cancelAnswer()
        }
        super.onDestroy()
    }
}

@Composable
private fun IncomingScreen(waiting: Boolean, respond: (Boolean) -> Unit) {
    val c = Kitty.colors
    val transition = rememberInfiniteTransition(label = "来电")
    val wave by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "波纹")
    val nudge by transition.animateFloat(0f, 0f, infiniteRepeatable(keyframes {
        durationMillis = 1300
        0f at 910; -12f at 1014; 10f at 1118; -6f at 1222
    }), label = "接听")
    val fade = remember { Animatable(0f) }
    LaunchedEffect(Unit) { fade.animateTo(1f, tween(250, easing = LinearOutSlowInEasing)) }
    BoxWithConstraints(Modifier.fillMaxSize().alpha(fade.value).background(Brush.verticalGradient(listOf(c.paper, c.side)))) {
        val top = maxOf(maxHeight * .16f, WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding() + 72.dp)
        val bottom = maxOf(maxHeight * .09f, WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding() + 40.dp)
        val compact = maxHeight < 480.dp
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)
            .padding(top = if (compact) 24.dp else top, bottom = if (compact) 16.dp else bottom),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                ConfigAvatar(Modifier.size(if (compact) 72.dp else 112.dp)
                    .drawBehind {
                        repeat(2) { i ->
                            val phase = LinearOutSlowInEasing.transform((wave + i * .5f) % 1f)
                            drawCircle(c.riverText.copy(alpha = .45f * (1f - phase)),
                                size.width / 2 * (1 + phase * .75f), style = Stroke(2.dp.toPx()))
                        }
                    }.shadow(12.dp, CircleShape).background(c.surface, CircleShape))
                Spacer(Modifier.height(if (compact) 8.dp else 24.dp))
                Text(AppConfig.current.callerName, fontSize = 28.sp, fontWeight = FontWeight.SemiBold,
                    letterSpacing = .04.em, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(10.dp))
                Text(if (waiting) "正在接听…" else "邀请你语音通话…", fontSize = 14.sp, color = c.ink2)
            }
            if (!waiting) Row(horizontalArrangement = Arrangement.spacedBy(minOf(this@BoxWithConstraints.maxWidth * .30f, 120.dp))) {
                RingButton("挂断", c.bad, 135f) { respond(false) }
                RingButton("接听", c.ok, nudge) { respond(true) }
            }
        }
    }
}

@Composable
private fun RingButton(label: String, color: Color, angle: Float, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .94f else 1f, tween(120), label = "按下")
    Column(Modifier.clickable(interactionSource = interaction, indication = null, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(68.dp).scale(scale).shadow(10.dp, CircleShape).background(color, CircleShape),
            contentAlignment = Alignment.Center) {
            MessageGlyph(MessageIcon.Phone, Color.White, Modifier.size(30.dp).rotate(angle))
        }
        Text(label, color = Kitty.colors.ink2, fontSize = 13.sp)
    }
}
