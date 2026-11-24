package dev.pocketinput.ui.pointer.optical

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

internal enum class OpticalControlState(val title: Int, val detail: Int) {
    OBSERVING(R.string.optical_control_observing, R.string.optical_control_show_qr),
    STARTING(R.string.optical_control_starting, R.string.optical_control_keep_qr),
    TRACKING(R.string.optical_control_tracking, R.string.optical_control_aim),
    OUTSIDE(R.string.optical_control_outside, R.string.optical_control_aim_on_screen),
    LOST(R.string.optical_control_lost, R.string.optical_control_find_qr),
    SENDING(R.string.optical_control_sending, R.string.optical_control_aim),
    CONFIRMED(R.string.optical_control_confirmed, R.string.optical_control_aim),
    NO_CONFIRMATION(R.string.optical_control_no_confirmation, R.string.optical_control_diagnostics),
}

@Composable
internal fun OpticalControlPanel(
    state: OpticalControlState,
    canStart: Boolean,
    canClick: Boolean,
    showClickHint: Boolean,
    onStart: () -> Unit,
    onClick: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val observing = state == OpticalControlState.OBSERVING
    val confirmed = state == OpticalControlState.CONFIRMED
    val detail = when {
        observing && canStart -> R.string.optical_control_observing_ready
        showClickHint -> R.string.optical_control_fix_aim
        else -> state.detail
    }
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
            },
            shape = MaterialTheme.shapes.medium,
            color = if (confirmed) colors.primaryContainer else colors.surfaceContainerHigh,
            contentColor = if (confirmed) colors.onPrimaryContainer else colors.onSurface,
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(state.title), style = type.titleMedium)
                Text(stringResource(detail), style = type.bodyMedium)
            }
        }
        val action = Modifier.heightIn(min = 56.dp)
        if (observing) {
            Button(onStart, action.fillMaxWidth(), enabled = canStart) {
                Text(stringResource(R.string.optical_control_start), textAlign = TextAlign.Center)
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick, action.weight(1f), enabled = canClick) {
                    Text(stringResource(R.string.pointer_click), textAlign = TextAlign.Center)
                }
                OutlinedButton(onStop, action.weight(1f)) {
                    Text(stringResource(R.string.optical_control_stop), textAlign = TextAlign.Center)
                }
            }
        }
    }
}
