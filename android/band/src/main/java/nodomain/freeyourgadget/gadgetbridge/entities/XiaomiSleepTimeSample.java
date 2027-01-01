// 獭獭 App 于 2026-12-26 手写的数据类，对应 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge，
// 标签 2026.11.1）里由 greenDAO 在构建时生成的 entities/XiaomiSleepTimeSample；上游源码树里没有那个文件，所以这里没有它的版权头。
// 字段和访问方法的名字照搬解析器用到的那些，搬来的解析器可以原样使用。
package nodomain.freeyourgadget.gadgetbridge.entities;

/** 一次睡眠的时长汇总。时长单位是分钟。 */
public class XiaomiSleepTimeSample {
    /** 入睡时间，毫秒。 */
    private long timestamp;
    /** 醒来时间，毫秒。 */
    private long wakeupTime;
    private boolean isAwake;
    private int totalDuration;
    private int deepSleepDuration;
    private int lightSleepDuration;
    private int remSleepDuration;
    private int awakeDuration;
    /** 躺下的时间，毫秒；较新的文件才有。 */
    private Long intoBedTime;

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(final long timestamp) {
        this.timestamp = timestamp;
    }

    public long getWakeupTime() {
        return wakeupTime;
    }

    public void setWakeupTime(final long wakeupTime) {
        this.wakeupTime = wakeupTime;
    }

    public boolean getIsAwake() {
        return isAwake;
    }

    public void setIsAwake(final boolean awake) {
        isAwake = awake;
    }

    public int getTotalDuration() {
        return totalDuration;
    }

    public void setTotalDuration(final int totalDuration) {
        this.totalDuration = totalDuration;
    }

    public int getDeepSleepDuration() {
        return deepSleepDuration;
    }

    public void setDeepSleepDuration(final int deepSleepDuration) {
        this.deepSleepDuration = deepSleepDuration;
    }

    public int getLightSleepDuration() {
        return lightSleepDuration;
    }

    public void setLightSleepDuration(final int lightSleepDuration) {
        this.lightSleepDuration = lightSleepDuration;
    }

    public int getRemSleepDuration() {
        return remSleepDuration;
    }

    public void setRemSleepDuration(final int remSleepDuration) {
        this.remSleepDuration = remSleepDuration;
    }

    public int getAwakeDuration() {
        return awakeDuration;
    }

    public void setAwakeDuration(final int awakeDuration) {
        this.awakeDuration = awakeDuration;
    }

    public Long getIntoBedTime() {
        return intoBedTime;
    }

    public void setIntoBedTime(final Long intoBedTime) {
        this.intoBedTime = intoBedTime;
    }
}
