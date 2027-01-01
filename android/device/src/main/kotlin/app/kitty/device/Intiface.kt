package app.kitty.device

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class IntifaceState(
    val automatic: Boolean = false,
    val running: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
) {
    fun result(raw: String): IntifaceState {
        val reply = JSONObject(raw)
        return copy(
            running = reply.optBoolean("bound", running), busy = false,
            error = reply.optString("message").takeIf { it.isNotBlank() },
        )
    }
}

// 只在主线程改变状态。进程持有启动/停止操作，离开设备页不会取消操作或丢失回执。
object Intiface {
    const val PORT = 12345
    const val URL = "ws://127.0.0.1:$PORT"
    private const val AUTO = "auto_start"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var opened = false
    internal var state by mutableStateOf(IntifaceState())
        private set

    private fun preferences(context: Context) = context.getSharedPreferences("kitty_intiface", 0)

    // 每次进程首次打开时才读开关；旋转屏幕、回到设备页都不能撤销一次手动停止。
    fun onOpen(context: Context) {
        if (opened) return
        opened = true
        state = state.copy(automatic = preferences(context).getBoolean(AUTO, false))
        if (state.automatic) toggle()
    }

    internal fun automatic(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(AUTO, enabled).apply()
        state = state.copy(automatic = enabled)
    }

    internal fun toggle() {
        if (state.busy) return
        val stop = state.running
        state = state.copy(busy = true, error = null)
        scope.launch {
            query { if (stop) NativeBle.unlisten() else NativeBle.listen(PORT.toString()) }
        }
    }

    internal suspend fun refresh() {
        if (!state.running || state.busy) return
        query { NativeBle.intiface() }
    }

    private suspend fun query(operation: () -> String) {
        val before = state
        val result = try {
            withContext(Dispatchers.IO) { before.result(operation()) }
        } catch (_: LinkageError) {
            before.copy(busy = false, error = "蓝牙组件不可用")
        } catch (_: RuntimeException) {
            before.copy(busy = false, error = "无法确认本机服务状态，请重试")
        } catch (_: org.json.JSONException) {
            before.copy(busy = false, error = "本机服务响应异常")
        }
        // 轮询可能晚于手动停止返回；不让旧结果覆盖新操作或开关。
        if (before.busy || state === before) state = result.copy(automatic = state.automatic)
    }
}
