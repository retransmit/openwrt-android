package dev.openwrtmanager.app.vpn

import dev.openwrtmanager.app.apply.ChangeSet
import dev.openwrtmanager.app.clients.Planned
import dev.openwrtmanager.app.clients.cidrRange
import dev.openwrtmanager.app.clients.ipv4ToLong
import dev.openwrtmanager.app.clients.longToIpv4
import dev.openwrtmanager.app.firewall.PortForwards
import dev.openwrtmanager.app.uci.UciBatch
import dev.openwrtmanager.app.uci.UciConfig
import dev.openwrtmanager.app.uci.UciSection
import dev.openwrtmanager.app.wifi.configuredSubnets

/** What the person typed when setting up the server. */
data class SetupInput(val port: String, val endpoint: String)

enum class TunnelMode { ALL_TRAFFIC, HOME_ONLY }

enum class VpnProblem { BAD_PORT, BAD_ENDPOINT, BAD_KEY, BAD_NAME, NO_WAN_ZONE, NO_FREE_RANGE, PORT_IN_USE, ALREADY_SET_UP, RANGE_FULL }

/** How a device would reach the router at an address. */
enum class EndpointKind {
    /** A public address: reachable when the router is the one facing the internet. */
    PUBLIC,

    /** A private or link-local address: only reachable from outside when the router in front forwards the port. */
    PRIVATE,

    /** 100.64.0.0/10: the provider shares one public address among many homes, so nothing from outside gets in. */
    SHARED,

    /** A host name, such as a dynamic DNS name. */
    NAME,
    INVALID,
}

/** A device on the VPN. [address] is its VPN address without the prefix length. */
data class VpnPeer(val section: String, val name: String?, val publicKey: String?, val address: String?, val index: Int)

/** A WireGuard interface on the router. [address] is the router's own VPN address with its prefix, such as 10.7.0.1/24. */
data class VpnServer(
    val iface: String,
    val port: Int?,
    val address: String?,
    val endpoint: String?,
    val zone: String?,
    val peers: List<VpnPeer>,
)

/** Both halves of a WireGuard key, in base64. The private half is never stored by the app. */
data class KeyPair(val privateKey: String, val publicKey: String) {
    override fun toString(): String = "KeyPair(public=$publicKey)"
}

data class PeerStatus(val lastHandshake: Long?, val received: Long, val sent: Long)

/** `wg show dump` for the peers, with the router's clock at the time, in seconds. */
data class VpnStatus(val now: Long?, val peers: Map<String, PeerStatus>)

sealed interface PeerPlan {
    data class Ready(val change: ChangeSet, val address: String) : PeerPlan
    data class Problem(val problem: VpnProblem) : PeerPlan
}

/**
 * A WireGuard server on the router: the `wg0` interface, an own firewall zone that reaches the home
 * network and the internet, and a rule opening the UDP port. Keys are made on the router with `wg`;
 * private keys never appear in a summary.
 */
object WireGuard {
    const val PACKAGE = "wireguard-tools"

    /**
     * The `wg` tool and netifd's handler for WireGuard interfaces, which both come with the package.
     * The handler is a shell script on older releases and a ucode file on newer ones and snapshots.
     */
    const val CHECK_COMMAND = "command -v wg >/dev/null && { [ -e /lib/netifd/proto/wireguard.sh ] || [ -e /lib/netifd/proto/wireguard.uc ]; }"

    /** The protocols netifd has loaded. It looks for them only when it starts, so a fresh install is missing here until then. */
    const val HANDLERS_COMMAND = "ubus call network get_proto_handlers"

    /**
     * Restarts netifd so it loads the WireGuard handler. Detached, so it finishes after this SSH session
     * drops with the rest of the network. Not a config change: nothing to undo.
     */
    const val RESTART_NETWORK_COMMAND = "setsid sh -c 'sleep 2; /etc/init.d/network restart' >/dev/null 2>&1 </dev/null &"

    fun handlerLoaded(handlersJson: String): Boolean = Regex("\"wireguard\"\\s*:").containsMatchIn(handlersJson)

    /** "true" when [iface] is up. */
    fun upCommand(iface: String): String {
        require(IDENT.matches(iface)) { "bad interface: $iface" }
        return "ubus call network.interface.$iface status | jsonfilter -e @.up"
    }

