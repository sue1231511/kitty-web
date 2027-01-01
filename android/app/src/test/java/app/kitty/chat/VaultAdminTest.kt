package app.kitty.chat

import java.io.IOException
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 「MCP 与保险柜」管理页：接口照 server/mcp.js，值只进请求体。全程用样例值，不联网。 */
class VaultAdminTest {
    private fun client(reply: String, code: Int = 200, record: MutableList<FakeApi>? = null) =
        KittyApi("https://example.invalid", "local") { FakeApi(it, reply, code).also { record?.add(it) } }

    @Test fun overviewListsServersAndKeysByNamesOnlyAndCanBeForced() = runBlocking {
        var now = 1_000L
        val calls = mutableListOf<FakeApi>()
        val vault = SecretVault(client("""{"servers":[
            {"name":"velvo","url":"https://m.example.invalid/mcp?key=…","secret":"velvo-key","header":"Authorization","enabled":true},
            {"name":"plain","url":"https://p.invalid","secret":null,"enabled":false}],
            "vault":[{"name":"velvo-key","updated_at":1700000000000,"domain":"m.example.invalid","value":"sample_only"}]}""", record = calls), clock = { now })
        val first = vault.overview()
        assertFalse(first.toString().contains("sample_only"))
        assertEquals(listOf(McpServer("velvo", "https://m.example.invalid/mcp", "velvo-key", true),
            McpServer("plain", "https://p.invalid", "", false)), first.servers)
        assertEquals(listOf(VaultKey("velvo-key", 1_700_000_000_000, "m.example.invalid")), first.vault)
        // 五秒之内重复要用上次的；要最新的（刚打开面板）就再问一次
        vault.overview()
        assertEquals(1, calls.size)
        vault.overview(force = true)
        assertEquals(2, calls.size)
        assertEquals("GET", calls.last().requestMethod)
        assertEquals("/api/mcp", calls.last().url.path)
        assertEquals("velvo-key", vault.names().single().name)
        // 缺了一边的回话也不炸
        assertEquals(McpOverview(emptyList(), emptyList()), parseMcpOverview(JSONObject("""{"servers":null}""")))
    }

    @Test fun pickerShowsOnlyNamesButKeepsBindingsForValidation() {
        val options = secretOptions(listOf(VaultKey("plain", 1), VaultKey("token", 2, "m.invalid")))
        assertEquals(listOf("不用密钥", "token"), options.map { it.second })
        val picked = options[1].first
        assertEquals(SecretChoice.Stored("token", "m.invalid"), picked)
        assertThrows(IllegalArgumentException::class.java) {
            serverBody("m", "https://other.invalid/mcp", picked, "")
        }
        assertEquals("token", serverBody("m", "https://m.invalid/mcp", picked, "").getString("secret"))
    }

    @Test fun serverBodyFollowsTheWebForm() {
        val plain = serverBody("velvo", "https://m.invalid/mcp", SecretChoice.None, "")
        assertEquals(setOf("name", "url"), plain.keys().asSequence().toSet())
        val stored = serverBody("velvo", "https://m.invalid/mcp", SecretChoice.Stored("velvo-key", "m.invalid"), "")
        assertEquals("velvo-key", stored.getString("secret")); assertFalse(stored.has("secret_value"))
        // 「新填一个」：值随请求走，由服务器顺手存进保险柜
        val fresh = serverBody("velvo", "https://m.invalid/mcp", SecretChoice.Fresh, "sk_sample_only")
        assertEquals("sk_sample_only", fresh.getString("secret_value")); assertFalse(fresh.has("secret"))
        val error = assertThrows(IllegalArgumentException::class.java) { serverBody("v", "u", SecretChoice.Fresh, "") }
        assertEquals("填一下新密钥", vaultProblem(error))
    }

