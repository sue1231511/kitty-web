package nodomain.freeyourgadget.gadgetbridge.model;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import nodomain.freeyourgadget.gadgetbridge.activities.workouts.entries.ActivitySummaryProgressEntry;
import nodomain.freeyourgadget.gadgetbridge.activities.workouts.entries.ActivitySummarySimpleEntry;

/** 运动摘要的各项数据：加入的规则，以及存成 JSON 再读回来是否一样。 */
public class ActivitySummaryDataTest {
    @Test
    public void zeroValuesAreDroppedUnlessForced() {
        final ActivitySummaryData data = new ActivitySummaryData();
        assertFalse(data.add(ActivitySummaryEntries.ACTIVE_SECONDS, 0, ActivitySummaryEntries.UNIT_SECONDS));
        assertTrue(data.add(ActivitySummaryEntries.ACTIVE_SECONDS, 0, ActivitySummaryEntries.UNIT_SECONDS, true));
        assertTrue(data.add(ActivitySummaryEntries.HR_AVG, 120, ActivitySummaryEntries.UNIT_BPM));
        assertFalse(data.add(ActivitySummaryEntries.DISTANCE_METERS, Double.NaN, ActivitySummaryEntries.UNIT_METERS));
        assertFalse(data.add(ActivitySummaryEntries.DISTANCE_METERS, (Number) null, ActivitySummaryEntries.UNIT_METERS));

        assertEquals(120.0, data.getNumber(ActivitySummaryEntries.HR_AVG, -1.0));
        assertEquals(0.0, data.getNumber(ActivitySummaryEntries.ACTIVE_SECONDS, -1.0));
        // 不是数字的项和没有的项都给默认值
        assertEquals(-1.0, data.getNumber(ActivitySummaryEntries.DISTANCE_METERS, -1.0));
    }

    @Test
    public void fallsBackToTheSecondValueAndKeepsInsertionOrder() {
        final ActivitySummaryData data = new ActivitySummaryData();
        assertTrue(data.add(ActivitySummaryEntries.STEPS, ActivitySummaryEntries.UNIT_STEPS, null, 5300));
        assertTrue(data.add("first", 1, "unit"));
        assertTrue(data.add("second", 2, "unit"));

        assertEquals(5300.0, data.getNumber(ActivitySummaryEntries.STEPS, 0.0));
        // 按加入的先后排列
        assertEquals("[steps, first, second]", data.getKeys().toString());
    }

    @Test
    public void textValuesAndFlags() {
        final ActivitySummaryData data = new ActivitySummaryData();
        assertFalse(data.add("blank", "   "));
        assertFalse(data.add("", "value"));
        assertTrue(data.add(ActivitySummaryEntries.SWIM_STYLE, "freestyle"));
        assertTrue(data.has(ActivitySummaryEntries.SWIM_STYLE));
        assertEquals("freestyle", data.get(ActivitySummaryEntries.SWIM_STYLE).getValue());
        assertEquals(ActivitySummaryEntries.UNIT_STRING, data.get(ActivitySummaryEntries.SWIM_STYLE).getUnit());

        data.setHasGps(true);
        assertTrue(data.hasGps());
        data.setHasGps(false);
        assertFalse(data.hasGps());
    }

    @Test
    public void jsonRoundTripKeepsSimpleAndProgressEntries() throws Exception {
        final ActivitySummaryData data = new ActivitySummaryData();
        data.add(ActivitySummaryEntries.ACTIVE_SECONDS, 1800, ActivitySummaryEntries.UNIT_SECONDS);
        data.add(ActivitySummaryEntries.TRAINING_EFFECT_AEROBIC, 2.5f, ActivitySummaryEntries.UNIT_NONE);
        data.add(ActivitySummaryEntries.SWIM_STYLE, "medley");
        data.add(ActivitySummaryEntries.HR_ZONE_AEROBIC,
                new ActivitySummaryProgressEntry(600, ActivitySummaryEntries.UNIT_SECONDS, 33, 0));
        data.setHasGps(false);

        final String json = data.toJson();
        final ActivitySummaryData back = ActivitySummaryData.fromJson(json);

        // JSON 里各项的结构与上游相同：简单项只有数值和单位，带进度的另有类型、进度和颜色
        final org.json.JSONObject raw = new org.json.JSONObject(json);
        final org.json.JSONObject simple = raw.getJSONObject(ActivitySummaryEntries.ACTIVE_SECONDS);
        assertEquals(1800, simple.getInt("value"));
        assertEquals(ActivitySummaryEntries.UNIT_SECONDS, simple.getString("unit"));
        assertFalse(simple.has("type"));
        assertFalse(simple.has("progress"));
        final org.json.JSONObject progress = raw.getJSONObject(ActivitySummaryEntries.HR_ZONE_AEROBIC);
        assertEquals("progress", progress.getString("type"));
        assertEquals(33, progress.getInt("progress"));
        assertEquals(0, progress.getInt("color"));
        assertEquals(600, progress.getInt("value"));

        assertEquals(1800.0, back.getNumber(ActivitySummaryEntries.ACTIVE_SECONDS, 0.0));
        assertEquals(2.5, back.getNumber(ActivitySummaryEntries.TRAINING_EFFECT_AEROBIC, 0.0).doubleValue(), 1e-6);
        assertEquals("medley", back.get(ActivitySummaryEntries.SWIM_STYLE).getValue());

        final ActivitySummarySimpleEntry zone = back.get(ActivitySummaryEntries.HR_ZONE_AEROBIC);
        assertTrue(zone instanceof ActivitySummaryProgressEntry);
        assertEquals(600, ((Number) zone.getValue()).intValue());
        assertEquals(33, ((ActivitySummaryProgressEntry) zone).getProgress());
        assertEquals(ActivitySummaryEntries.UNIT_SECONDS, zone.getUnit());
        assertFalse(back.hasGps());
        assertEquals(data.getKeys(), back.getKeys());
    }

    @Test
    public void blankJsonGivesAnEmptySet() {
        final ActivitySummaryData data = ActivitySummaryData.fromJson("  ");
        assertTrue(data.getKeys().isEmpty());
        assertNull(data.get(ActivitySummaryEntries.STEPS));
    }

    @Test(expected = IllegalArgumentException.class)
    public void brokenJsonIsRejected() {
        ActivitySummaryData.fromJson("not json");
    }
}