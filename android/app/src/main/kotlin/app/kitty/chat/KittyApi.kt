package app.kitty.chat

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

class ApiError(
    val status: Int,
    message: String,
    val sessionId: String? = null,
    val userId: Long? = null,
    val code: String? = null
) : Exception(message)

private const val MIB = 1024 * 1024
private const val JSON = "application/json"
private const val SSE = "text/event-stream"

// Append to the configured base (which may have a path prefix), never resolve a supplied URL.
internal fun apiUrl(base: String, path: String): URL {
    require(path.startsWith("/api/")) { "只允许访问本站 API" }
    val origin = URI.create(base)
    val target = URI.create(base + path)
    require(origin.scheme.equals("https", true) && !origin.host.isNullOrBlank() &&
        origin.rawUserInfo == null && origin.rawQuery == null && origin.rawFragment == null &&
        target.rawAuthority == origin.rawAuthority && target.rawFragment == null &&
        target.path.none { it == '\\' || it.isISOControl() } &&
        target.path.split('/').none { it == "." || it == ".." }) { "无效的 API 地址" }
    return target.toURL()
}

internal fun apiFailure(status: Int, data: JSONObject?): ApiError {
    val fallback = if (status == 401) "请先登录" else "HTTP $status"
    return ApiError(status, data?.streamString("error") ?: fallback,
        data?.streamString("session_id"), data?.messageId("user_message_id"), data?.streamString("code"))
}

class KittyApi internal constructor(
    val base: String, val token: String,
    private val connect: (URL) -> HttpURLConnection
) {
    constructor(base: String, token: String = "") : this(base, token, { it.openConnection() as HttpURLConnection })
    suspend fun request(path: String, method: String = "GET", body: JSONObject? = null): JSONObject =
        exchange(path, method, body, JSON) { connection ->
            if (connection.responseCode == 204) JSONObject() else connection.readObject()
        }

    suspend fun media(path: String): ByteArray = exchange(path, "GET", null, "image/*, $JSON") { connection ->
        connection.inputStream.use { it.readLimited(24 * MIB) }
    }

    suspend fun stream(
        body: JSONObject, onLine: () -> Unit = {}, onFrame: suspend (StreamFrame) -> Unit
    ): StreamFrame {
        val caller = currentCoroutineContext().minusKey(Job)
        return exchange("/api/chat", "POST", body, "$SSE, $JSON") { connection ->
            val emit: suspend (StreamFrame) -> Unit = { frame -> withContext(caller) { onFrame(frame) } }
            when (connection.contentType?.substringBefore(';')?.trim()?.lowercase()) {
                SSE -> connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                    readChatStream(it, onLine, emit)
                }
                JSON -> duplicateFrame(connection.readObject()).also { emit(it) }
                else -> throw IOException("聊天接口返回了未知格式")
            }
        }
    }

    /**
     * 服务器主动推送：连着 /api/events，有变化就交出一条 sync（内容和 /api/sync 一样）。连接断了就正常返回。
     * 格式不对的一条跳过，不发事件名的（比如心跳注释）根本到不了这里。
     */
    suspend fun events(session: String?, onOpen: suspend () -> Unit = {}, onLine: () -> Unit = {},
                       onSync: suspend (JSONObject) -> Unit) {
        val caller = currentCoroutineContext().minusKey(Job)
        exchange("/api/events" + (session?.let { "?session=$it" } ?: ""), "GET", null, SSE) { connection ->
            if (connection.contentType?.substringBefore(';')?.trim()?.lowercase() != SSE) {
                throw IOException("推送接口返回了未知格式")
            }
            withContext(caller) { onOpen() }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                readEvents(it, onLine) { name, data ->
                    if (name != "sync") return@readEvents
                    val sync = try { JSONObject(data) } catch (_: JSONException) { null } ?: return@readEvents
                    withContext(caller) { onSync(sync) }
                }
            }
        }
    }

    private suspend fun <T> exchange(
        path: String, method: String, body: JSONObject?, accept: String,
        receive: suspend (HttpURLConnection) -> T
    ): T = withContext(Dispatchers.IO) {
        val url = apiUrl(base, path)
        val login = path.substringBefore('?') == "/api/login"
        val payload = body?.toString()?.toByteArray(Charsets.UTF_8)
        val limit = if (login || path == "/api/chat/stop") 10 * 1024 else 20 * MIB
        if (payload != null && payload.size > limit) throw ApiError(413, "请求体太大")
        ensureActive()
        val connection = connect(url)
        // Socket reads don't reliably respond to thread interrupts. This child runs on IO and
        // disconnects even when the request coroutine is blocked in connect, write or read.
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { connection.disconnect() }
        }
        try {
            connection.apply {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 15_000
                readTimeout = 40_000 // server sends : ping every 15 s
                requestMethod = method
                setRequestProperty("Accept", accept)
                if (!login && token.isNotEmpty()) {
                    require(token.all { it in '!'..'~' }) { "无效的登录凭据" }
                    setRequestProperty("Authorization", "Bearer $token")
                }
                if (payload != null || method != "GET") {
                    setRequestProperty("Content-Type", "$JSON; charset=utf-8")
                }
                if (payload != null) {
                    doOutput = true
                    setFixedLengthStreamingMode(payload.size)
                    outputStream.use { it.write(payload) }
                }
            }
            ensureActive()
            val status = connection.responseCode
            if (status < 0) throw IOException("服务器没有返回 HTTP 状态")
            if (status !in 200..299) {
                val error = try {
                    connection.errorStream?.use { JSONObject(it.readLimited(MIB).toString(Charsets.UTF_8)) }
                } catch (_: JSONException) { null } catch (_: IOException) { null }
                ensureActive()
                throw apiFailure(status, error)
            }
            receive(connection)
        } catch (e: IOException) {
            ensureActive() // a disconnect caused by cancellation is not an unsent request
            throw e
        } finally {
            closer.cancel()
        }
    }
}

private suspend fun HttpURLConnection.readObject(): JSONObject {
    val text = inputStream.use { it.readLimited(64 * MIB).toString(Charsets.UTF_8) }
    return try { JSONObject(text) } catch (e: JSONException) {
        throw IOException("服务器没有返回有效的 JSON 对象", e)
    }
}

private suspend fun InputStream.readLimited(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        if (count > limit - output.size()) throw IOException("服务器响应过大")
        output.write(buffer, 0, count)
    }
}
