package dev.pocketinput.ui.pointer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

internal enum class SpatialPointerStatus(val title: Int, val detail: Int? = null) {
    UNAVAILABLE(R.string.spatial_pointer_unavailable_title, R.string.spatial_pointer_unavailable_detail),
    PERMISSION_REQUIRED(R.string.spatial_pointer_permission_title, R.string.spatial_pointer_permission_detail),
    CHECKING(R.string.spatial_pointer_checking),
    INSTALL_REQUIRED(R.string.spatial_pointer_install_title, R.string.spatial_pointer_install_detail),
    UNSUPPORTED(R.string.spatial_pointer_unsupported_title, R.string.spatial_pointer_unsupported_detail),
    CAMERA_ERROR(R.string.spatial_pointer_camera_error_title, R.string.spatial_pointer_camera_error_detail),
    IDLE(R.string.spatial_pointer_idle_title, R.string.spatial_pointer_idle_detail),
    CALIBRATION_TIMEOUT(R.string.spatial_pointer_timeout_title, R.string.spatial_pointer_timeout_detail),
    WAITING_FOR_TARGET(R.string.spatial_pointer_waiting_title, R.string.spatial_pointer_waiting_detail),
    SCANNING_TARGET(R.string.spatial_pointer_scanning_title, R.string.spatial_pointer_scanning_detail),
    WAITING_FOR_CONFIRMATION(
        R.string.spatial_pointer_calibration_confirm_title, R.string.spatial_pointer_calibration_confirm_detail,
    ),
    TRACKING(R.string.spatial_pointer_tracking_title, R.string.spatial_pointer_tracking_detail),
    TRACKING_PAUSED(R.string.spatial_pointer_tracking_lost_title, R.string.spatial_pointer_tracking_lost_detail),
    SENDING(R.string.spatial_pointer_sending_title, R.string.spatial_pointer_sending_detail),
    WINDOWS_CONFIRMED(R.string.spatial_pointer_confirmed_title, R.string.spatial_pointer_confirmed_detail),
    WINDOWS_NO_RECEIPT(R.string.spatial_pointer_no_receipt_title, R.string.spatial_pointer_no_receipt_detail),
    OUTSIDE(R.string.spatial_pointer_outside_title, R.string.spatial_pointer_outside_detail),
    WINDOWS_UNAVAILABLE(
        R.string.spatial_pointer_windows_unavailable_title, R.string.spatial_pointer_windows_unavailable_detail,
    ),
}

@Composable
internal fun SpatialPointerScreen(
    status: SpatialPointerStatus,
    preview: (@Composable (Modifier) -> Unit)?,
    displays: List<PointerDisplay>,
    selectedDisplay: PointerDisplay?,
    canClick: Boolean,
    onStart: () -> Unit,
    onClick: () -> Unit,
    onBack: () -> Unit,
    onSelectDisplay: (Int) -> Unit,
    onRequestPermission: () -> Unit,
    onInstall: () -> Unit,
    onCancelCalibration: () -> Unit,
    onOpenOptical: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    Surface(modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.spatial_pointer_title),
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                )
                TextButton(onClick = onBack) { Text(stringResource(R.string.pointer_back)) }
            }
            SpatialPointerBody(
                status, preview, displays, selectedDisplay, onSelectDisplay, Modifier.weight(1f).fillMaxWidth(),
            )
            SpatialPointerActions(
                status, selectedDisplay != null, canClick, onStart, onClick, onRequestPermission, onInstall,
                onCancelCalibration,
            )
            if (status == SpatialPointerStatus.UNSUPPORTED && onOpenOptical != null) {
                Button(onOpenOptical, Modifier.fillMaxWidth()) { Text(stringResource(R.string.optical_pointer_title)) }
            }
        }
    }
}

@Composable
private fun SpatialPointerBody(
    status: SpatialPointerStatus,
    preview: (@Composable (Modifier) -> Unit)?,
    displays: List<PointerDisplay>,
    selectedDisplay: PointerDisplay?,
    onSelectDisplay: (Int) -> Unit,
    modifier: Modifier,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier) {
        val hasRoomForPreview = preview != null && maxHeight >= (288 * fontScale).dp
        val compactPreviewHeight = (maxHeight * 0.60f).coerceIn(112.dp, 232.dp)
        val scroll = rememberScrollState()
        Column(
            modifier = Modifier.fillMaxSize().then(
                if (hasRoomForPreview) Modifier else Modifier.verticalScroll(scroll),
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (preview != null) {
                val viewport = if (hasRoomForPreview) Modifier.weight(1f) else Modifier.height(compactPreviewHeight)
                SpatialPreview(preview, viewport)
            }
            SpatialStatusCard(status)
            if ((status == SpatialPointerStatus.IDLE || status == SpatialPointerStatus.CALIBRATION_TIMEOUT) &&
                displays.size > 1 && selectedDisplay != null
            ) {
                PointerDisplayChooser(displays, selectedDisplay, onSelectDisplay)
            }
        }
    }
}

