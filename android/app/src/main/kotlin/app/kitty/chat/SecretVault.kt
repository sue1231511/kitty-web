package app.kitty.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal data class McpServer(val name: String, val url: String, val secret: String, val enabled: Boolean)
internal data class VaultKey(val name: String, val updatedAt: Long, val domain: String = "")
internal data class McpOverview(val servers: List<McpServer>, val vault: List<VaultKey>)

private val dnsLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
private val requestIdPattern = Regex("[A-Za-z0-9_-]{24}")
internal fun JSONObject.secretRequestId() = streamString("request_id")?.takeIf { requestIdPattern.matches(it) }

/** 只接受精确 ASCII 主机名，不能把网址、通配符或端口悄悄截成域名。 */
internal fun vaultDomain(raw: String): String? {
    val host = raw.trim()
    if (host.length !in 1..253 || '.' !in host || !host.split('.').all(dnsLabel::matches)) return null
    val suffix = host.substringAfterLast('.').lowercase()
    if (suffix.length < 2 || suffix.first() !in 'a'..'z' || suffix in setOf("localhost", "local", "internal")) return null
    return host.lowercase()
}

internal fun mcpDomain(url: String): String? {
    val uri = try { URI(url) } catch (_: java.net.URISyntaxException) { return null }
    val host = uri.host ?: return null
    if (url.length > 2048 || !uri.scheme.equals("https", true) || uri.rawQuery != null || uri.rawFragment != null ||
        (uri.rawAuthority != host && uri.rawAuthority != "$host:443")) return null
    return vaultDomain(host)
}

/** 缓存只存白名单中的元数据，旧地址的查询参数也不带进界面。 */
internal fun parseMcpOverview(data: JSONObject) = McpOverview(
    servers = data.rows("servers").map {
        val url = it.streamString("url").orEmpty().substringBefore('?').substringBefore('#')
        McpServer(it.msgString("name"), url.takeIf { mcpDomain(it) != null } ?: "地址需更新", it.streamString("secret").orEmpty(), it.optBoolean("enabled", true))
    },
    vault = data.rows("vault").map {
        VaultKey(it.msgString("name"), it.optLong("updated_at"), vaultDomain(it.streamString("domain").orEmpty()).orEmpty())
    }
)
private fun JSONObject.rows(key: String) = (optJSONArray(key) ?: JSONArray()).messageObjects()

internal sealed interface SecretChoice {
    data object None : SecretChoice
    data class Stored(val name: String, val domain: String) : SecretChoice
    data object Fresh : SecretChoice
}

internal fun serverBody(name: String, url: String, choice: SecretChoice, fresh: String): JSONObject {
    require(choice != SecretChoice.Fresh || fresh.isNotEmpty()) { "填一下新密钥" }
    val domain = requireNotNull(mcpDomain(url)) { "请填 HTTPS 地址，只用默认端口，不带账号、查询参数或片段" }
    require(choice !is SecretChoice.Stored || choice.domain == domain) { "密钥未绑定到这个域名" }
    return JSONObject().put("name", name).put("url", url).apply {
        when (choice) {
            is SecretChoice.Stored -> put("secret", choice.name)
            SecretChoice.Fresh -> put("secret_value", fresh) // 服务端按已校验的 URL 自动绑定
            SecretChoice.None -> Unit
        }
    }
}

internal data class ServerTest(val ok: Boolean, val text: String)

internal fun serverTestResult(data: JSONObject): ServerTest {
    if (data.opt("ok") != true) return ServerTest(false, "失败：" + data.msgString("error").ifEmpty { "原因不明" })
    return ServerTest(true, "通了，${data.optJSONArray("tools")?.length() ?: 0} 个工具")
}

/** 名字只用于展示；提交时仍按选择时的精确域名核对，未绑定的旧密钥不提供选项。 */
internal fun secretOptions(keys: List<VaultKey>): List<Pair<SecretChoice, String>> =
    listOf(SecretChoice.None to "不用密钥") + keys.filter { it.domain.isNotEmpty() }.map {
        SecretChoice.Stored(it.name, it.domain) to it.name
    }

internal enum class LegacySecret { Saved, Unbound, NeedsDomain }

internal fun legacySecret(keys: List<VaultKey>, request: SecretRequest): LegacySecret {
    require(request.requestId == null)
    return when {
        secretStored(keys, request) -> LegacySecret.Saved
        keys.any { it.name == request.name && it.domain.isEmpty() } -> LegacySecret.Unbound
        else -> LegacySecret.NeedsDomain
    }
}

internal fun vaultProblem(e: Exception): String = when (e) {
    is ApiError -> e.message ?: "服务器没有收下"
    is IllegalArgumentException -> e.message ?: "请检查输入"
    is IOException -> "连不上服务器"
    else -> "没有完成这次操作，请稍后重试"
}

internal data class SecretDetail(
    val id: String, val label: String, val domain: String, val note: String,
    val expiresAt: Long, val status: String, val name: String
) {
    fun pending(now: Long) = status == "pending" && now < expiresAt
}

