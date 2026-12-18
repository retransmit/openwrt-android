package dev.openwrtmanager.app.wifi

import dev.openwrtmanager.app.domain.Band
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Scan and freqlist shapes as an OpenWrt 25.12 access point printed them (names and BSSIDs replaced). */
class ChannelAdvisorTest {
    private fun heard(text: String) = ChannelAdvisor.parseScan(text)!!

    private fun net(channel: Int, mhz: Int, signal: Int, extra: String = "") =
        """{"ssid":"n$channel","bssid":"02:00:00:00:00:01","mode":"Master","band":2,"channel":$channel,"mhz":$mhz,"signal":$signal$extra}"""

    private fun scan(vararg nets: String) = """{"results":[${nets.joinToString(",")}]}"""

    private val freq24 = """{"results":[""" + (1..13).joinToString(",") {
        """{"band":2,"channel":$it,"mhz":${2407 + it * 5},"restricted":false,"flags":[],"active":${it == 11}}"""
    } + "]}"

    private val freq5 = """{"results":[
        {"band":5,"channel":36,"mhz":5180,"restricted":false,"flags":["no_ht40-","no_160mhz"],"active":false},
        {"band":5,"channel":40,"mhz":5200,"restricted":false,"flags":["no_160mhz"],"active":false},
        {"band":5,"channel":44,"mhz":5220,"restricted":false,"flags":["indoor_only"],"active":false},
        {"band":5,"channel":48,"mhz":5240,"restricted":false,"flags":["no_160mhz"],"active":false},
        {"band":5,"channel":52,"mhz":5260,"restricted":true,"flags":["no_ir"],"active":false},
        {"band":5,"channel":149,"mhz":5745,"restricted":false,"flags":["no_ht40-"],"active":true},
        {"band":5,"channel":153,"mhz":5765,"restricted":false,"flags":[],"active":false},
        {"band":5,"channel":157,"mhz":5785,"restricted":false,"flags":[],"active":false},
        {"band":5,"channel":161,"mhz":5805,"restricted":false,"flags":[],"active":false},
        {"band":5,"channel":165,"mhz":5825,"restricted":false,"flags":[],"active":false}]}"""

    @Test
    fun spans_follow_the_width_each_network_reports() {
        val heard = heard(
            scan(
                net(1, 2412, -62, ""","ht_operation":{"primary_channel":1,"secondary_channel_offset":"above","channel_width":20}"""),
                net(6, 2437, -70, ""","ht_operation":{"primary_channel":6,"secondary_channel_offset":"above","channel_width":2040}"""),
                net(36, 5180, -77, ""","ht_operation":{"primary_channel":36,"secondary_channel_offset":"above","channel_width":2040},"vht_operation":{"channel_width":80,"center_freq_1":42,"center_freq_2":0}"""),
            ),
        )
        assertEquals(listOf(2402 to 2422, 2427 to 2467, 5170 to 5250), heard.map { it.lowMhz to it.highMhz })
    }

    @Test
    fun broken_output_reads_as_nothing() {
        assertNull(ChannelAdvisor.parseScan("not json"))
        assertNull("an error is not a quiet scan", ChannelAdvisor.parseScan("{}"))
        assertTrue(heard("{\"results\":[{\"channel\":{}}]}").isEmpty())
        assertTrue(ChannelAdvisor.parseFreqlist("{}").isEmpty())
    }

    @Test
    fun a_crowded_24_channel_gets_a_quieter_one() {
        val heard = heard(scan(net(11, 2462, -50), net(10, 2457, -60), net(1, 2412, -90)))
        val advice = ChannelAdvisor.advise(Band.GHZ_2_4, "11", "HE20", heard, ChannelAdvisor.parseFreqlist(freq24))!!
        assertEquals(listOf(1, 6, 11), advice.options.map { it.channel })
        assertEquals(6, advice.suggestion?.channel)
        assertTrue(advice.options.single { it.channel == 11 }.current)
        assertEquals("Crowded", ChannelAdvisor.describe(advice.options.single { it.channel == 11 }.load))
    }

    @Test
    fun a_small_difference_is_not_worth_a_change() {
        val heard = heard(scan(net(1, 2412, -88)))
        val advice = ChannelAdvisor.advise(Band.GHZ_2_4, "1", "HE20", heard, ChannelAdvisor.parseFreqlist(freq24))!!
        assertNull(advice.suggestion)
    }

    @Test
    fun an_automatic_channel_is_shown_the_quietest() {
        val heard = heard(scan(net(1, 2412, -55), net(11, 2462, -55)))
        val advice = ChannelAdvisor.advise(Band.GHZ_2_4, "auto", "HE20", heard, ChannelAdvisor.parseFreqlist(freq24))!!
        assertEquals(6, advice.suggestion?.channel)
    }

    @Test
    fun five_ghz_keeps_the_width_and_skips_radar_channels() {
        val heard = heard(
            scan(net(149, 5745, -55, ""","vht_operation":{"channel_width":80,"center_freq_1":155,"center_freq_2":0}""")),
        )
        val allowed = ChannelAdvisor.parseFreqlist(freq5)
        val advice80 = ChannelAdvisor.advise(Band.GHZ_5, "149", "HE80", heard, allowed)!!
        assertEquals(listOf(36, 149), advice80.options.map { it.channel })
        assertEquals(36, advice80.suggestion?.channel)
        val advice20 = ChannelAdvisor.advise(Band.GHZ_5, "149", "HE20", heard, allowed)!!
        assertTrue("radar channels are never offered", advice20.options.none { it.channel in 52..144 })
        assertTrue(165 in advice20.options.map { it.channel })
    }

