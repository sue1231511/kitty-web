package app.kitty.band.data

import nodomain.freeyourgadget.gadgetbridge.entities.BaseActivitySummary
import nodomain.freeyourgadget.gadgetbridge.entities.GenericRespiratoryRateSample
import nodomain.freeyourgadget.gadgetbridge.entities.HeartPulseSample
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiActivitySample
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiDailySummarySample
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiManualSample
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepStageSample
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSample
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivitySink

/** 睡眠里某一分钟的心率或呼吸率。samples 是这一分钟里有几个采样，用来判断这个数可不可信。 */
data class MinuteRate(val minute: Long, val value: Int, val samples: Int = 1)

/**
 * 存放手环数据的地方。同步状态机只认这个接口，测试里换成内存实现。
 * 文件账本只记处理结果，不参与取件；是否再取仍由手环的清单决定。
 */
interface BandStore {
    fun meta(key: String): String?
    fun setMeta(key: String, value: String?)

    /** 一个已回确认文件的账和解出的全部样本，一起写进去。 */
    fun apply(file: StoredFile)

    /** 每日汇总、手动测量、运动、每分钟的自动记录：时间落在 [from, to) 里的，毫秒。睡眠是和这段时间有交叠的都算。 */
    fun daily(from: Long, to: Long): List<DailyRow>
    fun sleeps(from: Long, to: Long): List<SleepRow>
    fun stages(sleepTs: Long): List<MinuteStage>
    fun heartRate(sleepTs: Long): List<MinuteRate>
    fun breathing(sleepTs: Long): List<MinuteRate>
    fun manual(from: Long, to: Long): List<ManualRow>
    fun workouts(from: Long, to: Long): List<WorkoutRow>
    fun minutes(from: Long, to: Long): List<MinuteRow>

    /** 清空全部手环数据；配对信息和密钥不动。 */
    fun wipe()

    companion object {
        const val META_NAME = "name"
        const val META_ADDRESS = "address"
        const val META_BATTERY = "battery"
        /** 上次连着手环读到电量的时间，毫秒。 */
        const val META_READ_AT = "read_at"
        const val META_FIRMWARE = "firmware"
        const val META_MODEL = "model"
        /** 最近一次主动同步结束的时间，含空清单，供判断数据是否需要刷新。 */
        const val META_SYNCED_AT = "synced_at"
        /** 最近有处理结果的一轮：解开数、失败数（含超时）。 */
        const val META_SYNCED_FILES = "synced_files"
        const val META_FAILED_FILES = "failed_files"
    }
}

data class DailyRow(
    val ts: Long,
    val tz: Int?,
    val steps: Int?,
    val activeCalories: Int?,
    val calories: Int?,
    val hrResting: Int?,
    val hrAvg: Int?,
    val hrMin: Int?,
    val hrMax: Int?,
    val standing: Int?,
    val spo2Avg: Int?,
    val spo2Min: Int?,
    val spo2Max: Int?,
    val stressAvg: Int?,
    val stressMax: Int?,
    val stressMin: Int?,
    val recoveryHours: Int?,
    val trainingLoadDay: Int?,
    val trainingLoadWeek: Int?,
    val trainingLoadLevel: Int?,
    val vitalityLight: Int?,
    val vitalityModerate: Int?,
    val vitalityHigh: Int?,
    val vitalityCurrent: Int?,
)

data class SleepRow(
    val ts: Long,
    val wakeup: Long,
    val totalMinutes: Int,
    val deepMinutes: Int,
    val lightMinutes: Int,
    val remMinutes: Int,
    val awakeMinutes: Int,
    val intoBed: Long?,
    val unfinished: Boolean = false,
)

/** 睡眠分期里的一次阶段变化。stage 取值与上游一致：0 没睡、1 不详、2 深睡、3 浅睡、4 快速眼动、5 清醒。 */
data class MinuteStage(val ts: Long, val stage: Int)

data class ManualRow(val ts: Long, val type: Int, val value: Int) {
    companion object {
        const val TYPE_HR = 0x11
        const val TYPE_SPO2 = 0x12
        const val TYPE_STRESS = 0x13
        const val TYPE_TEMPERATURE = 0x44
    }
}

data class WorkoutRow(val ts: Long, val endTs: Long, val kind: Int, val data: String)

/** 手环自动记下的一分钟：步数、距离（厘米）、活动消耗（千卡）、心率、能量、血氧、压力。没测到的和解析器标成“没有”的都是 null。 */
data class MinuteRow(
    val ts: Long,
    val steps: Int?,
    val distanceCm: Int?,
    val activeCalories: Int?,
    val heartRate: Int?,
    val energy: Int?,
    val spo2: Int?,
    val stress: Int?,
)

/** 解析器交来的一条，交给存储时换成的行。没写的项和标成“没有”的项都是 null。 */
internal fun XiaomiActivitySample.toRow() = MinuteRow(
    ts = timestamp,
    steps = steps.measured(),
    distanceCm = distanceCm.measured(),
    activeCalories = activeCalories.measured(),
    heartRate = heartRate.measured(),
    energy = energy.measured(),
    spo2 = spo2.measured(),
    stress = stress.measured(),
)

private fun Int?.measured(): Int? = if (this == null || this < 0) null else this

