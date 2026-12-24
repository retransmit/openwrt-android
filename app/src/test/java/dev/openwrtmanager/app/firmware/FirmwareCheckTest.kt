package dev.openwrtmanager.app.firmware

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class FirmwareCheckTest {

    private val versions = """
        {"stable_version": "25.12.7", "oldstable_version": "24.10.8", "upcoming_version": "",
         "versions_list": ["25.12.7","25.12.6","25.12.0-rc1","25.12.0","24.10.8","24.10.7","24.10.0"]}
    """.trimIndent()

    private fun profiles(vararg boards: String) = """
        {"target": "mediatek/filogic", "profiles": {
          "glinet_gl-mt6000": {"supported_devices": ["glinet,gl-mt6000"]},
          "other_router": {"supported_devices": [${boards.joinToString(",") { "\"$it\"" }}]}
        }}
    """.trimIndent()

    private fun installed(version: String, board: String = "glinet,gl-mt6000", url: String = "https://downloads.openwrt.org/") =
        InstalledFirmware("OpenWrt", version, "mediatek/filogic", board, url)

    /** Serves paths from a map; a missing path is a 404 (null). */
    private class Site(private val pages: Map<String, String>, private val offline: Boolean = false) {
        val asked = mutableListOf<String>()
        suspend fun get(path: String): String? {
            asked += path
            if (offline) throw IOException("no network")
            return pages[path]
        }
    }

    private fun site(vararg pages: Pair<String, String>, offline: Boolean = false) = Site(mapOf(".versions.json" to versions, *pages), offline)

    @Test
    fun a_newer_release_in_the_same_series_is_offered() = runTest {
        val s = site("releases/25.12.7/targets/mediatek/filogic/profiles.json" to profiles())
        assertEquals(
            FirmwareStatus.Available(
                "25.12.7",
                newSeries = false,
                downloadUrl = "https://firmware-selector.openwrt.org/?version=25.12.7&target=mediatek%2Ffilogic&id=glinet_gl-mt6000",
            ),
            checkFirmware(installed("25.12.6"), s::get),
        )
    }

    @Test
    fun the_newest_release_is_up_to_date() = runTest {
        assertEquals(FirmwareStatus.UpToDate("25.12.7"), checkFirmware(installed("25.12.7"), site()::get))
    }

    @Test
    fun an_older_series_is_told_about_the_new_one_after_its_own_updates() = runTest {
        val s = site(
            "releases/24.10.8/targets/mediatek/filogic/profiles.json" to profiles(),
            "releases/25.12.7/targets/mediatek/filogic/profiles.json" to profiles(),
        )
        assertEquals("24.10.8", (checkFirmware(installed("24.10.7"), s::get) as FirmwareStatus.Available).version)
        val newest = checkFirmware(installed("24.10.8"), s::get) as FirmwareStatus.Available
        assertEquals("25.12.7", newest.version)
        assertEquals(true, newest.newSeries)
    }

    @Test
    fun a_release_without_an_image_for_the_board_is_not_offered() = runTest {
        val s = site("releases/25.12.7/targets/mediatek/filogic/profiles.json" to profiles())
        assertEquals(FirmwareStatus.UpToDate("25.12.6"), checkFirmware(installed("25.12.6", board = "acme,no-such-router"), s::get))
        assertEquals(FirmwareStatus.UpToDate("25.12.6"), checkFirmware(installed("25.12.6"), site()::get))
    }

    @Test
    fun a_release_candidate_is_offered_the_final_release() = runTest {
        val s = site("releases/25.12.7/targets/mediatek/filogic/profiles.json" to profiles())
        assertEquals("25.12.7", (checkFirmware(installed("25.12.0-rc1"), s::get) as FirmwareStatus.Available).version)
    }

    @Test
    fun a_board_listed_under_another_profile_gets_that_profile() = runTest {
        val s = site("releases/25.12.7/targets/mediatek/filogic/profiles.json" to profiles("acme,router-v2"))
        val status = checkFirmware(installed("25.12.6", board = "acme,router-v2"), s::get) as FirmwareStatus.Available
        assertEquals(true, status.downloadUrl.endsWith("&id=other_router"))
    }

    @Test
    fun snapshots_custom_builds_and_offline_phones_are_not_checked() = runTest {
        val s = site()
        assertNull(checkFirmware(installed("SNAPSHOT"), s::get))
        assertNull(checkFirmware(installed("25.12.6", url = "https://builds.example.net/"), s::get))
        assertNull(checkFirmware(installed("25.12.6").copy(distribution = "ImmortalWrt"), s::get))
        assertNull(checkFirmware(installed("25.12.6").copy(target = ""), s::get))
        assertEquals("nothing was fetched for a build that cannot be checked", emptyList<String>(), s.asked)
        assertNull(checkFirmware(installed("25.12.6"), site(offline = true)::get))
        assertNull(checkFirmware(installed("25.12.6"), Site(mapOf(".versions.json" to "not json"))::get))
        assertNull(checkFirmware(installed("99999999999.1.1"), s::get))
        assertNull(
            "an unreadable profiles file fails the check instead of saying up to date",
            checkFirmware(installed("25.12.6"), site("releases/25.12.7/targets/mediatek/filogic/profiles.json" to "<html>")::get),
        )
    }
}
