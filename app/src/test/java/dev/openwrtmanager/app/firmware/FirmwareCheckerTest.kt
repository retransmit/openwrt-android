package dev.openwrtmanager.app.firmware

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class FirmwareCheckerTest {
    private val installed = InstalledFirmware("OpenWrt", "25.12.7", "mediatek/filogic", "glinet,gl-mt6000", "")
    private val versions = """{"stable_version": "25.12.7", "versions_list": ["25.12.7"]}"""

    @Test
    fun a_result_is_reused_for_six_hours_and_a_failure_is_not() = runTest {
        var now = 0L
        var fetches = 0
        var offline = true
        val checker = FirmwareChecker({ fetches++; if (offline) throw IOException("down") else versions }) { now }
        assertNull(checker.check(installed))
        offline = false
        assertEquals(FirmwareStatus.UpToDate("25.12.7"), checker.check(installed))
        val afterFirst = fetches
        now += FirmwareChecker.FRESH_MS - 1
        checker.check(installed)
        assertEquals("still fresh, nothing fetched", afterFirst, fetches)
        now += 1
        checker.check(installed)
        assertEquals(afterFirst + 1, fetches)
    }
}
