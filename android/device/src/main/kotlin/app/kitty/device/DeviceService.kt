package app.kitty.device

import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val UNKNOWN_STOP = "停止未确认，请直接检查设备并手动关机"

internal data class DeviceState(
    val title: String = "未连接",
    val note: String = "",
    val address: String = "",
    val name: String = "",
    val active: Boolean = false,
    val warning: Boolean = false,
    val stopping: Boolean = false,
    val disconnecting: Boolean = false,
)

// 只在主线程发布。离开页面不取消服务，也不保留 Activity 引用。
internal object DeviceSession {
    var state by mutableStateOf(DeviceState())
    private const val PREFS = "kitty_device_safety"
    private const val KEY = "unconfirmed"

    fun restore(context: Context) {
        if (state == DeviceState() && context.getSharedPreferences(PREFS, 0).getBoolean(KEY, false)) {
            state = DeviceState("上次连接已中断", UNKNOWN_STOP, warning = true)
        }
    }

    fun mark(context: Context, unconfirmed: Boolean) {
        context.getSharedPreferences(PREFS, 0).edit().putBoolean(KEY, unconfirmed).apply()
    }

    fun connect(context: Context, device: Nearby) {
        if (state.active) return
        state = DeviceState("正在连接", "正在启动设备服务", device.address, device.name, active = true)
        try {
            context.startForegroundService(Intent(context, DeviceService::class.java)
                .setAction(DeviceService.CONNECT).putExtra("address", device.address))
        } catch (_: RuntimeException) {
            state = DeviceState("无法连接", "请在前台操作，并检查蓝牙权限和系统后台运行限制", warning = true)
        }
    }

    fun command(context: Context, action: String) {
        if (!state.active) return
        try {
            context.startService(Intent(context, DeviceService::class.java).setAction(action))
        } catch (_: RuntimeException) {
            state = state.copy(note = "指令未送达，$UNKNOWN_STOP", warning = true)
        }
    }
}

private class Reply(raw: String) {
    private val json = JSONObject(raw)
    val state = json.getString("state")
    val name = json.optString("name")
    val address = json.optString("address")
    val message = json.optString("message")
    val stopped = json.optBoolean("stopped", false)
}

