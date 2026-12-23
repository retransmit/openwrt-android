package dev.openwrtmanager.app.router

import dev.openwrtmanager.app.admin.DiagResult
import dev.openwrtmanager.app.admin.DiagTool
import dev.openwrtmanager.app.testing.CMD_IFACES
import dev.openwrtmanager.app.testing.Fixtures
import dev.openwrtmanager.app.testing.healthyRouter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetLinkTest {
    private val fake = healthyRouter()
    private val client = RouterClient(fake)

    @Test
    fun router_link_is_the_wan_with_its_gateway() = runTest {
        val link = client.internetLink()!!
        assertEquals("wan", link.iface)
        assertEquals("eth1", link.device)
        assertEquals("100.64.0.1", link.gateway)
        assertTrue(link.up)
        assertFalse(link.throughLan)
    }

    @Test
    fun access_point_goes_out_through_its_home_network() = runTest {
        fake.respond(CMD_IFACES, Fixtures.read("iface_dump_dumb_ap.json"))
        val link = client.internetLink()!!
        assertEquals("lan", link.iface)
        assertEquals("192.168.0.1", link.gateway)
        assertTrue(link.throughLan)
    }

    @Test
    fun no_default_route_and_no_wan_is_no_link() = runTest {
        fake.respond(CMD_IFACES, Fixtures.read("iface_dump_no_wan.json"))
        assertNull(client.internetLink())
    }

    @Test
    fun a_wan_that_is_down_still_shows() = runTest {
        fake.respond(
            CMD_IFACES,
            """{"interface":[
              {"interface":"lan","up":true,"proto":"static","l3_device":"br-lan","route":[]},
              {"interface":"wan","up":false,"proto":"pppoe","device":"wan","route":[]}
            ]}""",
        )
        val link = client.internetLink()!!
        assertEquals("wan", link.iface)
        assertFalse(link.up)
        assertEquals("pppoe", link.proto)
        assertNull(link.gateway)
        assertNull(link.uptimeSeconds)
    }

    @Test
    fun dns_and_ipv6_come_from_the_link_and_its_wan6_sibling() = runTest {
        fake.respond(
            CMD_IFACES,
            """{"interface":[
              {"interface":"wan","up":true,"proto":"pppoe","l3_device":"pppoe-wan","uptime":600,
               "ipv4-address":[{"address":"203.0.113.7","mask":32}],
               "route":[{"target":"0.0.0.0","mask":0,"nexthop":"203.0.113.1"}],
               "dns-server":["203.0.113.53"]},
              {"interface":"wan6","up":true,"proto":"dhcpv6","l3_device":"pppoe-wan",
               "ipv6-address":[{"address":"fe80::1","mask":64},{"address":"2001:db8::7","mask":64}],
               "dns-server":["2001:db8::53","203.0.113.53"]}
            ]}""",
        )
        val link = client.internetLink()!!
        assertEquals("203.0.113.7/32", link.ipv4)
        assertEquals("203.0.113.1", link.gateway)
        assertEquals(listOf("203.0.113.53", "2001:db8::53"), link.dns)
        assertEquals("2001:db8::7", link.ipv6)
        assertEquals(600L, link.uptimeSeconds)
        assertEquals("PPPoE", protoLabel(link.proto))
    }

    @Test
    fun the_delegated_prefix_comes_from_the_wan6_sibling() = runTest {
        fake.respond(
            CMD_IFACES,
            """{"interface":[
              {"interface":"wan","up":true,"proto":"dhcp","l3_device":"eth1",
               "ipv4-address":[{"address":"203.0.113.7","mask":24}],
               "route":[{"target":"0.0.0.0","mask":0,"nexthop":"203.0.113.1"}]},
              {"interface":"wan6","up":true,"proto":"dhcpv6","l3_device":"eth1",
               "ipv6-address":[{"address":"2001:db8::7","mask":128}],
               "ipv6-prefix":[{"address":"2001:db8:42::","mask":56}]}
            ]}""",
        )
        val link = client.internetLink()!!
        assertEquals("2001:db8:42::/56", link.ipv6Prefix)
        assertTrue(link.hasIpv6)
    }

    @Test
    fun a_prefix_alone_still_counts_as_ipv6() = runTest {
        fake.respond(
            CMD_IFACES,
            """{"interface":[
              {"interface":"wan","up":true,"proto":"dhcp","l3_device":"eth1",
               "route":[{"target":"0.0.0.0","mask":0,"nexthop":"203.0.113.1"}],
               "ipv6-prefix":[{"address":"2001:db8:9::","mask":60}]}
            ]}""",
        )
        val link = client.internetLink()!!
        assertNull(link.ipv6)
        assertEquals("2001:db8:9::/60", link.ipv6Prefix)
        assertTrue(link.hasIpv6)
    }

    @Test
    fun an_ipv6_only_link_is_shown_and_tested_over_ipv6() = runTest {
        fake.respond(CMD_IFACES, """{"interface":[
              {"interface":"lan","up":true,"proto":"static","l3_device":"br-lan","route":[],
               "ipv4-address":[{"address":"192.168.1.1","mask":24}]},
              {"interface":"wan","up":false,"proto":"dhcp","l3_device":"eth1","route":[]},
              {"interface":"wan6","up":true,"proto":"dhcpv6","l3_device":"eth1","uptime":900,
               "ipv6-address":[{"address":"2001:db8::7","mask":128}],
               "ipv6-prefix":[{"address":"2001:db8:42::","mask":56}],
               "route":[{"target":"::","mask":0,"nexthop":"fe80::1"}],
               "dns-server":["2001:db8::53"]}
            ]}""")
        val link = client.internetLink()!!
        assertEquals("wan6", link.iface)
        assertEquals("eth1", link.device)
        assertTrue(link.up)
        assertTrue(link.ipv6Only)
        assertNull(link.ipv4)
        // The IPv6 gateway is link-local and cannot be pinged without its interface, so it is not offered.
        assertNull(link.gateway)
        assertEquals("2001:db8::7", link.ipv6)
        assertEquals("2001:db8:42::/56", link.ipv6Prefix)
        assertEquals(900L, link.uptimeSeconds)
        assertEquals(InternetTest.IPV6_TARGET, link.internetTarget)
    }

    @Test
    fun a_dual_stack_link_is_not_ipv6_only() = runTest {
        fake.respond(CMD_IFACES, """{"interface":[
              {"interface":"wan6","up":true,"proto":"dhcpv6","l3_device":"pppoe-wan6",
               "route":[{"target":"::","mask":0,"nexthop":"fe80::1"}]},
              {"interface":"wan","up":true,"proto":"pppoe","l3_device":"pppoe-wan",
               "route":[{"target":"0.0.0.0","mask":0,"nexthop":"203.0.113.1"}]}
            ]}""")
        val link = client.internetLink()!!
        assertEquals("wan", link.iface)
        assertFalse(link.ipv6Only)
        assertEquals(InternetTest.INTERNET_TARGET, link.internetTarget)
    }

    @Test
    fun a_link_without_ipv6_says_so() = runTest {
        val link = client.internetLink()!!
        assertNull(link.ipv6)
        assertNull(link.ipv6Prefix)
        assertFalse(link.hasIpv6)
    }

    private fun ping(target: String, ok: Boolean) = DiagResult(DiagTool.PING, target, ok, "", "")
    private fun lookup(ok: Boolean) = DiagResult(DiagTool.LOOKUP, InternetTest.NAME_TARGET, ok, "", "")

    @Test
    fun all_good_is_working() {
        val check = InternetTest.verdict(ping("192.168.1.1", true), ping("1.1.1.1", true), lookup(true), throughLan = false)
        assertTrue(check.ok)
        assertEquals("The internet works.", check.verdict)
    }

    @Test
    fun ipv6_working_is_said_alongside() {
        val check = InternetTest.verdict(
            ping("192.168.1.1", true), ping("1.1.1.1", true), lookup(true), throughLan = false,
            ipv6 = ping(InternetTest.IPV6_TARGET, true),
        )
        assertTrue(check.ok)
        assertEquals("The internet works, over both IPv4 and IPv6.", check.verdict)
    }

    @Test
    fun ipv6_failing_alone_is_named_but_the_internet_still_works() {
        val check = InternetTest.verdict(
            ping("192.168.1.1", true), ping("1.1.1.1", true), lookup(true), throughLan = false,
            ipv6 = ping(InternetTest.IPV6_TARGET, false),
        )
        assertTrue(check.ok)
        assertEquals("The internet works over IPv4, but IPv6 does not get through.", check.verdict)
        assertFalse(check.ipv6!!.ok)
    }

    @Test
    fun an_ipv4_problem_still_leads_when_ipv6_was_tested() {
        val check = InternetTest.verdict(
            ping("192.168.1.1", true), ping("1.1.1.1", false), lookup(false), throughLan = false,
            ipv6 = ping(InternetTest.IPV6_TARGET, false),
        )
        assertFalse(check.ok)
        assertTrue("modem or your provider" in check.verdict)
    }

    @Test
    fun names_failing_points_at_dns() {
        val check = InternetTest.verdict(ping("192.168.1.1", true), ping("1.1.1.1", true), lookup(false), throughLan = false)
        assertFalse(check.ok)
        assertTrue("DNS" in check.verdict)
    }

    @Test
    fun gateway_up_but_no_internet_points_at_the_provider() {
        val check = InternetTest.verdict(ping("192.168.1.1", true), ping("1.1.1.1", false), lookup(false), throughLan = false)
        assertTrue("modem or your provider" in check.verdict)
    }

    @Test
    fun gateway_down_says_which_one() {
        val router = InternetTest.verdict(ping("192.168.1.1", false), ping("1.1.1.1", false), lookup(false), throughLan = false)
        assertEquals("The router cannot reach its gateway (192.168.1.1). Check the cable and the modem.", router.verdict)
        val ap = InternetTest.verdict(ping("192.168.0.1", false), ping("1.1.1.1", false), lookup(false), throughLan = true)
        assertEquals("The router cannot reach your main router (192.168.0.1). Check the cable or link to it.", ap.verdict)
    }

    @Test
    fun no_gateway_known_still_answers() {
        val check = InternetTest.verdict(null, ping("1.1.1.1", false), lookup(false), throughLan = false)
        assertEquals("The router cannot reach the internet.", check.verdict)
    }
}
