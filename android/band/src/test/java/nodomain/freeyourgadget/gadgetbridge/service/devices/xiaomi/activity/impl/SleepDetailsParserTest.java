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

/**
 * 睡眠明细文件的合成样例（第 5 版）。布局照上游解析器读的顺序拼：
 * 文件编号、填充、2 字节有效位图、是否已醒、入睡、醒来、睡眠评分、13 字节元数据、
 * 心率块、血氧块，然后是一串带固定包头的数据包。
 */
public class SleepDetailsParserTest {
    private static final long BED = 1_700_000_000L;
    private static final long WAKE = BED + 7 * 3600;
    private static final long INTO_BED = BED - 1800;
    private static final long PACKET_TIME = BED + 600;

    // 有效位图从高位数：第 3 位睡眠评分、第 9 位心率、第 10 位血氧、第 11 位鼾声
    private static final byte[] HEADER = {0x10, 0x60};

    private static XiaomiActivityFileId fileId(final int version) {
        return new XiaomiActivityFileId(new Date(BED * 1000L), 0, 0, 0x08, 0, version);
    }

    /** 按固定格式写一个数据包：4 字节同步字、头长 17、8 字节时间戳、1 字节奇偶、类型、2 字节长度（高字节在前）。 */
    private static void packet(final ByteBuffer buf, final long timestamp, final int type, final byte[] data) {
        buf.putInt(0xfffcfafb);
        buf.put((byte) 17);
        buf.putLong(timestamp);
        buf.put((byte) 3);
        buf.put((byte) type);
        buf.put((byte) (data.length >>> 8));
        buf.put((byte) data.length);
        buf.put(data);
    }

    private static byte[] summaryPacket(final long seconds, final int sleep, final int wake, final int light, final int rem, final int deep) {
        final ByteBuffer data = ByteBuffer.allocate(13); // 包内数据是大端
        data.put((byte) 0x12);
        data.putShort((short) sleep);
        data.putShort((short) wake);
        data.putShort((short) light);
        data.putShort((short) rem);
        data.putShort((short) deep);
        data.put((byte) 0x06);
        data.put((byte) 7);
        final ByteBuffer out = ByteBuffer.allocate(17 + 13).order(ByteOrder.LITTLE_ENDIAN);
        packet(out, seconds, 16, data.array());
        return out.array();
    }

    private static byte[] stagePacket(final long seconds, final int... stageAndMinutes) {
        final ByteBuffer data = ByteBuffer.allocate(stageAndMinutes.length); // 每项 2 字节：高 4 位阶段，低 12 位距上一项的分钟
        for (int i = 0; i < stageAndMinutes.length; i += 2) {
            data.putShort((short) ((stageAndMinutes[i] << 12) | stageAndMinutes[i + 1]));
        }
        final ByteBuffer out = ByteBuffer.allocate(17 + data.capacity()).order(ByteOrder.LITTLE_ENDIAN);
        packet(out, seconds, 17, data.array());
        return out.array();
    }