    /** A new private key, then its public key, one per line. */
    const val KEY_PAIR_COMMAND = "k=\$(wg genkey) && echo \"\$k\" && echo \"\$k\" | wg pubkey"

    const val DEFAULT_PORT = 51820
    const val ENDPOINT_OPTION = "owm_endpoint"
    private const val IFACE = "wg0"
    private const val RULE = "owm_wg_in"
    private const val N = "network"
    private const val F = "firewall"
    private val KEY = Regex("[A-Za-z0-9+/]{43}=")
    private val IDENT = Regex("[A-Za-z0-9_]{1,15}")
    private val LABEL = Regex("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

    fun isKey(text: String): Boolean = KEY.matches(text)

    /** The router's public key for [iface], worked out on the router so the private key stays there. */
    fun publicKeyCommand(iface: String): String {
        require(IDENT.matches(iface)) { "bad interface: $iface" }
        return "uci -q get network.$iface.private_key | wg pubkey"
    }

    /** The router's clock, then one line per peer. The first dump line, which holds the private key, never leaves the router. */
    fun statusCommand(iface: String): String {
        require(IDENT.matches(iface)) { "bad interface: $iface" }
        return "date +%s; wg show $iface dump 2>/dev/null | tail -n +2"
    }

    /**
     * netifd reads a WireGuard interface's peers only when the interface comes up, so a device added
     * or removed takes effect, and a removed one loses access, only after this. Devices reconnect within seconds.
     */
    fun restartCommand(iface: String): String {
        require(IDENT.matches(iface)) { "bad interface: $iface" }
        return "ifup $iface"
    }

    fun parseKeyPair(text: String): KeyPair? {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size != 2 || !lines.all(::isKey)) return null
        return KeyPair(lines[0], lines[1])
    }

    fun parseStatus(text: String): VpnStatus {
        val lines = text.lines().filter { it.isNotBlank() }
        val now = lines.firstOrNull()?.trim()?.toLongOrNull()
        val peers = lines.drop(1).mapNotNull { line ->
            val f = line.split('\t')
            if (f.size < 7 || !isKey(f[0])) return@mapNotNull null
            val handshake = f[4].toLongOrNull()?.takeIf { it > 0 }
            f[0] to PeerStatus(handshake, f[5].toLongOrNull() ?: 0, f[6].toLongOrNull() ?: 0)
        }.toMap()
        return VpnStatus(now, peers)
    }

    /** The WireGuard interface to manage: `wg0` when there is one, else the first. Null when there is none. */
    fun serverOf(network: UciConfig, firewall: UciConfig): VpnServer? {
        val ifaces = network.ofType("interface").filter { it.opt("proto") == "wireguard" && IDENT.matches(it.name) }
        val iface = ifaces.firstOrNull { it.name == IFACE } ?: ifaces.firstOrNull() ?: return null
        val peers = network.ofType("wireguard_${iface.name}").map { peer ->
            VpnPeer(
                section = peer.name,
                name = peer.opt("description"),
                publicKey = peer.opt("public_key"),
                address = peer.list("allowed_ips").firstOrNull()?.substringBefore('/'),
                index = peer.index,
            )
        }
        val zone = firewall.ofType("zone").firstOrNull { iface.name in it.list("network") }?.let { it.opt("name") ?: it.name }
        return VpnServer(
            iface = iface.name,
            port = iface.opt("listen_port")?.toIntOrNull(),
            address = iface.list("addresses").firstOrNull { ipv4ToLong(it.substringBefore('/')) != null },
            endpoint = iface.opt(ENDPOINT_OPTION),
            zone = zone,
            peers = peers,
        )
    }

    /** What the setup form offers: the stored address, else the router's internet address without its prefix length. */
    fun suggestedEndpoint(stored: String?, wanAddress: String?): String =
        stored ?: wanAddress?.substringBefore('/').orEmpty()

