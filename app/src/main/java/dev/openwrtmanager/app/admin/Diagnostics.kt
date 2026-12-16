package dev.openwrtmanager.app.admin

import dev.openwrtmanager.app.ssh.SshExecutor
import dev.openwrtmanager.app.ssh.shellQuote

enum class DiagTool { PING, TRACEROUTE, LOOKUP }

/** What one check found: a sentence for people, and everything the router printed. */
data class DiagResult(val tool: DiagTool, val target: String, val ok: Boolean, val summary: String, val output: String)

private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
private val IPV6 = Regex("""^[0-9A-Fa-f:.]+$""")
private val LABEL = Regex("""^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$""")

/**
 * The address or name to check, or null when it is not one. Only letters, digits, dots, dashes and
 * colons get through, and nothing may start with a dash, so the text can never become an option or
 * a second command.
 */
fun diagTarget(text: String): String? {
    val t = text.trim().removeSuffix(".")
    if (t.isEmpty() || t.length > 253) return null
    if (':' in t) return t.takeIf { IPV6.matches(it) && it.count { c -> c == ':' } in 2..7 }
    if (IPV4.matches(t)) return t.takeIf { it.split('.').all { part -> part.toInt() <= 255 } }
    return t.takeIf { it.split('.').all(LABEL::matches) }
}

/** The command for [tool]; null when [target] is refused. Each is bounded so it always ends. */
fun diagCommand(tool: DiagTool, target: String): String? {
    val host = diagTarget(target) ?: return null
    val quoted = shellQuote(host)
    val v6 = ':' in host
    return when (tool) {
        DiagTool.PING -> "ping ${if (v6) "-6 " else ""}-c 4 -W 2 $quoted 2>&1"
        DiagTool.TRACEROUTE -> "${if (v6) "traceroute6" else "traceroute"} -n -q 1 -w 2 -m 20 $quoted 2>&1"
        DiagTool.LOOKUP -> "nslookup $quoted 2>&1"
    }
}

fun diagTimeoutMs(tool: DiagTool): Long = when (tool) {
    DiagTool.PING -> 20_000L
    // 20 hops, up to 2 s each, plus the name lookup.
    DiagTool.TRACEROUTE -> 60_000L
    DiagTool.LOOKUP -> 20_000L
}

private val PING_COUNTS = Regex("""(\d+) packets transmitted, (\d+) (?:packets )?received""")
private val PING_TIMES = Regex("""min/avg/max = [\d.]+/([\d.]+)/""")
private val TRACE_TARGET = Regex("""^traceroute6? to \S+ \(([^)]+)\)""")
private val TRACE_HOP = Regex("""^\s*(\d+)\s+(\S+)""")

/** Reads what [tool] printed into a sentence. Unknown output still comes back, just without a summary. */
fun summarize(tool: DiagTool, target: String, exitCode: Int, output: String): DiagResult {
    val text = output.trimEnd()
    fun result(ok: Boolean, summary: String) = DiagResult(tool, target, ok, summary, text)
    if ("bad address" in text || "Name or service not known" in text) return result(false, "Could not find $target: the name has no address.")
    if ("Network unreachable" in text || "network is unreachable" in text.lowercase()) {
        return result(false, "The router has no route to $target.")
    }
    return when (tool) {
        DiagTool.PING -> {
            val counts = PING_COUNTS.find(text)
            val sent = counts?.groupValues?.get(1)?.toIntOrNull()
            val got = counts?.groupValues?.get(2)?.toIntOrNull()
            val avg = PING_TIMES.find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.let { "%.0f".format(it) }
            when {
                sent == null || got == null -> result(exitCode == 0, if (exitCode == 0) "Ping finished." else "Ping failed.")
                got == 0 -> result(false, "No replies from $target.")
                got == sent -> result(true, "All $sent replies, ${avg ?: "?"} ms on average.")
                else -> result(true, "$got of $sent replies, ${avg ?: "?"} ms on average. Some packets were lost.")
            }
        }
        DiagTool.TRACEROUTE -> {
            val lines = text.lines()
            val destination = lines.firstNotNullOfOrNull { TRACE_TARGET.find(it)?.groupValues?.get(1) }
            val hops = lines.mapNotNull { TRACE_HOP.find(it)?.destructured }.map { (n, address) -> n.toInt() to address }
            val last = hops.lastOrNull()
            when {
                last == null -> result(false, "Traceroute failed.")
                destination != null && last.second == destination -> {
                    result(true, if (last.first == 1) "Reached $target in 1 hop." else "Reached $target in ${last.first} hops.")
                }
                else -> result(false, "Stopped after ${last.first} hops without reaching $target.")
            }
        }
        DiagTool.LOOKUP -> {
            val addresses = lookupAddresses(text)
            when {
                addresses.isNotEmpty() -> result(true, "$target is ${addresses.joinToString(", ")}.")
                "NXDOMAIN" in text -> result(false, "$target does not exist.")
                else -> result(false, "No address found for $target.")
            }
        }
    }
}

/** Answer addresses from nslookup: those after the first `Name:` line. The server's own comes before it. */
fun lookupAddresses(text: String): List<String> {
    val lines = text.lines().map { it.trim() }
    val start = lines.indexOfFirst { it.startsWith("Name:") }
    if (start < 0) return emptyList()
    return lines.drop(start).filter { it.startsWith("Address") }
        .map { it.substringAfter(':').trim().removePrefix("1 ").trim() }
        .filter { it.isNotEmpty() }
        .distinct()
}

interface DiagnosticsGateway {
    /** Runs one check from the router. Null when [target] is refused. Reads only. */
    suspend fun run(tool: DiagTool, target: String): DiagResult?
}

fun interface DiagnosticsGatewayProvider {
    /** Null when no device is connected. */
    fun current(): DiagnosticsGateway?
}

class SshDiagnosticsGateway(private val ssh: SshExecutor) : DiagnosticsGateway {
    override suspend fun run(tool: DiagTool, target: String): DiagResult? {
        val host = diagTarget(target) ?: return null
        val command = diagCommand(tool, host) ?: return null
        val result = ssh.exec(command, timeoutMs = diagTimeoutMs(tool))
        return summarize(tool, host, result.exitCode, result.stdout)
    }
}
