package dev.openwrtmanager.app.demo

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The moment a sample answer is for: wall clock, and time since this demo connection opened. */
internal data class DemoClock(val nowMillis: Long, val elapsedMs: Long) {
    val epochSeconds: Long get() = nowMillis / 1000
    val local: LocalDateTime get() = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), ZoneId.systemDefault()).withNano(0)
}

/** A device on the demo network. Made up: invented names and locally administered addresses. */
internal data class DemoDevice(
    val name: String,
    val mac: String,
    val ip: String,
    /** Wi-Fi interface it is associated with, or null for a wired device. */
    val ap: String?,
    /** The bridge it is seen on. */
    val device: String,
    val signal: Int = 0,
    val reserved: Boolean = false,
    /** Bytes this month, for the data usage column; zero leaves it out. */
    val downloaded: Long = 0,
    val uploaded: Long = 0,
)

/**
 * Sample answers for [DemoSshExecutor]. Everything is made up: private and documentation address
 * ranges (192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24, 2001:db8::/32), invented names, and
 * locally administered hardware addresses.
 */
internal object DemoData {
    private const val GB = 1_000_000_000L
    private const val MB = 1_000_000L
    private const val BOOT_UPTIME_S = 4 * 86_400L + 3 * 3_600L

    const val WAN_GATEWAY = "198.51.100.1"
    private const val WAN_IP = "203.0.113.45"
    private const val LOOKUP_ADDRESS = "192.0.2.80"

    /** A device in the Clients list that is paused, and one that is blocked. */
    const val PAUSED_MAC = "02:de:00:00:00:02"
    const val BLOCKED_MAC = "02:de:00:00:00:08"

    val DEVICES = listOf(
        DemoDevice("Pixel-8", "02:de:00:00:00:01", "192.168.1.101", "phy1-ap0", "br-lan.1", -48, downloaded = 38 * GB, uploaded = 4 * GB),
        DemoDevice("Galaxy-Tab", PAUSED_MAC, "192.168.1.102", "phy1-ap0", "br-lan.1", -61, downloaded = 21 * GB, uploaded = 900 * MB),
        DemoDevice("MacBook-Air", "02:de:00:00:00:03", "192.168.1.103", "phy1-ap0", "br-lan.1", -55, downloaded = 64 * GB, uploaded = 12 * GB),
        DemoDevice("iPhone", "02:de:00:00:00:04", "192.168.1.104", "phy0-ap0", "br-lan.1", -63, downloaded = 17 * GB, uploaded = 2 * GB),
        DemoDevice("Visitor-Phone", "02:de:00:00:00:05", "192.168.2.120", "phy0-ap1", "br-guest", -67, downloaded = 700 * MB, uploaded = 80 * MB),
        DemoDevice("Smart-Plug", "02:de:00:00:00:06", "192.168.20.50", "phy0-ap2", "br-lan.20", -58),
        DemoDevice("Thermostat", "02:de:00:00:00:07", "192.168.20.51", "phy0-ap2", "br-lan.20", -62),
        DemoDevice("Doorbell-Cam", BLOCKED_MAC, "192.168.20.52", "phy0-ap2", "br-lan.20", -70),
        DemoDevice("Desktop-PC", "02:de:00:00:00:09", "192.168.1.10", null, "br-lan.1", reserved = true, downloaded = 112 * GB, uploaded = 18 * GB),
        DemoDevice("NAS", "02:de:00:00:00:0a", "192.168.1.20", null, "br-lan.1", reserved = true, downloaded = 9 * GB, uploaded = 46 * GB),
        DemoDevice("Printer", "02:de:00:00:00:0b", "192.168.1.30", null, "br-lan.1"),
        DemoDevice("Living-Room-TV", "02:de:00:00:00:0c", "192.168.1.40", null, "br-lan.1", downloaded = 85 * GB, uploaded = 1 * GB),
    )

    /** Wi-Fi interfaces: name, radio, SSID, network, frequency. */
    private data class Ap(val ifname: String, val radio: String, val ssid: String, val network: String, val freq: Int)

    private val APS = listOf(
        Ap("phy0-ap0", "radio0", "Demo Home", "lan", 2437),
        Ap("phy1-ap0", "radio1", "Demo Home", "lan", 5180),
        Ap("phy0-ap1", "radio0", "Demo Guest", "guest", 2437),
        Ap("phy0-ap2", "radio0", "Demo IoT", "iot", 2437),
    )
    val AP_NAMES: List<String> = APS.map { it.ifname }

