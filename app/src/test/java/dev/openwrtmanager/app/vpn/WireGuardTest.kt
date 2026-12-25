package dev.openwrtmanager.app.vpn

import dev.openwrtmanager.app.clients.Planned
import dev.openwrtmanager.app.uci.UciConfig
import dev.openwrtmanager.app.uci.UciSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardTest {
    private val serverKey = "aGVsbG8gd29ybGQgdGhpcyBpcyBhIHRlc3Qga2V5ISE="
    private val peerPublic = "cGVlciBwdWJsaWMga2V5IGZvciB0ZXN0aW5nIG9ubHk="
    private val peerPrivate = "cGVlciBwcml2YXRlIGtleSBmb3IgdGVzdGluZyBvbmw="

    private fun s(name: String, type: String, o: Map<String, String> = emptyMap(), l: Map<String, List<String>> = emptyMap(), index: Int = 10) =
        UciSection(name, type, false, index, o, l)

    private val network = UciConfig(
        "network",
        listOf(
            s("lan", "interface", mapOf("proto" to "static", "device" to "br-lan"), mapOf("ipaddr" to listOf("192.168.1.1/24")), 1),
            s("wan", "interface", mapOf("proto" to "dhcp", "device" to "eth0"), index = 2),
        ),
    )
    private val firewall = UciConfig(
        "firewall",
        listOf(
            s("cfg01", "zone", mapOf("name" to "lan", "input" to "ACCEPT"), mapOf("network" to listOf("lan")), 1),
            s("cfg02", "zone", mapOf("name" to "wan", "input" to "REJECT", "masq" to "1"), mapOf("network" to listOf("wan", "wan6")), 2),
        ),
    )
    private val used = listOf("192.168.1.0/24", "192.168.0.0/24")

    private fun setup(
        port: String = "51820",
        endpoint: String = "vpn.example.org",
        net: UciConfig = network,
        fw: UciConfig = firewall,
        usedSubnets: List<String> = used,
    ) = WireGuard.setUp(SetupInput(port, endpoint), net, fw, usedSubnets, serverKey)

    private fun ready(planned: Planned<VpnProblem>) = (planned as Planned.Ready).change

    @Test
    fun setup_writes_the_interface_its_own_zone_and_the_port_rule() {
        val change = ready(setup())
        assertEquals(
            listOf(
                "set network.wg0=interface",
                "set network.wg0.proto='wireguard'",
                "set network.wg0.private_key='$serverKey'",
                "set network.wg0.listen_port='51820'",
                "add_list network.wg0.addresses='10.7.0.1/24'",
                "set network.wg0.owm_endpoint='vpn.example.org'",
                "set firewall.vpn=zone",
                "set firewall.vpn.name='vpn'",
                "add_list firewall.vpn.network='wg0'",
                "set firewall.vpn.input='ACCEPT'",
                "set firewall.vpn.output='ACCEPT'",
                "set firewall.vpn.forward='REJECT'",
                "set firewall.vpn_lan=forwarding",
                "set firewall.vpn_lan.src='vpn'",
                "set firewall.vpn_lan.dest='lan'",
                "set firewall.vpn_wan=forwarding",
                "set firewall.vpn_wan.src='vpn'",
                "set firewall.vpn_wan.dest='wan'",
                "set firewall.owm_wg_in=rule",
                "set firewall.owm_wg_in.name='Allow-WireGuard'",
                "set firewall.owm_wg_in.src='wan'",
                "set firewall.owm_wg_in.proto='udp'",
                "set firewall.owm_wg_in.dest_port='51820'",
                "set firewall.owm_wg_in.target='ACCEPT'",
            ),
            change.batch.script().lines(),
        )
        assertTrue(change.mayDropConnection)
        assertEquals(emptyList<String>(), change.checkInterfaces)
    }

    @Test
    fun setup_summary_is_plain_and_never_shows_the_key() {
        val change = ready(setup())
        assertTrue(change.summary.none { serverKey in it })
        assertEquals(
            listOf(
                "Set up a WireGuard VPN on UDP port 51820",
                "Give VPN devices their own address range, 10.7.0.0/24",
                "VPN devices can reach your home network and the internet",
                "Open UDP port 51820 to the internet",
            ),
            change.summary,
        )
    }

    @Test
    fun setup_picks_the_next_free_range() {
        val change = ready(setup(usedSubnets = used + "10.7.0.0/24" + "10.8.0.0/16"))
        assertTrue("add_list network.wg0.addresses='10.9.0.1/24'" in change.batch.script().lines())
    }

    @Test
    fun setup_refuses_bad_input() {
        assertEquals(VpnProblem.BAD_PORT, (setup(port = "0") as Planned.Problem).problem)
        assertEquals(VpnProblem.BAD_PORT, (setup(port = "70000") as Planned.Problem).problem)
        assertEquals(VpnProblem.BAD_PORT, (setup(port = "51820-51821") as Planned.Problem).problem)
        assertEquals(VpnProblem.BAD_ENDPOINT, (setup(endpoint = "not a host!") as Planned.Problem).problem)
        assertEquals(VpnProblem.BAD_ENDPOINT, (setup(endpoint = "") as Planned.Problem).problem)
        val noWan = UciConfig("firewall", firewall.sections.take(1))
        assertEquals(VpnProblem.NO_WAN_ZONE, (setup(fw = noWan) as Planned.Problem).problem)
    }

    @Test
    fun setup_refuses_a_port_already_in_use() {
        val forward = s("fwd", "redirect", mapOf("name" to "Game", "src" to "wan", "src_dport" to "51000-52000", "proto" to "udp", "target" to "DNAT"), index = 3)
        val withForward = UciConfig("firewall", firewall.sections + forward)
        assertEquals(VpnProblem.PORT_IN_USE, (setup(fw = withForward) as Planned.Problem).problem)
        // TCP only does not clash with a UDP server.
        val tcp = UciConfig("firewall", firewall.sections + forward.copy(options = forward.options + ("proto" to "tcp")))
        assertTrue(setup(fw = tcp) is Planned.Ready)
    }

    @Test
    fun setup_is_refused_when_a_server_exists() {
        val withServer = UciConfig("network", network.sections + s("wg0", "interface", mapOf("proto" to "wireguard"), index = 3))
        assertEquals(VpnProblem.ALREADY_SET_UP, (setup(net = withServer) as Planned.Problem).problem)
    }

    @Test
    fun setup_refuses_a_key_that_is_not_a_key() {
        val planned = WireGuard.setUp(SetupInput("51820", "1.2.3.4"), network, firewall, used, "nope")
        assertEquals(VpnProblem.BAD_KEY, (planned as Planned.Problem).problem)
    }

    @Test
    fun the_suggested_address_drops_the_prefix_length() {
        // The router reports its internet address with the network size, as 192.168.0.210/24.
        assertEquals("192.168.0.210", WireGuard.suggestedEndpoint(null, "192.168.0.210/24"))
        assertEquals(EndpointKind.PRIVATE, WireGuard.endpointKind(WireGuard.suggestedEndpoint(null, "192.168.0.210/24")))
        assertEquals("vpn.example.org", WireGuard.suggestedEndpoint("vpn.example.org", "192.168.0.210/24"))
        assertEquals("", WireGuard.suggestedEndpoint(null, null))
    }

    @Test
    fun endpoints_are_classified() {
        assertEquals(EndpointKind.PRIVATE, WireGuard.endpointKind("192.168.0.210"))
        assertEquals(EndpointKind.PRIVATE, WireGuard.endpointKind("10.1.2.3"))
        assertEquals(EndpointKind.PRIVATE, WireGuard.endpointKind("172.20.0.9"))
        assertEquals(EndpointKind.SHARED, WireGuard.endpointKind("100.72.1.1"))
        assertEquals(EndpointKind.PUBLIC, WireGuard.endpointKind("203.0.113.5"))
        assertEquals(EndpointKind.PUBLIC, WireGuard.endpointKind("172.32.0.1"))
        assertEquals(EndpointKind.NAME, WireGuard.endpointKind("home.example.org"))
        assertEquals(EndpointKind.PRIVATE, WireGuard.endpointKind("fd00::1"))
        assertEquals(EndpointKind.PRIVATE, WireGuard.endpointKind("fe80::1"))
        assertEquals(EndpointKind.PUBLIC, WireGuard.endpointKind("2001:db8::1"))
        assertEquals(EndpointKind.INVALID, WireGuard.endpointKind("bad host"))
        assertEquals(EndpointKind.INVALID, WireGuard.endpointKind("-bad.example"))
        assertEquals(EndpointKind.INVALID, WireGuard.endpointKind("1.2.3.4:51820"))
    }

    private fun serverWith(vararg peers: UciSection): VpnServer {
        val net = UciConfig(
            "network",
            network.sections + s("wg0", "interface", mapOf("proto" to "wireguard", "listen_port" to "51820", "owm_endpoint" to "vpn.example.org"), mapOf("addresses" to listOf("10.7.0.1/24")), 3) + peers,
        )
        val fw = UciConfig(
            "firewall",
            firewall.sections + s("vpn", "zone", mapOf("name" to "vpn"), mapOf("network" to listOf("wg0")), 3),
        )
        return WireGuard.serverOf(net, fw)!!
    }

    private fun peer(name: String, desc: String, address: String, index: Int) =
        s(name, "wireguard_wg0", mapOf("description" to desc, "public_key" to peerPublic), mapOf("allowed_ips" to listOf(address)), index)

    @Test
    fun the_server_is_read_with_its_devices() {
        val server = serverWith(peer("p1", "Phone", "10.7.0.2/32", 4), peer("p2", "Laptop", "10.7.0.3/32", 5))
        assertEquals("wg0", server.iface)
        assertEquals(51820, server.port)
        assertEquals("10.7.0.1/24", server.address)
        assertEquals("vpn.example.org", server.endpoint)
        assertEquals("vpn", server.zone)
        assertEquals(listOf("Phone", "Laptop"), server.peers.map { it.name })
        assertEquals(listOf("10.7.0.2", "10.7.0.3"), server.peers.map { it.address })
    }

    @Test
    fun no_server_reads_as_null() {
        assertNull(WireGuard.serverOf(network, firewall))
    }

    @Test
    fun a_device_gets_the_next_free_address() {
        val server = serverWith(peer("p1", "Phone", "10.7.0.2/32", 4), peer("p2", "Laptop", "10.7.0.4/32", 5))
        val planned = WireGuard.addPeer(server, "Tablet", peerPublic) as PeerPlan.Ready
        assertEquals("10.7.0.3", planned.address)
        assertEquals(
            listOf(
                "set network.owm_wgpeer_1=wireguard_wg0",
                "set network.owm_wgpeer_1.description='Tablet'",
                "set network.owm_wgpeer_1.public_key='$peerPublic'",
                "add_list network.owm_wgpeer_1.allowed_ips='10.7.0.3/32'",
            ),
            planned.change.batch.script().lines(),
        )
        assertEquals(listOf("Add Tablet to the VPN at 10.7.0.3"), planned.change.summary)
        assertEquals("ifup wg0", planned.change.afterReload)
    }

    @Test
    fun a_device_needs_a_name_and_a_key() {
        val server = serverWith()
        assertEquals(VpnProblem.BAD_NAME, (WireGuard.addPeer(server, " ", peerPublic) as PeerPlan.Problem).problem)
        assertEquals(VpnProblem.BAD_NAME, (WireGuard.addPeer(server, "a\nb", peerPublic) as PeerPlan.Problem).problem)
        assertEquals(VpnProblem.BAD_KEY, (WireGuard.addPeer(server, "Phone", "short") as PeerPlan.Problem).problem)
    }

    @Test
    fun a_full_range_refuses_more_devices() {
        val peers = (2..254).map { peer("p$it", "D$it", "10.7.0.$it/32", it) }.toTypedArray()
        val server = serverWith(*peers)
        assertEquals(VpnProblem.RANGE_FULL, (WireGuard.addPeer(server, "One more", peerPublic) as PeerPlan.Problem).problem)
    }

    @Test
    fun client_config_for_all_traffic() {
        val server = serverWith()
        val text = WireGuard.clientConfig(server, "c2VydmVyIHB1YmxpYyBrZXkgZm9yIHRlc3Rpbmcgb2s=", peerPrivate, "10.7.0.2", TunnelMode.ALL_TRAFFIC, listOf("192.168.1.0/24"))
        assertEquals(
            """
            [Interface]
            PrivateKey = $peerPrivate
            Address = 10.7.0.2/32
            DNS = 10.7.0.1

            [Peer]
            PublicKey = c2VydmVyIHB1YmxpYyBrZXkgZm9yIHRlc3Rpbmcgb2s=
            Endpoint = vpn.example.org:51820
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
            """.trimIndent() + "\n",
            text,
        )
    }

    @Test
    fun client_config_for_home_only_and_an_ipv6_address() {
        val server = serverWith().copy(endpoint = "2001:db8::1")
        val text = WireGuard.clientConfig(server, peerPublic, peerPrivate, "10.7.0.2", TunnelMode.HOME_ONLY, listOf("192.168.1.0/24", "192.168.20.0/24"))
        assertTrue("Endpoint = [2001:db8::1]:51820" in text)
        assertTrue("AllowedIPs = 10.7.0.0/24, 192.168.1.0/24, 192.168.20.0/24" in text)
    }

    @Test
    fun home_ranges_come_from_the_lan_zone() {
        val net = UciConfig(
            "network",
            network.sections + s("office", "interface", mapOf("proto" to "static", "ipaddr" to "192.168.20.1", "netmask" to "255.255.255.0"), index = 4) +
                s("guest", "interface", mapOf("proto" to "static", "ipaddr" to "192.168.30.1", "netmask" to "255.255.255.0"), index = 5),
        )
        val fw = UciConfig("firewall", listOf(firewall.sections[0].copy(lists = mapOf("network" to listOf("lan", "office")))) + firewall.sections.drop(1))
        assertEquals(listOf("192.168.1.0/24", "192.168.20.0/24"), WireGuard.homeSubnets(net, fw))
    }

    @Test
    fun removing_a_device_deletes_its_section() {
        val server = serverWith(peer("p1", "Phone", "10.7.0.2/32", 4))
        val change = WireGuard.removePeer(server, server.peers[0])
        assertEquals(listOf("delete network.p1"), change.batch.script().lines())
        assertEquals(listOf("Remove Phone from the VPN"), change.summary)
        // Without a restart the live interface keeps the removed key and the device could still connect.
        assertEquals("ifup wg0", change.afterReload)
    }

    @Test
    fun removing_the_vpn_deletes_everything_it_made() {
        val net = UciConfig(
            "network",
            network.sections + s("wg0", "interface", mapOf("proto" to "wireguard", "listen_port" to "51820"), mapOf("addresses" to listOf("10.7.0.1/24")), 3) +
                peer("p1", "Phone", "10.7.0.2/32", 4) + peer("p2", "Laptop", "10.7.0.3/32", 5),
        )
        val fw = UciConfig(
            "firewall",
            firewall.sections + listOf(
                s("vpn", "zone", mapOf("name" to "vpn"), mapOf("network" to listOf("wg0")), 3),
                s("vpn_lan", "forwarding", mapOf("src" to "vpn", "dest" to "lan"), index = 4),
                s("vpn_wan", "forwarding", mapOf("src" to "vpn", "dest" to "wan"), index = 5),
                s("owm_wg_in", "rule", mapOf("name" to "Allow-WireGuard", "src" to "wan", "proto" to "udp", "dest_port" to "51820", "target" to "ACCEPT"), index = 6),
                s("other", "rule", mapOf("name" to "Allow-Ping", "src" to "wan", "proto" to "icmp", "target" to "ACCEPT"), index = 7),
            ),
        )
        val server = WireGuard.serverOf(net, fw)!!
        val change = WireGuard.removeServer(server, net, fw)
        assertEquals(
            listOf(
                "delete network.p2",
                "delete network.p1",
                "delete network.wg0",
                "delete firewall.owm_wg_in",
                "delete firewall.vpn_wan",
                "delete firewall.vpn_lan",
                "delete firewall.vpn",
            ),
            change.batch.script().lines(),
        )
        assertTrue(change.restartFirewall)
    }

    @Test
    fun changing_the_address_only_touches_the_stored_endpoint() {
        val server = serverWith()
        val change = (WireGuard.setEndpoint(server, "home.example.net") as Planned.Ready).change
        assertEquals(listOf("set network.wg0.owm_endpoint='home.example.net'"), change.batch.script().lines())
        assertEquals(VpnProblem.BAD_ENDPOINT, (WireGuard.setEndpoint(server, "no way") as Planned.Problem).problem)
    }

    @Test
    fun the_range_is_the_network_the_router_address_sits_in() {
        assertEquals("10.7.0.0/24", WireGuard.rangeOf("10.7.0.1/24"))
        assertEquals("10.7.0.0/25", WireGuard.rangeOf("10.7.0.1/25"))
        assertNull(WireGuard.rangeOf("fd00::1/64"))
    }

    @Test
    fun a_fresh_install_is_not_loaded_until_netifd_restarts() {
        // From a real snapshot router just after installing wireguard-tools.
        val before = "{\n\t\"dhcp\": {\n\t\t\"validate\": {}\n\t},\n\t\"static\": {\n\t\t\"validate\": {}\n\t}\n}"
        assertFalse(WireGuard.handlerLoaded(before))
        assertTrue(WireGuard.handlerLoaded(before.replace("\"static\"", "\"wireguard\"")))
    }

    @Test
    fun key_pairs_and_status_are_parsed() {
        assertEquals(KeyPair(peerPrivate, peerPublic), WireGuard.parseKeyPair("$peerPrivate\n$peerPublic\n"))
        assertNull(WireGuard.parseKeyPair("wg: not found\n"))
        assertNull(WireGuard.parseKeyPair("$peerPrivate\n"))

        val status = WireGuard.parseStatus("1766700000\n$peerPublic\t(none)\t198.51.100.7:40000\t10.7.0.2/32\t1766699940\t1024\t2048\toff\n")
        assertEquals(1766700000L, status.now)
        assertEquals(PeerStatus(lastHandshake = 1766699940L, received = 1024, sent = 2048), status.peers[peerPublic])

        val never = WireGuard.parseStatus("1766700000\n$peerPublic\t(none)\t(none)\t10.7.0.2/32\t0\t0\t0\toff\n")
        assertNull(never.peers[peerPublic]!!.lastHandshake)
        assertFalse(WireGuard.parseStatus("").peers.isNotEmpty())
    }
}
