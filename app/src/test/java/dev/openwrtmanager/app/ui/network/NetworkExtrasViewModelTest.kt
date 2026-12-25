package dev.openwrtmanager.app.ui.network

import dev.openwrtmanager.app.clients.Pool
import dev.openwrtmanager.app.router.InterfaceStatus
import dev.openwrtmanager.app.testing.FakeClientsGateway
import dev.openwrtmanager.app.testing.MainDispatcherRule
import dev.openwrtmanager.app.uci.UciConfig
import dev.openwrtmanager.app.uci.UciSection
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class NetworkExtrasViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private val gateway = FakeClientsGateway().apply {
        interfaces = listOf(
            InterfaceStatus("lan", true, "static", "192.168.1.1/24", 7200, 10, 20),
            InterfaceStatus("wan", true, "dhcp", "192.168.0.178/24", 7100, 30, 40),
        )
        config = config.copy(
            dhcp = UciConfig(
                "dhcp",
                config.dhcp.sections + UciSection("cfg0a1b2c", "host", true, 60, mapOf("name" to "printer", "mac" to "11:22:33:44:55:66", "ip" to "192.168.1.50"), emptyMap()),
            ),
        )
    }
    private var connected = true

    private fun viewModel() = NetworkExtrasViewModel { if (connected) gateway else null }.also { it.load() }

    private fun ready(vm: NetworkExtrasViewModel) = vm.ui.value as ExtrasUi.Ready

    @Test
    fun interfaces_come_with_their_pools() {
        val rows = ready(viewModel()).interfaces
        assertEquals(listOf("lan", "wan"), rows.map { it.status.name })
        assertEquals(Pool("lan", "lan", 100, 150, "12h", "192.168.1.0/24"), rows[0].pool)
        assertNull("wan's pool is ignored", rows[1].pool)
    }

    @Test
    fun reservations_listed_with_edit_and_remove() {
        val vm = viewModel()
        val reservation = ready(vm).reservations.single()
        assertEquals("printer", reservation.name)
        val edit = vm.editReservation(reservation, "192.168.1.60", "printer")!!
        assertEquals(listOf("set dhcp.cfg0a1b2c.ip='192.168.1.60'"), edit.batch.script().lines())
        assertEquals(listOf("delete dhcp.cfg0a1b2c"), vm.removeReservation(reservation).batch.script().lines())
    }

    @Test
    fun reservation_problem_is_a_message() {
        val vm = viewModel()
        assertNull(vm.editReservation(ready(vm).reservations.single(), "192.168.1.1", "printer"))
        assertEquals("That is the router's own address.", ready(vm).message)
        vm.clearMessage()
        assertNull(ready(vm).message)
    }

    @Test
    fun pool_edit_problem_is_a_message() {
        val vm = viewModel()
        val pool = ready(vm).interfaces[0].pool!!
        assertNull(vm.editPool(pool, 200, 100, "12h"))
        assertEquals("The pool must fit inside 192.168.1.0/24.", ready(vm).message)
        assertTrue(vm.editPool(pool, 100, 100, "12h")!!.batch.script().contains("limit"))
    }

    @Test
    fun unchanged_pool_is_no_change() {
        val vm = viewModel()
        assertNull(vm.editPool(ready(vm).interfaces[0].pool!!, 100, 150, "12h"))
        assertNull(ready(vm).message)
    }

    @Test
    fun offline_and_failure_states() {
        connected = false
        assertEquals(ExtrasUi.Offline, viewModel().ui.value)
        connected = true
        gateway.failure = IllegalStateException("boom")
        assertEquals(ExtrasUi.Failed, viewModel().ui.value)
    }

    private val link = dev.openwrtmanager.app.router.InternetLink(
        iface = "wan", proto = "dhcp", up = true, device = "wan", ipv4 = "192.168.0.178/24", gateway = "192.168.0.1",
        dns = listOf("192.168.0.1"), ipv6 = null, uptimeSeconds = 7100, throughLan = false,
    )

    @Test
    fun internet_link_is_read_with_the_tab() {
        gateway.internet = link
        val state = ready(viewModel())
        assertEquals(link, state.internet)
        assertTrue(state.internetRead)
        assertEquals(InternetTestState.Idle, state.test)
    }

    @Test
    fun the_internet_link_can_be_edited_with_a_check_that_it_still_works() {
        gateway.internet = link
        val vm = viewModel()
        assertEquals(dev.openwrtmanager.app.router.WanProto.DHCP, ready(vm).wan?.proto)
        assertEquals("wan", ready(vm).wanIface)
        val change = vm.editInternet(dev.openwrtmanager.app.router.WanInput(dev.openwrtmanager.app.router.WanProto.PPPOE, username = "me@isp", password = "pw"))!!
        assertEquals("Change internet settings", change.title)
        assertTrue(change.verify!!.command.contains("network.interface.wan status"))
        assertTrue(change.summary.none { "pw" in it.split(' ') })
        // Nothing changed: no review at all.
        assertNull(vm.editInternet(dev.openwrtmanager.app.router.WanInput(dev.openwrtmanager.app.router.WanProto.DHCP)))
        assertNull(ready(vm).message)
    }

    @Test
    fun a_bad_edit_is_explained() {
        gateway.internet = link
        val vm = viewModel()
        assertNull(vm.editInternet(dev.openwrtmanager.app.router.WanInput(dev.openwrtmanager.app.router.WanProto.PPPOE, username = "me@isp")))
        assertEquals(wanProblemText(dev.openwrtmanager.app.router.WanProblem.NEED_PASSWORD), ready(vm).message)
    }

    @Test
    fun an_access_point_has_nothing_to_edit() {
        gateway.internet = link.copy(iface = "lan", throughLan = true)
        assertNull(ready(viewModel()).wan)
    }

    @Test
    fun a_router_with_no_way_out_can_still_fix_its_internet_settings() {
        gateway.internet = null
        assertEquals("wan", ready(viewModel()).wanIface)
    }

    @Test
    fun a_failed_internet_read_keeps_the_rest_of_the_tab() {
        gateway.internetFailure = IllegalStateException("boom")
        val state = ready(viewModel())
        assertEquals(2, state.interfaces.size)
        assertNull(state.internet)
        assertEquals(false, state.internetRead)
    }

    @Test
    fun the_test_runs_against_the_links_gateway() {
        gateway.internet = link
        val dummy = dev.openwrtmanager.app.admin.DiagResult(dev.openwrtmanager.app.admin.DiagTool.PING, "1.1.1.1", true, "ok", "")
        gateway.internetCheck = dev.openwrtmanager.app.router.InternetTest.verdict(dummy, dummy, dummy.copy(tool = dev.openwrtmanager.app.admin.DiagTool.LOOKUP), false)
        val vm = viewModel()
        vm.testInternet()
        assertEquals(listOf<Pair<String?, Boolean>>("192.168.0.1" to false), gateway.internetTests)
        assertEquals(listOf(false), gateway.ipv6Tests)
        val done = ready(vm).test as InternetTestState.Done
        assertTrue(done.check.ok)
    }

    @Test
    fun a_link_with_ipv6_also_tests_ipv6() {
        gateway.internet = link.copy(ipv6Prefix = "2001:db8:42::/56")
        val dummy = dev.openwrtmanager.app.admin.DiagResult(dev.openwrtmanager.app.admin.DiagTool.PING, "1.1.1.1", true, "ok", "")
        gateway.internetCheck = dev.openwrtmanager.app.router.InternetTest.verdict(dummy, dummy, dummy.copy(tool = dev.openwrtmanager.app.admin.DiagTool.LOOKUP), false)
        val vm = viewModel()
        vm.testInternet()
        assertEquals(listOf(true), gateway.ipv6Tests)
    }

    @Test
    fun an_ipv6_only_link_reaches_the_internet_over_ipv6() {
        gateway.internet = link.copy(gateway = null, ipv6 = "2001:db8::7", ipv6Only = true)
        val dummy = dev.openwrtmanager.app.admin.DiagResult(dev.openwrtmanager.app.admin.DiagTool.PING, "x", true, "ok", "")
        gateway.internetCheck = dev.openwrtmanager.app.router.InternetTest.verdict(null, dummy, dummy.copy(tool = dev.openwrtmanager.app.admin.DiagTool.LOOKUP), false)
        val vm = viewModel()
        vm.testInternet()
        assertEquals(listOf(dev.openwrtmanager.app.router.InternetTest.IPV6_TARGET), gateway.internetTargets)
        assertEquals(listOf(false), gateway.ipv6Tests)
    }

    @Test
    fun a_test_that_throws_says_it_could_not_run() {
        gateway.internet = link
        val vm = viewModel()
        vm.testInternet()
        assertEquals(InternetTestState.Failed, ready(vm).test)
    }
}
