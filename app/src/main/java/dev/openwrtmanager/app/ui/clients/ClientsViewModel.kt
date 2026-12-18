package dev.openwrtmanager.app.ui.clients

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.openwrtmanager.app.apply.ChangeSet
import dev.openwrtmanager.app.clients.BlockPlanner
import dev.openwrtmanager.app.clients.PauseLength
import dev.openwrtmanager.app.clients.PausePlanner
import dev.openwrtmanager.app.clients.UsageReading
import dev.openwrtmanager.app.clients.Client
import dev.openwrtmanager.app.clients.ClientActions
import dev.openwrtmanager.app.clients.ClientLink
import dev.openwrtmanager.app.clients.ClientsGatewayProvider
import dev.openwrtmanager.app.clients.DeviceConfig
import dev.openwrtmanager.app.clients.Planned
import dev.openwrtmanager.app.clients.ReservationProblem
import dev.openwrtmanager.app.clients.Reservations
import dev.openwrtmanager.app.clients.WakeOnLan
import dev.openwrtmanager.app.clients.WakeResult
import dev.openwrtmanager.app.clients.WakeTarget
import dev.openwrtmanager.app.clients.actionsFor
import dev.openwrtmanager.app.clients.mergeClients
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

sealed interface ClientsUi {
    data object Loading : ClientsUi
    data object Offline : ClientsUi
    data object Failed : ClientsUi

    data class Ready(
        /** Everything seen right now, blocked ones included. */
        val online: List<Client>,
        /** Every blocked device, seen or not. */
        val blocked: List<Client>,
        val missing: List<String>,
        /** The router listed nearby devices in a form the app could not read, so wired devices may be missing. */
        val wiredUnreadable: Boolean = false,
        /** True when open connections may outlive a block (flow offloading on). */
        val offloading: Boolean,
        val message: String? = null,
        /** Devices that could be woken, and where a typed MAC goes. */
        val wakeTargets: List<WakeTarget> = emptyList(),
        val lanDevice: String? = null,
        val wake: WakeState = WakeState(),
        val usage: UsageState = UsageState(),
    ) : ClientsUi
}

/** [needsTool]: the router lacks etherwake, so the sheet offers to install it. */
data class WakeState(val needsTool: Boolean = false, val busy: Boolean = false)

/**
 * Data usage. [offered]: this device routes traffic, so usage can be counted here. [needsTool]: nlbwmon
 * is missing. [since]: the day of the month the period started, when it is monthly.
 */
data class UsageState(
    val offered: Boolean = false,
    val byMac: Map<String, dev.openwrtmanager.app.clients.Usage> = emptyMap(),
    val since: Int? = null,
    val needsTool: Boolean = false,
    val busy: Boolean = false,
)