class DeviceService : Service() {
    internal companion object {
        const val CONNECT = "app.kitty.device.CONNECT"
        const val STOP = "app.kitty.device.STOP"
        const val DISCONNECT = "app.kitty.device.DISCONNECT"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notification by lazy { DeviceNotification(this) }
    private var running = false
    private var pendingStop = false
    private var pendingDisconnect = false
    private var busy = false
    private var stopFailed = false
    private var connected = false
    private val current get() = DeviceSession.state

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            CONNECT -> if (!running) begin(intent.getStringExtra("address").orEmpty())
            STOP -> if (running && !current.disconnecting && !current.stopping) {
                pendingStop = true
                publish(current.copy(stopping = true, note = "正在写入全部停止，尚未确认"))
                pump()
            }
            DISCONNECT -> if (running && !current.disconnecting) {
                pendingDisconnect = true
                pump()
            }
        }
        if (!running) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun begin(address: String) {
        try {
            notification.createChannel()
            if (!BluetoothAdapter.checkBluetoothAddress(address) || !notification.visible()) {
                DeviceSession.state = DeviceState("未连接", "请先允许应用通知并打开蓝牙设备控制渠道", warning = true)
                return
            }
            val initial = current.copy(title = "正在连接", note = "等待设备响应", address = address, active = true)
            val ongoing = notification.build(initial)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(DeviceNotification.ID, ongoing, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else startForeground(DeviceNotification.ID, ongoing)
            DeviceSession.state = initial
        } catch (_: RuntimeException) {
            DeviceSession.state = DeviceState("无法启动设备服务", "请检查蓝牙和通知权限", warning = true)
            return
        }
        running = true
        DeviceSession.mark(this, true)
        execute(CONNECT)
    }

    // 每次只发一个 JNI 调用。停止优先于等待中的断开与轮询，不等待轮询间隔。
    private var poll: kotlinx.coroutines.Job? = null
    private fun pump() {
        if (!running || busy) return
        poll?.cancel()
        when {
            pendingStop -> {
                pendingStop = false
                execute(STOP)
            }
            pendingDisconnect -> {
                pendingDisconnect = false
                publish(current.copy(disconnecting = true, note = "正在停止并断开连接"))
                execute(DISCONNECT)
            }
            else -> poll = scope.launch {
                delay(800)
                if (running && !busy) execute("status")
            }
        }
    }

    private fun execute(action: String) {
        busy = true
        val address = current.address
        scope.launch {
            val reply = try {
                withContext(Dispatchers.IO) {
                    Reply(when (action) {
                        CONNECT -> NativeBle.connect(address)
                        STOP -> NativeBle.stop()
                        DISCONNECT -> NativeBle.disconnect()
                        else -> NativeBle.status()
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: LinkageError) {
                finish("蓝牙组件不可用", "请检查本机蓝牙库，$UNKNOWN_STOP", true)
                return@launch
            } catch (_: Exception) {
                null
            }
            busy = false
            if (!running) return@launch
            if (reply == null) {
                stopFailed = true
                publish(current.copy(title = "设备响应异常", note = UNKNOWN_STOP, warning = true,
                    stopping = pendingStop, disconnecting = false))
            } else {
                receive(action, reply)
            }
            pump()
        }
    }

    private fun receive(action: String, result: Reply) {
        val live = result.state == "connected" || result.state == "connecting"
        if (action == DISCONNECT) {
            when {
                live -> {
                    stopFailed = true
                    publish(current.copy(disconnecting = false, warning = true,
                        note = "断开未完成，$UNKNOWN_STOP。${result.message}"))
                }
                result.stopped && result.state in setOf("idle", "disconnected") ->
                    finish("已断开", "停止写入已确认，连接已释放", false)
                else -> finish("断开时停止未确认", "$UNKNOWN_STOP。${result.message}", true)
            }
            return
        }
        if (action == STOP) {
            val confirmed = result.state == "connected" && result.stopped
            stopFailed = !confirmed
            publish(current.copy(stopping = false, warning = !confirmed,
                note = if (confirmed) "全部停止已写入" else "$UNKNOWN_STOP。${result.message}"))
            // 写入失败不代表连接已释放，保留停止入口，交由下一次状态查询确认。
            return
        }
        if (pendingStop || pendingDisconnect) return
        if (!live || (connected && result.state != "connected")) {
            val title = if (connected) "连接已中断" else "连接未建立"
            finish(title, "$UNKNOWN_STOP。${result.message}", true)
            return
        }
        connected = result.state == "connected"
        val note = when {
            stopFailed -> current.note
            result.stopped && connected -> "全部停止已写入"
            else -> result.message.ifBlank { if (connected) "尚未确认停止" else "等待设备响应" }
        }
        publish(current.copy(
            title = if (connected) "已连接" else "正在连接",
            name = result.name.ifBlank { current.name }, address = result.address.ifBlank { current.address },
            note = note, warning = stopFailed, disconnecting = false,
        ))
    }

    private fun publish(state: DeviceState) {
        if (state == current) return
        DeviceSession.state = state
        try { notification.update(state) } catch (_: RuntimeException) { /* 通知权限可能已被收回，仍允许停止 */ }
    }

    private fun finish(title: String, note: String, warning: Boolean) {
        running = false
        poll?.cancel()
        busy = false
        pendingStop = false
        pendingDisconnect = false
        connected = false
        stopFailed = false
        DeviceSession.mark(this, warning)
        stopForeground(STOP_FOREGROUND_REMOVE)
        val final = DeviceState(title, note, current.address, current.name, warning = warning)
        DeviceSession.state = final
        if (warning) {
            try { notification.update(final) } catch (_: RuntimeException) { /* 页面仍显示未确认 */ }
        }
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (running) DeviceSession.state = DeviceState("设备服务已中断", UNKNOWN_STOP, warning = true)
        super.onDestroy()
    }
}
