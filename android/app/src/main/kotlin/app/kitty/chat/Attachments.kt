package app.kitty.chat

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.FileProvider
import app.kitty.ui.*
import app.kitty.ui.ChatStyle as S
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AttachmentButton(expanded: Boolean, enabled: Boolean, toggle: () -> Unit) {
    val angle by animateFloatAsState(if (expanded) S.plusAngle else 0f, tween(S.plusMs), label = "附件菜单")
    ChatButton(if (expanded) "关闭附件菜单" else "添加附件", S.button, enabled, onClick = toggle) {
        PlusGlyph(Kitty.colors.ink2, Modifier.size(S.plusIcon).rotate(angle))
    }
}

@Composable
internal fun AttachmentPicker(
    current: List<Attachment>,
    onChange: (List<Attachment>) -> Unit,
    onError: (String) -> Unit,
    enabled: Boolean,
    onWorking: (Boolean) -> Unit,
    expanded: Boolean,
    dismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(current)
    val change by rememberUpdatedState(onChange)
    val reportError by rememberUpdatedState(onError)
    val working by rememberUpdatedState(onWorking)
    var busy by remember { mutableStateOf(false) }
    var cameraName by rememberSaveable { mutableStateOf<String?>(null) }
    val cameraDir = File(context.cacheDir, "chat-camera")
    fun cameraUri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.chatfiles", file)

    fun add(uris: List<Uri>, photo: Boolean, capture: File? = null) {
        if (uris.isEmpty()) return
        busy = true
        working(true)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val initial = latest
                val warnings = linkedSetOf<String>()
                val added = withContext(Dispatchers.IO) {
                    val result = mutableListOf<Attachment>()
                    var images = initial.sumOf { it.imageCount() }
                    var bytes = initial.sumOf { it.blocks.toString().toByteArray().size.toLong() }
                    for (uri in uris) {
                        ensureActive()
                        try {
                            require(uri.scheme == "content") { "无法读取这个附件" }
                            val batch = context.readAttachment(uri, photo, images) { warnings.add(it) }
                            val extra = batch.sumOf { it.blocks.toString().toByteArray().size.toLong() }
                            require(bytes + extra <= ATTACHMENT_BYTES) { CONTENT_TOO_LARGE }
                            bytes += extra
                            images += batch.sumOf { it.imageCount() }
                            result.addAll(batch)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: IllegalArgumentException) {
                            warnings.add(e.message ?: "附件读取失败")
                        } catch (_: Exception) {
                            warnings.add("附件读取失败，请重新选择文件")
                        }
                    }
                    result
                }
                // 解码期间仍可删除已有附件，不把已经删除的条目加回来。
                if (added.isNotEmpty()) change(latest + added)
                if (warnings.isNotEmpty()) reportError(warnings.joinToString("\n"))
            } finally {
                capture?.delete()
                busy = false
                working(false)
            }
        }
    }

    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val file = cameraName?.let { File(cameraDir, it) }
        cameraName = null
        if (!success) file?.delete()
        else if (file == null || file.length() == 0L) {
            file?.delete()
            reportError("没有读到相机原图，请重新拍摄")
        } else {
            try {
                add(listOf(cameraUri(file)), photo = true, capture = file)
            } catch (_: Exception) {
                file.delete()
                reportError("无法读取相机照片")
            }
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ATTACHMENT_IMAGES)) {
        add(it, photo = true)
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        add(it, photo = false)
    }
    val canPick = enabled && !busy
    fun launchPicker(title: String, launch: () -> Unit) {
        dismiss()
        try {
            launch()
        } catch (_: Exception) {
            cameraName?.let { File(cameraDir, it).delete() }
            cameraName = null
            reportError("无法打开$title，请检查系统应用和权限")
        }
    }
    val ink = Kitty.colors.ink2
    KittyPopup(expanded && canPick, dismiss, S.menuMin) {
        KittyMenuItem("相机", onClick = {
            launchPicker("相机") {
                cameraDir.mkdirs()
                val file = File.createTempFile("IMG_", ".jpg", cameraDir)
                cameraName = file.name
                camera.launch(cameraUri(file))
            }
        }, icon = {
            Canvas(Modifier.size(S.menuIcon)) {
                scale(size.minDimension / S.iconGrid, pivot = Offset.Zero) {
                    val stroke = Stroke(S.iconStroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    drawPath(Path().apply {
                        moveTo(3f, 7f); lineTo(7f, 7f); lineTo(9f, 4f); lineTo(15f, 4f); lineTo(17f, 7f)
                        lineTo(21f, 7f); lineTo(21f, 20f); lineTo(3f, 20f); close()
                    }, ink, style = stroke)
                    drawCircle(ink, 4f, Offset(12f, 13f), style = stroke)
                }
            }
        })
        KittyMenuItem("照片", onClick = {
            launchPicker("相册") {
                photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }, icon = { MessageGlyph(MessageIcon.Photo, ink, Modifier.size(S.menuIcon)) })
        KittyMenuItem("文件", onClick = {
            launchPicker("文件选择器") { files.launch(arrayOf("*/*")) }
        }, icon = { MessageGlyph(MessageIcon.File, ink, Modifier.size(S.menuIcon)) })
    }
}

private fun attachmentSize(bytes: Long?): String = when {
    bytes == null -> "文件"
    bytes < 1024 -> "$bytes B"
    bytes < 1048576 -> String.format(Locale.ROOT, if (bytes < 10240) "%.1f KB" else "%.0f KB", bytes / 1024.0)
    else -> String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0)
}

