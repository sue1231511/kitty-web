package app.kitty.terminal.runtime

import android.content.Context
import android.os.SystemClock
import com.termux.shared.termux.TermuxConstants.TERMUX_FILES_DIR
import com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** Blocking, in-process API for a login-scoped command. No Android component or IPC. */
object AuthorizedShell {
    val home: File get() = Bootstrap.home
    const val OUTPUT_LIMIT = 32 * 1024

    class Result(
        val exitCode: Int?,
        val timedOut: Boolean,
        val stdout: String,
        val stderr: String,
        val stdoutTruncated: Boolean,
        val stderrTruncated: Boolean,
    )

    // A non-interactive Bash normally shares the app's process group. Use monitor mode only
    // in the supervisor to put the worker in its own group. Never signal the app's group.
    // FD 3 is private: EOF while the command is running cancels its group. On completion,
    // reap just the watcher BEFORE returning, so closing the pipe can't kill background jobs.
    // The command gets no control FD, no stdin and no job control. Pass it as ONE argument.
    private val supervisor = """
        exec 3<&0 4>&2 2>/dev/null || exit 125
        set -m || exit 125
        (
            set +m
            group=${'$'}BASHPID
            kill -0 -- "-${'$'}group" || {
                printf '%s\n' '无法建立独立进程组，未执行命令' >&4
                exit 125
            }
            IFS= read -r start <&3 && [[ ${'$'}start == run ]] || exit 125
            ( IFS= read -r _ <&3; kill -KILL -- "-${'$'}group" ) >/dev/null 2>&1 4>&- &
            watcher=${'$'}!
            "${'$'}0" --noprofile --norc -c -- "${'$'}1" 3<&- 2>&4 4>&- </dev/null
            status=${'$'}?
            kill -KILL "${'$'}watcher"
            wait "${'$'}watcher"
            exit "${'$'}status"
        ) &
        wait "${'$'}!" 2>/dev/null
    """.trimIndent()

    private val allowedEnvironment = setOf(
        "LANG", "TMPDIR", "ANDROID_ROOT", "ANDROID_DATA", "ANDROID_STORAGE", "EXTERNAL_STORAGE",
        "ANDROID_RUNTIME_ROOT", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
        "TERMUX__UID", "TERMUX__USER_ID", "ANDROID__BUILD_VERSION_SDK",
    )

    /** checkActive throws on cancellation. The command budget begins after offline provisioning. */
    fun runOnce(
        context: Context,
        command: String,
        cwd: String,
        timeoutSeconds: Int,
        checkActive: () -> Unit,
    ): Result {
        checkActive()
        val prefix = TERMUX_PREFIX_DIR
        // /data/user/0 and /data/data may be bind mounts rather than symlinks. Compare
        // within the same spelling of the files root that Bootstrap verifies by inode.
        val trustedPrefix = TERMUX_FILES_DIR.canonicalFile.resolve("usr")
        check(prefix.canonicalFile == trustedPrefix) { "内置终端路径无效" }
        val env = Bootstrap.prepare(context) { checkActive() }
        checkActive()
        val dir = File(cwd)
        require(dir.isDirectory && dir.canonicalPath == cwd) { "工作目录不存在或已改变" }
        val bash = prefix.resolve("bin/bash")
        check(bash.isFile && bash.canExecute() &&
            bash.canonicalFile == trustedPrefix.resolve("bin/bash")) {
            "内置 Bash 不可用"
        }
        val builder = supervisedCommand(bash, command).directory(dir)
        builder.environment().apply {
            clear()
            for (entry in env) {
                val name = entry.substringBefore('=')
                if (name in allowedEnvironment) put(name, entry.substringAfter('='))
            }
            put("HOME", home.path)
            put("PREFIX", prefix.path)
            put("PATH", prefix.resolve("bin").path)
            put("SHELL", bash.path)
            put("PWD", cwd)
        }
        return runSupervised(builder, timeoutSeconds, SystemClock::elapsedRealtime, checkActive)
    }

    internal fun supervisedCommand(bash: File, command: String) = ProcessBuilder(
        bash.path, "--noprofile", "--norc", "-c", "--", supervisor, bash.path, command,
    )

    internal fun runSupervised(
        builder: ProcessBuilder,
        timeoutSeconds: Int,
        elapsedMillis: () -> Long,
        checkActive: () -> Unit,
    ): Result {
        val out = Capture()
        val err = Capture()
        checkActive()
        val deadline = elapsedMillis() + timeoutSeconds * 1000L
        val process = builder.start()
        var timedOut = false
        try {
            checkActive()
            if (elapsedMillis() >= deadline) {
                timedOut = true
            } else {
                process.outputStream.write("run\n".toByteArray())
                process.outputStream.flush()
            }
            while (!timedOut && process.isAlive) {
                checkActive()
                val remaining = deadline - elapsedMillis()
                if (remaining <= 0) {
                    timedOut = true
                    break
                }
                // Fair, nonblocking reads: neither a full stderr pipe nor an inherited open
                // descriptor can pin a reader thread or prevent checking the deadline.
                val n = out.drainChunk(process.inputStream) + err.drainChunk(process.errorStream)
                if (n == 0) process.waitFor(minOf(remaining, 20L), TimeUnit.MILLISECONDS)
            }
            if (timedOut) stop(process)
            // Only collect already buffered output. Background jobs may keep either pipe open.
            out.finish(process.inputStream)
            err.finish(process.errorStream)
            checkActive()
            return Result(
                if (process.isAlive) null else process.exitValue(), timedOut,
                out.text(), err.text(), out.truncated, err.truncated,
            )
        } finally {
            if (process.isAlive) stop(process) else runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }

    private fun stop(process: Process) {
        runCatching { process.outputStream.close() }
        if (process.isAlive && !process.waitFor(300, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            process.waitFor(300, TimeUnit.MILLISECONDS)
        }
    }

    private class Capture {
        private val bytes = ByteArray(OUTPUT_LIMIT)
        private val chunk = ByteArray(8192)
        private var size = 0
        var truncated = false
            private set

        fun drainChunk(stream: InputStream): Int {
            val available = stream.available()
            if (available <= 0) return 0
            val n = stream.read(chunk, 0, minOf(available, chunk.size))
            if (n <= 0) return 0
            val keep = minOf(n, bytes.size - size)
            chunk.copyInto(bytes, size, 0, keep)
            size += keep
            if (keep < n) truncated = true
            return n
        }

        fun finish(stream: InputStream) {
            try {
                // Even a continuous writer can only cost us the remaining capture budget + one read.
                while (!truncated) {
                    if (drainChunk(stream) == 0) break
                }
            } catch (_: IOException) {
                // Some Android releases close the read ends on destroyForcibly().
                truncated = true
            }
        }

        fun text() = String(bytes, 0, size, Charsets.UTF_8)
    }
}