    fun endpointKind(host: String): EndpointKind {
        val text = host.trim()
        if (text.isEmpty() || text.length > 253) return EndpointKind.INVALID
        ipv4ToLong(text)?.let { ip ->
            fun inRange(cidr: String): Boolean {
                val (base, size) = cidrRange(cidr)!!
                return ip in base until base + size
            }
            return when {
                inRange("100.64.0.0/10") -> EndpointKind.SHARED
                PRIVATE_V4.any(::inRange) -> EndpointKind.PRIVATE
                else -> EndpointKind.PUBLIC
            }
        }
        if (':' in text) {
            if (!IPV6.matches(text)) return EndpointKind.INVALID
            val first = text.substringBefore(':').ifEmpty { "0" }.toIntOrNull(16) ?: return EndpointKind.INVALID
            return when {
                first and 0xfe00 == 0xfc00 -> EndpointKind.PRIVATE
                first and 0xffc0 == 0xfe80 -> EndpointKind.PRIVATE
                else -> EndpointKind.PUBLIC
            }
        }
        val labels = text.removeSuffix(".").split('.')
        if (labels.all { LABEL.matches(it) } && labels.last().any { it.isLetter() }) return EndpointKind.NAME
        return EndpointKind.INVALID
    }

    fun setUp(input: SetupInput, network: UciConfig, firewall: UciConfig, usedSubnets: List<String>, privateKey: String): Planned<VpnProblem> {
        if (serverOf(network, firewall) != null) return Planned.Problem(VpnProblem.ALREADY_SET_UP)
        val port = parsePort(input.port) ?: return Planned.Problem(VpnProblem.BAD_PORT)
        val endpoint = input.endpoint.trim()
        if (endpointKind(endpoint) == EndpointKind.INVALID) return Planned.Problem(VpnProblem.BAD_ENDPOINT)
        if (!isKey(privateKey)) return Planned.Problem(VpnProblem.BAD_KEY)
        val wanZone = zoneHolding(firewall, "wan") ?: return Planned.Problem(VpnProblem.NO_WAN_ZONE)
        if (udpPortTaken(firewall, wanZone, port)) return Planned.Problem(VpnProblem.PORT_IN_USE)
        val subnet = pickRange(usedSubnets + configuredSubnets(network)) ?: return Planned.Problem(VpnProblem.NO_FREE_RANGE)
        val routerAddress = subnet.substringBefore('/').substringBeforeLast('.') + ".1/24"
        val lanZone = zoneHolding(firewall, "lan")
        val zone = freeName(firewall, "vpn")

        val batch = UciBatch()
        batch.section(N, IFACE, "interface")
        batch.set(N, IFACE, "proto", "wireguard")
        batch.set(N, IFACE, "private_key", privateKey)
        batch.set(N, IFACE, "listen_port", port.toString())
        batch.addList(N, IFACE, "addresses", routerAddress)
        batch.set(N, IFACE, ENDPOINT_OPTION, endpoint)

        batch.section(F, zone, "zone")
        batch.set(F, zone, "name", zone)
        batch.addList(F, zone, "network", IFACE)
        // Like the home network: VPN devices may use the router (DNS) and reach what it forwards them to.
        batch.set(F, zone, "input", "ACCEPT")
        batch.set(F, zone, "output", "ACCEPT")
        batch.set(F, zone, "forward", "REJECT")
        if (lanZone != null) forwarding(batch, "${zone}_lan", zone, lanZone)
        forwarding(batch, "${zone}_wan", zone, wanZone)

        batch.section(F, RULE, "rule")
        batch.set(F, RULE, "name", "Allow-WireGuard")
        batch.set(F, RULE, "src", wanZone)
        batch.set(F, RULE, "proto", "udp")
        batch.set(F, RULE, "dest_port", port.toString())
        batch.set(F, RULE, "target", "ACCEPT")

        val summary = listOf(
            "Set up a WireGuard VPN on UDP port $port",
            "Give VPN devices their own address range, $subnet",
            if (lanZone != null) "VPN devices can reach your home network and the internet" else "VPN devices can reach the internet",
            "Open UDP port $port to the internet",
        )
        // No health check: it also expects DHCP, which a VPN never has. The VPN tab shows whether wg0 is up.
        return Planned.Ready(ChangeSet.of("Set up VPN", summary, batch))
    }

