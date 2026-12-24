package dev.openwrtmanager.app.firmware

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

/** What the router says it runs, from `ubus call system board`. */
data class InstalledFirmware(
    val distribution: String,
    val version: String,
    /** "mediatek/filogic". */
    val target: String,
    /** "glinet,gl-mt6000". */
    val boardName: String,
    /** Where the build says its images come from; blank on older builds. */
    val firmwareUrl: String,
)

sealed interface FirmwareStatus {
    data class UpToDate(val version: String) : FirmwareStatus

    /** [newSeries] is a move to a newer release series (24.10 to 25.12), not just fixes. */
    data class Available(val version: String, val newSeries: Boolean, val downloadUrl: String) : FirmwareStatus
}

private const val OFFICIAL_HOST = "downloads.openwrt.org"
private val json = Json { ignoreUnknownKeys = true }

/** "25.12.7" or "25.12.0-rc3". A final release sorts after its release candidates. */
internal data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int, val rc: Int?) : Comparable<ReleaseVersion> {
    val series get() = major to minor
    val final get() = rc == null

    override fun compareTo(other: ReleaseVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }, { it.rc ?: Int.MAX_VALUE })

    companion object {
        // Bounded so a strange version string from a router can never overflow an Int.
        private val PATTERN = Regex("""^(\d{1,4})\.(\d{1,4})\.(\d{1,4})(?:-rc(\d{1,4}))?$""")

        fun parse(text: String): ReleaseVersion? = PATTERN.matchEntire(text.trim())?.destructured?.let { (a, b, c, rc) ->
            ReleaseVersion(a.toInt(), b.toInt(), c.toInt(), rc.toIntOrNull())
        }
    }
}

private fun seriesBefore(a: Pair<Int, Int>, b: Pair<Int, Int>) = a.first < b.first || (a.first == b.first && a.second < b.second)

/** Only official OpenWrt releases can be compared with the release list. */
fun checkable(installed: InstalledFirmware): Boolean {
    if (installed.distribution != "OpenWrt") return false
    if (ReleaseVersion.parse(installed.version) == null) return false
    if (!installed.target.contains('/') || installed.boardName.isBlank()) return false
    if (installed.firmwareUrl.isBlank()) return true
    val host = runCatching { URI(installed.firmwareUrl).host }.getOrNull()
    return host.equals(OFFICIAL_HOST, ignoreCase = true)
}

/**
 * Releases worth offering, best first: the newest fix release of the installed series, then the
 * current stable release when it is a newer series. Null when the list cannot be read.
 */
internal fun candidates(installed: ReleaseVersion, versionsJson: String): List<Pair<String, Boolean>>? {
    val root = try {
        json.parseToJsonElement(versionsJson).jsonObject
    } catch (e: IllegalArgumentException) {
        return null
    }
    fun text(key: String) = (root[key] as? JsonPrimitive)?.content
    val listed = (root["versions_list"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content } +
        listOfNotNull(text("stable_version"), text("oldstable_version"))
    val finals = listed.mapNotNull { name -> ReleaseVersion.parse(name)?.takeIf { it.final }?.let { it to name } }
    if (finals.isEmpty()) return null
    val sameSeries = finals.filter { it.first.series == installed.series && it.first > installed }.maxByOrNull { it.first }
    val stable = text("stable_version")?.let { name -> ReleaseVersion.parse(name)?.let { it to name } }
        ?.takeIf { it.first.final && seriesBefore(installed.series, it.first.series) }
    return listOfNotNull(sameSeries?.let { it.second to false }, stable?.let { it.second to true })
}

/** Thrown when a release file cannot be read; the check then fails instead of saying "up to date". */
internal class UnreadableRelease : Exception()

/** The image profile that covers [boardName] in a target's profiles.json, or null when there is none. */
internal fun profileFor(profilesJson: String, boardName: String): String? {
    val profiles = try {
        json.parseToJsonElement(profilesJson).jsonObject["profiles"] as? JsonObject
    } catch (e: IllegalArgumentException) {
        null
    } ?: throw UnreadableRelease()
    return profiles.entries.firstOrNull { (_, profile) ->
        ((profile as? JsonObject)?.get("supported_devices") as? JsonArray).orEmpty()
            .any { (it as? JsonPrimitive)?.content == boardName }
    }?.key ?: boardName.replace(',', '_').takeIf { it in profiles }
}

internal fun selectorUrl(version: String, target: String, profile: String): String =
    "https://firmware-selector.openwrt.org/?version=$version&target=${URLEncoder.encode(target, "UTF-8")}&id=$profile"

/**
 * Compares what the router runs with OpenWrt's public release list. [get] fetches a path under
 * https://downloads.openwrt.org/: null for a page that is not there, IOException when the phone
 * cannot reach the site. Returns null when the build cannot be checked or the site cannot be read.
 */
suspend fun checkFirmware(installed: InstalledFirmware, get: suspend (String) -> String?): FirmwareStatus? {
    if (!checkable(installed)) return null
    val current = ReleaseVersion.parse(installed.version) ?: return null
    return try {
        val list = candidates(current, get(".versions.json") ?: return null) ?: return null
        for ((version, newSeries) in list) {
            val profiles = get("releases/$version/targets/${installed.target}/profiles.json") ?: continue
            val profile = profileFor(profiles, installed.boardName) ?: continue
            return FirmwareStatus.Available(version, newSeries, selectorUrl(version, installed.target, profile))
        }
        FirmwareStatus.UpToDate(installed.version)
    } catch (e: IOException) {
        null
    } catch (e: UnreadableRelease) {
        null
    }
}
