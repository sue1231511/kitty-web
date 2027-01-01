package app.kitty.chat

import android.app.Application
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.room.Room
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class CachedChat(
    val sessions: List<Conversation>, val sid: String?, val rows: List<JSONObject>, val hasMore: Boolean
)

private fun CachedChat.encode(): ByteArray = JSONObject()
    .put("sessions", JSONArray().also { list ->
        for (item in sessions) list.put(JSONObject().put("id", item.id).put("title", item.title))
    })
    .put("sid", sid ?: JSONObject.NULL)
    .put("rows", JSONArray(rows))
    .put("hasMore", hasMore).toString().toByteArray()

private fun decode(bytes: ByteArray): CachedChat {
    val data = JSONObject(bytes.toString(Charsets.UTF_8))
    val sessions = data.getJSONArray("sessions").rows().map { Conversation(it.getString("id"), it.getString("title")) }
    val sid = data.get("sid").let { if (it === JSONObject.NULL) null else it as String }
    return CachedChat(sessions, sid, data.getJSONArray("rows").rows(), data.getBoolean("hasMore"))
}

internal class ChatCache(private val database: () -> ChatCacheDatabase, private val key: () -> SecretKey) {
    constructor(application: Application) : this({
        shared ?: Room.databaseBuilder(application, ChatCacheDatabase::class.java, "chat-cache.db")
            .fallbackToDestructiveMigration(true).build().also { shared = it }
    }, { cacheKey })

    companion object {
        private const val PART = 256 * 1024
        private const val MAX_PARTS = 128
        private const val IV = 12
        private val lock = Mutex()
        private var shared: ChatCacheDatabase? = null

        // 与登录凭据、待发队列分开，缓存密钥失效不影响它们。
        private val cacheKey by lazy {
            val alias = "kitty.chat.cache.v1"
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                generateKey()
            }
        }
    }

    // 先排队再切 IO，避免慢写在退出清理后才落库。缓存不可用时仍由网络恢复。
    private suspend fun <T> access(owner: String, miss: T, block: suspend (ChatCacheDatabase.Pages) -> T): T {
        if (owner.isBlank()) return miss
        return lock.withLock {
            withContext(Dispatchers.IO) {
                try { block(database().pages()) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { miss }
            }
        }
    }

    suspend fun load(owner: String): CachedChat? = access(owner, null) { pages ->
        val parts = pages.load(owner, MAX_PARTS + 1)
        if (parts.isEmpty() || parts.size > MAX_PARTS) return@access null
        val lastSize = parts.last().payload.size
        require(lastSize in 1..PART)
        val bytes = ByteArray(parts.lastIndex * PART + lastSize)
        for ((index, part) in parts.withIndex()) {
            require(part.position == index && (index == parts.lastIndex || part.payload.size == PART))
            part.payload.copyInto(bytes, index * PART)
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV))
        cipher.updateAAD(owner.toByteArray())
        decode(cipher.doFinal(bytes, IV, bytes.size - IV))
    }

    suspend fun save(owner: String, snapshot: CachedChat) = access(owner, Unit) { pages ->
        val data = snapshot.encode()
        if (data.size > PART * MAX_PARTS - IV - 16) return@access pages.clear(owner)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(owner.toByteArray())
        val bytes = cipher.iv + cipher.doFinal(data)
        val parts = (bytes.indices step PART).map { start ->
            ChatCacheDatabase.Part(owner, start / PART, bytes.copyOfRange(start, minOf(start + PART, bytes.size)))
        }
        currentCoroutineContext().ensureActive()
        pages.replace(owner, parts)
    }

    suspend fun clear(owner: String) = access(owner, Unit) { it.clear(owner) }
}
