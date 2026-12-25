package dev.openwrtmanager.app.ui.network

import dev.openwrtmanager.app.testing.MainDispatcherRule
import dev.openwrtmanager.app.uci.UciConfig
import dev.openwrtmanager.app.uci.UciSection
import dev.openwrtmanager.app.vpn.KeyPair
import dev.openwrtmanager.app.vpn.PeerStatus
import dev.openwrtmanager.app.vpn.TunnelMode
import dev.openwrtmanager.app.vpn.VpnGateway
import dev.openwrtmanager.app.vpn.VpnReading
import dev.openwrtmanager.app.vpn.VpnStatus
import dev.openwrtmanager.app.vpn.WireGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class VpnViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private val routerPrivate = "cm91dGVyIHByaXZhdGUga2V5IGZvciB0ZXN0aW5nIGs="
    private val routerPublic = "cm91dGVyIHB1YmxpYyBrZXkgZm9yIHRlc3RpbmcgaXQ="
    private val peerPrivate = "cGVlciBwcml2YXRlIGtleSBmb3IgdGVzdGluZyBvbmw="
    private val peerPublic = "cGVlciBwdWJsaWMga2V5IGZvciB0ZXN0aW5nIG9ubHk="

    private fun s(name: String, type: String, o: Map<String, String> = emptyMap(), l: Map<String, List<String>> = emptyMap(), index: Int = 10) =
        UciSection(name, type, false, index, o, l)

    private val baseNetwork = listOf(
        s("lan", "interface", mapOf("proto" to "static"), mapOf("ipaddr" to listOf("192.168.1.1/24")), 1),
        s("wan", "interface", mapOf("proto" to "dhcp"), index = 2),
    )
    private val firewall = UciConfig(
        "firewall",
        listOf(
            s("cfg01", "zone", mapOf("name" to "lan"), mapOf("network" to listOf("lan")), 1),
            s("cfg02", "zone", mapOf("name" to "wan"), mapOf("network" to listOf("wan")), 2),
        ),
    )
    private val withServer = baseNetwork + s(
        "wg0", "interface",
        mapOf("proto" to "wireguard", "listen_port" to "51820", "owm_endpoint" to "203.0.113.5"),
        mapOf("addresses" to listOf("10.7.0.1/24")), 3,
    ) + s("p1", "wireguard_wg0", mapOf("description" to "Phone", "public_key" to peerPublic), mapOf("allowed_ips" to listOf("10.7.0.2/32")), 4)

    private inner class FakeVpn : VpnGateway {
        var installed = true
        var network = UciConfig("network", baseNetwork)
        var installs = 0
        var loaded = true
        var restarts = 0
        var keys = mutableListOf(KeyPair(peerPrivate, peerPublic))

        override suspend fun read(): VpnReading {
            val server = WireGuard.serverOf(network, firewall)
            return VpnReading(
                toolInstalled = installed,
                handlerLoaded = installed && loaded,
                network = network,
                firewall = firewall,
                usedSubnets = listOf("192.168.1.0/24"),
                wanAddress = "192.168.0.210/24",
                server = server,
                serverPublicKey = server?.let { routerPublic },
                status = VpnStatus(1_000L, mapOf(peerPublic to PeerStatus(940L, 10, 20))),
                serverUp = server?.let { installed && loaded },
            )
        }

        override suspend fun installTool(): Boolean {
            installs++
            installed = true
            return true
        }

        override suspend fun restartNetwork(): Boolean {
            restarts++
            return true
        }

        override suspend fun newKeyPair(): KeyPair? = keys.removeFirstOrNull()
    }

    private val gateway = FakeVpn()

    private fun viewModel() = VpnViewModel { gateway }.also { it.load() }

    private fun ready(vm: VpnViewModel) = vm.ui.value as VpnUi.Ready

    @Test
    fun without_the_tool_the_tab_offers_to_install_it() {
        gateway.installed = false
        val vm = viewModel()
        assertFalse(ready(vm).toolInstalled)
        vm.installTool()
        assertEquals(1, gateway.installs)
        assertTrue(ready(vm).toolInstalled)
    }

    @Test
    fun setup_suggests_the_internet_address_and_hands_a_change_to_review() {
        gateway.keys = mutableListOf(KeyPair(routerPrivate, routerPublic))
        val vm = viewModel()
        assertEquals("192.168.0.210", ready(vm).suggestedEndpoint)
        assertNotNull(VpnViewModel.endpointNote("192.168.0.210"))
        assertNull(VpnViewModel.endpointNote("203.0.113.5"))
        vm.setUp("51820", "192.168.0.210")
        val change = ready(vm).toReview!!
        assertEquals("Set up VPN", change.title)
        assertTrue(change.summary.none { routerPrivate in it })
        vm.reviewTaken()
        assertNull(ready(vm).toReview)
    }

    @Test
    fun a_bad_port_is_explained_and_nothing_is_reviewed() {
        gateway.keys = mutableListOf(KeyPair(routerPrivate, routerPublic))
        val vm = viewModel()
        vm.setUp("99999", "203.0.113.5")
        assertNull(ready(vm).toReview)
        assertEquals(VpnViewModel.problemText(dev.openwrtmanager.app.vpn.VpnProblem.BAD_PORT), ready(vm).message)
    }

    @Test
    fun devices_show_with_their_last_handshake() {
        gateway.network = UciConfig("network", withServer)
        val vm = viewModel()
        val device = ready(vm).devices.single()
        assertEquals("Phone", device.peer.name)
        assertEquals(940L, device.status?.lastHandshake)
        assertEquals(1_000L, ready(vm).routerNow)
        assertEquals("203.0.113.5", ready(vm).suggestedEndpoint)
    }

    @Test
    fun an_added_device_shows_its_config_once_the_change_is_applied() {
        gateway.network = UciConfig("network", withServer)
        val vm = viewModel()
        vm.addDevice("Laptop", TunnelMode.HOME_ONLY)
        val change = ready(vm).toReview!!
        assertTrue(change.summary.none { peerPrivate in it })
        assertNull(ready(vm).newDevice)
        vm.reviewTaken()
        vm.applied(change)
        val shown = ready(vm).newDevice!!
        assertEquals("Laptop", shown.name)
        assertTrue("PrivateKey = $peerPrivate" in shown.config)
        assertTrue("Address = 10.7.0.3/32" in shown.config)
        assertTrue("PublicKey = $routerPublic" in shown.config)
        assertTrue("AllowedIPs = 10.7.0.0/24, 192.168.1.0/24" in shown.config)
        assertFalse(peerPrivate in shown.toString())
        vm.dismissNewDevice()
        assertNull(ready(vm).newDevice)
        // The key is forgotten: applying the same change again shows nothing.
        vm.applied(change)
        assertNull(ready(vm).newDevice)
    }

    @Test
    fun another_change_being_applied_never_shows_a_device_config() {
        gateway.network = UciConfig("network", withServer)
        val vm = viewModel()
        vm.addDevice("Laptop", TunnelMode.ALL_TRAFFIC)
        vm.reviewTaken()
        vm.applied(vm.removeDevice(ready(vm).devices.single().peer)!!)
        assertNull(ready(vm).newDevice)
    }

    @Test
    fun a_fresh_install_asks_for_a_network_restart() {
        gateway.network = UciConfig("network", withServer)
        gateway.loaded = false
        val vm = viewModel()
        assertTrue(ready(vm).toolInstalled)
        assertFalse(ready(vm).handlerLoaded)
        assertEquals(false, ready(vm).serverUp)
        vm.restartNetwork()
        assertEquals(1, gateway.restarts)
        assertTrue(ready(vm).restarting)
        // A second tap while it restarts does nothing.
        vm.restartNetwork()
        assertEquals(1, gateway.restarts)
    }

    @Test
    fun no_router_is_offline() {
        val vm = VpnViewModel { null }.also { it.load() }
        assertEquals(VpnUi.Offline, vm.ui.value)
    }
}
