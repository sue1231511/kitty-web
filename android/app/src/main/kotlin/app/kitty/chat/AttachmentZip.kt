package app.kitty.chat

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.zip.Inflater

private const val ENTRY_MAX = 2 * 1024 * 1024
private const val INVALID_ZIP = "不是有效的 zip"
private val skipZipPath = Regex("""(^|/)(__MACOSX|\.git|node_modules|\.DS_Store)(/|$)""")
private val extension = Regex("""\.[^/]+$""")

// ZipFile 的 charset 是整个包共用的，且有的实现碰到加密条目会拒绝整个包。
// 只按中央目录读取，不把条目名转换为本地路径，也不将条目解压到磁盘。
internal fun zipName(bytes: ByteArray, utf8: Boolean): String {
    val name = if (utf8) String(bytes, Charsets.UTF_8) else try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        String(bytes, Charset.forName("GBK"))
    }
    return name.removePrefix("\uFEFF")
}

private fun ByteArray.u16(i: Int) = (this[i].toInt() and 255) or ((this[i + 1].toInt() and 255) shl 8)
private fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
private fun RandomAccessFile.bytes(n: Int) = ByteArray(n).also { readFully(it) }

private class Entry(val name: String, val header: ByteArray) {
    val encrypted = header.u16(8) and 1 != 0
    val size = header.u32(24)
    val method = header.u16(10)
    val packed = header.u32(20)
    val offset = header.u32(42)
}

private inline fun RandomAccessFile.forEachEntry(visit: (Entry) -> Unit) {
    val tailSize = minOf(length(), 65557L).toInt()
    seek(length() - tailSize)
    val tail = bytes(tailSize)
    val end = (tailSize - 22 downTo 0).firstOrNull {
        tail.u32(it) == 0x06054b50L && it + 22 + tail.u16(it + 20) == tailSize
    } ?: throw IllegalArgumentException(INVALID_ZIP)
    var pos = tail.u32(end + 16)
    repeat(tail.u16(end + 10)) {
        require(pos + 46 <= length()) { INVALID_ZIP }
        seek(pos)
        val header = bytes(46)
        require(header.u32(0) == 0x02014b50L) { INVALID_ZIP }
        val n = header.u16(28)
        pos += 46 + n + header.u16(30) + header.u16(32)
        require(pos <= length()) { INVALID_ZIP }
        val name = zipName(bytes(n), header.u16(8) and 0x800 != 0)
        if (!name.endsWith('/') && !skipZipPath.containsMatchIn(name)) visit(Entry(name, header))
    }
}

private fun RandomAccessFile.unpack(entry: Entry): ByteArray {
    seek(entry.offset)
    val local = bytes(30)
    require(local.u32(0) == 0x04034b50L)
    seek(filePointer + local.u16(26) + local.u16(28))
    require(filePointer + entry.packed <= length())
    val size = entry.size.toInt()
    if (entry.method == 0) {
        require(entry.packed == entry.size)
        return bytes(size)
    }
    // 除中央目录的 2 MiB 判断外，实际输出也不得超过声明值。
    val output = ByteArray(size)
    val input = ByteArray(8192)
    val inflater = Inflater(true)
    try {
        var left = entry.packed
        var written = 0
        while (!inflater.finished()) {
            if (inflater.needsInput()) {
                // 原始 DEFLATE 在部分 zlib 实现上需要一个尾部补位字节。
                if (left == 0L) {
                    inflater.setInput(byteArrayOf(0))
                    left = -1
                } else {
                    require(left > 0)
                    val n = minOf(input.size.toLong(), left).toInt()
                    readFully(input, 0, n)
                    inflater.setInput(input, 0, n)
                    left -= n
                }
            }
            val count = if (written < size) inflater.inflate(output, written, size - written)
                else inflater.inflate(ByteArray(1))
            written += count
            require(written <= size && (count > 0 || inflater.needsInput() || inflater.finished()))
        }
        require(written == size)
        return output
    } finally {
        inflater.end()
    }
}

internal fun readZipAttachments(
    file: File,
    name: String,
    existingImages: Int,
    notice: (String) -> Unit,
    image: (String, ByteArray) -> Attachment
): List<Attachment> {
    val result = mutableListOf<Attachment>()
    val tree = StringBuilder()
    val texts = StringBuilder()
    val skipped = mutableListOf<String>()
    var count = 0
    var total = 0
    var cut = false
    var more = false
    RandomAccessFile(file, "r").use { zip ->
        zip.forEachEntry { entry ->
            val path = entry.name
            if (count++ > 0) tree.append('\n')
            tree.append(path)
            require(tree.length + texts.length <= ATTACHMENT_BYTES) { CONTENT_TOO_LARGE }
            fun skip(reason: String = "") {
                if (skipped.size == 80) more = true
                else skipped.add(if (reason.isEmpty()) path else "$path（$reason）")
            }
            val isImage = attachmentImageExt.containsMatchIn(path)
            val isText = attachmentTextExt.containsMatchIn(path) || path.endsWith(".svg", true) ||
                !extension.containsMatchIn(path.substringAfterLast('/'))
            when {
                entry.encrypted -> return@forEachEntry skip("加密")
                entry.size > ENTRY_MAX -> return@forEachEntry skip("太大")
                !isImage && !isText -> return@forEachEntry skip()
                entry.method != 0 && entry.method != 8 -> return@forEachEntry skip("不支持的压缩方式")
            }
            val data = try { zip.unpack(entry) } catch (_: Exception) {
                return@forEachEntry skip("坏的条目")
            }
            if (isImage) {
                if (existingImages + result.size >= ATTACHMENT_IMAGES) return@forEachEntry skip("图片超过 10 张")
                try { result.add(image(path, data)) } catch (_: Exception) { skip("图打不开") }
                return@forEachEntry
            }
            if (0.toByte() in data) return@forEachEntry skip()
            if (cut) return@forEachEntry skip("超出字数")
            val text = String(data, Charsets.UTF_8).removePrefix("\uFEFF")
            val keep = minOf(text.length, ATTACHMENT_CHARS - total)
            cut = keep < text.length
            total += keep
            if (texts.isNotEmpty()) texts.append("\n\n")
            texts.append("--- $path ---\n```\n").append(text, 0, keep).append("\n```")
        }
    }
    if (texts.isEmpty() && result.isEmpty()) notice("「$name」里没有能读的文字或图片，只发了文件列表")
    val body = buildString {
        append("压缩包里的文件（$count 个）：\n").append(tree).append("\n\n").append(texts)
        if (skipped.isNotEmpty()) {
            append("\n\n（没带内容的：").append(skipped.joinToString("、"))
            if (more) append(" 等")
            append('）')
        }
        if (cut) append("\n（文字太多，只带了前 $ATTACHMENT_CHARS 个字）")
    }
    result.add(fileAttachment(name, file.length(), body))
    return result
}
