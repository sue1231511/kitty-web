package app.kitty.band

import org.slf4j.LoggerFactory
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// 只收专用流程事件。解析器的自由文本、异常消息和设备数据不能进入文件。
internal object BandTrace {
    const val TAG = "BandFlow"
    private val logger = LoggerFactory.getLogger(TAG)
    fun event(text: String) = logger.info(text)

    fun id(bytes: ByteArray, offset: Int = 0): String {
        if (bytes.size - offset < 7) return "-"
        val digits = "0123456789abcdef"
        return buildString(14) {
            for (i in offset until offset + 7) {
                val b = bytes[i].toInt() and 255
                append(digits[b ushr 4]); append(digits[b and 15])
            }
        }
    }
}

/** 单写线程，文件访问、时间格式化和滚动都不在蓝牙线程做。 */
internal class BandTraceFiles(
    private val directory: () -> File,
    private val limit: Long = 20L * 1024 * 1024,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8192),
        { task -> Thread(task, "kitty-band-log").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy())
        .apply { allowCoreThreadTimeOut(true) }
    private val stamp = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSxxx", Locale.ROOT)
    private val beijing = ZoneId.of("Asia/Shanghai")
    private val pattern = Regex("""sync-(\d{4}-\d{2}-\d{2})\.(\d+)\.log""")
    private data class Part(val file: File, val date: LocalDate, val number: Long)
    private var active: Part? = null
    private var partLimit = 0L
    private var remaining = 0L

    fun append(tag: String, text: String) {
        if (tag != BandTrace.TAG) return
        try {
            val at = clock()
            worker.execute {
                try {
                    val time = Instant.ofEpochMilli(at).atZone(beijing)
                    val line = stamp.format(time) + " " + text.replace('\n', ' ').replace('\r', ' ') + "\n"
                    val bytes = line.toByteArray(Charsets.UTF_8)
                    val date = time.toLocalDate()
                    val current = active
                    val part = if (current != null && current.date == date && remaining >= bytes.size &&
                        current.file.length() + bytes.size <= partLimit) current
                    else selectPart(date, bytes.size) ?: return@execute
                    part.file.appendBytes(bytes)
                    remaining -= bytes.size
                } catch (_: Exception) { active = null /* 日志失败不影响同步。 */ }
            }
        } catch (_: Exception) { /* 线程或队列不可用时也不阻塞链路。 */ }
    }

    // 只在首次写、跨日和换卷时扫描。旧版三个文件只计大小，永不参与改名或删除。
    private fun selectPart(date: LocalDate, size: Int): Part? {
        active = null
        val dir = directory()
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val files = dir.listFiles() ?: return null
        val legacy = files.filter { it.name in setOf("sync.log", "sync.1.log", "sync.2.log") }.sumOf { it.length() }
        val budget = (limit - legacy).coerceAtLeast(0)
        val parts = files.mapNotNull { file ->
            val match = pattern.matchEntire(file.name) ?: return@mapNotNull null
            val day = runCatching { LocalDate.parse(match.groupValues[1]) }.getOrNull() ?: return@mapNotNull null
            val number = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
            if (file.isFile) Part(file, day, number) else null
        }.sortedWith(compareBy(Part::date, Part::number))
        var total = parts.sumOf { it.file.length() }
        val cutoff = date.minusDays(6)
        val today = mutableListOf<Part>()
        for (part in parts) {
            val length = part.file.length()
            // 过期或启动时已超总额，按文件日期、卷号从旧到新清理。
            if (part.date < cutoff || total > budget) {
                if (!part.file.delete()) return null
                total -= length
            } else if (part.date == date) today.add(part)
        }
        // 每天预留一份空间。单日突增只轮换当天最旧的卷，不用前几天的空间。
        val used = today.sumOf { it.file.length() }
        val daily = minOf(budget / 7, budget - total + used)
        if (size > daily) return null
        partLimit = maxOf(daily / 8, size.toLong())
        remaining = daily - used
        val last = today.lastOrNull()
        for (part in today) {
            if (remaining >= size) break
            val length = part.file.length()
            if (!part.file.delete()) return null
            remaining += length
        }
        if (last != null && last.file.exists() && last.file.length() + size <= partLimit) active = last
        else {
            val next = (last?.number ?: 0) + 1
            active = Part(File(dir, "sync-$date.${next.toString().padStart(4, '0')}.log"), date, next)
        }
        return active
    }

    internal fun finishForTest(): Boolean {
        worker.shutdown()
        return worker.awaitTermination(10, TimeUnit.SECONDS)
    }
}