    fun addPeer(server: VpnServer, name: String, publicKey: String): PeerPlan {
        val label = name.trim()
        if (label.isEmpty() || label.length > 32 || label.any { it.code < 0x20 || it.code == 0x7f }) return PeerPlan.Problem(VpnProblem.BAD_NAME)
        if (!isKey(publicKey)) return PeerPlan.Problem(VpnProblem.BAD_KEY)
        val address = nextAddress(server) ?: return PeerPlan.Problem(VpnProblem.RANGE_FULL)
        val type = "wireguard_${server.iface}"
        var n = 1
        val taken = server.peers.map { it.section }.toSet()
        while ("owm_wgpeer_$n" in taken) n++
        val section = "owm_wgpeer_$n"
        val batch = UciBatch()
            .section(N, section, type)
            .set(N, section, "description", label)
            .set(N, section, "public_key", publicKey)
            .addList(N, section, "allowed_ips", "$address/32")
        return PeerPlan.Ready(ChangeSet.of("Add VPN device", listOf("Add $label to the VPN at $address"), batch, afterReload = restartCommand(server.iface)), address)
    }

    fun removePeer(server: VpnServer, peer: VpnPeer): ChangeSet {
        require(peer in server.peers) { "not a device of ${server.iface}" }
        val summary = listOf("Remove ${peer.name ?: peer.address ?: "the device"} from the VPN")
        return ChangeSet.of("Remove VPN device", summary, UciBatch().delete(N, peer.section), afterReload = restartCommand(server.iface))
    }

    fun setEndpoint(server: VpnServer, host: String): Planned<VpnProblem> {
        val endpoint = host.trim()
        if (endpointKind(endpoint) == EndpointKind.INVALID) return Planned.Problem(VpnProblem.BAD_ENDPOINT)
        val batch = UciBatch().set(N, server.iface, ENDPOINT_OPTION, endpoint)
        return Planned.Ready(ChangeSet.of("Change VPN address", listOf("New devices connect to $endpoint"), batch))
    }

    /**
     * Deletes the interface and its devices, its own firewall zone with the forwardings and rules hanging
     * off it, and the rule opening its port. A zone shared with other networks only loses this entry.
     */
    fun removeServer(server: VpnServer, network: UciConfig, firewall: UciConfig): ChangeSet {
        val batch = UciBatch()
        fun deleteAll(config: String, sections: List<UciSection>) = sections.sortedByDescending { it.index }.forEach { batch.delete(config, it.name) }

        deleteAll(N, network.ofType("wireguard_${server.iface}") + listOfNotNull(network[server.iface]))
        val holding = firewall.ofType("zone").filter { server.iface in it.list("network") }
        val (own, shared) = holding.partition { zone -> zone.list("network").all { it == server.iface } }
        val ownNames = own.map { it.opt("name") ?: it.name }.toSet()
        val attached = firewall.sections.filter {
            it.type in setOf("forwarding", "rule", "redirect") && (it.opt("src") in ownNames || it.opt("dest") in ownNames)
        }
        val wanZone = zoneHolding(firewall, "wan")
        val opening = firewall.ofType("rule").filter { rule ->
            server.port != null && rule.opt("src") == wanZone && rule.opt("dest") == null &&
                rule.words("proto").map { it.lowercase() } == listOf("udp") && rule.words("dest_port") == listOf(server.port.toString())
        }
        deleteAll(F, (own + attached + opening).distinctBy { it.name })
        shared.forEach { batch.delList(F, it.name, "network", server.iface) }
        val summary = listOf("Remove the WireGuard VPN and its ${server.peers.size} ${if (server.peers.size == 1) "device" else "devices"}") +
            listOfNotNull(server.port?.let { "Close UDP port $it to the internet" })
        return ChangeSet.of("Remove VPN", summary, batch, restartFirewall = own.isNotEmpty())
    }

    /** Address ranges of the networks in the home zone, which "home network only" devices route through the VPN. */
    fun homeSubnets(network: UciConfig, firewall: UciConfig): List<String> {
        val lan = firewall.ofType("zone").firstOrNull { (it.opt("name") ?: it.name) == "lan" || "lan" in it.list("network") } ?: return emptyList()
        return lan.list("network").flatMap { name ->
            network[name]?.takeIf { it.type == "interface" }?.let { configuredSubnets(UciConfig(N, listOf(it))) }.orEmpty()
        }.distinct()
    }

