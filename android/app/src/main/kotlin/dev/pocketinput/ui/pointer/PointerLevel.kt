package dev.pocketinput.ui.pointer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

internal data class PointerLevelReading(val tenths: Int?)

private const val SCALE_LIMIT_DEGREES = 15
private const val LEVEL_ZONE_TENTHS = 5
private val ScaleInset = 36.dp
private val ScaleLabels = listOf("−${SCALE_LIMIT_DEGREES}°", "0°", "+${SCALE_LIMIT_DEGREES}°")

internal fun pointerRollDegrees(rightUp: Double, screenUp: Double): Double? {
    val projection = hypot(rightUp, screenUp)
    // Near vertical aim, gravity has too little projection onto the plane across the phone.
    if (!projection.isFinite() || projection < 0.17) return null
    return atan2(rightUp, abs(screenUp)) * 180 / PI
}

@Composable
internal fun PointerLevel(reading: PointerLevelReading?, modifier: Modifier = Modifier) {
    val tenths = reading?.tenths
    val level = tenths != null && tenths in -LEVEL_ZONE_TENTHS..LEVEL_ZONE_TENTHS
    val status = when {
        reading == null -> R.string.pointer_sensor_waiting
        tenths == null -> R.string.pointer_level_vertical
        level -> R.string.pointer_level_aligned
        tenths < 0 -> R.string.pointer_level_left_high
        else -> R.string.pointer_level_right_high
    }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val label = stringResource(R.string.pointer_level)
    Surface(
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
    ) {
        BoxWithConstraints {
            val boundedHeight = constraints.hasBoundedHeight
            val compact = boundedHeight && maxHeight < 148.dp
            val compactLabel = if (compact) Modifier.semantics { text = AnnotatedString(label) } else Modifier
            Column(
                modifier = compactLabel.padding(horizontal = 16.dp, vertical = if (compact) 10.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
            ) {
                if (!compact) Text(label, style = type.labelLarge, color = colors.onSurfaceVariant)
                Column(
                    modifier = if (boundedHeight) Modifier.weight(1f) else Modifier.height(92.dp),
                ) {
                    LevelScale(tenths, level, Modifier.weight(1f))
                    Row(
                        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                        horizontalArrangement = Arrangement.Absolute.SpaceBetween,
                    ) {
                        for (mark in ScaleLabels) {
                            Text(
                                mark,
                                modifier = Modifier.width(ScaleInset * 2),
                                color = colors.onSurfaceVariant,
                                style = type.labelSmall,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(status),
                        modifier = Modifier.weight(1f),
                        color = if (level) colors.primary else colors.onSurface,
                        style = if (tenths == null) type.bodySmall else type.titleMedium,
                    )
                    if (tenths != null) {
                        Text(
                            stringResource(R.string.pointer_level_degrees, tenths / 10f),
                            style = type.titleMedium.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LevelScale(tenths: Int?, level: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier.fillMaxWidth()) {
        if (size.height <= 0f || size.width <= 0f) return@Canvas
        val radius = minOf(32.dp.toPx(), size.height * 0.34f, size.width / 8)
        val extent = (center.x - ScaleInset.toPx()).coerceAtLeast(0f)
        drawLine(
            colors.outline,
            Offset(center.x - extent, center.y),
            Offset(center.x + extent, center.y),
            strokeWidth = 1.dp.toPx(),
        )
        for (tick in -3..3) {
            val x = center.x + extent * tick / 3
            val isCenter = tick == 0
            val tickHeight = if (isCenter) size.height * 0.47f else 5.dp.toPx()
            drawLine(
                if (isCenter && level) colors.primary else colors.outline,
                Offset(x, center.y - tickHeight),
                Offset(x, center.y + tickHeight),
                strokeWidth = if (isCenter) 2.dp.toPx() else 1.dp.toPx(),
            )
        }
        if (tenths != null) {
            val fraction = (tenths / (SCALE_LIMIT_DEGREES * 10f)).coerceIn(-1f, 1f)
            val bubble = Offset(center.x + extent * fraction, center.y)
            drawCircle(if (level) colors.primary else colors.onSurface, radius, bubble)
            drawCircle(if (level) colors.onPrimary else colors.surface, radius * 0.13f, bubble)
        }
    }
}
