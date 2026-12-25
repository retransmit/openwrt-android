package dev.openwrtmanager.app.ui.network

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.openwrtmanager.app.apply.ChangeSet
import dev.openwrtmanager.app.clients.Planned
import dev.openwrtmanager.app.vpn.EndpointKind
import dev.openwrtmanager.app.vpn.PeerPlan
import dev.openwrtmanager.app.vpn.PeerStatus
import dev.openwrtmanager.app.vpn.SetupInput
import dev.openwrtmanager.app.vpn.TunnelMode
import dev.openwrtmanager.app.vpn.VpnGatewayProvider
import dev.openwrtmanager.app.vpn.VpnPeer
import dev.openwrtmanager.app.vpn.VpnProblem
import dev.openwrtmanager.app.vpn.VpnReading
import dev.openwrtmanager.app.vpn.VpnServer
import dev.openwrtmanager.app.vpn.WireGuard
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class VpnDevice(val peer: VpnPeer, val status: PeerStatus?)

/** A device just added. [config] holds its private key: shown once, never saved. */
data class NewVpnDevice(val name: String, val config: String) {
    override fun toString(): String = "NewVpnDevice($name)"
}

sealed interface VpnUi {
    data object Loading : VpnUi
    data object Offline : VpnUi
    data object Failed : VpnUi

    data class Ready(
        val toolInstalled: Boolean,
        /** False right after installing: the router's networking must restart before WireGuard runs. */
        val handlerLoaded: Boolean,
        /** Whether the server's interface is up; null when there is no server. */
        val serverUp: Boolean?,
        val server: VpnServer?,
        val devices: List<VpnDevice>,
        /** The router's clock when the status was read, in seconds; null when unknown. */
        val routerNow: Long?,
        /** What the setup form offers as the address devices connect to. */
        val suggestedEndpoint: String,
        val installing: Boolean = false,
        /** The router's networking is restarting; the tab reads it again once that is over. */
        val restarting: Boolean = false,
        /** Keys are being made on the router. */
        val working: Boolean = false,
        val message: String? = null,
        /** A change ready for the review sheet; the screen hands it over and calls [VpnViewModel.reviewTaken]. */
        val toReview: ChangeSet? = null,
        val newDevice: NewVpnDevice? = null,
    ) : VpnUi
}

