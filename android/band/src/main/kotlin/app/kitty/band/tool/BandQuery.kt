package app.kitty.band.tool

import app.kitty.band.BandPolicy
import app.kitty.band.BandRuntime
import app.kitty.band.BandState
import app.kitty.band.data.BandStore
import app.kitty.band.data.DailyRow
import app.kitty.band.data.ManualRow
import app.kitty.band.data.MinuteRate
import app.kitty.band.data.MinuteRow
import app.kitty.band.data.MinuteStage
import app.kitty.band.data.SleepRow
import app.kitty.band.data.WorkoutRow
import app.kitty.ui.Brand
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

/** 工具一次最多回这么多字节，和 run_shell 一样。 */
const val BAND_TOOL_LIMIT = 32 * 1024
private const val MAX_DAYS = 7

/** 查什么。顺序就是定义里给助手看的顺序。 */
val BAND_TOPICS: List<Pair<String, String>> = listOf(
    "sleep" to "睡眠：入睡和醒来时间、时长、分期和睡眠心率",
    "heart_rate" to "心率：每天的静息、平均、最低、最高，每小时的最低 / 平均 / 最高，以及手动测量的心率",
    "spo2" to "血氧：每天的平均、最低、最高，每小时的最低 / 平均 / 最高，以及手动测量的血氧",
    "stress" to "压力：每天的平均、最高、最低，每小时的最低 / 平均 / 最高，以及手动测量的压力",
    "steps" to "步数：每天的步数、活动热量、总热量和站立时段，以及每小时的步数",
    "vitality" to "活力值：每天轻、中、高运动的加分和当天的活力值",
    "load" to "训练负荷：当天与本周的训练负荷、等级和恢复时间",
    "workouts" to "运动记录：每次运动的类型、时长、距离、热量、心率等",
    "live_heart_rate" to "实时心率：让连着的手环现在测一次（不看日期）",
    "battery" to "手环电量与固件版本（不看日期）",
)

internal val HISTORY_TOPICS = mapOf(
    "sleep" to "睡眠", "heart_rate" to "心率", "spo2" to "血氧", "stress" to "压力", "steps" to "步数",
    "vitality" to "活力值", "load" to "训练负荷", "workouts" to "运动记录",
)

/** 助手看到的工具名。 */
const val BAND_TOOL_NAME = "band_health"

/** 每一项的短名字，聊天的工具卡片上显示用。 */
val BAND_TOPIC_LABELS: Map<String, String> = HISTORY_TOPICS + mapOf("live_heart_rate" to "实时心率", "battery" to "电量")

/** 工具卡片上的关键词：查什么、哪几天。 */
fun bandScope(input: JSONObject): String {
    val what = input.optString("what")
    val label = BAND_TOPIC_LABELS[what] ?: what
    val date = input.optString("date").takeIf { it.isNotBlank() }
    val days = (input.opt("days") as? Number)?.toInt() ?: 1
    return when {
        what == "live_heart_rate" || what == "battery" -> label
        date != null -> "$label · $date 起 $days 天"
        days <= 1 -> "$label · 今天"
        else -> "$label · 最近 $days 天"
    }
}

fun bandDefinition(): JSONObject {
    val properties = JSONObject()
        .put("what", JSONObject().put("type", "string").put("enum", JSONArray(BAND_TOPICS.map { it.first }))
            .put("description", "查什么：" + BAND_TOPICS.joinToString("；") { "${it.first}＝${it.second}" }))
        .put("date", JSONObject().put("type", "string")
            .put("description", "从哪天开始查，写成 YYYY-MM-DD。"))
        .put("days", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", MAX_DAYS).put("default", 1)
            .put("description", "查几天，最多 7 天，不填是 1 天。不给 date 时是到今天为止的最近几天；给了 date 就从那天起往后数。"))
    return JSONObject()
        .put("name", BAND_TOOL_NAME)
        .put("description", "查询小米手环的健康数据、电量和固件版本，或测量实时心率。用 what 选项目，date 和 days 指定日期范围。" +
            "手环会自动连接；查询历史记录时，上次同步超过 15 分钟会先同步。")
        .put("input_schema", JSONObject().put("type", "object").put("properties", properties)
            .put("required", JSONArray().put("what")).put("additionalProperties", false))
}

