package dev.openwrtmanager.app.router

import dev.openwrtmanager.app.clients.Planned
import dev.openwrtmanager.app.uci.UciConfig
import dev.openwrtmanager.app.uci.UciSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetSettingsTest {
    private fun s(name: String, type: String, o: Map<String, String> = emptyMap(), l: Map<String, List<String>> = emptyMap(), index: Int = 10) =
        UciSection(name, type, false, index, o, l)

    private val lan = s("lan", "interface", mapOf("proto" to "static", "device" to "br-lan"), mapOf("ipaddr" to listOf("192.168.1.1/24")), 1)
    private val wan6 = s("wan6", "interface", mapOf("device" to "wan", "proto" to "dhcpv6"), index = 3)
    private fun network(wan: UciSection, six: UciSection? = wan6) = UciConfig("network", listOfNotNull(lan, wan, six))

    private val dhcpWan = s("wan", "interface", mapOf("device" to "wan", "proto" to "dhcp"), index = 2)
    private val pppoeWan = s(
        "wan", "interface",
        mapOf("device" to "wan.100", "proto" to "pppoe", "username" to "me@isp", "password" to "secret", "peerdns" to "0"),
        mapOf("dns" to listOf("1.1.1.1")), 2,
    )
    private val pppoeWan6 = s("wan6", "interface", mapOf("device" to "@wan", "proto" to "dhcpv6"), index = 3)

    private fun plan(net: UciConfig, input: WanInput) = InternetSettings.plan(net, "wan", input)
    private fun lines(planned: Planned<WanProblem>) = (planned as Planned.Ready).change.batch.script().lines()
    private fun problem(planned: Planned<WanProblem>) = (planned as Planned.Problem).problem

    @Test
    fun current_settings_are_read_without_the_password() {
        val now = InternetSettings.current(network(pppoeWan, pppoeWan6), "wan")!!
        assertEquals(WanProto.PPPOE, now.proto)
        assertEquals("me@isp", now.username)
        assertTrue(now.hasPassword)
        assertEquals(100, now.vlan)
        assertEquals("wan", now.baseDevice)
        assertEquals(listOf("1.1.1.1"), now.dns)
        assertFalse("secret" in now.toString())
        assertEquals(WanProto.DHCP, InternetSettings.current(network(dhcpWan), "wan")!!.proto)
        // Other protocols (mobile modems, tunnels) are left alone.
        assertNull(InternetSettings.current(network(dhcpWan.copy(options = mapOf("proto" to "qmi"))), "wan"))
        assertNull(InternetSettings.current(network(dhcpWan), "nothere"))
    }

    @Test
    fun dhcp_to_pppoe_with_a_vlan_moves_ipv6_onto_the_session() {
        val change = (plan(network(dhcpWan), WanInput(WanProto.PPPOE, username = "me@isp", password = "pw", vlan = "100")) as Planned.Ready).change
        assertEquals(
            listOf(
                "set network.wan.proto='pppoe'",
                "set network.wan.device='wan.100'",
                "set network.wan.username='me@isp'",
                "set network.wan.password='pw'",
                "set network.wan6.device='@wan'",
            ),
            change.batch.script().lines(),
        )
        assertEquals(
            listOf(
                "Connect to the internet with PPPoE as me@isp",
                "Tag internet traffic with VLAN 100",
                "Run IPv6 over the PPPoE connection",
                "Use your provider's DNS servers",
                "Keep these settings only if the router reaches the internet with them; otherwise it goes back to the old ones by itself",
            ),
            change.summary,
        )
        assertTrue(change.summary.none { "pw" in it.split(' ') })
        assertEquals(InternetSettings.checkCommand("wan", ipv6Only = false), change.verify!!.command)
    }

    @Test
    fun pppoe_back_to_dhcp_clears_the_login_and_puts_ipv6_back_on_the_port() {
        assertEquals(
            listOf(
                "set network.wan.proto='dhcp'",
                "set network.wan.device='wan'",
                "delete network.wan.username",
                "delete network.wan.password",
                "delete network.wan.peerdns",
                "delete network.wan.dns",
                "set network.wan6.device='wan'",
            ),
            lines(plan(network(pppoeWan, pppoeWan6), WanInput(WanProto.DHCP))),
        )
    }

    @Test
    fun a_blank_password_keeps_the_stored_one_on_a_pppoe_link() {
        val out = lines(plan(network(pppoeWan, pppoeWan6), WanInput(WanProto.PPPOE, username = "other@isp", password = "", vlan = "100", ownDns = true, dns = "1.1.1.1")))
        // Only what changed: the password, VLAN and DNS stay as they are.
        assertEquals(listOf("set network.wan.username='other@isp'"), out)
        assertEquals(WanProblem.NEED_PASSWORD, problem(plan(network(dhcpWan), WanInput(WanProto.PPPOE, username = "me@isp", password = ""))))
        assertEquals(WanProblem.NEED_USERNAME, problem(plan(network(dhcpWan), WanInput(WanProto.PPPOE, username = " ", password = "pw"))))
    }

    @Test
    fun static_needs_an_address_a_gateway_inside_it_and_dns() {
        val ok = plan(network(dhcpWan), WanInput(WanProto.STATIC, address = "203.0.113.5/24", gateway = "203.0.113.1", ownDns = true, dns = "1.1.1.1, 9.9.9.9"))
        assertEquals(
            listOf(
                "set network.wan.proto='static'",
                "set network.wan.ipaddr='203.0.113.5/24'",
                "set network.wan.gateway='203.0.113.1'",
                "add_list network.wan.dns='1.1.1.1'",
                "add_list network.wan.dns='9.9.9.9'",
            ),
            lines(ok),
        )
        assertTrue("Use the fixed address 203.0.113.5/24 through 203.0.113.1" in (ok as Planned.Ready).change.summary)
        assertEquals(WanProblem.BAD_ADDRESS, problem(plan(network(dhcpWan), WanInput(WanProto.STATIC, address = "203.0.113.5", gateway = "203.0.113.1", ownDns = true, dns = "1.1.1.1"))))
        assertEquals(WanProblem.BAD_ADDRESS, problem(plan(network(dhcpWan), WanInput(WanProto.STATIC, address = "203.0.113.0/24", gateway = "203.0.113.1", ownDns = true, dns = "1.1.1.1"))))
        assertEquals(WanProblem.BAD_GATEWAY, problem(plan(network(dhcpWan), WanInput(WanProto.STATIC, address = "203.0.113.5/24", gateway = "198.51.100.1", ownDns = true, dns = "1.1.1.1"))))
        assertEquals(WanProblem.BAD_GATEWAY, problem(plan(network(dhcpWan), WanInput(WanProto.STATIC, address = "203.0.113.5/24", gateway = "203.0.113.5", ownDns = true, dns = "1.1.1.1"))))
        assertEquals(WanProblem.NEED_DNS, problem(plan(network(dhcpWan), WanInput(WanProto.STATIC, address = "203.0.113.5/24", gateway = "203.0.113.1"))))
        assertEquals(WanProblem.ADDRESS_CLASH, problem(plan(network(dhcpWan), WanInput(WanProto.STATIC, address = "192.168.1.50/24", gateway = "192.168.1.254", ownDns = true, dns = "1.1.1.1"))))
    }

    @Test
    fun static_replaces_an_old_netmask_with_a_prefix() {
        val old = dhcpWan.copy(options = mapOf("device" to "wan", "proto" to "static", "ipaddr" to "198.51.100.9", "netmask" to "255.255.255.0", "gateway" to "198.51.100.1"))
        val out = lines(plan(network(old), WanInput(WanProto.STATIC, address = "203.0.113.5/24", gateway = "203.0.113.1", ownDns = true, dns = "9.9.9.9")))
        assertTrue("delete network.wan.netmask" in out)
        assertTrue("set network.wan.ipaddr='203.0.113.5/24'" in out)
    }

    @Test
    fun own_dns_and_bad_input_are_checked() {
        assertEquals(
            listOf("set network.wan.peerdns='0'", "add_list network.wan.dns='1.1.1.1'", "add_list network.wan.dns='2606:4700:4700::1111'"),
            lines(plan(network(dhcpWan), WanInput(WanProto.DHCP, ownDns = true, dns = "1.1.1.1 2606:4700:4700::1111"))),
        )
        assertEquals(WanProblem.BAD_DNS, problem(plan(network(dhcpWan), WanInput(WanProto.DHCP, ownDns = true, dns = "dns.example"))))
        assertEquals(WanProblem.NEED_DNS, problem(plan(network(dhcpWan), WanInput(WanProto.DHCP, ownDns = true, dns = " "))))
        assertEquals(WanProblem.BAD_VLAN, problem(plan(network(dhcpWan), WanInput(WanProto.DHCP, vlan = "4095"))))
        assertEquals(WanProblem.BAD_VLAN, problem(plan(network(dhcpWan), WanInput(WanProto.DHCP, vlan = "x"))))
        assertEquals(WanProblem.NOT_EDITABLE, problem(InternetSettings.plan(network(dhcpWan), "lan", WanInput(WanProto.DHCP))))
    }

    @Test
    fun nothing_changed_is_an_empty_change() {
        assertTrue((plan(network(dhcpWan), WanInput(WanProto.DHCP)) as Planned.Ready).change.isEmpty())
    }

    @Test
    fun the_check_waits_for_the_link_then_pings() {
        val cmd = InternetSettings.checkCommand("wan", ipv6Only = false)
        assertTrue("ubus call network.interface.wan status" in cmd)
        assertTrue("ping -c 2 -W 3 1.1.1.1" in cmd)
        assertTrue("ping -6 -c 2 -W 3 2606:4700:4700::1111" in InternetSettings.checkCommand("wan", ipv6Only = true))
    }
}
