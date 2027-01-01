package app.kitty.chat

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

// Kitty 是单账号服务。将本次登录与地址一起绑定，绝不把前一次登录的队列交给后一次。
internal fun KittyApi.ownerKey(): String = MessageDigest.getInstance("SHA-256")
    .digest("$base\u0000$token".toByteArray()).joinToString("") { "%02x".format(it) }

internal data class Delivery(
    val owner: String, val session: String?, val out: Outbound, val due: Long,
    val lastSend: Long = due, val after: String? = null, val sealed: Boolean = false,
    val interjection: Boolean = false,
    val attempted: Boolean = false, val receivedId: Long? = null, val needsRetry: Boolean = false
) {
    fun body(ownerKey: String, tools: Boolean): JSONObject {
        check(ownerKey == owner && after == null)
        return out.body(session, tools)
    }

    fun append(part: JSONArray, now: Long): Delivery {
        check(!sealed)
        val merged = mergeBlocks(listOf(out.blocks, part))
        require(merged.rows().count { it.optString("type") == "image" } <= ATTACHMENT_IMAGES) { TOO_MANY_IMAGES }
        require(merged.toString().toByteArray().size < ATTACHMENT_BYTES - 4096) { CONTENT_TOO_LARGE }
        return copy(out = out.copy(blocks = merged), lastSend = now, due = if (interjection) now else nextFlush(now, now, false))
    }

    fun json(store: (JSONObject) -> String): JSONObject {
        val content = JSONArray()
        for (b in out.blocks.rows()) {
            if (b.optString("type") == "image" || b.optString("text").startsWith("【文件："))
                content.put(JSONObject().put("ref", store(b)))
            else content.put(b)
        }
        return JSONObject().put("owner", owner).put("session", session).put("cid", out.cid)
            .put("edit", out.edit).put("parent", out.parent.takeIf { out.edit || out.hasToolResults })
            .put("root", out.edit && out.root).put("content", content).put("results", out.results)
            .put("due", due).put("lastSend", lastSend).put("after", after).put("sealed", sealed)
            .put("interjection", interjection).put("attempted", attempted).put("receivedId", receivedId)
            .put("needsRetry", needsRetry)
    }

    companion object {
        fun read(j: JSONObject, owner: String, load: (String) -> JSONObject): Delivery {
            check(j.getString("owner") == owner)
            val content = JSONArray()
            for (b in j.getJSONArray("content").rows()) content.put(b.streamString("ref")?.let(load) ?: b)
            // 旧队列的 parent/root 只是当时的路径快照，不能据此认定为编辑。
            val edit = j.optBoolean("edit")
            val results = j.optJSONArray("results")
            val parent = j.messageId("parent").takeIf { edit || (results?.length() ?: 0) > 0 }
            return Delivery(owner, j.streamString("session"), Outbound(content, parent,
                root = edit && j.getBoolean("root"), cid = j.getString("cid"), results = results, edit = edit),
                j.getLong("due"), j.getLong("lastSend"), j.streamString("after"), j.getBoolean("sealed"),
                j.getBoolean("interjection"), j.optBoolean("attempted", j.getBoolean("sealed")),
                j.messageId("receivedId"), j.optBoolean("needsRetry"))
        }
    }
}

// ACK 只表示服务器收到了用户消息。保留原 CID 和请求，直到生成结束或用户放弃。
internal fun List<Delivery>.received(cid: String, session: String, user: Long): List<Delivery> {
    val current = firstOrNull { it.out.cid == cid } ?: return this
    require(current.receivedId == null || current.receivedId == user)
    return listOf(current.copy(session = session, receivedId = user, attempted = true, sealed = true)) + ack(cid, session, user)
}

// 新会话还没有 sid，插话先绑定正在发送的 CID；只允许该 CID 的真实回执补齐目标。
internal fun List<Delivery>.ack(cid: String, session: String, user: Long): List<Delivery> {
    val item = firstOrNull { it.out.cid == cid } ?: return this
    require(user > 0 && session.isNotBlank() && (item.session == null || item.session == session))
    return filterNot { it === item }.map {
        if (it.after != cid) it else it.copy(session = session, after = null)
    }
}

// 用户主动放弃：这条和靠它定位的后续一起出队，文字退回输入框；图片没法退回，要重新选。
internal class Abandoned(val remaining: List<Delivery>, val text: String, val images: Boolean)
internal fun List<Delivery>.abandon(cid: String): Abandoned {
    val dropped = filter { it.out.cid == cid || it.after == cid }
    val text = dropped.filter { it.out.blocks.length() > 0 }.map { editableText(localMessage("user", it.out.blocks)).trim() }
        .filter(String::isNotBlank)
    return Abandoned(filterNot { it in dropped }, text.joinToString("\n\n"),
        dropped.any { row -> row.out.blocks.rows().any { it.optString("type") == "image" } })
}

// 单写者：ChatModel 的 IO 写入链。先写附件，再原子换索引，最后才回收失去引用的附件。
internal class Outbox(private val context: Context, private val vault: ChatVault, val owner: String) {
    private val dir = File(context.noBackupFilesDir, "outbox/$owner")
    private val index = AtomicFile(File(dir, "index"))
    private val refs = java.util.IdentityHashMap<JSONObject, String>()
    private fun write(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (e: Exception) { file.failWrite(stream); throw e }
    }
    private fun prune() {
        val keep = refs.values.toSet()
        dir.listFiles()?.filter { it.name.startsWith("part-") && it.name !in keep }?.forEach { it.delete() }
    }
    fun load(): List<Delivery> {
        val data = try { index.readFully() } catch (_: java.io.FileNotFoundException) { return emptyList() }
        val rows = JSONArray(vault.unseal(owner, data)).rows().map { row ->
            Delivery.read(row, owner) { name ->
                check(name.matches(Regex("part-[a-f0-9-]{36}")))
                JSONObject(vault.unseal("$owner:$name", AtomicFile(File(dir, name)).readFully())).also { refs[it] = name }
            }
        }
        prune()
        return rows
    }
    fun save(rows: List<Delivery>) {
        val used = java.util.IdentityHashMap<JSONObject, String>()
        val json = JSONArray()
        for (row in rows) {
            check(row.owner == owner)
            json.put(row.json { b ->
                val name = refs[b] ?: "part-${UUID.randomUUID()}".also {
                    write(AtomicFile(File(dir, it)), vault.seal("$owner:$it", b.toString()))
                }
                used[b] = name
                name
            })
        }
        if (rows.isEmpty()) index.delete() else write(index, vault.seal(owner, json.toString()))
        refs.clear(); refs.putAll(used); prune()
        if (rows.isEmpty()) dir.delete()
    }
}

/** 与前台共用同一个发送者；系统重新拉起进程时不需要 Activity。 */
class OutboxJob : JobService() {
    companion object {
        private const val ID = 7303
        fun ensure(context: Context, due: Long) {
            if (context.getSystemService(JobScheduler::class.java).getPendingJob(ID) == null) arm(context, due)
        }
        fun arm(context: Context, due: Long) {
            val job = JobInfo.Builder(ID, ComponentName(context, OutboxJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                .setMinimumLatency((due - System.currentTimeMillis()).coerceAtLeast(0)).build()
            check(context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS)
        }
    }
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        running = CoroutineScope(Dispatchers.Main).launch {
            val retry = try { ChatModel.shared(application).resumeOutbox() }
            catch (e: CancellationException) { throw e } catch (_: Exception) { true }
            jobFinished(params, retry)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }
}
