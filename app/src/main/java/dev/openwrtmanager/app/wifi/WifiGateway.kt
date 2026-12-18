package dev.openwrtmanager.app.wifi

import dev.openwrtmanager.app.router.RouterClient
import dev.openwrtmanager.app.ssh.SshExecutor
import dev.openwrtmanager.app.uci.UciClient
import dev.openwrtmanager.app.vlan.UplinkDetect

/** Everything the Wi-Fi screens read from, or ask of, the current device. None of it changes network config. */
interface WifiGateway {
    suspend fun wifi(): WifiConfig

    suspend fun snapshot(): DeviceSnapshot

    suspend fun usteerStatus(): UsteerStatus

    suspend fun startUsteer(): Boolean

    suspend fun installUsteer(): Boolean

    /** The port of [bridge] that leads to the default gateway, or null when it cannot be told. Reads only. */
    suspend fun detectUplink(bridge: String, ports: List<String>): String? = null

    /** Scans from [radio]'s own interface. Reads only, though Wi-Fi may pause for a moment. */
    suspend fun scan(radio: String): ChannelScan = ChannelScan.Failed
}

sealed interface ChannelScan {
    data class Done(val heard: List<HeardNetwork>, val allowed: List<AllowedChannel>) : ChannelScan

    /** The radio has no running interface to scan with: it is off, or has no network on it. */
    data object NotRunning : ChannelScan

    data object Failed : ChannelScan
}

/** The scan and the allowed channels, from the first running interface of [radio]; exit 3 when there is none. */
fun channelScanCommand(radio: String): String? {
    if (!Regex("[A-Za-z0-9_]+").matches(radio)) return null
    return "d=\$(ubus call network.wireless status | jsonfilter -e '@.$radio.interfaces[*].ifname' | head -n 1); " +
        "case \"\$d\" in ''|*[!A-Za-z0-9_.-]*) exit 3 ;; esac; " +
        "echo '@@owm scan'; ubus call iwinfo scan \"{\\\"device\\\":\\\"\$d\\\"}\" || exit 4; " +
        "echo '@@owm freq'; ubus call iwinfo freqlist \"{\\\"device\\\":\\\"\$d\\\"}\""
}

/** Splits [channelScanCommand]'s output. */
fun parseChannelScan(output: String): ChannelScan {
    // The markers sit on lines of their own; a network named "@@owm freq" sits inside a JSON string.
    val body = "\n" + output
    val scan = body.substringAfter("\n@@owm scan\n", "").substringBefore("\n@@owm freq\n")
    val freq = body.substringAfter("\n@@owm freq\n", "")
    val heard = ChannelAdvisor.parseScan(scan) ?: return ChannelScan.Failed
    val allowed = ChannelAdvisor.parseFreqlist(freq)
    if (allowed.isEmpty()) return ChannelScan.Failed
    return ChannelScan.Done(heard, allowed)
}

fun interface WifiGatewayProvider {
    /** Null when no device is connected. */
    fun current(): WifiGateway?
}

class SshWifiGateway(private val ssh: SshExecutor) : WifiGateway {
    private val uci = UciClient(ssh)
    private val router = RouterClient(ssh)
    private val steering = SteeringClient(ssh)

    override suspend fun wifi(): WifiConfig = wifiConfigOf(uci.load("wireless"))

    override suspend fun snapshot(): DeviceSnapshot = loadSnapshot(router, uci)

    override suspend fun usteerStatus(): UsteerStatus = steering.usteerStatus()

    override suspend fun startUsteer(): Boolean = steering.startUsteer()

    override suspend fun installUsteer(): Boolean = steering.installUsteer(steering.packageManager())

    override suspend fun detectUplink(bridge: String, ports: List<String>): String? =
        UplinkDetect.parse(ssh.exec(UplinkDetect.command(bridge)).stdout, ports, bridge)

    override suspend fun scan(radio: String): ChannelScan {
        val command = channelScanCommand(radio) ?: return ChannelScan.Failed
        val result = ssh.exec(command, timeoutMs = 30_000)
        return when (result.exitCode) {
            0 -> parseChannelScan(result.stdout)
            3 -> ChannelScan.NotRunning
            else -> ChannelScan.Failed
        }
    }
}