/** 已回确认的文件。没有解析器或没解开时只记编号、时间和结果，不交出部分样本。 */
class StoredFile(
    val fileId: ByteArray,
    val syncedAt: Long,
    val parsed: Boolean,
    val daily: List<XiaomiDailySummarySample> = emptyList(),
    val sleeps: List<XiaomiSleepTimeSample> = emptyList(),
    val stages: List<Pair<Long, XiaomiSleepStageSample>> = emptyList(),
    /** 每次睡眠一组“每分钟心率”。 */
    val heartRate: List<Pair<Long, List<MinuteRate>>> = emptyList(),
    val breathing: List<Pair<Long, MinuteRate>> = emptyList(),
    val manual: List<XiaomiManualSample> = emptyList(),
    val workouts: List<BaseActivitySummary> = emptyList(),
    val minutes: List<MinuteRow> = emptyList(),
)

/**
 * 解析一个文件时用的出口：把解析器交来的样本都攒在内存里，等文件解析完再整体交给存储。
 * 睡眠沿用上游那条规则：同一入睡时间已经有一份醒得更晚的，这份不要，并告诉解析器。
 */
internal class FileSink(private val fileId: XiaomiActivityFileId) : XiaomiActivitySink {
    private val daily = mutableListOf<XiaomiDailySummarySample>()
    private val sleeps = mutableListOf<XiaomiSleepTimeSample>()
    private val stages = mutableListOf<Pair<Long, XiaomiSleepStageSample>>()
    private val pulses = mutableListOf<HeartPulseSample>()
    private val breathing = mutableListOf<Pair<Long, MinuteRate>>()
    private val manual = mutableListOf<XiaomiManualSample>()
    private val workouts = mutableListOf<BaseActivitySummary>()
    private val minutes = mutableListOf<MinuteRow>()

    /** 这次睡眠的入睡时间；文件里没有睡眠汇总时退回到文件编号上的时间。 */
    private fun sleepTs() = sleeps.firstOrNull()?.timestamp ?: fileId.timestamp.time

    override fun addDailySummary(sample: XiaomiDailySummarySample) {
        daily.add(sample)
    }

    override fun addSleepTimeSample(sample: XiaomiSleepTimeSample): Boolean {
        val existing = sleeps.firstOrNull { it.timestamp == sample.timestamp }
        if (existing != null && existing.wakeupTime > sample.wakeupTime) return false
        // 同一次睡眠文件里可能有好几份汇总，上游只留最后一份
        sleeps.removeAll { it.timestamp == sample.timestamp }
        sleeps.add(sample)
        return true
    }

    override fun addSleepStageSamples(samples: MutableList<XiaomiSleepStageSample>) {
        val sleep = sleepTs()
        samples.forEach { stages.add(sleep to it) }
    }

    override fun addHeartPulseSamples(samples: MutableList<HeartPulseSample>) {
        pulses.addAll(samples)
    }

    override fun addRespiratoryRateSamples(samples: MutableList<GenericRespiratoryRateSample>) {
        val sleep = sleepTs()
        samples.forEach { breathing.add(sleep to MinuteRate(it.timestamp, it.respiratoryRate)) }
    }

    override fun addManualSamples(samples: MutableList<XiaomiManualSample>) {
        manual.addAll(samples)
    }

    override fun addWorkoutSummary(summary: BaseActivitySummary) {
        workouts.add(summary)
    }

    override fun addMinuteSamples(samples: MutableList<XiaomiActivitySample>) {
        samples.forEach { minutes.add(it.toRow()) }
    }

    /** 文件成功解析之后调用。 */
    fun finish(syncedAt: Long): StoredFile {
        val sleep = sleepTs()
        return StoredFile(
            fileId = fileId.toBytes(),
            syncedAt = syncedAt,
            parsed = true,
            daily = daily.toList(),
            sleeps = sleeps.toList(),
            stages = stages.toList(),
            // 一晚上的心跳有几万个，这里换成每分钟一个心率再存
            heartRate = listOf(sleep to heartRatePerMinute(pulses.map { it.timestamp })),
            breathing = breathing.toList(),
            manual = manual.toList(),
            workouts = workouts.toList(),
            minutes = minutes.toList(),
        )
    }
}

/**
 * 把一串心跳的时刻换成每分钟的心率：一分钟里各个心跳间隔对应的心率取平均。
 * 间隔短于 300 毫秒或长于 3 秒的不算，那是时间戳抖动或者漏检，不是真的心跳。
 */
internal fun heartRatePerMinute(beats: List<Long>): List<MinuteRate> {
    val sums = LinkedHashMap<Long, Double>()
    val counts = HashMap<Long, Int>()
    for (i in 1 until beats.size) {
        val gap = beats[i] - beats[i - 1]
        if (gap < 300 || gap > 3000) continue
        val minute = beats[i] / 60_000 * 60_000
        sums[minute] = (sums[minute] ?: 0.0) + 60_000.0 / gap
        counts[minute] = (counts[minute] ?: 0) + 1
    }
    return sums.map { (minute, sum) ->
        MinuteRate(minute, Math.round(sum / (counts[minute] ?: 1)).toInt(), counts[minute] ?: 1)
    }
}