/** 只认服务端核实过的填密钥请求，不采信聊天块中的状态和说明。 */
internal fun parseSecretDetail(data: JSONObject, secret: SecretRequest): SecretDetail {
    val id = checkNotNull(data.secretRequestId())
    check(data.streamString("type") == "secret_req" && data.streamString("action") == "vault_request" && secret.requestId == id)
    val domain = checkNotNull(vaultDomain(data.streamString("domain").orEmpty()))
    val name = data.streamString("name").orEmpty()
    check(name == secret.name && domain == secret.domain)
    val status = data.streamString("status").orEmpty()
    check(status in setOf("pending", "approved", "denied", "expired"))
    val label = data.streamString("label").orEmpty().trim()
    return SecretDetail(id, label.ifBlank { name }, domain, data.streamString("note").orEmpty(),
        data.optLong("expires_at"), status, name)
}

internal class SecretVault(
    private val api: KittyApi,
    private val clock: () -> Long = System::currentTimeMillis,
    private val fresh: Long = 5_000
) {
    private var cache: Pair<Long, McpOverview>? = null
    private val lock = Mutex()
    // 跟随当前登录会话，关闭面板再打开仍可看见；同名服务器更换或删除后不能沿用旧结果。
    private val tests = mutableStateMapOf<McpServer, ServerTest>()
    fun lastTest(server: McpServer) = tests[server]
    fun recordTest(server: McpServer, result: ServerTest) {
        tests[server] = result
    }

    private fun forgetTest(name: String) {
        tests.keys.filter { it.name == name }.forEach { tests.remove(it) }
    }

    // 只记录提交状态。密钥输入留在当前卡片里，不在同名请求间共享。
    val pending = mutableStateMapOf<String, Boolean>()
    val outcome = mutableStateMapOf<String, String>()
    private val requestRevisions = mutableStateMapOf<String, Int>()
    fun requestRevision(id: String) = requestRevisions[id] ?: 0

    fun finishRequest(id: String) {
        pending.remove(id)
        requestRevisions[id] = requestRevision(id) + 1
    }

    var revision by mutableIntStateOf(0)
        private set

    suspend fun overview(force: Boolean = false): McpOverview = lock.withLock {
        if (!force) cache?.let { (at, data) -> if (clock() - at < fresh) return@withLock data }
        parseMcpOverview(api.request("/api/mcp")).also { data ->
            cache = clock() to data
            tests.keys.filterNot { it in data.servers }.forEach { tests.remove(it) }
        }
    }

    suspend fun names(): List<VaultKey> = overview().vault

    suspend fun secretDetail(secret: SecretRequest): SecretDetail {
        val id = requireNotNull(secret.requestId)
        require(requestIdPattern.matches(id))
        return parseSecretDetail(api.request("/api/approvals/$id"), secret)
    }

    suspend fun cancelSecret(request: SecretDetail) {
        check(requestIdPattern.matches(request.id) && request.pending(clock()))
        val result = api.request("/api/approvals/${request.id}", "POST", JSONObject().put("approve", false))
        check(result.opt("ok") == true && result.streamString("status") == "denied")
    }

    suspend fun store(request: SecretRequest, value: String, domain: String, detail: SecretDetail? = null): String = try {
        if (request.requestId != null) {
            check(detail != null && detail.pending(clock()) &&
                detail.id == request.requestId && detail.name == request.name && detail.domain == request.domain)
        }
        check(request.domain.isEmpty() || request.domain == vaultDomain(domain))
        putKey(request.name, value, domain, request.requestId)
        ""
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        vaultProblem(e)
    }

    private suspend fun invalidate() {
        lock.withLock { cache = null }
        revision++
    }

    private suspend fun commit(action: suspend (KittyApi) -> Unit) {
        action(api)
        invalidate()
    }

    // 含凭据的写请求不把服务端错误正文回显到卡片或表单。
    private suspend fun save(path: String, body: JSONObject) = commit {
        try { it.request(path, "POST", body) }
        catch (e: ApiError) { throw ApiError(e.status, "服务器没有收下，请检查名称和域名（${e.status}）") }
    }

    // 仅管理页允许省略域名；聊天申请仍须与服务端给出的精确域名匹配。
    suspend fun putKey(name: String, value: String, domain: String) {
        if (domain.isNotBlank()) return putKey(name, value, domain, null)
        require(value.isNotEmpty()) { "填一下密钥" }
        save("/api/vault", JSONObject().put("name", name).put("value", value))
    }

    private suspend fun putKey(name: String, value: String, domain: String, requestId: String?) {
        val host = requireNotNull(vaultDomain(domain)) { "请填允许的完整域名，如 api.example.com，不含协议、端口或路径" }
        require(value.isNotEmpty()) { "填一下密钥" }
        val body = JSONObject().put("name", name).put("value", value).put("domain", host)
        if (requestId != null) body.put("request_id", requestId)
        save("/api/vault", body)
    }

    suspend fun removeKey(name: String) = commit { it.request("/api/vault/$name", "DELETE") }
    suspend fun addServer(body: JSONObject) {
        save("/api/mcp/servers", body)
        forgetTest(body.msgString("name"))
    }
    suspend fun removeServer(name: String) {
        commit { it.request("/api/mcp/servers/$name", "DELETE") }
        forgetTest(name)
    }
    suspend fun testServer(name: String): ServerTest =
        serverTestResult(api.request("/api/mcp/servers/$name/test", "POST", JSONObject()))
}
