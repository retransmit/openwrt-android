package dev.openwrtmanager.app.clients

import dev.openwrtmanager.app.router.RouterClient
import dev.openwrtmanager.app.ssh.SshExecutor
import dev.openwrtmanager.app.ssh.shellQuote
import dev.openwrtmanager.app.uci.UciClient

/** What the Clients tab reads from, or asks of, the current device. Config changes go through safe apply instead. */
interface ClientsGateway {
    suspend fun readings(): ClientReadings

    suspend fun config(): DeviceConfig

    /** Drops a Wi-Fi client once; it may rejoin straight away. Not a config change. */
    suspend fun reconnect(ifname: String, mac: String): Boolean

    /** Makes sure the fixed block include file is in place. */
    suspend fun ensureBlockFile(): Boolean

    /** The address this app's SSH connection comes from, as the router sees it. */
    suspend fun myAddress(): String?

    suspend fun interfaces(): List<dev.openwrtmanager.app.router.InterfaceStatus>

    /** Sends a Wake-on-LAN packet out of [device]. Not a config change. */
    suspend fun wake(mac: String, device: String): WakeResult

    /** Installs the etherwake package. Only ever on the person's request; false when it failed. */
    suspend fun installWakeTool(): Boolean

    /** Per-device data usage from nlbwmon. Reads only. */
    suspend fun usage(): UsageReading

    /** Installs nlbwmon. Only ever on the person's request; false when it failed. */
    suspend fun installUsageTool(): Boolean

    /** The router's wall clock, which pause rules are written in; null when it could not be read. */
    suspend fun clock(): java.time.LocalDateTime?

    /** How the router reaches the internet; null when it has no way out. Reads only. */
    suspend fun internet(): dev.openwrtmanager.app.router.InternetLink?

    /** Pings [gateway] and the internet and looks up a name, all from the router. Reads only. */
    suspend fun testInternet(
        gateway: String?,
        throughLan: Boolean,
        ipv6: Boolean,
        internetTarget: String = dev.openwrtmanager.app.router.InternetTest.INTERNET_TARGET,
    ): dev.openwrtmanager.app.router.InternetCheck
}

fun interface ClientsGatewayProvider {
    /** Null when no device is connected. */
    fun current(): ClientsGateway?
}

/** OpenWrt 25.x and snapshots treat a DHCP pool as off unless it says `dhcpv4 'server'`. */
fun needsDhcpv4Server(firmware: String): Boolean {
    if ("SNAPSHOT" in firmware.uppercase()) return true
    val major = Regex("""\b(\d{2})\.\d{1,2}""").find(firmware)?.groupValues?.get(1)?.toIntOrNull() ?: return false
    return major >= 25
}

class SshClientsGateway(private val ssh: SshExecutor) : ClientsGateway {
    private val router = RouterClient(ssh)
    private val uci = UciClient(ssh)

    override suspend fun readings(): ClientReadings = ClientSources(ssh).read()

    override suspend fun config(): DeviceConfig = DeviceConfig(
        network = uci.load("network"),
        dhcp = uci.load("dhcp"),
        firewall = uci.load("firewall"),
        l3Devices = router.l3Devices(),
        firewallEnabled = ssh.exec("/etc/init.d/firewall enabled").exitCode == 0,
        dhcpv4Required = needsDhcpv4Server(router.systemInfo().firmware),
    )

    override suspend fun reconnect(ifname: String, mac: String): Boolean {
        val command = reconnectCommand(ifname, mac) ?: return false
        return ssh.exec(command).exitCode == 0
    }

    override suspend fun ensureBlockFile(): Boolean = ssh.exec(BlockPlanner.ensureFileCommand()).exitCode == 0

    override suspend fun interfaces(): List<dev.openwrtmanager.app.router.InterfaceStatus> = router.interfaces()

    override suspend fun internet(): dev.openwrtmanager.app.router.InternetLink? = router.internetLink()

    override suspend fun testInternet(gateway: String?, throughLan: Boolean, ipv6: Boolean, internetTarget: String): dev.openwrtmanager.app.router.InternetCheck {
        val diag = dev.openwrtmanager.app.admin.SshDiagnosticsGateway(ssh)
        val tool = dev.openwrtmanager.app.admin.DiagTool.PING
        val toGateway = gateway?.let { diag.run(tool, it) }
        val internet = diag.run(tool, internetTarget)!!
        val names = diag.run(dev.openwrtmanager.app.admin.DiagTool.LOOKUP, dev.openwrtmanager.app.router.InternetTest.NAME_TARGET)!!
        val v6 = if (ipv6) diag.run(tool, dev.openwrtmanager.app.router.InternetTest.IPV6_TARGET) else null
        return dev.openwrtmanager.app.router.InternetTest.verdict(toGateway, internet, names, throughLan, v6)
    }

    override suspend fun wake(mac: String, device: String): WakeResult {
        val command = WakeOnLan.command(mac, device) ?: return WakeResult.FAILED
        if (ssh.exec(WakeOnLan.CHECK_COMMAND).exitCode != 0) return WakeResult.NO_TOOL
        return if (ssh.exec(command).exitCode == 0) WakeResult.SENT else WakeResult.FAILED
    }

    override suspend fun installWakeTool(): Boolean = installPackage(WakeOnLan.PACKAGE, WakeOnLan.CHECK_COMMAND)

    override suspend fun usage(): UsageReading {
        val result = ssh.exec(DataUsage.COMMAND)
        return DataUsage.parse(result.exitCode, result.stdout)
    }

    override suspend fun installUsageTool(): Boolean = installPackage(DataUsage.PACKAGE, DataUsage.CHECK_COMMAND)

    private suspend fun installPackage(name: String, check: String): Boolean {
        val tool = dev.openwrtmanager.app.admin.parseTool(ssh.exec(dev.openwrtmanager.app.admin.DETECT_TOOL_COMMAND).stdout) ?: return false
        val update = dev.openwrtmanager.app.admin.packageCommand(tool, dev.openwrtmanager.app.admin.PackageAction.UPDATE, null) ?: return false
        val install = dev.openwrtmanager.app.admin.packageCommand(tool, dev.openwrtmanager.app.admin.PackageAction.INSTALL, name) ?: return false
        // The package lists may be missing after a reboot; fetch them first, then install.
        ssh.exec("$update >/dev/null 2>&1", timeoutMs = 180_000)
        ssh.exec("$install >/dev/null 2>&1", timeoutMs = 180_000)
        return ssh.exec(check).exitCode == 0
    }

    override suspend fun clock(): java.time.LocalDateTime? =
        ssh.exec(PausePlanner.CLOCK_COMMAND).takeIf { it.exitCode == 0 }?.stdout?.let(PausePlanner::parseClock)

    override suspend fun myAddress(): String? =
        ssh.exec("echo \$SSH_CLIENT").stdout.trim().substringBefore(' ').takeIf { ipv4ToLong(it) != null }

    companion object {
        private val SAFE_IFNAME = Regex("[A-Za-z0-9_.-]+")

        fun reconnectCommand(ifname: String, mac: String): String? {
            if (!SAFE_IFNAME.matches(ifname) || !isMac(mac)) return null
            val args = """{"addr":"${mac.lowercase()}","reason":5,"deauth":true,"ban_time":0}"""
            return "ubus call hostapd.$ifname del_client ${shellQuote(args)}"
        }
    }
}
