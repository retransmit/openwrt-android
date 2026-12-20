package dev.openwrtmanager.app.router

import dev.openwrtmanager.app.clients.normalMac
import dev.openwrtmanager.app.clients.parseNeighbours
import dev.openwrtmanager.app.domain.Counters
import dev.openwrtmanager.app.domain.SystemInfo
import dev.openwrtmanager.app.domain.WifiNetwork
import dev.openwrtmanager.app.ssh.ExecResult
import dev.openwrtmanager.app.ssh.SshExecutor
import dev.openwrtmanager.app.ssh.shellQuote
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

sealed class RouterError(message: String) : Exception(message) {
    class NotOpenWrt : RouterError("ubus not available")
    class CommandFailed(val command: String, val stderr: String) : RouterError("command failed: $command")
    class BadResponse(val command: String) : RouterError("unparseable response: $command")
}

/** One network interface as the Network tab shows it. Traffic is null while it is down. */
data class InterfaceStatus(
    val name: String,
    val up: Boolean,
    val proto: String,
    val ipv4: String?,
    val uptimeSeconds: Long?,
    val rxBytes: Long?,
    val txBytes: Long?,
)

/**
 * Everything Home shows that changes slowly, read in one go. A null field is a source that failed;
 * [uplinkRead] says whether the uplink answer can be trusted, because null there also means "none".
 */
data class HomeReading(
    val system: SystemInfo?,
    val wifi: List<WifiNetwork>?,
    /** Unexpired leases; null when the device runs no DHCP server or the read failed. */
    val leases: Int?,
    val uplinkRead: Boolean,
    val uplink: String?,
    /** At least one section came back whole, so the router really answered. */
    val answered: Boolean = true,
    /**
     * Devices online now, counted the way the Clients tab lists them: Wi-Fi clients plus wired
     * neighbours that are not on the internet side. Null when the neighbour table or the firewall
     * zones could not be read.
     */
    val online: Int? = null,
)

/**
 * Networks of the firewall zone holding `wan`, from `uci -q show firewall` lines of zone sections
 * and their `network` options. Old configs write the networks as one space-separated string.
 */
internal fun wanZoneNetworksFromShow(text: String): Set<String> {
    val zones = mutableSetOf<String>()
    val networks = mutableMapOf<String, List<String>>()
    for (line in text.lineSequence().map { it.trim() }) {
        val key = line.substringBefore('=')
        val value = line.substringAfter('=', "")
        when {
            !key.startsWith("firewall.") -> Unit
            value == "zone" && key.count { it == '.' } == 1 -> zones += key.removePrefix("firewall.")
            key.endsWith(".network") -> networks[key.removePrefix("firewall.").removeSuffix(".network")] =
                value.split('\'', ' ', '\t').filter { it.isNotEmpty() }
        }
    }
    return networks.filterKeys { it in zones }.values.filter { "wan" in it }.flatten().toSet()
}

/** One section of a batched script's output: what its command printed and how it exited. */
internal data class BatchSection(val text: String, val exitCode: Int)

/**
 * Splits the output of [RouterClient.HOME_BATCH] by its section lines. A section with no end line
 * was cut short and is left out, so a half-read answer is never parsed as a whole one.
 */
internal fun parseBatch(output: String): Map<String, BatchSection> {
    val sections = linkedMapOf<String, BatchSection>()
    var name: String? = null
    val text = StringBuilder()
    for (line in output.lineSequence()) {
        when {
            line.startsWith(RouterClient.MARK_RC) -> {
                val code = line.removePrefix(RouterClient.MARK_RC).trim().toIntOrNull()
                if (name != null && code != null) sections[name] = BatchSection(text.toString(), code)
                name = null
            }
            line.startsWith(RouterClient.MARK) -> {
                name = line.removePrefix(RouterClient.MARK).trim()
                text.clear()
            }
            name != null -> text.append(line).append('\n')
        }
    }
    return sections
}

