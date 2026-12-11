package dev.openwrtmanager.app.vlan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UplinkDetectTest {
    private val ports = listOf("lan1", "lan2", "lan3", "lan4", "wan")

    /** Read from a real access point (MACs anonymised): the gateway was learned on port 5, wan. */
    private fun output(neighbour: String = "192.168.0.1 dev br-lan lladdr 8c:83:94:00:00:01 REACHABLE", gatewayPort: String = "05 00") = """
        |$neighbour
        |OWM_PORTS
        |lan1 0x1
        |lan2 0x2
        |lan3 0x3
        |lan4 0x4
        |phy0-ap0 0x6
        |phy1-ap0 0x7
        |wan 0x5
        |OWM_FDB
        |74 d8 3e 00 00 02 05 00 08 55 00 00 00 00 00 00
        |12 7c 69 00 00 03 06 00 0e 00 00 00 00 00 00 00
        |8c 83 94 00 00 01 $gatewayPort 00 00 00 00 00 00 00 00
        |7e 3a e3 00 00 04 07 01 00 00 00 00 00 00 00 00
        |7e 3a e3 00 00 05 06 01 00 00 00 00 00 00 00 00
        |""".trimMargin()

    @Test
    fun the_port_that_learned_the_gateway_is_the_uplink() {
        assertEquals("wan", UplinkDetect.parse(output(), ports))
        assertEquals("lan2", UplinkDetect.parse(output(gatewayPort = "02 00"), ports))
    }

    @Test
    fun busybox_neighbour_lines_work_too() {
        val busybox = "192.168.0.1 dev br-lan.1 lladdr 8C:83:94:00:00:01 ref 1 used 0/0/0 probes 1 REACHABLE"
        assertEquals("wan", UplinkDetect.parse(output(neighbour = busybox), ports))
    }

    @Test
    fun nothing_is_guessed() {
        assertNull("no default route", UplinkDetect.parse(output(neighbour = ""), ports))
        assertNull("gateway not answering", UplinkDetect.parse(output(neighbour = "192.168.0.1 dev br-lan FAILED"), ports))
        assertNull("learned on Wi-Fi, not a cable port", UplinkDetect.parse(output(gatewayPort = "06 00"), ports))
        assertNull("own address", UplinkDetect.parse(output(gatewayPort = "05 01"), ports))
        assertNull("no hexdump", UplinkDetect.parse(output().substringBefore("OWM_FDB") + "OWM_FDB\n", ports))
        assertNull(UplinkDetect.parse("", ports))
    }

    @Test
    fun the_command_only_reads_and_checks_the_bridge_name() {
        val command = UplinkDetect.command("br-lan")
        assertTrue("/sys/class/net/br-lan/brforward" in command)
        assertTrue("uci" !in command)
        assertThrows(IllegalArgumentException::class.java) { UplinkDetect.command("br-lan; reboot") }
    }
}
