package dev.pocketinput.ui.pointer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire

@Composable
internal fun PointerPracticeInstructions(captured: Int, targetReady: Boolean, sensorReady: Boolean) {
    Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        Text(
            stringResource(R.string.pointer_practice_step, captured + 1, AgentWire.PRACTICE_TARGETS),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        val instruction = when {
            !targetReady -> R.string.pointer_waiting_marker
            !sensorReady -> R.string.pointer_sensor_waiting
            else -> R.string.pointer_practice_aim
        }
        Text(stringResource(instruction), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun PointerPracticeBoard(display: PointerDisplay, captured: List<PointerPracticeSample>, target: PointerAnchor?) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerHigh,
    ) {
        Canvas(Modifier.fillMaxSize().padding(16.dp)) {
            val aspect = display.width.toFloat() / display.height
            val width = minOf(size.width, size.height * aspect)
            val height = width / aspect
            val origin = Offset((size.width - width) / 2f, (size.height - height) / 2f)
            fun at(point: PointerPoint) = origin + Offset(
                (point.x / (display.width - 1) * width).toFloat(),
                (point.y / (display.height - 1) * height).toFloat(),
            )
            drawRect(colors.outline, origin, Size(width, height), style = Stroke(1.dp.toPx()))
            captured.forEach { drawCircle(colors.onSurfaceVariant, 4.dp.toPx(), at(it.target)) }
            if (target != null) {
                val center = at(target.point)
                drawCircle(colors.primary, 11.dp.toPx(), center, style = Stroke(2.dp.toPx()))
                drawCircle(colors.primary, 3.dp.toPx(), center)
            }
        }
    }
}

@Composable
internal fun PointerPracticeSummary(result: PointerPracticeResult?) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
        Column(Modifier.fillMaxWidth()) {
            val after = result?.afterError
            if (result != null && after != null) {
                Text(
                    stringResource(R.string.pointer_practice_score, result.beforeError, after),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(stringResource(R.string.pointer_practice_score_detail))
            } else {
                Text(stringResource(R.string.pointer_practice_keep), style = MaterialTheme.typography.titleMedium)
                if (result != null) {
                    Text(stringResource(R.string.pointer_practice_original_error, result.beforeError))
                }
            }
        }
    }
}
