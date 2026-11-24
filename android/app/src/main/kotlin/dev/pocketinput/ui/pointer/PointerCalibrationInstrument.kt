package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import dev.pocketinput.R

@Composable
internal fun PointerCalibrationInstrument(
    display: PointerDisplay,
    accepted: List<PointerRay>,
    live: PointerSample?,
    rejected: PointerRay?,
    marker: Int,
    opticalControl: Boolean,
    modifier: Modifier,
) {
    var showLevel by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            FilterChip(!showLevel, { showLevel = false }, { Text(stringResource(R.string.pointer_instrument_aim)) })
            FilterChip(showLevel, { showLevel = true }, { Text(stringResource(R.string.pointer_level_title)) })
        }
        val content = Modifier.fillMaxWidth().weight(1f)
        if (showLevel) {
            PointerLevel(live?.levelReading(), content)
        } else {
            PointerCalibrationMap(display, accepted, live, rejected, marker, opticalControl, content)
        }
    }
}
