package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Date;

import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSample;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.RecordingSink;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityParser;

/**
 * 睡眠分期文件的合成样例。布局照上游解析器读的顺序拼：
 * 文件编号 7 字节、填充 1 字节、7 字节未知、总时长、入睡、醒来、3 字节未知、四种时长、1 字节未知、
 * 若干条“时间 + 阶段”、末尾 4 字节校验。
 */
public class SleepStagesParserTest {
    private static final long BED = 1_700_000_000L;
    private static final long WAKE = BED + 8 * 3600;

    private static XiaomiActivityFileId fileId(final int version) {
        return new XiaomiActivityFileId(new Date(BED * 1000L), 0, 0, 0x03, 0, version);
    }

    private static byte[] file(final long bed, final long wake, final int sleepMinutes, final int[]... phases) {
        final ByteBuffer buf = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(fileId(2).toBytes());
        buf.put((byte) 0);
        buf.put(new byte[7]);
        buf.putShort((short) sleepMinutes);
        buf.putInt((int) bed);
        buf.putInt((int) wake);
        buf.put(new byte[3]);
        buf.putShort((short) 110); // 深睡
        buf.putShort((short) 200); // 浅睡
        buf.putShort((short) 90);  // 快速眼动
        buf.putShort((short) 20);  // 清醒
        buf.put((byte) 0);
        for (final int[] phase : phases) {
            buf.putInt(phase[0]);
            buf.put((byte) phase[1]);
        }
        final ByteBuffer out = ByteBuffer.allocate(buf.position() + 4).order(ByteOrder.LITTLE_ENDIAN);
        out.put(buf.array(), 0, buf.position());
        out.putInt(0xdeadbeef); // 校验，解析器不读
        return out.array();
    }

    @Test
    public void decodesDurationsAndStages() {
        final RecordingSink sink = new RecordingSink();
        final byte[] bytes = file(BED, WAKE, 420,
                new int[] {(int) BED, 3}, new int[] {(int) BED + 1500, 2}, new int[] {(int) BED + 4000, 4});

        assertTrue(new SleepStagesParser().parse(sink, fileId(2), bytes));

        final XiaomiSleepTimeSample sample = sink.sleeps.get(0);
        assertEquals(BED * 1000L, sample.getTimestamp());
        assertEquals(WAKE * 1000L, sample.getWakeupTime());
        assertFalse(sample.getIsAwake());
        assertEquals(420, sample.getTotalDuration());
        assertEquals(110, sample.getDeepSleepDuration());
        assertEquals(200, sample.getLightSleepDuration());
        assertEquals(90, sample.getRemSleepDuration());
        assertEquals(20, sample.getAwakeDuration());
        assertNull(sample.getIntoBedTime());

        assertEquals(3, sink.stages.size());
        assertEquals(BED * 1000L, sink.stages.get(0).getTimestamp());
        assertEquals(3, sink.stages.get(0).getStage());
        assertEquals((BED + 1500) * 1000L, sink.stages.get(1).getTimestamp());
        assertEquals(2, sink.stages.get(1).getStage());
        assertEquals(4, sink.stages.get(2).getStage());
    }

    @Test
    public void sleepWithoutTimesIsIgnored() {
        final RecordingSink sink = new RecordingSink();
        // 躺下时间、醒来时间和时长都是 0：手环没记到东西
        assertTrue(new SleepStagesParser().parse(sink, fileId(2), file(0, 0, 0)));
        assertTrue(sink.sleeps.isEmpty());
        assertTrue(sink.stages.isEmpty());
    }

    @Test
    public void unknownVersionIsRejected() {
        final RecordingSink sink = new RecordingSink();
        assertFalse(new SleepStagesParser().parse(sink, fileId(3), file(BED, WAKE, 420)));
        assertTrue(sink.sleeps.isEmpty());
    }

    /** 入口按文件编号选对了解析器。 */
    @Test
    public void entryHandsTheFileToThisParser() {
        final RecordingSink sink = new RecordingSink();
        final XiaomiActivityFileId id = fileId(2);
        assertTrue(XiaomiActivityParser.create(id).parse(sink, id, file(BED, WAKE, 420)));
        assertEquals(1, sink.sleeps.size());
    }

    /** 同一次睡眠在手环上会分几次上报，醒得早的那份不覆盖已有的，分期也一并不存。 */
    @Test
    public void anExistingLaterSleepIsKeptAndItsStagesToo() {
        final RecordingSink sink = new RecordingSink();
        final XiaomiSleepTimeSample earlier = new XiaomiSleepTimeSample();
        earlier.setTimestamp(BED * 1000L);
        earlier.setWakeupTime((WAKE + 600) * 1000L);
        assertTrue(sink.addSleepTimeSample(earlier));

        assertTrue(new SleepStagesParser().parse(sink, fileId(2), file(BED, WAKE, 420, new int[] {(int) BED, 3})));

        assertEquals(1, sink.sleeps.size());
        assertEquals((WAKE + 600) * 1000L, sink.sleeps.get(0).getWakeupTime());
        assertTrue(sink.stages.isEmpty());
    }
}
