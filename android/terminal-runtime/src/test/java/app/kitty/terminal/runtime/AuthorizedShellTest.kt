package app.kitty.terminal.runtime

import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuthorizedShellTest {
    @get:Rule val tmp = TemporaryFolder()
    private val windows = File.separatorChar == '\\'
    private val bash = if (windows) {
        File(System.getenv("ProgramFiles"), "Git/usr/bin/bash.exe")
    } else File("/bin/bash")

    private fun runCommand(
        command: String,
        elapsed: () -> Long = { System.nanoTime() / 1_000_000L },
        checkActive: () -> Unit = {},
    ): AuthorizedShell.Result {
        val builder = AuthorizedShell.supervisedCommand(bash, command).directory(tmp.root)
        builder.environment().apply {
            clear()
            put("PATH", if (windows) bash.parent else "/usr/bin:/bin")
            put("HOME", tmp.root.path)
        }
        if (windows) {
            // Windows ProcessBuilder passes a single command line to MSYS. Preserve Bash quotes.
            builder.command().replaceAll { it.replace("\"", "\\\"") }
        }
        return AuthorizedShell.runSupervised(builder, 5, elapsed, checkActive)
    }

    @Test(timeout = 15000) fun normalExitKeepsNohupAliveWithoutWaitingForInheritedPipes() {
        val result = runCommand("""
            nohup bash -c '
                for ((i=0; i<60; ++i)); do
                    if [[ -e release ]]; then : > survived; exit; fi
                    sleep 0.05
                done
            ' &
            printf out; printf err >&2; exit 7
        """.trimIndent())
        // A reader waiting for EOF would never get here until the background loop expired.
        tmp.newFile("release")
        assertFalse(result.timedOut)
        assertEquals(7, result.exitCode)
        assertEquals("out", result.stdout)
        assertEquals("err", result.stderr)
        val survived = tmp.root.resolve("survived")
        repeat(150) {
            if (survived.exists()) return
            Thread.sleep(20)
        }
        throw AssertionError("nohup did not run after the tool returned")
    }

    @Test fun truncatesBothStreamsWithoutBlockingTheCommand() {
        val result = runCommand("printf '%40000s' a; printf '%40000s' b >&2")
        assertEquals(0, result.exitCode)
        assertEquals(AuthorizedShell.OUTPUT_LIMIT, result.stdout.length)
        assertEquals(AuthorizedShell.OUTPUT_LIMIT, result.stderr.length)
        assertTrue(result.stdoutTruncated && result.stderrTruncated)
    }

    // The nested foreground Bash must stop too, not just its supervisor.
    private val foreground = "bash -c ': > started; sleep 0.5; : > leaked'; :"

    @Test fun timeoutStopsForegroundGroup() {
        val started = tmp.root.resolve("started")
        val result = runCommand(foreground, elapsed = { if (started.exists()) 5000L else 0L })
        assertTrue(started.exists())
        assertTrue(result.timedOut)
        Thread.sleep(700)
        assertFalse(tmp.root.resolve("leaked").exists())
    }

    @Test fun explicitStopCancelsForegroundGroup() {
        val started = tmp.root.resolve("started")
        assertThrows(CancellationException::class.java) {
            runCommand(foreground) { if (started.exists()) throw CancellationException() }
        }
        Thread.sleep(700)
        assertFalse(tmp.root.resolve("leaked").exists())
    }
}
