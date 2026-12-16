package dev.openwrtmanager.app.clients

import dev.openwrtmanager.app.testing.routerClientReadings
import dev.openwrtmanager.app.testing.routerDeviceConfig
import dev.openwrtmanager.app.uci.parseUciConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeOnLanTest {
    @Test
    fun command_is_quoted_and_checked() {
        assertEquals("etherwake -b -i 'br-lan' 'AA:BB:CC:00:00:01'", WakeOnLan.command("aa:bb:cc:00:00:01", "br-lan"))
        assertNull(WakeOnLan.command("aa:bb:cc:00:00:01", "br-lan; reboot"))
        assertNull(WakeOnLan.command("not a mac", "br-lan"))
        assertNull(WakeOnLan.command("aa:bb:cc:00:00:01", "a-name-longer-than-15"))
    }

    @Test
    fun typed_macs_are_read_in_common_forms() {
        assertEquals("AA:BB:CC:00:00:01", WakeOnLan.parseMac(" aa:bb:cc:00:00:01 "))
        assertEquals("AA:BB:CC:00:00:01", WakeOnLan.parseMac("AA-BB-CC-00-00-01"))
        assertEquals("AA:BB:CC:00:00:01", WakeOnLan.parseMac("aabbcc000001"))
        assertEquals("AA:BB:CC:00:00:01", WakeOnLan.parseMac("aabb.cc00.0001"))
        for (bad in listOf("", "aa:bb:cc", "zz:bb:cc:00:00:01", "aa:bb:cc:00:00:01:02", "aa bb cc 00 00 01")) assertNull(bad, WakeOnLan.parseMac(bad))
    }

    @Test
    fun targets_are_known_wired_devices_without_wifi_or_wan() {
        val targets = WakeOnLan.targets(routerClientReadings(), routerDeviceConfig())
        assertEquals(
            listOf(
                // Named first: a lease whose neighbour entry failed goes out on the LAN of its address.
                WakeTarget("C0:47:54:AA:00:01", "Lee", "192.168.1.192", "br-lan"),
                // A lease that never expires, with no neighbour entry.
                WakeTarget("02:00:00:AA:00:0A", "Printer", "192.168.1.160", "br-lan"),
                // Seen on the cable: sent where it was seen.
                WakeTarget("02:00:00:AA:00:0B", null, "192.168.1.170", "br-lan.1"),
                WakeTarget("02:00:00:AA:00:0C", null, "192.168.1.171", "br-lan.1"),
                WakeTarget("58:11:22:AA:00:03", null, "192.168.1.114", "br-lan.1"),
            ),
            targets,
        )
    }

    @Test
    fun reservations_count_even_when_asleep() {
        val config = routerDeviceConfig().let { base ->
            base.copy(
                dhcp = parseUciConfig(
                    "dhcp",
                    """{"values":{"pc":{".type":"host",".name":"pc","name":"Gaming-PC","mac":"02:00:00:aa:00:77","ip":"192.168.1.50"}}}""",
                ),
            )
        }
        val target = WakeOnLan.targets(routerClientReadings(), config).first()
        assertEquals(WakeTarget("02:00:00:AA:00:77", "Gaming-PC", "192.168.1.50", "br-lan"), target)
    }

    @Test
    fun the_lan_device_comes_from_netifd_then_config() {
        assertEquals("br-lan", WakeOnLan.lanDevice(routerDeviceConfig()))
        assertEquals("br-lan", WakeOnLan.lanDevice(routerDeviceConfig().copy(l3Devices = emptyMap())))
    }
}
