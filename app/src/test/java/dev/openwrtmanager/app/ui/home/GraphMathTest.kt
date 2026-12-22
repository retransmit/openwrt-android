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
    fun a_sample_enters_one_step_right_and_scrolls_at_one_speed() {
        // 60 slots across 590 px: one step is 10 px, travelled every 2 s. A sample lands two steps
        // right of the edge, so the line's shape only changes out of sight.
        assertEquals(610f, timeX(t = 1_000, nowMs = 1_000, width = 590f, slots = 60, sampleMs = 2_000), 0.01f)
        assertEquals(605f, timeX(t = 1_000, nowMs = 2_000, width = 590f, slots = 60, sampleMs = 2_000), 0.01f)
        assertEquals(590f, timeX(t = 1_000, nowMs = 5_000, width = 590f, slots = 60, sampleMs = 2_000), 0.01f)
        // When the next sample is late the line does not stop: it keeps moving left.
        assertEquals(587f, timeX(t = 1_000, nowMs = 5_600, width = 590f, slots = 60, sampleMs = 2_000), 0.01f)
    }

    @Test
    fun the_timeline_keeps_one_arrival_time_per_sample() {
        val timeline = SampleTimeline(sampleMs = 2_000)
        assertEquals(listOf(6_000L), timeline.timesFor(count = 1, nowMs = 10_000))
        timeline.onSample(nowMs = 10_000, count = 1)
        // Samples taken before the graph appeared get times one interval apart.
        assertEquals(listOf(6_000L, 8_000L, 10_000L), timeline.timesFor(count = 3, nowMs = 10_000))
        timeline.onSample(nowMs = 12_300, count = 3)
        assertEquals(listOf(8_000L, 10_000L, 12_300L), timeline.timesFor(count = 3, nowMs = 12_300))
        timeline.onSample(nowMs = 14_500, count = 2)
        assertEquals(listOf(12_300L, 14_500L), timeline.timesFor(count = 2, nowMs = 14_500))
        timeline.reset()
        assertEquals(emptyList<Long>(), timeline.timesFor(count = 0, nowMs = 20_000))
    }

    @Test
    fun a_touch_picks_the_nearest_point_or_nothing_before_the_data() {
        val xs = listOf(500f, 510f, 523f)
        assertEquals(2, nearestIndex(x = 522f, xs = xs, step = 10f))
        assertEquals(1, nearestIndex(x = 514f, xs = xs, step = 10f))
        assertEquals(0, nearestIndex(x = 497f, xs = xs, step = 10f))
        assertEquals(2, nearestIndex(x = 590f, xs = xs, step = 10f))
        // Well left of the oldest point the graph is only the flat lead-in.
        assertEquals(-1, nearestIndex(x = 400f, xs = xs, step = 10f))
        assertEquals(-1, nearestIndex(x = 300f, xs = emptyList(), step = 10f))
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
