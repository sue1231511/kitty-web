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
// app/src/main/java/nodomain/freeyourgadget/gadgetbridge/activities/workouts/entries/ActivitySummarySimpleEntry.java，标签 2026.11.1。
// 由獭獭 App 于 2026-12-26 修改：只保留分组、数值、单位三个数据和它们的访问方法，
// 去掉在界面上排版显示的方法，也不再继承只服务于界面的基类 ActivitySummaryEntry。
package nodomain.freeyourgadget.gadgetbridge.activities.workouts.entries;

/** 运动摘要里的一项数据。 */
public class ActivitySummarySimpleEntry {
    private final String group;
    private final Object value;
    private final String unit;

    public ActivitySummarySimpleEntry(final String group, final Object value, final String unit) {
        this.group = group;
        this.value = value;
        this.unit = unit;
    }

    public String getGroup() {
        return group;
    }

    public Object getValue() {
        return value;
    }

    public String getUnit() {
        return unit;
    }
}
