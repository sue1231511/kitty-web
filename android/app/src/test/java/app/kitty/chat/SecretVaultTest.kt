package app.kitty.chat

import java.io.IOException
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/** 聊天里「填密钥」的卡片：认哪种块、什么时候算填过、值只发 /api/vault。全程用样例值。 */
class SecretVaultTest {
    private val request = SecretRequest("github-token", "GitHub 的 token", "去 Settings 里生成", 1_700_000_000_000)
    private val card = JSONObject().put("type", "secret_req").put("name", "github-token").put("label", "GitHub 的 token")
        .put("note", "去 Settings 里生成").put("at", 1_700_000_000_000).put("tool_use_id", "v1")

    @Test fun cardIsDrawnWhereTheMessageIsAndTheCallIsNotAStep() {
        val use = JSONObject().put("type", "tool_use").put("id", "v1").put("name", "vault_request")
            .put("input", JSONObject().put("name", "github-token").put("label", "GitHub 的 token"))
        val reply = JSONObject().put("role", "assistant").put("id", 7)
            .put("content", JSONArray().put(use).put(chatText("我等你填好")).put(card))
        val turn = messageTurns(listOf(reply)).single()
        assertEquals(2, turn.bubbles.size)
        val secret = turn.bubbles[1].piece as MessagePiece.Secret
        assertEquals(request, secret.request)
        assertEquals("我等你填好", (turn.bubbles[0].piece as MessagePiece.Text).body)
        // 卡片没有可引用的文字，复制一轮也只带走助手说的话
        assertEquals("", secret.bubbleText())
        assertEquals("我等你填好", turn.copyText())
        assertNull(secretRequest(JSONObject().put("type", "secret_req").put("name", " ")))
        assertEquals("k", secretRequest(JSONObject().put("type", "secret_req").put("name", "k"))!!.title)
    }

    @Test fun streamedCardArrivesWithTheMediaEvent() {
        val wire = "event: kitty_meta\ndata: {\"session_id\":\"s\"}\n\n" +
            "event: kitty_media\ndata: {\"block\":{\"type\":\"secret_req\",\"name\":\"k\",\"label\":\"密钥 K\",\"at\":5}}\n\n" +
            "event: kitty_saved\ndata: {\"message_id\":3,\"stop_reason\":\"end_turn\"}\n\n"
        val frame = runBlocking {
            readChatStream(java.io.BufferedReader(java.io.StringReader(wire))) {}
        }
        val piece = messageTurns(listOf(localMessage("assistant", frame.blocks))).single().bubbles.single().piece
        assertEquals(SecretRequest("k", "密钥 K", "", 5), (piece as MessagePiece.Secret).request)
    }

    private val id = "aB_-".repeat(6)
    private val bound = request.copy(requestId = id, domain = "api.example.com")
    private fun serverDetail() = JSONObject().put("type", "secret_req").put("request_id", id)
        .put("action", "vault_request").put("domain", bound.domain).put("name", bound.name)
        .put("status", "pending").put("expires_at", 2_000L)

    @Test fun onlyAssistantCanRequestASecret() {
        assertTrue(messageTurns(listOf(localMessage("user", JSONArray().put(card)))).single().bubbles.isEmpty())
        val block = card.put("request_id", id).put("domain", bound.domain)
        val reply = localMessage("assistant", JSONArray().put(block))
        assertEquals(MessagePiece.Secret(bound), messageTurns(listOf(reply)).single().bubbles.single().piece)
    }

    @Test fun cancelVerifiedSecretOnlyPostsFalse() = runBlocking {
        val calls = mutableListOf<FakeApi>()
        val vault = SecretVault(KittyApi("https://example.invalid", "local") {
            val reply = if (calls.isEmpty()) serverDetail().put("value", "sample_only").toString()
                else """{"ok":true,"status":"denied"}"""
            FakeApi(it, reply).also(calls::add)
        }, clock = { 1_000L })
        val detail = vault.secretDetail(bound)
        assertFalse(detail.toString().contains("sample_only"))
        vault.cancelSecret(detail)
        assertEquals(listOf("GET", "POST"), calls.map { it.requestMethod })
        assertTrue(calls.all { it.url.path == "/api/approvals/$id" && it.url.query == null })
        val body = JSONObject(calls.last().sent.toString("UTF-8"))
        assertEquals(1, body.length()); assertEquals(false, body.get("approve"))
        assertEquals(0, vault.revision)
    }

