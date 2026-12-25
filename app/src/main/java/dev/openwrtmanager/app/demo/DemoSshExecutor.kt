package dev.openwrtmanager.app.demo

import dev.openwrtmanager.app.admin.DETECT_TOOL_COMMAND
import dev.openwrtmanager.app.admin.LogKind
import dev.openwrtmanager.app.admin.logCommand
import dev.openwrtmanager.app.clients.ClientSources
import dev.openwrtmanager.app.clients.DataUsage
import dev.openwrtmanager.app.clients.PausePlanner
import dev.openwrtmanager.app.clients.WakeOnLan
import dev.openwrtmanager.app.router.RouterClient
import dev.openwrtmanager.app.ssh.ExecResult
import dev.openwrtmanager.app.ssh.SshExecutor
import dev.openwrtmanager.app.wifi.SteeringClient
import dev.openwrtmanager.app.wifi.channelScanCommand

/** One read the pretend router knows how to answer: stdout for a command it matches, or null to pass. */
internal fun interface DemoAnswer {
    fun answer(command: String, clock: DemoClock): String?
}

private fun exact(command: String, stdout: (DemoClock) -> String) =
    DemoAnswer { sent, clock -> if (sent == command) stdout(clock) else null }

private fun pattern(regex: Regex, stdout: (MatchResult, DemoClock) -> String?) =
    DemoAnswer { sent, clock -> regex.matchEntire(sent)?.let { stdout(it, clock) } }

/** The demo's answer to [command] alone, as stdout, or null when it has none. */
internal fun demoAnswer(command: String, clock: DemoClock): String? =
    DEMO_ANSWERS.firstNotNullOfOrNull { it.answer(command, clock) }

/** The home screen's one-script read, section by section, in the form RouterClient.parseBatch reads. */
private fun homeBatch(clock: DemoClock): String = buildString {
    RouterClient.BATCH_COMMANDS.forEach { (name, command) ->
        val stdout = demoAnswer(command, clock)
        append(RouterClient.MARK).append(name).append('\n')
        if (stdout != null) append(stdout)
        append('\n').append(RouterClient.MARK_RC).append(if (stdout != null) 0 else 127).append('\n')
    }
    DemoData.AP_NAMES.forEach { ifname ->
        append(RouterClient.MARK).append(RouterClient.CLIENTS).append(ifname).append('\n')
        append(DemoData.hostapdClients(ifname))
        append('\n').append(RouterClient.MARK_RC).append(0).append('\n')
    }
}


/**
 * Reads only. Anything not listed here, every change included, is refused, so nothing can ever
 * look like it was changed.
 */
