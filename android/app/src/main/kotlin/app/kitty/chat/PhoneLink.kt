package app.kitty.chat

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

private const val HEARTBEAT = 20_000L
private const val CALL_TIMEOUT = 180_000L

internal fun phoneRequest(api: KittyApi): Request {
    val base = serverAddress(api.base)
    return Request.Builder().url("wss://${base.substringAfter("://")}/ws/phone")
        .header("Authorization", "Bearer ${api.token}").build()
}

/** 连接与当前登录共存。回调都串行交回主线程，蓝牙查询用自己的 IO 线程。 */
internal class PhoneConnection(
    private val scope: CoroutineScope,
    private val sockets: WebSocket.Factory,
    private val request: Request,
    private val hello: String,
    private val clock: () -> Long,
    private val execute: suspend (String, String?, JSONObject?) -> JSONObject,
    private val onRing: (JSONObject) -> Unit = {},
    private val onConnected: () -> Unit = {},
) {
    private var socket: WebSocket? = null
    private var retry: Job? = null
    private var heartbeat: Job? = null
    private var nextDelay = 1000L
    private var lastMessage = 0L
    private val calls = mutableMapOf<String, Job>()
    private var started = false

    fun start() {
        if (started) return
        started = true
        connect()
    }

    fun stop() {
        started = false
        retry?.cancel(); retry = null
        disconnect()
    }

    fun networkRestored() {
        if (!started) return
        retry?.cancel(); retry = null
        disconnect()
        nextDelay = 1000L
        connect()
    }

    private fun disconnect() {
        val old = socket
        socket = null
        heartbeat?.cancel(); heartbeat = null
        val pending = calls.values.toList()
        calls.clear()
        pending.forEach { it.cancel() }
        old?.cancel()
    }

    private fun reconnect() {
        disconnect()
        if (!started || retry?.isActive == true) return
        val wait = nextDelay
        nextDelay = (wait * 2).coerceAtMost(60_000L)
        retry = scope.launch {
            delay(wait)
            retry = null
            connect()
        }
    }

    private fun send(ws: WebSocket, text: String) {
        if (ws === socket && !ws.send(text)) reconnect()
    }

    private fun receive(ws: WebSocket, text: String) {
        val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
        lastMessage = clock()
        when (frame.streamString("type")) {
            "ping" -> send(ws, """{"type":"pong"}""")
            "pong" -> Unit
            "ring", "ring-end" -> onRing(frame)
            "call" -> {
                val id = frame.streamString("id") ?: return
                if (calls.containsKey(id)) return
                // 不在 WebSocket 的读线程等工具，后来的调用和心跳可随时返回。
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val answer = try {
                            withTimeoutOrNull(CALL_TIMEOUT) {
                                execute(id, frame.streamString("name"), frame.optJSONObject("input"))
                            } ?: toolAnswer(id, "手机工具执行超时", true)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { toolAnswer(id, "手机工具执行失败", true) }
                        ensureActive()
                        send(ws, phoneResult(answer).toString())
                    } finally {
                        if (calls[id] === coroutineContext.job) calls.remove(id)
                    }
                }
                calls[id] = job
                job.start()
            }
        }
    }

    private fun connect() {
        if (!started || socket != null) return
        try { socket = sockets.newWebSocket(request, listener) }
        catch (_: Exception) { reconnect() }
    }

    private val listener = object : WebSocketListener() {
        private fun current(ws: WebSocket, action: () -> Unit) {
            scope.launch { if (started && socket === ws) action() }
        }
        override fun onOpen(webSocket: WebSocket, response: Response) = current(webSocket) {
            if (!webSocket.send(hello)) { reconnect(); return@current }
            nextDelay = 1000L
            onConnected()
            lastMessage = clock()
            heartbeat = scope.launch {
                while (isActive) {
                    delay(HEARTBEAT)
                    if (clock() - lastMessage >= 3 * HEARTBEAT) { reconnect(); break }
                    send(webSocket, """{"type":"ping"}""")
                }
            }
        }
        override fun onMessage(webSocket: WebSocket, text: String) = current(webSocket) { receive(webSocket, text) }
        private fun closed(ws: WebSocket, code: Int) = current(ws) {
            // Kitty 4002 表示另一台手机已经接管；旧连接不能再反过来顶掉新连接。
            if (code == 4002) stop() else reconnect()
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = closed(webSocket, code)
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closed(webSocket, code)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = current(webSocket) {
            if (response?.code == 401) stop() else reconnect()
        }
    }
}

internal class PhoneLink(private val app: Application, private val api: KittyApi) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val network = app.getSystemService(ConnectivityManager::class.java)
    private var active: Network? = null
    private var validated = false
    private var connection: PhoneConnection? = null
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scope.launch {
                if (network != active) {
                    active = network
                    validated = true // 新默认网络立即尝试，不等系统联网检测结束。
                    connection?.networkRestored()
                }
            }
        }
        override fun onLost(network: Network) {
            scope.launch { if (network == active) { active = null; validated = false } }
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            scope.launch {
                val ready = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val restored = ready && (!validated || active != network)
                active = network
                validated = ready
                if (restored) connection?.networkRestored()
            }
        }
    }

    fun start() {
        scope.launch {
            val (factory, hello) = withContext(Dispatchers.IO) {
                val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
                http to phoneHello(Build.MODEL, version).toString()
            }
            val manager = network
            if (manager != null) {
                active = manager.activeNetwork
                validated = manager.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                runCatching { manager.registerDefaultNetworkCallback(callback) }
            }
            val voice = (app as KittyApplication).calls
            connection = PhoneConnection(scope, factory, phoneRequest(api), hello, SystemClock::elapsedRealtime,
                execute = { id, name, input -> runPhoneTool(app, id, name, input) },
                onRing = voice::receive, onConnected = voice::check).also { it.start() }
        }
    }

    fun stop() {
        runCatching { network?.unregisterNetworkCallback(callback) }
        connection?.stop()
        scope.cancel()
    }

    companion object {
        private val http by lazy { OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build() }
    }
}
