package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity;

import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.entities.BaseActivitySummary;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericRespiratoryRateSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HeartPulseSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiActivitySample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiDailySummarySample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiManualSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepStageSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSample;

/**
 * 搬来的解析器把解出的样本交到这里。上游这些位置是往 Gadgetbridge 自己的数据库里写，
 * 这里换成接口，具体存到哪里由实现决定。
 */
public interface XiaomiActivitySink {
    /** 一天的汇总。 */
    void addDailySummary(XiaomiDailySummarySample sample);

    /**
     * 一次睡眠。上游的规则是：同一入睡时间已经存了一次醒得更晚的，就不覆盖。
     *
     * @return 这次是否保存了
     */
    boolean addSleepTimeSample(XiaomiSleepTimeSample sample);

    /** 睡眠分期，每个样本是一次阶段变化。 */
    void addSleepStageSamples(List<XiaomiSleepStageSample> stages);

    /** 睡眠期间的心跳，每个样本只有时间。 */
    void addHeartPulseSamples(List<HeartPulseSample> samples);

    /** 睡眠期间的呼吸率。 */
    void addRespiratoryRateSamples(List<GenericRespiratoryRateSample> samples);

    /** 手动测量：心率、血氧、压力、体温。 */
    void addManualSamples(List<XiaomiManualSample> samples);

    /** 一次运动的摘要。 */
    void addWorkoutSummary(BaseActivitySummary summary);

    /**
     * 每分钟的当日明细：某一分钟里的步数、距离、活动消耗、心率、能量、血氧、压力，按时间排好。
     * 一个文件里是从文件编号上的那一分钟起的连续几分钟。
     */
    void addMinuteSamples(List<XiaomiActivitySample> samples);
}
