package app.kitty.chat

import androidx.room.Room
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ChatCacheTest {
    private val app = RuntimeEnvironment.getApplication()
    private val name = "chat-cache-test.db"
    private fun open() = Room.databaseBuilder(app, ChatCacheDatabase::class.java, name).build()
    private var db = open()
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val cache = ChatCache({ db }, { key })
    private val empty = CachedChat(emptyList(), null, emptyList(), false)
    private val page = CachedChat(listOf(Conversation("b", "保密标题"), Conversation("a", "之前")), "b", listOf(
        JSONObject().put("id", 7).put("content", JSONArray().put(chatText("保密正文"))),
        JSONObject().put("id", 9).put("parent_id", 7).put("flag", JSONObject.NULL)
    ), true)

    @After fun clean() {
        db.close()
        app.deleteDatabase(name)
    }

    @Test fun reopenPreservesOrderNullsAndLargeMessages() = runBlocking {
        val text = "A".repeat(2 * 1024 * 1024)
        page.rows.last().put("attachment", text)
        cache.save("alice", page)
        db.close()
        db = open()
        val actual = checkNotNull(cache.load("alice"))
        assertEquals(page.sessions, actual.sessions)
        assertEquals(page.sid, actual.sid)
        assertTrue(actual.hasMore)
        assertEquals(listOf(7, 9), actual.rows.map { it.getInt("id") })
        assertEquals("保密正文", actual.rows.first().getJSONArray("content").getJSONObject(0).getString("text"))
        assertSame(JSONObject.NULL, actual.rows.last().get("flag"))
        assertEquals(text, actual.rows.last().getString("attachment"))
        cache.save("alice", empty)
        assertEquals(empty, cache.load("alice"))
    }

    @Test fun ciphertextIsBoundToLoginAndCorruptionIsAMiss() = runBlocking {
        cache.save("alice", page)
        assertNull(cache.load("bob"))
        withContext(Dispatchers.IO) {
            val bytes = db.pages().load("alice", 2).single().payload
            assertFalse(bytes.toString(Charsets.UTF_8).contains("保密标题"))
            assertFalse(bytes.toString(Charsets.UTF_8).contains("保密正文"))
            db.pages().replace("bob", listOf(ChatCacheDatabase.Part("bob", 0, bytes)))
            bytes[0] = bytes[0].inc()
            db.pages().replace("alice", listOf(ChatCacheDatabase.Part("alice", 0, bytes)))
        }
        assertNull(cache.load("bob"))
        assertNull(cache.load("alice"))
        cache.save("alice", empty)
        cache.save("bob", page)
        cache.clear("bob")
        assertNull(cache.load("bob"))
        assertEquals(empty, cache.load("alice"))
    }

    @Test fun failedReplacementRollsBackTheWholePage() = runBlocking {
        cache.save("alice", page)
        withContext(Dispatchers.IO) {
            val part = ChatCacheDatabase.Part("alice", 0, byteArrayOf(1))
            assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) {
                db.pages().replace("alice", listOf(part, part))
            }
        }
        assertEquals(page.sid, cache.load("alice")?.sid)
    }

    @Test fun clearWaitsForAnEarlierSaveFromAnotherInstance() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = ChatCache({ db }, {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            key
        })
        val save = launch(start = CoroutineStart.UNDISPATCHED) { slow.save("alice", page) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val clear = launch(start = CoroutineStart.UNDISPATCHED) { cache.clear("alice") }
        release.countDown()
        save.join()
        clear.join()
        assertNull(cache.load("alice"))
    }
}
