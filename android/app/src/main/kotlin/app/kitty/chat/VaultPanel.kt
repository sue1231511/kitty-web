package app.kitty.chat

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.webkit.*
import android.widget.FrameLayout
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.kitty.ui.Kitty
import kotlinx.coroutines.delay
import java.io.ByteArrayInputStream
import kotlin.math.roundToInt

private const val BRIDGE = "KittyApp"
private val vaultShape = RoundedCornerShape(22.dp)
private fun vaultBackground(dark: Boolean) = if (dark) Color(0xff151e1a) else Color.White

@Composable
internal fun VaultPanel(base: String, token: String, onAuthExpired: () -> Unit, onDismiss: () -> Unit) {
    val page = remember(base) { VaultPage(base) }
    key(page, token) {
        val dark = Kitty.dark
        val callbacks = rememberUpdatedState(onDismiss)
        val expired = rememberUpdatedState(onAuthExpired)
        var ready by remember { mutableStateOf(false) }
        var height by remember { mutableStateOf<Double?>(null) }
        var timeout by remember { mutableStateOf(false) }
        val fade = remember { Animatable(0f) }
        val reveal = (ready && height != null) || timeout
        LaunchedEffect(Unit) { delay(VAULT_TIMEOUT_MS); timeout = true }
        LaunchedEffect(reveal) { if (reveal) fade.animateTo(1f, tween(VAULT_FADE_MS)) }
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        )) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect {
                window?.setDimAmount(0f)
                window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            val density = LocalDensity.current
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val screen = constraints.maxHeight
                val width = minOf(430.dp, (maxWidth - 32.dp).coerceAtLeast(1.dp))
                val target = vaultHeight(height ?: 180.0, density.density, screen) ?: 1
                val size = remember { Animatable(target.toFloat()) }
                LaunchedEffect(target, reveal) {
                    if (fade.value == 0f) size.snapTo(target.toFloat())
                    else size.animateTo(target.toFloat(), tween(VAULT_RESIZE_MS))
                }
                // 在全屏坐标系内移动整张卡，不让 IME 参与高度上限的计算。
                val ime = WindowInsets.ime.getBottom(density)
                val top = WindowInsets.statusBars.getTop(density)
                val shadow = if (dark) Shadow(40.dp, Color.Black.copy(.48f), offset = DpOffset(0.dp, 18.dp))
                    else Shadow(36.dp, Color(0xff182a23).copy(.10f), offset = DpOffset(0.dp, 16.dp))
                val edge = if (dark) Color.White.copy(.07f) else Color(0xff233c32).copy(.04f)
                Box(Modifier.fillMaxSize().background(Color(0xff0c1412).copy(alpha = .42f * fade.value))
                    .clickable(interactionSource = null, indication = null, onClickLabel = "关闭", onClick = onDismiss))
                Box(Modifier.width(width).height(with(density) { size.value.toDp() })
                    .offset { androidx.compose.ui.unit.IntOffset(0, -minOf(ime / 2, ((screen - size.value) / 2 - top).roundToInt().coerceAtLeast(0))) }
                    .graphicsLayer { alpha = fade.value; clip = false }
                    .dropShadow(vaultShape, shadow).background(vaultBackground(dark), vaultShape)
                    .border(1.dp, edge, vaultShape)) {
                    AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                        VaultFrame(context, page, token, dark, { height = it }, { ready = true },
                            { callbacks.value() }, { expired.value() })
                    }, update = { it.theme(dark) }, onRelease = { it.release() })
                }
            }
        }
    }
}

/** WebView 和剪裁容器使用相同实色。桥接及页面只创建一次，主题改变不重载。 */
@SuppressLint("SetJavaScriptEnabled")
private class VaultFrame(
    context: Context, page: VaultPage, token: String, dark: Boolean,
    height: (Double) -> Unit, ready: () -> Unit, dismiss: () -> Unit, expired: () -> Unit,
) : FrameLayout(context) {
    private val web = WebView(context)
    private val bridge = VaultBridge(token, dark, { task -> post { task() } }, height, ready, dismiss, expired)
    private var night = dark
    private var released = false

    init {
        val radius = 22f * resources.displayMetrics.density
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        clipToOutline = true
        paintSurface()
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.webChromeClient = WebChromeClient() // 交给 WebView 处理管理页原有的 confirm()。
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !request.isForMainFrame || !page.allows(request.url.toString(), true)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val frame = request.requestHeaders.entries.any { (name, value) ->
                    name.equals("Sec-Fetch-Dest", true) && value in setOf("iframe", "frame", "object", "embed")
                }
                if (!frame && page.allows(request.url.toString(), request.isForMainFrame)) return null
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (!page.allows(url, true)) {
                    bridge.dispose()
                    view.removeJavascriptInterface(BRIDGE)
                    view.stopLoading()
                    dismiss()
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!released && page.allows(url, true)) applyTheme()
            }
        }
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        check(page.allows(page.url, true))
        web.addJavascriptInterface(bridge, BRIDGE)
        web.loadUrl(page.url)
    }

    private fun paintSurface() {
        val color = vaultBackground(night).toArgb()
        setBackgroundColor(color)
        web.setBackgroundColor(color)
    }

    fun theme(dark: Boolean) {
        if (night == dark || released) return
        night = dark
        bridge.changeTheme(dark)
        paintSurface()
        applyTheme()
    }

    private fun applyTheme() {
        web.evaluateJavascript("if (typeof kittySetTheme === 'function') kittySetTheme('${bridge.getTheme()}')", null)
    }

    fun release() {
        released = true
        bridge.dispose()
        web.removeJavascriptInterface(BRIDGE)
        web.stopLoading()
        web.webChromeClient = null
        web.webViewClient = WebViewClient()
        removeView(web)
        web.destroy()
    }
}
