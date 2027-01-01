package app.kitty.chat

import android.app.Activity
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject

/** 手机通道跟着常驻服务，不依赖聊天页是否存活。所有状态转换均在主线程。 */
internal class VoiceCalls(private val app: KittyApplication) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val alert = RingAlert(app)
    private var client: KittyApi? = null
    private var config = AppConfig.current
    var target = voiceTarget(config.voiceUrl); private set
    private val incomingEnabled get() = config.ringEnabled && target != null
    private var inbox = RingInbox()
    private var ringEpoch = 0L
    private var fetch: Job? = null
    private var expiry: Job? = null
    private var host: Activity? = null
    var ringing by mutableStateOf<IncomingRing?>(null); private set
    var answering by mutableStateOf<String?>(null); private set
    var active by mutableStateOf<VoiceSession?>(null); private set

    fun foreground(activity: Activity) {
        host = activity
        ringing?.let { activity.startActivity(voiceIntent(app, it.id)) }
    }

    fun background(activity: Activity) { if (host === activity) host = null }

    fun login(api: KittyApi) {
        if (client?.base != api.base || client?.token != api.token) {
            logout()
            client = api
        }
        applyConfig()
        check()
    }

    fun configChanged() {
        val listening = incomingEnabled
        val previous = target
        applyConfig()
        if (incomingEnabled && (!listening || previous !== target)) check()
    }

    private fun applyConfig() {
        val old = config
        config = AppConfig.current
        val changed = old.voiceUrl != config.voiceUrl
        if (changed) {
            target = voiceTarget(config.voiceUrl)
            // 已授权的页面不能随配置跳到另一个地址。仅关闭来电不影响已建立的通话。
            active?.let { hangup(it) }
        }
        if (changed || !incomingEnabled) {
            ringEpoch++
            fetch?.cancel()
            expiry?.cancel()
            // 保留已关闭 ID，快速重开时迟到的快照/推送也不能复活旧来电。
            inbox.current?.let { inbox.close(it.id) }
            ringing = null
            answering = null
            alert.stop()
        } else if (old.assistantName != config.assistantName || old.avatarUrl != config.avatarUrl) {
            ringing?.let { alert.start(it, inbox.remaining(it, System.currentTimeMillis()), update = true) }
        }
    }

    fun logout() {
        client = null
        scope.coroutineContext.cancelChildren()
        inbox = RingInbox()
        ringing = null; answering = null; active = null
        alert.stop()
    }

    fun check() {
        val api = client ?: return
        if (!incomingEnabled) return
        fetch?.cancel()
        val version = inbox.revision
        fetch = scope.launch {
            val data = try { api.request("/api/ring") }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return@launch }
            ensureActive()
            inbox.snapshot(version, data, System.currentTimeMillis())
            renderRing()
        }
    }

    fun receive(frame: JSONObject) {
        if (client == null || !incomingEnabled) return
        inbox.receive(frame, System.currentTimeMillis())
        renderRing()
    }

    private fun renderRing() {
        val next = inbox.current
        expiry?.cancel()
        if (next != ringing) {
            alert.stop()
            ringing = next
            if (next != null) {
                alert.start(next, inbox.remaining(next, System.currentTimeMillis()))
                host?.startActivity(voiceIntent(app, next.id))
            }
        }
        if (next != null) expiry = scope.launch {
            delay(inbox.remaining(next, System.currentTimeMillis()).coerceAtLeast(1))
            if (ringing == next) {
                inbox.close(next.id)
                renderRing() // 未接由服务器结算，不能当作拒接。
            }
        }
    }

    fun dial(api: KittyApi, sid: String?) {
        val activity = host ?: return
        if (AppConfig.current != config) configChanged()
        if (target == null) return
        if (client?.base != api.base || client?.token != api.token) login(api)
        val call = active ?: VoiceSession(UUID.randomUUID().toString(), sid).also { active = it }
        activity.startActivity(voiceIntent(app, call.id))
    }

    fun respond(id: String, answer: Boolean) {
        val api = client ?: return
        if (!incomingEnabled) return
        val epoch = ringEpoch
        val ring = ringing?.takeIf { it.id == id } ?: return
        val live = inbox.remaining(ring, System.currentTimeMillis()) > 0
        // ring-end:answered 可能先于本机 HTTP 回执，只撤响铃，接听归属以回执为准。
        if (live && answer) answering = id
        inbox.close(id)
        renderRing()
        if (!live) return
        scope.launch {
            val result = try {
                api.request("/api/ring/$id/" + if (answer) "answer" else "decline", "POST", JSONObject())
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                ensureActive()
                if (epoch != ringEpoch || (answer && answering != id)) return@launch
                if (answer) answering = null
                toast(if (answer) "接听失败" else "未能挂断来电")
                return@launch
            }
            ensureActive()
            if (!answer) return@launch
            // 不直接取消已发出的接听：若服务端已经接通，仍须在原账号下结算零时长。
            if (epoch != ringEpoch || answering != id) {
                if (result.optBoolean("ok")) report(CallReport("/api/ring/$id/end", JSONObject().put("duration_s", 0)))
                return@launch
            }
            if (result.optBoolean("ok")) {
                active?.let { hangup(it) }
                active = VoiceSession(id, answered = SystemClock.elapsedRealtime())
            } else toast(if (result.optString("status") == "answered") "已经在别的地方接了" else "电话已经挂断了")
            answering = null
        }
    }

    fun cancelAnswer() { answering = null }

    fun hangup(call: VoiceSession, failed: Boolean = false) {
        if (active !== call) return
        active = null
        call.finish(SystemClock.elapsedRealtime(), failed)?.let(::report)
    }

    private fun report(report: CallReport) {
        val api = client ?: return
        scope.launch {
            try {
                val response = api.request(report.path, "POST", report.body)
                if (!response.optBoolean("ok")) toast("通话记录未能保存")
                else ChatModel.callUpdated(api)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { toast("通话记录未能保存") }
        }
    }

    private fun toast(text: String) = Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
}