/** 一次查询：查什么，以及哪几天。[from] 含、[to] 不含，都是当天零点，毫秒。 */
data class BandQuery(val what: String, val from: Long, val to: Long, val days: Int)

/** 只做校验和换算，不读数据。 */
fun parseBandQuery(input: JSONObject, now: Long, zone: TimeZone): BandQuery {
    val keys = input.keys()
    while (keys.hasNext()) {
        when (keys.next()) {
            "what", "date", "days" -> Unit
            else -> throw IllegalArgumentException("band_health 含未知参数")
        }
    }
    val what = input.opt("what")
    require(what is String && BAND_TOPICS.any { it.first == what }) { "what 要从给定的几项里选" }
    val count = if (input.has("days")) input.opt("days") else 1
    require(count is Number && count.toInt() in 1..MAX_DAYS && count.toDouble() == count.toInt().toDouble()) {
        "days 必须是 1 到 $MAX_DAYS 之间的整数"
    }
    val text = if (input.has("date")) input.opt("date") else null
    // 不给日期就是“到今天为止的最近几天”；给了日期就从那天起往后数
    val first = if (text == null) {
        startOfDay(now, zone).apply { add(Calendar.DAY_OF_YEAR, -(count.toInt() - 1)) }
    } else {
        require(text is String && Regex("\\d{4}-\\d{2}-\\d{2}").matches(text)) { "date 要写成 YYYY-MM-DD" }
        val parts = text.split('-').map { it.toInt() }
        require(parts[0] in 2000..2100) { "date 的年份不对" }
        val day = Calendar.getInstance(zone).apply { clear(); set(parts[0], parts[1] - 1, parts[2], 0, 0, 0) }
        // 2 月 30 日这种不存在的日期会被顺延到下个月，那就不对了
        require(day.get(Calendar.YEAR) == parts[0] && day.get(Calendar.MONTH) == parts[1] - 1 &&
            day.get(Calendar.DAY_OF_MONTH) == parts[2]) { "date 不是真实存在的日期" }
        require(day.timeInMillis <= startOfDay(now, zone).timeInMillis) { "date 不能晚于今天" }
        day
    }
    val end = (first.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, count.toInt()) }
    return BandQuery(what, first.timeInMillis, end.timeInMillis, count.toInt())
}

/** 回答时用得上的几样现状，由运行时从本地库和连接状态里取出来。 */
class BandFacts(
    /** 上次同步的时间，毫秒；还没同步过是 null。 */
    val syncedAt: Long?,
    /** 上次连着手环时读到的电量，以及读到它的时间。 */
    val battery: Int?,
    val readAt: Long?,
    val firmware: String?,
    val model: String?,
    val connected: Boolean,
    /** 刚刚现测到的实时心率；没测或者没测到是 null。 */
    val liveHeartRate: Int? = null,
    /** 这次工具自己做了什么：刚连上、刚同步、没连上的原因。空串是不用说。 */
    val note: String = "",
)

/** 向助手说明连接失败的原因，避免提示用户手动连接。 */
internal fun connectFailureNote(state: BandState): String = when {
    !state.paired -> "这台手机还没配对手环。"
    state.authFailed -> with(Brand.current) {
        "手环鉴权失败，要${userName}在${phoneAppName}的「手环」页改一次密钥才能连。"
    }
    state.waitingBluetooth -> "手机的蓝牙关着，连不上手环。"
    // 没权限、手机不支持蓝牙、密钥读不出：运行时已经把原因写在状态里
    state.error != null && !state.wanted -> "手环没连上：${state.error}"
    else -> "手环现在不在身边或者连不上，这次没连上，稍后再试一次。"
}

/**
 * 跑一次工具调用（放在后台线程上）：没连就先连；查数据的话，上次同步超过 15 分钟就先同步再查。
 * 查实时心率和电量要等手环，所以会等。等的过程中不时调用 [checkCancelled]，调用方可以用它中止。
 */
