package app.kitty.chat

import android.content.Context
import android.content.res.Resources
import android.graphics.Matrix
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Base64
import android.util.LruCache
import android.widget.ImageView
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.kitty.R
import app.kitty.ui.*
import app.kitty.ui.MessageStyle as S
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.nio.ByteBuffer

/** No remote URL from user text or tool output is fetched. Only the authenticated
 * same-server media routes and embedded base64 images are valid image sources. */
internal fun mediaRoute(block: JSONObject): String? {
    val id = block.msgString("id")
    if (!id.matches(Regex("[a-zA-Z0-9_-]{1,80}"))) return null
    return when (block.msgString("type")) {
        "sticker" -> "/api/sticker/$id"
        "gen_image" -> "/api/media/$id.jpg"
        else -> null
    }
}

internal class MessageMedia(val api: KittyApi) {
    // Cache compressed data only for this API/session. Drawables must not be shared by
    // two ImageViews (notably animated GIF stickers and their full-screen view).
    private val cache = object : LruCache<String, ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    suspend fun bytes(route: String?, data: String): ByteArray {
        if (route != null) return cache.get(route) ?: api.media(route).also { cache.put(route, it) }
        require(data.isNotBlank() && data.length <= 32 * 1024 * 1024)
        return Base64.decode(if (data.startsWith("data:")) data.substringAfter(',') else data, Base64.DEFAULT)
    }
    fun discard(route: String?) { if (route != null) cache.remove(route) }
}

private fun decodeMedia(resources: Resources, bytes: ByteArray, limit: Int): Drawable {
    require(bytes.isNotEmpty())
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val size = info.size
            val longest = maxOf(size.width, size.height)
            if (longest > limit) decoder.setTargetSize(
                (size.width.toLong() * limit / longest).toInt().coerceAtLeast(1),
                (size.height.toLong() * limit / longest).toInt().coerceAtLeast(1))
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > limit) options.inSampleSize *= 2
    return BitmapDrawable(resources, requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)))
}

// Keep Android's animated drawables. Tool captures need a top crop, not CENTER_CROP.
private class BubbleImageView(context: Context) : ImageView(context) {
    var alignLeft = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateCrop()
    }

    fun updateCrop() {
        val image = drawable ?: return
        if (scaleType != ScaleType.MATRIX || width == 0 || height == 0) return
        val w = image.intrinsicWidth.coerceAtLeast(1).toFloat()
        val h = image.intrinsicHeight.coerceAtLeast(1).toFloat()
        val scale = maxOf(width / w, height / h)
        imageMatrix = Matrix().apply {
            setScale(scale, scale)
            if (!alignLeft) postTranslate((width - w * scale) / 2, 0f)
        }
    }
}

private fun Drawable.ratio() = intrinsicWidth.coerceAtLeast(1).toFloat() / intrinsicHeight.coerceAtLeast(1)

private fun Modifier.coverSize(ratio: Float, maxHeight: Dp) = layout { measurable, constraints ->
    val width = constraints.maxWidth
    val height = (width / ratio).toInt().coerceIn(1, maxHeight.roundToPx())
    val child = measurable.measure(Constraints.fixed(width, height))
    layout(width, height) { child.place(0, 0) }
}

@Composable
private fun MediaImage(image: Drawable, label: String, modifier: Modifier,
    scale: ImageView.ScaleType = ImageView.ScaleType.FIT_CENTER, alignLeft: Boolean = false) {
    AndroidView(modifier = modifier, factory = { BubbleImageView(it) }, update = { view ->
        view.contentDescription = label
        view.scaleType = scale
        view.alignLeft = alignLeft
        if (view.drawable !== image) view.setImageDrawable(image)
        view.updateCrop()
    })
    DisposableEffect(image) {
        (image as? Animatable)?.start()
        onDispose { (image as? Animatable)?.stop() }
    }
}

@Composable
private fun MediaViewer(image: Drawable, bytes: ByteArray, label: String, close: () -> Unit) {
    val resources = LocalContext.current.resources
    val full by produceState<Drawable?>(null, bytes) {
        value = withContext(Dispatchers.Default) { runCatching { decodeMedia(resources, bytes, 2560) }.getOrNull() }
    }
    val c = Kitty.colors
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.setDimAmount(0f) }
        var scale by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        Box(Modifier.fillMaxSize().background(c.mask.copy(S.maskAlpha))
            .pointerInput(Unit) { detectTapGestures(onTap = { close() }, onDoubleTap = {
                scale = if (scale == 1f) 2.5f else 1f
                pan = Offset.Zero
            }) }
            .pointerInput(Unit) {
                detectTransformGestures { _, delta, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 5f)
                    val x = size.width * (scale - 1) / 2
                    val y = size.height * (scale - 1) / 2
                    pan = Offset((pan.x + delta.x).coerceIn(-x, x), (pan.y + delta.y).coerceIn(-y, y))
                }
            }.safeDrawingPadding().padding(S.viewerInset), contentAlignment = Alignment.Center) {
            // The preview is already bound to a view; clone it while the larger decode runs.
            val preview = remember(image) { image.constantState?.newDrawable()?.mutate() }
            val shown = full ?: preview
            if (shown != null) MediaImage(shown, label, Modifier.aspectRatio(shown.ratio()).graphicsLayer {
                scaleX = scale; scaleY = scale; translationX = pan.x; translationY = pan.y
            }.clip(S.viewerShape)) else MessageSpinner(tint = c.riverInk)
            MessageGlyph(MessageIcon.Close, c.riverInk, Modifier.align(Alignment.TopEnd).size(S.closeIcon))
        }
    }
}

private sealed interface MediaState {
    data object Loading : MediaState
    data class Failed(val reason: String, val retry: Boolean) : MediaState
    data class Ready(val drawable: Drawable, val bytes: ByteArray) : MediaState
}

