package dev.openwrtmanager.app.router

import dev.openwrtmanager.app.apply.ChangeCheck
import dev.openwrtmanager.app.apply.ChangeSet
import dev.openwrtmanager.app.clients.Planned
import dev.openwrtmanager.app.clients.cidrRange
import dev.openwrtmanager.app.clients.ipv4ToLong
import dev.openwrtmanager.app.uci.UciBatch
import dev.openwrtmanager.app.uci.UciConfig
import dev.openwrtmanager.app.uci.UciSection
import dev.openwrtmanager.app.wifi.configuredSubnets

enum class WanProto(val uci: String, val label: String) {
    DHCP("dhcp", "DHCP"),
    STATIC("static", "Static address"),
    PPPOE("pppoe", "PPPoE"),
}

/** How the internet link is set up now. Holds no password, only whether one is stored. */
data class WanSettings(
    val proto: WanProto,
    /** The port or bridge under any VLAN, such as `wan` for `wan.100`. */
    val baseDevice: String,
    val vlan: Int?,
    /** Address with its prefix length, such as 203.0.113.5/24, on a static link. */
    val address: String?,
    val gateway: String?,
    val username: String?,
    val hasPassword: Boolean,
    /** DNS servers set on the link itself; empty means the provider's. */
    val dns: List<String>,
)

/** What the person typed. [password] blank keeps a stored PPPoE password. [dns] is separated by spaces or commas. */
data class WanInput(
    val proto: WanProto,
    val address: String = "",
    val gateway: String = "",
    val username: String = "",
    val password: String = "",
    val vlan: String = "",
    val ownDns: Boolean = false,
    val dns: String = "",
) {
    override fun toString(): String = "WanInput($proto, vlan=$vlan, ownDns=$ownDns)"
}

enum class WanProblem { NOT_EDITABLE, BAD_ADDRESS, BAD_GATEWAY, ADDRESS_CLASH, NEED_DNS, BAD_DNS, BAD_VLAN, NEED_USERNAME, NEED_PASSWORD }

/**
 * Changes how the router reaches the internet: DHCP, a static address or PPPoE, an optional VLAN
 * tag and DNS. IPv6 follows: with PPPoE it runs over the session. Every change carries a check that
 * the router reaches the internet with it, so a mistake is undone instead of kept.
 */
object InternetSettings {
    private const val N = "network"
    private val IFACE = Regex("[A-Za-z0-9_]{1,15}")
    private val VLAN_DEVICE = Regex("(.+)\\.(\\d{1,4})")
    private val IPV6 = Regex("[0-9A-Fa-f:]{2,39}")

    /** Null when [iface] is missing or uses a protocol this screen does not handle. */
    fun current(network: UciConfig, iface: String): WanSettings? {
        val section = network[iface]?.takeIf { it.type == "interface" } ?: return null
        val proto = WanProto.entries.firstOrNull { it.uci == section.opt("proto") } ?: return null
        val device = section.opt("device") ?: return null
        val tagged = VLAN_DEVICE.matchEntire(device)?.takeIf { it.groupValues[2].toInt() in 1..4094 }
        val address = section.opt("ipaddr")?.let { ip ->
            when {
                '/' in ip -> ip
                section.opt("netmask") != null -> configuredSubnets(UciConfig(N, listOf(section))).firstOrNull()
                    ?.let { "${ip.substringBefore('/')}/${it.substringAfter('/')}" }
                else -> null
            }
        }
        return WanSettings(
            proto = proto,
            baseDevice = tagged?.groupValues?.get(1) ?: device,
            vlan = tagged?.groupValues?.get(2)?.toInt(),
            address = address,
            gateway = section.opt("gateway"),
            username = section.opt("username"),
            hasPassword = !section.opt("password").isNullOrEmpty(),
            dns = section.list("dns"),
        )
    }

    /**
     * Waits up to about 50 s for [iface] to come up, then pings from the router. Built here, never from
     * user text; [iface] is checked.
     */
    fun checkCommand(iface: String, ipv6Only: Boolean): String {
        require(IFACE.matches(iface)) { "bad interface: $iface" }
        val ping = if (ipv6Only) {
            "ping -6 -c 2 -W 3 2606:4700:4700::1111 >/dev/null 2>&1"
        } else {
            "{ ping -c 2 -W 3 1.1.1.1 >/dev/null 2>&1 || ping -c 2 -W 3 8.8.8.8 >/dev/null 2>&1; }"
        }
        return "i=0; while [ \$i -lt 50 ]; do [ \"\$(ubus call network.interface.$iface status 2>/dev/null | jsonfilter -e @.up)\" = true ] && break; " +
            "sleep 2; i=\$((i+2)); done; $ping"
    }

