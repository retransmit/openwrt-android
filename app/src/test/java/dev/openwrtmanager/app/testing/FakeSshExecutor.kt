package dev.openwrtmanager.app.testing

import dev.openwrtmanager.app.ssh.ExecResult
import dev.openwrtmanager.app.ssh.SshError
import dev.openwrtmanager.app.ssh.SshExecutor
import kotlinx.coroutines.sync.withLock

class FakeSshExecutor(
    val responses: MutableMap<String, ExecResult> = mutableMapOf(),
) : SshExecutor {
    val commands = mutableListOf<String>()

    /** Commands and connection closes in the order they happened. A close is recorded as "<close>". */
    val events = mutableListOf<String>()
    var failWith: SshError? = null

    /** Simulates a bug or platform failure that is not a transport error. */
    var crashWith: RuntimeException? = null

    /** Consulted first. Return null to fall through to the canned responses; throw to simulate a failure. */
    var handler: ((String) -> ExecResult?)? = null
    var closed = false

    /** How long each command takes, in (virtual) milliseconds. */
    var delayMs: Long = 0

    /** Per-command delay; defaults to [delayMs] for every command. */
    var delayOf: (String) -> Long = { delayMs }

    /** Run one command at a time, as the real executor does over its single connection. */
    var serialize = false
    private val lock = kotlinx.coroutines.sync.Mutex()

    fun respond(command: String, stdout: String, exitCode: Int = 0, stderr: String = "") {
        responses[command] = ExecResult(exitCode, stdout, stderr)
    }

    /** When a script is sent as input, the script is what matters, so that is what gets recorded and matched. */
    override suspend fun exec(command: String, timeoutMs: Long, stdin: String?): ExecResult {
        if (!serialize) {
            delayOf(stdin ?: command).takeIf { it > 0 }?.let { kotlinx.coroutines.delay(it) }
            return run(stdin ?: command)
        }
        return lock.withLock {
            delayOf(stdin ?: command).takeIf { it > 0 }?.let { kotlinx.coroutines.delay(it) }
            run(stdin ?: command)
        }
    }

    private fun run(command: String): ExecResult {
        failWith?.let { throw it }
        crashWith?.let { throw it }
        commands += command
        events += command
        handler?.invoke(command)?.let { return it }
        batch(command)?.let { return it }
        return responses[command] ?: ExecResult(127, "", "not found")
    }

    /**
     * Runs a batched script the way the router's shell would: each section's command is answered
     * as if it had been sent on its own (and is recorded as such), wrapped in the section lines.
     * `ubus list 'hostapd.*'` lists the hostapd objects this fake has client lists for.
     */
    private fun batch(script: String): ExecResult? {
        if (!script.startsWith("echo '$BATCH_MARK")) return null
        val out = StringBuilder()
        fun section(name: String, command: String) {
            val result = run(command)
            out.append(BATCH_MARK).append(name).append('\n')
            // As the script's printf does: a newline, then the end line, whatever the output ended with.
            out.append(result.stdout).append('\n')
            out.append(BATCH_RC).append(result.exitCode).append('\n')
        }
        for (line in script.lines()) {
            val fixed = FIXED_SECTION.find(line)
            when {
                fixed != null -> section(fixed.groupValues[1], fixed.groupValues[2])
                line.startsWith("for o in \$(ubus list 'hostapd.*'") -> {
                    val listed = responses[LIST_HOSTAPD]?.takeIf { it.exitCode == 0 }?.stdout?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
                        ?: responses.keys.mapNotNull { CLIENTS_CALL.find(it)?.groupValues?.get(1) }.sorted()
                    for (obj in listed) section("clients ${obj.removePrefix("hostapd.")}", "ubus call $obj get_clients")
                }
            }
        }
        return ExecResult(0, out.toString(), "")
    }

    private companion object {
        const val BATCH_MARK = "@@owm "
        const val BATCH_RC = "@@owm-rc "
        const val LIST_HOSTAPD = "ubus list 'hostapd.*'"
        val FIXED_SECTION = Regex("""^echo '@@owm (\S+)'; (.*); printf .*$""")
        val CLIENTS_CALL = Regex("""^ubus call (hostapd\.\S+) get_clients$""")
    }

    override suspend fun close() {
        closed = true
        events += "<close>"
    }
}
