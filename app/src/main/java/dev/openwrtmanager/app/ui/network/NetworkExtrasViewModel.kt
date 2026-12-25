package dev.openwrtmanager.app.ui.network

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.openwrtmanager.app.apply.ChangeSet
import dev.openwrtmanager.app.clients.ClientsGatewayProvider
import dev.openwrtmanager.app.clients.DeviceConfig
import dev.openwrtmanager.app.clients.DhcpPools
import dev.openwrtmanager.app.clients.Planned
import dev.openwrtmanager.app.clients.Pool
import dev.openwrtmanager.app.clients.PoolProblem
import dev.openwrtmanager.app.clients.Reservation
import dev.openwrtmanager.app.clients.Reservations
import dev.openwrtmanager.app.router.InterfaceStatus
import dev.openwrtmanager.app.router.InternetCheck
import dev.openwrtmanager.app.router.InternetLink
import dev.openwrtmanager.app.ui.clients.ClientsViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class InterfaceRow(val status: InterfaceStatus, val pool: Pool?)

/** The connection test on the Internet card. */
sealed interface InternetTestState {
    data object Idle : InternetTestState
    data object Running : InternetTestState
    data object Failed : InternetTestState
    data class Done(val check: InternetCheck) : InternetTestState
}

sealed interface ExtrasUi {
    data object Loading : ExtrasUi
    data object Offline : ExtrasUi
    data object Failed : ExtrasUi

    data class Ready(
        val interfaces: List<InterfaceRow>,
        val reservations: List<Reservation>,
        val message: String? = null,
        /** Null when there is no way out, or when it could not be read ([internetRead] false). */
        val internet: InternetLink? = null,
        val internetRead: Boolean = true,
        val test: InternetTestState = InternetTestState.Idle,
        /** The internet link's settings, when they can be edited here; null on an access point or an unusual link. */
        val wan: dev.openwrtmanager.app.router.WanSettings? = null,
        val wanIface: String? = null,
    ) : ExtrasUi
}