    @Test fun malformedExpiredOrMismatchedSecretsCannotBeUsed() {
        val detail = parseSecretDetail(serverDetail(), bound)
        assertFalse(detail.pending(2_000L))
        for (status in listOf("approved", "expired", "denied")) assertFalse(detail.copy(status = status).pending(1_000L))
        for (bad in listOf(serverDetail().put("type", "approval_req"), serverDetail().put("action", "unexpected"), serverDetail().put("status", "ok"),
            serverDetail().put("request_id", "b".repeat(24)), serverDetail().put("domain", "*.example.com"),
            serverDetail().put("domain", "elsewhere.example.com"), serverDetail().put("name", "other"))) {
            assertThrows(IllegalStateException::class.java) { parseSecretDetail(bad, bound) }
        }
        val offline = SecretVault(KittyApi("https://example.invalid", "local") { throw AssertionError("不应发起请求") }, clock = { 2_000L })
        assertThrows(IllegalArgumentException::class.java) { runBlocking { offline.secretDetail(bound.copy(requestId = "../other")) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { offline.cancelSecret(detail) } }
        assertTrue(runBlocking { offline.store(bound, "sample_only", bound.domain, detail) }.isNotEmpty())
    }

    @Test fun newSecretRequiresMatchingServerRequestAndOnlyPostsValueToVault() = runBlocking {
        val calls = mutableListOf<FakeApi>()
        val block = card.put("request_id", id).put("domain", "api.example.com")
        val req = checkNotNull(secretRequest(block))
        val server = serverDetail()
        val vault = SecretVault(KittyApi("https://example.invalid", "local") {
            FakeApi(it, if (calls.isEmpty()) server.toString() else """{"ok":true}""").also(calls::add)
        }, clock = { 1_000L })
        assertTrue(vault.store(req, "sample_only", req.domain).isNotEmpty())
        assertTrue(calls.isEmpty())
        val detail = vault.secretDetail(req)
        assertTrue(vault.store(req, "sample_only", "elsewhere.example.com", detail).isNotEmpty())
        assertEquals("", vault.store(req, "sample_only", req.domain, detail))
        assertEquals(listOf("/api/approvals/$id", "/api/vault"), calls.map { it.url.path })
        val body = JSONObject(calls.last().sent.toString("UTF-8"))
        assertEquals(setOf("name", "domain", "request_id", "value"), body.keys().asSequence().toSet())
        assertEquals(id, body.getString("request_id")); assertEquals(req.domain, body.getString("domain"))
        assertFalse(block.toString().contains("sample_only")); assertFalse(calls.last().url.toString().contains("sample_only"))
        assertNull(secretRequest(block.put("request_id", "bad")))
        assertNull(secretRequest(block.put("request_id", id).put("domain", "")))
    }

    @Test fun legacyCardMustNotReuseAnUnboundOrOlderCredentialOrStandInForAnApproval() {
        val old = VaultKey(request.name, request.at - 1, "api.example.com")
        assertEquals(LegacySecret.NeedsDomain, legacySecret(emptyList(), request))
        assertEquals(LegacySecret.NeedsDomain, legacySecret(listOf(old), request))
        assertEquals(LegacySecret.Unbound, legacySecret(listOf(old.copy(domain = "")), request))
        assertEquals(LegacySecret.Saved, legacySecret(listOf(old.copy(updatedAt = request.at)), request))
        assertThrows(IllegalArgumentException::class.java) { legacySecret(emptyList(), bound) }
        val vault = SecretVault(KittyApi("https://example.invalid", "local") { throw AssertionError("不应发起请求") })
        assertTrue(runBlocking { vault.store(request, "sample_only", "") }.isNotEmpty())
    }

    @Test fun filledOnlyWhenServerHasTheNameNoEarlierThanTheCard() {
        fun row(name: String, at: Long) = VaultKey(name, at, "api.example.com")
        assertFalse(secretStored(listOf(VaultKey(request.name, request.at)), request))
        assertFalse(secretStored(listOf(row(request.name, request.at)), request.copy(domain = "other.example.com")))
        assertFalse(secretStored(listOf(row(request.name, request.at)), request.copy(requestId = "a".repeat(24))))
        assertTrue(secretStored(listOf(row("other", 1), row("github-token", 1_700_000_000_001)), request))
        // 卡片是后来才弹的：之前存的那个旧值不算数
        assertFalse(secretStored(listOf(row("github-token", 1_699_999_999_999)), request))
        assertFalse(secretStored(listOf(row("other", 9_000_000_000_000)), request))
        // 老卡片没带时间：有名字就算
        assertTrue(secretStored(listOf(row("github-token", 1)), request.copy(at = 0)))
    }

    @Test fun listsNamesWithAShortCacheAndStoresWithoutLeakingTheValue() = runBlocking {
        var now = 1_000L
        val calls = mutableListOf<FakeApi>()
        fun client(reply: String, code: Int = 200) = KittyApi("https://example.invalid", "local") {
            FakeApi(it, reply, code).also(calls::add)
        }
        val vault = SecretVault(client("""{"servers":[{"name":"s"}],"vault":[{"name":"github-token","updated_at":5}]}"""), clock = { now })
        assertEquals("github-token", vault.names().single().name)
        vault.names()
        assertEquals(1, calls.size)
        now = 6_500
        vault.names()
        assertEquals(2, calls.size)
        assertEquals("/api/mcp", calls.last().url.path)

        val stored = SecretVault(client("""{"ok":true}"""))
        assertEquals("", stored.store(request, "ghp_sample_only", " API.Example.com "))
        val body = calls.last().sent.toString("UTF-8")
        assertEquals("api.example.com", JSONObject(body).getString("domain"))
        assertFalse(JSONObject(body).has("request_id"))
        assertEquals("/api/vault", calls.last().url.path)
        assertEquals("POST", calls.last().requestMethod)
        assertEquals("github-token", JSONObject(body).getString("name"))
        assertEquals("ghp_sample_only", JSONObject(body).getString("value"))
        assertEquals(1, stored.revision)

        val refused = SecretVault(client("""{"error":"不能保存 ghp_sample_only"}""", 400))
        val error = refused.store(request, "ghp_sample_only", "api.example.com")
        assertTrue(error.isNotBlank())
        assertFalse(error.contains("ghp_sample_only"))
        val broken = object : FakeApi(URL("https://example.invalid/api/vault"), "") {
            override fun getInputStream(): java.io.InputStream = throw IOException("模拟断网")
        }
        val offline = SecretVault(KittyApi("https://example.invalid", "local") { broken })
        assertEquals("连不上服务器", offline.store(request, "sample", "api.example.com"))
        assertEquals(0, offline.revision)
    }
}
