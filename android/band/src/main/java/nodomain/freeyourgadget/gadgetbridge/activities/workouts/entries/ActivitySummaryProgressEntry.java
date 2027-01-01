// 本文件摘自 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge）的
// app/src/main/java/nodomain/freeyourgadget/gadgetbridge/activities/workouts/entries/ActivitySummaryProgressEntry.java，标签 2026.11.1。
// 上游这个文件没有版权头。
// 由獭獭 App 于 2026-12-26 修改：只保留数值、单位、进度、颜色四个数据，
// 去掉在界面上画进度条的方法；上游继承的 ActivitySummarySimpleEntry 换成了同名的精简版；
// 新增一个同时带分组和颜色的构造函数，供从 JSON 还原时使用。
package nodomain.freeyourgadget.gadgetbridge.activities.workouts.entries;

/** 带完成进度的一项数据，比如心率区间的时长和占比。 */
public class ActivitySummaryProgressEntry extends ActivitySummarySimpleEntry {
    private final int progress;
    private int color;

    public ActivitySummaryProgressEntry(final Object value, final String unit, final int progress) {
        this(null, value, unit, progress);
    }

    public ActivitySummaryProgressEntry(final String group, final Object value, final String unit, final int progress) {
        this(group, value, unit, progress, 0);
    }

    public ActivitySummaryProgressEntry(final Object value, final String unit, final int progress, final int color) {
        this(null, value, unit, progress, color);
    }

    public ActivitySummaryProgressEntry(final String group, final Object value, final String unit, final int progress, final int color) {
        super(group, value, unit);
        this.progress = progress;
        this.color = color;
    }

    public int getProgress() {
        return progress;
    }

    public int getColor() {
        return color;
    }
}