class RouterClient(private val ssh: SshExecutor) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    suspend fun systemInfo(): SystemInfo {
        val board = ubus("ubus call system board", BoardDto.serializer())
        val info = ubus("ubus call system info", InfoDto.serializer())
        return toSystemInfo(board, info)
    }

    /** Device of the internet-facing interface; null when there is none (WAN down, or a plain access point). */
    suspend fun uplinkDevice(): String? {
        val dump = ubus("ubus call network.interface dump", InterfaceDumpDto.serializer())
        val clientNetworks = try {
            radios().clientNetworks()
        } catch (_: RouterError) {
            emptySet()
        }
        return dump.uplinkDevice(clientNetworks)
    }

    /** How this device reaches the internet; null when it has no way out at all. Reads only. */
    suspend fun internetLink(): InternetLink? {
        val dump = ubus("ubus call network.interface dump", InterfaceDumpDto.serializer())
        val clientNetworks = try {
            radios().clientNetworks()
        } catch (_: RouterError) {
            emptySet()
        }
        return dump.internetLink(clientNetworks)
    }

    /** Interface name to the device it currently runs on (for example wan to pppoe-wan). Interfaces that are down are left out. */
    suspend fun l3Devices(): Map<String, String> =
        ubus("ubus call network.interface dump", InterfaceDumpDto.serializer()).interfaces
            .mapNotNull { iface -> iface.l3Device?.takeIf { it.isNotEmpty() }?.let { iface.name to it } }
            .toMap()

    /** Every interface except loopback, with traffic from its current device when it is up. */
    suspend fun interfaces(): List<InterfaceStatus> =
        ubus("ubus call network.interface dump", InterfaceDumpDto.serializer()).interfaces
            .filter { it.name != "loopback" && it.l3Device != "lo" }
            .map { iface ->
                val device = iface.l3Device?.takeIf { iface.up && it.isNotEmpty() }
                val traffic = device?.let { runCatching { counters(it) }.getOrNull() }
                InterfaceStatus(
                    name = iface.name,
                    up = iface.up,
                    proto = iface.proto,
                    ipv4 = iface.ipv4.firstOrNull()?.let { "${it.address}/${it.mask}" },
                    uptimeSeconds = iface.uptime?.takeIf { iface.up },
                    rxBytes = traffic?.rxBytes,
                    txBytes = traffic?.txBytes,
                )
            }

    /** IPv4 ranges already in use on this device, as CIDR strings, one per configured address. */
    suspend fun usedSubnets(): List<String> =
        ubus("ubus call network.interface dump", InterfaceDumpDto.serializer()).interfaces
            .flatMap { it.ipv4 }
            .mapNotNull { dev.openwrtmanager.app.wifi.networkOf(it.address, it.mask) }

    private suspend fun radios(): Map<String, RadioDto> =
        ubus("ubus call network.wireless status", MapSerializer(String.serializer(), RadioDto.serializer()))

    suspend fun counters(device: String): Counters {
        val arg = buildJsonObject { put("name", JsonPrimitive(device)) }.toString()
        val status = ubus("ubus call network.device status ${shellQuote(arg)}", DeviceStatusDto.serializer())
        return Counters(status.statistics.rxBytes, status.statistics.txBytes)
    }

    suspend fun wifiNetworks(): List<WifiNetwork> {
        val radios = radios()
        val counts = radios.values.flatMap { it.interfaces }.filter { it.config.mode == "ap" }
            .mapNotNull { it.ifname }.associateWith { clientCount(it) }
        return wifiOf(radios) { counts[it] ?: 0 }
    }

    private fun wifiOf(radios: Map<String, RadioDto>, clientCount: (String) -> Int): List<WifiNetwork> =
        radios.values.flatMap { radio ->
            radio.interfaces.filter { it.config.mode == "ap" }.map { iface ->
                WifiNetwork(
                    ifname = iface.ifname,
                    ssid = iface.config.ssid,
                    band = radio.config.toBand(),
                    encryption = iface.config.encryption,
                    up = radio.up && iface.ifname != null,
                    clientCount = iface.ifname?.let { clientCount(it) } ?: 0,
                )
            }
        }

    /** Unexpired DHCP leases; null when the device runs no DHCP server. */
    suspend fun leaseCount(): Int? {
        // The router's own clock comes first: lease expiry times are in its time, which may not match the phone's.
        val result = ssh.exec("date +%s; cat /tmp/dhcp.leases 2>/dev/null")
        if (result.exitCode != 0) return null
        return countActiveLeases(result.stdout)
    }

    /** A missing or failing hostapd object must not break the Wi-Fi list, so this never throws RouterError. */
    private suspend fun clientCount(ifname: String): Int {
        if (!SAFE_IFNAME.matches(ifname)) return 0
        return clientsIn(ssh.exec("ubus call hostapd.$ifname get_clients"))
    }

    private fun clientsIn(result: ExecResult): Int {
        if (result.exitCode != 0) return 0
        return try {
            json.decodeFromString(HostapdClientsDto.serializer(), result.stdout).clients.size
        } catch (_: SerializationException) {
            0
        } catch (_: IllegalArgumentException) {
            0
        }
    }

    /**
     * Home's slow data in one command instead of one per source. Every round trip costs tens of
     * milliseconds over Wi-Fi or a VPN, and there were eight or more of them, one per Wi-Fi
     * network's client list among them.
     */
    suspend fun homeReading(): HomeReading {
        // Each separate command had 10 seconds; the batch does the work of all of them.
        val result = ssh.exec(HOME_BATCH, timeoutMs = BATCH_TIMEOUT_MS)
        val sections = parseBatch(result.stdout)
        fun <T> read(name: String, serializer: DeserializationStrategy<T>): T? {
            val section = sections[name] ?: return null
            return try {
                decode(BATCH_COMMANDS.getValue(name), ExecResult(section.exitCode, section.text, ""), serializer)
            } catch (_: RouterError) {
                null
            }
        }
        val board = read("board", BoardDto.serializer())
        val info = read("info", InfoDto.serializer())
        val radios = read("wireless", MapSerializer(String.serializer(), RadioDto.serializer()))
        val dump = read("interfaces", InterfaceDumpDto.serializer())
        val clients = sections.filterKeys { it.startsWith(CLIENTS) }.mapKeys { it.key.removePrefix(CLIENTS) }
        val wifi = radios?.let { found ->
            wifiOf(found) { ifname -> clients[ifname]?.let { clientsIn(ExecResult(it.exitCode, it.text, "")) } ?: 0 }
        }
        val leases = sections["leases"]?.takeIf { it.exitCode == 0 }?.let { countActiveLeases(it.text) }
        val wifiMacs = clients.values.flatMap { macsIn(it) }.toSet()
        val neighbours = sections["neigh"]?.takeIf { it.exitCode == 0 }?.let { parseNeighbours(it.text) }
        // grep exits 1 when the firewall has no zone with networks; that is an answer, not a failure.
        val wanNetworks = sections["zones"]?.takeIf { it.exitCode == 0 || it.exitCode == 1 }?.let { wanZoneNetworksFromShow(it.text) }
        val online = if (neighbours != null && wanNetworks != null && dump != null) {
            val wan = dump.interfaces.filter { it.name in wanNetworks }.flatMap { listOfNotNull(it.device, it.l3Device) }.toSet()
            (wifiMacs + neighbours.filter { it.device !in wan }.map { it.mac }).size
        } else {
            null
        }
        return HomeReading(
            system = if (board != null && info != null) toSystemInfo(board, info) else null,
            wifi = wifi,
            leases = leases,
            uplinkRead = dump != null,
            uplink = dump?.uplinkDevice(radios?.clientNetworks().orEmpty()),
            answered = sections.isNotEmpty(),
            online = online,
        )
    }

    /** MACs in one hostapd client list, upper case; none when the list failed. */
    private fun macsIn(section: BatchSection): List<String> {
        if (section.exitCode != 0) return emptyList()
        return try {
            json.decodeFromString(HostapdClientsDto.serializer(), section.text).clients.keys.map(::normalMac)
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    private suspend fun <T> ubus(command: String, serializer: DeserializationStrategy<T>): T = decode(command, ssh.exec(command), serializer)

    private fun <T> decode(command: String, result: ExecResult, serializer: DeserializationStrategy<T>): T {
        if (result.exitCode != 0) {
            if (result.exitCode == 127 || result.stderr.contains("not found")) throw RouterError.NotOpenWrt()
            throw RouterError.CommandFailed(command, result.stderr.trim())
        }
        return try {
            json.decodeFromString(serializer, result.stdout)
        } catch (_: SerializationException) {
            throw RouterError.BadResponse(command)
        } catch (_: IllegalArgumentException) {
            throw RouterError.BadResponse(command)
        }
    }

    companion object {
        private val SAFE_IFNAME = Regex("[A-Za-z0-9_.-]+")
        internal const val CLIENTS = "clients "
        private const val BATCH_TIMEOUT_MS = 20_000L
        const val MARK = "@@owm "
        const val MARK_RC = "@@owm-rc "

        internal val BATCH_COMMANDS = linkedMapOf(
            "board" to "ubus call system board",
            "info" to "ubus call system info",
            "wireless" to "ubus call network.wireless status",
            "interfaces" to "ubus call network.interface dump",
            // The router's own clock comes first: lease expiry times are in its time.
            "leases" to "date +%s; cat /tmp/dhcp.leases 2>/dev/null",
            // Wired devices: the Clients tab lists them from this table, whoever gave them their address.
            "neigh" to "ip -4 neigh show",
            // Zones and their networks only, to leave out neighbours on the internet side.
            "zones" to "uci -q show firewall | grep -E '=zone\$|\\.network='",
        )

        /**
         * Ends a section. The newline comes first because output need not end with one (a lease file
         * saved without it): the end line must always start a line of its own, or the section is lost.
         */
        private const val END = "printf '\\n$MARK_RC%s\\n' \"\$?\""

        /**
         * One script, one section per source: a start line with its name, the output, and an end
         * line with its exit code. No section can end the script early, and stderr is not needed.
         */
        val HOME_BATCH: String = (
            BATCH_COMMANDS.map { (name, command) -> "echo '$MARK$name'; $command; $END" } +
                // Client lists for every access point hostapd runs, whatever the Wi-Fi config says.
                (
                    "for o in \$(ubus list 'hostapd.*' 2>/dev/null); do echo \"$MARK$CLIENTS\${o#hostapd.}\"; " +
                        "ubus call \"\$o\" get_clients; $END; done"
                    )
            ).joinToString("\n", postfix = "\n")
    }
}