fun runBandTool(runtime: BandRuntime, query: BandQuery, checkCancelled: () -> Unit = {}): String {
    val store = runtime.store
    val liveOnly = query.what == "live_heart_rate" || query.what == "battery"
    val connected = runtime.ensureConnected(checkCancelled = checkCancelled)
    val notes = ArrayList<String>()
    if (!connected) notes.add(connectFailureNote(runtime.state))
    if (connected && !liveOnly &&
        BandPolicy.needsSync(store.meta(BandStore.META_SYNCED_AT)?.toLongOrNull(), System.currentTimeMillis())
    ) {
        val result = runtime.syncAndWait(checkCancelled = checkCancelled)
        notes.add(
            if (result == null) "这次自动同步没能在限定时间里结束，先按已经同步下来的数据回答。"
            else "刚才自动同步了一次，新解开 ${result.parsed} 个文件。",
        )
    }
    val live = if (query.what == "live_heart_rate" && connected) {
        runtime.measureHeartRate(checkCancelled = checkCancelled)
    } else {
        null
    }
    var readAt = store.meta(BandStore.META_READ_AT)?.toLongOrNull()
    if (connected && query.what == "battery" && BandPolicy.needsSync(readAt, System.currentTimeMillis())) {
        readAt = runtime.freshBattery(readAt, checkCancelled) ?: readAt
    }
    val facts = BandFacts(
        syncedAt = store.meta(BandStore.META_SYNCED_AT)?.toLongOrNull(),
        battery = store.meta(BandStore.META_BATTERY)?.toIntOrNull(),
        readAt = readAt,
        firmware = store.meta(BandStore.META_FIRMWARE),
        model = store.meta(BandStore.META_MODEL),
        connected = connected,
        liveHeartRate = live,
        note = notes.joinToString(" "),
    )
    return answerBandQuery(store, query, facts, System.currentTimeMillis(), TimeZone.getDefault())
}

private const val NEVER_SYNCED = "手环还没同步过数据，这次也没能同步下来。"
private val CUT_NOTE = "（内容太长，后面的没有给出；可以把 days 改小，或者只查一项）\n"

/** 一天最多逐条列出这么多条手动测量，再多的只给条数。 */
private const val MAX_MANUAL_A_DAY = 48

/** 把一次查询整理成给助手看的一段文字。只读 [store]，不碰蓝牙。 */
fun answerBandQuery(
    store: BandStore, query: BandQuery, facts: BandFacts, now: Long, zone: TimeZone,
    limit: Int = BAND_TOOL_LIMIT,
): String {
    val lines = Lines(limit)
    val dated = query.what != "live_heart_rate" && query.what != "battery"
    lines.raw(
        "手环数据（只读，来自这台手机上已同步的记录）\n" +
            "上次同步：${facts.syncedAt?.let { BandRuntime.syncedText(it, now) } ?: "还没同步过"}；" +
            "手环现在${if (facts.connected) "连着" else "没连着"}\n" +
            if (dated) "范围：${rangeText(query, zone)}\n" else "",
    )
    if (facts.note.isNotBlank()) lines.line(facts.note)
    val found = when (query.what) {
        "live_heart_rate" -> liveLines(lines, facts)
        "battery" -> batteryLines(lines, facts, zone)
        else -> historyLines(lines, store, query, zone)
    }
    if (!found) {
        if (facts.syncedAt == null) lines.line(NEVER_SYNCED)
        else lines.line("${rangeText(query, zone)}里没有查到${HISTORY_TOPICS[query.what].orEmpty()}的记录。")
    }
    return lines.toString()
}

/** 手环页和聊天共用同一份记录及统计口径。界面只读本机，不触发蓝牙连接。 */
internal fun localHealth(store: BandStore, query: BandQuery, zone: TimeZone): String {
    val lines = Lines(BAND_TOOL_LIMIT)
    if (!historyLines(lines, store, query, zone)) return "这一天没有${HISTORY_TOPICS.getValue(query.what)}记录"
    return lines.toString().trimEnd()
}