@Composable
private fun SpatialStatusCard(status: SpatialPointerStatus) {
    val colors = MaterialTheme.colorScheme
    val confirmed = status == SpatialPointerStatus.WINDOWS_CONFIRMED
    Surface(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            liveRegion = LiveRegionMode.Polite
        },
        shape = MaterialTheme.shapes.medium,
        color = if (confirmed) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (confirmed) colors.onPrimaryContainer else colors.onSurface,
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(status.title), style = MaterialTheme.typography.titleMedium)
            status.detail?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun SpatialPreview(preview: @Composable (Modifier) -> Unit, modifier: Modifier) {
    val description = stringResource(R.string.spatial_pointer_preview)
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, maxHeight)
        Box(Modifier.size(side).background(MaterialTheme.colorScheme.scrim).semantics {
            contentDescription = description
        }) {
            preview(Modifier.matchParentSize())
            Canvas(Modifier.align(Alignment.Center).size(42.dp)) {
                val gap = 3.dp.toPx()
                val reach = 15.dp.toPx()
                val left = center - Offset(reach, 0f)
                val right = center + Offset(reach, 0f)
                val top = center - Offset(0f, reach)
                val bottom = center + Offset(0f, reach)
                fun crosshair(color: Color, width: Float) {
                    drawLine(color, left, center - Offset(gap, 0f), width, StrokeCap.Round)
                    drawLine(color, center + Offset(gap, 0f), right, width, StrokeCap.Round)
                    drawLine(color, top, center - Offset(0f, gap), width, StrokeCap.Round)
                    drawLine(color, center + Offset(0f, gap), bottom, width, StrokeCap.Round)
                }
                crosshair(Color.Black, 4.dp.toPx())
                crosshair(Color.White, 2.dp.toPx())
            }
        }
    }
}

@Composable
private fun SpatialPointerActions(
    status: SpatialPointerStatus,
    hasDisplay: Boolean,
    canClick: Boolean,
    onStart: () -> Unit,
    onClick: () -> Unit,
    onRequestPermission: () -> Unit,
    onInstall: () -> Unit,
    onCancelCalibration: () -> Unit,
) {
    val primary = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    when (status) {
        SpatialPointerStatus.IDLE, SpatialPointerStatus.CALIBRATION_TIMEOUT -> Button(onStart, primary, enabled = hasDisplay) {
            Text(stringResource(R.string.spatial_pointer_start))
        }
        SpatialPointerStatus.PERMISSION_REQUIRED -> Button(onRequestPermission, primary) {
            Text(stringResource(R.string.spatial_pointer_allow_camera))
        }
        SpatialPointerStatus.INSTALL_REQUIRED -> Button(onInstall, primary) {
            Text(stringResource(R.string.spatial_pointer_install))
        }
        SpatialPointerStatus.CAMERA_ERROR -> Button(onInstall, primary) {
            Text(stringResource(R.string.spatial_pointer_retry))
        }
        SpatialPointerStatus.WAITING_FOR_TARGET, SpatialPointerStatus.SCANNING_TARGET,
        SpatialPointerStatus.WAITING_FOR_CONFIRMATION,
        -> OutlinedButton(onCancelCalibration, Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.pointer_cancel))
        }
        SpatialPointerStatus.TRACKING, SpatialPointerStatus.SENDING, SpatialPointerStatus.WINDOWS_CONFIRMED,
        SpatialPointerStatus.OUTSIDE, SpatialPointerStatus.TRACKING_PAUSED, SpatialPointerStatus.WINDOWS_NO_RECEIPT,
        -> Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Button(onClick, primary.heightIn(min = 64.dp), enabled = canClick) {
                Text(stringResource(R.string.pointer_click))
            }
            TextButton(onCancelCalibration) { Text(stringResource(R.string.spatial_pointer_restart)) }
        }
        SpatialPointerStatus.UNAVAILABLE, SpatialPointerStatus.CHECKING, SpatialPointerStatus.UNSUPPORTED,
        SpatialPointerStatus.WINDOWS_UNAVAILABLE,
        -> Unit
    }
}
