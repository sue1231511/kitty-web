package app.kitty.chat

import java.io.File
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentTest {
    @get:Rule val temp = TemporaryFolder()

    private fun Attachment.text() = blocks.getJSONObject(0).getString("text")
    private fun text(value: String) = readTextAttachment("猫.md", null, value.byteInputStream())
    private fun photo(name: String = "猫.jpg") = jpegAttachment(name, "YWJj")

    private fun invalid(expected: String, action: () -> Unit) {
        try {
            action()
            throw AssertionError("应当拒绝：$expected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains(expected))
        }
    }

    @Test fun contentPreservesOrderWhitespaceAndOriginalBlocks() {
        val image = photo()
        val first = text("正文")
        val item = Attachment("混合", JSONArray().put(image.blocks.get(0)).put(first.blocks.get(0)))
        val blocks = composeContent("  看看\n", listOf(item, text("第二份")))
        assertEquals(4, blocks.length())
        assertEquals(2, item.blocks.length())
        val source = blocks.getJSONObject(0).getJSONObject("source")
        assertEquals("base64", source.getString("type"))
        assertEquals("image/jpeg", source.getString("media_type"))
        assertEquals("YWJj", source.getString("data"))
        assertEquals("【文件：猫.md】\n```\n正文\n```", blocks.getJSONObject(1).getString("text"))
        assertEquals(text("第二份").text(), blocks.getJSONObject(2).getString("text"))
        assertEquals("  看看\n", blocks.getJSONObject(3).getString("text"))
        assertEquals(1, composeContent(" \n", listOf(image)).length())
        val alone = composeContent("  你好", emptyList()).getJSONObject(0)
        assertEquals("text", alone.getString("type"))
        assertEquals("  你好", alone.getString("text"))
    }

    @Test fun invalidContentAndLimitsAreCheckedAcrossBlocks() {
        invalid("没有要发送") { composeContent(" \n", emptyList()) }
        invalid("附件内容为空") { composeContent("好", listOf(Attachment("空", JSONArray()))) }
        invalid("不支持") {
            composeContent("", listOf(Attachment("坏", JSONArray().put(JSONObject().put("type", "tool_use")))))
        }
        invalid("图片内容无效") {
            composeContent("", listOf(Attachment("坏", JSONArray().put(JSONObject().put("type", "image")))))
        }
        val ten = Attachment("十张", JSONArray().apply { repeat(10) { put(photo().blocks.get(0)) } })
        assertEquals(10, composeContent("", listOf(ten)).length())
        invalid("10 张") { composeContent("", listOf(ten, photo())) }
        val full = text("猫".repeat(200000))
        assertEquals(2, composeContent("", listOf(full, full)).length())
        invalid("20 MB") { composeContent("", List(35) { full }) }
    }

    @Test fun textUsesUtf8RemovesBomAndDetectsBinaryAfterCut() {
        val exact = "猫".repeat(200000)
        assertEquals("【文件：猫.md】\n```\n$exact\n```", text("\uFEFF$exact").text())
        assertEquals(text(exact).text() + "\n（文件太长，只带了前 200000 个字）", text(exact + "多").text())
        invalid("不是文字") { text(exact + "多\u0000") }
    }

    @Test fun fileTypesMatchWebPicker() {
        for (name in listOf("a.YmL", "a.jsonl", ".gitignore", "a.SRT", "a.kt", "a.gradLE")) {
            assertEquals(AttachmentKind.TEXT, attachmentKind(name, "application/octet-stream"))
        }
        assertEquals(AttachmentKind.TEXT, attachmentKind("a", "application/ld+json"))
        assertEquals(AttachmentKind.TEXT, attachmentKind("说明", "text/plain"))
        assertEquals(AttachmentKind.ZIP, attachmentKind("a.ZIP", "application/octet-stream"))
        assertEquals(AttachmentKind.ZIP, attachmentKind("a", "application/x-zip-compressed"))
        assertEquals(AttachmentKind.IMAGE, attachmentKind("a", "image/heic"))
        assertEquals(AttachmentKind.UNSUPPORTED, attachmentKind("a.pdf", "application/pdf"))
        assertEquals(AttachmentKind.UNSUPPORTED, attachmentKind("a.docx", "application/msword"))
    }

    private fun archive(vararg entries: Pair<String, String>, charset: Charset = Charsets.UTF_8): File {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream(), charset).use { out ->
            for ((name, value) in entries) {
                val bytes = value.toByteArray()
                val entry = ZipEntry(name)
                if (name.endsWith(".svg")) {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.crc = CRC32().apply { update(bytes) }.value
                }
                out.putNextEntry(entry)
                out.write(bytes)
                out.closeEntry()
            }
        }
        return file
    }

    private fun unpack(file: File, images: Int = 0, notice: (String) -> Unit = {}) =
        readZipAttachments(file, "素材.zip", images, notice) { name, bytes ->
            require(String(bytes, Charsets.UTF_8) == "img")
            photo(name)
        }

    @Test fun zipDecodesGbkNamesAndUnflaggedUtf8AndKeepsImageOrder() {
        val file = archive("图/" to "", "图/你好.PNG" to "img", "文档/说明.md" to "小禾", "a.jpg" to "img",
            "图/画.svg" to "<svg/>", "README" to "read", charset = Charset.forName("GBK"))
        val result = unpack(file)
        assertEquals(listOf("图/你好.PNG", "a.jpg", "素材.zip"), result.map { it.name })
        assertEquals("【文件：素材.zip】\n压缩包里的文件（5 个）：\n图/你好.PNG\n文档/说明.md\na.jpg\n图/画.svg\nREADME\n\n" +
            "--- 文档/说明.md ---\n```\n小禾\n```\n\n--- 图/画.svg ---\n```\n<svg/>\n```\n\n--- README ---\n```\nread\n```",
            result.last().text())
        assertEquals("猫.txt", zipName("猫.txt".toByteArray(), false))
        assertEquals("猫.txt", zipName("猫.txt".toByteArray(), true))
    }

    @Test fun zipSkipsIgnoredPathsBinaryAndExcessImagesButListsReadableNames() {
        val file = archive("__MACOSX/x.txt" to "", "src/.git/HEAD" to "", "src/node_modules/x.js" to "",
            "a/.DS_Store" to "", ".gitignore" to "ok", "bin.txt" to "a\u0000b", "a.pdf" to "no",
            "bad.jpg" to "bad", "1.jpg" to "img", "2.jpg" to "img", "large.txt" to "a".repeat(2097153))
        val entries = unpack(file, 9)
        assertEquals(listOf("1.jpg", "素材.zip"), entries.map { it.name })
        val body = entries.last().text()
        assertTrue(body.contains("（7 个）：\n.gitignore\nbin.txt\na.pdf\nbad.jpg\n1.jpg\n2.jpg\nlarge.txt"))
        assertTrue(body.contains("--- .gitignore ---\n```\nok\n```"))
        assertTrue(body.endsWith("（没带内容的：bin.txt、a.pdf、bad.jpg（图打不开）、2.jpg（图片超过 10 张）、large.txt（太大））"))
    }

    @Test fun zipTextBudgetIsSharedButAllowsLaterImages() {
        val file = archive("a.txt" to "a".repeat(199999), "b" to "12", "c" to "34", "p.gif" to "img")
        val entries = unpack(file)
        assertEquals("p.gif", entries.first().name)
        assertTrue(entries.last().text().endsWith("--- b ---\n```\n1\n```\n\n（没带内容的：c（超出字数））\n（文字太多，只带了前 200000 个字）"))
    }

    @Test fun zipSkipsUnreadableEntriesWithoutLosingLaterFiles() {
        val file = archive("secret.txt" to "hidden", "rare.txt" to "hidden", "bad.txt" to "hidden", "ok.txt" to "yes")
        val bytes = file.readBytes()
        // 仅修改中央目录标志、方法和声明长度，第三项的真实解压数据比声明值大。
        val directory = bytes.indices.filter { i ->
            i + 3 < bytes.size && bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() &&
                bytes[i + 2] == 1.toByte() && bytes[i + 3] == 2.toByte()
        }
        bytes[directory[0] + 8] = (bytes[directory[0] + 8].toInt() or 1).toByte()
        bytes[directory[1] + 10] = 99
        bytes[directory[2] + 24] = 1
        file.writeBytes(bytes)
        val body = unpack(file).single().text()
        assertFalse(body.contains("hidden"))
        assertTrue(body.contains("--- ok.txt ---\n```\nyes\n```"))
        assertTrue(body.endsWith("（没带内容的：secret.txt（加密）、rare.txt（不支持的压缩方式）、bad.txt（坏的条目））"))
    }

    @Test fun zipListOnlyNotifiesAndLimitsSkippedNames() {
        val file = archive(*(1..81).map { "$it.bin" to "" }.toTypedArray())
        var message = ""
        val body = unpack(file) { message = it }.single().text()
        assertTrue(message.contains("只发了文件列表"))
        assertTrue(body.contains("81.bin"))
        assertTrue(body.endsWith("、80.bin 等）"))
        assertFalse(body.contains("、81.bin"))
        invalid("不是有效的 zip") { unpack(temp.newFile()) }
    }
}
