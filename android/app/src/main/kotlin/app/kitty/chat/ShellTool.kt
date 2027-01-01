package app.kitty.chat

import android.content.Context
import app.kitty.terminal.runtime.AuthorizedShell
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_COMMAND = 8192
private const val MAX_CWD = 4096
private const val DEFAULT_TIMEOUT = 30
private const val MAX_TIMEOUT = 120

class ShellRequest internal constructor(
    val command: String,
    val cwd: String,
    val timeoutSeconds: Int,
)

fun shellDefinition(): JSONObject {
    val properties = JSONObject()
        .put("command", JSONObject().put("type", "string").put("minLength", 1)
            .put("maxLength", MAX_COMMAND)
            .put("description", "非交互式 Bash 命令（最多 256 行），标准输入为 /dev/null。后台运行示例：nohup ./server >server.log 2>&1 </dev/null & echo \$!"))
        .put("cwd", JSONObject().put("type", "string").put("minLength", 1)
            .put("maxLength", MAX_CWD)
            .put("description", "工作目录，默认 ~；相对路径以${AppConfig.current.phoneAppName}内置终端 HOME 为基准，也可给出绝对路径。"))
        .put("timeout_seconds", JSONObject().put("type", "integer").put("minimum", 1)
            .put("maximum", MAX_TIMEOUT).put("default", DEFAULT_TIMEOUT)
            .put("description", "等待前台命令完成的秒数，不含首次配置内置终端的时间。"))
    return JSONObject()
        .put("name", "run_shell")
        .put("description", "在${AppConfig.current.phoneAppName}内置 Bash 中执行命令，支持后台常驻任务。前台命令结束后返回退出码、标准输出和错误输出，两个输出流各保留前 32 KiB。")
        .put("input_schema", JSONObject().put("type", "object").put("properties", properties)
            .put("required", JSONArray().put("command")).put("additionalProperties", false))
}

// Reject hidden direction overrides, control sequences and malformed Unicode.
private fun validText(text: String, multiline: Boolean): Boolean =
    text.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == text && text.none { c ->
        (c.isISOControl() && !(multiline && (c == '\n' || c == '\t'))) ||
            c.category == CharCategory.FORMAT || c == '\u2028' || c == '\u2029'
    }

fun parseShell(input: JSONObject): ShellRequest = parseShell(input, AuthorizedShell.home)

/** Pure validation and path resolution; no bootstrap, directory creation or process launch. */
internal fun parseShell(input: JSONObject, home: File): ShellRequest {
    val keys = input.keys()
    while (keys.hasNext()) {
        when (keys.next()) {
            "command", "cwd", "timeout_seconds" -> Unit
            else -> throw IllegalArgumentException("run_shell 含未知参数")
        }
    }
    val command = input.opt("command")
    require(command is String && command.length <= MAX_COMMAND && command.isNotBlank() &&
        command.count { it == '\n' } < 256 && validText(command, true)) {
        "命令不能为空、超过 $MAX_COMMAND 个字符或 256 行，也不能含隐藏控制符"
    }
    val seconds = if (input.has("timeout_seconds")) input.opt("timeout_seconds") else DEFAULT_TIMEOUT
    require(seconds is Number && seconds.toInt() in 1..MAX_TIMEOUT &&
        seconds.toDouble() == seconds.toInt().toDouble()) { "超时必须是 1 到 $MAX_TIMEOUT 之间的整数秒" }

    val raw = if (input.has("cwd")) input.opt("cwd") else "~"
    require(raw is String && raw.length <= MAX_CWD && raw.isNotBlank() && validText(raw, false)) {
        "工作目录无效"
    }
    val path = when {
        raw == "~" -> home
        raw.startsWith("~/") -> File(home, raw.drop(2))
        else -> home.resolve(raw)
    }
    val cwd = try {
        path.canonicalPath
    } catch (_: IOException) {
        throw IllegalArgumentException("无法解析工作目录")
    }
    require(cwd.length <= MAX_CWD && validText(cwd, false)) { "实际工作目录无效" }
    return ShellRequest(command, cwd, seconds.toInt())
}

private fun ShellRequest.response(result: AuthorizedShell.Result? = null, error: String? = null): JSONObject {
    val content = JSONObject()
        .put("cwd", cwd).put("timeout_seconds", timeoutSeconds)
        .put("exit_code", result?.exitCode ?: JSONObject.NULL)
        .put("timed_out", result?.timedOut ?: false)
        .put("stdout", result?.stdout.orEmpty()).put("stderr", result?.stderr.orEmpty())
        .put("stdout_truncated", result?.stdoutTruncated ?: false)
        .put("stderr_truncated", result?.stderrTruncated ?: false)
        .put("limit_bytes_per_stream", AuthorizedShell.OUTPUT_LIMIT)
    if (error != null) content.put("error", error)
    return JSONObject().put("content", content.toString())
        .put("is_error", error != null || result == null || result.timedOut || result.exitCode != 0)
}

internal suspend fun executeShell(
    context: Context, request: ShellRequest, loginActive: () -> Boolean
): JSONObject = withContext(Dispatchers.IO) {
    try {
        val result = AuthorizedShell.runOnce(
            context.applicationContext, request.command, request.cwd, request.timeoutSeconds,
        ) {
            coroutineContext.ensureActive()
            check(loginActive())
        }
        request.response(result)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        coroutineContext.ensureActive()
        // Do not send bootstrap logs, exception details or app environment to the server.
        request.response(error = if (!loginActive()) "登录已失效或会话已停止，命令中止"
            else "内置终端准备或执行失败，请检查终端和工作目录")
    }
}
