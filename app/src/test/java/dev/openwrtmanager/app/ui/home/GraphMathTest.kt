package dev.openwrtmanager.app.ui.home

import org.junit.Assert.assertEquals
import org.junit.Test

class GraphMathTest {
    @Test
    fun scale_top_rounds_up_to_a_tidy_number() {
        // Light traffic gets a small scale instead of a flat line along the bottom.
        assertEquals(100_000L, niceScaleTop(0))
        assertEquals(200_000L, niceScaleTop(109_000))
        assertEquals(500_000L, niceScaleTop(400_000))
        assertEquals(1_000_000L, niceScaleTop(800_000))
        assertEquals(2_000_000L, niceScaleTop(1_300_000))
        assertEquals(5_000_000L, niceScaleTop(4_200_000))
        assertEquals(10_000_000L, niceScaleTop(5_100_000))
        assertEquals(20_000_000L, niceScaleTop(19_000_000))
        assertEquals(500_000_000L, niceScaleTop(230_000_000))
        assertEquals(1_000_000_000L, niceScaleTop(1_000_000_000))
    }

    @Test
    fun scale_labels_are_short() {
        assertEquals("0", axisLabel(0))
        assertEquals("500k", axisLabel(500_000))
        assertEquals("1M", axisLabel(1_000_000))
        assertEquals("2.5M", axisLabel(2_500_000))
        assertEquals("50M", axisLabel(50_000_000))
        assertEquals("1G", axisLabel(1_000_000_000))
    }

    @Test
    fun a_touch_picks_the_nearest_sample_or_nothing_before_the_data() {
        // 60 slots across 590 px: one slot every 10 px, newest sample at the right edge.
        assertEquals(9, sampleAt(x = 590f, width = 590f, slots = 60, count = 10))
        assertEquals(8, sampleAt(x = 582f, width = 590f, slots = 60, count = 10))
        // The oldest of 10 samples sits at x = 500; left of it the graph is only the flat lead-in.
        assertEquals(0, sampleAt(x = 497f, width = 590f, slots = 60, count = 10))
        assertEquals(-1, sampleAt(x = 400f, width = 590f, slots = 60, count = 10))
        assertEquals(-1, sampleAt(x = 0f, width = 590f, slots = 60, count = 10))
        assertEquals(59, sampleAt(x = 600f, width = 590f, slots = 60, count = 60))
        assertEquals(-1, sampleAt(x = 300f, width = 590f, slots = 60, count = 0))
    }

    @Test
    fun a_touch_follows_the_line_while_a_new_sample_slides_in() {
        // Mid-glide every point sits 6 px right of its resting place, so the touch must too.
        assertEquals(9, sampleAt(x = 596f, width = 590f, slots = 60, count = 10, shift = 6f))
        assertEquals(8, sampleAt(x = 588f, width = 590f, slots = 60, count = 10, shift = 6f))
        // Without the shift, x = 588 would have picked the newest sample, one step off the line.
        assertEquals(9, sampleAt(x = 588f, width = 590f, slots = 60, count = 10))
        assertEquals(596f, sampleX(index = 9, count = 10, width = 590f, slots = 60, shift = 6f), 0.01f)
        assertEquals(586f, sampleX(index = 8, count = 10, width = 590f, slots = 60, shift = 6f), 0.01f)
    }

    @Test
    fun the_live_dot_sits_on_the_curve_at_the_right_edge() {
        // At the ends of a glide the edge is exactly on a sample.
        assertEquals(0f, edgeWeight(0f), 0.001f)
        assertEquals(1f, edgeWeight(1f), 0.001f)
        // Halfway across, the curve is halfway between the two samples.
        assertEquals(0.5f, edgeWeight(0.5f), 0.001f)
        // The curve is flat at each sample, so early on it has barely left the older one.
        assertEquals(true, edgeWeight(0.1f) < 0.1f)
        assertEquals(true, edgeWeight(0.9f) > 0.9f)
    }

    @Test
    fun both_rates_rise_from_the_bottom_on_one_scale() {
        // Baseline at y = 180, graph 160 px tall, scale top 200k.
        assertEquals(180f, rateY(0, 200_000f, baseY = 180f, height = 160f), 0.01f)
        assertEquals(100f, rateY(100_000, 200_000f, baseY = 180f, height = 160f), 0.01f)
        assertEquals(20f, rateY(200_000, 200_000f, baseY = 180f, height = 160f), 0.01f)
        assertEquals("never leaves the graph", 20f, rateY(900_000, 200_000f, baseY = 180f, height = 160f), 0.01f)
        assertEquals("a zero scale draws flat", 180f, rateY(5_000, 0f, baseY = 180f, height = 160f), 0.01f)
    }

    @Test
    fun age_reads_as_time_ago() {
        assertEquals("now", ageLabel(samplesBack = 0, sampleMs = 2_000))
        assertEquals("6 s ago", ageLabel(samplesBack = 3, sampleMs = 2_000))
        assertEquals("1 min 10 s ago", ageLabel(samplesBack = 35, sampleMs = 2_000))
        assertEquals("2 min ago", ageLabel(samplesBack = 60, sampleMs = 2_000))
    }
}
