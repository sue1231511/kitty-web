package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Date;
import java.util.zip.CRC32;

import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.DailyDetailsParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.DailySummaryParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.ManualSamplesParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.SleepDetailsParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.SleepStagesParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.WorkoutSummaryParser;

/** 入口：哪种文件交给哪个解析器，以及两种文件都适用的两个小函数。 */
public class XiaomiActivityParserFactoryTest {
    private static final long TS = 1_700_000_000_000L;

    private static XiaomiActivityFileId file(final int type, final int subtype, final int detailType, final int version) {
        return new XiaomiActivityFileId(new Date(TS), 0, type, subtype, detailType, version);
    }

    private static final int ACTIVITY = XiaomiActivityFileId.Type.ACTIVITY.getCode();
    private static final int SPORTS = XiaomiActivityFileId.Type.SPORTS.getCode();

    @Test
    public void picksTheParserForEachKindOfSummaryFile() {
        assertTrue(XiaomiActivityParser.create(file(ACTIVITY, 0x00, 0x01, 5)) instanceof DailySummaryParser);
        // 每分钟的当日明细
        assertTrue(XiaomiActivityParser.create(file(ACTIVITY, 0x00, 0x00, 4)) instanceof DailyDetailsParser);
        assertTrue(XiaomiActivityParser.create(file(ACTIVITY, 0x03, 0x00, 2)) instanceof SleepStagesParser);
        assertTrue(XiaomiActivityParser.create(file(ACTIVITY, 0x06, 0x00, 2)) instanceof ManualSamplesParser);
        assertTrue(XiaomiActivityParser.create(file(ACTIVITY, 0x06, 0x00, 1)) instanceof ManualSamplesParser);
        // 睡眠明细不看来是明细还是汇总
        assertTrue(XiaomiActivityParser.create(file(ACTIVITY, 0x08, 0x00, 2)) instanceof SleepDetailsParser);
        assertTrue(XiaomiActivityParser.create(file(ACTIVITY, 0x08, 0x01, 5)) instanceof SleepDetailsParser);
        assertTrue(XiaomiActivityParser.create(file(SPORTS, 0x01, 0x01, 5)) instanceof WorkoutSummaryParser);
        assertTrue(XiaomiActivityParser.create(file(SPORTS, 0x16, 0x01, 9)) instanceof WorkoutSummaryParser);
    }

    @Test
    public void refusesTheFilesThatAreNotHandled() {
        // 运动明细、GPS 轨迹没有搬解析器
        assertNull(XiaomiActivityParser.create(file(ACTIVITY, 0x00, 0x02, 5)));
        assertNull(XiaomiActivityParser.create(file(SPORTS, 0x01, 0x00, 5)));
        assertNull(XiaomiActivityParser.create(file(SPORTS, 0x01, 0x02, 5)));
        // 不认识的子类型
        assertNull(XiaomiActivityParser.create(file(ACTIVITY, 0x7f, 0x01, 5)));
        // 不认识的文件类型
        assertNull(XiaomiActivityParser.create(file(2, 0x00, 0x01, 5)));
    }

    @Test
    public void validityBitmapIsReadMostSignificantBitFirst() {
        final byte[] header = {(byte) 0x80, 0x40, 0x01};
        assertTrue(XiaomiActivityParser.validData(header, 0));
        assertFalse(XiaomiActivityParser.validData(header, 1));
        assertTrue(XiaomiActivityParser.validData(header, 9));
        assertTrue(XiaomiActivityParser.validData(header, 23));
        assertFalse(XiaomiActivityParser.validData(header, 22));
    }

    @Test
    public void validChecksumLeavesTheFileAlone() {
        final byte[] data = new byte[16];
        data[15] = 0x5a;
        final int crc = crc32(data, 0, 12);
        putInt(data, 12, crc);

        final ByteBuffer buf = XiaomiActivityParser.fixAndWrap(data);
        assertEquals(ByteOrder.LITTLE_ENDIAN, buf.order());
        assertEquals(16, buf.remaining());
        assertArrayEquals(data, copyOf(buf));
    }

    /**
     * 老版本存下来的文件少了一个填充字节、末尾也没有校验（上游的 issue 3916）：
     * 补上填充字节并在末尾追加重新算出的校验。
     */
    @Test
    public void fileWithoutChecksumGetsItsPaddingByteBack() {
        final byte[] fileId = file(ACTIVITY, 0x00, 0x01, 5).toBytes();
        final byte[] old = new byte[fileId.length + 10];
        System.arraycopy(fileId, 0, old, 0, fileId.length);
        old[9] = 0x33;

        final ByteBuffer buf = XiaomiActivityParser.fixAndWrap(old);
        final byte[] fixed = copyOf(buf);
        assertEquals(old.length + 1 + 4, fixed.length);
        assertArrayEquals(fileId, java.util.Arrays.copyOfRange(fixed, 0, 7));
        assertEquals(0, fixed[7]);
        assertArrayEquals(java.util.Arrays.copyOfRange(old, 7, old.length), java.util.Arrays.copyOfRange(fixed, 8, fixed.length - 4));
        assertEquals(crc32(fixed, 0, fixed.length - 4), ByteBuffer.wrap(fixed).order(ByteOrder.LITTLE_ENDIAN).getInt(fixed.length - 4));
    }

    @Test
    public void unsupportedVersionIsReportedNotStored() {
        final RecordingSink sink = new RecordingSink();
        final XiaomiActivityParser parser = XiaomiActivityParser.create(file(ACTIVITY, 0x00, 0x01, 99));
        assertNotNull(parser);
        assertFalse(parser.parse(sink, file(ACTIVITY, 0x00, 0x01, 99), new byte[12]));
        assertTrue(sink.daily.isEmpty());
    }

    private static int crc32(final byte[] data, final int offset, final int length) {
        final CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    private static void putInt(final byte[] data, final int offset, final int value) {
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value);
    }

    private static byte[] copyOf(final ByteBuffer buf) {
        final byte[] out = new byte[buf.remaining()];
        buf.get(out);
        return out;
    }
}
