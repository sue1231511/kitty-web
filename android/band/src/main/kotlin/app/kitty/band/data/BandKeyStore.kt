package app.kitty.band.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 手环的配对信息和密钥。密钥用系统密钥库里的密钥加密后才落盘，和登录凭据一个待遇；
 * 明文只在连接手环的那一刻取出来用，不写日志，也不交给别处。
 *
 * 存在一个单独的配置文件里，登出账号不会动它。
 */
class BandKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences("kitty.band", Context.MODE_PRIVATE)

    private val key: SecretKey by lazy {
        val alias = "kitty.band.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private fun encrypt(name: String, value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(name.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(name.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
    }

    /** 已保存的手环地址和名字，没配对过是 null。 */
    fun device(): Pair<String, String>? {
        val address = prefs.getString("address", null) ?: return null
        return address to (prefs.getString("name", null) ?: address)
    }

    fun setDevice(address: String, name: String) {
        prefs.edit().putString("address", address).putString("name", name).apply()
    }

    /** 解开后的密钥原文，只给连接手环的时候用。 */
    fun key(): String? = decrypt("key")

    fun setKey(raw: String) {
        prefs.edit().putString("key", encrypt("key", raw.trim())).apply()
    }

    /** 忘掉这只手环：配对信息和密钥都清掉。 */
    fun clear() {
        prefs.edit().clear().apply()
    }

    /** 上次退出时还想不想连着手环；进程被系统重新拉起后据此接着连。没配对过是 false。 */
    fun wanted(): Boolean = device() != null && prefs.getBoolean("wanted", false)

    fun setWanted(wanted: Boolean) {
        prefs.edit().putBoolean("wanted", wanted).apply()
    }
}
