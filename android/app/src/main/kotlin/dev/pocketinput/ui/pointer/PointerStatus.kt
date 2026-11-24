package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.hid.LinkCause
import dev.pocketinput.hid.LinkSnapshot

internal enum class PointerStatus(val title: Int, val detail: Int? = null) {
    DISCONNECTED(R.string.pointer_status_disconnected, R.string.pointer_agent_unavailable),
    LOCKED(R.string.pointer_status_locked, R.string.pointer_status_unlock),
    BLE(R.string.pointer_status_ble, R.string.pointer_status_use_rfcomm),
    UNAVAILABLE(R.string.pointer_status_unavailable, R.string.pointer_status_check_windows),
    WINDOWS_ERROR(R.string.pointer_status_windows_error, R.string.pointer_status_check_windows),
    SENSOR_UNAVAILABLE(R.string.pointer_status_sensor_unavailable, R.string.pointer_sensor_unavailable),
    SENSOR_WAITING(R.string.pointer_status_sensor_waiting, R.string.pointer_sensor_waiting),
    RELATIVE_ACTIVE(R.string.pointer_relative_active, R.string.pointer_relative_hint),
    RELATIVE_PAUSED(R.string.pointer_relative_paused, R.string.pointer_relative_hint),
    HEADING_WAITING(R.string.pointer_status_heading_waiting, R.string.pointer_heading_waiting),
    CALIBRATE(R.string.pointer_status_calibrate, R.string.pointer_setup),
    CALIBRATING(R.string.pointer_status_calibrating),
    RESTORING(R.string.pointer_status_restoring),
    RESTORE_FAILED(R.string.pointer_status_restore_failed),
    FINISHING(R.string.pointer_status_finishing, R.string.pointer_finishing),
    FINISH_TIMEOUT(R.string.pointer_status_finish_timeout, R.string.pointer_finish_timeout),
    OUTSIDE(R.string.pointer_status_outside, R.string.pointer_outside_monitor),
    REJECTED(R.string.pointer_status_rejected, R.string.pointer_motion_rejected),
    VERIFYING(R.string.pointer_status_verifying, R.string.pointer_ready),
    SENDING(R.string.pointer_status_sending, R.string.pointer_motion_queued),
    NO_RECEIPT(R.string.pointer_status_no_receipt, R.string.pointer_status_check_windows),
    WORKING(R.string.pointer_status_working, R.string.pointer_movement_applied),
    WORKING_EDGE(R.string.pointer_status_working, R.string.pointer_edge_motion),
    WORKING_OUTSIDE(R.string.pointer_status_working, R.string.pointer_status_confirmed_outside),
}

internal fun idleRotationPointerStatus(
    calibrated: Boolean,
    sensorReady: Boolean,
    motionStatus: PointerStatus,
): PointerStatus = when {
    !calibrated -> PointerStatus.CALIBRATE
    !sensorReady -> PointerStatus.SENSOR_WAITING
    else -> motionStatus
}

internal fun unavailablePointerStatus(link: LinkSnapshot): PointerStatus = when {
    link.cause == LinkCause.AGENT_INJECT -> PointerStatus.WINDOWS_ERROR
    (link.agentBlocked ?: 0) > 0 -> PointerStatus.LOCKED
    link.agentMedium == AgentWire.BLE && link.isConnected -> PointerStatus.BLE
    link.isConnected -> PointerStatus.UNAVAILABLE
    else -> PointerStatus.DISCONNECTED
}

internal fun trackingStatus(
    geometry: PointerGeometry,
    aim: PointerAim,
    awaitingReceiptSince: Long?,
    now: Long,
): PointerStatus {
    if (aim == PointerAim.OUTSIDE) {
        return if (geometry.feedback == PointerFeedback.MOVEMENT_APPLIED) {
            PointerStatus.WORKING_OUTSIDE
        } else PointerStatus.OUTSIDE
    }
    if (aim == PointerAim.REJECTED) return PointerStatus.REJECTED
    val appliedAt = geometry.appliedAtNanos
    if (geometry.liveFeedback && awaitingReceiptSince != null) {
        if (now - awaitingReceiptSince >= 2_000_000_000L) return PointerStatus.NO_RECEIPT
        if (appliedAt == null || now - appliedAt >= 750_000_000L) return PointerStatus.VERIFYING
    }
    return when {
        geometry.feedback == PointerFeedback.MOVEMENT_APPLIED && aim == PointerAim.QUEUED -> PointerStatus.WORKING
        geometry.feedback == null && aim == PointerAim.QUEUED -> PointerStatus.SENDING
        else -> PointerStatus.VERIFYING
    }
}

@Composable
internal fun PointerStatusCard(status: PointerStatus) {
    val colors = MaterialTheme.colorScheme
    val working = status == PointerStatus.WORKING || status == PointerStatus.WORKING_EDGE ||
        status == PointerStatus.WORKING_OUTSIDE
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (working) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (working) colors.onPrimaryContainer else colors.onSurface,
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(status.title), style = MaterialTheme.typography.titleMedium)
            status.detail?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
