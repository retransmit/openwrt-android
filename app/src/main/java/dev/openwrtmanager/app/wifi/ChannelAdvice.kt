package dev.openwrtmanager.app.wifi

import dev.openwrtmanager.app.domain.Band
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.booleanOrNull

/** A network the router heard, and the stretch of spectrum it occupies. */
data class HeardNetwork(val ssid: String, val channel: Int, val signal: Int, val lowMhz: Int, val highMhz: Int)

/** A channel the radio may use, as `iwinfo freqlist` reports it. */
data class AllowedChannel(val channel: Int, val mhz: Int, val restricted: Boolean, val flags: Set<String>)

/** One channel the advice weighs: [channel] is what would be set, the span is what it would occupy. */
data class ChannelOption(
    val channel: Int,
    val lowMhz: Int,
    val highMhz: Int,
    /** How crowded it is: about one strong network covering all of it per 1.0. */
    val load: Double,
    /** Networks overlapping it at all. */
    val networks: Int,
    val current: Boolean,
)

data class ChannelAdvice(
    val options: List<ChannelOption>,
    /** The channel worth moving to, or null when the current one is already among the quietest. */
    val suggestion: ChannelOption?,
    /** Networks heard in total. */
    val heard: Int,
)

/**
 * Suggests a quieter channel from a scan the router's own radio makes. 2.4 GHz picks among the three
 * channels that do not overlap (1, 6, 11). 5 GHz keeps the radio's width and skips DFS channels
 * (52 to 144): the radio must listen for radar there before it may send, and leaves when it hears any.
 * Each network heard counts by how strong it is and how much of the channel it covers.
 *
 * Only `restricted` channels are left out. The width flags in `freqlist` (`no_80mhz` and the like)
 * are not trusted: a radio was seen running 36 at 80 MHz while channel 48 carried `no_80mhz`.
 */
object ChannelAdvisor {
    private val json = Json { ignoreUnknownKeys = true }

    /** Below this the network barely counts; at [FULL_DBM] and stronger it counts fully. */
    private const val FAINT_DBM = -95
    private const val FULL_DBM = -60

    /** How much quieter another channel must be before it is worth a change. */
    const val MARGIN = 0.3

    private val GHZ24 = listOf(1, 6, 11)
    private val BLOCKS_5 = mapOf(
        20 to listOf(36, 40, 44, 48, 149, 153, 157, 161, 165).map { listOf(it) },
        40 to listOf(listOf(36, 40), listOf(44, 48), listOf(149, 153), listOf(157, 161)),
        80 to listOf(listOf(36, 40, 44, 48), listOf(149, 153, 157, 161)),
    )