private fun historyLines(lines: Lines, store: BandStore, query: BandQuery, zone: TimeZone): Boolean =
    when (query.what) {
        "sleep" -> sleepLines(lines, store, query, zone)
        // 每一项都要写出来再看有没有：写成 a() || b() 会在前一处有数据时把后面的整个跳过
        "heart_rate" -> allOf(
            dailyLines(lines, store, query, zone, "每天的心率") {
                "静息 ${f(it.hrResting)}，平均 ${f(it.hrAvg)}，最低 ${f(it.hrMin)}，最高 ${f(it.hrMax)}"
            },
            hourlyFromMinutes(lines, store, query, zone, "每小时的心率", "次/分") { it.heartRate },
            manualLines(lines, store, query, zone, ManualRow.TYPE_HR, "手动测量的心率", "次/分"),
        )
        "spo2" -> allOf(
            dailyLines(lines, store, query, zone, "每天的血氧") {
                "平均 ${pct(it.spo2Avg)}，最低 ${pct(it.spo2Min)}，最高 ${pct(it.spo2Max)}"
            },
            hourlyFromMinutes(lines, store, query, zone, "每小时的血氧", "%") { it.spo2 },
            manualLines(lines, store, query, zone, ManualRow.TYPE_SPO2, "手动测量的血氧", "%"),
        )
        "stress" -> allOf(
            dailyLines(lines, store, query, zone, "每天的压力") {
                "平均 ${f(it.stressAvg)}，最低 ${f(it.stressMin)}，最高 ${f(it.stressMax)}"
            },
            hourlyFromMinutes(lines, store, query, zone, "每小时的压力", "") { it.stress },
            manualLines(lines, store, query, zone, ManualRow.TYPE_STRESS, "手动测量的压力", ""),
        )
        "steps" -> allOf(
            dailyLines(lines, store, query, zone, "每天的步数与热量") {
                "步数 ${f(it.steps)}，活动热量 ${f(it.activeCalories)} 千卡，总热量 ${f(it.calories)} 千卡，${standingText(it.standing)}"
            },
            stepsByHour(lines, store, query, zone),
        )
        "vitality" -> dailyLines(lines, store, query, zone, "每天的活力值") {
            "轻度运动 +${f(it.vitalityLight)}，中度运动 +${f(it.vitalityModerate)}，高强度运动 +${f(it.vitalityHigh)}，" +
                "当天活力值 ${f(it.vitalityCurrent)}"
        }
        "load" -> dailyLines(lines, store, query, zone, "训练负荷") {
            "当天 ${f(it.trainingLoadDay)}，本周 ${f(it.trainingLoadWeek)}，等级 ${f(it.trainingLoadLevel)}，" +
                "恢复时间 ${f(it.recoveryHours)} 小时"
        }
        "workouts" -> workoutLines(lines, store, query, zone)
        else -> false
    }

/** 几处都要写出来再看有没有：写成 a() || b() 会在前一处有数据时把后面的整个跳过。 */
private fun allOf(vararg found: Boolean) = found.any { it }

// ------------------------------------------------------------------ 各项

private fun liveLines(lines: Lines, facts: BandFacts): Boolean {
    if (!facts.connected) {
        lines.line("手环现在没连着，测不了实时心率。稍后再试一次就行，不用让${Brand.current.userName}操作。")
    } else {
        val bpm = facts.liveHeartRate
        if (bpm != null) lines.line("刚刚让手环测了一次，实时心率是 $bpm 次/分。")
        else lines.line("手环连着，但这次没有测到心率。请确认手环戴在手腕上，稍后再试一次。")
    }
    return true
}

private fun batteryLines(lines: Lines, facts: BandFacts, zone: TimeZone): Boolean {
    if (facts.battery == null && facts.firmware == null) {
        lines.line("还没读到过手环的电量。")
        return true
    }
    val read = facts.readAt?.let { "（${momentText(it, zone)} 连接时读到）" }.orEmpty()
    lines.line("手环电量 ${facts.battery?.let { "$it%" } ?: "还没读到"}$read")
    if (facts.firmware != null || facts.model != null) {
        lines.line("固件版本 ${facts.firmware ?: "不详"}，型号 ${facts.model ?: "不详"}")
    }
    return true
}

private class Segment(var from: Long, val stage: Int, var minutes: Int)

private class Stat {
    var min = Int.MAX_VALUE
    var max = Int.MIN_VALUE
    private var sum = 0L
    private var count = 0

    fun add(value: Int) {
        min = minOf(min, value)
        max = maxOf(max, value)
        sum += value
        count++
    }

    fun mean(): Int = Math.round(sum.toDouble() / count).toInt()
}