@Composable
internal fun InlineThumbnail(data: String, label: String, modifier: Modifier) {
    val target = with(LocalDensity.current) { S.photoSize.roundToPx().coerceAtLeast(1) }
    val image by produceState<ImageBitmap?>(null, data, target) {
        value = null
        value = withContext(Dispatchers.Default) {
            try {
                val bytes = Base64.decode(if (data.startsWith("data:")) data.substringAfter(',') else data, Base64.DEFAULT)
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                options.inJustDecodeBounds = false
                options.inSampleSize = Integer.highestOneBit((maxOf(options.outWidth, options.outHeight) / target).coerceAtLeast(1))
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
            } catch (_: IllegalArgumentException) { null }
        }
    }
    val c = Kitty.colors
    Box(modifier.background(c.paper), contentAlignment = Alignment.Center) {
        val bitmap = image
        if (bitmap != null) Image(bitmap, label, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        else MessageGlyph(MessageIcon.Photo, c.ink3, Modifier.size(S.fileIcon))
    }
}

@Composable
private fun AttachmentPreview(item: Attachment) {
    val c = Kitty.colors
    val data = item.blocks.optJSONObject(0)?.optJSONObject("source")?.optString("data")
    val frame = Modifier.clip(S.attachmentShape).border(S.line, c.line, S.attachmentShape)
    if (!data.isNullOrEmpty()) {
        InlineThumbnail(data, item.name, frame.size(S.photoSize))
    } else {
        Row(frame.widthIn(max = S.fileMax).background(c.paper)
            .padding(start = S.filePad, top = S.filePad, end = S.fileEnd, bottom = S.filePad),
            horizontalArrangement = Arrangement.spacedBy(S.fileGap), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(S.fileBadge).background(lerp(c.surface, c.river, S.fileTint), S.fileBadgeShape),
                contentAlignment = Alignment.Center) {
                MessageGlyph(MessageIcon.File, c.riverText, Modifier.size(S.fileIcon))
            }
            Column {
                Text(item.name, color = c.ink, style = S.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(attachmentSize(item.size), color = c.ink2, style = S.fileSize)
            }
        }
    }
}

@Composable
internal fun AttachmentStrip(items: List<Attachment>, hasQuote: Boolean, onChange: (List<Attachment>) -> Unit) {
    val c = Kitty.colors
    LazyRow(horizontalArrangement = Arrangement.spacedBy(S.stripGap), contentPadding = PaddingValues(
        start = S.stripPad, top = if (hasQuote) S.stripAfterQuote else S.stripPad, end = S.stripPad, bottom = S.stripBottom)) {
        itemsIndexed(items) { index, item ->
            Box {
                key(item.blocks) { AttachmentPreview(item) }
                Box(Modifier.align(Alignment.TopEnd).offset(x = S.removeOffset + S.removeRing, y = -S.removeOffset - S.removeRing)
                    .background(c.surface, CircleShape).padding(S.removeRing)) {
                    ChatButton("移除${item.name}", S.removeButton, background = c.ink2,
                        onClick = { onChange(items.toMutableList().apply { removeAt(index) }) }) {
                        MessageGlyph(MessageIcon.Close, c.surface, Modifier.size(S.removeIcon))
                    }
                }
            }
        }
    }
}