    private static byte[] heartbeatPacket(final long millis, final int... deltasOfTenMillis) {
        final byte[] data = new byte[deltasOfTenMillis.length];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) deltasOfTenMillis[i];
        }
        final ByteBuffer out = ByteBuffer.allocate(17 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        packet(out, millis, 1, data);
        return out.array();
    }

    private static byte[] breathingPacket(final long nanos, final int... rates) {
        final ByteBuffer data = ByteBuffer.allocate(rates.length * 4); // 每条 4 字节，只有第二个字节是呼吸率
        for (final int rate : rates) {
            data.put((byte) 116).put((byte) rate).put((byte) 3).put((byte) 0);
        }
        final ByteBuffer out = ByteBuffer.allocate(17 + data.capacity()).order(ByteOrder.LITTLE_ENDIAN);
        packet(out, nanos, 0xa, data.array());
        return out.array();
    }

    private static byte[] file(final byte[]... packets) {
        final ByteBuffer buf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(fileId(5).toBytes());
        buf.put((byte) 0);
        buf.put(HEADER);
        buf.put((byte) 0); // 睡眠记录已结束
        buf.putInt((int) BED);
        buf.putInt((int) WAKE);
        buf.put((byte) 77); // 睡眠评分
        buf.put(new byte[9]);
        buf.putInt((int) INTO_BED);
        buf.putInt((int) WAKE);
        // 心率块：间隔 60 秒、3 个样本、起始时间，然后 3 个字节
        buf.putShort((short) 60).putShort((short) 3).putInt((int) BED).put(new byte[] {58, 55, 61});
        // 血氧块
        buf.putShort((short) 300).putShort((short) 2).putInt((int) BED).put(new byte[] {96, 97});
        for (final byte[] bytes : packets) {
            buf.put(bytes);
        }
        final byte[] out = new byte[buf.position()];
        System.arraycopy(buf.array(), 0, out, 0, out.length);
        return out;
    }

    @Test
    public void decodesSummaryStagesHeartbeatsAndBreathing() {
        final RecordingSink sink = new RecordingSink();
        final long windowEnd = (BED + 1200) * 1000L;
        final byte[] bytes = file(
                summaryPacket(PACKET_TIME, 400, 20, 200, 90, 110),
                stagePacket(PACKET_TIME, 2, 45, 1, 30),
                heartbeatPacket(PACKET_TIME * 1000L, 80, 75, 90),
                breathingPacket(windowEnd * 1_000_000L, 15, 0, 22));

        assertTrue(new SleepDetailsParser().parse(sink, fileId(5), bytes));

        final XiaomiSleepTimeSample sample = sink.sleeps.get(0);
        assertEquals(1, sink.sleeps.size());
        assertEquals(BED * 1000L, sample.getTimestamp());
        assertEquals(WAKE * 1000L, sample.getWakeupTime());
        assertFalse(sample.getIsAwake());
        assertEquals(400, sample.getTotalDuration());
        assertEquals(110, sample.getDeepSleepDuration());
        assertEquals(200, sample.getLightSleepDuration());
        assertEquals(90, sample.getRemSleepDuration());
        assertEquals(20, sample.getAwakeDuration());
        assertEquals(INTO_BED * 1000L, (long) sample.getIntoBedTime());

        // 阶段值照上游换算：原始 2 是深睡，原始 1 是浅睡；第二项的时间加上它距上一项的分钟
        assertEquals(2, sink.stages.size());
        assertEquals(PACKET_TIME * 1000L, sink.stages.get(0).getTimestamp());
        assertEquals(2, sink.stages.get(0).getStage());
        assertEquals((PACKET_TIME + 45 * 60) * 1000L, sink.stages.get(1).getTimestamp());
        assertEquals(3, sink.stages.get(1).getStage());

        // 第一个心跳在包的时间戳上，之后每个间隔 10 毫秒为单位往后推
        assertEquals(4, sink.pulses.size());
        assertEquals(PACKET_TIME * 1000L, sink.pulses.get(0).getTimestamp());
        assertEquals(PACKET_TIME * 1000L + 800, sink.pulses.get(1).getTimestamp());
        assertEquals(PACKET_TIME * 1000L + 1550, sink.pulses.get(2).getTimestamp());
        assertEquals(PACKET_TIME * 1000L + 2450, sink.pulses.get(3).getTimestamp());

        // 呼吸率包覆盖截至包时间戳的 10 分钟，三条记录均匀分布；0 不在 1 到 40 之间，丢掉
        assertEquals(2, sink.breathing.size());
        assertEquals(windowEnd - 450_000, sink.breathing.get(0).getTimestamp());
        assertEquals(15, sink.breathing.get(0).getRespiratoryRate());
        assertEquals(windowEnd - 150_000, sink.breathing.get(1).getTimestamp());
        assertEquals(22, sink.breathing.get(1).getRespiratoryRate());
    }

    @Test
    public void unfinishedFlagSurvivesLaterSummaries() {
        final RecordingSink sink = new RecordingSink();
        final byte[] bytes = file(summaryPacket(PACKET_TIME, 100, 0, 50, 20, 30),
                summaryPacket(PACKET_TIME + 600, 110, 0, 60, 20, 30));
        bytes[8 + HEADER.length] = 1;
        assertTrue(new SleepDetailsParser().parse(sink, fileId(5), bytes));
        assertEquals(2, sink.sleeps.size());
        assertTrue(sink.sleeps.get(1).getIsAwake());
    }

    @Test
    public void withoutASummaryPacketTheBasicSampleIsKept() {
        final RecordingSink sink = new RecordingSink();
        assertTrue(new SleepDetailsParser().parse(sink, fileId(5), file(stagePacket(PACKET_TIME, 1, 5))));

        final XiaomiSleepTimeSample sample = sink.sleeps.get(0);
        assertEquals(1, sink.sleeps.size());
        assertEquals(BED * 1000L, sample.getTimestamp());
        assertEquals(WAKE * 1000L, sample.getWakeupTime());
        assertEquals(0, sample.getTotalDuration());
        assertEquals(1, sink.stages.size());
    }

    /** 后面的包读不完整时不丢已经读出来的：心跳照存，分期不存，并报告失败。 */
    @Test
    public void aTruncatedPacketKeepsWhatWasReadAndReportsFailure() {
        final RecordingSink sink = new RecordingSink();
        // 这个包声称有 100 字节数据，实际只有 3 字节
        final byte[] truncated = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0xfffcfafb).put((byte) 17).putLong(PACKET_TIME).put((byte) 3).put((byte) 17)
                .put((byte) 0).put((byte) 100).put(new byte[] {1, 2, 3}).array();

        assertFalse(new SleepDetailsParser().parse(sink, fileId(5), file(heartbeatPacket(PACKET_TIME * 1000L, 80), truncated)));

        assertEquals(1, sink.sleeps.size());
        assertEquals(0, sink.sleeps.get(0).getTotalDuration());
        assertTrue(sink.stages.isEmpty());
        assertEquals(2, sink.pulses.size());
    }

    @Test
    public void unknownVersionIsRejected() {
        final RecordingSink sink = new RecordingSink();
        assertFalse(new SleepDetailsParser().parse(sink, fileId(9), file()));
        assertTrue(sink.sleeps.isEmpty());
    }

    /** 这里和睡眠分期文件不同：已有更晚的一次睡眠时，这次的时间不存，但分期照存。 */
    @Test
    public void anExistingLaterSleepIsKeptButNewStagesAreAdded() {
        final RecordingSink sink = new RecordingSink();
        final XiaomiSleepTimeSample earlier = new XiaomiSleepTimeSample();
        earlier.setTimestamp(BED * 1000L);
        earlier.setWakeupTime((WAKE + 600) * 1000L);
        assertTrue(sink.addSleepTimeSample(earlier));

        assertTrue(new SleepDetailsParser().parse(sink, fileId(5), file(
                summaryPacket(PACKET_TIME, 400, 20, 200, 90, 110), stagePacket(PACKET_TIME, 2, 45))));

        assertEquals(1, sink.sleeps.size());
        assertEquals((WAKE + 600) * 1000L, sink.sleeps.get(0).getWakeupTime());
        assertEquals(0, sink.sleeps.get(0).getTotalDuration());
        assertEquals(1, sink.stages.size());
    }

    /** 第 1 版没有睡眠评分和躺下时间。 */
    @Test
    public void versionOneHasNoScoreAndNoTimeIntoBed() {
        final RecordingSink sink = new RecordingSink();
        final ByteBuffer buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new XiaomiActivityFileId(new Date(BED * 1000L), 0, 0, 0x08, 0, 1).toBytes());
        buf.put((byte) 0);
        buf.put((byte) 0x00); // 1 字节有效位图：心率、血氧都没有
        buf.put((byte) 1); // 已醒
        buf.putInt((int) BED);
        buf.putInt((int) WAKE);
        final byte[] bytes = new byte[buf.position()];
        System.arraycopy(buf.array(), 0, bytes, 0, bytes.length);

        assertTrue(new SleepDetailsParser().parse(sink, fileId(1), bytes));

        final XiaomiSleepTimeSample sample = sink.sleeps.get(0);
        assertEquals(1, sink.sleeps.size());
        assertTrue(sample.getIsAwake());
        assertNull(sample.getIntoBedTime());
    }
}
