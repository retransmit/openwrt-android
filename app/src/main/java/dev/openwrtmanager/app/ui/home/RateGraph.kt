package dev.openwrtmanager.app.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.openwrtmanager.app.domain.Rate
import dev.openwrtmanager.app.ui.common.formatRate

/** The moment a press on the graph points at: that sample's rates, and how many samples ago it was. */
data class Scrub(val rate: Rate, val samplesBack: Int)

/**
 * Rolling graph, drawn inside the speed card's inset panel, where download and upload both rise
 * from one baseline on one tidy scale that eases between steps. Download is a filled area; upload
 * is a slimmer line drawn on top with a thin outline, so it is never hidden. Dots mark the live
 * value at the right edge and pulse as each sample arrives; before any data the baseline is
 * dashed. Pressing and dragging reports the sample under the finger through [onScrub], so the card
 * can show it in its own header instead of covering the graph.
 */
@Composable
fun RateGraph(
    history: List<Rate>,
    slots: Int,
    sampleMs: Long,
    modifier: Modifier = Modifier,
    onScrub: (Scrub?) -> Unit = {},
) {
    val downColor = MaterialTheme.colorScheme.primary
    val upColor = MaterialTheme.colorScheme.tertiary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val markerColor = MaterialTheme.colorScheme.onSurfaceVariant
    val panelColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val samples = history.takeLast(slots)
    val peak = samples.maxOfOrNull { maxOf(it.downBps, it.upBps) } ?: 0L
    val top = niceScaleTop(peak)
    val easedTop by animateFloatAsState(top.toFloat(), tween(500), label = "graph scale")
    val ready = samples.isNotEmpty()
    val description = if (!ready) "Speed graph, waiting for data" else "Speed graph, peak ${formatRate(peak)}"

    // Each new sample starts one step to the right and slides into place over the sample interval.
    val glide = remember { Animatable(1f) }
    LaunchedEffect(history.size, history.lastOrNull()) {
        glide.snapTo(0f)
        glide.animateTo(1f, tween(sampleMs.toInt(), easing = LinearEasing))
    }
    var touchX by remember { mutableStateOf<Float?>(null) }
    val report by rememberUpdatedState(onScrub)
    val haptics = LocalHapticFeedback.current
    DisposableEffect(Unit) { onDispose { report(null) } }

    BoxWithConstraints(modifier.semantics { contentDescription = description }) {
        val edgePad = with(LocalDensity.current) { EDGE_PAD.toPx() }
        // The lines end a little short of the right edge so the live dots are never cut in half.
        val plotWidth = (constraints.maxWidth.toFloat() - edgePad).coerceAtLeast(1f)
        val step = plotWidth / (slots - 1).coerceAtLeast(1)
        fun pick(x: Float) = sampleAt(x, plotWidth, slots, samples.size, (1f - glide.value) * step)

        val x = touchX
        val touched = if (x != null) pick(x) else -1
        val scrub = if (touched >= 0) Scrub(samples[touched], samples.size - 1 - touched) else null
        LaunchedEffect(scrub) { report(scrub) }

        var lastTick by remember { mutableStateOf(-1) }
        fun follow(at: Float) {
            touchX = at
            val index = pick(at)
            // A light tick each time the finger moves onto another sample.
            if (index >= 0 && index != lastTick) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
            lastTick = index
        }
        fun release() {
            touchX = null
            lastTick = -1
        }

        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(ready) {
                    if (!ready) return@pointerInput
                    detectTapGestures(onPress = { at ->
                        follow(at.x)
                        tryAwaitRelease()
                        release()
                    })
                }
                .pointerInput(ready) {
                    if (!ready) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { follow(it.x) },
                        onDragEnd = { release() },
                        onDragCancel = { release() },
                    ) { change, _ -> follow(change.position.x) }
                },
        ) {
            val topY = 4.dp.toPx()
            val baseY = size.height - 2.dp.toPx()
            val height = (baseY - topY).coerceAtLeast(1f)
            val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()))
            val midY = baseY - height / 2f
            // One dashed line at half the scale; the full-scale value is written under the graph.
            drawLine(gridColor, Offset(0f, midY), Offset(size.width, midY), strokeWidth = 1.dp.toPx(), pathEffect = dash)
            val shift = (1f - glide.value) * step
            val count = samples.size
            if (count < slots) {
                // Before the window fills, the stretch with no data yet is a dashed baseline, so it
                // never looks like a link sitting idle at zero.
                val endX = if (count == 0) plotWidth else sampleX(0, count, plotWidth, slots, shift)
                drawLine(gridColor, Offset(0f, baseY), Offset(endX.coerceAtMost(plotWidth), baseY), strokeWidth = 1.5.dp.toPx(), pathEffect = dash)
            }
            if (count == 0) return@Canvas
            clipRect(right = plotWidth) {
                drawSeries(samples.map { it.downBps }, step, shift, easedTop, topY, baseY, downColor, fillAlpha = 0.30f, stroke = 2.25.dp.toPx())
                // Upload is drawn last, on top of the download fill, with an outline in the panel's tone.
                drawSeries(samples.map { it.upBps }, step, shift, easedTop, topY, baseY, upColor, fillAlpha = 0.14f, stroke = 1.5.dp.toPx(), halo = panelColor)
            }

            // Live dots where the lines meet the right edge, following the curve as it slides.
            val newest = samples.last()
            val older = samples.getOrNull(count - 2) ?: newest
            val weight = edgeWeight(glide.value)
            fun edgeY(from: Long, to: Long): Float {
                val a = rateY(from, easedTop, baseY, height)
                return a + (rateY(to, easedTop, baseY, height) - a) * weight
            }
            val dot = 3.5.dp.toPx()
            val ring = 1.5.dp.toPx()
            val downDot = Offset(plotWidth, edgeY(older.downBps, newest.downBps))
            val upDot = Offset(plotWidth, edgeY(older.upBps, newest.upBps))
            // A ring spreads from the download dot as each sample arrives, then fades.
            val pulse = (glide.value / 0.45f).coerceAtMost(1f)
            if (pulse < 1f) {
                drawCircle(downColor.copy(alpha = 0.5f * (1f - pulse)), radius = dot + 9.dp.toPx() * pulse, center = downDot, style = Stroke(width = ring))
            }
            drawCircle(panelColor, radius = dot + ring, center = upDot)
            drawCircle(upColor, radius = dot, center = upDot)
            drawCircle(panelColor, radius = dot + ring, center = downDot)
            drawCircle(downColor, radius = dot, center = downDot)

            if (touched >= 0) {
                val sx = sampleX(touched, count, plotWidth, slots, shift)
                drawLine(markerColor.copy(alpha = 0.6f), Offset(sx, topY), Offset(sx, baseY), strokeWidth = 1.dp.toPx())
                val sample = samples[touched]
                for ((bps, color) in listOf(sample.downBps to downColor, sample.upBps to upColor)) {
                    val at = Offset(sx, rateY(bps, easedTop, baseY, height))
                    drawCircle(panelColor, radius = 4.dp.toPx() + ring, center = at)
                    drawCircle(color, radius = 4.dp.toPx(), center = at)
                }
            }
        }
    }
}

