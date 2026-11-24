package dev.pocketinput.ui.pointer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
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
internal fun PointerPracticeInstructions(captured: Int, targetReady: Boolean, sensorReady: Boolean, headingWaiting: Boolean) {
    Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        Text(
            stringResource(R.string.pointer_practice_step, captured + 1, AgentWire.PRACTICE_TARGETS),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        val instruction = when {
            !targetReady -> R.string.pointer_waiting_marker
            !sensorReady -> R.string.pointer_sensor_waiting
            headingWaiting -> R.string.pointer_heading_waiting
            else -> R.string.pointer_practice_aim
        }
        Text(stringResource(instruction), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun PointerPracticeBoard(
    display: PointerDisplay,
    captured: List<PointerPracticeSample>,
    target: PointerAnchor?,
    aim: PointerPoint?,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerHigh,
    ) {
        Canvas(Modifier.fillMaxSize().padding(16.dp)) {
            if (display.width < 2 || display.height < 2) return@Canvas
            val aspect = display.width.toFloat() / display.height
            val width = minOf(size.width, size.height * aspect)
            val height = width / aspect
            val origin = Offset((size.width - width) / 2f, (size.height - height) / 2f)
            val maxX = (display.width - 1).toDouble()
            val maxY = (display.height - 1).toDouble()
            fun at(point: PointerPoint) = origin + Offset(
                (point.x / maxX * width).toFloat(),
                (point.y / maxY * height).toFloat(),
            )
            drawRect(colors.outline, origin, Size(width, height), style = Stroke(1.dp.toPx()))
            captured.forEach { drawCircle(colors.onSurfaceVariant, 4.dp.toPx(), at(it.target)) }
            if (target != null) {
                val center = at(target.point)
                drawCircle(colors.primary, 11.dp.toPx(), center, style = Stroke(2.dp.toPx()))
                drawCircle(colors.primary, 3.dp.toPx(), center)
            }
            if (aim != null && aim.x.isFinite() && aim.y.isFinite()) {
                val clamped = PointerPoint(aim.x.coerceIn(0.0, maxX), aim.y.coerceIn(0.0, maxY))
                val center = at(clamped)
                val color = if (clamped == aim) colors.onSurface else colors.onSurfaceVariant
                val inner = 4.dp.toPx()
                val outer = 9.dp.toPx()
                fun arm(start: Offset, end: Offset) {
                    drawLine(color, center + start, center + end, 2.dp.toPx(), StrokeCap.Round)
                }
                arm(Offset(-outer, 0f), Offset(-inner, 0f))
                arm(Offset(inner, 0f), Offset(outer, 0f))
                arm(Offset(0f, -outer), Offset(0f, -inner))
                arm(Offset(0f, inner), Offset(0f, outer))
            }
        }
    }
}

@Composable
internal fun PointerPracticeReport(result: PointerPracticeResult?, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pointer_practice_result)) },
        text = {
            if (result == null) {
                Text(stringResource(R.string.pointer_practice_invalid))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.pointer_practice_score_detail))
                    Text(
                        stringResource(R.string.pointer_practice_score_before, result.beforeError),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        stringResource(R.string.pointer_practice_score_after, result.afterError),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(stringResource(R.string.pointer_practice_applied), modifier = Modifier.padding(top = 4.dp))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.pointer_practice_done)) }
        },
    )
}