@HiltViewModel
class ClientsViewModel @Inject constructor(
    private val gateways: ClientsGatewayProvider,
) : ViewModel() {
    private val _ui = MutableStateFlow<ClientsUi>(ClientsUi.Loading)
    val ui: StateFlow<ClientsUi> = _ui.asStateFlow()

    private var config: DeviceConfig? = null
    private var myAddress: String? = null
    private var fileChecked = false
    /** Once nlbwmon is known to be missing, stop asking until it is installed. */
    private var usageMissing = false
    private val loading = kotlinx.coroutines.sync.Mutex()

    /** Refreshes every 5 s until cancelled; the screen runs this only while it is visible. */
    suspend fun poll() {
        while (true) {
            load()
            delay(REFRESH_MS)
        }
    }

    fun refresh() {
        viewModelScope.launch { load() }
    }

    private suspend fun load() = loading.withLock {
        val gateway = gateways.current()
        if (gateway == null) {
            _ui.value = ClientsUi.Offline
            return@withLock
        }
        try {
            val deviceConfig = gateway.config()
            val readings = gateway.readings()
            if (myAddress == null) myAddress = gateway.myAddress()
            // An upgrade that kept settings may have lost the include file; without it blocks do nothing.
            if (!fileChecked && BlockPlanner.blockedMacs(deviceConfig.firewall).isNotEmpty()) fileChecked = gateway.ensureBlockFile()
            config = deviceConfig
            // Only read the clock when there is a pause to compare it with.
            val paused = if (PausePlanner.pauses(deviceConfig.firewall).isEmpty()) {
                emptyMap()
            } else {
                gateway.clock()?.let { now ->
                    PausePlanner.active(deviceConfig.firewall, now).mapValues { (_, end) -> PausePlanner.describe(now, end) }
                }.orEmpty()
            }
            val clients = mergeClients(readings, deviceConfig).map { it.copy(pausedUntil = paused[it.mac]) }
            val previous = _ui.value as? ClientsUi.Ready
            val message = previous?.message
            val usage = readUsage(gateway, deviceConfig, previous?.usage)
            _ui.value = ClientsUi.Ready(
                online = clients.filter { it.link != ClientLink.OFFLINE },
                blocked = clients.filter { it.blocked },
                missing = readings.missing,
                wiredUnreadable = readings.neighboursUnreadable,
                offloading = BlockPlanner.offloadingOn(deviceConfig.firewall),
                message = message,
                wakeTargets = WakeOnLan.targets(readings, deviceConfig),
                lanDevice = WakeOnLan.lanDevice(deviceConfig),
                wake = previous?.wake ?: WakeState(),
                usage = usage,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (_ui.value !is ClientsUi.Ready) _ui.value = ClientsUi.Failed
        }
    }

    fun actions(client: Client): ClientActions =
        config?.let { actionsFor(client, it) } ?: ClientActions(reconnect = false, reserve = false, block = false)

    fun isThisPhone(client: Client): Boolean = client.ip != null && client.ip == myAddress

    fun clearMessage() = _ui.update { if (it is ClientsUi.Ready) it.copy(message = null) else it }

    fun reconnect(client: Client) {
        val ifname = client.ifname ?: return
        viewModelScope.launch {
            val ok = try {
                gateways.current()?.reconnect(ifname, client.mac) == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            val name = label(client)
            say(if (ok) "Asked $name to reconnect." else "Could not reconnect $name. It may have left already.")
        }
    }

    /**
     * Changes are planned from the router's config as it is now, never from the copy the list was
     * drawn from: that may be seconds old, or from another device after a switch.
     */
    private suspend fun freshConfig(): DeviceConfig? = try {
        gateways.current()?.config()?.also { config = it }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    } ?: run {
        say("Could not read the router's current settings. Nothing was changed.")
        null
    }

    suspend fun reserve(client: Client, ip: String, name: String): ChangeSet? {
        val deviceConfig = freshConfig() ?: return null
        return when (val planned = Reservations.add(deviceConfig.dhcp, deviceConfig.network, client.mac, ip, name)) {
            is Planned.Ready -> planned.change
            is Planned.Problem -> {
                say(reservationText(planned.problem))
                null
            }
        }
    }

    /** Puts the fixed include file in place first; without it the block would do nothing. */
    suspend fun block(client: Client): ChangeSet? {
        val written = try {
            gateways.current()?.ensureBlockFile() == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!written) {
            say("Could not prepare the block on the router. Nothing was changed.")
            return null
        }
        val deviceConfig = freshConfig() ?: return null
        return BlockPlanner.block(deviceConfig.firewall, client.mac, label(client))
    }

    suspend fun unblock(client: Client): ChangeSet? {
        val deviceConfig = freshConfig() ?: return null
        return BlockPlanner.unblock(deviceConfig.firewall, client.mac, label(client))
    }

    /** Plans a pause ending [length] from the router's own clock, never the phone's. */
    suspend fun pause(client: Client, length: PauseLength): ChangeSet? {
        val now = routerClock() ?: run {
            say("Could not read the router's clock. Nothing was changed.")
            return null
        }
        val deviceConfig = freshConfig() ?: return null
        if (PausePlanner.wanZone(deviceConfig.firewall) == null) {
            say("This router has no internet zone to pause against. Nothing was changed.")
            return null
        }
        return PausePlanner.pause(deviceConfig.firewall, client.mac, label(client), now, length)
    }

    suspend fun resume(client: Client): ChangeSet? {
        val now = routerClock()
        val deviceConfig = freshConfig() ?: return null
        return PausePlanner.resume(deviceConfig.firewall, client.mac, label(client), now)
    }

    private suspend fun routerClock(): java.time.LocalDateTime? = try {
        gateways.current()?.clock()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Wakes a listed device. */
    fun wake(target: WakeTarget) = send(target.mac, target.device, target.name ?: target.mac)

    /** Wakes a typed MAC on the LAN. False when the text is not a MAC, so the sheet can say so. */
    fun wakeMac(text: String): Boolean {
        val mac = WakeOnLan.parseMac(text) ?: return false
        val device = (_ui.value as? ClientsUi.Ready)?.lanDevice
        if (device == null) {
            say("This device has no LAN to send the wake-up on.")
            return true
        }
        send(mac, device, mac)
        return true
    }

    private fun send(mac: String, device: String, name: String) {
        if (setWake { it.busy }) return
        updateWake { it.copy(busy = true) }
        viewModelScope.launch {
            val result = try {
                gateways.current()?.wake(mac, device) ?: WakeResult.FAILED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                WakeResult.FAILED
            }
            updateWake { it.copy(busy = false, needsTool = result == WakeResult.NO_TOOL) }
            when (result) {
                WakeResult.SENT -> say("Sent a wake-up to $name. A computer can take a minute to start.")
                WakeResult.NO_TOOL -> Unit
                WakeResult.FAILED -> say("Could not send the wake-up to $name.")
            }
        }
    }

    /** Installs etherwake after the person agreed to it. */
    fun installWakeTool() {
        if (setWake { it.busy }) return
        updateWake { it.copy(busy = true) }
        viewModelScope.launch {
            val ok = try {
                gateways.current()?.installWakeTool() == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            updateWake { it.copy(busy = false, needsTool = !ok) }
            say(if (ok) "Installed etherwake. You can wake devices now." else "Could not install etherwake. The router may have no internet connection.")
        }
    }

    /** Usage is only counted where traffic is routed, which is also where Block works. */
    private suspend fun readUsage(gateway: dev.openwrtmanager.app.clients.ClientsGateway, config: DeviceConfig, previous: UsageState?): UsageState {
        val offered = config.firewallEnabled && PausePlanner.wanZone(config.firewall) != null
        if (!offered) return UsageState()
        val busy = previous?.busy ?: false
        if (usageMissing) return UsageState(offered = true, needsTool = true, busy = busy)
        return when (val reading = try {
            gateway.usage()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            UsageReading.Failed
        }) {
            is UsageReading.Ready -> UsageState(offered = true, byMac = reading.byMac, since = reading.since, busy = busy)
            UsageReading.NoTool -> {
                usageMissing = true
                UsageState(offered = true, needsTool = true, busy = busy)
            }
            // Keep the last totals through a failed read rather than blanking them.
            UsageReading.Failed -> previous?.copy(offered = true) ?: UsageState(offered = true)
        }
    }

    fun installUsageTool() {
        if ((_ui.value as? ClientsUi.Ready)?.usage?.busy == true) return
        updateUsage { it.copy(busy = true) }
        viewModelScope.launch {
            val ok = try {
                gateways.current()?.installUsageTool() == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (ok) usageMissing = false
            updateUsage { it.copy(busy = false, needsTool = !ok) }
            say(
                if (ok) {
                    "Installed nlbwmon. It counts from now on, so totals start at zero."
                } else {
                    "Could not install nlbwmon. The router may have no internet connection."
                },
            )
            load()
        }
    }

    private fun updateUsage(change: (UsageState) -> UsageState) =
        _ui.update { if (it is ClientsUi.Ready) it.copy(usage = change(it.usage)) else it }

    private fun setWake(check: (WakeState) -> Boolean): Boolean = (_ui.value as? ClientsUi.Ready)?.wake?.let(check) == true

    private fun updateWake(change: (WakeState) -> WakeState) =
        _ui.update { if (it is ClientsUi.Ready) it.copy(wake = change(it.wake)) else it }

    private fun say(message: String) = _ui.update { if (it is ClientsUi.Ready) it.copy(message = message) else it }

    companion object {
        private const val REFRESH_MS = 5_000L

        fun label(client: Client): String = client.name ?: client.mac

        fun reservationText(problem: ReservationProblem): String = when (problem) {
            ReservationProblem.BadName -> "Use letters, digits and hyphens for the name, up to 63, not starting or ending with a hyphen."
            ReservationProblem.BadIp -> "That is not an address a device can use."
            ReservationProblem.OutsideNetwork -> "That address is outside every network this router hands out addresses on."
            ReservationProblem.RouterAddress -> "That is the router's own address."
            ReservationProblem.IpTaken -> "Another device already has that address reserved."
            ReservationProblem.MacTaken -> "This device already has a reservation. Change it on the Network tab."
        }
    }
}