/** Room kept to the right of the lines for the live dots. */
private val EDGE_PAD = 6.dp

private fun DrawScope.drawSeries(
    values: List<Long>,
    step: Float,
    shift: Float,
    scale: Float,
    topY: Float,
    baseY: Float,
    color: Color,
    fillAlpha: Float,
    stroke: Float,
    halo: Color? = null,
) {
    val height = (baseY - topY).coerceAtLeast(1f)
    val startX = size.width - step * (values.size - 1) + shift
    val points = values.mapIndexed { index, value ->
        Offset(startX + step * index, rateY(value, scale, baseY, height))
    }
    val line = Path().apply {
        moveTo(points.first().x, points.first().y)
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val curr = points[i]
            val midX = (prev.x + curr.x) / 2f
            cubicTo(midX, prev.y, midX, curr.y, curr.x, curr.y)
        }
    }
    val area = Path().apply {
        addPath(line)
        lineTo(points.last().x, baseY)
        lineTo(points.first().x, baseY)
        close()
    }
    // Each fill is strongest at the top of the scale and fades to nothing at the baseline.
    drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = fillAlpha), color.copy(alpha = 0f)), startY = topY, endY = baseY))
    if (halo != null) {
        drawPath(line, halo, style = Stroke(width = stroke + 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    drawPath(line, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
}
