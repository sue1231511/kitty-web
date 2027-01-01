package app.kitty.chat

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class ChatVault(context: Context, private val suppliedKey: SecretKey? = null) {
    private val prefs = context.getSharedPreferences("kitty.private", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val key: SecretKey by lazy {
        suppliedKey?.let { return@lazy it }
        val alias = "kitty.chat.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    val server get() = prefs.getString("server", null).orEmpty()
    fun rememberServer(base: String) { prefs.edit().putString("server", base).apply() }
    private fun encrypt(name: String, value: String) = Base64.encodeToString(seal(name, value), Base64.NO_WRAP)
    fun seal(name: String, value: String): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        c.updateAAD(name.toByteArray())
        return c.iv + c.doFinal(value.toByteArray())
    }
    private fun decrypt(name: String): String? = prefs.getString(name, null)?.let {
        unseal(name, Base64.decode(it, Base64.NO_WRAP))
    }
    fun unseal(name: String, bytes: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        c.updateAAD(name.toByteArray())
        return c.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
    }
    suspend fun load(name: String) = withContext(Dispatchers.IO) { lock.withLock { decrypt(name) } }
    suspend fun signIn(base: String, token: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(prefs.edit().clear().putString("server", base).putString("token:$base", encrypt("token:$base", token)).commit())
        }
    }
    suspend fun storeDraft(name: String, value: String?, base: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (prefs.contains("token:$base")) prefs.edit().putString(name, value?.let { encrypt(name, it) }).apply()
        }
    }
    suspend fun signOut() = withContext(Dispatchers.IO) {
        lock.withLock { check(prefs.edit().clear().putString("server", server).commit()) }
    }
}
