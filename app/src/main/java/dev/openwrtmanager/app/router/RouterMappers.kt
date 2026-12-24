package dev.openwrtmanager.app.router

import dev.openwrtmanager.app.domain.Band
import dev.openwrtmanager.app.domain.SystemInfo
import dev.openwrtmanager.app.firmware.InstalledFirmware

internal fun toSystemInfo(board: BoardDto, info: InfoDto): SystemInfo = SystemInfo(
    hostname = board.hostname,
    model = board.model,
    firmware = board.release.description.ifBlank { board.release.version },
    uptimeSeconds = info.uptime,
    load1 = (info.load.firstOrNull() ?: 0L) / 65536.0,
    memTotalBytes = info.memory.total,
    memAvailableBytes = info.memory.available ?: (info.memory.free + info.memory.buffered),
    flashTotalBytes = info.root?.takeIf { it.total > 0 }?.let { it.total * 1024 },
    flashUsedBytes = info.root?.takeIf { it.total > 0 }?.let { it.used * 1024 },
    installed = board.release.takeIf { it.version.isNotBlank() }?.let {
        InstalledFirmware(it.distribution, it.version, it.target, board.boardName, it.firmwareUrl)
    },
)

/** An IPv4 default route, 0.0.0.0/0. */
internal fun RouteDto.isDefault4(): Boolean = target == "0.0.0.0" && mask == 0

/** An IPv6 default route, ::/0. */
internal fun RouteDto.isDefault6(): Boolean = target == "::" && mask == 0

/**
 * The device carrying the IPv4 default route, or on an IPv6-only link the IPv6 one, unless that
 * route sits on a network Wi-Fi clients join. A plain access point reaches the internet through
 * its LAN; its bridge counters only show the access point's own traffic, so that is not an
 * internet link worth graphing.
 */
internal fun InterfaceDumpDto.uplinkDevice(clientNetworks: Set<String>): String? {
    fun carrying(isDefault: (RouteDto) -> Boolean) = interfaces.firstOrNull { iface ->
        iface.up && iface.name !in clientNetworks && iface.route.any(isDefault)
    }
    return (carrying { it.isDefault4() } ?: carrying { it.isDefault6() })?.l3Device
}

/** Names of the networks that access point interfaces are attached to. */
internal fun Map<String, RadioDto>.clientNetworks(): Set<String> =
    values.flatMap { radio -> radio.interfaces.filter { it.config.mode == "ap" }.flatMap { it.config.network } }.toSet()

internal fun RadioConfigDto.toBand(): Band = when {
    band == "2g" -> Band.GHZ_2_4
    band == "5g" -> Band.GHZ_5
    band == "6g" -> Band.GHZ_6
    band != null -> Band.UNKNOWN
    hwmode == null -> Band.UNKNOWN
    hwmode.contains('a') -> Band.GHZ_5
    else -> Band.GHZ_2_4
}

/**
 * Counts unexpired leases. [output] is the router's own clock in epoch seconds on the first line,
 * then dnsmasq's lease file, whose first field per line is the expiry (0 means never).
 * Returns null when the clock line is unreadable.
 */
internal fun countActiveLeases(output: String): Int? {
    val lines = output.lineSequence().iterator()
    val now = (if (lines.hasNext()) lines.next() else "").trim().toLongOrNull() ?: return null
    var count = 0
    for (line in lines) {
        val expiry = line.trim().substringBefore(' ').toLongOrNull() ?: continue
        if (expiry == 0L || expiry > now) count++
    }
    return count
}
