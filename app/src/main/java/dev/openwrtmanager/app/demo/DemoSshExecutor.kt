package dev.openwrtmanager.app.demo

import dev.openwrtmanager.app.ssh.ExecResult
import dev.openwrtmanager.app.ssh.SshExecutor

/** One read the pretend router knows how to answer. */
internal class DemoAnswer(
    val matches: (command: String, stdin: String?) -> Boolean,
    val answer: (nowMillis: Long) -> ExecResult,
)

internal fun exact(command: String, stdout: () -> String) =
    DemoAnswer({ c, s -> s == null && c == command }, { ExecResult(0, stdout(), "") })

/**
 * A pretend router. It answers the app's reads from built-in sample data and refuses everything
 * else, so nothing can look like it was changed.
 */
class DemoSshExecutor(private val nowMillis: () -> Long = System::currentTimeMillis) : SshExecutor {
    override suspend fun exec(command: String, timeoutMs: Long, stdin: String?): ExecResult {
        if (command.startsWith(RUNNER_PREFIX)) return ExecResult(1, "", Demo.REFUSED)
        val found = DEMO_ANSWERS.firstOrNull { it.matches(command, stdin) }
            ?: return ExecResult(127, "", Demo.UNKNOWN)
        return found.answer(nowMillis())
    }

    override suspend fun close() = Unit

    private companion object {
        /** How every change, and every preview of one, is sent (see ApplyScripts.runner). */
        const val RUNNER_PREFIX = "trap '' HUP; cat > /tmp/owm-run-"
    }
}
