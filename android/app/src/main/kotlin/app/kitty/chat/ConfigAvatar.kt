package app.kitty.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.caverock.androidsvg.SVG
import app.kitty.R
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody

private const val AVATAR_SIZE = 320
private const val MAX_BYTES = 2L * 1024 * 1024
private val avatars by lazy { LruCache<String, Bitmap>(6) }

// 独立客户端：不复用聊天鉴权、Cookie 或重定向，也不把头像地址拼到 API 路径上。
private val avatarHttp by lazy {
    OkHttpClient.Builder().followRedirects(false).callTimeout(12, TimeUnit.SECONDS).build()
}

internal fun avatarRequest(url: String): Request? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", true) || uri.host.isNullOrEmpty() || uri.rawUserInfo != null ||
        (uri.port != -1 && uri.port !in 1..65535)) return null
    return runCatching { Request.Builder().url(url).header("Accept", "image/*").build() }.getOrNull()
}

internal fun cachedAvatar(url: String): Bitmap? = avatars.get(url)

private fun decodeAvatar(body: ResponseBody): Bitmap? {
    val source = body.source()
    if (body.contentLength() > MAX_BYTES || source.request(MAX_BYTES + 1)) return null
    val bytes = source.readByteArray()
    // 不依赖扩展名或 Content-Type；拒绝 DTD、实体和可绕过位图采样的内嵌图片。
    val prefix = String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8).removePrefix("\uFEFF")
    if (prefix.trimStart().startsWith('<')) {
        val xml = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        if ("<!DOCTYPE" in xml || "<!ENTITY" in xml || Regex("<([\\w.-]+:)?image\\b").containsMatchIn(xml)) return null
        val svg = SVG.getFromString(xml)
        if (svg.documentViewBox == null && svg.documentWidth > 0 && svg.documentHeight > 0) {
            svg.setDocumentViewBox(0f, 0f, svg.documentWidth, svg.documentHeight)
        }
        svg.setDocumentWidth("100%")
        svg.setDocumentHeight("100%")
        return Bitmap.createBitmap(AVATAR_SIZE, AVATAR_SIZE, Bitmap.Config.ARGB_8888).also {
            svg.renderToCanvas(Canvas(it))
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val side = maxOf(options.outWidth, options.outHeight)
    if (options.outWidth <= 0 || options.outHeight <= 0 || side > 16384) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (side > AVATAR_SIZE * options.inSampleSize) options.inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

internal suspend fun loadAvatar(url: String, client: Call.Factory? = null): Bitmap? = withContext(Dispatchers.IO) {
    cachedAvatar(url)?.let { return@withContext it }
    val request = avatarRequest(url) ?: return@withContext null
    val call = (client ?: avatarHttp).newCall(request)
    val closer = launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { call.cancel() }
    }
    try {
        call.execute().use { response ->
            if (!response.isSuccessful) return@use null
            val bitmap = decodeAvatar(response.body) ?: return@use null
            ensureActive()
            avatars.put(url, bitmap)
            bitmap
        }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }
    finally { closer.cancel() }
}

@Composable
internal fun ConfigAvatar(modifier: Modifier) {
    val url = AppConfig.current.avatarUrl
    // URL 包含服务器、端口、路径和版本参数。切换时立即丢弃旧图，不能等下载结束才替换。
    var avatar by remember(url) { mutableStateOf(cachedAvatar(url)) }
    LaunchedEffect(url) {
        if (url.isNotBlank() && avatar == null) avatar = loadAvatar(url)
    }
    val bitmap = avatar
    if (bitmap == null) Image(painterResource(R.drawable.otter), null, modifier)
    else Image(bitmap.asImageBitmap(), null, modifier.clip(CircleShape), contentScale = ContentScale.Crop)
}
