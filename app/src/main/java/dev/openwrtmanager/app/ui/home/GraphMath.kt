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
 * Which sample a touch at [x] points at, for a graph [width] wide with [slots] positions and
 * [count] samples, the newest at the right edge. [shift] is how far right every point sits while a
 * new sample slides in. -1 when the touch is on the flat lead-in left of the oldest sample, or
 * there are no samples.
 */
fun sampleAt(x: Float, width: Float, slots: Int, count: Int, shift: Float = 0f): Int {
    if (count <= 0) return -1
    val step = width / (slots - 1).coerceAtLeast(1)
    val back = ((width + shift - x) / step).roundToInt()
    if (back > count - 1) return -1
    return (count - 1 - back).coerceIn(0, count - 1)
}

/** Where sample [index] of [count] is drawn across the graph, including the glide's [shift]. */
fun sampleX(index: Int, count: Int, width: Float, slots: Int, shift: Float = 0f): Float {
    val step = width / (slots - 1).coerceAtLeast(1)
    return width - step * (count - 1 - index) + shift
}

/**
 * How far the curve has risen from the older sample towards the newest where it crosses the right
 * edge, when the edge is [fraction] of the way between them. Each segment is a cubic whose control
 * points sit at the midpoint, flat at both samples, so this solves the curve's x for its height.
 */
fun edgeWeight(fraction: Float): Float {
    val f = fraction.coerceIn(0f, 1f)
    var low = 0f
    var high = 1f
    // x(t) = 1.5 t (1 - t) + t^3 rises steadily from 0 to 1, so halving finds t.
    repeat(20) {
        val t = (low + high) / 2f
        if (1.5f * t * (1f - t) + t * t * t < f) low = t else high = t
    }
    val t = (low + high) / 2f
    return 3f * t * t - 2f * t * t * t
}

/** The samples as drawn: zeros in front until the window is full, so the line spans the graph. */
fun <T> leadIn(samples: List<T>, slots: Int, zero: T): List<T> =
    if (samples.size >= slots) samples.takeLast(slots) else List(slots - samples.size) { zero } + samples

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
