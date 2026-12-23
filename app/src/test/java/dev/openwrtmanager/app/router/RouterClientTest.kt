package dev.openwrtmanager.app.router

import dev.openwrtmanager.app.domain.Band
import dev.openwrtmanager.app.domain.Counters
import dev.openwrtmanager.app.testing.CMD_BOARD
import dev.openwrtmanager.app.testing.CMD_IFACES
import dev.openwrtmanager.app.testing.CMD_LEASES
import dev.openwrtmanager.app.testing.FakeSshExecutor
import dev.openwrtmanager.app.testing.Fixtures
import dev.openwrtmanager.app.testing.healthyRouter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouterClientTest {
    private val fake = healthyRouter()
    private val client = RouterClient(fake)

    @Test
    fun systemInfo_maps_fields() = runTest {
        val i = client.systemInfo()
        assertEquals("Home-Router", i.hostname)
        assertEquals("GL.iNet GL-MT6000", i.model)
        assertEquals("OpenWrt 24.10.2 r28739", i.firmware)
        assertEquals(93784L, i.uptimeSeconds)
        assertEquals(0.08, i.load1, 0.001)
        assertEquals(1016201216L, i.memTotalBytes)
        assertEquals(812310528L, i.memAvailableBytes)
    }

    @Test
    fun systemInfo_falls_back_when_available_memory_missing() = runTest {
        fake.respond("ubus call system info", """{"uptime":5,"load":[0,0,0],"memory":{"total":1000,"free":300,"buffered":50}}""")
        assertEquals(350L, client.systemInfo().memAvailableBytes)
    }

    @Test
    fun flash_comes_from_root_in_system_info() = runTest {
        fake.respond("ubus call system info", """{"uptime":5,"load":[0,0,0],"memory":{"total":1000,"free":300,"buffered":50},"root":{"total":8000,"free":6000,"used":2000,"avail":6000}}""")
        val info = client.systemInfo()
        assertEquals(8000L * 1024, info.flashTotalBytes)
        assertEquals(2000L * 1024, info.flashUsedBytes)
    }

    @Test
    fun flash_is_null_when_root_is_missing() = runTest {
        fake.respond("ubus call system info", """{"uptime":5,"load":[0,0,0],"memory":{"total":1000,"free":300,"buffered":50}}""")
        val info = client.systemInfo()
        assertNull(info.flashTotalBytes)
        assertNull(dev.openwrtmanager.app.ui.common.flashUsedPercent(info.flashTotalBytes, info.flashUsedBytes))
    }

    @Test
    fun uplink_is_default_route_device() = runTest {
        assertEquals("eth1", client.uplinkDevice())
    }

    @Test
    fun uplink_null_without_default_route() = runTest {
        fake.respond(CMD_IFACES, Fixtures.read("iface_dump_no_wan.json"))
        assertNull(client.uplinkDevice())
    }

    @Test
    fun interfaces_read_status_and_skip_loopback() = runTest {
        fake.respond(
            CMD_IFACES,
            """{"interface":[
                {"interface":"loopback","up":true,"proto":"static","l3_device":"lo","device":"lo","uptime":100,"ipv4-address":[{"address":"127.0.0.1","mask":8}]},
                {"interface":"lan","up":true,"proto":"static","l3_device":"br-lan.1","device":"br-lan.1","uptime":7200,"ipv4-address":[{"address":"192.168.1.1","mask":24}]},
                {"interface":"wan6","up":false,"proto":"dhcpv6","device":"wan"}
            ]}""",
        )
        fake.respond("""ubus call network.device status '{"name":"br-lan.1"}'""", """{"statistics":{"rx_bytes":10,"tx_bytes":20}}""")
        assertEquals(
            listOf(
                InterfaceStatus("lan", true, "static", "192.168.1.1/24", 7200, 10, 20),
                InterfaceStatus("wan6", false, "dhcpv6", null, null, null, null),
            ),
            client.interfaces(),
        )
    }

    @Test
    fun counters_quotes_device_name() = runTest {
        assertEquals(Counters(9876543210, 1234567890), client.counters("eth1"))
        assertTrue(fake.commands.last().endsWith("""'{"name":"eth1"}'"""))
    }

    @Test
    fun counters_escapes_hostile_device_name() = runTest {
        runCatching { client.counters("x'; reboot; '") }
        val sent = fake.commands.last()
        assertEquals("""ubus call network.device status '{"name":"x'\''; reboot; '\''"}'""", sent)
    }

    @Test
    fun wifi_lists_only_ap_ifaces() = runTest {
        val n = client.wifiNetworks()
        assertEquals(listOf("Home", "Joe's \"IoT\" 📶", "Home", "Guest"), n.map { it.ssid })
        assertEquals(listOf(Band.GHZ_2_4, Band.GHZ_2_4, Band.GHZ_5, Band.GHZ_5), n.map { it.band })
        assertEquals(2, n[0].clientCount)
        assertEquals(0, n[1].clientCount)
        assertTrue(n[0].up)
        assertFalse(n[3].up)
        assertNull(n[3].ifname)
        assertEquals("none", n[3].encryption)
    }

    @Test
    fun leaseCount_skips_expired() = runTest {
        fake.respond(
            CMD_LEASES,
            "1000\n900 aa:bb:cc:00:00:01 192.168.1.10 old *\n" +
                "2000 aa:bb:cc:00:00:02 192.168.1.11 phone 01:aa\n" +
                "0 aa:bb:cc:00:00:03 192.168.1.12 static *\n",
        )
        assertEquals(2, client.leaseCount())
    }

    @Test
    fun leaseCount_null_when_no_file() = runTest {
        fake.respond(CMD_LEASES, "", exitCode = 1)
        assertNull(client.leaseCount())
    }

    @Test(expected = RouterError.NotOpenWrt::class)
    fun ubus_missing() = runTest {
        RouterClient(FakeSshExecutor()).systemInfo()
    }

    @Test(expected = RouterError.BadResponse::class)
    fun garbage_json() = runTest {
        fake.respond(CMD_BOARD, "<html>")
        client.systemInfo()
    }

    @Test(expected = RouterError.CommandFailed::class)
    fun other_failure_is_command_failed() = runTest {
        fake.respond(CMD_BOARD, "", exitCode = 4, stderr = "Command failed: Permission denied")
        client.systemInfo()
    }

    @Test
    fun an_ipv6_only_link_is_the_uplink() = runTest {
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
        assertEquals("eth1", client.uplinkDevice())
    }

    @Test
    fun the_ipv4_default_route_still_wins_when_both_exist() = runTest {
        fake.respond(CMD_IFACES, """{"interface":[
              {"interface":"wan6","up":true,"proto":"dhcpv6","l3_device":"pppoe-wan6",
               "route":[{"target":"::","mask":0,"nexthop":"fe80::1"}]},
              {"interface":"wan","up":true,"proto":"pppoe","l3_device":"pppoe-wan",
               "route":[{"target":"0.0.0.0","mask":0,"nexthop":"203.0.113.1"}]}
            ]}""")
        assertEquals("pppoe-wan", client.uplinkDevice())
    }

    @Test
    fun uplink_ignores_a_default_route_on_a_network_wifi_clients_join() = runTest {
        // A plain access point reaches the internet through its LAN. That is not an internet link to graph.
        fake.respond(CMD_IFACES, Fixtures.read("iface_dump_dumb_ap.json"))
        assertNull(client.uplinkDevice())
    }

    @Test
    fun leases_use_the_router_clock_not_the_phone_clock() = runTest {
        // A router without time sync sits near 1970; the phone's clock would call every lease expired.
        fake.respond(CMD_LEASES, "50\n43250 aa:bb:cc:00:00:01 192.168.1.10 phone *\n40 aa:bb:cc:00:00:02 192.168.1.11 old *\n")
        assertEquals(1, client.leaseCount())
    }

    @Test
    fun leaseCount_null_when_router_time_is_unreadable() = runTest {
        fake.respond(CMD_LEASES, "sh: date: not found\n")
        assertNull(client.leaseCount())
    }

    @Test
    fun home_reading_is_one_command_with_the_same_answers_as_the_separate_reads() = runTest {
        fake.respond(CMD_LEASES, "1000\n0 aa:bb:cc:dd:ee:01 192.168.1.2 a *\n0 aa:bb:cc:dd:ee:02 192.168.1.3 b *\n")
        val reading = client.homeReading()
        assertEquals(1, fake.events.count { it == RouterClient.HOME_BATCH })
        assertEquals(client.systemInfo(), reading.system)
        assertEquals(client.wifiNetworks(), reading.wifi)
        assertEquals(client.leaseCount(), reading.leases)
        assertTrue(reading.uplinkRead)
        assertEquals(client.uplinkDevice(), reading.uplink)
        assertTrue("the client list was read", reading.wifi!!.sumOf { it.clientCount } > 0)
    }

    @Test
    fun one_failed_source_does_not_blank_the_others() = runTest {
        fake.respond("ubus call network.wireless status", "", exitCode = 4, stderr = "Command failed")
        fake.respond(CMD_IFACES, "<garbage>")
        val reading = client.homeReading()
        assertEquals("Home-Router", reading.system?.hostname)
        assertNull(reading.wifi)
        assertFalse("a bad dump is not \"no uplink\"", reading.uplinkRead)
        assertNull(reading.uplink)
    }

    @Test
    fun a_router_without_ubus_reads_as_nothing() = runTest {
        val reading = RouterClient(FakeSshExecutor()).homeReading()
        assertNull(reading.system)
        assertNull(reading.wifi)
        assertNull(reading.leases)
        assertFalse(reading.uplinkRead)
    }

    @Test
    fun batch_sections_are_split_and_a_cut_short_one_is_dropped() {
        val output = "@@owm board\n{\"a\":1}\n@@owm-rc 0\n@@owm info\n\n@@owm-rc 4\n@@owm clients phy0-ap0\n{\"clients\":{}}\n"
        val sections = parseBatch(output)
        assertEquals(BatchSection("{\"a\":1}\n", 0), sections["board"])
        assertEquals(4, sections["info"]?.exitCode)
        assertNull("no end line", sections["clients phy0-ap0"])
    }

    @Test
    fun batch_parsing_survives_crlf_stray_lines_and_bad_end_lines() {
        val output = "stray banner\r\n@@owm board\r\n{}\r\n@@owm-rc 0\r\n@@owm info\r\n{}\r\n@@owm-rc x\r\n@@owm leases\r\n1\r\n\r\n@@owm-rc 1\r\n"
        val sections = parseBatch(output)
        assertEquals(BatchSection("{}\n", 0), sections["board"])
        assertNull("an end line without a number closes nothing", sections["info"])
        assertEquals(1, sections["leases"]?.exitCode)
        assertEquals(setOf("board", "leases"), sections.keys)
    }

    @Test
    fun a_shell_that_printed_nothing_did_not_answer() = runTest {
        fake.handler = { if (it == RouterClient.HOME_BATCH) dev.openwrtmanager.app.ssh.ExecResult(126, "", "sh: denied") else null }
        val reading = client.homeReading()
        assertFalse(reading.answered)
        assertNull(reading.system)
    }

    @Test
    fun the_batch_script_reads_only() {
        val script = RouterClient.HOME_BATCH
        // uci only ever shows; anything else (set, delete, commit) would change the router.
        assertTrue(Regex("""uci (?!-q show )""").findAll(script).none())
        for (word in listOf("set ", "commit", "reboot", "rm ", ">")) {
            val unsafe = if (word == ">") Regex(">[^&]").containsMatchIn(script.replace("2>/dev/null", "")) else word in script
            assertFalse("'$word' in the batch", unsafe)
        }
    }

    private val neigh = "ip -4 neigh show"
    private val zones = "uci -q show firewall | grep -E '=zone$|\\.network='"

    @Test
    fun online_counts_wifi_and_wired_like_the_clients_tab() = runTest {
        fake.respond(
            neigh,
            """
            192.168.1.20 dev br-lan lladdr 11:22:33:00:00:20 REACHABLE
            192.168.1.21 dev br-lan lladdr 11:22:33:00:00:21 ref 1 used 0/0/0 probes 1 STALE
            192.168.1.30 dev br-lan lladdr AA:BB:CC:00:00:01 REACHABLE
            192.168.1.40 dev br-lan lladdr 11:22:33:00:00:40 FAILED
            203.0.113.1 dev eth1 lladdr 11:22:33:00:00:99 REACHABLE
            """.trimIndent(),
        )
        fake.respond(
            zones,
            """
            firewall.cfg02dc81=zone
            firewall.cfg02dc81.network='lan'
            firewall.cfg03dc81=zone
            firewall.cfg03dc81.network='wan' 'wan6'
            """.trimIndent(),
        )
        // Two Wi-Fi clients, one of them also in the neighbour table; two wired; the ISP's gateway on eth1 left out.
        assertEquals(4, client.homeReading().online)
    }

    @Test
    fun online_is_unknown_without_the_neighbour_table() = runTest {
        fake.respond(zones, "firewall.wan=zone\nfirewall.wan.network='wan wan6'")
        assertNull(client.homeReading().online)
    }

    @Test
    fun a_firewall_with_no_zone_networks_still_counts() = runTest {
        fake.respond(neigh, "192.168.1.20 dev br-lan lladdr 11:22:33:00:00:20 REACHABLE")
        fake.respond(zones, "", exitCode = 1)
        assertEquals(3, client.homeReading().online)
    }

    @Test
    fun wan_zone_networks_come_from_zone_sections_only() {
        val show = """
            firewall.lan=zone
            firewall.lan.network='lan'
            firewall.cfg03dc81=zone
            firewall.cfg03dc81.network='wan wan6'
            firewall.vpn=zone
            firewall.vpn.network='tailscale'
            firewall.other=forwarding
            firewall.other.network='wan' 'guest'
        """.trimIndent()
        assertEquals(setOf("wan", "wan6"), wanZoneNetworksFromShow(show))
    }
}
