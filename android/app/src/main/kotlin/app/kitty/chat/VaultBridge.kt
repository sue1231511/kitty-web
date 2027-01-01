package app.kitty.chat

import android.webkit.JavascriptInterface
import java.net.URI
import java.util.concurrent.atomic.AtomicReference

/** 只允许配置服务器的 HTTPS 源，主文档只允许独立管理页。 */
internal class VaultPage(base: String) {
    private val origin = URI(serverAddress(base))
    val url = "$origin/vault.html"
    private val document = URI(url)

    fun allows(raw: String, mainFrame: Boolean): Boolean {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", true) || !origin.host.equals(uri.host, true) || uri.rawUserInfo != null ||
            effectivePort(uri) != effectivePort(origin)) return false
        return !mainFrame || (uri.rawPath == document.rawPath && uri.rawQuery == null && uri.rawFragment == null)
    }

    private fun effectivePort(uri: URI) = if (uri.port == -1) 443 else uri.port
}

internal const val VAULT_TIMEOUT_MS = 1500L
internal const val VAULT_RESIZE_MS = 150
internal const val VAULT_FADE_MS = 160

internal fun vaultHeight(css: Double, density: Float, screenPx: Int): Int? {
    if (!css.isFinite() || css <= 0 || density <= 0 || screenPx <= 0) return null
    return kotlin.math.ceil(css * density).toInt().coerceIn(1, (screenPx * .85).toInt().coerceAtLeast(1))
}

/** WebView 在专用线程调用这些方法，视图与登录状态的变更一律转回主线程。 */
internal class VaultBridge(
    token: String, dark: Boolean,
    private val post: (() -> Unit) -> Unit,
    private val height: (Double) -> Unit,
    private val ready: () -> Unit,
    private val dismiss: () -> Unit,
    private val expired: () -> Unit,
) {
    private val credential = AtomicReference<String?>(token)
    @Volatile private var theme = if (dark) "dark" else "light"

    fun dispose() { credential.set(null) }
    fun changeTheme(dark: Boolean) { theme = if (dark) "dark" else "light" }
    private fun dispatch(action: () -> Unit) {
        if (credential.get() != null) post { if (credential.get() != null) action() }
    }
    private fun finish(action: () -> Unit) = dispatch {
        if (credential.getAndSet(null) != null) action()
    }

    @JavascriptInterface fun getTheme(): String = theme
    @JavascriptInterface fun getToken(): String = credential.get().orEmpty()
    @JavascriptInterface fun onHeight(h: Double) {
        if (h.isFinite() && h > 0) dispatch { height(h) }
    }
    @JavascriptInterface fun onReady() = dispatch(ready)
    @JavascriptInterface fun close() = finish(dismiss)
    @JavascriptInterface fun onAuthExpired() = finish(expired)
}
