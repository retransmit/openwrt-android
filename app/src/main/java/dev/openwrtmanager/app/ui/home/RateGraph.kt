package dev.openwrtmanager.app.ui.home

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.openwrtmanager.app.domain.Rate
import dev.openwrtmanager.app.ui.common.formatRate
import dev.openwrtmanager.app.ui.kit.MonoText
import kotlin.math.roundToInt

/**
 * Rolling graph where download and upload both rise from one baseline on one tidy, labelled scale
 * that eases between steps. Download is a filled area; upload is drawn on top of it with a light
 * fill, so it is never hidden. The lines glide left between samples; pressing and dragging shows
 * the exact rates at that moment.
 */
@Composable
fun RateGraph(history: List<Rate>, sampleCount: Long, slots: Int, sampleMs: Long, modifier: Modifier = Modifier) {
    val downColor = MaterialTheme.colorScheme.primary
    val upColor = MaterialTheme.colorScheme.tertiary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val peak = history.maxOfOrNull { maxOf(it.downBps, it.upBps) } ?: 0L
    val top = niceScaleTop(peak)
    val easedTop by animateFloatAsState(top.toFloat(), tween(500), label = "graph scale")
    val ready = history.isNotEmpty()
    val description = if (!ready) "Speed graph, waiting for data" else "Speed graph, peak ${formatRate(peak)}"
    // The line spans the whole graph from the start: a flat lead-in that real samples scroll over.
    val drawn = leadIn(history, slots, Rate(0, 0))

    // Each new sample starts one step to the right and slides into place. The slide keeps the line
    // where it was and runs at the pace samples really arrive, so it never stops and starts.
    val glide = remember { Animatable(1f) }
    var lastArrival by remember { mutableLongStateOf(0L) }
    var pace by remember { mutableFloatStateOf(sampleMs.toFloat()) }
    LaunchedEffect(sampleCount) {
        if (history.isEmpty()) {
            glide.snapTo(1f)
            lastArrival = 0L
            return@LaunchedEffect
        }
        val now = SystemClock.uptimeMillis()
        if (lastArrival > 0L) pace = smoothInterval(pace, (now - lastArrival).toFloat(), sampleMs)
        lastArrival = now
        val start = glideStart(glide.value)
        glide.snapTo(start)
        glide.animateTo(1f, tween(glideMs(start, pace), easing = LinearEasing))
    }
    var touchX by remember { mutableStateOf<Float?>(null) }

    BoxWithConstraints(modifier.semantics { contentDescription = description }) {
        val widthPx = constraints.maxWidth.toFloat()
        Canvas(
            Modifier
                .fillMaxSize()
                .clipToBounds()
                .pointerInput(ready) {
                    if (!ready) return@pointerInput
                    detectTapGestures(onPress = { at ->
                        touchX = at.x
                        tryAwaitRelease()
                        touchX = null
                    })
                }
                .pointerInput(ready) {
                    if (!ready) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { touchX = it.x },
                        onDragEnd = { touchX = null },
                        onDragCancel = { touchX = null },
                    ) { change, _ -> touchX = change.position.x }
                },
        ) {
            val topY = 4.dp.toPx()
            val baseY = size.height - 2.dp.toPx()
            val height = (baseY - topY).coerceAtLeast(1f)
            val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()))
            val midY = baseY - height / 2f
            drawLine(gridColor.copy(alpha = 0.35f), Offset(0f, topY), Offset(size.width, topY), strokeWidth = 1.dp.toPx(), pathEffect = dash)
            drawLine(gridColor.copy(alpha = 0.35f), Offset(0f, midY), Offset(size.width, midY), strokeWidth = 1.dp.toPx(), pathEffect = dash)
            drawLine(gridColor, Offset(0f, baseY), Offset(size.width, baseY), strokeWidth = 1.dp.toPx())
            val step = size.width / (slots - 1).coerceAtLeast(1)
            // While gliding the newest point sits just past the right edge, so it slides into view.
            val shift = (1f - glide.value) * step
            // Upload is drawn last, on top of the download fill, so it stays visible.
            drawSeries(drawn.map { it.downBps }, step, shift, easedTop, topY, baseY, downColor, fillAlpha = 0.30f)
            drawSeries(drawn.map { it.upBps }, step, shift, easedTop, topY, baseY, upColor, fillAlpha = 0.12f)
            touchX?.let { x ->
                // The marker follows the line while it glides, so it sits on the sample it reports.
                val index = sampleAt(x, size.width, slots, history.size, shift)
                if (index < 0) return@let
                val sx = sampleX(index, history.size, size.width, slots, shift)
                drawLine(labelColor.copy(alpha = 0.6f), Offset(sx, topY), Offset(sx, baseY), strokeWidth = 1.dp.toPx())
                val sample = history[index]
                drawCircle(downColor, radius = 4.dp.toPx(), center = Offset(sx, rateY(sample.downBps, easedTop, baseY, height)))
                drawCircle(upColor, radius = 4.dp.toPx(), center = Offset(sx, rateY(sample.upBps, easedTop, baseY, height)))
            }
        }
        // The full-scale value sits at the top right; the baseline is zero.
        Box(Modifier.fillMaxSize().padding(end = 2.dp), contentAlignment = Alignment.TopEnd) {
            MonoText(axisLabel(top), color = labelColor, size = 9.sp)
        }
        val x = touchX
        val glideShift = (1f - glide.value) * widthPx / (slots - 1).coerceAtLeast(1)
        val touched = if (x != null) sampleAt(x, widthPx, slots, history.size, glideShift) else -1
        if (x != null && touched >= 0) {
            val index = touched
            val sample = history[index]
            val cardWidth = 150.dp
            val cardPx = with(LocalDensity.current) { cardWidth.toPx() }
            // The readout sits beside the marker, flipping sides so it never leaves the graph.
            val left = (if (x > widthPx / 2) x - cardPx - 12f else x + 12f)
                .coerceIn(0f, (widthPx - cardPx).coerceAtLeast(0f))
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                tonalElevation = 2.dp,
                modifier = Modifier.width(cardWidth).offset { IntOffset(left.roundToInt(), 0) },
            ) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    ReadoutLine("↓", formatRate(sample.downBps), downColor)
                    ReadoutLine("↑", formatRate(sample.upBps), upColor)
                    MonoText(ageLabel(history.size - 1 - index, sampleMs), color = labelColor, size = 10.sp)
                }
            }
        }
    }
}

@Composable
private fun ReadoutLine(arrow: String, value: String, color: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        MonoText(arrow, color = color, size = 12.sp)
        MonoText(value, color = MaterialTheme.colorScheme.onSurface, size = 12.sp)
    }
}

private fun DrawScope.drawSeries(
    values: List<Long>,
    step: Float,
    shift: Float,
    scale: Float,
    topY: Float,
    baseY: Float,
    color: Color,
    fillAlpha: Float,
) {
    val height = (baseY - topY).coerceAtLeast(1f)
    val startX = size.width - step * (values.size - 1) + shift
    val placed = values.mapIndexed { index, value ->
        Offset(startX + step * index, rateY(value, scale, baseY, height))
    }
    // While the line slides right, the oldest value carries on flat to the left edge.
    val first = placed.first()
    val points = if (first.x > 0f) listOf(Offset(-step, first.y)) + placed else placed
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
    // Each fill is strongest at the top of the scale and fades towards the baseline.
    drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = fillAlpha), color.copy(alpha = fillAlpha * 0.15f)), startY = topY, endY = baseY))
    drawPath(line, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}
