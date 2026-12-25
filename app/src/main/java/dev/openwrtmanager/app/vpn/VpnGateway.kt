package dev.openwrtmanager.app.vpn

import dev.openwrtmanager.app.admin.installRouterPackage
import dev.openwrtmanager.app.router.RouterClient
import dev.openwrtmanager.app.ssh.SshExecutor
import dev.openwrtmanager.app.uci.UciClient
import dev.openwrtmanager.app.uci.UciConfig

/** Everything the VPN tab shows, read in one go. Holds no private key. */
data class VpnReading(
    val toolInstalled: Boolean,
    val network: UciConfig,
    val firewall: UciConfig,
    val usedSubnets: List<String>,
    /** The router's IPv4 address on its way to the internet, offered as the address devices connect to. */
    val wanAddress: String?,
    val server: VpnServer?,
    /** Null when there is no server or `wg` could not work it out. */
    val serverPublicKey: String?,
    val status: VpnStatus,
)

/** What the VPN tab reads from, or asks of, the current device. Config changes go through safe apply instead. */
interface VpnGateway {
    suspend fun read(): VpnReading

    /** Installs wireguard-tools. Only ever on the person's request; false when it failed. */
    suspend fun installTool(): Boolean

    /** A fresh key pair made on the router; null when `wg` is missing or answered oddly. */
    suspend fun newKeyPair(): KeyPair?
}

fun interface VpnGatewayProvider {
    /** Null when no device is connected. */
    fun current(): VpnGateway?
}

class SshVpnGateway(private val ssh: SshExecutor) : VpnGateway {
    private val uci = UciClient(ssh)
    private val router = RouterClient(ssh)

    override suspend fun read(): VpnReading {
        val network = uci.load("network")
        val firewall = uci.load("firewall")
        val installed = ssh.exec(WireGuard.CHECK_COMMAND).exitCode == 0
        val server = WireGuard.serverOf(network, firewall)
        val publicKey = server?.takeIf { installed }?.let { s ->
            ssh.exec(WireGuard.publicKeyCommand(s.iface)).takeIf { it.exitCode == 0 }?.stdout?.trim()?.takeIf(WireGuard::isKey)
        }
        val status = server?.takeIf { installed }?.let { s ->
            WireGuard.parseStatus(ssh.exec(WireGuard.statusCommand(s.iface)).stdout)
        } ?: VpnStatus(null, emptyMap())
        // The address and ranges are helpful extras: a failed read must not hide the tab.
        val wan = orNull { router.internetLink()?.takeIf { !it.throughLan }?.ipv4 }
        val used = orNull { router.usedSubnets() }.orEmpty()
        return VpnReading(installed, network, firewall, used, wan, server, publicKey, status)
    }

    private suspend fun <T> orNull(read: suspend () -> T): T? = try {
        read()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    override suspend fun installTool(): Boolean = installRouterPackage(ssh, WireGuard.PACKAGE, WireGuard.CHECK_COMMAND)

    override suspend fun newKeyPair(): KeyPair? {
        val result = ssh.exec(WireGuard.KEY_PAIR_COMMAND)
        if (result.exitCode != 0) return null
        return WireGuard.parseKeyPair(result.stdout)
    }
}
