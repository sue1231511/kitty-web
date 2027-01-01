package app.kitty.chat

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StartupTest {
    private val id = "00000000-0000-0000-0000-000000000001"
    private val latest = "00000000-0000-0000-0000-000000000002"

    @Test fun cachedSessionStartsAllFourRequestsTogetherOnce() = runBlocking {
        val ready = CountDownLatch(4)
        val calls = ConcurrentHashMap.newKeySet<String>()
        val api = KittyApi("https://example.invalid", "test") { url ->
            assertTrue(calls.add(url.file))
            ready.countDown()
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            FakeApi(url, when (url.file) {
                "/api/me" -> """{"ok":true}"""
                "/api/sessions" -> """{"sessions":[{"id":"$latest"},{"id":"$id"}],"sessions_sig":"2:9"}"""
                "/api/sessions/$id/messages?limit=40" -> """{"messages":[{"id":3}],"sig":"2:3","has_more":true}"""
                "/api/sync?session=$id" -> """{"sessions_sig":"2:8"}"""
                else -> error(url.file)
            })
        }
        var verified = false
        val data = fetchStartup(api, true, id, false) { verified = true }
        assertTrue(verified && data.path.hasMore)
        assertEquals(id, data.sid)
        assertEquals("2:9", data.list.await().getOrThrow().getString("sessions_sig"))
        assertEquals(4, calls.size)
    }

    @Test fun firstPageAndCatchUpDoNotWaitForLoginOrSidebar() = runBlocking {
        val caughtUp = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val api = KittyApi("https://example.invalid", "test") { url ->
            FakeApi(url, when (url.file) {
                "/api/me" -> { assertTrue(caughtUp.await(5, TimeUnit.SECONDS)); """{"ok":true}""" }
                "/api/sessions" -> { assertTrue(returned.await(5, TimeUnit.SECONDS)); """{"sessions":[]}""" }
                pageUrl(id) -> """{"messages":[{"id":3787}],"sig":"1:3787"}"""
                syncUrl(id) -> """{"session":{"sig":"39:3825"}}"""
                "${pageUrl(id)}&after=3787" -> org.json.JSONObject().put("sig", "39:3825").put("messages",
                    org.json.JSONArray((3788..3825).map { org.json.JSONObject().put("id", it).put("parent_id", it - 1) })).toString()
                else -> error(url.file)
            })
        }
        val pages = mutableListOf<String>()
        var verified = false
        val data = fetchStartup(api, true, id, false, onPage = { session, page ->
            assertEquals(id, session); assertFalse(verified)
            pages += page.sig
            if (page.sig == "39:3825") caughtUp.countDown()
        }) { verified = true }
        returned.countDown()
        assertTrue(verified)
        assertEquals(listOf("1:3787", "39:3825"), pages)
        assertEquals(39, data.path.rows.size)
        assertTrue(data.list.await().isSuccess)
    }

    @Test fun emptyCacheStartsSyncEvenWhenSidebarFails() = runBlocking {
        val started = CountDownLatch(1)
        val api = KittyApi("https://example.invalid", "test") { url ->
            when (url.file) {
                "/api/sync" -> { started.countDown(); FakeApi(url, "{}") }
                "/api/sessions" -> { assertTrue(started.await(5, TimeUnit.SECONDS)); FakeApi(url, "{}", 503) }
                else -> error(url.file)
            }
        }
        try {
            fetchStartup(api, false, null, false) {}
            fail("侧栏不可用时不能凭空选一个目标")
        } catch (e: ApiError) { assertEquals(503, e.status) }
        assertEquals(0L, started.count)
    }

    @Test fun emptyCacheSwitchesFromGlobalSyncToActualTarget() = runBlocking {
        val global = CountDownLatch(1)
        val api = KittyApi("https://example.invalid", "test") { url ->
            FakeApi(url, when (url.file) {
                "/api/sync" -> { global.countDown(); """{"sessions_sig":"1:2"}""" }
                "/api/sessions" -> {
                    assertTrue(global.await(5, TimeUnit.SECONDS))
                    """{"sessions":[{"id":"$latest"}]}"""
                }
                pageUrl(latest) -> """{"messages":[{"id":5}],"sig":"1:5"}"""
                syncUrl(latest) -> """{"session":{"sig":"2:9"}}"""
                "${pageUrl(latest)}&after=5" -> """{"messages":[{"id":9,"parent_id":5}],"sig":"2:9"}"""
                else -> error(url.file)
            })
        }
        val data = fetchStartup(api, false, null, false) {}
        assertEquals(latest, data.sid)
        assertEquals("2:9", data.path.sig)
        assertEquals(2, data.path.rows.size)
    }

    @Test fun failedSidebarDoesNotDiscardFreshMessages() = runBlocking {
        val api = KittyApi("https://example.invalid", "test") { url ->
            when (url.file) {
                "/api/sessions" -> FakeApi(url, "{}", 503)
                pageUrl(id) -> FakeApi(url, """{"messages":[{"id":7}],"sig":"1:7"}""")
                syncUrl(id) -> FakeApi(url, """{"session":{"sig":"1:7"}}""")
                else -> error(url.file)
            }
        }
        val data = fetchStartup(api, false, id, false) {}
        assertEquals("1:7", data.path.sig)
        assertTrue(data.list.await().isFailure)
    }

    @Test fun deletedQueuedSessionIsNeverReassignedToLatest() = runBlocking {
        val api = KittyApi("https://example.invalid", "test") { url ->
            when (url.file) {
                "/api/sessions" -> FakeApi(url, """{"sessions":[{"id":"$latest"}]}""")
                pageUrl(id) -> FakeApi(url, "{}", 404)
                "/api/sync?session=$id" -> FakeApi(url,"{}")
                else -> error(url.file)
            }
        }
        val data = fetchStartup(api, false, id, true) {}
        assertTrue(data.gone)
        assertEquals(id, data.sid)
        assertTrue(data.path.rows.isEmpty())
    }
}
