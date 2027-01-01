package app.kitty.band

import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiActivitySample
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.RecordingSink
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.DailyDetailsParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Date
import java.util.TimeZone
import java.util.zip.CRC32

/**
 * 每分钟的当日明细的解析器（搬来的上游 DailyDetailsParser）。文件是这里照它的读法现编的：
 * 文件编号、填充、文件头、若干条样本、校验。文件头每个半字节管一组数据，高到低四位依次是
 * “这一组在不在、第一项有没有、第二项有没有、第三项有没有”；不在的组一个字节都不占。
 */
class MinuteParserTest {
    @Test
    fun everyFieldIsReadWhereTheHeaderSaysItIs() {
        // 十一组都在、各项都有，每条读 16 字节。一个文件里两条样本，第二条是文件那一分钟的下一分钟
        val file = file(
            NOW, version = 4,
            header = hex("be cc cc cc cc c0"),
            body = hex("78 00 05 00 55 00 48 03 00 00 62 2a 00 00 00 00") +
                hex("1e 00 05 00 55 00 4a 03 00 00 61 29 00 00 00 00"),
        )
        val sink = RecordingSink()

        assertTrue(DailyDetailsParser().parse(sink, fileId(NOW, 4), file))

        assertEquals(2, sink.minutes.size)
        val first = sink.minutes[0]
        assertEquals(NOW, first.timestamp)
        assertEquals(120, first.steps)
        assertEquals(5, first.activeCalories)
        assertEquals(8500, first.distanceCm)
        assertEquals(72, first.heartRate)
        assertEquals(3, first.energy)
        assertEquals(98, first.spo2)
        assertEquals(42, first.stress)

        val second = sink.minutes[1]
        assertEquals(NOW + 60_000, second.timestamp)
        assertEquals(30, second.steps)
        assertEquals(74, second.heartRate)
        assertEquals(97, second.spo2)
        assertEquals(41, second.stress)
    }

    @Test
    fun aMinuteWithOnlySomeGroupsReadsOnlyThoseBytes() {
        // 只有步数、距离、心率、血氧、压力这几组在，每条读 7 字节：不在的组一个字节都不占。
        // 心率那组在但值无效；压力是 255，是“没测”的意思
        val file = file(
            NOW, version = 4,
            header = hex("90 0c 80 0c c0 00"),
            body = hex("1e 00 00 00 00 61 ff") + hex("14 02 00 00 00 60 fe"),
        )
        val sink = RecordingSink()

        assertTrue(DailyDetailsParser().parse(sink, fileId(NOW, 4), file))

        assertEquals(2, sink.minutes.size)
        val first = sink.minutes[0]
        assertEquals(30, first.steps)
        assertEquals(0, first.distanceCm)
        assertEquals(97, first.spo2)
        assertNull(first.heartRate)
        assertNull(first.stress)
        assertEquals(XiaomiActivitySample.NOT_MEASURED, first.activeCalories.toInt())
        assertEquals(XiaomiActivitySample.NOT_MEASURED, first.energy.toInt())
        // 第二条没有读歪
        assertEquals(NOW + 60_000, sink.minutes[1].timestamp)
        assertEquals(532, sink.minutes[1].steps)
        assertEquals(96, sink.minutes[1].spo2)
        // 只有 255 才算没测，254 是一个真的压力值
        assertEquals(254, sink.minutes[1].stress)
    }

    @Test
    fun anExtraByteAfterAMinuteIsSkipped() {
        // 步数那组第二项是 1：这一条样本后面跟着一个额外的字节，读了扔掉
        val file = file(
            NOW, version = 4,
            header = hex("b0 00 00 00 00 00"),
            body = hex("64 40 aa 64 40 aa"),
        )
        val sink = RecordingSink()

        assertTrue(DailyDetailsParser().parse(sink, fileId(NOW, 4), file))

        // 两条件数都是 100：扔掉那个字节之后没有读歪
        assertEquals(listOf(100, 100), sink.minutes.map { it.steps })
        assertEquals(listOf(NOW, NOW + 60_000), sink.minutes.map { it.timestamp })
    }

    @Test
    fun versionThreeHasNoLightOrMomentumGroups() {
        val file = file(
            NOW, version = 3,
            header = hex("be cc cc cc c0"),
            body = hex("78 00 05 00 55 00 48 03 00 00 62 2a"),
        )
        val sink = RecordingSink()

        assertTrue(DailyDetailsParser().parse(sink, fileId(NOW, 3), file))

        val sample = sink.minutes.single()
        assertEquals(120, sample.steps)
        assertEquals(72, sample.heartRate)
        assertEquals(98, sample.spo2)
        assertEquals(42, sample.stress)
    }

    @Test
    fun versionsOneAndTwoStopBeforeOxygenAndStress() {
        val file = file(
            NOW, version = 1,
            header = hex("be cc cc c0"),
            body = hex("78 00 05 00 55 00 48 03 00 00"),
        )
        val sink = RecordingSink()

        assertTrue(DailyDetailsParser().parse(sink, fileId(NOW, 1), file))

        val sample = sink.minutes.single()
        assertEquals(120, sample.steps)
        assertEquals(72, sample.heartRate)
        assertNull(sample.spo2)
        assertNull(sample.stress)
    }

    @Test
    fun anUnknownVersionIsRefusedAndNothingIsHandedOver() {
        val file = file(NOW, version = 5, header = hex("be cc cc cc cc c0"), body = hex("78 00"))
        val sink = RecordingSink()

        assertFalse(DailyDetailsParser().parse(sink, fileId(NOW, 5), file))

        assertTrue(sink.minutes.isEmpty())
    }

    @Test
    fun aFileWithOnlyAHeaderHasNoMinutes() {
        val file = file(NOW, version = 4, header = hex("be cc cc cc cc c0"), body = ByteArray(0))
        val sink = RecordingSink()

        assertTrue(DailyDetailsParser().parse(sink, fileId(NOW, 4), file))

        assertTrue(sink.minutes.isEmpty())
    }

    private fun fileId(ts: Long, version: Int) = XiaomiActivityFileId(Date(ts), 4, 0, 0, 0, version)

    private fun file(ts: Long, version: Int, header: ByteArray, body: ByteArray): ByteArray {
        val data = fileId(ts, version).toBytes() + byteArrayOf(0) + header + body
        val crc = CRC32().apply { update(data) }.value.toInt()
        return data + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc).array()
    }

    private fun hex(text: String): ByteArray = ByteArray(text.split(" ").size) {
        text.split(" ")[it].toInt(16).toByte()
    }

    companion object {
        private val ZONE: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

        /** 2026-12-26 14:32。 */
        private val NOW: Long = Calendar.getInstance(ZONE).apply {
            clear(); set(2026, Calendar.DECEMBER, 26, 14, 32, 0)
        }.timeInMillis
    }
}
