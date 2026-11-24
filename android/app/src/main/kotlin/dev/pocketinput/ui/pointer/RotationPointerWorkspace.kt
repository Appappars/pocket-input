package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

@Composable
internal fun RotationPointerWorkspace(
    status: PointerStatus,
    showSettings: Boolean,
    onShowSettings: (Boolean) -> Unit,
    pad: @Composable (Modifier) -> Unit,
    options: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(status.title),
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.labelLarge,
                color = if (status == PointerStatus.WORKING || status == PointerStatus.WORKING_EDGE ||
                    status == PointerStatus.WORKING_OUTSIDE) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = { onShowSettings(true) }) { Text(stringResource(R.string.pointer_options)) }
        }
        pad(Modifier.fillMaxWidth().weight(1f))
    }
    if (showSettings) {
        AlertDialog(
            onDismissRequest = { onShowSettings(false) },
            title = { Text(stringResource(R.string.pointer_settings)) },
            text = {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    options()
                }
            },
            confirmButton = {
                TextButton(onClick = { onShowSettings(false) }) { Text(stringResource(R.string.pointer_practice_done)) }
            },
        )
    }
}

@Composable
internal fun PointerSetupView(
    status: PointerStatus,
    notice: PointerNotice?,
    saveFailed: Boolean,
    finishing: Boolean,
    displays: List<PointerDisplay>,
    display: PointerDisplay,
    chooseDisplay: (Int) -> Unit,
    ready: Boolean,
    calibrate: () -> Unit,
    retry: () -> Unit,
    onOpenCamera: (() -> Unit)?,
    onOpenOptical: (() -> Unit)?,
) {
    PointerLayout {
        PointerStatusCard(status)
        if (saveFailed) Text(stringResource(R.string.pointer_save_failed))
        if (notice != null) PointerNoticeText(notice)
        if (status == PointerStatus.RESTORE_FAILED) {
            Button(onClick = retry) { Text(stringResource(R.string.pointer_retry_restore)) }
        } else if (!finishing) {
            if (displays.size > 1) PointerDisplayChooser(displays, display, chooseDisplay)
            Button(
                onClick = calibrate, enabled = ready && status == PointerStatus.CALIBRATE,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text(stringResource(R.string.pointer_calibrate)) }
            PointerCameraActions(onOpenCamera, onOpenOptical)
        }
    }
}

@Composable
internal fun PointerCameraActions(onOpenCamera: (() -> Unit)?, onOpenOptical: (() -> Unit)?) {
    if (onOpenCamera != null) TextButton(onClick = onOpenCamera) { Text(stringResource(R.string.spatial_pointer_title)) }
    if (onOpenOptical != null) TextButton(onClick = onOpenOptical) { Text(stringResource(R.string.optical_pointer_title)) }
}
