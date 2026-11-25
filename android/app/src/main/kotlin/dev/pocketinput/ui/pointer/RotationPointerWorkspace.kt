package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

@Composable
internal fun RotationPointerWorkspace(
    status: PointerStatus,
    relative: Boolean,
    onModeChange: (Boolean) -> Unit,
    showSettings: Boolean,
    onShowSettings: (Boolean) -> Unit,
    displayLabel: String? = null,
    sessionOnly: Boolean = false,
    absoluteEnabled: Boolean = true,
    quickControl: (@Composable () -> Unit)? = null,
    pad: @Composable (Modifier) -> Unit,
    options: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val statusLabel: @Composable (Modifier) -> Unit = { modifier ->
        Text(
            text = stringResource(status.title),
            modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = type.labelLarge,
            color = if (status == PointerStatus.WORKING || status == PointerStatus.WORKING_EDGE ||
                status == PointerStatus.WORKING_OUTSIDE || status == PointerStatus.RELATIVE_ACTIVE) colors.primary
            else colors.onSurface,
        )
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val fontScale = LocalDensity.current.fontScale
        val compact = maxHeight < 196.dp * fontScale.coerceIn(1f, 1.5f)
        val useAimingIcon = compact || maxWidth < 300.dp * fontScale
        val showModes = !compact || maxHeight >= 230.dp
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    if (compact) {
                        statusLabel(Modifier)
                    } else {
                        Text(stringResource(R.string.pointer_title), style = type.titleLarge, modifier = Modifier.semantics { heading() })
                    }
                    if (!compact && displayLabel != null) {
                        Text(displayLabel, style = type.bodySmall, color = colors.onSurfaceVariant)
                        if (sessionOnly) {
                            Text(stringResource(R.string.pointer_session_monitor), style = type.labelSmall, color = colors.onSurfaceVariant)
                        }
                    }
                }
                if (useAimingIcon) {
                    IconButton(onClick = { onShowSettings(true) }) {
                        Icon(painterResource(R.drawable.pi_target), stringResource(R.string.pointer_aiming))
                    }
                } else {
                    TextButton(onClick = { onShowSettings(true) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(painterResource(R.drawable.pi_target), null, Modifier.size(18.dp))
                        Text(stringResource(R.string.pointer_aiming), Modifier.padding(start = 6.dp))
                    }
                }
                if (compact) quickControl?.invoke()
            }
            if (showModes) PointerModeSelector(relative, absoluteEnabled, onModeChange)
            if (!compact) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    statusLabel(Modifier.weight(1f))
                    quickControl?.invoke()
                }
            }
            pad(Modifier.fillMaxWidth().weight(1f))
        }
        if (showSettings) {
            AlertDialog(
                onDismissRequest = { onShowSettings(false) },
                title = { Text(stringResource(R.string.pointer_aiming)) },
                text = {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (compact && displayLabel != null) {
                            Text(displayLabel, style = type.bodyMedium)
                            if (sessionOnly) Text(stringResource(R.string.pointer_session_monitor), style = type.bodySmall)
                        }
                        if (!showModes) PointerModeSelector(relative, absoluteEnabled, onModeChange)
                        options()
                    }
                },
                confirmButton = {
                    TextButton(onClick = { onShowSettings(false) }) { Text(stringResource(R.string.pointer_practice_done)) }
                },
            )
        }
    }
}

@Composable
private fun PointerModeSelector(relative: Boolean, absoluteEnabled: Boolean, onModeChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PointerModeOption(R.string.pointer_absolute_mode, !relative, absoluteEnabled, { onModeChange(false) }, Modifier.weight(1f))
        PointerModeOption(R.string.pointer_relative_mode, relative, true, { onModeChange(true) }, Modifier.weight(1f))
    }
}