/** The VPN tab on Network: a WireGuard server on the router and the devices allowed in. */
@HiltViewModel
class VpnViewModel @Inject constructor(
    private val gateways: VpnGatewayProvider,
) : ViewModel() {
    private val _ui = MutableStateFlow<VpnUi>(VpnUi.Loading)
    val ui: StateFlow<VpnUi> = _ui.asStateFlow()

    private var reading: VpnReading? = null

    /** The device being added, with its private key, until the change is applied. */
    private var pending: PendingDevice? = null

    private class PendingDevice(val name: String, val privateKey: String, val address: String, val mode: TunnelMode, val change: ChangeSet)

    fun load() {
        viewModelScope.launch {
            val gateway = gateways.current()
            if (gateway == null) {
                _ui.value = VpnUi.Offline
                return@launch
            }
            try {
                val read = gateway.read()
                reading = read
                val previous = _ui.value as? VpnUi.Ready
                _ui.value = VpnUi.Ready(
                    toolInstalled = read.toolInstalled,
                    handlerLoaded = read.handlerLoaded,
                    serverUp = read.serverUp,
                    server = read.server,
                    devices = read.server?.peers.orEmpty().map { VpnDevice(it, it.publicKey?.let(read.status.peers::get)) },
                    routerNow = read.status.now,
                    suggestedEndpoint = WireGuard.suggestedEndpoint(read.server?.endpoint, read.wanAddress),
                    message = previous?.message,
                    toReview = previous?.toReview,
                    newDevice = previous?.newDevice,
                    restarting = previous?.restarting ?: false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_ui.value !is VpnUi.Ready) _ui.value = VpnUi.Failed
            }
        }
    }

    fun installTool() {
        val gateway = gateways.current() ?: return
        if ((_ui.value as? VpnUi.Ready)?.installing == true) return
        update { it.copy(installing = true) }
        viewModelScope.launch {
            val ok = try {
                gateway.installTool()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            update { it.copy(installing = false, message = if (ok) null else "Could not install WireGuard. Check that the router can reach the internet.") }
            load()
        }
    }

    /** Restarts the router's networking so it loads WireGuard, then reads the tab again once it is back. */
    fun restartNetwork() {
        val gateway = gateways.current() ?: return
        if ((_ui.value as? VpnUi.Ready)?.restarting == true) return
        update { it.copy(restarting = true) }
        viewModelScope.launch {
            val sent = try {
                gateway.restartNetwork()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The session may drop as the network goes down, before the answer arrives.
                true
            }
            if (sent) delay(RESTART_WAIT_MS)
            update { it.copy(restarting = false, message = if (sent) null else "The router did not restart its networking. Try again.") }
            load()
        }
    }

    /** Makes the router's key on the router, then hands the setup to the review sheet. */
    fun setUp(port: String, endpoint: String) {
        val read = reading ?: return
        val gateway = gateways.current() ?: return
        working {
            val keys = gateway.newKeyPair() ?: return@working say("The router could not make a key. Try installing WireGuard again.")
            when (val planned = WireGuard.setUp(SetupInput(port, endpoint), read.network, read.firewall, read.usedSubnets, keys.privateKey)) {
                is Planned.Ready -> update { it.copy(toReview = planned.change) }
                is Planned.Problem -> say(problemText(planned.problem))
            }
        }
    }

    /** Makes the device's keys on the router; the private key is kept here until the change is applied. */
    fun addDevice(name: String, mode: TunnelMode) {
        val server = reading?.server ?: return
        val gateway = gateways.current() ?: return
        working {
            val keys = gateway.newKeyPair() ?: return@working say("The router could not make a key. Try installing WireGuard again.")
            when (val planned = WireGuard.addPeer(server, name, keys.publicKey)) {
                is PeerPlan.Ready -> {
                    pending = PendingDevice(name.trim(), keys.privateKey, planned.address, mode, planned.change)
                    update { it.copy(toReview = planned.change) }
                }
                is PeerPlan.Problem -> say(problemText(planned.problem))
            }
        }
    }

    fun removeDevice(peer: VpnPeer): ChangeSet? = reading?.server?.let { WireGuard.removePeer(it, peer) }

    fun removeServer(): ChangeSet? = reading?.let { r -> r.server?.let { WireGuard.removeServer(it, r.network, r.firewall) } }

    fun setEndpoint(host: String): ChangeSet? {
        val server = reading?.server ?: return null
        return when (val planned = WireGuard.setEndpoint(server, host)) {
            is Planned.Ready -> planned.change.takeIf { host.trim() != server.endpoint }
            is Planned.Problem -> {
                say(problemText(planned.problem))
                null
            }
        }
    }

    /** The screen has passed [VpnUi.Ready.toReview] to the review sheet. */
    fun reviewTaken() = update { it.copy(toReview = null) }

    /** Called once [change] is applied: a new device's config is shown, its private key then forgotten. */
    fun applied(change: ChangeSet) {
        val device = pending?.takeIf { it.change === change }
        pending = null
        val read = reading ?: return
        val server = read.server ?: return
        if (device == null) return
        val serverKey = read.serverPublicKey
        if (serverKey == null) {
            say("${device.name} was added, but the router's key could not be read, so there is no code to show. Remove it and add it again.")
            return
        }
        val home = WireGuard.homeSubnets(read.network, read.firewall)
        val config = WireGuard.clientConfig(server, serverKey, device.privateKey, device.address, device.mode, home)
        update { it.copy(newDevice = NewVpnDevice(device.name, config)) }
    }

    fun dismissNewDevice() = update { it.copy(newDevice = null) }

    fun clearMessage() = update { it.copy(message = null) }

    private fun working(block: suspend () -> Unit) {
        val state = _ui.value as? VpnUi.Ready ?: return
        if (state.working) return
        update { it.copy(working = true) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("The router did not answer. Try again.")
            } finally {
                update { it.copy(working = false) }
            }
        }
    }

    private fun say(message: String) = update { it.copy(message = message) }

    private fun update(change: (VpnUi.Ready) -> VpnUi.Ready) = _ui.update { if (it is VpnUi.Ready) change(it) else it }

    companion object {
        /** About how long OpenWrt takes to bring its interfaces back after a network restart. */
        const val RESTART_WAIT_MS = 20_000L

        fun problemText(problem: VpnProblem): String = when (problem) {
            VpnProblem.BAD_PORT -> "Use a single port from 1 to 65535."
            VpnProblem.BAD_ENDPOINT -> "Use an address like 203.0.113.5 or a name like home.example.org, without a port."
            VpnProblem.BAD_KEY -> "The router made a key the app did not recognise. Try again."
            VpnProblem.BAD_NAME -> "Give the device a name of up to 32 characters."
            VpnProblem.NO_WAN_ZONE -> "This router has no internet zone in its firewall, so devices could not reach it from outside."
            VpnProblem.NO_FREE_RANGE -> "Every 10.x.0.0/24 range is already in use on this router."
            VpnProblem.PORT_IN_USE -> "That UDP port is already open or forwarded on this router. Pick another."
            VpnProblem.ALREADY_SET_UP -> "A WireGuard VPN is already set up on this router."
            VpnProblem.RANGE_FULL -> "The VPN's address range is full. Remove a device first."
        }

        /** What the setup form says about the address devices connect to; null when there is nothing to warn about. */
        fun endpointNote(host: String): String? = when (WireGuard.endpointKind(host)) {
            EndpointKind.PRIVATE -> "This is a private address: another router sits between this one and the internet. Forward UDP to this router on that one too, or devices outside cannot connect."
            EndpointKind.SHARED -> "Your provider shares this address with other homes (carrier-grade NAT), so devices outside cannot reach this router. Ask your provider for a public address."
            else -> null
        }
    }
}