    /** The networks heard, or null when [text] is not a scan answer at all, so a failed scan never reads as a quiet one. */
    fun parseScan(text: String): List<HeardNetwork>? = results(text)?.mapNotNull { element ->
        safely {
            val net = element as? JsonObject ?: return@safely null
            val channel = net.int("channel") ?: return@safely null
            val signal = net.int("signal") ?: return@safely null
            val mhz = net.int("mhz") ?: mhzOf(channel) ?: return@safely null
            val ssid = (net["ssid"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val (low, high) = span(net, mhz)
            HeardNetwork(ssid, channel, signal, low, high)
        }
    }

    fun parseFreqlist(text: String): List<AllowedChannel> = results(text).orEmpty().mapNotNull { element ->
        safely {
            val freq = element as? JsonObject ?: return@safely null
            val channel = freq.int("channel") ?: return@safely null
            val mhz = freq.int("mhz") ?: return@safely null
            val restricted = (freq["restricted"] as? JsonPrimitive)?.booleanOrNull ?: false
            val flags = (freq["flags"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
            AllowedChannel(channel, mhz, restricted, flags)
        }
    }

    /**
     * The advice for a radio on [band] currently set to [currentChannel] with [htmode], or null when
     * there is nothing to weigh: a 6 GHz, 160 MHz or 80+80 MHz radio, or no allowed channel.
     * 2.4 GHz is weighed on the primary 20 MHz even at 40 MHz, since the radio picks its own second half.
     */
    fun advise(band: Band, currentChannel: String, htmode: String, heard: List<HeardNetwork>, allowed: List<AllowedChannel>): ChannelAdvice? {
        // A radio covering more than one band lists them all; channel numbers repeat across bands.
        val range = when (band) {
            Band.GHZ_2_4 -> 2400..2500
            Band.GHZ_5 -> 5150..5900
            else -> return null
        }
        val usable = allowed.filter { !it.restricted && it.mhz in range }.associateBy { it.channel }
        val blocks = when (band) {
            Band.GHZ_2_4 -> GHZ24.map { listOf(it) }
            else -> BLOCKS_5[widthOf(htmode) ?: return null] ?: return null
        }.filter { block -> block.all { it in usable } }
        if (blocks.isEmpty()) return null
        val current = currentChannel.toIntOrNull()
        val options = blocks.map { block ->
            val low: Int
            val high: Int
            if (band == Band.GHZ_2_4) {
                val mhz = usable.getValue(block.first()).mhz
                low = mhz - 10
                high = mhz + 10
            } else {
                low = usable.getValue(block.first()).mhz - 10
                high = usable.getValue(block.last()).mhz + 10
            }
            val overlapping = heard.filter { overlap(it.lowMhz, it.highMhz, low, high) > 0 }
            val load = overlapping.sumOf { weight(it.signal) * overlap(it.lowMhz, it.highMhz, low, high) / (high - low).toDouble() }
            ChannelOption(block.first(), low, high, load, overlapping.size, current != null && current in block)
        }.sortedBy { it.channel }
        val best = options.minBy { it.load }
        val now = options.firstOrNull { it.current }
        val suggestion = when {
            // An automatic channel is only worth pinning when the channels actually differ.
            now == null -> best.takeIf { options.any { it.load - best.load >= MARGIN } }
            best.channel == now.channel -> null
            now.load - best.load < MARGIN -> null
            else -> best
        }
        return ChannelAdvice(options, suggestion, heard.size)
    }

    /** "Quiet", "Busy" or "Crowded", for a channel's [load]. */
    fun describe(load: Double): String = when {
        load < 0.5 -> "Quiet"
        load < 1.5 -> "Busy"
        else -> "Crowded"
    }

    /** The width in MHz of an htmode such as HE80 or HT40+; null for 80+80, which advice does not weigh. */
    internal fun widthOf(htmode: String): Int? {
        if ("80+80" in htmode) return null
        return htmode.dropWhile { !it.isDigit() }.takeWhile { it.isDigit() }.toIntOrNull() ?: 20
    }

    private fun weight(signal: Int): Double = ((signal - FAINT_DBM).toDouble() / (FULL_DBM - FAINT_DBM)).coerceIn(0.0, 1.0)

    private fun overlap(aLow: Int, aHigh: Int, bLow: Int, bHigh: Int): Int = (minOf(aHigh, bHigh) - maxOf(aLow, bLow)).coerceAtLeast(0)

    private fun span(net: JsonObject, mhz: Int): Pair<Int, Int> {
        val vht = net["vht_operation"] as? JsonObject
        val vhtWidth = vht?.int("channel_width") ?: 0
        val center1 = vht?.int("center_freq_1") ?: 0
        val center2 = vht?.int("center_freq_2") ?: 0
        if (vhtWidth >= 80 && center1 > 0) {
            val half = when {
                // 160 MHz: either said outright, or as 80 with the second centre 8 channels from the first.
                vhtWidth == 160 -> 80
                vhtWidth == 80 && center2 > 0 && kotlin.math.abs(center2 - center1) == 8 -> return around(center2, 80, mhz)
                // 80+80 (reported as 8080): weigh the primary 80 MHz segment only.
                else -> 40
            }
            return around(center1, half, mhz)
        }
        val ht = net["ht_operation"] as? JsonObject
        val wide = (ht?.int("channel_width") ?: 20) != 20
        return when ((ht?.get("secondary_channel_offset") as? JsonPrimitive)?.contentOrNull.takeIf { wide }) {
            "above" -> mhz - 10 to mhz + 30
            "below" -> mhz - 30 to mhz + 10
            else -> mhz - 10 to mhz + 10
        }
    }

    private fun around(centerChannel: Int, half: Int, fallback: Int): Pair<Int, Int> {
        val center = mhzOf(centerChannel) ?: fallback
        return center - half to center + half
    }

    /** The centre frequency of a channel number, 2.4 or 5 GHz. */
    private fun mhzOf(channel: Int): Int? = when (channel) {
        in 1..13 -> 2407 + channel * 5
        14 -> 2484
        in 32..177 -> 5000 + channel * 5
        else -> null
    }

    /** The `results` array, or null when [text] is not an answer that has one. */
    private fun results(text: String): List<kotlinx.serialization.json.JsonElement>? = safely {
        (json.parseToJsonElement(text).jsonObject["results"] as? JsonArray)?.toList()
    }

    private inline fun <T> safely(block: () -> T?): T? = try {
        block()
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: kotlinx.serialization.SerializationException) {
        null
    }

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
