package app.kitty.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// 主线程单消费者。主动对账优先于旧推送；网络请求期间只保留最后一份状态。
internal class SyncInbox {
    data class Push(val id: String?, val version: Long, val data: JSONObject)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var latest: Push? = null
    private var poll = false
    private var pending = false
    private var inFlight: Job? = null

    // 主动唤醒可中断旧的 GET，但不取消连接循环、推送或发送任务。
    suspend fun reconcile(block: suspend () -> Unit) = supervisorScope {
        val task = async(start = CoroutineStart.LAZY) { block() }
        inFlight = task
        try {
            task.await()
        } catch (e: CancellationException) {
            ensureActive()
            if (!poll) throw e
        } finally {
            if (inFlight === task) inFlight = null
        }
    }

    fun push(value: Push) {
        latest = value
        wake.trySend(Unit)
    }

    fun request() {
        poll = true
        inFlight?.cancel()
        wake.trySend(Unit)
    }

    fun defer() { pending = true }
    fun drain(blocked: Boolean) {
        if (pending && !blocked) {
            pending = false
            request()
        }
    }

    // null 表示主动请求或定时兜底，重新读取当前会话，绝不回放编辑前的快照。
    suspend fun next(wait: Long): Push? {
        withTimeoutOrNull(wait) { wake.receive() } ?: return null
        val value = latest.takeUnless { poll }
        latest = null
        poll = false
        return value
    }
}

internal fun syncRetryDelay(failures: Int) = if (failures <= 1) 0L else eventsDelay(failures - 2)
internal fun eventsStale(idleMs: Long) = idleMs >= 35_000L // 允许错过两次 15 秒心跳
