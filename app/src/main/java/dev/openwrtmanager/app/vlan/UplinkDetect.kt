package dev.openwrtmanager.app.vlan

/**
 * Finds the bridge port an access point reaches its router through: the port on which the bridge
 * learned the MAC address of the default gateway. Uses only what stock OpenWrt has (BusyBox `ip`,
 * `ping` and `hexdump`, and the bridge's forwarding table in sysfs), so nothing has to be installed.
 */
object UplinkDetect {
    private val BRIDGE = Regex("[A-Za-z0-9._-]{1,15}")
    private val NEIGHBOUR = Regex("""^\S+ dev (\S+) lladdr ([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\b""")
    private const val PORTS = "OWM_PORTS"
    private const val FDB = "OWM_FDB"

    /**
     * Prints the gateway's neighbour line, then each bridge port with its number, then the forwarding
     * table one 16-byte entry per line. The ping only refreshes what the bridge has learned.
     */
    fun command(bridge: String): String {
        require(BRIDGE.matches(bridge)) { "bad bridge name" }
        val sys = "/sys/class/net/$bridge"
        return "gw=\$(ip -4 route show default 2>/dev/null | sed -n 's/^default via \\([0-9.]*\\).*/\\1/p' | head -n 1); " +
            "if [ -n \"\$gw\" ]; then ping -c 1 -W 1 \"\$gw\" >/dev/null 2>&1; ip -4 neigh show 2>/dev/null | grep -F \"\$gw dev \"; fi;" +
            "echo $PORTS; for p in $sys/brif/*; do [ -e \"\$p/port_no\" ] && echo \"\${p##*/} \$(cat \"\$p/port_no\")\"; done; " +
            "echo $FDB; hexdump -v -e '16/1 \"%02x \" \"\\n\"' $sys/brforward 2>/dev/null"
    }

    /**
     * The port in [ports] that leads to the gateway, or null when that cannot be told. Only the
     * gateway's entries on [bridge] (or one of its VLANs, such as br-lan.1) count. When those disagree
     * on its MAC, or the bridge learned that MAC on more than one port, something else is answering
     * for the gateway and nothing is chosen: the person picks the port instead.
     */
    fun parse(output: String, ports: List<String>, bridge: String): String? {
        val gateways = output.substringBefore(PORTS).lines().mapNotNull { line ->
            val (device, mac) = NEIGHBOUR.find(line.trim())?.destructured ?: return@mapNotNull null
            mac.lowercase().takeIf { device == bridge || device.startsWith("$bridge.") }
        }.distinct()
        val gateway = gateways.singleOrNull() ?: return null
        val numbers = output.substringAfter(PORTS, "").substringBefore(FDB).lines().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size != 2) return@mapNotNull null
            val number = parts[1].removePrefix("0x").toIntOrNull(16) ?: return@mapNotNull null
            number to parts[0]
        }.toMap()
        val learned = output.substringAfter(FDB, "").lines().mapNotNull { line ->
            // struct __fdb_entry: mac[6], port_no, is_local, ageing_timer_value[4], port_hi, pad, unused[2]
            val bytes = line.trim().split(' ').mapNotNull { it.toIntOrNull(16) }
            if (bytes.size != 16 || bytes[7] != 0) return@mapNotNull null
            val mac = bytes.take(6).joinToString(":") { "%02x".format(it) }
            if (mac != gateway) return@mapNotNull null
            numbers[(bytes[12] shl 8) or bytes[6]]
        }.distinct()
        return learned.singleOrNull()?.takeIf { it in ports }
    }
}
