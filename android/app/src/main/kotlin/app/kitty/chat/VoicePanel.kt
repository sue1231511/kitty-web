package app.kitty.chat

import android.annotation.SuppressLint
import android.net.Uri
import android.os.SystemClock
import android.webkit.*
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.kitty.ui.Kitty
import java.net.URI
import kotlinx.coroutines.delay
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

private const val HOST = "https://appassets.androidplatform.net/"

internal data class VoiceTarget(val page: String, val origin: String) {
    // Chromium 的 origin 无路径，默认 HTTPS 端口省略；PermissionRequest 有时带根斜杠。
    fun matchesOrigin(value: String) = value == origin || value == "$origin/"
}

internal fun voiceTarget(value: String): VoiceTarget? {
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", true) || uri.host.isNullOrEmpty() || uri.rawUserInfo != null ||
        uri.rawFragment != null || (uri.port != -1 && uri.port !in 1..65535)) return null
    val url = value.toHttpUrlOrNull() ?: return null
    val root = url.resolve("/") ?: return null
    if (root.toString() == HOST) return null // iframe 不能和本地外壳同源。
    val page = url.newBuilder().apply {
        if (!url.encodedPath.endsWith('/')) addPathSegment("")
        setQueryParameter("autostart", "1")
    }.build()
    return VoiceTarget(page.toString(), root.toString().removeSuffix("/"))
}

// 外壳是常量。地址和标题只经原生消息端口初始化传入，不拼进 HTML 或脚本。
internal const val VOICE_PANEL = """<!doctype html><html><head>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body,iframe{width:100%;height:100%;margin:0;border:0;display:block}</style></head>
<body><iframe sandbox="allow-scripts allow-same-origin" referrerpolicy="no-referrer"
 allow="microphone; autoplay; screen-wake-lock"></iframe>
<script>
const frame = document.querySelector('iframe');
let port, originAllowed;
window.addEventListener('message', event => {
  if (!port) {
    if ((event.source !== null && event.source !== window) || event.ports.length !== 1) return;
    const init = JSON.parse(event.data);
    const page = new URL(init.page);
    if (page.protocol !== 'https:' || page.origin !== init.origin || page.origin === location.origin) return;
    const policy = document.createElement('meta');
    policy.httpEquiv = 'Content-Security-Policy';
    policy.content = 'frame-src ' + page.origin;
    document.head.appendChild(policy);
    port = event.ports[0];
    originAllowed = page.origin;
    frame.title = init.title;
    frame.src = page.href;
    return;
  }
  if (event.origin !== originAllowed || event.source !== frame.contentWindow) return;
  const m = event.data;
  if (!m || (m.ns && m.ns !== 'kitty-voice')) return;
  if (['ready','connected','hangup','mic-blocked'].includes(m.type)) port.postMessage(m.type);
});
</script></body></html>"""

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun VoicePanel(call: VoiceSession, calls: VoiceCalls) {
    val target = calls.target ?: return
    var loaded by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    fun current() = calls.active === call && calls.target === target
    fun failed(text: String) {
        if (!current()) return
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        calls.hangup(call, failed = true)
    }
    LaunchedEffect(loaded) {
        if (!loaded) {
            delay(10_000)
            failed("通话页面没加载出来")
        }
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                webViewClient = object : WebViewClient() {
                    private var initialized = false
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                        request.isForMainFrame || !current() || voiceTarget(request.url.toString())?.origin != target.origin

                    override fun onPageFinished(view: WebView, url: String) {
                        if (initialized || !current() || url != HOST) return
                        initialized = true
                        val ports = view.createWebMessageChannel()
                        view.tag = ports[0]
                        ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                                if (!current() || view.tag !== ports[0]) return
                                when (val type = message.data) {
                                    "ready", "connected" -> {
                                        loaded = true
                                        call.event(type, SystemClock.elapsedRealtime())
                                    }
                                    "hangup" -> calls.hangup(call)
                                    "mic-blocked" -> failed("这里拿不到麦克风")
                                }
                            }
                        })
                        val init = JSONObject().put("page", target.page).put("origin", target.origin)
                            .put("title", "和${AppConfig.current.callerName}通话")
                        view.postWebMessage(WebMessage(init.toString(), arrayOf(ports[1])), Uri.parse(HOST))
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest) {
                        if (current() && tag != null && target.matchesOrigin(request.origin.toString()) &&
                            PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) {
                            request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                        } else request.deny()
                    }
                }
                loadDataWithBaseURL(HOST, VOICE_PANEL, "text/html", "UTF-8", HOST)
            }
        }, onRelease = { web ->
            (web.tag as? WebMessagePort)?.close()
            web.tag = null
            web.stopLoading()
            web.webChromeClient = null
            web.loadUrl("about:blank")
            web.destroy()
        })
        Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
            ChatButton("挂断并回到聊天", 34.dp, onClick = { calls.hangup(call) }) {
                MessageGlyph(MessageIcon.Close, Kitty.colors.ink3, Modifier.size(18.dp))
            }
        }
    }
}
