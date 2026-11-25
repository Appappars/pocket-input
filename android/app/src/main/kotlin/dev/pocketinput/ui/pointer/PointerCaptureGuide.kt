package dev.pocketinput.ui.pointer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

private val CornerLabels = intArrayOf(
    R.string.pointer_capture_corner_top_left,
    R.string.pointer_capture_corner_top_right,
    R.string.pointer_capture_corner_bottom_right,
    R.string.pointer_capture_corner_bottom_left,
)

internal fun pointerCaptureCornerLabel(corner: Int): Int = CornerLabels[corner]

@Composable
internal fun PointerMeasurementGuide(marker: Int, markerReady: Boolean, sensorReady: Boolean) {
    if (markerReady && !sensorReady) {
        Text(stringResource(R.string.pointer_sensor_waiting))
    } else if (marker in 0..3) {
        PointerCaptureGuide(marker, markerReady)
    } else {
        val instruction = when {
            !markerReady -> R.string.pointer_waiting_marker
            marker == 5 -> R.string.pointer_aim_recenter
            else -> R.string.pointer_aim_center
        }
        Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            if (marker == 4) {
                Text(
                    stringResource(R.string.pointer_center_step),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Text(stringResource(instruction), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun CornerCaptureFeedback(issue: PointerCornerCapture.Issue) {
    val message = when (issue) {
        is PointerCornerCapture.Issue.Repeated -> stringResource(
            R.string.pointer_capture_repeated,
            stringResource(pointerCaptureCornerLabel(issue.corner)),
        )
        PointerCornerCapture.Issue.NoHeight -> stringResource(R.string.pointer_capture_no_height)
        PointerCornerCapture.Issue.InvalidShape -> stringResource(R.string.pointer_capture_shape_invalid)
    }
    Text(
        message,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun PointerCaptureGuide(corner: Int, markerReady: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            heading()
            liveRegion = LiveRegionMode.Polite
        },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            CornerMap(corner)
            Text(
                stringResource(R.string.pointer_capture_step, corner + 1, stringResource(pointerCaptureCornerLabel(corner))),
                style = type.titleMedium,
            )
        }
        val instruction = when {
            !markerReady -> R.string.pointer_waiting_marker
            corner < 2 -> R.string.pointer_capture_upper
            else -> R.string.pointer_capture_lower
        }
        Text(stringResource(instruction), style = type.bodyMedium, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun CornerMap(corner: Int) {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.size(width = 48.dp, height = 32.dp).clearAndSetSemantics {}) {
        val outline = 1.dp.toPx()
        drawRoundRect(
            color = colors.outline,
            topLeft = Offset(outline / 2, outline / 2),
            size = Size(size.width - outline, size.height - outline),
            cornerRadius = CornerRadius(4.dp.toPx()),
            style = Stroke(outline),
        )
        val left = 9.dp.toPx()
        val right = size.width - left
        val top = 8.dp.toPx()
        val bottom = size.height - top
        val corners = listOf(Offset(left, top), Offset(right, top), Offset(right, bottom), Offset(left, bottom))
        corners.forEachIndexed { index, point ->
            if (corner == index) {
                drawCircle(colors.primary, 4.dp.toPx(), point)
            } else {
                drawCircle(colors.onSurfaceVariant, 1.5.dp.toPx(), point)
            }
        }
    }
}
