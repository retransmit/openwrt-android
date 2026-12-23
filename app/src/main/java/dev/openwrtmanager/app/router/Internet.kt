package dev.openwrtmanager.app.router

import dev.openwrtmanager.app.admin.DiagResult

/** How a device reaches the internet, read from its interfaces. Reads only. */
data class InternetLink(
    /** The OpenWrt interface, for example wan or lan. */
    val iface: String,
    val proto: String,
    val up: Boolean,
    val device: String?,
    val ipv4: String?,
    val gateway: String?,
    val dns: List<String>,
    val ipv6: String?,
    val uptimeSeconds: Long?,
    /** The way out is the home network itself, as on an access point behind a main router. */
    val throughLan: Boolean,
    /** The IPv6 range the provider hands the router for the home network, for example 2001:db8:42::/56. */
    val ipv6Prefix: String? = null,
) {
    /** The router has a public IPv6 address or a delegated prefix, so IPv6 is worth testing. */
    val hasIpv6: Boolean get() = ipv6 != null || ipv6Prefix != null
}

/** Plain name for an OpenWrt interface protocol. */
fun protoLabel(proto: String): String = when (proto) {
    "dhcp" -> "DHCP"
    "static" -> "Static address"
    "pppoe" -> "PPPoE"
    "dhcpv6" -> "DHCPv6"
    "3g", "qmi", "ncm", "mbim", "modemmanager" -> "Mobile data"
    "wireguard" -> "WireGuard"
    "none", "" -> "Not set"
    else -> proto
}

/**
 * The internet link in an interface dump.
 *
 * The first choice is an up interface with an IPv4 default route that no Wi-Fi network is attached
 * to, the same rule Home uses. An access point has no such interface: its default route is on the
 * home network, so that one is taken and marked [InternetLink.throughLan]. With no default route at
 * all, an interface called wan is still shown, down. Null when there is nothing to show.
 */
internal fun InterfaceDumpDto.internetLink(clientNetworks: Set<String>): InternetLink? {
    fun defaultRoute(iface: InterfaceDto) = iface.route.firstOrNull { it.target == "0.0.0.0" && it.mask == 0 }
    val candidates = interfaces.filter { it.up && it.name != "loopback" && defaultRoute(it) != null }
    val chosen = candidates.firstOrNull { it.name !in clientNetworks }
        ?: candidates.firstOrNull()
        ?: interfaces.firstOrNull { it.name == "wan" }
        ?: return null
    // IPv6 often lives on a sibling interface (wan6) on the same device.
    val siblings = interfaces.filter { it.up && it.l3Device != null && it.l3Device.isNotEmpty() && it.l3Device == chosen.l3Device }
    val ipv6 = (listOf(chosen) + siblings).flatMap { it.ipv6 }
        .map { it.address }
        .firstOrNull { it.isNotEmpty() && !it.lowercase().startsWith("fe80") }
    val prefix = (listOf(chosen) + siblings).flatMap { it.ipv6Prefix }
        .firstOrNull { it.address.isNotEmpty() && !it.address.lowercase().startsWith("fe80") }
        ?.let { "${it.address}/${it.mask}" }
    val dns = (chosen.dnsServer + siblings.flatMap { it.dnsServer }).filter { it.isNotEmpty() }.distinct()
    return InternetLink(
        iface = chosen.name,
        proto = chosen.proto,
        up = chosen.up,
        device = chosen.l3Device?.takeIf { it.isNotEmpty() },
        ipv4 = chosen.ipv4.firstOrNull()?.let { "${it.address}/${it.mask}" },
        gateway = defaultRoute(chosen)?.nexthop?.takeIf { it.isNotEmpty() && it != "0.0.0.0" },
        dns = dns,
        ipv6 = ipv6,
        uptimeSeconds = chosen.uptime?.takeIf { chosen.up },
        throughLan = chosen.name in clientNetworks,
        ipv6Prefix = prefix,
    )
}

/** What a connection test found, with one sentence for people. */
data class InternetCheck(
    /** Null when the link has no gateway to ping. */
    val gateway: DiagResult?,
    val internet: DiagResult,
    val names: DiagResult,
    val ok: Boolean,
    val verdict: String,
    /** Null when the link has no IPv6 to test. */
    val ipv6: DiagResult? = null,
)

object InternetTest {
    /** Pinged to tell "no internet" from "no names". */
    const val INTERNET_TARGET = "1.1.1.1"

    /** Looked up to check DNS; the same name Diagnostics uses. */
    const val NAME_TARGET = "openwrt.org"

    /** Pinged to check IPv6 gets through: Cloudflare's resolver, the IPv6 twin of 1.1.1.1. */
    const val IPV6_TARGET = "2606:4700:4700::1111"

    fun verdict(
        gateway: DiagResult?,
        internet: DiagResult,
        names: DiagResult,
        throughLan: Boolean,
        ipv6: DiagResult? = null,
    ): InternetCheck {
        val upstream = if (throughLan) "your main router" else "its gateway"
        val (ok, text) = when {
            internet.ok && names.ok -> true to when {
                ipv6 == null -> "The internet works."
                ipv6.ok -> "The internet works, over both IPv4 and IPv6."
                else -> "The internet works over IPv4, but IPv6 does not get through."
            }
            internet.ok -> false to "The internet is reachable, but name lookups fail. Check the DNS servers."
            gateway == null -> false to "The router cannot reach the internet."
            gateway.ok -> false to if (throughLan) {
                "The router reaches your main router, but not the internet beyond it."
            } else {
                "The router reaches its gateway, but not the internet. The problem is likely the modem or your provider."
            }
            else -> false to "The router cannot reach $upstream (${gateway.target}). " +
                if (throughLan) "Check the cable or link to it." else "Check the cable and the modem."
        }
        return InternetCheck(gateway, internet, names, ok, text, ipv6)
    }
}
