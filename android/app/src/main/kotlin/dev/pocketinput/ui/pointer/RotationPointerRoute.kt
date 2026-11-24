package dev.pocketinput.ui.pointer

import androidx.compose.runtime.Composable
import dev.pocketinput.service.ControlRoute
import dev.pocketinput.service.RoutedInput

@Composable
internal fun RotationPointerRoute(
    transport: RoutedInput,
    geometry: PointerGeometry?,
    calibration: PointerCalibrationState,
    onOpenCamera: () -> Unit,
    onOpenOptical: () -> Unit,
    onConnect: () -> Unit,
    onClose: () -> Unit,
) {
    fun current() = geometry != null && transport.route == ControlRoute.AGENT &&
        transport.link.sessionId == geometry.sessionId
    PointerScreen(
        geometry = geometry,
        anchor = transport.anchor,
        calibrationState = calibration,
        unavailableStatus = unavailablePointerStatus(transport.link),
        onBegin = { mode, display -> current() && transport.beginCalibration(mode, display) },
        onCorner = { corner, yaw, pitch -> current() && transport.calibrationCorner(corner, yaw, pitch) },
        onEnd = { status, residual -> current() && transport.endCalibration(status, residual) },
        onRecenter = { dx, dy, src -> current() && transport.recenter(dx, dy, src) },
        onMove = { x, y, display, validForMs ->
            geometry != null && current() && transport.aimedMotion(x, y, display, geometry.sessionId, validForMs)
        },
        onClick = { x, y, display, validForMs ->
            geometry != null && current() && transport.aimedClick(x, y, display, geometry.sessionId, validForMs)
        },
        onDiscardAim = { geometry?.let { transport.cancelAimInput(it.sessionId) } },
        onOpenCamera = onOpenCamera.takeIf { geometry?.spatialPointer == true },
        onOpenOptical = onOpenOptical.takeIf { geometry?.opticalReference == true },
        onConnect = onConnect,
        onClose = onClose,
    )
}
