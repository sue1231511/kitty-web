package app.kitty.chat

import android.app.Application
import app.kitty.band.BandRuntime
import app.kitty.band.tool.BAND_TOOL_NAME
import app.kitty.band.tool.parseBandQuery
import app.kitty.band.tool.runBandTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone

// 聊天和手机连接共用定义、参数解析、执行及结果格式。
// 2026-12-30 用户要求：终端也走手机通道，网页里助手可以用，和聊天里同一套执行代码、同样权限。
private val phoneNames = setOf("run_shell", BAND_TOOL_NAME, ALARM_TOOL_NAME, VIBRATION_TOOL_NAME)

internal fun phoneHello(model: String, version: String): JSONObject = JSONObject()
    .put("type", "hello").put("device", model).put("app_version", version)
    .put("tools", JSONArray(CLIENT_TOOLS.map { it() }.filter { it.getString("name") in phoneNames }))

internal fun phoneResult(answer: JSONObject): JSONObject = JSONObject()
    .put("type", "result").put("id", answer.getString("tool_use_id"))
    .put("content", answer.getJSONArray("content")).putOpt("is_error", answer.opt("is_error"))

internal suspend fun runPhoneTool(app: Application, id: String, name: String?, input: JSONObject?): JSONObject {
    currentCoroutineContext().ensureActive()
    return when (name) {
        ALARM_TOOL_NAME -> setPhoneAlarm(app, id, input)
        VIBRATION_TOOL_NAME -> vibratePhone(app, id, input)
        BAND_TOOL_NAME -> readBand(app, id, input)
        "run_shell" -> runShell(app, id, input)
        else -> toolAnswer(id, "手机不支持此工具", true)
    }
}

// 连接断开或退出登录时，PhoneLink 会取消这个协程，命令随之中止。
private suspend fun runShell(app: Application, id: String, input: JSONObject?): JSONObject = try {
    val request = parseShell(requireNotNull(input) { "run_shell 缺少参数" })
    val result = executeShell(app, request) { true }
    toolAnswer(id, result.getString("content"), result.optBoolean("is_error"))
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    toolAnswer(id, "命令参数无效或终端执行失败", true)
}

private suspend fun readBand(app: Application, id: String, input: JSONObject?): JSONObject {
    val answer = try {
        val query = parseBandQuery(requireNotNull(input) { "band_health 缺少参数" }, System.currentTimeMillis(), TimeZone.getDefault())
        val runtime = BandRuntime.get(app)
        withContext(Dispatchers.IO) {
            runBandTool(runtime, query) { coroutineContext.ensureActive() }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        return toolAnswer(id, e.message ?: "band_health 的参数无效", true)
    } catch (_: Exception) {
        return toolAnswer(id, "读取手环数据失败，请稍后再试", true)
    }
    return toolAnswer(id, answer, false)
}

