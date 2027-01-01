package app.kitty.band

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BandTraceTest {
    @get:Rule val temp = TemporaryFolder()
    private val midnight = OffsetDateTime.parse("2026-12-31T16:00:00Z").toInstant().toEpochMilli()
    private val day = 86_400_000L

    @Test fun beijingMidnightUsesEventTimeAndContinuesSameVolumeOnRestart() {
        val dir = temp.newFolder()
        var now = midnight - 1
        val writer = BandTraceFiles({ dir }, clock = { now })
        writer.append(BandTrace.TAG, "before")
        now++
        writer.append(BandTrace.TAG, "after")
        assertTrue(writer.finishForTest())
        val next = BandTraceFiles({ dir }, clock = { midnight + 1 })
        next.append(BandTrace.TAG, "restart")
        assertTrue(next.finishForTest())
        assertEquals(2, dir.listFiles()!!.size)
        assertEquals("2026-12-31T23:59:59.999+08:00 before", dir.resolve("sync-2026-12-31.0001.log").readLines().single())
        assertEquals(listOf("2027-01-01T00:00:00.000+08:00 after", "2027-01-01T00:00:00.001+08:00 restart"),
            dir.resolve("sync-2027-01-01.0001.log").readLines())
    }

    @Test fun keepsSevenCalendarDaysIncludingTodayAndOnlyDeletesOwnedFiles() {
        val dir = temp.newFolder()
        val legacy = listOf("sync.log", "sync.1.log", "sync.2.log", "sync-2026-02-31.0001.log", "other.log")
        legacy.forEach { dir.resolve(it).writeText("original $it") }
        var at = midnight - 7 * day
        val writer = BandTraceFiles({ dir }, clock = { at })
        repeat(8) { writer.append(BandTrace.TAG, "day $it"); at += day }
        assertTrue(writer.finishForTest())
        legacy.forEach { assertEquals("original $it", dir.resolve(it).readText()) }
        assertFalse(dir.resolve("sync-2026-12-25.0001.log").exists())
        repeat(7) { assertTrue(dir.resolve("sync-${LocalDate.of(2026, 12, 26).plusDays(it.toLong())}.0001.log").exists()) }
        val later = BandTraceFiles({ dir }, clock = { midnight + 15 * day })
        later.append(BandTrace.TAG, "after gap")
        assertTrue(later.finishForTest())
        assertEquals(legacy.size + 1, dir.listFiles()!!.size)
        legacy.forEach { assertEquals("original $it", dir.resolve(it).readText()) }
    }

    @Test fun busyDayRollsOldestOwnVolumesWithoutCrowdingOutOtherDays() {
        val dir = temp.newFolder()
        val limit = 8600L
        dir.resolve("sync.log").writeText("x".repeat(1600))
        val first = LocalDate.of(2027, 1, 1)
        val snapshots = mutableMapOf<String, String>()
        repeat(7) { index ->
            val writer = BandTraceFiles({ dir }, limit) { midnight + index * day }
            repeat(if (index == 6) 260 else 13) { writer.append(BandTrace.TAG, "本轮编号=$it") }
            assertTrue(writer.finishForTest())
            val files = dir.listFiles()!!
            assertTrue(files.sumOf { it.length() } <= limit)
            snapshots.forEach { (name, text) -> assertEquals(text, dir.resolve(name).readText()) }
            val today = files.filter { it.name.startsWith("sync-${first.plusDays(index.toLong())}.") }
            assertTrue(today.isNotEmpty())
            assertTrue(today.sumOf { it.length() } <= 1000)
            today.forEach { snapshots[it.name] = it.readText() }
            if (index == 6) {
                assertFalse(today.any { it.name.endsWith(".0001.log") })
                assertTrue(today.any { it.readText().contains("编号=259") })
            }
        }
        assertEquals("x".repeat(1600), dir.resolve("sync.log").readText())
    }

    @Test fun whenAlreadyOverLimitReclaimsOldestDatedPartFirst() {
        val dir = temp.newFolder()
        val oldest = dir.resolve("sync-2026-12-29.0001.log").apply { writeText("a".repeat(300)) }
        val newer = dir.resolve("sync-2026-12-29.0002.log").apply { writeText("b".repeat(460)) }
        val writer = BandTraceFiles({ dir }, 700) { midnight }
        writer.append(BandTrace.TAG, "START")
        assertTrue(writer.finishForTest())
        assertFalse(oldest.exists())
        assertEquals(460L, newer.length())
        assertTrue(dir.listFiles()!!.sumOf { it.length() } <= 700)
        assertTrue(dir.resolve("sync-2027-01-01.0001.log").exists())
    }

    @Test fun ioFailuresAreSilentAndParserMessagesNeverEnterFile() {
        var attempts = 0
        val dir = temp.newFolder()
        val writer = BandTraceFiles(directory = {
            if (++attempts == 1) throw java.io.IOException("fixture")
            dir
        })
        writer.append(BandTrace.TAG, "unavailable")
        writer.append("SleepDetailsParser", "private sample")
        writer.append(BandTrace.TAG, "END result=ok")
        assertTrue(writer.finishForTest())
        assertEquals(2, attempts)
        assertTrue(dir.listFiles()!!.single().readLines().single().endsWith("END result=ok"))
    }

    @Test fun slowStorageDoesNotHoldCaller() {
        val gate = CountDownLatch(1)
        val caller = Thread.currentThread()
        var worker: Thread? = null
        val writer = BandTraceFiles(directory = {
            worker = Thread.currentThread()
            gate.await(2, TimeUnit.SECONDS)
            temp.root
        })
        writer.append(BandTrace.TAG, "START")
        gate.countDown()
        assertTrue(writer.finishForTest())
        assertNotNull(worker)
        assertNotSame(caller, worker)
    }
}
