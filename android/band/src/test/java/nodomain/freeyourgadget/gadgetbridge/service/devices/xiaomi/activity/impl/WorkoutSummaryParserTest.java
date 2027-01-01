package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Date;

import nodomain.freeyourgadget.gadgetbridge.entities.BaseActivitySummary;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityKind;
import nodomain.freeyourgadget.gadgetbridge.model.ActivitySummaryData;
import nodomain.freeyourgadget.gadgetbridge.model.ActivitySummaryEntries;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.RecordingSink;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityParser;

/**
 * 运动摘要的合成样例。字段顺序照上游 freestyle 第 8 版的字段表填：
 * 开始、结束、活跃秒数、卡路里、平均/最高/最低心率、6 字节未知、有氧训练效果、2 字节未知、恢复时间、
 * 五个心率区间、总卡路里、4 字节未知、无氧训练效果、1 字节未知、小米运动类型、2 字节未知、
 * 时间目标、卡路里目标、运动负荷、1 字节未知、活力值、四组出拳数据、7 字节未知。
 */
public class WorkoutSummaryParserTest {
    private static final long START = 1_700_000_000L;
    private static final long END = START + 1800;

    private static XiaomiActivityFileId fileId(final int version) {
        return new XiaomiActivityFileId(new Date(START * 1000L), 0, 1, 0x08, 0x01, version);
    }

    /** 自由训练摘要，第 8 版；文件头里的版本号也是 8，因为解析器从字节里重新读文件编号。 */
    private static byte[] freestyleV8(final int workoutType) {
        return freestyle(8, workoutType);
    }

