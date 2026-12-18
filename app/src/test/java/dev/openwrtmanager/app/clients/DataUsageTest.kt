package dev.openwrtmanager.app.clients

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DataUsageTest {
    private val totals = """{"columns":["mac","conns","rx_bytes","rx_pkts","tx_bytes","tx_pkts"],
        "data":[["aa:bb:cc:dd:ee:ff",120,1500000000,1000,250000000,900],
                ["11:22:33:44:55:66",3,4096,10,512,8],
                ["00:00:00:00:00:00",1,10,1,10,1]]}"""

    @Test
    fun totals_are_read_by_column_name() {
        val byMac = DataUsage.parseTotals(totals)!!
        assertEquals(Usage(1_500_000_000, 250_000_000), byMac["AA:BB:CC:DD:EE:FF"])
        assertEquals(Usage(4096, 512), byMac["11:22:33:44:55:66"])
        // Column order is not promised.
        val swapped = """{"columns":["tx_bytes","mac","rx_bytes"],"data":[[7,"aa:bb:cc:dd:ee:ff",9]]}"""
        assertEquals(Usage(9, 7), DataUsage.parseTotals(swapped)!!["AA:BB:CC:DD:EE:FF"])
    }

    @Test
    fun rows_for_one_device_add_up_and_bad_rows_are_skipped() {
        val text = """{"columns":["mac","rx_bytes","tx_bytes"],"data":[["aa:bb:cc:dd:ee:ff",5,1],["AA:BB:CC:DD:EE:FF",5,1],["not a mac",1,1],["11:22:33:44:55:66","x",1]]}"""
        assertEquals(mapOf("AA:BB:CC:DD:EE:FF" to Usage(10, 2)), DataUsage.parseTotals(text))
    }

    @Test
    fun anything_else_is_not_a_reading() {
        assertNull(DataUsage.parseTotals("Unable to connect to nlbwmon"))
        assertNull(DataUsage.parseTotals("""{"columns":["mac"],"data":[]}"""))
        assertNull(DataUsage.parseTotals("[]"))
    }

    @Test
    fun the_command_output_says_missing_running_or_failed() {
        assertEquals(UsageReading.NoTool, DataUsage.parse(3, ""))
        assertEquals(UsageReading.Failed, DataUsage.parse(1, "1\n@@owm usage\n"))
        assertEquals(UsageReading.Failed, DataUsage.parse(0, "1\n@@owm usage\nUnable to connect"))
        val ready = DataUsage.parse(0, "1\n@@owm usage\n$totals") as UsageReading.Ready
        assertEquals(1, ready.since)
        assertEquals(3, ready.byMac.size)
    }

    @Test
    fun the_period_is_monthly_only_for_a_plain_day() {
        fun since(interval: String) = (DataUsage.parse(0, "$interval\n@@owm usage\n$totals") as UsageReading.Ready).since
        assertEquals(1, since("1"))
        assertEquals(15, since("15"))
        assertEquals("an unset interval is nlbwmon's default, the 1st", 1, since(""))
        assertNull(since("-1"))
        assertNull(since("2026-01-01/30"))
    }

    @Test
    fun sizes_read_like_a_data_plan() {
        assertEquals("512 B", DataUsage.bytes(512))
        assertEquals("4.1 kB", DataUsage.bytes(4096))
        assertEquals("250 MB", DataUsage.bytes(250_000_000))
        assertEquals("1.5 GB", DataUsage.bytes(1_500_000_000))
        assertEquals("since the 1st", DataUsage.sinceText(1))
        assertEquals("since the 22nd", DataUsage.sinceText(22))
        assertEquals("since the 11th", DataUsage.sinceText(11))
        assertNull(DataUsage.sinceText(null))
    }
}
