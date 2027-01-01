package app.kitty.chat

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ConfigAvatarTest {
    @Test fun anonymousImagesAreCachedByFullUrlAndErrorsAreNotCached() = runBlocking {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 8 8"><circle cx="4" cy="4" r="4"/></svg>"""
        val png = ByteArrayOutputStream().apply {
            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        val a = "https://a.example.invalid/avatar?v=1"
        val b = "https://b.example.invalid/avatar?v=1"
        val seen = mutableListOf<String>()
        // 应用拦截器直接返回响应，不建立连接。
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertNull(request.header("Authorization")); assertNull(request.header("Cookie"))
            val url = request.url.toString()
            seen.add(url)
            val bytes = when (url) {
                a -> svg.toByteArray()
                b -> png
                "$a-large" -> ByteArray(2 * 1024 * 1024 + 1)
                else -> "<!DOCTYPE svg>$svg".toByteArray()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody()).build()
        }.build()
        val first = loadAvatar(a, client)
        assertNotNull(first)
        assertSame(first, loadAvatar(a, client))
        assertNull(cachedAvatar(b)); assertNull(cachedAvatar("$a-new"))
        val second = loadAvatar(b, client)
        assertNotNull(second); assertNotSame(first, second)
        assertSame(second, cachedAvatar(b))
        assertNull(loadAvatar("$a-large", client)); assertNull(loadAvatar("$a-bad", client))
        assertNull(cachedAvatar("$a-bad"))
        assertEquals(listOf(a, b, "$a-large", "$a-bad"), seen)
    }

    @Test fun noCredentialsOrLocalResources() {
        for (url in listOf("", "file:///avatar", "http://a.example.invalid/a", "https://u:p@a.example.invalid/a")) {
            assertNull(avatarRequest(url))
        }
    }
}
