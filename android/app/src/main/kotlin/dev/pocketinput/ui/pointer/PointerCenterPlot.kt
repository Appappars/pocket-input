package dev.pocketinput.ui.pointer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

@Composable
internal fun PointerCenterPlot(target: PointerCenterTarget, plotHeight: Dp) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(R.string.pointer_map_center_plot)
    val status = when (target.check) {
        CenterCheck.ACCEPT -> R.string.pointer_map_center_aligned
        CenterCheck.WARN -> R.string.pointer_map_center_near
        CenterCheck.RETRY -> if (target.offset != null) R.string.pointer_map_center_align else R.string.pointer_map_center_unseen
        null -> R.string.pointer_map_orientation_waiting
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surfaceContainerHigh) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Canvas(Modifier.fillMaxWidth().height(plotHeight).semantics { contentDescription = description }) {
                val limit = size.minDimension / 2 - 18.dp.toPx()
                if (limit <= 0) return@Canvas
                val outer = limit * 0.64f
                val inner = outer * (CENTER_ACCEPT_PX / CENTER_WARN_PX).toFloat()
                val ready = target.check == CenterCheck.ACCEPT
                val ink = if (ready) colors.tertiary else colors.primary
                drawLine(colors.outlineVariant, center - Offset(limit, 0f), center + Offset(limit, 0f), 1.dp.toPx())
                drawLine(colors.outlineVariant, center - Offset(0f, limit), center + Offset(0f, limit), 1.dp.toPx())
                drawCircle(colors.outline, outer, style = Stroke(1.dp.toPx()))
                if (ready) drawCircle(ink.copy(alpha = 0.2f), inner)
                drawCircle(ink, inner, style = Stroke(2.dp.toPx()))
                drawCircle(ink, 2.dp.toPx())

                target.offset?.let { offset ->
                    val radius = offset.distanceTo(PointerPoint(0.0, 0.0))
                    val pixelsPerUnit = outer / CENTER_WARN_PX
                    val fraction = if (radius > 0) minOf(pixelsPerUnit, limit / radius) else pixelsPerUnit
                    val point = center + Offset((offset.x * fraction).toFloat(), (offset.y * fraction).toFloat())
                    drawCrosshair(point, colors.onSurface)
                    if (radius * pixelsPerUnit > limit) {
                        drawOutlierArrow(point, point + (point - center), colors.onSurface)
                    }
                }
            }
            Text(
                stringResource(status),
                color = if (target.check == CenterCheck.ACCEPT) colors.tertiary else colors.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
