package dev.openwrtmanager.app.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.openwrtmanager.app.wifi.WifiGatewayProvider
import dev.openwrtmanager.app.wifi.wifiQrPayload
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.openwrtmanager.app.connection.ConnectionManager
import dev.openwrtmanager.app.connection.ConnectionState
import dev.openwrtmanager.app.data.Profile
import dev.openwrtmanager.app.domain.Band
import dev.openwrtmanager.app.domain.Rate
import dev.openwrtmanager.app.domain.RateSampler
import dev.openwrtmanager.app.domain.SystemInfo
import dev.openwrtmanager.app.domain.TimeSource
import dev.openwrtmanager.app.domain.WifiNetwork
import dev.openwrtmanager.app.firmware.FirmwareChecker
import dev.openwrtmanager.app.firmware.FirmwareStatus
import dev.openwrtmanager.app.firmware.InstalledFirmware
import dev.openwrtmanager.app.router.RouterClient
import dev.openwrtmanager.app.router.RouterError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject


sealed interface HomeStatus {
    data object NoDevice : HomeStatus
    data object Connecting : HomeStatus
    data object Online : HomeStatus
    data class Offline(val error: Throwable) : HomeStatus
}

/** One SSID as the user thinks of it, even when it is broadcast on several bands. */
data class WifiRow(
    val ssid: String,
    val bands: List<Band>,
    val encrypted: Boolean,
    val up: Boolean,
    val clients: Int,
)

class QrRequest(val ssid: String, val payload: String) {
    override fun toString(): String = "QrRequest($ssid)"
}

data class HomeUi(
    val deviceName: String = "",
    val status: HomeStatus = HomeStatus.NoDevice,
    /** True once the first full load for this device has finished. */
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    val uplinkPresent: Boolean = false,
    val rate: Rate? = null,
    val history: List<Rate> = emptyList(),
    /** Counts every sample taken, so the graph moves on even when a rate repeats. */
    val sampleCount: Long = 0,
    val wifi: List<WifiRow> = emptyList(),
    val clientTotal: Int? = null,
    val system: SystemInfo? = null,
    /** Whether a newer OpenWrt release is out for this device; null until checked or when it cannot be. */
    val firmware: FirmwareStatus? = null,
    /** How long one command to the router took, in milliseconds; null unless online. */
    val responseMs: Long? = null,
)

