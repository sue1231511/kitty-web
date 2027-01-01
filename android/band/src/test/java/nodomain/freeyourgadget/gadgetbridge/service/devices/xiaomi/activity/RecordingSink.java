package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity;

import java.util.ArrayList;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.entities.BaseActivitySummary;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericRespiratoryRateSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HeartPulseSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiActivitySample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiDailySummarySample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiManualSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepStageSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSample;

/** 测试用的出口：把解析器交来的样本都攒在内存里。睡眠沿用上游那条“已有更晚的一次就不保存”的规则。 */
public class RecordingSink implements XiaomiActivitySink {
    public final List<XiaomiDailySummarySample> daily = new ArrayList<>();
    public final List<XiaomiSleepTimeSample> sleeps = new ArrayList<>();
    public final List<XiaomiSleepStageSample> stages = new ArrayList<>();
    public final List<HeartPulseSample> pulses = new ArrayList<>();
    public final List<GenericRespiratoryRateSample> breathing = new ArrayList<>();
    public final List<XiaomiManualSample> manual = new ArrayList<>();
    public final List<BaseActivitySummary> workouts = new ArrayList<>();
    public final List<XiaomiActivitySample> minutes = new ArrayList<>();

    @Override
    public void addDailySummary(final XiaomiDailySummarySample sample) {
        daily.add(sample);
    }

    @Override
    public boolean addSleepTimeSample(final XiaomiSleepTimeSample sample) {
        for (final XiaomiSleepTimeSample existing : sleeps) {
            if (existing.getTimestamp() == sample.getTimestamp() && existing.getWakeupTime() > sample.getWakeupTime()) {
                return false;
            }
        }
        sleeps.add(sample);
        return true;
    }

    @Override
    public void addSleepStageSamples(final List<XiaomiSleepStageSample> samples) {
        stages.addAll(samples);
    }

    @Override
    public void addHeartPulseSamples(final List<HeartPulseSample> samples) {
        pulses.addAll(samples);
    }

    @Override
    public void addRespiratoryRateSamples(final List<GenericRespiratoryRateSample> samples) {
        breathing.addAll(samples);
    }

    @Override
    public void addManualSamples(final List<XiaomiManualSample> samples) {
        manual.addAll(samples);
    }

    @Override
    public void addWorkoutSummary(final BaseActivitySummary summary) {
        workouts.add(summary);
    }

    @Override
    public void addMinuteSamples(final List<XiaomiActivitySample> samples) {
        minutes.addAll(samples);
    }
}
