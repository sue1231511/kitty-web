// 獭獭 App 于 2026-12-27 手写的数据类，对应 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge，
// 主干 2026-12-27）里由 greenDAO 在构建时生成的 entities/XiaomiActivitySample；上游源码树里没有那个文件，所以这里没有
// 它的版权头。字段和访问方法的名字照搬每分钟明细的解析器（DailyDetailsParser）写到的那几个，搬来的解析器可以原样使用。
// 和上游实体有两处不同：没写的项是 null（上游是原始类型，没写也是 0，分不清“没测”和“测出来是 0”）；时间戳是毫秒。
package nodomain.freeyourgadget.gadgetbridge.entities;

/** 某一分钟里的活动记录：步数、距离、活动消耗、心率、能量、血氧、压力。没测到的项是 null。 */
public class XiaomiActivitySample {
    /** 解析器用这个值表示“这一项没有”，和上游 model/ActivitySample 里的同名常量一样。 */
    public static final int NOT_MEASURED = -1;

    /** 这一分钟的开始时间，毫秒。 */
    private long timestamp;
    private Integer steps;
    private Integer distanceCm;
    private Integer activeCalories;
    private Integer heartRate;
    private Integer energy;
    private Integer spo2;
    private Integer stress;

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(final long timestamp) {
        this.timestamp = timestamp;
    }

    public Integer getSteps() {
        return steps;
    }

    public void setSteps(final Integer steps) {
        this.steps = steps;
    }

    public Integer getDistanceCm() {
        return distanceCm;
    }

    public void setDistanceCm(final Integer distanceCm) {
        this.distanceCm = distanceCm;
    }

    public Integer getActiveCalories() {
        return activeCalories;
    }

    public void setActiveCalories(final Integer activeCalories) {
        this.activeCalories = activeCalories;
    }

    public Integer getHeartRate() {
        return heartRate;
    }

    public void setHeartRate(final Integer heartRate) {
        this.heartRate = heartRate;
    }

    public Integer getEnergy() {
        return energy;
    }

    public void setEnergy(final Integer energy) {
        this.energy = energy;
    }

    public Integer getSpo2() {
        return spo2;
    }

    public void setSpo2(final Integer spo2) {
        this.spo2 = spo2;
    }

    public Integer getStress() {
        return stress;
    }

    public void setStress(final Integer stress) {
        this.stress = stress;
    }
}