fun mergeWifi(networks: List<WifiNetwork>): List<WifiRow> =
    networks.groupBy { it.ssid to it.encryption }.map { (key, group) ->
        WifiRow(
            ssid = key.first,
            bands = group.map { it.band }.distinct().sortedBy { it.ordinal },
            encrypted = key.second != "none",
            up = group.any { it.up },
            clients = group.sumOf { it.clientCount },
        )
    }

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val connection: ConnectionManager,
    private val gateways: WifiGatewayProvider,
    private val firmwareChecker: FirmwareChecker = FirmwareChecker({ null }) { 0L },
    private val time: TimeSource,
) : ViewModel() {
    private val _ui = MutableStateFlow(HomeUi())
    private val _qr = MutableStateFlow<QrRequest?>(null)
    val qr: StateFlow<QrRequest?> = _qr.asStateFlow()
    val ui: StateFlow<HomeUi> = _ui.asStateFlow()

    private val sampler = RateSampler()
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private var profileId: Long? = null
    private var session: RouterClient? = null
    private var uplink: String? = null
    private var firmwareFor: InstalledFirmware? = null

    /**
     * Follows the connection and polls the router while it is online. Runs until cancelled:
     * the screen calls this only while it is visible, so nothing is polled in the background.
     */
    suspend fun poll() {
        connection.state.collectLatest { state ->
            when (state) {
                ConnectionState.NoProfile -> {
                    profileId = null
                    session = null
                    _ui.value = HomeUi()
                }
                is ConnectionState.Connecting -> {
                    show(state.profile)
                    _ui.update { it.copy(status = HomeStatus.Connecting, responseMs = null) }
                }
                is ConnectionState.Offline -> {
                    show(state.profile)
                    _ui.update { it.copy(status = HomeStatus.Offline(state.error), refreshing = false, responseMs = null) }
                }
                is ConnectionState.Online -> {
                    show(state.profile)
                    sampler.reset()
                    if (session !== state.router) {
                        // A new connection: counters may have restarted, so old samples no longer line up.
                        session = state.router
                        uplink = null
                        _ui.update { it.copy(rate = null, history = emptyList()) }
                    }
                    _ui.update { it.copy(status = HomeStatus.Online) }
                    runSession(state.router)
                }
            }
        }
    }

    /**
     * Loads the join code for one network on request. The password is fetched only now, kept only
     * while the dialog is open, and never becomes part of the Home screen state.
     */
    fun showQr(ssid: String) {
        val gateway = gateways.current() ?: return
        viewModelScope.launch {
            try {
                val group = gateway.wifi().groups.firstOrNull { it.ssid == ssid && it.first.security != null } ?: return@launch
                val first = group.first
                _qr.value = QrRequest(ssid, wifiQrPayload(ssid, first.security!!, first.key, first.hidden))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No code to show; the row simply does nothing.
            }
        }
    }

    fun dismissQr() {
        _qr.value = null
    }

    /** Pull to refresh. Reloads now when online, otherwise asks for a reconnect. */
    fun refresh() {
        if (_ui.value.status is HomeStatus.Online) {
            _ui.update { it.copy(refreshing = true) }
            refreshRequests.trySend(Unit)
        } else {
            connection.retryNow()
        }
    }

    private fun show(profile: Profile) {
        if (profileId != profile.id) {
            profileId = profile.id
            session = null
            firmwareFor = null
            _ui.value = HomeUi()
        }
        _ui.update { it.copy(deviceName = profile.name) }
    }

    private suspend fun runSession(router: RouterClient) {
        try {
            coroutineScope {
                refreshSlow(router)
                launch {
                    while (true) {
                        sampleRate(router)
                        delay(FAST_MS)
                    }
                }
                launch {
                    while (true) {
                        withTimeoutOrNull(SLOW_MS) { refreshRequests.receive() }
                        refreshSlow(router)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The transport failed, or something unexpected happened. Stop polling; the manager
            // reconnects and a new session starts. Nothing here may crash the app.
            connection.reportFailure(e)
        }
    }

    private suspend fun sampleRate(router: RouterClient) {
        val device = uplink ?: return
        // Commands share one connection: a poll that waited behind the slow refresh would time the queue.
        val clean = !slowInFlight
        val runsBefore = slowRuns
        val started = time.nowMillis()
        val counters = soft { router.counters(device) } ?: return
        if (clean && !slowInFlight && slowRuns == runsBefore) noteResponse(time.nowMillis() - started)
        val rate = sampler.sample(counters, time.nowMillis()) ?: return
        _ui.update { it.copy(rate = rate, history = (it.history + rate).takeLast(HISTORY_SIZE), sampleCount = it.sampleCount + 1) }
    }

    private fun noteResponse(ms: Long) {
        if (_ui.value.status is HomeStatus.Online) _ui.update { it.copy(responseMs = ms) }
    }

    private var slowInFlight = false
    private var slowRuns = 0

    private suspend fun refreshSlow(router: RouterClient) {
        slowInFlight = true
        slowRuns++
        try {
            refreshSlowNow(router)
        } finally {
            slowInFlight = false
        }
    }

    private suspend fun refreshSlowNow(router: RouterClient) {
        val started = time.nowMillis()
        // One command for everything that changes slowly; a transport failure still ends the session.
        val reading = router.homeReading()
        val readMs = time.nowMillis() - started
        val system = reading.system
        val wifi = reading.wifi
        val leases = reading.leases
        // A failed read keeps the previous answer: only a successful one may say there is no uplink.
        val device = if (reading.uplinkRead) reading.uplink else uplink
        // Without an uplink there is no fast poll to time; this one command stands in for it.
        if (device == null && reading.answered) noteResponse(readMs)
        if (device != uplink) {
            uplink = device
            sampler.reset()
            _ui.update { it.copy(rate = null, history = emptyList()) }
        }
        _ui.update { old ->
            val rows = wifi?.let(::mergeWifi) ?: old.wifi
            old.copy(
                loaded = true,
                refreshing = false,
                uplinkPresent = device != null,
                system = system ?: old.system,
                wifi = rows,
                // Counted like the Clients tab when the router lets us. Otherwise leases miss clients
                // served by another DHCP server and Wi-Fi counts miss wired ones, so show the larger.
                // Stays unknown until at least one source has answered.
                clientTotal = when {
                    reading.online != null -> reading.online
                    leases == null && wifi == null && old.clientTotal == null -> null
                    else -> maxOf(leases ?: 0, rows.sumOf { it.clients })
                },
            )
        }
        system?.installed?.let(::checkFirmwareOnce)
    }

    /** Once per installed build while this screen lives; the checker itself caches across screens. */
    private fun checkFirmwareOnce(installed: InstalledFirmware) {
        if (installed == firmwareFor) return
        firmwareFor = installed
        viewModelScope.launch {
            val status = try {
                firmwareChecker.check(installed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (firmwareFor == installed) _ui.update { it.copy(firmware = status) }
        }
    }

    /** One odd answer from the router should not blank the screen: keep going with what we have. */
    private suspend fun <T> soft(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: RouterError) {
            null
        }

    private companion object {
        const val FAST_MS = 2_000L
        const val SLOW_MS = 10_000L
        const val HISTORY_SIZE = 60
    }
}
