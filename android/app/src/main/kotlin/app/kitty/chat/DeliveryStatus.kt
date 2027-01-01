package app.kitty.chat

import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

// After a lost ACK, the durable server state decides whether a POST is still needed.
internal suspend fun deliveryStatus(client: KittyApi, row: Delivery): StreamFrame? {
    val cid = URLEncoder.encode(row.out.cid, "UTF-8")
    val status = try { client.request("/api/chat/status?client_msg_id=$cid") }
    catch (e: ApiError) {
        if (e.status == 404 && row.receivedId == null) return null // pre-status server: same CID deduplicates
        throw e
    }
    val state = status.streamString("state")
    if (state == "missing" && row.receivedId == null) return null
    val session = status.streamString("session_id")
    val user = status.messageId("user_message_id")
    if (session == null || user == null || user <= 0 || row.session != null && row.session != session ||
        row.receivedId != null && row.receivedId != user) throw ApiError(409, "原消息回执不匹配，已暂停投递")
    return when (state) {
        "failed" -> null
        "running", "completed", "stopped" -> duplicateFrame(status.put("duplicate", true))
        else -> throw IOException("消息状态未知")
    }
}

// 只对普通消息补当前会话的历史。显式编辑、重新生成和工具回执不能改挂到最新一条。
private suspend fun beforeSend(client: KittyApi, item: Delivery, local: MessagePath?): MessagePath? {
    val id = item.session ?: return null
    if (item.out.edit || item.out.regenerate || item.out.hasToolResults) return null
    val session = client.request(syncUrl(id)).optJSONObject("session") ?: throw IOException("缺少当前会话状态")
    if (session.optBoolean("gone")) throw ApiError(404, "原会话已删除，待发消息未转到其他会话", id)
    if (session.optBoolean("streaming")) throw ApiError(409, "会话正在回复", id, code = "session_busy")
    val expected = session.streamString("sig") ?: throw IOException("缺少当前会话签名")
    if (local?.sig == expected) return null
    return syncPath(id, local?.rows.orEmpty(), local?.sig, expected, local?.hasMore == true) { client.request(it) }
}

internal suspend fun sendOrResume(
    client: KittyApi, item: Delivery, body: JSONObject, reconcile: Boolean,
    onLine: () -> Unit, local: MessagePath? = null, onPosting: (MessagePath?) -> Unit = {},
    onFrame: suspend (StreamFrame) -> Unit,
): StreamFrame {
    // 先查原 CID：已收到的消息不再对账重发；确实要 POST 才刷新会话。
    if (reconcile) deliveryStatus(client, item)?.let { onFrame(it); return it }
    val updated = beforeSend(client, item, local)
    onPosting(updated)
    return client.stream(body, onLine, onFrame)
}
