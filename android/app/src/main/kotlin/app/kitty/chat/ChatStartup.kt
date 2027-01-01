package app.kitty.chat

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class Startup(
    val list: Deferred<Result<JSONObject>>, val sid: String?, val path: MessagePath,
    val sync: JSONObject?, val gone: Boolean,
)

internal fun syncUrl(id: String?) = "/api/sync" + (id?.let { "?session=$it" } ?: "")

// 列表属于连接循环，不属于首屏的等待范围。只有不知道目标或目标已删除才用它选会话。
internal suspend fun CoroutineScope.fetchStartup(
    client: KittyApi, verify: Boolean, target: String?, pinned: Boolean,
    onPage: (String?, MessagePath) -> Unit = { _, _ -> }, verified: () -> Unit,
): Startup {
    val list = async {
        try { Result.success(client.request("/api/sessions")) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    try {
        return kotlinx.coroutines.coroutineScope {
            val login = async {
                if (verify) verifyRestoredLogin(client)
                verified()
            }
            suspend fun latest() = conversations(list.await().getOrThrow()).firstOrNull { it.id != target }?.id
            suspend fun page(id: String): MessagePath? = try {
                MessagePath(client.request(pageUrl(id)))
            } catch (e: ApiError) { if (e.status == 404) null else throw e }
            fun sync(watching: String?) = async {
                try { client.request(syncUrl(watching)) }
                catch (_: IOException) { null }
                catch (e: ApiError) { if (e.status == 401) throw e else null }
            }
            // 没有缓存会话也先发全局同步，不让慢列表挡住冷启动。选到会话后再取它的签名。
            var live = sync(target)
            var id = if (target != null || pinned) target else latest()
            if (id != target) {
                live.cancel()
                live = sync(id)
            }
            var records = id?.let { page(it) }
            val gone = id != null && records == null
            if (gone && !pinned) {
                id = latest()
                live.cancel()
                live = sync(id)
                records = id?.let { page(it) }
            }
            var path = records ?: MessagePath(emptyList(), "0:0")
            onPage(id, path)
            val state = withTimeoutOrNull(250) { live.await() }.takeUnless { gone && pinned }
            live.cancel()
            val session = state?.optJSONObject("session")
            val expected = session?.streamString("sig")
            if (id != null && expected != null && expected != path.sig && !session.optBoolean("gone")) {
                path = syncPath(id, path.rows, path.sig, expected, path.hasMore) { client.request(it) }
                onPage(id, path)
            }
            login.await()
            Startup(list, id, path, state, gone)
        }
    } catch (e: Exception) {
        list.cancel()
        throw e
    }
}
