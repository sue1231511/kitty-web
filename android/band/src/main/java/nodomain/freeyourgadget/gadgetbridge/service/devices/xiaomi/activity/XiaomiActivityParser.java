/*  Copyright (C) 2023-2024 José Rebelo

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
// 本文件摘自 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge）的 app/src/main/java/nodomain/freeyourgadget/gadgetbridge/service/devices/xiaomi/activity/XiaomiActivityParser.java，标签 2026.11.1。
// 由獭獭 App 修改：
// parse 的参数由数据库会话等换成 XiaomiActivitySink（2026-12-26）；
// 按开始时间查找已有运动摘要的数据库方法没有搬；
// 运动明细、GPS 轨迹两种文件的分支去掉，这些文件返回 null 表示不解析。
// 2026-12-26 去掉过每分钟明细的分支，2026-12-27 按上游补了回来。
// create、validData、fixAndWrap 原样保留。
// 上面列出的改动之外，保留下来的内容都是上游原文。
package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import nodomain.freeyourgadget.gadgetbridge.service.btle.BLETypeConversions;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.DailyDetailsParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.DailySummaryParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.ManualSamplesParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.SleepDetailsParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.SleepStagesParser;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.WorkoutSummaryParser;
import nodomain.freeyourgadget.gadgetbridge.util.CheckSums;

/** 小米活动文件解析器的入口。 */
public abstract class XiaomiActivityParser {
    private static final Logger LOG = LoggerFactory.getLogger(XiaomiActivityParser.class);

    public abstract boolean parse(final XiaomiActivitySink sink, final XiaomiActivityFileId fileId, final byte[] bytes);

    public static XiaomiActivityParser create(final XiaomiActivityFileId fileId) {
        switch (fileId.getType()) {
            case ACTIVITY:
                return createForActivity(fileId);
            case SPORTS:
                return createForSports(fileId);
        }

        LOG.warn("Unknown file type for {}", fileId);
        return null;
    }

    private static XiaomiActivityParser createForActivity(final XiaomiActivityFileId fileId) {
        assert fileId.getType() == XiaomiActivityFileId.Type.ACTIVITY;

        switch (fileId.getSubtype()) {
            case ACTIVITY_DAILY:
                // 每分钟的明细和每天的汇总各有一个解析器
                if (fileId.getDetailType() == XiaomiActivityFileId.DetailType.DETAILS) {
                    return new DailyDetailsParser();
                }
                if (fileId.getDetailType() == XiaomiActivityFileId.DetailType.SUMMARY) {
                    return new DailySummaryParser();
                }

                break;
            case ACTIVITY_SLEEP_STAGES:
                if (fileId.getDetailType() == XiaomiActivityFileId.DetailType.DETAILS) {
                    return new SleepStagesParser();
                }

                break;
            case ACTIVITY_MANUAL_SAMPLES:
                if (fileId.getDetailType() == XiaomiActivityFileId.DetailType.DETAILS) {
                    return new ManualSamplesParser();
                }

                break;
            case ACTIVITY_SLEEP:
                return new SleepDetailsParser();
        }

        return null;
    }

    private static XiaomiActivityParser createForSports(final XiaomiActivityFileId fileId) {
        assert fileId.getType() == XiaomiActivityFileId.Type.SPORTS;

        return switch (fileId.getDetailType()) {
            case SUMMARY -> new WorkoutSummaryParser();
            // 运动明细和 GPS 轨迹第一期不做
            default -> null;
        };

    }

    public static boolean validData(final byte[] header, final int i) {
        return (header[i / 8] & (1 << (7 - (i % 8)))) != 0;
    }

    /**
     * If the CRC32 is not valid, we're missing 1 header padding byte due to a previous bug.
     * This previous version also did not include the CRC at the end.
     * More info: <a href="https://codeberg.org/Freeyourgadget/Gadgetbridge/issues/3916">#3916</a>
     */
    public static ByteBuffer fixAndWrap(final byte[] data) {
        final int arrCrc32 = CheckSums.getCRC32(data, 0, data.length - 4);
        final int expectedCrc32 = BLETypeConversions.toUint32(data, data.length - 4);

        if (arrCrc32 == expectedCrc32) {
            return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        }

        LOG.warn("Invalid CRC found, fixing and wrapping");

        // Unfortunately in this case we can't distinguish a corrupted file from one where we accidentally discarded the
        // crc. We assume the latter, since we check the crc before writing it to storage. We then reconstruct the file
        // by adding the missing padding byte + append a newly computed crc
        final ByteBuffer buf = ByteBuffer.allocate(data.length + 1 + 4).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(data, 0, 7); // fileId
        buf.put((byte) 0); // missing padding byte
        buf.put(data, 7, data.length - 7);

        final int newCrc32 = CheckSums.getCRC32(buf.array(), 0, buf.limit() - 4);
        buf.putInt(newCrc32);
        buf.flip();

        return buf;
    }
}