private fun sleepLines(lines: Lines, store: BandStore, query: BandQuery, zone: TimeZone): Boolean {
    val sleeps = store.sleeps(query.from, query.to)
    if (sleeps.isEmpty()) return false
    lines.line("【睡眠】")
    for (sleep in sleeps) {
        // 照 Gadgetbridge：不看 is_awake，只按手环给的入睡、醒来和分期写，短睡也是正常睡眠（用户 2026-12-29）
        val start = "${momentText(sleep.ts, zone)} 入睡"
        val end = if (sleep.wakeup > sleep.ts) "，${momentText(sleep.wakeup, zone)} 醒来" else ""
        val duration = if (sleep.totalMinutes > 0) "，共 ${sleep.totalMinutes} 分钟" else ""
        val breakdown = if (sleep.deepMinutes + sleep.lightMinutes + sleep.remMinutes + sleep.awakeMinutes > 0) {
            "：深睡 ${sleep.deepMinutes}、浅睡 ${sleep.lightMinutes}、快速眼动 ${sleep.remMinutes}、清醒 ${sleep.awakeMinutes}"
        } else ""
        lines.line(start + end + duration + breakdown)
        val bed = sleep.intoBed
        if (bed != null && bed < sleep.ts) lines.line("  躺下 ${clockText(bed, zone)}")
    }

    val staged = sleeps.map { it to store.stages(it.ts) }.filter { it.second.isNotEmpty() }
    if (staged.isNotEmpty()) {
        lines.line("【睡眠分期】每一段：从几点的状态开始，持续了多少分钟")
        for ((sleep, stages) in staged) {
            val parts = stageSegments(stages, sleep.wakeup).joinToString(" → ") {
                "${clockText(it.from, zone)} ${STAGE_NAMES.getOrNull(it.stage) ?: "不详"} ${it.minutes} 分钟"
            }
            lines.line("${dayText(sleep.ts, zone)}入睡的那次：$parts")
        }
    }
    hourly(lines, "【睡眠里的心率】每小时的最低 / 平均 / 最高，次/分", sleeps, zone) { store.heartRate(it) }
    // 9 Pro 的 0x0a 第二字节没有可靠的机型验证，保留本机样本，不作为呼吸率输出。
    return true
}

/** 把一分钟的分期合成连续的几段；最后一段延续到醒来。 */
private fun stageSegments(stages: List<MinuteStage>, wake: Long): List<Segment> {
    val out = ArrayList<Segment>()
    for ((i, stage) in stages.withIndex()) {
        val end = stages.getOrNull(i + 1)?.ts ?: wake
        val minutes = ((end - stage.ts) / 60_000L).toInt().coerceAtLeast(0)
        val last = out.lastOrNull()
        if (last != null && last.stage == stage.stage) last.minutes += minutes
        else out.add(Segment(stage.ts, stage.stage, minutes))
    }
    return out
}

private inline fun hourly(
    lines: Lines, title: String, sleeps: List<SleepRow>, zone: TimeZone, rates: (Long) -> List<MinuteRate>,
) {
    var started = false
    for (sleep in sleeps) {
        val buckets = LinkedHashMap<Long, Stat>()
        for (rate in rates(sleep.ts)) {
            buckets.getOrPut(hourStart(rate.minute, zone)) { Stat() }.add(rate.value)
        }
        if (buckets.isEmpty()) continue
        if (!started) {
            lines.line(title)
            started = true
        }
        for ((hour, stat) in buckets) {
            lines.line("${dayText(hour, zone)} ${hourText(hour, zone)}：${stat.min} / ${stat.mean()} / ${stat.max}")
        }
    }
}

private inline fun dailyLines(
    lines: Lines, store: BandStore, query: BandQuery, zone: TimeZone, title: String, text: (DailyRow) -> String,
): Boolean {
    val rows = store.daily(query.from, query.to)
    if (rows.isEmpty()) return false
    lines.line("【$title】")
    for (row in rows) lines.line("${dayText(row.ts, zone)}  ${text(row)}")
    return true
}

private fun manualLines(
    lines: Lines, store: BandStore, query: BandQuery, zone: TimeZone, type: Int, title: String, unit: String,
): Boolean {
    val rows = store.manual(query.from, query.to).filter { it.type == type }
    if (rows.isEmpty()) return false
    lines.line("【$title】$unit")
    for ((day, list) in rows.groupBy { dayText(it.ts, zone) }) {
        val shown = list.take(MAX_MANUAL_A_DAY).joinToString("，") { "${clockText(it.ts, zone)} ${it.value}" }
        val more = if (list.size > MAX_MANUAL_A_DAY) " …" else ""
        lines.line("$day（共 ${list.size} 条）  $shown$more")
    }
    return true
}

/**
 * 手环自动记下的每分钟数据按小时合起来。只列有数的小时。
 * 值是 0 的那几分钟不算：那是手环没戴着、或者那一分钟没测到，不是真的测出了 0。
 */
