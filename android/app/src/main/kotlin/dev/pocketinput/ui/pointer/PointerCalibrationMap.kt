package dev.pocketinput.ui.pointer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketinput.R
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot

internal class PointerAngularFrame private constructor(
    private val forward: PointerRay,
    private val right: PointerRay,
    private val up: PointerRay,
) {
    fun project(ray: PointerRay): PointerPoint? {
        val direction = ray.unit() ?: return null
        val across = right.dot(direction)
        val ahead = forward.dot(direction)
        val horizontal = hypot(across, ahead)
        val yaw = if (horizontal < 1e-9) 0.0 else atan2(across, ahead) * 180 / PI
        return PointerPoint(yaw, atan2(up.dot(direction), horizontal) * 180 / PI)
    }

    companion object {
        fun from(ray: PointerRay): PointerAngularFrame? {
            val forward = ray.unit() ?: return null
            val worldUp = PointerRay(0.0, 0.0, 1.0)
            val worldRight = PointerRay(1.0, 0.0, 0.0)
            val across = forward.cross(worldUp)
            val right = if (across.length() > 1e-5) across.unit()
            else (worldRight - forward * forward.dot(worldRight)).unit()
            right ?: return null
            val up = right.cross(forward).unit() ?: return null
            return PointerAngularFrame(forward, right, up)
        }
    }
}

internal fun overlappingPointerCorner(accepted: List<PointerRay>, aim: PointerRay?): Int? {
    val direction = aim?.unit() ?: return null
    return accepted.mapIndexedNotNull { index, ray ->
        ray.unit()?.takeIf { cornersTooClose(it, direction) }?.let { index to it.dot(direction) }
    }.maxByOrNull { (_, dot) -> dot }?.first
}

@Composable
internal fun PointerCalibrationMap(
    display: PointerDisplay,
    accepted: List<PointerRay>,
    live: PointerSample?,
    rejected: PointerRay?,
    marker: Int,
    center: PointerCenterTarget?,
    opticalControl: Boolean,
    modifier: Modifier = Modifier,
) {
    var initialDirection by remember(display.id) { mutableStateOf(live?.ray) }
    LaunchedEffect(live != null) {
        if (initialDirection == null) initialDirection = live?.ray
    }
    val origin = accepted.firstOrNull() ?: initialDirection
    val frame = remember(origin) { origin?.let(PointerAngularFrame::from) }
    val measured = remember(frame, accepted) { accepted.map { frame?.project(it) } }
    val rejectedPoint = remember(frame, rejected) { rejected?.let { frame?.project(it) } }
    val current = live?.ray?.let { frame?.project(it) }
    val goal = remember(frame, center?.ray) { center?.ray?.let { frame?.project(it) } }
    val overlap = if (marker in 0..3) overlappingPointerCorner(accepted, rejected ?: live?.ray) else null
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
    ) {
        BoxWithConstraints {
            val boundedHeight = constraints.hasBoundedHeight
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.pointer_map_title, display.width, display.height),
                    modifier = Modifier.semantics { heading() },
                    style = type.titleMedium,
                )
                val hint = when {
                    goal != null -> R.string.pointer_map_center_legend
                    marker == 4 -> null
                    opticalControl -> R.string.pointer_map_optical_hint
                    else -> R.string.pointer_map_angle_only
                }
                if (hint != null) Text(stringResource(hint), style = type.bodySmall, color = colors.onSurfaceVariant)
                AngularPlot(
                    measured, current, rejectedPoint, marker,
                    goal, center?.check == CenterCheck.ACCEPT,
                    if (boundedHeight) Modifier.weight(1f) else Modifier.height(130.dp),
                )
                val caption = when {
                    goal != null -> stringResource(when (center?.check) {
                        CenterCheck.ACCEPT -> R.string.pointer_map_center_aligned
                        CenterCheck.WARN -> R.string.pointer_map_center_near
                        CenterCheck.RETRY -> R.string.pointer_map_center_align
                        null -> R.string.pointer_map_orientation_waiting
                    })
                    overlap != null -> stringResource(R.string.pointer_map_overlap, marker + 1, overlap + 1)
                    rejectedPoint != null -> stringResource(R.string.pointer_map_legend_rejected)
                    else -> stringResource(R.string.pointer_map_legend)
                }
                Text(
                    caption,
                    style = type.labelSmall,
                    color = if (overlap != null) colors.error else colors.onSurfaceVariant,
                    modifier = if (goal != null) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                )
                Text(
                    orientationText(live?.levelReading()),
                    style = type.labelLarge.copy(fontFeatureSettings = "tnum"),
                )
            }
        }
    }
}

@Composable
private fun orientationText(reading: PointerLevelReading?): String {
    if (reading == null) return stringResource(R.string.pointer_map_orientation_waiting)
    val roll = reading.rollTenths?.let { stringResource(R.string.pointer_map_degrees, it / 10f) }
        ?: stringResource(R.string.pointer_map_orientation_unavailable)
    val pitch = stringResource(R.string.pointer_map_degrees, reading.pitchTenths / 10f)
    return stringResource(R.string.pointer_map_orientation, roll, pitch)
}

