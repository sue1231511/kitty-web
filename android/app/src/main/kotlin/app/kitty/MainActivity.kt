package app.kitty

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import app.kitty.chat.overlaySettingsIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.kitty.band.BandScreen
import app.kitty.band.BandRuntime
import app.kitty.chat.AlarmVisibility
import app.kitty.chat.ChatModel
import app.kitty.chat.ChatScreen
import app.kitty.chat.LoginForm
import app.kitty.chat.KittyApplication
import app.kitty.device.Intiface
import app.kitty.device.DeviceScreen
import app.kitty.terminal.TerminalScreen
import app.kitty.ui.*
import kotlinx.coroutines.awaitCancellation

internal enum class Page(val label: String, val icon: Int) {
    CHAT("聊天", R.drawable.chat), TERMINAL("终端", R.drawable.terminal), DEVICE("设备", R.drawable.bluetooth),
    BAND("手环", R.drawable.band)
}

class MainActivity : ComponentActivity() {
    private val chat by lazy { ChatModel.shared(application) }
    private var page by mutableStateOf(Page.CHAT)
    // 这次打开獭獭时点过「以后再说」就不再弹，下次打开再问
    private var overlayLater = false
    private fun target(intent: Intent) = when (intent.getStringExtra("page")) {
        "device" -> Page.DEVICE
        "band" -> Page.BAND
        "terminal" -> Page.TERMINAL
        else -> Page.CHAT
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(AlarmVisibility)
        enableEdgeToEdge()
        page = savedInstanceState?.getString("page")?.let(Page::valueOf) ?: target(intent)
        val bundled = assets.list("")?.contains("bootstrap-aarch64.zip") == true
        Intiface.onOpen(applicationContext)
        // 配对过的手环跟着常驻服务连着，和界面在不在前台无关；打开獭獭时自动连上一次
        BandRuntime.autoConnect(applicationContext)
        setContent {
            TataTheme {
                val client = chat.api
                val loggedIn = client != null && chat.chatVisible
                val owner = LocalLifecycleOwner.current
                LaunchedEffect(client, owner) {
                    if (client != null) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        // 推送和轮询的连接循环由 ChatModel 自己管：前台时连着，助手回复期间退到后台也连着
                        chat.foreground(true)
                        try { awaitCancellation() } finally { chat.foreground(false) }
                    }
                }
                LaunchedEffect(loggedIn, page, client, owner) {
                    if (loggedIn && page == Page.CHAT) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        try { awaitCancellation() } finally { chat.saveDraftOnLeave() }
                    }
                }
                if (!loggedIn) {
                    LaunchedEffect(client, chat.loading) {
                        if (client == null && !chat.loading) { page = Page.CHAT; chat.sidebar = false }
                    }
                    WorkArea { LoginForm(chat) }
                } else {
                    BackHandler(enabled = page != Page.CHAT) { page = Page.CHAT }
                    // 助手在后台设系统闹钟需要「悬浮窗」权限：没开就直接弹窗去开（用户要求）
                    var askOverlay by remember { mutableStateOf(false) }
                    LaunchedEffect(owner) {
                        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                            askOverlay = !overlayLater && !Settings.canDrawOverlays(applicationContext)
                        }
                    }
                    if (askOverlay) AlertDialog(
                        onDismissRequest = { askOverlay = false; overlayLater = true },
                        title = { Text("开启悬浮窗权限") },
                        text = { Text("${Brand.current.assistantName}在后台给你设系统闹钟需要这个权限，不开的话安卓会把闹钟请求拦掉。") },
                        confirmButton = { TextButton(onClick = {
                            askOverlay = false
                            startActivity(overlaySettingsIntent(applicationContext))
                        }) { Text("去开启") } },
                        dismissButton = { TextButton(onClick = { askOverlay = false; overlayLater = true }) { Text("以后再说") } },
                    )
                    KittyDrawer(chat, onTerminal = { page = Page.TERMINAL }, onDevice = { page = Page.DEVICE },
                        onBand = { page = Page.BAND }) { open ->
                        WorkArea {
                            when (page) {
                                Page.CHAT -> ChatScreen(chat, onMenu = open)
                                Page.DEVICE -> DeviceScreen(onBack = { page = Page.CHAT })
                                Page.BAND -> BandScreen(BandRuntime.get(applicationContext), onBack = { page = Page.CHAT })
                                Page.TERMINAL -> if (bundled) TerminalScreen(onBack = { page = Page.CHAT }) else Column {
                                    KittyHeader("终端", null, {}, compact = true, onBack = { page = Page.CHAT })
                                    Text("这个测试版不含终端软件包。", Modifier.padding(ShellStyle.gutter))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as KittyApplication).calls.foreground(this)
    }

    override fun onPause() {
        (application as KittyApplication).calls.background(this)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        chat.sidebar = false
        page = if (chat.authenticated) target(intent) else Page.CHAT
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page.name)
        super.onSaveInstanceState(outState)
    }
    // 手环连接归 BandService 常驻托管：退后台、锁屏、切页面都不再断开，所以这里没有 onStop
}

@Composable
internal fun WorkArea(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Kitty.colors.paper)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        content()
    }
}

