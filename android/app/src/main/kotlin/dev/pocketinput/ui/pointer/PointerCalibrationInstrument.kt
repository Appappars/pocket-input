package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

internal fun readCenterTarget(
    model: PointerCalibration?,
    anchor: PointerAnchor?,
    live: PointerSample?,
): PointerCenterTarget? {
    if (model == null || anchor == null) return null
    val point = live?.ray?.let(model::project)?.takeIf { it.x.isFinite() && it.y.isFinite() }
    val check = live?.let { centerCheck(point?.distanceTo(anchor.point) ?: Double.POSITIVE_INFINITY) }
    return PointerCenterTarget(point?.minus(anchor.point), check)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PointerCalibrationInstrument(
    display: PointerDisplay,
    acceptedTargets: List<PointerPoint>,
    target: PointerAnchor?,
    accepted: List<PointerRay>,
    live: PointerSample?,
    rejected: PointerRay?,
    marker: Int,
    center: PointerCenterTarget?,
    opticalControl: Boolean,
    plotHeight: Dp,
    compact: Boolean,
) {
    var showLevel by remember { mutableStateOf(false) }
    var showReadings by remember(marker, showLevel) { mutableStateOf(false) }
    val selector: @Composable () -> Unit = {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = !showLevel,
                onClick = { showLevel = false },
                label = { Text(stringResource(R.string.pointer_calibration_diagram)) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
            FilterChip(
                selected = showLevel,
                onClick = { showLevel = true },
                label = { Text(stringResource(R.string.pointer_level_title)) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!compact) selector()
        if (showLevel) {
            PointerLevel(live?.levelReading(), plotHeight)
        } else {
            PointerTargetDiagram(display, acceptedTargets, target, plotHeight)
        }
        if (compact) selector()
        if (!showLevel) {
            TextButton(onClick = { showReadings = !showReadings }, modifier = Modifier.heightIn(min = 48.dp)) {
                val label = if (showReadings) R.string.pointer_hide_readings else R.string.pointer_show_readings
                Text(stringResource(label))
            }
            if (showReadings) {
                if (center != null) PointerCenterPlot(center, plotHeight)
                else PointerCalibrationMap(display, accepted, live, rejected, marker, opticalControl, plotHeight)
            }
        }
    }
}
