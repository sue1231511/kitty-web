package app.kitty.chat

import org.json.JSONObject
import java.util.UUID

internal data class IncomingRing(val id: String, val expires: Long)

/** 同一个来电可能同时从 GET 和手机通道到达。旧的 GET 不能覆盖较新的推送或本机操作。 */
internal class RingInbox {
    private var skew = 0L
    private val finished = linkedSetOf<String>()
    var revision = 0L; private set
    var current: IncomingRing? = null; private set

    fun remaining(ring: IncomingRing, now: Long) = ring.expires - (now + skew)

    fun snapshot(version: Long, data: JSONObject, now: Long) {
        if (version != revision || !data.has("ring")) return
        skew = data.optLong("now", now) - now
        val r = data.optJSONObject("ring")
        if (r == null || r.optString("status") != "ringing") {
            current?.let { close(it.id) }
        } else show(r, now)
    }

    fun receive(data: JSONObject, now: Long) {
        when (data.optString("type")) {
            "ring" -> show(data, now)
            "ring-end" -> data.streamString("id")?.let(::close)
        }
    }

    private fun show(data: JSONObject, now: Long) {
        val id = data.streamString("id") ?: return
        if (id in finished) return
        val next = IncomingRing(id, data.optLong("expires_at"))
        if (remaining(next, now) <= 0) return
        revision++
        current?.takeIf { it.id != id }?.let { close(it.id) }
        current = next
    }

    fun close(id: String) {
        revision++
        if (current?.id == id) current = null
        finished.add(id)
        if (finished.size > 64) finished.remove(finished.first())
    }
}

internal data class CallReport(val path: String, val body: JSONObject)

/** 通话时长走单调时钟。来电从接听成功起计；去电优先 connected，旧语音页回退 ready。 */
internal class VoiceSession(val id: String, private val session: String? = null, private val answered: Long? = null) {
    private var ready: Long? = null
    private var connected: Long? = null
    private var ended = false

    fun event(type: String, now: Long) {
        when (type) {
            "ready" -> if (ready == null) ready = now
            "connected" -> if (connected == null) connected = now
        }
    }

    fun finish(now: Long, failed: Boolean = false): CallReport? {
        if (ended) return null
        ended = true
        val from = answered ?: connected ?: ready
        val elapsed = if (from == null) 0L else (now - from).coerceAtLeast(0)
        val duration = (elapsed + 500) / 1000
        if (answered != null) return CallReport("/api/ring/$id/end", JSONObject().put("duration_s", duration))
        val body = JSONObject().put("cid", "call-" + UUID.randomUUID()).put("session_id", session)
        if (failed || elapsed < 2000) body.put("result", "cancelled")
        else body.put("result", "ended").put("duration_s", duration)
        return CallReport("/api/call/out", body)
    }
}
