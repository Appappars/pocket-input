package dev.pocketinput.ui.pointer

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
    val instruction = when {
        !markerReady -> R.string.pointer_waiting_marker
        !sensorReady -> R.string.pointer_sensor_waiting
        marker < 2 -> R.string.pointer_capture_upper
        marker < 4 -> R.string.pointer_capture_lower
        marker == 5 -> R.string.pointer_aim_recenter
        else -> R.string.pointer_aim_center
    }
    Text(
        stringResource(instruction),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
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
