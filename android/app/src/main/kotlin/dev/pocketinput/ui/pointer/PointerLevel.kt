package dev.pocketinput.ui.pointer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

private const val ROLL_SCALE_DEGREES = 15f
private const val PITCH_SCALE_DEGREES = 45f
private const val LEVEL_ZONE_TENTHS = 5
private val Int?.isLevel: Boolean get() = this != null && this in -LEVEL_ZONE_TENTHS..LEVEL_ZONE_TENTHS

@Composable
internal fun PointerLevel(reading: PointerLevelReading?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val label = stringResource(R.string.pointer_level_title)
    Surface(
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
    ) {
        BoxWithConstraints {
            val boundedHeight = constraints.hasBoundedHeight
            val compact = boundedHeight && maxHeight < 220.dp
            val compactLabel = if (compact) Modifier.semantics { text = AnnotatedString(label) } else Modifier
            Column(
                modifier = compactLabel.padding(horizontal = 16.dp, vertical = if (compact) 10.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
            ) {
                if (!compact) Text(label, style = type.labelLarge, color = colors.onSurfaceVariant)
                LevelPlot(reading, if (boundedHeight) Modifier.weight(1f) else Modifier.height(110.dp))
                if (reading == null) {
                    Text(stringResource(R.string.pointer_sensor_waiting), style = type.bodySmall)
                } else {
                    LevelReadings(reading)
                }
                Text(
                    stringResource(R.string.pointer_level_pitch_hint),
                    style = type.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LevelReadings(reading: PointerLevelReading) {
    val roll = reading.rollTenths
    val pitch = reading.pitchTenths
    val rollDescription = when {
        roll == null -> R.string.pointer_level_roll_unavailable
        roll.isLevel -> R.string.pointer_level_roll_aligned
        roll < 0 -> R.string.pointer_level_roll_left
        else -> R.string.pointer_level_roll_right
    }
    val pitchDescription = when {
        pitch.isLevel -> R.string.pointer_level_pitch_aligned
        pitch < 0 -> R.string.pointer_level_pitch_down
        else -> R.string.pointer_level_pitch_up
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        LevelValue(roll, stringResource(rollDescription), Modifier.weight(1f))
        LevelValue(pitch, stringResource(pitchDescription), Modifier.weight(1f))
    }
}

@Composable
private fun LevelValue(tenths: Int?, description: String, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        Text(
            tenths?.let { stringResource(R.string.pointer_level_angle, it / 10f) } ?: "—",
            modifier = if (tenths == null) Modifier.clearAndSetSemantics {} else Modifier,
            style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
            color = if (tenths.isLevel) colors.primary else colors.onSurface,
        )
        Text(description, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun LevelPlot(reading: PointerLevelReading?, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val centered = reading?.rollTenths.isLevel && reading?.pitchTenths.isLevel
    Canvas(modifier.fillMaxWidth()) {
        if (size.height <= 0f || size.width <= 0f) return@Canvas
        val radius = minOf(24.dp.toPx(), size.height * 0.16f, size.width * 0.13f)
        val inset = radius + 4.dp.toPx()
        val horizontal = (center.x - inset).coerceAtLeast(0f)
        val vertical = (center.y - inset).coerceAtLeast(0f)
        val lineWidth = 1.dp.toPx()
        val tickSize = minOf(5.dp.toPx(), radius)
        drawLine(colors.outline, center - Offset(horizontal, 0f), center + Offset(horizontal, 0f), lineWidth)
        drawLine(colors.outline, center - Offset(0f, vertical), center + Offset(0f, vertical), lineWidth)
        for (tick in -3..3) {
            if (tick == 0) continue
            val x = center.x + horizontal * tick / 3
            val y = center.y + vertical * tick / 3
            drawLine(colors.outline, Offset(x, center.y - tickSize), Offset(x, center.y + tickSize), lineWidth)
            drawLine(colors.outline, Offset(center.x - tickSize, y), Offset(center.x + tickSize, y), lineWidth)
        }
        drawCircle(if (centered) colors.primary else colors.outline, radius + lineWidth * 2, style = Stroke(lineWidth))
        if (reading != null) {
            val y = center.y - vertical * reading.pitchTenths.plotFraction(PITCH_SCALE_DEGREES)
            val roll = reading.rollTenths
            if (roll == null) {
                drawLine(
                    colors.onSurface,
                    Offset(center.x - radius, y),
                    Offset(center.x + radius, y),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            } else {
                val x = center.x + horizontal * roll.plotFraction(ROLL_SCALE_DEGREES)
                val bubble = Offset(x, y)
                drawCircle(if (centered) colors.primary else colors.onSurface, radius, bubble)
                drawCircle(if (centered) colors.onPrimary else colors.surface, radius * 0.14f, bubble)
            }
        }
    }
}

private fun Int.plotFraction(scale: Float) = (this / (scale * 10f)).coerceIn(-1f, 1f)