    fun plan(network: UciConfig, iface: String, input: WanInput, ipv6Only: Boolean = false): Planned<WanProblem> {
        val now = current(network, iface) ?: return Planned.Problem(WanProblem.NOT_EDITABLE)
        // Never the home network, whatever the caller thinks the way out is: that would cut off every device.
        if (!IFACE.matches(iface) || iface == "lan" || now.baseDevice == "br-lan") return Planned.Problem(WanProblem.NOT_EDITABLE)
        val section = network[iface]!!

        val vlan = input.vlan.trim().takeIf { it.isNotEmpty() }?.let { text ->
            text.toIntOrNull()?.takeIf { it in 1..4094 && text.all(Char::isDigit) } ?: return Planned.Problem(WanProblem.BAD_VLAN)
        }
        val dns = input.dns.split(' ', ',', '\n', '\t').map { it.trim() }.filter { it.isNotEmpty() }
        if (input.ownDns || input.proto == WanProto.STATIC) {
            if (dns.isEmpty()) return Planned.Problem(WanProblem.NEED_DNS)
            if (dns.any { ipv4ToLong(it) == null && !(':' in it && IPV6.matches(it)) }) return Planned.Problem(WanProblem.BAD_DNS)
        }
        val address = input.address.trim()
        val gateway = input.gateway.trim()
        val username = input.username.trim()
        when (input.proto) {
            WanProto.STATIC -> {
                val bits = address.substringAfter('/', "").toIntOrNull()
                val host = ipv4ToLong(address.substringBefore('/'))
                if (host == null || bits == null || bits !in 8..30) return Planned.Problem(WanProblem.BAD_ADDRESS)
                val (base, size) = cidrRange(address)!!
                if (host == base || host == base + size - 1) return Planned.Problem(WanProblem.BAD_ADDRESS)
                val gw = ipv4ToLong(gateway)
                if (gw == null || gw !in base + 1 until base + size - 1 || gw == host) return Planned.Problem(WanProblem.BAD_GATEWAY)
                val others = configuredSubnets(UciConfig(N, network.ofType("interface").filter { it.name != iface }))
                if (others.mapNotNull(::cidrRange).any { (b, s) -> b < base + size && base < b + s }) return Planned.Problem(WanProblem.ADDRESS_CLASH)
            }
            WanProto.PPPOE -> {
                if (username.isEmpty()) return Planned.Problem(WanProblem.NEED_USERNAME)
                if (input.password.isEmpty() && !(now.proto == WanProto.PPPOE && now.hasPassword)) return Planned.Problem(WanProblem.NEED_PASSWORD)
            }
            WanProto.DHCP -> Unit
        }

        val batch = UciBatch()
        fun setIfChanged(option: String, value: String) {
            if (section.opt(option) != value) batch.set(N, iface, option, value)
        }
        fun drop(option: String) {
            if (section.opt(option) != null) batch.delete(N, iface, option)
        }

        setIfChanged("proto", input.proto.uci)
        val device = vlan?.let { "${now.baseDevice}.$it" } ?: now.baseDevice
        setIfChanged("device", device)
        when (input.proto) {
            WanProto.STATIC -> {
                setIfChanged("ipaddr", address)
                drop("netmask")
                setIfChanged("gateway", gateway)
                drop("username")
                drop("password")
            }
            WanProto.PPPOE -> {
                setIfChanged("username", username)
                if (input.password.isNotEmpty()) setIfChanged("password", input.password)
                drop("ipaddr")
                drop("netmask")
                drop("gateway")
            }
            WanProto.DHCP -> {
                drop("ipaddr")
                drop("netmask")
                drop("gateway")
                drop("username")
                drop("password")
            }
        }
        // A static link always uses its own servers; the others take the provider's unless told not to.
        val wantDns = if (input.ownDns || input.proto == WanProto.STATIC) dns else emptyList()
        if (input.proto != WanProto.STATIC && input.ownDns) setIfChanged("peerdns", "0") else drop("peerdns")
        if (wantDns != section.list("dns")) {
            if (section.list("dns").isNotEmpty()) batch.delete(N, iface, "dns")
            wantDns.forEach { batch.addList(N, iface, "dns", it) }
        }

        // IPv6 rides on the PPPoE session (`@wan`), or on the same device as the link otherwise.
        var ipv6Moved = false
        val oldDevice = section.opt("device")
        network.ofType("interface").filter { it.name != iface && it.opt("proto") == "dhcpv6" }.forEach { six ->
            val sixDevice = six.opt("device")
            val follows = sixDevice == "@$iface" || sixDevice == oldDevice
            if (!follows || !IFACE.matches(six.name)) return@forEach
            val want = if (input.proto == WanProto.PPPOE) "@$iface" else device
            if (sixDevice != want) {
                batch.set(N, six.name, "device", want)
                ipv6Moved = input.proto == WanProto.PPPOE
            }
        }

        val summary = mutableListOf<String>()
        summary += when (input.proto) {
            WanProto.DHCP -> "Get an internet address by DHCP"
            WanProto.STATIC -> "Use the fixed address $address through $gateway"
            WanProto.PPPOE -> "Connect to the internet with PPPoE as $username"
        }
        if (vlan != now.vlan) summary += if (vlan != null) "Tag internet traffic with VLAN $vlan" else "Stop tagging internet traffic with a VLAN"
        if (ipv6Moved) summary += "Run IPv6 over the PPPoE connection"
        summary += if (wantDns.isEmpty()) "Use your provider's DNS servers" else "Use the DNS servers ${wantDns.joinToString(", ")}"
        summary += "Keep these settings only if the router reaches the internet with them; otherwise it goes back to the old ones by itself"
        if (batch.isEmpty()) return Planned.Ready(ChangeSet.of("Change internet settings", emptyList(), batch))
        val check = ChangeCheck(checkCommand(iface, ipv6Only), "The router could not reach the internet with the new settings.")
        return Planned.Ready(ChangeSet.of("Change internet settings", summary, batch, verify = check))
    }
}
