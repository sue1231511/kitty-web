package app.kitty.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToInt

private const val MAX_EDGE = 1568

// 在 IO 线程使用可重新打开的流，避免把相机原图及其完整解码同时放进内存。
private fun readPhoto(name: String, open: () -> InputStream): Attachment {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, options) }
    val edge = maxOf(options.outWidth, options.outHeight)
    require(options.outWidth > 0 && options.outHeight > 0) { "这张图打不开" }
    val scale = minOf(1.0, MAX_EDGE.toDouble() / edge)
    val w = (options.outWidth * scale).roundToInt().coerceAtLeast(1)
    val h = (options.outHeight * scale).roundToInt().coerceAtLeast(1)
    val orientation = try {
        open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
    } catch (_: IOException) { 1 }
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (edge / options.inSampleSize >= MAX_EDGE * 2) options.inSampleSize *= 2
    val source = open().use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw IllegalArgumentException("这张图打不开")
    val swap = orientation in 5..8
    val output = Bitmap.createBitmap(if (swap) h else w, if (swap) w else h, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(output)
        canvas.drawColor(Color.WHITE)
        canvas.translate(output.width / 2f, output.height / 2f)
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> canvas.scale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> canvas.rotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> canvas.scale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { canvas.scale(-1f, 1f); canvas.rotate(90f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> canvas.rotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { canvas.scale(-1f, 1f); canvas.rotate(-90f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> canvas.rotate(-90f)
        }
        val dst = RectF(-w / 2f, -h / 2f, w / 2f, h / 2f)
        canvas.drawBitmap(source, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
        val jpeg = ByteArrayOutputStream()
        require(output.compress(Bitmap.CompressFormat.JPEG, 85, jpeg)) { "图片转换失败" }
        return jpegAttachment(name, Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))
    } finally {
        source.recycle()
        output.recycle()
    }
}

internal fun Context.readAttachment(
    uri: Uri,
    photo: Boolean,
    existingImages: Int,
    notice: (String) -> Unit
): List<Attachment> {
    val resolver = contentResolver
    var name = if (photo) "图片" else "文件"
    var size: Long? = null
    val fields = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    resolver.query(uri, fields, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val title = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val length = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (title >= 0) name = cursor.getString(title)?.takeIf { it.isNotBlank() } ?: name
            if (length >= 0 && !cursor.isNull(length)) size = cursor.getLong(length).takeIf { it >= 0 }
        }
    }
    fun open() = resolver.openInputStream(uri) ?: throw IllegalArgumentException("无法读取文件")
    val kind = if (photo) AttachmentKind.IMAGE else attachmentKind(name, resolver.getType(uri).orEmpty().lowercase())
    return when (kind) {
        AttachmentKind.IMAGE -> {
            require(existingImages < ATTACHMENT_IMAGES) { TOO_MANY_IMAGES }
            listOf(readPhoto(name, ::open))
        }
        AttachmentKind.TEXT -> listOf(readTextAttachment(name, size, open()))
        AttachmentKind.ZIP -> {
            // SAF 的流不一定可 seek，临时副本只保存压缩包，读取中央目录后立即删除。
            val temp = File.createTempFile("chat-", ".zip", cacheDir)
            try {
                open().use { input -> temp.outputStream().use { input.copyTo(it) } }
                readZipAttachments(temp, name, existingImages, notice) { path, data ->
                    readPhoto(path) { data.inputStream() }
                }
            } finally {
                temp.delete()
            }
        }
        AttachmentKind.UNSUPPORTED -> throw IllegalArgumentException(
            "「$name」现在还发不了：能发图片、文字类文件（txt、md、表格 csv、代码）和 zip。PDF、Word 先截图发给我"
        )
    }
}
