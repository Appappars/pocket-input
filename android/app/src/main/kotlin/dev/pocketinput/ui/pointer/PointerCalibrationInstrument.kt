package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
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
    accepted: List<PointerRay>,
    live: PointerSample?,
    rejected: PointerRay?,
    marker: Int,
    center: PointerCenterTarget?,
    opticalControl: Boolean,
    plotHeight: Dp,
) {
    var showLevel by remember(marker == 4) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!showLevel, { showLevel = false }, { Text(stringResource(R.string.pointer_instrument_aim)) })
            FilterChip(showLevel, { showLevel = true }, { Text(stringResource(R.string.pointer_level_title)) })
        }
        when {
            showLevel -> PointerLevel(live?.levelReading(), plotHeight)
            center != null -> PointerCenterPlot(center, plotHeight)
            else -> PointerCalibrationMap(display, accepted, live, rejected, marker, opticalControl, plotHeight)
        }
    }
}