private inline fun hourlyFromMinutes(
    lines: Lines, store: BandStore, query: BandQuery, zone: TimeZone, title: String, unit: String,
    value: (MinuteRow) -> Int?,
): Boolean {
    val buckets = LinkedHashMap<Long, Stat>()
    for (row in store.minutes(query.from, query.to)) {
        val v = value(row) ?: continue
        if (v <= 0) continue
        buckets.getOrPut(hourStart(row.ts, zone)) { Stat() }.add(v)
    }
    if (buckets.isEmpty()) return false
    lines.line("【$title】每小时的最低 / 平均 / 最高${if (unit.isEmpty()) "" else "，$unit"}")
    for ((hour, stat) in buckets) {
        lines.line("${dayText(hour, zone)} ${hourText(hour, zone)}：${stat.min} / ${stat.mean()} / ${stat.max}")
    }
    return true
}

/** 每小时一共走了多少步，只列走过的。 */
private fun stepsByHour(lines: Lines, store: BandStore, query: BandQuery, zone: TimeZone): Boolean {
    val buckets = LinkedHashMap<Long, Long>()
    for (row in store.minutes(query.from, query.to)) {
        val v = row.steps ?: continue
        if (v <= 0) continue
        val hour = hourStart(row.ts, zone)
        buckets[hour] = (buckets[hour] ?: 0L) + v
    }
    if (buckets.isEmpty()) return false
    lines.line("【每小时的步数】")
    for ((hour, steps) in buckets) lines.line("${dayText(hour, zone)} ${hourText(hour, zone)}：$steps 步")
    return true
}

private fun workoutLines(lines: Lines, store: BandStore, query: BandQuery, zone: TimeZone): Boolean {
    val rows = store.workouts(query.from, query.to)
    if (rows.isEmpty()) return false
    lines.line("【运动记录】")
    val mainKeys = WORKOUT_MAIN.map { it.first }.toSet()
    for (row in rows) {
        val kind = WORKOUT_NAMES[row.kind] ?: "其他运动"
        lines.line("${dayText(row.ts, zone)} ${clockText(row.ts, zone)}–${clockText(row.endTs, zone)} $kind")
        val data = try {
            JSONObject(row.data)
        } catch (_: Exception) {
            null
        }
        if (data == null || data.length() == 0) {
            lines.line("  没有解出这项运动的明细")
            continue
        }
        val main = ArrayList<String>()
        for ((key, name, mode) in WORKOUT_MAIN) {
            val item = data.optJSONObject(key) ?: continue
            val value = formatValue(item.opt("value"), item.opt("unit") as? String, mode, zone) ?: continue
            main.add("$name $value")
        }
        val rest = ArrayList<Pair<String, String>>()
        val keys = data.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            // 开始和结束的时刻已经在这一行的开头
            if (key in mainKeys || key == "startTime" || key == "endTime") continue
            val item = data.optJSONObject(key) ?: continue
            val value = formatValue(item.opt("value"), item.opt("unit") as? String, "plain", zone) ?: continue
            rest.add(key to "${WORKOUT_FIELD_NAMES[key] ?: words(key)} $value")
        }
        // 按键名排一下，同一份摘要在哪儿解出来顺序都一样
        val extra = rest.sortedBy { it.first }.joinToString("，") { it.second }
        if (main.isNotEmpty()) lines.line("  " + main.joinToString("，"))
        if (extra.isNotEmpty()) lines.line("  " + extra)
    }
    return true
}

/** 驼峰的键名拆成词：averageKMPaceSeconds -> average KM pace seconds。 */
private fun words(key: String): String =
    key.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace('_', ' ').lowercase()

/**
 * 把摘要里的一个值写成中文说法；值是 0 或者不是数的，返回 null 表示不写。
 * [mode] 是 WORKOUT_MAIN 里指定的换算；其余的键按摘要自带的单位换算。
 * 没有中文说法的单位不写（上游有几处拿键名自己当单位，那表示没有单位）。
 */