    @Test fun exactDomainAndHttpsOnlyBeforeSendingAnySecret() {
        assertEquals("api.example.com", vaultDomain(" API.Example.com "))
        for (invalid in listOf("", "*.example.com", ".example.com", "a..example.com", "a.example.com.",
            "https://example.com", "example.com:443", "example.com/path", "x@example.com", "127.0.0.1",
            "-x.example.com", "a-.example.com", "例子.com", "a.internal", "a.local", "a.localhost", "x".repeat(64) + ".com")) {
            assertNull(invalid, vaultDomain(invalid))
        }
        assertEquals("a.example.com", mcpDomain("https://A.example.com:443/mcp"))
        for (invalid in listOf("http://example.com", "https://example.com:444/mcp", "https://example.com:0443/",
            "https://user@example.com", "https://example.com/mcp?token=sample", "https://example.com/#fragment")) {
            assertThrows(IllegalArgumentException::class.java) { serverBody("k", invalid, SecretChoice.Fresh, "sample") }
        }
        for (bound in listOf("", "example.com", "other.example.com", "a.example.com.spoof.com")) {
            assertThrows(IllegalArgumentException::class.java) {
                serverBody("k", "https://a.example.com/mcp", SecretChoice.Stored("s", bound), "")
            }
        }
        val calls = mutableListOf<FakeApi>()
        val vault = SecretVault(client("{}", record = calls))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { vault.putKey("k", "sample", "*.invalid") } }
        assertFalse(runBlocking { vault.store(SecretRequest("k", "", "", 0), "sample", "") }.isEmpty())
        assertTrue(calls.isEmpty())
    }

    @Test fun optionalDomainIsOmittedOnlyForTheVaultForm() = runBlocking {
        val calls = mutableListOf<FakeApi>()
        val vault = SecretVault(client("""{"ok":true}""", record = calls))
        vault.putKey("example-key", "fixture", "  ")
        assertEquals("/api/vault", calls.single().url.path)
        val body = JSONObject(calls.single().sent.toString("UTF-8"))
        assertEquals(setOf("name", "value"), body.keys().asSequence().toSet())
        assertEquals("example-key", body.getString("name"))
        assertEquals("fixture", body.getString("value"))
        val refused = SecretVault(client("{}", 400))
        assertThrows(ApiError::class.java) { runBlocking { refused.putKey("example-key", "fixture", "") } }
        assertEquals(0, refused.revision)
    }

    @Test fun adminCallsHitTheMcpRoutesAndExpireTheCache() = runBlocking {
        val calls = mutableListOf<FakeApi>()
        val vault = SecretVault(client("{}", record = calls))
        vault.addServer(serverBody("velvo", "https://m.invalid/mcp", SecretChoice.Fresh, "sk_sample_only"))
        vault.removeServer("velvo")
        vault.putKey("github-token", "ghp_sample_only", "api.example.com")
        vault.removeKey("github-token")
        assertEquals(listOf("/api/mcp/servers", "/api/mcp/servers/velvo", "/api/vault", "/api/vault/github-token"),
            calls.map { it.url.path })
        assertEquals(listOf("POST", "DELETE", "POST", "DELETE"), calls.map { it.requestMethod })
        assertEquals("sk_sample_only", JSONObject(calls[0].sent.toString("UTF-8")).getString("secret_value"))
        assertEquals("ghp_sample_only", JSONObject(calls[2].sent.toString("UTF-8")).getString("value"))
        assertEquals(0, calls[1].sent.size()); assertEquals(0, calls[3].sent.size())
        for (request in calls) {
            assertTrue(request.getRequestProperty("Content-Type").startsWith("application/json"))
            assertTrue(request.closed)
        }
        assertEquals(4, vault.revision)

        // 改过以后缓存作废：再要名单就重新问服务器（聊天里的填密钥卡片据此知道已经存过了）
        val counter = mutableListOf<FakeApi>()
        val shared = SecretVault(client("""{"servers":[],"vault":[{"name":"k","updated_at":1}]}""", record = counter))
        shared.names(); shared.putKey("k", "sample", "api.example.com"); shared.names()
        assertEquals(3, counter.size)
    }

    @Test fun testReportsToolsOrTheServerReasonAndChangesNothing() = runBlocking {
        assertEquals(ServerTest(true, "通了，2 个工具"), serverTestResult(JSONObject("""{"ok":true,"tools":["a","b"]}""")))
        assertEquals(ServerTest(true, "通了，0 个工具"), serverTestResult(JSONObject("""{"ok":true}""")))
        assertEquals(ServerTest(false, "失败：握手超时"), serverTestResult(JSONObject("""{"ok":false,"error":"握手超时"}""")))
        assertEquals(ServerTest(false, "失败：原因不明"), serverTestResult(JSONObject("""{"ok":false}""")))
        assertFalse(serverTestResult(JSONObject("""{"error":"通了，2 个工具"}""")).ok)
        val calls = mutableListOf<FakeApi>()
        val vault = SecretVault(client("""{"ok":true,"tools":["x"]}""", record = calls))
        assertEquals(ServerTest(true, "通了，1 个工具"), vault.testServer("velvo"))
        assertEquals("/api/mcp/servers/velvo/test", calls.single().url.path)
        assertEquals("POST", calls.single().requestMethod)
        assertEquals(0, vault.revision)
        val gone = SecretVault(client("""{"error":"没有这个服务器"}""", 404))
        val error = assertThrows(ApiError::class.java) { runBlocking { gone.testServer("old") } }
        assertEquals("没有这个服务器", vaultProblem(error))
    }

    @Test fun refusalsSayWhatTheServerSaidAndNeverEchoAValue() = runBlocking {
        val refused = SecretVault(client("""{"error":"还有服务器在用：velvo"}""", 409))
        val busy = assertThrows(ApiError::class.java) { runBlocking { refused.removeKey("velvo-key") } }
        assertEquals(409, busy.status)
        assertEquals("还有服务器在用：velvo", vaultProblem(busy))
        assertEquals(0, refused.revision)
        // 没存上：值只在发出去的请求体里，给用户看的那句话不带它
        val calls = mutableListOf<FakeApi>()
        val rejected = SecretVault(client("""{"error":"无效输入 ghp_sample_only"}""", 400, calls))
        val bad = assertThrows(ApiError::class.java) { runBlocking { rejected.putKey("bad name", "ghp_sample_only", "m.invalid") } }
        assertTrue(calls.single().sent.toString("UTF-8").contains("ghp_sample_only"))
        assertEquals(400, bad.status)
        assertFalse(vaultProblem(bad).contains("ghp_sample_only"))
        val broken = object : FakeApi(URL("https://example.invalid/api/mcp"), "") {
            override fun getInputStream(): java.io.InputStream = throw IOException("模拟断网")
        }
        val offline = assertThrows(IOException::class.java) {
            runBlocking { SecretVault(KittyApi("https://example.invalid", "local") { broken }).overview(true) }
        }
        assertEquals("连不上服务器", vaultProblem(offline))
        assertEquals("没有完成这次操作，请稍后重试", vaultProblem(IllegalStateException("内部细节 sk_sample_only")))
    }
}