    private static byte[] freestyle(final int version, final int workoutType) {
        final ByteBuffer buf = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(fileId(version).toBytes());
        buf.put((byte) 0);
        buf.put(new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff});
        buf.putInt((int) START);
        buf.putInt((int) END);
        buf.putInt(1500);          // 活跃秒数
        buf.putShort((short) 220); // 卡路里
        buf.put((byte) 132);       // 平均心率
        buf.put((byte) 168);       // 最高心率
        buf.put((byte) 98);        // 最低心率
        buf.put(new byte[6]);
        buf.putFloat(2.5f);        // 有氧训练效果
        buf.put(new byte[2]);
        buf.putShort((short) 12);  // 恢复时间
        buf.putInt(60);            // 极限
        buf.putInt(300);           // 无氧
        buf.putInt(600);           // 有氧
        buf.putInt(400);           // 燃脂
        buf.putInt(140);           // 热身
        buf.putShort((short) 230); // 总卡路里
        buf.put(new byte[4]);
        buf.putFloat(1.5f);        // 无氧训练效果
        buf.put(new byte[1]);
        buf.putShort((short) workoutType);
        buf.put(new byte[2]);
        buf.putInt(1800);          // 时间目标
        buf.putShort((short) 300); // 卡路里目标
        buf.putShort((short) 90);  // 运动负荷
        buf.put(new byte[1]);
        buf.put((byte) 15);        // 活力值
        buf.putShort((short) 4);   // 出拳总数
        buf.putShort((short) 2);   // 完美
        buf.putShort((short) 1);   // 良好
        buf.putShort((short) 1);   // 未中
        buf.put(new byte[7]);
        return Arrays.copyOf(buf.array(), buf.position());
    }

    private static JSONObject entries(final BaseActivitySummary summary) throws Exception {
        return new JSONObject(summary.getSummaryData());
    }

    private static int number(final JSONObject data, final String key) throws Exception {
        return data.getJSONObject(key).getInt("value");
    }

    @Test
    public void decodesAFreestyleSummary() throws Exception {
        final RecordingSink sink = new RecordingSink();
        final XiaomiActivityFileId id = fileId(8);

        assertTrue(XiaomiActivityParser.create(id).parse(sink, id, freestyleV8(8)));

        final BaseActivitySummary summary = sink.workouts.get(0);
        assertEquals(1, sink.workouts.size());
        assertEquals(START * 1000L, summary.getStartTime().getTime());
        assertEquals(END * 1000L, summary.getEndTime().getTime());
        // 类型码 8 是自由训练
        assertEquals(ActivityKind.FREE_TRAINING.getCode(), summary.getActivityKind());

        final JSONObject data = entries(summary);
        assertEquals(1500, number(data, ActivitySummaryEntries.ACTIVE_SECONDS));
        assertEquals(ActivitySummaryEntries.UNIT_SECONDS, data.getJSONObject(ActivitySummaryEntries.ACTIVE_SECONDS).getString("unit"));
        assertEquals(220, number(data, ActivitySummaryEntries.CALORIES_BURNT));
        assertEquals(132, number(data, ActivitySummaryEntries.HR_AVG));
        assertEquals(168, number(data, ActivitySummaryEntries.HR_MAX));
        assertEquals(98, number(data, ActivitySummaryEntries.HR_MIN));
        assertEquals(90, number(data, ActivitySummaryEntries.WORKOUT_LOAD));
        assertEquals(15, number(data, ActivitySummaryEntries.VITALITY_GAIN));
        // 有氧区间 600 秒，占五个区间总和 1500 秒的 40%
        assertEquals(600, number(data, ActivitySummaryEntries.HR_ZONE_AEROBIC));
        assertEquals(40, data.getJSONObject(ActivitySummaryEntries.HR_ZONE_AEROBIC).getInt("progress"));
        // 目标完成度是顺手算出来的：活跃 1500 秒，目标 1800 秒
        assertEquals(83, Math.round(data.getJSONObject(ActivitySummaryEntries.TIME_GOAL_PERCENT).getDouble("value")));
        // 没有轨迹文件，所以标记为没有 GPS
        assertEquals("false", data.getJSONObject(ActivitySummaryEntries.INTERNAL_HAS_GPS).getString("value"));
    }

    @Test
    public void workoutTypeInTheRecordDecidesTheKindOfActivity() throws Exception {
        final RecordingSink sink = new RecordingSink();
        final XiaomiActivityFileId id = fileId(8);

        // 类型码 1 是户外跑步；文件的子类型是自由训练，但记录里的类型码说了算
        assertTrue(XiaomiActivityParser.create(id).parse(sink, id, freestyleV8(1)));
        assertEquals(ActivityKind.OUTDOOR_RUNNING.getCode(), sink.workouts.get(0).getActivityKind());
        // 认识的类型码只用来定种类，不留在数据里
        assertFalse(entries(sink.workouts.get(0)).has(XiaomiSimpleActivityParser.XIAOMI_WORKOUT_TYPE));
    }

    @Test
    public void unknownWorkoutTypeIsKeptAsAField() throws Exception {
        final RecordingSink sink = new RecordingSink();
        final XiaomiActivityFileId id = fileId(8);

        assertTrue(XiaomiActivityParser.create(id).parse(sink, id, freestyleV8(9999)));

        final BaseActivitySummary summary = sink.workouts.get(0);
        assertEquals(ActivityKind.UNKNOWN.getCode(), summary.getActivityKind());
        assertEquals(9999, number(entries(summary), XiaomiSimpleActivityParser.XIAOMI_WORKOUT_TYPE));
    }

    @Test
    public void aFileThatCannotBeReadIsStillHandedOver() {
        final RecordingSink sink = new RecordingSink();
        final XiaomiActivityFileId id = fileId(8);
        // 只有文件编号和填充，字段一个都没有
        final byte[] bytes = new byte[8];
        System.arraycopy(id.toBytes(), 0, bytes, 0, 7);

        assertFalse(new WorkoutSummaryParser().parse(sink, id, bytes));

        // 解析失败的摘要照样交出去，但时间和种类是开头的占位值
        final BaseActivitySummary summary = sink.workouts.get(0);
        assertEquals(1, sink.workouts.size());
        assertEquals(START * 1000L, summary.getEndTime().getTime());
        assertEquals(ActivityKind.UNKNOWN.getCode(), summary.getActivityKind());
        assertNull(summary.getSummaryData());
    }

    /** 这个版本还没有对应的字段表：不解析，但种类和开始时间来自文件的子类型。 */
    @Test
    public void aVersionWithoutAFieldTableIsNotParsed() {
        final RecordingSink sink = new RecordingSink();
        final XiaomiActivityFileId id = fileId(1);

        assertTrue(XiaomiActivityParser.create(id).parse(sink, id, freestyle(1, 8)));

        final BaseActivitySummary summary = sink.workouts.get(0);
        assertEquals(ActivityKind.EXERCISE.getCode(), summary.getActivityKind());
        assertEquals(START * 1000L, summary.getEndTime().getTime());
        assertNull(summary.getSummaryData());
    }

    @Test
    public void summaryDataSurvivesBeingReadBack() throws Exception {
        final RecordingSink sink = new RecordingSink();
        final XiaomiActivityFileId id = fileId(8);
        assertTrue(XiaomiActivityParser.create(id).parse(sink, id, freestyleV8(8)));

        final ActivitySummaryData data = ActivitySummaryData.fromJson(sink.workouts.get(0).getSummaryData());
        assertEquals(1500.0, data.getNumber(ActivitySummaryEntries.ACTIVE_SECONDS, 0.0));
        assertEquals(2.5, data.getNumber(ActivitySummaryEntries.TRAINING_EFFECT_AEROBIC, 0.0).doubleValue(), 1e-6);
        assertEquals(ActivitySummaryEntries.UNIT_KCAL, data.get(ActivitySummaryEntries.CALORIES_BURNT).getUnit());
        assertEquals(ActivitySummaryEntries.UNIT_BPM, data.get(ActivitySummaryEntries.HR_AVG).getUnit());
        assertFalse(data.hasGps());
    }
}