private fun formatValue(value: Any?, unit: String?, mode: String, zone: TimeZone): String? {
    if (value is Boolean) return if (value) "是" else "否"
    val number = (value as? Number)?.toDouble() ?: return null
    if (number.isNaN() || number.isInfinite() || number == 0.0) return null
    val how = if (mode != "plain") mode else when (unit) {
        "unix_epoch_seconds" -> "moment"
        "seconds" -> "duration"
        "seconds_km" -> "pace_km"
        "minutes_km" -> "minutes_km"
        "meters" -> "meters"
        "km" -> "kilometers"
        else -> "unit"
    }
    return when (how) {
        "duration" -> durationText(Math.round(number))
        "meters" -> if (number >= 1000) "${numberText(number / 1000)} 公里" else "${numberText(number)} 米"
        "kilometers" -> "${numberText(number)} 公里"
        "kcal" -> "${numberText(number)} 千卡"
        "bpm" -> "${numberText(number)} 次/分"
        "spm" -> "${numberText(number)} 步/分"
        "pace_km" -> paceText(number)
        "minutes_km" -> "${numberText(number)} 分钟/公里"
        "hours" -> "${numberText(number)} 小时"
        "count" -> numberText(number)
        "moment" -> momentText(Math.round(number) * 1000L, zone)
        else -> numberText(number) + WORKOUT_UNITS[unit]?.let { " $it" }.orEmpty()
    }
}

/** 一段有长度上限的文字：超过上限就不再往下写，最后注明被截断。 */
internal class Lines(private val limit: Int) {
    private val out = StringBuilder()
    private var bytes = 0
    private var cut = false

    private fun take(text: String) {
        if (cut) return
        val size = text.toByteArray(Charsets.UTF_8).size
        if (bytes + size + CUT_NOTE.toByteArray(Charsets.UTF_8).size > limit) {
            cut = true
            return
        }
        out.append(text)
        bytes += size
    }

    fun line(text: String) = take(text + "\n")

    fun raw(text: String) = take(text)

    override fun toString(): String = if (cut) out.toString() + CUT_NOTE else out.toString()
}

// ------------------------------------------------------------------ 时间的写法

private fun startOfDay(ms: Long, zone: TimeZone): Calendar = Calendar.getInstance(zone).apply {
    timeInMillis = ms
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}

private fun hourStart(ms: Long, zone: TimeZone): Long = Calendar.getInstance(zone).apply {
    timeInMillis = ms
    set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

private fun dayText(ms: Long, zone: TimeZone): String {
    val c = Calendar.getInstance(zone).apply { timeInMillis = ms }
    return "${c.get(Calendar.MONTH) + 1}月${c.get(Calendar.DAY_OF_MONTH)}日"
}

private fun clockText(ms: Long, zone: TimeZone): String {
    val c = Calendar.getInstance(zone).apply { timeInMillis = ms }
    return "%02d:%02d".format(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
}

private fun hourText(ms: Long, zone: TimeZone): String =
    "${Calendar.getInstance(zone).apply { timeInMillis = ms }.get(Calendar.HOUR_OF_DAY)} 点"

private fun momentText(ms: Long, zone: TimeZone): String = "${dayText(ms, zone)} ${clockText(ms, zone)}"

private fun rangeText(query: BandQuery, zone: TimeZone): String =
    "${dayText(query.from, zone)}至${dayText(query.to - 1, zone)}，共 ${query.days} 天"

private fun durationText(seconds: Long): String = when {
    seconds >= 3600 -> "${seconds / 3600} 小时" + if (seconds % 3600 == 0L) "" else " ${seconds % 3600 / 60} 分"
    seconds >= 60 -> "${seconds / 60} 分" + if (seconds % 60 == 0L) "" else " ${seconds % 60} 秒"
    else -> "$seconds 秒"
}

/** 配速写成 5'30" 。 */
private fun paceText(secondsPerKm: Double): String {
    val total = Math.round(secondsPerKm)
    return "${total / 60}'${total % 60}\""
}

private fun numberText(value: Double): String =
    if (value == Math.floor(value) && Math.abs(value) < 1e15) value.toLong().toString()
    else (Math.round(value * 100.0) / 100.0).toString()

private fun f(value: Int?): String = value?.toString() ?: "—"

private fun pct(value: Int?): String = value?.let { "$it%" } ?: "—"

/** 站立时段是 24 位的位图，每一位是一个钟头。 */
private fun standingText(bits: Int?): String {
    if (bits == null) return "站立时段 —"
    val hours = (0 until 24).filter { bits and (1 shl it) != 0 }
    if (hours.isEmpty()) return "没有站立时段"
    return "站立 ${hours.size} 个钟头（" + hours.joinToString("、") + " 点）"
}