    @Test
    fun width_flags_do_not_hide_a_block_but_restricted_channels_do() {
        // Seen on a real router: running 36 at 80 MHz while 48 carried no_80mhz.
        val flagged = ChannelAdvisor.parseFreqlist(freq5.replace(""""channel":48,"mhz":5240,"restricted":false,"flags":["no_160mhz"]""", """"channel":48,"mhz":5240,"restricted":false,"flags":["no_80mhz"]"""))
        assertEquals(listOf(36, 149), ChannelAdvisor.advise(Band.GHZ_5, "36", "HE80", emptyList(), flagged)!!.options.map { it.channel })
        val restricted = ChannelAdvisor.parseFreqlist(freq5.replace(""""channel":48,"mhz":5240,"restricted":false""", """"channel":48,"mhz":5240,"restricted":true"""))
        assertEquals(listOf(149), ChannelAdvisor.advise(Band.GHZ_5, "149", "HE80", emptyList(), restricted)!!.options.map { it.channel })
    }

    @Test
    fun wide_and_six_ghz_radios_get_no_advice() {
        assertNull(ChannelAdvisor.advise(Band.GHZ_5, "36", "HE160", emptyList(), ChannelAdvisor.parseFreqlist(freq5)))
        assertNull(ChannelAdvisor.advise(Band.GHZ_6, "5", "HE80", emptyList(), ChannelAdvisor.parseFreqlist(freq5)))
    }

    @Test
    fun the_scan_command_only_takes_a_radio_name() {
        assertNull(channelScanCommand("radio0; reboot"))
        val command = channelScanCommand("radio1")!!
        assertTrue("@.radio1.interfaces[*].ifname" in command)
        assertTrue("exit 3" in command)
        assertTrue("a failed scan stops the command", "|| exit 4" in command)
    }

    @Test
    fun the_scan_output_is_split_in_two() {
        val out = "@@owm scan\n" + scan(net(1, 2412, -60)) + "\n@@owm freq\n" + freq24 + "\n"
        val done = parseChannelScan(out) as ChannelScan.Done
        assertEquals(1, done.heard.size)
        assertEquals(13, done.allowed.size)
        assertEquals(ChannelScan.Failed, parseChannelScan("@@owm scan\n{}\n"))
        assertEquals("a scan error with a good channel list still fails", ChannelScan.Failed, parseChannelScan("@@owm scan\n{}\n@@owm freq\n$freq24\n"))
        // A network named after the marker sits inside a JSON string, not on a line of its own.
        val named = "@@owm scan\n" + scan(net(1, 2412, -60).replace("\"n1\"", "\"@@owm freq\"")) + "\n@@owm freq\n" + freq24 + "\n"
        assertEquals(1, (parseChannelScan(named) as ChannelScan.Done).heard.size)
    }

    @Test
    fun widths_are_read_from_every_htmode_form() {
        assertEquals(40, ChannelAdvisor.widthOf("HT40+"))
        assertEquals(40, ChannelAdvisor.widthOf("HT40-"))
        assertEquals(80, ChannelAdvisor.widthOf("HE80"))
        assertEquals(20, ChannelAdvisor.widthOf(""))
        assertNull(ChannelAdvisor.widthOf("VHT80+80"))
        val advice = ChannelAdvisor.advise(Band.GHZ_5, "36", "HT40+", emptyList(), ChannelAdvisor.parseFreqlist(freq5))!!
        assertEquals(listOf(36, 44, 149, 157), advice.options.map { it.channel })
        assertNull(ChannelAdvisor.advise(Band.GHZ_5, "36", "HE80+80", emptyList(), ChannelAdvisor.parseFreqlist(freq5)))
    }

    @Test
    fun wide_neighbours_cover_only_their_own_spectrum() {
        val nets = heard(
            scan(
                net(36, 5180, -60, ""","vht_operation":{"channel_width":8080,"center_freq_1":42,"center_freq_2":155}"""),
                net(36, 5180, -60, ""","vht_operation":{"channel_width":160,"center_freq_1":50,"center_freq_2":0}"""),
                net(36, 5180, -60, ""","vht_operation":{"channel_width":80,"center_freq_1":42,"center_freq_2":50}"""),
                net(6, 2437, -60, ""","ht_operation":{"primary_channel":6,"secondary_channel_offset":"below","channel_width":2040}"""),
            ),
        )
        assertEquals(listOf(5170 to 5250, 5170 to 5330, 5170 to 5330, 2407 to 2447), nets.map { it.lowMhz to it.highMhz })
    }

    @Test
    fun channel_numbers_from_another_band_are_ignored() {
        // A radio covering 2.4 and 6 GHz lists channel 1 twice.
        val both = freq24.removeSuffix("]}") + """,{"band":6,"channel":1,"mhz":5955,"restricted":false,"flags":[],"active":false}]}"""
        val heardOn1 = heard(scan(net(1, 2412, -50)))
        val advice = ChannelAdvisor.advise(Band.GHZ_2_4, "6", "HE20", heardOn1, ChannelAdvisor.parseFreqlist(both))!!
        assertEquals(2402, advice.options.single { it.channel == 1 }.lowMhz)
        assertEquals(1, advice.options.single { it.channel == 1 }.networks)
    }

    @Test
    fun an_automatic_channel_with_nothing_heard_stays_automatic() {
        assertNull(ChannelAdvisor.advise(Band.GHZ_2_4, "auto", "HE20", emptyList(), ChannelAdvisor.parseFreqlist(freq24))!!.suggestion)
    }
}