/** Interfaces, DHCP pools and address reservations for the Network tab. */
@HiltViewModel
class NetworkExtrasViewModel @Inject constructor(
    private val gateways: ClientsGatewayProvider,
) : ViewModel() {
    private val _ui = MutableStateFlow<ExtrasUi>(ExtrasUi.Loading)
    val ui: StateFlow<ExtrasUi> = _ui.asStateFlow()

    private var config: DeviceConfig? = null

    fun load() {
        viewModelScope.launch {
            val gateway = gateways.current()
            if (gateway == null) {
                _ui.value = ExtrasUi.Offline
                return@launch
            }
            try {
                val deviceConfig = gateway.config()
                val interfaces = gateway.interfaces()
                // The card is extra: a failed read must not hide the rest of the tab.
                val internet = try {
                    Result.success(gateway.internet())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
                config = deviceConfig
                val pools = DhcpPools.pools(deviceConfig.dhcp, deviceConfig.network).associateBy { it.iface }
                val previous = _ui.value as? ExtrasUi.Ready
                // The way out, or "wan" when there is none: a broken internet link is exactly when this is needed.
                val link = internet.getOrNull()
                val wanIface = when {
                    link?.throughLan == true -> null
                    link != null -> link.iface
                    internet.isSuccess -> "wan"
                    else -> null
                }
                val wan = wanIface?.let { dev.openwrtmanager.app.router.InternetSettings.current(deviceConfig.network, it) }
                    ?.takeIf { wanIface != "lan" && it.baseDevice != "br-lan" }
                _ui.value = ExtrasUi.Ready(
                    interfaces = interfaces.map { InterfaceRow(it, pools[it.name]) },
                    reservations = Reservations.list(deviceConfig.dhcp),
                    internet = internet.getOrNull(),
                    internetRead = internet.isSuccess,
                    test = previous?.test ?: InternetTestState.Idle,
                    wan = wan,
                    wanIface = wanIface.takeIf { wan != null },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_ui.value !is ExtrasUi.Ready) _ui.value = ExtrasUi.Failed
            }
        }
    }

    /** Runs the connection test from the router. Reads only; takes a few seconds. */
    fun testInternet() {
        val link = (_ui.value as? ExtrasUi.Ready)?.internet ?: return
        if ((_ui.value as? ExtrasUi.Ready)?.test == InternetTestState.Running) return
        val gateway = gateways.current() ?: return
        setTest(InternetTestState.Running)
        viewModelScope.launch {
            val next = try {
                InternetTestState.Done(gateway.testInternet(link.gateway, link.throughLan, link.testIpv6Too, link.internetTarget))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                InternetTestState.Failed
            }
            setTest(next)
        }
    }

    private fun setTest(state: InternetTestState) = _ui.update { if (it is ExtrasUi.Ready) it.copy(test = state) else it }

    fun clearMessage() = _ui.update { if (it is ExtrasUi.Ready) it.copy(message = null) else it }

    /** The change for these pool settings; null when nothing changes or the settings would not work. */
    fun editPool(pool: Pool, start: Int, limit: Int, leasetime: String): ChangeSet? =
        when (val planned = DhcpPools.edit(pool, start, limit, leasetime)) {
            is Planned.Ready -> planned.change.takeIf { !it.isEmpty() }
            is Planned.Problem -> {
                say(
                    when (planned.problem) {
                        PoolProblem.START_OUT_OF_RANGE -> "The first address must be between 1 and 254."
                        PoolProblem.POOL_OUTSIDE_SUBNET -> "The pool must fit inside ${pool.subnet}."
                        PoolProblem.BAD_LEASE_TIME -> "Use a lease time like 30m, 12h, 1d or infinite, at least 2 minutes."
                    },
                )
                null
            }
        }

    fun editReservation(reservation: Reservation, ip: String, name: String): ChangeSet? {
        val deviceConfig = config ?: return null
        return when (val planned = Reservations.edit(deviceConfig.dhcp, deviceConfig.network, reservation, ip, name)) {
            is Planned.Ready -> planned.change.takeIf { !it.isEmpty() }
            is Planned.Problem -> {
                say(ClientsViewModel.reservationText(planned.problem))
                null
            }
        }
    }

    fun removeReservation(reservation: Reservation): ChangeSet = Reservations.remove(reservation)

    /** The change for these internet settings; null when nothing changes or they would not work. */
    fun editInternet(input: dev.openwrtmanager.app.router.WanInput): ChangeSet? {
        val state = _ui.value as? ExtrasUi.Ready ?: return null
        val iface = state.wanIface ?: return null
        val network = config?.network ?: return null
        return when (val planned = dev.openwrtmanager.app.router.InternetSettings.plan(network, iface, input, state.internet?.ipv6Only == true)) {
            is Planned.Ready -> planned.change.takeIf { !it.isEmpty() }
            is Planned.Problem -> {
                say(wanProblemText(planned.problem))
                null
            }
        }
    }

    private fun say(message: String) = _ui.update { if (it is ExtrasUi.Ready) it.copy(message = message) else it }
}

internal fun wanProblemText(problem: dev.openwrtmanager.app.router.WanProblem): String = when (problem) {
    dev.openwrtmanager.app.router.WanProblem.NOT_EDITABLE -> "This link cannot be changed here. Use the config editor for it."
    dev.openwrtmanager.app.router.WanProblem.BAD_ADDRESS -> "Use an address with its prefix length, like 203.0.113.5/24."
    dev.openwrtmanager.app.router.WanProblem.BAD_GATEWAY -> "The gateway must be another address in the same range as the router's address."
    dev.openwrtmanager.app.router.WanProblem.ADDRESS_CLASH -> "That address range is already used by one of this router's own networks."
    dev.openwrtmanager.app.router.WanProblem.NEED_DNS -> "Add at least one DNS server, like 1.1.1.1."
    dev.openwrtmanager.app.router.WanProblem.BAD_DNS -> "DNS servers must be IP addresses, like 1.1.1.1 or 2606:4700:4700::1111."
    dev.openwrtmanager.app.router.WanProblem.BAD_VLAN -> "A VLAN ID is a number from 1 to 4094. Leave it empty for none."
    dev.openwrtmanager.app.router.WanProblem.NEED_USERNAME -> "Enter the PPPoE username your provider gave you."
    dev.openwrtmanager.app.router.WanProblem.NEED_PASSWORD -> "Enter the PPPoE password your provider gave you."
}