@Composable
internal fun MediaBubble(block: JSONObject, media: MessageMedia, onLongPress: () -> Unit,
    thumbnail: Boolean = false, detail: Boolean = false) {
    val type = block.msgString("type")
    val sticker = type == "sticker"
    val generated = type == "gen_image"
    val route = mediaRoute(block)
    val data = block.optJSONObject("source")?.msgString("data").orEmpty()
    val status = block.msgString("status")
    val title = block.msgString("title").let { if (it.isBlank()) "" else "《$it》" }
    val label = when {
        sticker -> block.msgString("desc").ifBlank { "表情包" }
        generated -> title.ifBlank { "${AppConfig.current.phoneAppName}画的图" }
        thumbnail || detail -> "工具截图"
        else -> "图片"
    }
    // No loader, poll, network or AndroidView is started by a Compose preview.
    if (LocalInspectionMode.current) {
        Image(painterResource(R.drawable.otter), label, Modifier.size(S.sticker).clip(S.stickerShape))
        return
    }
    val resources = LocalContext.current.resources
    var retries by remember { mutableIntStateOf(0) }
    val c = Kitty.colors
    key(media, route, data, status, retries) {
        val state by produceState<MediaState>(MediaState.Loading) {
            try {
                if (generated && route != null && status != "done") {
                    var phase = status
                    var error = block.msgString("error")
                    var tries = 0
                    while (phase != "done" && phase != "failed" && tries++ < 80) {
                        delay(3000)
                        try {
                            val response = withContext(Dispatchers.IO) {
                                JSONObject(media.api.media("/api/images/${block.msgString("id")}").decodeToString())
                            }
                            phase = response.msgString("status")
                            error = response.msgString("error")
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { /* next poll */ }
                    }
                    if (phase == "failed") {
                        value = MediaState.Failed("这张没画成$title" + if (error.isBlank()) "" else "：$error", false)
                        return@produceState
                    }
                    if (phase != "done") {
                        value = MediaState.Failed("还没画好，点按再看看", true)
                        return@produceState
                    }
                }
                value = withContext(Dispatchers.IO) {
                    val bytes = media.bytes(route, data)
                    MediaState.Ready(decodeMedia(resources, bytes, if (sticker) 512 else 1024), bytes)
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                media.discard(route)
                val retry = route != null || data.isNotBlank()
                value = MediaState.Failed(when {
                    sticker -> "[表情包：$label]"
                    !retry -> "图片"
                    else -> "图没加载出来，点按重试"
                }, retry)
            }
        }
        var open by remember { mutableStateOf(false) }
        val current = state
        val shape = when {
            sticker -> S.stickerShape
            thumbnail -> S.previewShape
            detail -> S.outputShape
            else -> S.imageShape
        }
        val limit = when {
            thumbnail -> S.previewWidth
            detail -> S.screenWidth
            sticker -> S.sticker
            else -> S.imageMax
        }
        val base = Modifier.widthIn(max = limit).messageClick(shape, onLongClick = onLongPress) {
            if (current is MediaState.Ready) open = true
            if (current is MediaState.Failed && current.retry) retries++
        }
        when (current) {
            is MediaState.Ready -> {
                val drawable = current.drawable
                val size = when {
                    sticker -> Modifier.size(S.sticker)
                    thumbnail -> Modifier.fillMaxWidth().height(S.previewHeight)
                    detail -> Modifier.coverSize(drawable.ratio(), S.screenHeight)
                    generated -> Modifier.heightIn(max = S.drawingHeight).aspectRatio(drawable.ratio()).background(c.surface)
                    else -> Modifier.coverSize(drawable.ratio(), S.imageHeight)
                }
                val scale = when {
                    thumbnail || detail -> ImageView.ScaleType.MATRIX
                    generated || sticker -> ImageView.ScaleType.FIT_CENTER
                    else -> ImageView.ScaleType.CENTER_CROP
                }
                MediaImage(drawable, label, base.then(size), scale, alignLeft = thumbnail)
                if (open) MediaViewer(drawable, current.bytes, label) { open = false }
            }
            else -> {
                val loading = current == MediaState.Loading
                when {
                    sticker && loading -> {
                        val pulse = rememberInfiniteTransition(label = "表情包").animateFloat(S.pulseMin, S.pulseMax,
                            infiniteRepeatable(tween(S.pulseMs / 2), RepeatMode.Reverse), label = "呼吸")
                        Spacer(base.size(S.sticker).drawBehind { drawRect(c.ink.copy(pulse.value)) })
                    }
                    sticker && current is MediaState.Failed -> Text(current.reason, base, style = S.stickerError, color = c.ink3)
                    else -> {
                        val outline = if (generated && loading) Modifier.drawBehind {
                            val line = ShellStyle.line.toPx()
                            val dash = S.dash.toPx()
                            inset(line / 2) {
                                drawRoundRect(c.ink3, cornerRadius = CornerRadius(S.imageRadius.toPx()),
                                    style = Stroke(line, pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash))))
                            }
                        } else Modifier.border(ShellStyle.line, c.line, shape)
                        Row(base.background(c.surface).then(outline).padding(horizontal = S.placeholderX, vertical = S.placeholderY),
                            horizontalArrangement = Arrangement.spacedBy(S.placeholderGap), verticalAlignment = Alignment.CenterVertically) {
                            if (loading) MessageSpinner()
                            val message = when {
                                current is MediaState.Failed -> current.reason
                                generated && status != "done" -> "正在画$title…"
                                else -> ""
                            }
                            if (message.isNotEmpty()) Text(message, color = if (loading) c.ink2 else c.bad, style = S.placeholderText)
                        }
                    }
                }
            }
        }
    }
}
