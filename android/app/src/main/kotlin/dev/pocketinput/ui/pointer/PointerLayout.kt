package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

internal object PointerLevelSlot

@Composable
internal fun PointerLayout(content: @Composable () -> Unit) {
    val minimumLevelHeight = with(LocalDensity.current) { (288 * fontScale.coerceAtLeast(1f)).dp }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Layout(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight).padding(20.dp),
            content = content,
        ) { children, constraints ->
            val rowConstraints = constraints.copy(minWidth = 0, minHeight = 0)
            val level = children.indexOfFirst { it.layoutId == PointerLevelSlot }
            val rows = children.mapIndexed { index, row -> if (index == level) null else row.measure(rowConstraints) }
            val gap = 16.dp.roundToPx()
            val controlsHeight = rows.sumOf { it?.height ?: 0 } + gap * (rows.size - 1).coerceAtLeast(0)
            val instrument = children.getOrNull(level)?.let { gauge ->
                val height = maxOf(minimumLevelHeight.roundToPx(), constraints.minHeight - controlsHeight)
                gauge.measure(rowConstraints.copy(minHeight = height, maxHeight = height))
            }
            val height = constraints.constrainHeight(controlsHeight + (instrument?.height ?: 0))
            layout(constraints.maxWidth, height) {
                var y = 0
                for (row in rows) {
                    val placeable = row ?: checkNotNull(instrument)
                    placeable.placeRelative(0, y)
                    y += placeable.height + gap
                }
            }
        }
    }
}
