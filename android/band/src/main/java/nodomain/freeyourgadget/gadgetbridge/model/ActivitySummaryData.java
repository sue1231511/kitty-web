/*  Copyright (C) 2024-2026 José Rebelo, a0z, Thomas Kuehne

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
// 本文件摘自 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge）的
// app/src/main/java/nodomain/freeyourgadget/gadgetbridge/model/ActivitySummaryData.java，标签 2026.11.1。
// 由獭獭 App 于 2026-12-26 修改：
// 去掉对 Gson 的依赖，序列化改用 org.json，输出的 JSON 结构与上游相同
// （简单项是 value、unit，带进度的是 type、value、unit、progress、color）；
// 去掉依赖活动种类“周期单位”的三个方法（搬来的解析器用不到）；
// 用到的 ActivitySummarySimpleEntry、ActivitySummaryProgressEntry 是同包外的精简版。
package nodomain.freeyourgadget.gadgetbridge.model;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import nodomain.freeyourgadget.gadgetbridge.activities.workouts.entries.ActivitySummaryProgressEntry;
import nodomain.freeyourgadget.gadgetbridge.activities.workouts.entries.ActivitySummarySimpleEntry;

/**
 * 一次运动摘要里的各项数据，按加入的先后排列。
 */
public class ActivitySummaryData {
    private static final String TYPE_PROGRESS = "progress";

    private final LinkedHashMap<String, ActivitySummarySimpleEntry> entries;

    public ActivitySummaryData() {
        this.entries = new LinkedHashMap<>();
    }

    public ActivitySummaryData(final LinkedHashMap<String, ActivitySummarySimpleEntry> entries) {
        this.entries = entries;
    }

    /// @return {@code true} if the value was actually added
    public boolean add(final String key, final Number value, final String unit) {
        return add(null, key, value, unit, false);
    }

    /// @return {@code true} if the value was actually added
    public boolean add(final String key, final String unit, final Number value, final Number valueFallback) {
        return add(key, unit, value, valueFallback, false);
    }

    /// @return {@code true} if the value was actually added
    public boolean add(final String key, final String unit, final Number value, final Number valueFallback, boolean force) {
        if (value != null) {
            return add(null, key, value, unit, force);
        } else {
            return add(null, key, valueFallback, unit, force);
        }
    }

    /// @return {@code true} if the value was actually added
    public boolean add(final String key, final Number value, final String unit, boolean forceDisplay) {
        return add(null, key, value, unit, forceDisplay);
    }

    /// @return {@code true} if the value was actually added
    public boolean add(final String group, final String key, final Number value, final String unit) {
        return add(group, key, value, unit, false);
    }

    /// @return {@code true} if the value was actually added
    public boolean add(final String group, final String key, final Number value, final String unit, boolean forceDisplay) {
        if (value == null || !Double.isFinite(value.doubleValue())) {
            return false;
        }

        if (value.doubleValue() != 0 || forceDisplay) {
            entries.put(key, new ActivitySummarySimpleEntry(group, value, unit));
            return true;
        }
        return false;
    }

    /// @return {@code true} if the value was actually added
    public boolean add(final String key, final String value) {
        return add(null, key, value);
    }

    public boolean add(final String group, final String key, final String value) {
        if (isBlank(key) || isBlank(value)) {
            return false;
        }

        entries.put(key, new ActivitySummarySimpleEntry(group, value, ActivitySummaryEntries.UNIT_STRING));
        return true;
    }

    public void add(final String key, final ActivitySummarySimpleEntry entry) {
        entries.put(key, entry);
    }

    public Set<String> getKeys() {
        return entries.keySet();
    }

    public ActivitySummarySimpleEntry get(final String key) {
        return entries.get(key);
    }

    public boolean has(final String key) {
        return entries.containsKey(key);
    }

    public Number getNumber(final String key, final Number defaultValue) {
        final ActivitySummarySimpleEntry entry = entries.get(key);
        final Object value = entry == null ? null : entry.getValue();
        if (!(value instanceof Number)) {
            return defaultValue;
        }

        return ((Number) value).doubleValue();
    }

    public boolean getBoolean(final String key, final boolean defaultValue) {
        final ActivitySummarySimpleEntry entry = entries.get(key);
        final Object value = entry == null ? null : entry.getValue();
        if (value instanceof Boolean) {
            return (boolean) value;
        }

        if (!(value instanceof String)) {
            return defaultValue;
        }

        return Boolean.parseBoolean((String) value);
    }

    public boolean hasGps() {
        return getBoolean(ActivitySummaryEntries.INTERNAL_HAS_GPS, false);
    }

    public void setHasGps(final boolean gps) {
        add(ActivitySummaryEntries.INTERNAL_HAS_GPS, String.valueOf(gps));
    }

    public static ActivitySummaryData fromJson(final String string) {
        final ActivitySummaryData data = new ActivitySummaryData();
        if (isBlank(string)) {
            return data;
        }

        try {
            final JSONObject json = new JSONObject(string);
            final Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                final String key = keys.next();
                final JSONObject entry = json.getJSONObject(key);
                final Object value = entry.opt("value");
                if (TYPE_PROGRESS.equals(entry.optString("type", null))) {
                    data.add(key, new ActivitySummaryProgressEntry(
                            entry.optString("group", null),
                            value,
                            entry.getString("unit"),
                            entry.getInt("progress"),
                            entry.optInt("color", 0)
                    ));
                } else {
                    data.add(key, new ActivitySummarySimpleEntry(entry.optString("group", null), value, entry.getString("unit")));
                }
            }
        } catch (final JSONException e) {
            throw new IllegalArgumentException("Not a valid activity summary", e);
        }

        return data;
    }

    @Override
    public String toString() {
        return toJson();
    }

    public String toJson() {
        final JSONObject json = new JSONObject();
        try {
            for (final Map.Entry<String, ActivitySummarySimpleEntry> entry : entries.entrySet()) {
                final JSONObject item = new JSONObject();
                final ActivitySummarySimpleEntry simple = entry.getValue();
                if (simple instanceof ActivitySummaryProgressEntry) {
                    final ActivitySummaryProgressEntry progress = (ActivitySummaryProgressEntry) simple;
                    item.put("type", TYPE_PROGRESS);
                    item.put("progress", progress.getProgress());
                    item.put("color", progress.getColor());
                }
                if (simple.getGroup() != null) {
                    item.put("group", simple.getGroup());
                }
                item.put("value", simple.getValue());
                item.put("unit", simple.getUnit());
                json.put(entry.getKey(), item);
            }
        } catch (final JSONException e) {
            throw new IllegalStateException("Unable to serialize activity summary", e);
        }

        return json.toString();
    }

    private static boolean isBlank(final String string) {
        return string == null || string.trim().isEmpty();
    }
}
