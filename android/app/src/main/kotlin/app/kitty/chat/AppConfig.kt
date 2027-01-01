package app.kitty.chat

import android.content.Context
import java.net.URI
import app.kitty.ui.Brand
import kotlinx.coroutines.*
import org.json.JSONObject

internal typealias ServerConfig = app.kitty.ui.ServerConfig
internal typealias AppConfig = Brand

internal fun parseConfig(base: String, data: JSONObject, appLabel: String): ServerConfig {
    fun text(key: String, fallback: String = "") = data.streamString(key)?.trim()?.ifBlank { fallback } ?: fallback
    fun url(key: String): String {
        val raw = text(key).ifEmpty { return "" }
        return runCatching {
            val uri = URI("$base/").resolve(raw)
            require(uri.scheme.equals("https", true) && uri.host != null && uri.rawUserInfo == null &&
                uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535))
            uri.toASCIIString()
        }.getOrDefault("")
    }
    val ai = text("assistantName", "助手")
    val user = text("userName", "我")
    return ServerConfig(
        assistantName = ai, userName = user, userRef = text("userRef", user), userPronoun = text("userPronoun", "TA"),
        appTitle = text("appTitle", ai), appName = text("appName", "Chat"), phoneAppName = text("phoneAppName", appLabel),
        loginSubtitle = text("loginSubtitle"), assistantTagline = text("assistantTagline"),
        inputPlaceholder = text("inputPlaceholder", "发消息…"), loginPlaceholder = text("loginPlaceholder", "密码"),
        loginButton = text("loginButton", "登录"), avatarUrl = url("avatarUrl"), voiceUrl = url("voiceUrl").trimEnd('/'),
        callToolName = text("callToolName"), ringEnabled = data.optBoolean("ringEnabled"),
        stickersEnabled = data.optBoolean("stickersEnabled"), searchEnabled = data.optBoolean("searchEnabled"),
        drawEnabled = data.optBoolean("drawEnabled"), version = text("version"),
    )
}

/** 不复用登录客户端。启动先展示同一地址的缓存，刷新失败时静默回到中性配置。 */
internal class ConfigLoader(
    context: Context, private val scope: CoroutineScope,
    private val fetch: suspend (String) -> JSONObject = { KittyApi(it).request("/api/config") },
    private val changed: () -> Unit,
) {
    private val cache = context.getSharedPreferences("kitty.public-config", Context.MODE_PRIVATE)
    private val label = context.applicationInfo.loadLabel(context.packageManager).toString()
    private val neutral = ServerConfig(phoneAppName = label)
    private var job: Job? = null
    private var selected: String? = null

    fun select(address: String, typing: Boolean = false) {
        val base = runCatching { serverAddress(address) }.getOrNull()
        job?.cancel()
        selected = base
        val saved = base?.let { runCatching {
            cache.getString(it, null)?.let { json -> parseConfig(base, JSONObject(json), label) }
        }.getOrNull() }
        publish(saved ?: neutral)
        if (base == null) return
        job = scope.launch {
            if (typing) delay(450)
            val data = try { withTimeoutOrNull(8_000) { fetch(base) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            ensureActive()
            if (selected != base) return@launch
            val config = data?.let { parseConfig(base, it, label) } ?: neutral
            if (data != null) {
                // 只缓存公开的展示字段，不把服务器将来增加的任意内容写入本机。
                val safe = JSONObject(data, arrayOf("assistantName", "userName", "userRef", "userPronoun", "appTitle",
                    "appName", "phoneAppName", "loginSubtitle", "assistantTagline", "inputPlaceholder", "loginPlaceholder",
                    "loginButton", "avatarUrl", "voiceUrl", "callToolName", "ringEnabled", "stickersEnabled",
                    "searchEnabled", "drawEnabled", "version"))
                runCatching { cache.edit().putString(base, safe.toString()).apply() }
            }
            publish(config)
        }
    }

    private fun publish(value: ServerConfig) {
        if (value == AppConfig.current) return
        AppConfig.current = value
        changed()
    }
}
