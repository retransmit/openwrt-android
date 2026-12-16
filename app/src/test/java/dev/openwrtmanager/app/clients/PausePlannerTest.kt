package dev.openwrtmanager.app.clients

import dev.openwrtmanager.app.testing.Fixtures
import dev.openwrtmanager.app.uci.UciConfig
import dev.openwrtmanager.app.uci.UciSection
import dev.openwrtmanager.app.uci.parseUciConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

class PausePlannerTest {
    private val firewall = parseUciConfig("firewall", Fixtures.read("uci_firewall.json"))
    private val now = LocalDateTime.of(2026, 12, 17, 21, 10, 5)

    private fun pauseRule(mac: String, end: String, index: Int = 90) = UciSection(
        PausePlanner.section(mac), "rule", false, index,
        mapOf("name" to "owm-pause-x", "src" to "*", "dest" to "wan", "src_mac" to mac, "target" to "REJECT", "stop_date" to end),
        emptyMap(),
    )

    private fun with(vararg rules: UciSection) = UciConfig("firewall", firewall.sections + rules)

    @Test
    fun a_pause_is_one_rule_towards_wan_that_ends_by_itself() {
        val change = PausePlanner.pause(firewall, "aa:bb:cc:dd:ee:ff", "Tablet", now, PauseLength.Minutes(60))
        assertEquals(
            listOf(
                "set firewall.owm_pause_aabbccddeeff=rule",
                "set firewall.owm_pause_aabbccddeeff.name='owm-pause-aa:bb:cc:dd:ee:ff'",
                "set firewall.owm_pause_aabbccddeeff.src='*'",
                "set firewall.owm_pause_aabbccddeeff.dest='wan'",
                "set firewall.owm_pause_aabbccddeeff.src_mac='AA:BB:CC:DD:EE:FF'",
                "set firewall.owm_pause_aabbccddeeff.proto='all'",
                "set firewall.owm_pause_aabbccddeeff.target='REJECT'",
                // One option with date and time: fw4 renders it as a single `meta time <=` match.
                "set firewall.owm_pause_aabbccddeeff.stop_date='2026-12-17T22:10:05'",
            ),
            change.batch.script().lines(),
        )
        assertTrue(change.summary.first().endsWith("until 22:10"))
        assertTrue(change.mayDropConnection)
        assertEquals(PausePlanner.dropConnectionsCommand("AA:BB:CC:DD:EE:FF"), change.afterReload)
    }

    @Test
    fun until_a_time_means_the_next_time_the_clock_reads_it() {
        assertEquals(LocalDateTime.of(2026, 12, 18, 7, 0), PausePlanner.end(now, PauseLength.Until(LocalTime.of(7, 0))))
        val early = LocalDateTime.of(2026, 12, 17, 5, 30)
        assertEquals(LocalDateTime.of(2026, 12, 17, 7, 0), PausePlanner.end(early, PauseLength.Until(LocalTime.of(7, 0))))
        assertEquals("07:00 tomorrow", PausePlanner.describe(now, LocalDateTime.of(2026, 12, 18, 7, 0)))
        // Across midnight by minutes too.
        assertEquals(LocalDateTime.of(2026, 12, 18, 1, 10, 5), PausePlanner.end(now, PauseLength.Minutes(240)))
    }

    @Test
    fun pausing_again_replaces_the_old_pause_and_tidies_ended_ones() {
        val config = with(
            pauseRule("AA:BB:CC:DD:EE:FF", "2026-12-17T21:30:00", 90),
            pauseRule("11:22:33:44:55:66", "2026-12-17T20:00:00", 91),
            pauseRule("22:33:44:55:66:77", "2026-12-17T23:00:00", 92),
        )
        val lines = PausePlanner.pause(config, "aa:bb:cc:dd:ee:ff", "Tablet", now, PauseLength.Minutes(30)).batch.script().lines()
        assertTrue("delete firewall.owm_pause_112233445566" in lines)
        assertTrue("delete firewall.owm_pause_aabbccddeeff" in lines)
        assertFalse("a running pause on another device stays", "delete firewall.owm_pause_223344556677" in lines)
        assertEquals("set firewall.owm_pause_aabbccddeeff.stop_date='2026-12-17T21:40:05'", lines.last())
    }

    @Test
    fun active_pauses_are_the_ones_still_running_on_the_router_clock() {
        val config = with(
            pauseRule("AA:BB:CC:DD:EE:FF", "2026-12-17T21:30:00", 90),
            pauseRule("11:22:33:44:55:66", "2026-12-17T20:00:00", 91),
            // Someone else's rule with the same look is not ours.
            UciSection("kids", "rule", false, 93, mapOf("src_mac" to "33:44:55:66:77:88", "stop_date" to "2026-12-31T00:00:00"), emptyMap()),
        )
        assertEquals(setOf("AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"), PausePlanner.pauses(config).keys)
        assertEquals(mapOf("AA:BB:CC:DD:EE:FF" to LocalDateTime.of(2026, 12, 17, 21, 30)), PausePlanner.active(config, now))
    }

    @Test
    fun resume_deletes_the_rule_and_ended_ones() {
        val config = with(
            pauseRule("AA:BB:CC:DD:EE:FF", "2026-12-17T21:30:00", 90),
            pauseRule("11:22:33:44:55:66", "2026-12-17T20:00:00", 91),
        )
        val change = PausePlanner.resume(config, "aa:bb:cc:dd:ee:ff", "Tablet", now)
        assertEquals(
            listOf("delete firewall.owm_pause_aabbccddeeff", "delete firewall.owm_pause_112233445566"),
            change.batch.script().lines(),
        )
        assertNull(change.afterReload)
        // Without the router's clock nothing else is touched.
        assertEquals(
            listOf("delete firewall.owm_pause_aabbccddeeff"),
            PausePlanner.resume(config, "aa:bb:cc:dd:ee:ff", "Tablet", null).batch.script().lines(),
        )
    }

    @Test
    fun the_wan_zone_is_found_by_its_network() {
        assertEquals("wan", PausePlanner.wanZone(firewall))
        val renamed = UciConfig("firewall", listOf(UciSection("z", "zone", false, 0, mapOf("name" to "internet"), mapOf("network" to listOf("wan wan6")))))
        assertEquals("internet", PausePlanner.wanZone(renamed))
        assertNull(PausePlanner.wanZone(UciConfig("firewall", emptyList())))
    }

    @Test
    fun the_router_clock_is_read_strictly() {
        assertEquals(LocalDateTime.of(2026, 12, 17, 3, 46, 10), PausePlanner.parseClock("2026-12-17T03:46:10\n"))
        assertNull(PausePlanner.parseClock("Thu Dec 17 03:46:10 IST 2026"))
        assertNull(PausePlanner.parseClock("2026-13-40T99:00:00"))
        assertNull(PausePlanner.parseClock(""))
    }

    @Test
    fun dropping_connections_only_ever_writes_an_address() {
        val command = PausePlanner.dropConnectionsCommand("AA:BB:CC:DD:EE:FF")
        assertTrue("aa:bb:cc:dd:ee:ff" in command)
        // A word without '.' or ':' would flush every connection on the router.
        assertTrue("*[.:]*) echo" in command)
        assertTrue(command.endsWith("true"))
        assertFalse('\n' in command)
    }
}
