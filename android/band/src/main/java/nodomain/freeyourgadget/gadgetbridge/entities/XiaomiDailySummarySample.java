// 獭獭 App 于 2026-12-26 手写的数据类，对应 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge，
// 标签 2026.11.1）里由 greenDAO 在构建时生成的 entities/XiaomiDailySummarySample；上游源码树里没有那个文件，所以这里没有它的版权头。
// 字段和访问方法的名字照搬解析器用到的那些，搬来的解析器可以原样使用。
package nodomain.freeyourgadget.gadgetbridge.entities;

/** 一天的汇总。数值字段为空表示手环那一格没有上报。 */
public class XiaomiDailySummarySample {
    /** 这一天的起始时间，毫秒。 */
    private Long timestamp;
    /** 时区，15 分钟为一块。 */
    private Integer timezone;
    private Integer steps;
    private Integer activeCalories;
    private Integer hrResting;
    private Integer hrMax;
    private Integer hrMaxTs;
    private Integer hrMin;
    private Integer hrMinTs;
    private Integer hrAvg;
    private Integer stressAvg;
    private Integer stressMax;
    private Integer stressMin;
    /** 24 小时站立图，每一位是一小时。 */
    private Integer standing;
    private Integer calories;
    private Integer recoveryHours;
    private Integer spo2Max;
    private Integer spo2MaxTs;
    private Integer spo2Min;
    private Integer spo2MinTs;
    private Integer spo2Avg;
    private Integer trainingLoadDay;
    private Integer trainingLoadWeek;
    private Integer trainingLoadLevel;
    private Integer vitalityIncreaseLight;
    private Integer vitalityIncreaseModerate;
    private Integer vitalityIncreaseHigh;
    private Integer vitalityCurrent;

    public Long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(final Long timestamp) {
        this.timestamp = timestamp;
    }

    public Integer getTimezone() {
        return timezone;
    }

    public void setTimezone(final Integer timezone) {
        this.timezone = timezone;
    }

    public Integer getSteps() {
        return steps;
    }

    public void setSteps(final Integer steps) {
        this.steps = steps;
    }

    public Integer getActiveCalories() {
        return activeCalories;
    }

    public void setActiveCalories(final Integer activeCalories) {
        this.activeCalories = activeCalories;
    }

    public Integer getHrResting() {
        return hrResting;
    }

    public void setHrResting(final Integer hrResting) {
        this.hrResting = hrResting;
    }

    public Integer getHrMax() {
        return hrMax;
    }

    public void setHrMax(final Integer hrMax) {
        this.hrMax = hrMax;
    }

    public Integer getHrMaxTs() {
        return hrMaxTs;
    }

    public void setHrMaxTs(final Integer hrMaxTs) {
        this.hrMaxTs = hrMaxTs;
    }

    public Integer getHrMin() {
        return hrMin;
    }

    public void setHrMin(final Integer hrMin) {
        this.hrMin = hrMin;
    }

    public Integer getHrMinTs() {
        return hrMinTs;
    }

    public void setHrMinTs(final Integer hrMinTs) {
        this.hrMinTs = hrMinTs;
    }

    public Integer getHrAvg() {
        return hrAvg;
    }

    public void setHrAvg(final Integer hrAvg) {
        this.hrAvg = hrAvg;
    }

    public Integer getStressAvg() {
        return stressAvg;
    }

    public void setStressAvg(final Integer stressAvg) {
        this.stressAvg = stressAvg;
    }

    public Integer getStressMax() {
        return stressMax;
    }

    public void setStressMax(final Integer stressMax) {
        this.stressMax = stressMax;
    }

    public Integer getStressMin() {
        return stressMin;
    }

    public void setStressMin(final Integer stressMin) {
        this.stressMin = stressMin;
    }

    public Integer getStanding() {
        return standing;
    }

    public void setStanding(final Integer standing) {
        this.standing = standing;
    }

    public Integer getCalories() {
        return calories;
    }

    public void setCalories(final Integer calories) {
        this.calories = calories;
    }

    public Integer getRecoveryHours() {
        return recoveryHours;
    }

    public void setRecoveryHours(final Integer recoveryHours) {
        this.recoveryHours = recoveryHours;
    }

    public Integer getSpo2Max() {
        return spo2Max;
    }

    public void setSpo2Max(final Integer spo2Max) {
        this.spo2Max = spo2Max;
    }

    public Integer getSpo2MaxTs() {
        return spo2MaxTs;
    }

    public void setSpo2MaxTs(final Integer spo2MaxTs) {
        this.spo2MaxTs = spo2MaxTs;
    }

    public Integer getSpo2Min() {
        return spo2Min;
    }

    public void setSpo2Min(final Integer spo2Min) {
        this.spo2Min = spo2Min;
    }

    public Integer getSpo2MinTs() {
        return spo2MinTs;
    }

    public void setSpo2MinTs(final Integer spo2MinTs) {
        this.spo2MinTs = spo2MinTs;
    }

    public Integer getSpo2Avg() {
        return spo2Avg;
    }

    public void setSpo2Avg(final Integer spo2Avg) {
        this.spo2Avg = spo2Avg;
    }

    public Integer getTrainingLoadDay() {
        return trainingLoadDay;
    }

    public void setTrainingLoadDay(final Integer trainingLoadDay) {
        this.trainingLoadDay = trainingLoadDay;
    }

    public Integer getTrainingLoadWeek() {
        return trainingLoadWeek;
    }

    public void setTrainingLoadWeek(final Integer trainingLoadWeek) {
        this.trainingLoadWeek = trainingLoadWeek;
    }

    public Integer getTrainingLoadLevel() {
        return trainingLoadLevel;
    }

    public void setTrainingLoadLevel(final Integer trainingLoadLevel) {
        this.trainingLoadLevel = trainingLoadLevel;
    }

    public Integer getVitalityIncreaseLight() {
        return vitalityIncreaseLight;
    }

    public void setVitalityIncreaseLight(final Integer vitalityIncreaseLight) {
        this.vitalityIncreaseLight = vitalityIncreaseLight;
    }

    public Integer getVitalityIncreaseModerate() {
        return vitalityIncreaseModerate;
    }

    public void setVitalityIncreaseModerate(final Integer vitalityIncreaseModerate) {
        this.vitalityIncreaseModerate = vitalityIncreaseModerate;
    }

    public Integer getVitalityIncreaseHigh() {
        return vitalityIncreaseHigh;
    }

    public void setVitalityIncreaseHigh(final Integer vitalityIncreaseHigh) {
        this.vitalityIncreaseHigh = vitalityIncreaseHigh;
    }

    public Integer getVitalityCurrent() {
        return vitalityCurrent;
    }

    public void setVitalityCurrent(final Integer vitalityCurrent) {
        this.vitalityCurrent = vitalityCurrent;
    }
}
