package app.kitty.chat

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONObject

internal const val VIBRATION_TOOL_NAME = "vibrate"
private const val MAX_VIBRATION_MS = 5000

internal fun vibrationDefinition(): JSONObject {
    fun milliseconds() = JSONObject().put("type", "integer").put("minimum", 1).put("maximum", MAX_VIBRATION_MS)
    val properties = JSONObject()
        .put("duration_ms", milliseconds().put("description", "连续振动的毫秒数"))
        .put("pattern_ms", JSONObject().put("type", "array").put("items", milliseconds()).put("minItems", 1)
            .put("description", "按振动、停顿、振动……交替填写各段毫秒数，例如 [100,150,200]"))
    return JSONObject().put("name", VIBRATION_TOOL_NAME)
        .put("description", "调用手机系统振动。你可以用 duration_ms 决定时长，或用 pattern_ms 自定节奏，二选一。单次总时长含停顿最长 5 秒。")
        .put("input_schema", JSONObject().put("type", "object").put("properties", properties)
            .put("minProperties", 1).put("maxProperties", 1).put("additionalProperties", false))
}

// Android 波形从停顿开始，补 0 让第一段立即振动。
internal fun parseVibration(input: JSONObject): LongArray {
    require(input.length() == 1) { "duration_ms 和 pattern_ms 二选一" }
    fun milliseconds(value: Any?): Long {
        require(value is Number && value.toLong() in 1L..MAX_VIBRATION_MS.toLong() &&
            value.toDouble() == value.toLong().toDouble()) { "振动和停顿时长要填 1 到 $MAX_VIBRATION_MS 的整数毫秒" }
        return value.toLong()
    }
    if (input.has("duration_ms")) return longArrayOf(0, milliseconds(input.opt("duration_ms")))
    val pattern = input.optJSONArray("pattern_ms")
    require(pattern != null && pattern.length() > 0) { "pattern_ms 要填振动节奏数组" }
    require(pattern.length() <= MAX_VIBRATION_MS) { "含停顿的总时长最长 5 秒" }
    val timings = LongArray(pattern.length() + 1)
    var total = 0L
    for (i in 0 until pattern.length()) {
        val ms = milliseconds(pattern.opt(i))
        total += ms
        require(total <= MAX_VIBRATION_MS) { "含停顿的总时长最长 5 秒" }
        timings[i + 1] = ms
    }
    return timings
}

@Suppress("DEPRECATION")
internal fun vibratePhone(context: Context, id: String, input: JSONObject?): JSONObject {
    val timings = try {
        parseVibration(requireNotNull(input) { "缺少振动参数" })
    } catch (e: IllegalArgumentException) {
        return toolAnswer(id, e.message ?: "振动参数无效", true)
    }
    return try {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            context.getSystemService(Vibrator::class.java)
        }
        if (vibrator == null || !vibrator.hasVibrator()) return toolAnswer(id, "手机未提供振动功能", true)
        val effect = if (timings.size == 2) VibrationEffect.createOneShot(timings[1], VibrationEffect.DEFAULT_AMPLITUDE)
            else VibrationEffect.createWaveform(timings, -1)
        vibrator.vibrate(effect)
        toolAnswer(id, "已向手机系统发送振动请求，含停顿共 ${timings.sum()} 毫秒。", false)
    } catch (_: SecurityException) {
        toolAnswer(id, "系统拒绝了振动请求", true)
    } catch (_: RuntimeException) {
        toolAnswer(id, "手机系统振动调用失败", true)
    }
}