internal val DEMO_ANSWERS: List<DemoAnswer> = listOf(
    exact("ubus call system board") { DemoData.board() },
    exact("ubus call system info") { DemoData.info(it) },
    exact("ubus call network.interface dump") { DemoData.interfaceDump(it) },
    exact("ubus call network.wireless status") { DemoData.wirelessStatus() },
    exact(ClientSources.CMD_LEASES) { DemoData.leases(it) },
    exact(ClientSources.CMD_NEIGH) { DemoData.neighbours() },
    exact(ClientSources.CMD_HINTS) { DemoData.hostHints() },
    exact("uci -q show firewall | grep -E '=zone\$|\\.network='") { DemoData.zones(it) },
    exact(RouterClient.HOME_BATCH) { homeBatch(it) },
    pattern(Regex("""ubus call network\.device status '\{"name":"([A-Za-z0-9_.@-]+)"\}'""")) { m, c -> DemoData.deviceStatus(m.groupValues[1], c) },
    pattern(Regex("""ubus call hostapd\.([A-Za-z0-9_.-]+) get_clients""")) { m, _ -> DemoData.hostapdClients(m.groupValues[1]) },
    pattern(Regex("""ubus call iwinfo assoclist '\{"device":"([A-Za-z0-9_.-]+)"\}'""")) { m, c -> DemoData.assoclist(m.groupValues[1], c) },
    pattern(Regex("""ubus call uci get '\{"config":"([a-z0-9_-]+)"\}'""")) { m, c -> DemoData.uciConfig(m.groupValues[1], c) },
    exact("ubus call uci configs") { DemoData.configs() },
    exact("/etc/init.d/firewall enabled") { "" },
    exact("echo \$SSH_CLIENT") { "192.168.1.101 50522 22\n" },
    exact(DataUsage.COMMAND) { DemoData.usage(it) },
    exact(DataUsage.CHECK_COMMAND) { "" },
    exact(WakeOnLan.CHECK_COMMAND) { "" },
    exact(dev.openwrtmanager.app.vpn.WireGuard.CHECK_COMMAND) { "" },
    exact(dev.openwrtmanager.app.vpn.WireGuard.publicKeyCommand("wg0")) { DemoData.VPN_ROUTER_PUBLIC + "\n" },
    exact(dev.openwrtmanager.app.vpn.WireGuard.statusCommand("wg0")) { DemoData.vpnStatus(it) },
    exact(dev.openwrtmanager.app.vpn.WireGuard.HANDLERS_COMMAND) { "{\"dhcp\":{},\"static\":{},\"wireguard\":{}}\n" },
    exact(dev.openwrtmanager.app.vpn.WireGuard.upCommand("wg0")) { "true\n" },
    exact(PausePlanner.CLOCK_COMMAND) { DemoData.clock(it) },
    exact(SteeringClient.STATUS_COMMAND) { "OWM_INSTALLED\nOWM_RUNNING\n" },
    exact(SteeringClient.PACKAGE_MANAGER_COMMAND) { "apk\n" },
    exact(DETECT_TOOL_COMMAND) { "apk\n" },
    exact("apk list --installed 2>&1") { DemoData.packages() },
    exact("apk list --installed") { DemoData.packages() },
    exact("ubus call rc list") { DemoData.services() },
    exact(logCommand(LogKind.SYSTEM)) { DemoData.systemLog(it) },
    exact(logCommand(LogKind.KERNEL)) { DemoData.kernelLog() },
    DemoAnswer { sent, _ -> listOf("radio0", "radio1").firstOrNull { sent == channelScanCommand(it) }?.let(DemoData::channelScan) },
    pattern(Regex("""ping (?:-6 )?-c 4 -W 2 '([A-Za-z0-9.:-]+)' 2>&1""")) { m, _ -> DemoData.ping(m.groupValues[1]) },
    pattern(Regex("""traceroute -n -q 1 -w 2 -m 20 '([A-Za-z0-9.:-]+)' 2>&1""")) { m, _ -> DemoData.traceroute(m.groupValues[1]) },
    pattern(Regex("""nslookup '([A-Za-z0-9.:-]+)' 2>&1""")) { m, _ -> DemoData.lookup(m.groupValues[1]) },
)

/**
 * A pretend router. It answers the app's reads from built-in sample data and refuses everything
 * else, so nothing can look like it was changed.
 */
class DemoSshExecutor(private val nowMillis: () -> Long = System::currentTimeMillis) : SshExecutor {
    /** Counters and uptime grow from the moment this connection opened. */
    private val openedAt = nowMillis()

    override suspend fun exec(command: String, timeoutMs: Long, stdin: String?): ExecResult {
        if (command.startsWith(RUNNER_PREFIX)) return ExecResult(1, "", Demo.REFUSED)
        if (stdin != null) return ExecResult(127, "", Demo.UNKNOWN)
        val now = nowMillis()
        val stdout = demoAnswer(command, DemoClock(now, (now - openedAt).coerceAtLeast(0)))
            ?: return ExecResult(127, "", Demo.UNKNOWN)
        return ExecResult(0, stdout, "")
    }

    override suspend fun close() = Unit

    private companion object {
        /** How every change, and every preview of one, is sent (see ApplyScripts.runner). */
        const val RUNNER_PREFIX = "trap '' HUP; cat > /tmp/owm-run-"
    }
}
