package dev.openwrtmanager.app.clients

import dev.openwrtmanager.app.ssh.shellQuote

/** A device that could be woken: known to the router by a reservation, a lease, or a cable. */
data class WakeTarget(val mac: String, val name: String?, val ip: String?, val device: String)

enum class WakeResult { SENT, NO_TOOL, FAILED }

/**
 * Wake-on-LAN through `etherwake`, OpenWrt's small package for it. BusyBox on stock OpenWrt has no
 * tool that can send the magic packet, so the package is installed on request, never on its own.
 */
object WakeOnLan {
    const val PACKAGE = "etherwake"
    const val CHECK_COMMAND = "command -v etherwake >/dev/null"
    private val DEVICE = Regex("[A-Za-z0-9_.-]{1,15}")

    /** Sends to every device on [device] (`-b`), so it reaches the sleeping one wherever it sits. */
    fun command(mac: String, device: String): String? {
        if (!isMac(mac) || !DEVICE.matches(device)) return null
        return "etherwake -b -i ${shellQuote(device)} ${shellQuote(normalMac(mac))}"
    }

    /** A MAC typed by a person: colons, dashes or nothing between the pairs. Null when it is not one. */
    fun parseMac(text: String): String? {
        val hex = text.trim().replace(":", "").replace("-", "").replace(".", "")
        if (!Regex("[0-9A-Fa-f]{12}").matches(hex)) return null
        return hex.chunked(2).joinToString(":").uppercase()
    }

    /**
     * Devices worth offering: reservations, leases and wired neighbours, without Wi-Fi clients (few
     * of those can be woken) and without anything on the internet side. Each goes out on the
     * device of the network its address is in, or the LAN when that is unknown.
     */
    fun targets(readings: ClientReadings, config: DeviceConfig): List<WakeTarget> {
        val wan = wanDevices(config)
        val lan = lanDevice(config) ?: return emptyList()
        val wifi = readings.associations.map { normalMac(it.mac) }.toSet()
        val leases = readings.leases.associateBy { normalMac(it.mac) }
        val reservations = reservationsOf(config.dhcp).associateBy { it.mac }
        val wired = readings.neighbours.filter { it.device !in wan }.associateBy { normalMac(it.mac) }
        val macs = (reservations.keys + leases.keys + wired.keys) - wifi
        return macs.mapNotNull { mac ->
            val ip = leases[mac]?.ip ?: wired[mac]?.ip ?: reservations[mac]?.ip
            val device = wired[mac]?.device ?: ip?.let { deviceFor(it, config) } ?: lan
            if (device in wan) return@mapNotNull null
            WakeTarget(mac, reservations[mac]?.name ?: leases[mac]?.name ?: readings.hintNames[mac], ip, device)
        }.sortedWith(compareBy<WakeTarget, String?>(nullsLast(String.CASE_INSENSITIVE_ORDER)) { it.name }.thenBy { it.mac })
    }

    /** Where a typed MAC is sent: the LAN. */
    fun lanDevice(config: DeviceConfig): String? = deviceOf("lan", config)

    private fun deviceFor(ip: String, config: DeviceConfig): String? = interfaceHolding(ip, config)?.let { deviceOf(it.name, config) }

    private fun deviceOf(iface: String, config: DeviceConfig): String? =
        config.l3Devices[iface]?.takeIf { it.isNotEmpty() } ?: config.network[iface]?.opt("device")
}