    /** The network an interface address sits in: 10.7.0.1/24 is in 10.7.0.0/24. Null when it is not IPv4 CIDR. */
    fun rangeOf(address: String): String? {
        val bits = address.substringAfter('/', "")
        val (base, _) = cidrRange(address) ?: return null
        return "${longToIpv4(base)}/$bits"
    }

    /** The text the WireGuard app imports, as a file or a QR code. */
    fun clientConfig(server: VpnServer, serverPublicKey: String, privateKey: String, address: String, mode: TunnelMode, homeSubnets: List<String>): String {
        val routerAddress = server.address?.substringBefore('/')
        val range = server.address?.let(::rangeOf)
        val host = server.endpoint.orEmpty()
        val endpoint = if (':' in host) "[$host]" else host
        val allowed = when (mode) {
            TunnelMode.ALL_TRAFFIC -> "0.0.0.0/0, ::/0"
            TunnelMode.HOME_ONLY -> (listOfNotNull(range) + homeSubnets).distinct().joinToString(", ")
        }
        return buildString {
            append("[Interface]\n")
            append("PrivateKey = ").append(privateKey).append('\n')
            append("Address = ").append(address).append("/32\n")
            if (routerAddress != null) append("DNS = ").append(routerAddress).append('\n')
            append('\n')
            append("[Peer]\n")
            append("PublicKey = ").append(serverPublicKey).append('\n')
            append("Endpoint = ").append(endpoint).append(':').append(server.port ?: DEFAULT_PORT).append('\n')
            append("AllowedIPs = ").append(allowed).append('\n')
            append("PersistentKeepalive = 25\n")
        }
    }

    private fun parsePort(text: String): Int? = PortForwards.parsePorts(text.trim())?.takeIf { it.first == it.last }?.first

    /** A UDP port forward or open router port on the internet side that covers [port]. */
    private fun udpPortTaken(firewall: UciConfig, wanZone: String, port: Int): Boolean =
        firewall.sections.any { s ->
            if (s.opt("enabled") == "0" || s.opt("src") != wanZone) return@any false
            val protocols = s.words("proto").map { it.lowercase() }.ifEmpty { listOf("tcp", "udp") }
            if ("udp" !in protocols && "all" !in protocols) return@any false
            val ports = when {
                s.type == "redirect" -> s.words("src_dport")
                s.type == "rule" && s.opt("dest") == null && s.opt("target")?.uppercase() == "ACCEPT" -> s.words("dest_port")
                else -> emptyList()
            }
            ports.any { PortForwards.parsePorts(it)?.contains(port) == true }
        }

    private fun pickRange(used: List<String>): String? {
        val taken = used.mapNotNull(::cidrRange)
        for (n in 7..250) {
            val (base, size) = cidrRange("10.$n.0.0/24")!!
            if (taken.none { (b, s) -> b < base + size && base < b + s }) return "10.$n.0.0/24"
        }
        return null
    }

    private fun nextAddress(server: VpnServer): String? {
        val cidr = server.address ?: return null
        val (base, size) = cidrRange(cidr) ?: return null
        val used = (server.peers.mapNotNull { it.address } + cidr.substringBefore('/')).mapNotNull(::ipv4ToLong).toSet()
        return (base + 1 until base + size - 1).firstOrNull { it !in used }?.let(::longToIpv4)
    }

    private fun forwarding(batch: UciBatch, section: String, src: String, dest: String) {
        batch.section(F, section, "forwarding")
        batch.set(F, section, "src", src)
        batch.set(F, section, "dest", dest)
    }

    private fun zoneHolding(firewall: UciConfig, network: String): String? =
        firewall.ofType("zone").firstOrNull { network in it.list("network") }?.let { it.opt("name") ?: it.name }

    private fun freeName(firewall: UciConfig, base: String): String {
        val names = firewall.sections.flatMap { listOfNotNull(it.name, it.opt("name")) }.toSet()
        if (base !in names) return base
        var n = 2
        while ("$base$n" in names) n++
        return "$base$n"
    }

    private fun UciSection.words(key: String): List<String> = list(key).flatMap { it.split(' ', '\t') }.filter { it.isNotEmpty() }

    private val PRIVATE_V4 = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "127.0.0.0/8")
    private val IPV6 = Regex("[0-9A-Fa-f:]{2,39}")
}