@Composable
private fun PointerModeOption(label: Int, selected: Boolean, enabled: Boolean, onSelect: () -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.heightIn(min = 48.dp).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = when {
            !enabled -> colors.onSurface.copy(alpha = 0.38f)
            selected -> colors.onPrimaryContainer
            else -> colors.onSurfaceVariant
        },
    ) {
        Box(Modifier.padding(horizontal = 8.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun PointerSetupPane(
    modifier: Modifier,
    status: PointerStatus,
    ready: Boolean,
    notice: PointerNotice?,
    saveFailed: Boolean,
    action: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier) {
        val actionFirst = maxHeight < 250.dp * LocalDensity.current.fontScale
        PointerLayout(Modifier.fillMaxSize()) {
            if (actionFirst) action()
            status.detail?.let { Text(stringResource(it)) }
            if (status == PointerStatus.CALIBRATE && !ready) Text(stringResource(R.string.pointer_sensor_waiting))
            if (notice != null) PointerNoticeText(notice)
            if (saveFailed) Text(stringResource(R.string.pointer_save_failed))
            if (!actionFirst) action()
        }
    }
}

@Composable
internal fun PointerSetupAction(
    status: PointerStatus,
    ready: Boolean,
    finishing: Boolean,
    reconnect: (() -> Unit)?,
    retry: () -> Unit,
    calibrate: () -> Unit,
) {
    if (reconnect != null) {
        PointerReconnectAction(reconnect)
    } else if (status == PointerStatus.RESTORE_FAILED) {
        Button(onClick = retry, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.pointer_retry_restore))
        }
    } else if (!finishing) {
        Button(
            onClick = calibrate,
            enabled = ready && status == PointerStatus.CALIBRATE,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) { Text(stringResource(R.string.pointer_calibrate)) }
    }
}

@Composable
internal fun PointerReconnectAction(onReconnect: () -> Unit) {
    Button(onClick = onReconnect, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
        Text(stringResource(R.string.pointer_reconnect_agent))
    }
}

@Composable
internal fun RotationPointerOptions(
    status: PointerStatus,
    feedback: PointerNotice?,
    calibration: PointerCalibrationState,
    sessionOnly: Boolean,
    displays: List<PointerDisplay>,
    display: PointerDisplay,
    onChooseDisplay: (Int) -> Unit,
    closeSettings: () -> Unit,
    onOpenCamera: (() -> Unit)?,
    onOpenOptical: (() -> Unit)?,
    calibrationActions: @Composable () -> Unit,
) {
    status.detail?.let { Text(stringResource(it)) }
    if (feedback != null) PointerNoticeText(feedback)
    if (calibration.saveFailed) Text(stringResource(R.string.pointer_save_failed))
    if (sessionOnly && calibration.absoluteHeading) Text(stringResource(R.string.pointer_calibration_session_only))
    SavedPointerCalibrationAction(calibration) {
        closeSettings()
        calibration.reapplySaved()
    }
    if (displays.size > 1) PointerDisplayChooser(displays, display) {
        closeSettings()
        onChooseDisplay(it)
    }
    calibrationActions()
    PointerCameraActions(onOpenCamera, onOpenOptical)
}

@Composable
internal fun SavedPointerCalibrationAction(calibration: PointerCalibrationState, onApply: () -> Unit) {
    if (calibration.reapplySavedFailed) Text(stringResource(R.string.pointer_reapply_failed))
    if (calibration.canReapplySaved) {
        TextButton(onClick = onApply) { Text(stringResource(R.string.pointer_reapply_saved)) }
    }
}

@Composable
internal fun PointerCameraActions(onOpenCamera: (() -> Unit)?, onOpenOptical: (() -> Unit)?) {
    if (onOpenCamera != null) TextButton(onClick = onOpenCamera) { Text(stringResource(R.string.spatial_pointer_title)) }
    if (onOpenOptical != null) TextButton(onClick = onOpenOptical) { Text(stringResource(R.string.optical_pointer_title)) }
}
