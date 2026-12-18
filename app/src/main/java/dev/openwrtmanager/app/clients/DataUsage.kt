package dev.openwrtmanager.app.clients

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** What one device sent and received in the current accounting period. */
data class Usage(val downloaded: Long, val uploaded: Long) {
    val total: Long get() = downloaded + uploaded
}

sealed interface UsageReading {
    /** [since] is the day of the month the period started on, when nlbwmon counts monthly. */
    data class Ready(val byMac: Map<String, Usage>, val since: Int?) : UsageReading

    /** nlbwmon is not installed. */
    data object NoTool : UsageReading

    /** Installed, but it did not answer (not running yet, or still starting). */
    data object Failed : UsageReading
}

/**
 * Per-device data usage from nlbwmon, OpenWrt's own traffic accountant. It counts traffic between
 * the local networks and everything else, by MAC, and keeps monthly totals. Read only.
 */
object DataUsage {
    const val PACKAGE = "nlbwmon"
    const val CHECK_COMMAND = "command -v nlbw >/dev/null"

    /** Exit 3 when nlbwmon is missing; otherwise the period setting, a marker line, then the totals by MAC. */
    const val COMMAND = "command -v nlbw >/dev/null || exit 3; " +
        "uci -q get nlbwmon.@nlbwmon[0].database_interval; echo '@@owm usage'; nlbw -c json -g mac"

    private val json = Json { ignoreUnknownKeys = true }
    private val INTERVAL_DAY = Regex("-?\\d{1,2}")

    fun parse(exitCode: Int, output: String): UsageReading {
        if (exitCode == 3) return UsageReading.NoTool
        if (exitCode != 0 || "@@owm usage" !in output) return UsageReading.Failed
        val interval = output.substringBefore("@@owm usage").trim()
        val byMac = parseTotals(output.substringAfter("@@owm usage")) ?: return UsageReading.Failed
        return UsageReading.Ready(byMac, sinceDay(interval))
    }

    /**
     * `nlbw -c json -g mac` answers `{"columns": [...], "data": [[...], ...]}`; the columns are looked
     * up by name, since their order is not promised. Null when the answer is not that shape.
     */
    fun parseTotals(text: String): Map<String, Usage>? = try {
        val root = json.parseToJsonElement(text.trim()) as? JsonObject ?: return null
        val columns = (root["columns"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull } ?: return null
        val rows = root["data"] as? JsonArray ?: return null
        val mac = columns.indexOf("mac")
        val rx = columns.indexOf("rx_bytes")
        val tx = columns.indexOf("tx_bytes")
        if (mac < 0 || rx < 0 || tx < 0) return null
        val totals = linkedMapOf<String, Usage>()
        for (row in rows) {
            val cells = row as? JsonArray ?: continue
            val address = (cells.getOrNull(mac) as? JsonPrimitive)?.contentOrNull?.takeIf(::isMac)?.let(::normalMac) ?: continue
            val down = (cells.getOrNull(rx) as? JsonPrimitive)?.longOrNull ?: continue
            val up = (cells.getOrNull(tx) as? JsonPrimitive)?.longOrNull ?: continue
            val before = totals[address]
            totals[address] = Usage((before?.downloaded ?: 0) + down, (before?.uploaded ?: 0) + up)
        }
        totals
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: kotlinx.serialization.SerializationException) {
        null
    }

    /**
     * nlbwmon's `database_interval` is either a day of the month ("1", or negative to count back from the
     * month's end) or a start date and a length in days. Only the plain day says "monthly, since the Nth".
     */
    private fun sinceDay(interval: String): Int? {
        if (interval.isEmpty()) return 1
        if (!INTERVAL_DAY.matches(interval)) return null
        return interval.toInt().takeIf { it in 1..28 }
    }

    /** "1.2 GB", "340 MB", "12 kB": decimal units, as phone data plans count. */
    fun bytes(count: Long): String {
        val units = listOf("B", "kB", "MB", "GB", "TB")
        var value = count.toDouble()
        var unit = 0
        while (value >= 1000 && unit < units.lastIndex) {
            value /= 1000
            unit++
        }
        return when {
            unit == 0 -> "$count B"
            value < 10 -> String.format(java.util.Locale.ROOT, "%.1f %s", value, units[unit])
            else -> String.format(java.util.Locale.ROOT, "%.0f %s", value, units[unit])
        }
    }

    /** "since the 1st", "since the 15th"; null when the period is not monthly. */
    fun sinceText(day: Int?): String? = day?.let {
        val suffix = when {
            it in 11..13 -> "th"
            it % 10 == 1 -> "st"
            it % 10 == 2 -> "nd"
            it % 10 == 3 -> "rd"
            else -> "th"
        }
        "since the $it$suffix"
    }
}