@Composable
private fun AngularPlot(
    measured: List<PointerPoint?>,
    live: PointerPoint?,
    rejected: PointerPoint?,
    marker: Int,
    goal: PointerPoint?,
    onTarget: Boolean,
    modifier: Modifier,
) {
    val description = if (goal == null) stringResource(R.string.pointer_map_plot, measured.count { it != null })
        else stringResource(R.string.pointer_map_center_plot)
    val colors = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val textStyle = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    val points = measured.filterNotNull()
    Canvas(modifier.fillMaxWidth().semantics { contentDescription = description }) {
        val pad = 16.dp.toPx()
        val left = pad
        val right = size.width - pad
        val top = pad
        val bottom = size.height - pad
        if (right <= left || bottom <= top) return@Canvas
        val minX = minOf(-8.0, points.minOfOrNull { it.x } ?: 0.0)
        val maxX = maxOf(8.0, points.maxOfOrNull { it.x } ?: 0.0)
        val minY = minOf(-8.0, points.minOfOrNull { it.y } ?: 0.0)
        val maxY = maxOf(8.0, points.maxOfOrNull { it.y } ?: 0.0)
        val midX = (minX + maxX) / 2
        val midY = (minY + maxY) / 2
        val scale = minOf((right - left) / (maxX - minX), (bottom - top) / (maxY - minY))
        fun unbounded(point: PointerPoint) = Offset(
            (center.x + (point.x - midX) * scale).toFloat(),
            (center.y - (point.y - midY) * scale).toFloat(),
        )
        fun plot(point: PointerPoint) = unbounded(point).let {
            Offset(it.x.coerceIn(left, right), it.y.coerceIn(top, bottom))
        }
        fun markLabel(label: String, position: Offset, ink: Color) {
            val text = measurer.measure(label, textStyle)
            drawText(text, color = ink, topLeft = position - Offset(text.size.width / 2f, text.size.height / 2f))
        }

        val origin = plot(PointerPoint(0.0, 0.0))
        val guide = colors.outlineVariant
        val step = ceil(20.dp.toPx() / (scale * 10)).coerceAtLeast(1.0) * 10 * scale
        for (index in -20..20) {
            val x = (origin.x + index * step).toFloat()
            val y = (origin.y + index * step).toFloat()
            if (x in left..right) drawLine(guide, Offset(x, top), Offset(x, bottom), 1.dp.toPx())
            if (y in top..bottom) drawLine(guide, Offset(left, y), Offset(right, y), 1.dp.toPx())
        }
        drawRect(guide, Offset(left, top), Size(right - left, bottom - top), style = Stroke(1.dp.toPx()))
        points.zipWithNext().forEach { (first, second) ->
            drawLine(colors.primary, plot(first), plot(second), 2.dp.toPx())
        }
        if (points.size == 4) drawLine(colors.primary, plot(points.last()), plot(points.first()), 2.dp.toPx())

        val goalAt = goal?.let(::plot)
        val goalInk = if (onTarget) colors.tertiary else colors.primary
        if (goalAt != null) {
            val radius = 14.dp.toPx()
            if (onTarget) drawCircle(goalInk.copy(alpha = 0.16f), radius, goalAt)
            drawCircle(colors.surfaceContainerHigh, radius, goalAt, style = Stroke(4.dp.toPx()))
            drawCircle(goalInk, radius, goalAt, style = Stroke(2.dp.toPx()))
            drawCircle(goalInk, 2.dp.toPx(), goalAt)
        }

        val rejectedAt = rejected?.let(::plot)
        live?.let {
            val location = plot(it)
            drawCrosshair(location, colors.onSurface)
            drawOutlierArrow(location, unbounded(it), colors.onSurface)
        }
        if (rejected != null && rejectedAt != null) {
            drawCircle(colors.error, 13.dp.toPx(), rejectedAt, style = Stroke(2.dp.toPx()))
            drawOutlierArrow(rejectedAt, unbounded(rejected), colors.error)
        }
        for ((index, point) in measured.withIndex()) {
            if (point == null) continue
            val location = plot(point)
            drawCircle(colors.primary, 9.dp.toPx(), location)
            markLabel((index + 1).toString(), location, colors.onPrimary)
        }
        if (goalAt != null) {
            val labelAt = goalAt + Offset(
                (if (goalAt.x > center.x) -15 else 15).dp.toPx(),
                (if (goalAt.y > center.y) -15 else 15).dp.toPx(),
            )
            drawCircle(goalInk, 8.dp.toPx(), labelAt)
            markLabel("5", labelAt, if (onTarget) colors.onTertiary else colors.onPrimary)
        }
        if (rejectedAt != null) {
            val towardLeft = rejectedAt.x > center.x
            val x = rejectedAt.x + (if (towardLeft) -23 else 23).dp.toPx()
            val label = if (marker in 0..3) "×${marker + 1}" else "×"
            val position = Offset(x.coerceIn(left, right), rejectedAt.y)
            drawCircle(colors.error, 11.dp.toPx(), position)
            markLabel(label, position, colors.onError)
        }
    }
}

private fun DrawScope.drawCrosshair(position: Offset, color: Color) {
    val tip = 12.dp.toPx()
    drawCircle(color, 6.dp.toPx(), position, style = Stroke(1.5.dp.toPx()))
    drawLine(color, position - Offset(tip, 0f), position + Offset(tip, 0f), 1.5.dp.toPx())
    drawLine(color, position - Offset(0f, tip), position + Offset(0f, tip), 1.5.dp.toPx())
}

private fun DrawScope.drawOutlierArrow(edge: Offset, actual: Offset, color: Color) {
    val delta = actual - edge
    val length = delta.getDistance()
    if (length < 0.5f) return
    val direction = delta / length
    val tip = edge + direction * 14.dp.toPx()
    val tail = tip - direction * 6.dp.toPx()
    val across = Offset(-direction.y, direction.x) * 3.dp.toPx()
    drawLine(color, tail - across, tip, 1.5.dp.toPx())
    drawLine(color, tail + across, tip, 1.5.dp.toPx())
}
