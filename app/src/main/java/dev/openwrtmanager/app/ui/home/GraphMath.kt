package dev.openwrtmanager.app.ui.home

import java.util.Locale
import kotlin.math.roundToInt

/**
 * The graph's top value: the peak rounded up to 1, 2 or 5 times a power of ten, at least 100 kbps,
 * so gridlines land on numbers people can read and the scale only moves in clear steps.
 */
fun niceScaleTop(peakBps: Long): Long {
    var magnitude = 100_000L
    while (true) {
        for (step in longArrayOf(1, 2, 5)) {
            val top = step * magnitude
            if (top >= peakBps) return top
        }
        magnitude *= 10
    }
}

/** A short gridline label in bits per second: "500k", "2.5M", "1G". */
fun axisLabel(bps: Long): String {
    fun trim(value: Double): String {
        val text = String.format(Locale.US, "%.1f", value)
        return if (text.endsWith(".0")) text.dropLast(2) else text
    }
    return when {
        bps <= 0 -> "0"
        bps < 1_000_000 -> "${trim(bps / 1_000.0)}k"
        bps < 1_000_000_000 -> "${trim(bps / 1_000_000.0)}M"
        else -> "${trim(bps / 1_000_000_000.0)}G"
    }
}

/**
 * Where a rate sits in the graph: both download and upload rise from the baseline at [baseY] on
 * one shared [scale], never past the top of the graph [height] above it.
 */
fun rateY(bps: Long, scale: Float, baseY: Float, height: Float): Float {
    if (scale <= 0f) return baseY
    return baseY - (bps / scale).coerceIn(0f, 1f) * height
}

/** How long ago a sample [samplesBack] places from the newest was taken. */
fun ageLabel(samplesBack: Int, sampleMs: Long): String {
    val seconds = samplesBack * sampleMs / 1_000
    if (seconds <= 0) return "now"
    if (seconds < 60) return "$seconds s ago"
    val minutes = seconds / 60
    val rest = seconds % 60
    return if (rest == 0L) "$minutes min ago" else "$minutes min $rest s ago"
}

/**
 * Where a sample that arrived at [t] is drawn at time [nowMs]. It lands two steps right of the edge,
 * out of sight, and every point moves left at one steady speed, a step per [sampleMs], so the line
 * never stops or jumps, however unevenly samples arrive.
 */
fun timeX(t: Long, nowMs: Long, width: Float, slots: Int, sampleMs: Long): Float {
    val step = width / (slots - 1).coerceAtLeast(1)
    return width + 2 * step - (nowMs - t) * step / sampleMs
}

/** The sample nearest a touch at [x] among points drawn at [xs]; -1 on the lead-in before the oldest. */
fun nearestIndex(x: Float, xs: List<Float>, step: Float): Int {
    if (xs.isEmpty() || x < xs.first() - step / 2f) return -1
    return xs.indices.minBy { kotlin.math.abs(xs[it] - x) }
}

/** When each sample on the graph arrived, so the line can be placed by time instead of by count. */
class SampleTimeline(private val sampleMs: Long) {
    private val times = ArrayDeque<Long>()

    /** A sample arrived at [nowMs]; the history now holds [count] samples. */
    fun onSample(nowMs: Long, count: Int) {
        times.addLast(nowMs)
        while (times.size > count) times.removeFirst()
    }

    fun reset() = times.clear()

    /**
     * One time per sample, oldest first. Samples taken before the graph appeared get times one
     * interval apart; with none known, the newest rests at the right edge.
     */
    fun timesFor(count: Int, nowMs: Long): List<Long> {
        val known = times.toList().takeLast(count)
        val missing = count - known.size
        if (missing <= 0) return known
        if (known.isEmpty()) {
            val newest = nowMs - 2 * sampleMs
            return List(count) { newest - (count - 1 - it) * sampleMs }
        }
        return List(missing) { known.first() - (missing - it) * sampleMs } + known
    }
}
