package app.kitty.chat

import android.app.AlarmManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZonedDateTime
import java.util.Calendar
import java.util.Locale

internal const val ALARM_TOOL_NAME = "set_alarm"

internal fun alarmDefinition(): JSONObject {
    fun integer(min: Int, max: Int) = JSONObject().put("type", "integer").put("minimum", min).put("maximum", max)
    val properties = JSONObject()
        .put("hour", integer(0, 23).put("description", "手机当地时间的小时，24 小时制"))
        .put("minute", integer(0, 59).put("description", "分钟"))
        .put("message", JSONObject().put("type", "string").put("description", "闹钟标签"))
        .put("days", JSONObject().put("type", "array").put("items", integer(1, 7)).put("uniqueItems", true)
            .put("description", "每周重复的星期，周一到周日为 1 到 7，例如工作日为 [1,2,3,4,5]。省略时只响一次。"))
    return JSONObject().put("name", ALARM_TOOL_NAME)
        .put("description", "调用手机系统时钟设置闹钟。一次性闹钟在下一个指定时刻响铃，按周重复用 days。系统时钟负责保存和响铃。")
        .put("input_schema", JSONObject().put("type", "object").put("properties", properties)
            .put("required", JSONArray().put("hour").put("minute")).put("additionalProperties", false))
}

internal data class PhoneAlarm(val hour: Int, val minute: Int, val message: String?, val days: List<Int>) {
    val time get() = String.format(Locale.ROOT, "%02d:%02d", hour, minute)
    // Android EXTRA_DAYS 按 Calendar 编号，星期日为 1。
    val calendarDays get() = ArrayList(days.map { it % 7 + Calendar.SUNDAY })
}

internal fun parseAlarm(input: JSONObject): PhoneAlarm {
    require(input.keys().asSequence().all { it in setOf("hour", "minute", "message", "days") }) { "闹钟参数含未知字段" }
    fun number(value: Any?, range: IntRange, name: String): Int {
        require(value is Number && value.toInt() in range && value.toDouble() == value.toInt().toDouble()) {
            "$name 要填 ${range.first} 到 ${range.last} 的整数"
        }
        return value.toInt()
    }
    val message = input.opt("message")
    require(message == null || message is String) { "message 要填闹钟标签文字" }
    val days = input.opt("days")
    require(days == null || days is JSONArray && days.length() <= 7) { "days 要填星期数组" }
    val repeat = if (days is JSONArray) List(days.length()) { number(days.opt(it), 1..7, "星期") } else emptyList()
    require(repeat.distinct().size == repeat.size) { "days 中的星期重复" }
    return PhoneAlarm(number(input.opt("hour"), 0..23, "hour"), number(input.opt("minute"), 0..59, "minute"),
        (message as? String)?.trim()?.takeIf { it.isNotEmpty() }, repeat)
}

// 只比较本地下一次应响的完整时刻；夏令时跳过或重复的分钟无法唯一核实。
internal fun PhoneAlarm.nextTrigger(now: ZonedDateTime): Long? {
    for (offset in 0L..7L) {
        val date = now.toLocalDate().plusDays(offset)
        if (days.isNotEmpty() && date.dayOfWeek.value !in days) continue
        val local = date.atTime(hour, minute)
        if (!local.isAfter(now.toLocalDateTime())) continue
        val zoneOffset = now.zone.rules.getValidOffsets(local).singleOrNull() ?: return null
        return local.toInstant(zoneOffset).toEpochMilli()
    }
    return null
}

// null 表示读取失败，NextAlarm(null, null) 才是系统明确没有下一次闹钟。
internal data class NextAlarm(val trigger: Long?, val creator: String?)

private fun readNextAlarm(context: Context): NextAlarm? {
    return try {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return null
        val info = manager.nextAlarmClock
        NextAlarm(info?.triggerTime, info?.showIntent?.creatorPackage)
    } catch (e: CancellationException) {
        throw e
    } catch (_: RuntimeException) {
        null
    }
}

// 避免两个并发请求把同一次系统变化都算成自己的结果。
private val alarmRequests = Mutex()

internal suspend fun setPhoneAlarm(context: Context, id: String, input: JSONObject?): JSONObject {
    val alarm = try {
        parseAlarm(requireNotNull(input) { "缺少闹钟时间" })
    } catch (e: IllegalArgumentException) {
        return toolAnswer(id, e.message ?: "闹钟参数无效", true)
    }
    val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(AlarmClock.EXTRA_HOUR, alarm.hour)
        putExtra(AlarmClock.EXTRA_MINUTES, alarm.minute)
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        alarm.message?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        if (alarm.days.isNotEmpty()) putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, alarm.calendarDays)
    }
    return alarmRequests.withLock {
        try {
            if (!AlarmVisibility.canLaunchClock(context)) {
                notifyOverlayNeeded(context)
                return@withLock toolAnswer(id, "${AppConfig.current.phoneAppName}在后台且没有悬浮窗权限，未发起 ${alarm.time} 的闹钟请求。", true)
            }
            // 解析结果只用于核对来源，不指定应用，也不把包不可见误判为未安装。
            val clock = intent.resolveActivity(context.packageManager)?.packageName
            requestAlarm(id, alarm, clock, { readNextAlarm(context) }) { context.startActivity(intent) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: ActivityNotFoundException) {
            toolAnswer(id, "手机上没有能接收闹钟请求的时钟应用。", true)
        } catch (_: SecurityException) {
            toolAnswer(id, "系统拒绝了设置闹钟的请求。", true)
        } catch (_: RuntimeException) {
            toolAnswer(id, "调用系统时钟时出现异常，无法确认 ${alarm.time} 的闹钟是否已保存。", true)
        }
    }
}

internal suspend fun requestAlarm(
    id: String, alarm: PhoneAlarm, clock: String?, readNext: () -> NextAlarm?,
    now: ZonedDateTime = ZonedDateTime.now(), launch: () -> Unit,
): JSONObject {
    val expected = alarm.nextTrigger(now)
    val before = readNext()
    launch()
    // SET_ALARM 没有保存回执，后台启动还可能被静默拦截。只读回查，不重复发送。
    if (expected != null && !clock.isNullOrBlank() && clock != "android" && before != null &&
        (before.trigger == null || before.trigger > expected)) {
        repeat(8) {
            delay(250)
            val after = readNext()
            if (after != null && after.trigger == expected && after.creator == clock) {
                val confirmed = "已核实系统时钟的下一次闹钟变为 ${alarm.time}。"
                // 公开接口不提供标签或重复规则，不能把一次时间匹配当作完整设置成功。
                val unknown = listOfNotNull(
                    "标签".takeIf { alarm.message != null }, "重复规则".takeIf { alarm.days.isNotEmpty() }
                )
                if (unknown.isNotEmpty()) {
                    return alarmSubmitted(id, confirmed + "系统不提供${unknown.joinToString("和")}的保存回执，无需重复设置。")
                }
                return toolAnswer(id, confirmed, false)
            }
        }
    }
    return alarmSubmitted(id, "已向系统时钟发送 ${alarm.time} 的闹钟设置请求。系统未返回保存回执，无需重复设置。")
}

// 无保存回执不代表失败，也不代表已经核实保存。聊天和手机通道均省略错误字段。
private fun alarmSubmitted(id: String, text: String) = toolAnswer(id, text, false).apply { remove("is_error") }