    private fun obj(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject(build).toString()

    // ---- system ----

    fun board() = obj {
        put("kernel", "6.12.40")
        put("hostname", Demo.NAME)
        put("system", "ARMv8 Processor rev 4")
        put("model", "GL.iNet GL-MT6000")
        put("board_name", "glinet,gl-mt6000")
        put("release", buildJsonObject {
            put("distribution", "OpenWrt"); put("version", "25.12.0"); put("revision", "r30001")
            put("target", "mediatek/filogic"); put("description", "OpenWrt 25.12.0 r30001")
        })
    }

    fun info(c: DemoClock) = obj {
        put("localtime", c.epochSeconds)
        put("uptime", BOOT_UPTIME_S + c.elapsedMs / 1000)
        put("load", buildJsonArray { add(JsonPrimitive(9830)); add(JsonPrimitive(7864)); add(JsonPrimitive(6553)) })
        put("memory", buildJsonObject {
            put("total", 1_016_201_216L); put("free", 612_000_000L); put("shared", 1_310_720L)
            put("buffered", 4_096L); put("available", 735_000_000L); put("cached", 120_000_000L)
        })
        put("root", buildJsonObject { put("total", 7_340_032L); put("free", 6_100_000L); put("used", 1_240_032L); put("avail", 6_100_000L) })
        put("swap", buildJsonObject { put("total", 0); put("free", 0) })
    }

    // ---- interfaces ----

    private fun address(ip: String, mask: Int) = buildJsonArray { add(buildJsonObject { put("address", ip); put("mask", mask) }) }

    fun interfaceDump(c: DemoClock): String {
        val uptime = BOOT_UPTIME_S - 120 + c.elapsedMs / 1000
        fun lanLike(name: String, device: String, ip: String) = buildJsonObject {
            put("interface", name); put("up", true); put("proto", "static"); put("uptime", uptime)
            put("device", device); put("l3_device", device)
            put("ipv4-address", address(ip, 24)); put("route", JsonArray(emptyList()))
        }
        val list = buildJsonArray {
            add(lanLike("lan", "br-lan.1", "192.168.1.1"))
            add(lanLike("guest", "br-guest", "192.168.2.1"))
            add(lanLike("iot", "br-lan.20", "192.168.20.1"))
            add(buildJsonObject {
                put("interface", "loopback"); put("up", true); put("proto", "static"); put("device", "lo"); put("l3_device", "lo")
                put("ipv4-address", address("127.0.0.1", 8)); put("route", JsonArray(emptyList()))
            })
            add(buildJsonObject {
                put("interface", "wan"); put("up", true); put("proto", "pppoe"); put("uptime", uptime)
                put("device", "wan"); put("l3_device", "pppoe-wan")
                put("ipv4-address", address(WAN_IP, 32))
                put("route", buildJsonArray { add(buildJsonObject { put("target", "0.0.0.0"); put("mask", 0); put("nexthop", WAN_GATEWAY) }) })
                put("dns-server", buildJsonArray { add(JsonPrimitive("198.51.100.53")); add(JsonPrimitive("198.51.100.54")) })
            })
            add(buildJsonObject {
                put("interface", "wan6"); put("up", true); put("proto", "dhcpv6"); put("uptime", uptime)
                put("device", "pppoe-wan"); put("l3_device", "pppoe-wan")
                put("ipv6-address", address("2001:db8:42::45", 64)); put("route", JsonArray(emptyList()))
                put("ipv6-prefix", address("2001:db8:4200::", 56))
            })
        }
        return obj { put("interface", list) }
    }

    /** Traffic counters that grow steadily, so the speed graph moves. */
    fun deviceStatus(name: String, c: DemoClock): String {
        // Bytes per millisecond: about 6 MB/s down and 0.8 MB/s up on the internet side.
        val (rxBase, rxRate, txBase, txRate) = when {
            name.startsWith("pppoe") || name == "wan" -> listOf(412 * GB, 6_000L, 58 * GB, 800L)
            // Home, guest and IoT carry very different amounts.
            name.contains("guest") -> listOf(2 * GB, 40L, 9 * GB, 260L)
            name.endsWith(".20") -> listOf(4 * GB, 20L, 1 * GB, 30L)
            else -> listOf(55 * GB, 750L, 380 * GB, 5_400L)
        }
        return obj {
            put("type", "Network device"); put("up", true); put("carrier", true); put("mtu", 1500)
            put("statistics", buildJsonObject {
                put("rx_bytes", rxBase + c.elapsedMs * rxRate); put("tx_bytes", txBase + c.elapsedMs * txRate)
                put("rx_packets", 290_000_000L + c.elapsedMs * 4); put("tx_packets", 61_000_000L + c.elapsedMs)
            })
        }
    }

    // ---- Wi-Fi ----

    fun wirelessStatus(): String {
        fun radio(name: String, band: String, channel: String, htmode: String) = buildJsonObject {
            put("up", true); put("pending", false)
            put("config", buildJsonObject { put("band", band); put("channel", channel); put("htmode", htmode) })
            put("interfaces", buildJsonArray {
                APS.filter { it.radio == name }.forEach { ap ->
                    add(buildJsonObject {
                        put("section", ap.ifname.replace("-", "_")); put("ifname", ap.ifname)
                        put("config", buildJsonObject {
                            put("mode", "ap"); put("ssid", ap.ssid); put("encryption", if (ap.network == "lan") "sae-mixed" else "psk2")
                            put("network", buildJsonArray { add(JsonPrimitive(ap.network)) })
                        })
                    })
                }
            })
        }
        return obj {
            put("radio0", radio("radio0", "2g", "6", "HE20"))
            put("radio1", radio("radio1", "5g", "36", "HE80"))
        }
    }

    fun hostapdClients(ifname: String): String? {
        val ap = APS.firstOrNull { it.ifname == ifname } ?: return null
        return obj {
            put("freq", ap.freq)
            put("clients", buildJsonObject {
                DEVICES.filter { it.ap == ifname }.forEach { d ->
                    put(d.mac, buildJsonObject { put("auth", true); put("assoc", true); put("authorized", true); put("signal", d.signal) })
                }
            })
        }
    }

    private val DEMO_RATES = listOf(866_700, 585_000, 144_400, 72_200)

    fun assoclist(ifname: String, c: DemoClock): String? {
        if (APS.none { it.ifname == ifname }) return null
        return obj {
            put("results", buildJsonArray {
                DEVICES.filter { it.ap == ifname }.forEachIndexed { i, d ->
                    add(buildJsonObject {
                        put("mac", d.mac.uppercase()); put("signal", d.signal); put("signal_avg", d.signal - 1); put("noise", -95)
                        put("inactive", 200 + i * 90); put("connected_time", 3_600 + i * 1_700 + c.elapsedMs / 1000); put("authorized", true)
                        val down = DEMO_RATES[i % DEMO_RATES.size]
                        put("tx", buildJsonObject { put("rate", down); put("mhz", 80) })
                        put("rx", buildJsonObject { put("rate", down / 2); put("mhz", 80) })
                    })
                }
            })
        }
    }

    /** Neighbouring networks heard by a radio, and the channels it may use. */
    fun channelScan(radio: String): String? {
        val (heard, allowed) = when (radio) {
            "radio0" -> listOf(
                Triple("Neighbor-2G", 1, -58), Triple("Cafe Wi-Fi", 1, -71), Triple("Upstairs", 11, -64), Triple("Printer-Direct", 11, -77),
            ) to (1..11).map { it to 2407 + 5 * it }
            "radio1" -> listOf(
                Triple("Neighbor-5G", 149, -66), Triple("Upstairs-5G", 157, -73),
            ) to listOf(36, 40, 44, 48, 149, 153, 157, 161, 165).map { it to 5000 + 5 * it }
            else -> return null
        }
        val scan = obj {
            put("results", buildJsonArray {
                heard.forEachIndexed { i, (ssid, channel, signal) ->
                    add(buildJsonObject {
                        put("ssid", ssid); put("bssid", "02:de:aa:00:00:%02x".format(i + 1))
                        put("channel", channel); put("mhz", if (channel < 15) 2407 + 5 * channel else 5000 + 5 * channel)
                        put("signal", signal); put("quality", 40); put("quality_max", 70)
                    })
                }
            })
        }
        val freq = obj {
            put("results", buildJsonArray {
                allowed.forEach { (channel, mhz) -> add(buildJsonObject { put("channel", channel); put("mhz", mhz); put("restricted", false); put("flags", JsonArray(emptyList())) }) }
            })
        }
        return "@@owm scan\n$scan\n@@owm freq\n$freq\n"
    }

    // ---- clients ----

    fun leases(c: DemoClock): String = buildString {
        append(c.epochSeconds).append('\n')
        DEVICES.forEachIndexed { i, d ->
            val expiry = if (d.reserved) 0 else c.epochSeconds + 30_000 + i * 997
            append("$expiry ${d.mac} ${d.ip} ${d.name} 01:${d.mac}\n")
        }
    }

    fun neighbours(): String = buildString {
        DEVICES.forEach { d ->
            val state = if (d.ap == null) "REACHABLE" else "STALE"
            append("${d.ip} dev ${d.device} lladdr ${d.mac} $state\n")
        }
        append("$WAN_GATEWAY dev pppoe-wan lladdr 02:de:ff:00:00:01 REACHABLE\n")
    }

    fun hostHints(): String = obj {
        DEVICES.forEach { d ->
            put(d.mac.uppercase(), buildJsonObject {
                put("ipaddrs", buildJsonArray { add(JsonPrimitive(d.ip)) }); put("ip6addrs", JsonArray(emptyList())); put("name", "${d.name}.lan")
            })
        }
    }

    fun usage(c: DemoClock): String {
        val rows = buildJsonArray {
            DEVICES.filter { it.downloaded > 0 }.forEach { d ->
                // Busy devices keep counting while the demo is open.
                val grow = c.elapsedMs * (d.downloaded / (40 * GB) + 1) * 50
                add(buildJsonArray {
                    add(JsonPrimitive(d.mac)); add(JsonPrimitive(d.ip)); add(JsonPrimitive(120))
                    add(JsonPrimitive(d.downloaded + grow)); add(JsonPrimitive(d.downloaded / 1400))
                    add(JsonPrimitive(d.uploaded + grow / 8)); add(JsonPrimitive(d.uploaded / 1400))
                })
            }
        }
        val json = obj {
            put("columns", buildJsonArray { listOf("mac", "ip", "conns", "rx_bytes", "rx_pkts", "tx_bytes", "tx_pkts").forEach { add(JsonPrimitive(it)) } })
            put("data", rows)
        }
        return "1\n@@owm usage\n$json\n"
    }

    fun clock(c: DemoClock): String = c.local.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")) + "\n"

    // ---- UCI ----

    /** One UCI section for [uci]; options are strings or lists of strings. */
    private data class Sec(val name: String?, val type: String, val options: Map<String, Any> = emptyMap())

    private fun uci(sections: List<Sec>): String {
        var anon = 0
        val values = buildJsonObject {
            sections.forEachIndexed { index, s ->
                val name = s.name ?: "cfg%02x%04x".format(++anon, 0xd3a0 + index)
                put(name, buildJsonObject {
                    put(".anonymous", s.name == null); put(".type", s.type); put(".name", name); put(".index", index)
                    s.options.forEach { (key, value) ->
                        @Suppress("UNCHECKED_CAST")
                        val element: JsonElement = when (value) {
                            is List<*> -> buildJsonArray { (value as List<String>).forEach { add(JsonPrimitive(it)) } }
                            else -> JsonPrimitive(value.toString())
                        }
                        put(key, element)
                    }
                })
            }
        }
        return obj { put("values", values) }
    }

    private val VPN_PEERS = listOf("ZGVtbyBwaG9uZSBwdWJsaWMsIG5vdCByZWFsIDAwMDM=", "ZGVtbyBsYXB0b3AgcHVibGljLCBub3QgcmVhbCAwMDQ=")

    private val NETWORK = listOf(
        Sec("loopback", "interface", mapOf("device" to "lo", "proto" to "static", "ipaddr" to "127.0.0.1", "netmask" to "255.0.0.0")),
        Sec("globals", "globals", mapOf("ula_prefix" to "fd00:db8:42::/48", "packet_steering" to "1")),
        Sec(null, "device", mapOf("name" to "br-lan", "type" to "bridge", "ports" to listOf("lan1", "lan2", "lan3", "lan4"))),
        Sec(null, "bridge-vlan", mapOf("device" to "br-lan", "vlan" to "1", "ports" to listOf("lan1:u*", "lan2:u*", "lan3:u*"))),
        Sec(null, "bridge-vlan", mapOf("device" to "br-lan", "vlan" to "20", "ports" to listOf("lan4:u*"))),
        Sec(null, "device", mapOf("name" to "br-guest", "type" to "bridge", "bridge_empty" to "1")),
        Sec("lan", "interface", mapOf("device" to "br-lan.1", "proto" to "static", "ipaddr" to "192.168.1.1", "netmask" to "255.255.255.0", "ip6assign" to "60")),
        Sec("iot", "interface", mapOf("device" to "br-lan.20", "proto" to "static", "ipaddr" to "192.168.20.1", "netmask" to "255.255.255.0")),
        Sec("guest", "interface", mapOf("device" to "br-guest", "proto" to "static", "ipaddr" to "192.168.2.1", "netmask" to "255.255.255.0")),
        Sec("wan", "interface", mapOf("device" to "wan", "proto" to "pppoe", "username" to "demo@isp.example", "password" to "demo", "ipv6" to "auto")),
        Sec("wan6", "interface", mapOf("device" to "@wan", "proto" to "dhcpv6")),
        Sec(
            "wg0", "interface",
            mapOf("proto" to "wireguard", "private_key" to VPN_ROUTER_PRIVATE, "listen_port" to "51820", "addresses" to listOf("10.7.0.1/24"), "owm_endpoint" to WAN_IP),
        ),
        Sec("owm_wgpeer_1", "wireguard_wg0", mapOf("description" to "Alex's phone", "public_key" to VPN_PEERS[0], "allowed_ips" to listOf("10.7.0.2/32"))),
        Sec("owm_wgpeer_2", "wireguard_wg0", mapOf("description" to "Work laptop", "public_key" to VPN_PEERS[1], "allowed_ips" to listOf("10.7.0.3/32"))),
    )

    // Made-up keys: valid in form only, they open nothing.
    private const val VPN_ROUTER_PRIVATE = "ZGVtbyByb3V0ZXIgcHJpdmF0ZSwgbm90IHJlYWwgMDE="
    const val VPN_ROUTER_PUBLIC = "ZGVtbyByb3V0ZXIgcHVibGljLCBub3QgcmVhbCAwMDI="

    /** `date +%s` then `wg show wg0 dump` without its first line: the phone spoke 40 s ago, the laptop yesterday. */
    fun vpnStatus(c: DemoClock): String {
        val now = c.epochSeconds
        val phoneIn = 2_400_000L + c.elapsedMs / 50
        return buildString {
            append(now).append('\n')
            append(VPN_PEERS[0]).append("\t(none)\t198.51.100.77:41820\t10.7.0.2/32\t").append(now - 40).append('\t').append(phoneIn).append('\t').append(phoneIn * 3).append("\toff\n")
            append(VPN_PEERS[1]).append("\t(none)\t192.0.2.14:51001\t10.7.0.3/32\t").append(now - 26 * 3600).append("\t18874368\t3145728\toff\n")
        }
    }

    private val WIRELESS = listOf(
        Sec("radio0", "wifi-device", mapOf("type" to "mac80211", "path" to "platform/soc/18000000.wifi", "band" to "2g", "channel" to "6", "htmode" to "HE20", "country" to "US")),
        Sec("phy0_ap0", "wifi-iface", mapOf("device" to "radio0", "network" to "lan", "mode" to "ap", "ssid" to "Demo Home", "encryption" to "sae-mixed", "key" to "demo-password")),
        Sec("phy0_ap1", "wifi-iface", mapOf("device" to "radio0", "network" to "guest", "mode" to "ap", "ssid" to "Demo Guest", "encryption" to "psk2", "key" to "welcome-guest", "isolate" to "1")),
        Sec("phy0_ap2", "wifi-iface", mapOf("device" to "radio0", "network" to "iot", "mode" to "ap", "ssid" to "Demo IoT", "encryption" to "psk2", "key" to "iot-demo-key")),
        Sec("radio1", "wifi-device", mapOf("type" to "mac80211", "path" to "platform/soc/18000000.wifi+1", "band" to "5g", "channel" to "36", "htmode" to "HE80", "country" to "US")),
        Sec("phy1_ap0", "wifi-iface", mapOf("device" to "radio1", "network" to "lan", "mode" to "ap", "ssid" to "Demo Home", "encryption" to "sae-mixed", "key" to "demo-password")),
    )

    private fun dhcp() = listOf(
        Sec(null, "dnsmasq", mapOf("domainneeded" to "1", "localise_queries" to "1", "local" to "/lan/", "domain" to "lan", "expandhosts" to "1", "authoritative" to "1", "leasefile" to "/tmp/dhcp.leases")),
        Sec("lan", "dhcp", mapOf("interface" to "lan", "start" to "100", "limit" to "150", "leasetime" to "12h", "dhcpv4" to "server", "ra" to "server")),
        Sec("guest", "dhcp", mapOf("interface" to "guest", "start" to "100", "limit" to "100", "leasetime" to "2h", "dhcpv4" to "server")),
        Sec("iot", "dhcp", mapOf("interface" to "iot", "start" to "50", "limit" to "100", "leasetime" to "12h", "dhcpv4" to "server")),
        Sec("wan", "dhcp", mapOf("interface" to "wan", "ignore" to "1")),
        Sec("odhcpd", "odhcpd", mapOf("maindhcp" to "0", "leasefile" to "/tmp/hosts/odhcpd", "loglevel" to "4")),
    ) + DEVICES.filter { it.reserved }.map { d -> Sec(null, "host", mapOf("name" to d.name, "mac" to d.mac, "ip" to d.ip)) }

    private fun firewall(c: DemoClock) = listOf(
        Sec(null, "defaults", mapOf("syn_flood" to "1", "input" to "REJECT", "output" to "ACCEPT", "forward" to "REJECT")),
        Sec(null, "zone", mapOf("name" to "lan", "input" to "ACCEPT", "output" to "ACCEPT", "forward" to "ACCEPT", "network" to listOf("lan"))),
        Sec(null, "zone", mapOf("name" to "wan", "input" to "REJECT", "output" to "ACCEPT", "forward" to "REJECT", "masq" to "1", "mtu_fix" to "1", "network" to listOf("wan", "wan6"))),
        Sec(null, "zone", mapOf("name" to "guest", "input" to "REJECT", "output" to "ACCEPT", "forward" to "REJECT", "network" to listOf("guest"))),
        Sec(null, "zone", mapOf("name" to "iot", "input" to "REJECT", "output" to "ACCEPT", "forward" to "REJECT", "network" to listOf("iot"))),
        Sec(null, "forwarding", mapOf("src" to "lan", "dest" to "wan")),
        Sec(null, "forwarding", mapOf("src" to "guest", "dest" to "wan")),
        Sec(null, "forwarding", mapOf("src" to "iot", "dest" to "wan")),
        Sec("vpn", "zone", mapOf("name" to "vpn", "input" to "ACCEPT", "output" to "ACCEPT", "forward" to "REJECT", "network" to listOf("wg0"))),
        Sec("vpn_lan", "forwarding", mapOf("src" to "vpn", "dest" to "lan")),
        Sec("vpn_wan", "forwarding", mapOf("src" to "vpn", "dest" to "wan")),
        Sec("owm_wg_in", "rule", mapOf("name" to "Allow-WireGuard", "src" to "wan", "proto" to "udp", "dest_port" to "51820", "target" to "ACCEPT")),
        Sec(null, "rule", mapOf("name" to "Allow-DHCP-Renew", "src" to "wan", "proto" to "udp", "dest_port" to "68", "target" to "ACCEPT", "family" to "ipv4")),
        Sec(null, "rule", mapOf("name" to "Allow-Ping", "src" to "wan", "proto" to "icmp", "icmp_type" to "echo-request", "family" to "ipv4", "target" to "ACCEPT")),
        Sec(null, "rule", mapOf("name" to "Guest-DHCP-DNS", "src" to "guest", "proto" to "tcp udp", "dest_port" to "53 67", "target" to "ACCEPT")),
        Sec(null, "rule", mapOf("name" to "IoT-DHCP-DNS", "src" to "iot", "proto" to "tcp udp", "dest_port" to "53 67", "target" to "ACCEPT")),
        Sec(null, "redirect", mapOf("name" to "NAS-HTTPS", "target" to "DNAT", "src" to "wan", "dest" to "lan", "proto" to "tcp", "src_dport" to "8443", "dest_ip" to "192.168.1.20", "dest_port" to "443")),
        Sec("owm_blocked", "ipset", mapOf("name" to "owm_blocked", "match" to listOf("src_mac"), "entry" to listOf(BLOCKED_MAC.uppercase()))),
        Sec("owm_blocked_drop", "include", mapOf("type" to "nftables", "path" to "/etc/owm/blocked.nft", "position" to "chain-pre", "chain" to "forward")),
        Sec(
            "owm_pause_" + PAUSED_MAC.replace(":", ""), "rule",
            mapOf(
                "name" to "owm-pause-$PAUSED_MAC", "src" to "*", "dest" to "wan", "src_mac" to PAUSED_MAC.uppercase(), "proto" to "all", "target" to "REJECT",
                // The pause always has a while left to run, however long the demo stays open.
                "stop_date" to c.local.plusMinutes(45).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")),
            ),
        ),
    )

    private val SYSTEM = listOf(
        Sec(null, "system", mapOf("hostname" to Demo.NAME, "timezone" to "UTC", "zonename" to "UTC", "ttylogin" to "0", "log_size" to "128")),
        Sec("ntp", "timeserver", mapOf("enabled" to "1", "enable_server" to "0", "server" to listOf("0.openwrt.pool.ntp.org", "1.openwrt.pool.ntp.org"))),
    )

    private val OTHER = mapOf(
        "dropbear" to listOf(Sec("main", "dropbear", mapOf("PasswordAuth" to "on", "Port" to "22"))),
        "nlbwmon" to listOf(Sec(null, "nlbwmon", mapOf("database_interval" to "1", "database_directory" to "/var/lib/nlbwmon", "local_network" to listOf("lan", "guest", "iot")))),
        "usteer" to listOf(Sec(null, "usteer", mapOf("network" to "lan", "syslog" to "1"))),
    )

    val CONFIGS = listOf("dhcp", "dropbear", "firewall", "network", "nlbwmon", "system", "usteer", "wireless")

    fun configs() = obj { put("configs", buildJsonArray { CONFIGS.forEach { add(JsonPrimitive(it)) } }) }

    /** A config in `ubus call uci get` form, or null when the demo has no such config. */
    fun uciConfig(name: String, c: DemoClock): String? = when (name) {
        "network" -> uci(NETWORK)
        "wireless" -> uci(WIRELESS)
        "dhcp" -> uci(dhcp())
        "firewall" -> uci(firewall(c))
        "system" -> uci(SYSTEM)
        else -> OTHER[name]?.let(::uci)
    }

    /** `uci -q show firewall | grep -E '=zone$|\.network='`. */
    fun zones(c: DemoClock): String {
        val values = kotlinx.serialization.json.Json.parseToJsonElement(uciConfig("firewall", c)!!).let { (it as JsonObject)["values"] as JsonObject }
        return buildString {
            values.forEach { (name, element) ->
                val section = element as JsonObject
                if ((section[".type"] as JsonPrimitive).content != "zone") return@forEach
                append("firewall.$name=zone\n")
                val networks = (section["network"] as JsonArray).joinToString(" ") { (it as JsonPrimitive).content }
                append("firewall.$name.network='$networks'\n")
            }
        }
    }

    // ---- admin ----

    fun services(): String {
        val running = listOf("dnsmasq", "dropbear", "firewall", "log", "network", "nlbwmon", "odhcpd", "rpcd", "sysntpd", "uhttpd", "usteer", "wpad")
        val stopped = listOf("cron", "led", "sysfixtime")
        return obj {
            (running + stopped).sorted().forEachIndexed { i, name ->
                put(name, buildJsonObject { put("start", 10 + i * 5); put("enabled", true); if (name in running) put("running", true) })
            }
        }
    }

    fun systemLog(c: DemoClock): String = buildString {
        val lines = listOf(
            "daemon.info dnsmasq-dhcp[1]: DHCPACK(br-lan.1) 192.168.1.101 02:de:00:00:00:01 Pixel-8",
            "daemon.notice hostapd: phy1-ap0: AP-STA-CONNECTED 02:de:00:00:00:03 auth_alg=sae",
            "daemon.info dnsmasq-dhcp[1]: DHCPACK(br-guest) 192.168.2.120 02:de:00:00:00:05 Visitor-Phone",
            "daemon.notice netifd: Interface 'wan' is now up",
            "daemon.info pppd[2112]: local  IP address $WAN_IP",
            "daemon.info pppd[2112]: remote IP address $WAN_GATEWAY",
            "daemon.notice hostapd: phy0-ap2: AP-STA-CONNECTED 02:de:00:00:00:06 auth_alg=open",
            "user.notice firewall: Reloading firewall due to ifup of wan (pppoe-wan)",
            "daemon.info usteer[1890]: usteer started",
            "daemon.info dnsmasq-dhcp[1]: DHCPACK(br-lan.20) 192.168.20.51 02:de:00:00:00:07 Thermostat",
        )
        val start = c.local.minusMinutes(lines.size * 7L)
        lines.forEachIndexed { i, line ->
            val at = start.plusMinutes(i * 7L)
            append(at.format(DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", java.util.Locale.US))).append(' ').append(line).append('\n')
        }
    }

    fun kernelLog(): String = listOf(
        "[    0.000000] Booting Linux on physical CPU 0x0000000000 [0x410fd034]",
        "[    0.000000] Linux version 6.12.40 (builder@buildhost) (aarch64-openwrt-linux-musl-gcc 14.3.0) #0 SMP",
        "[    1.204112] mtk_soc_eth 15100000.ethernet: generated random MAC address",
        "[    2.881930] mt7996e 0000:01:00.0: HW/SW Version: 0x8a108a10, Build Time: 20250101000000a",
        "[    9.443210] br-lan: port 1(lan1) entered forwarding state",
        "[   11.302284] pppoe-wan: renamed from ppp0",
        "[   12.991004] phy1-ap0: entered promiscuous mode",
    ).joinToString("\n", postfix = "\n")

    fun packages(): String = listOf(
        "apk-mbedtls-3.0.5-r4", "base-files-1711~fdb162fb81", "busybox-1.37.0-r3", "dnsmasq-2.91-r1", "dropbear-2025.88-r1",
        "etherwake-1.09-r6", "firewall4-2025.08.15~1d8b1f9c-r1", "hostapd-common-2025.08.26~ced4f3a5-r1", "kernel-6.12.40~a1b2c3-r1",
        "luci-25.237.67214~3e1b5ab", "luci-app-nlbwmon-25.237.67214~3e1b5ab", "netifd-2025.09.16~2b6ee11e-r1", "nlbwmon-2025.06.02~f2fd6b8c-r1",
        "odhcpd-ipv6only-2025.09.10~6e2c9e6c-r1", "ppp-2.5.2-r1", "ppp-mod-pppoe-2.5.2-r1", "uhttpd-2025.07.06~b7cc7a69-r1",
        "usteer-2025.06.24~4b4d4bb8-r1", "wpad-basic-mbedtls-2025.08.26~ced4f3a5-r1",
    ).joinToString("\n", postfix = "\n") { "$it aarch64_cortex-a53 {feeds/base} (GPL-2.0) [installed]" }

    // ---- diagnostics ----

    fun ping(target: String): String {
        val ms = if (target == WAN_GATEWAY) listOf(2.8, 3.1, 2.9, 3.4) else listOf(9.6, 10.2, 9.9, 10.8)
        return buildString {
            append("PING $target ($target): 56 data bytes\n")
            ms.forEachIndexed { i, t -> append("64 bytes from $target: seq=$i ttl=57 time=$t ms\n") }
            append("\n--- $target ping statistics ---\n4 packets transmitted, 4 packets received, 0% packet loss\n")
            append("round-trip min/avg/max = ${ms.min()}/${"%.1f".format(java.util.Locale.US, ms.average())}/${ms.max()} ms\n")
        }
    }

    fun traceroute(target: String): String {
        val address = if (Regex("""[0-9.]+""").matches(target)) target else LOOKUP_ADDRESS
        return buildString {
            append("traceroute to $target ($address), 20 hops max, 46 byte packets\n")
            listOf(WAN_GATEWAY, "198.51.100.17", "203.0.113.9", "203.0.113.130", address).forEachIndexed { i, hop ->
                append(" ${i + 1}  $hop  ${"%.3f".format(java.util.Locale.US, 3.1 + i * 1.7)} ms\n")
            }
        }
    }

    fun lookup(target: String): String =
        "Server:\t\t127.0.0.1\nAddress:\t127.0.0.1:53\n\nNon-authoritative answer:\nName:\t$target\nAddress: $LOOKUP_ADDRESS\n\n" +
            "Non-authoritative answer:\nName:\t$target\nAddress: 2001:db8:80::80\n"
}
