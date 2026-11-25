package dev.pocketinput.ui.pointer

import androidx.compose.runtime.Composable
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.data.SettingsState
import dev.pocketinput.service.ControlRoute
import dev.pocketinput.service.RoutedInput

@Composable
internal fun RotationPointerRoute(
    transport: RoutedInput,
    settings: SettingsState,
    geometry: PointerGeometry?,
    calibration: PointerCalibrationState,
    onOpenCamera: () -> Unit,
    onOpenOptical: () -> Unit,
    onConnect: () -> Unit,
    onFocusChangingInput: () -> Unit,
    touchEnabled: Boolean,
    onRelativePointerChange: (Boolean) -> Unit,
    onCalibrationVisibilityChanged: (Boolean) -> Unit,
) {
    val link = transport.link
    val ble = transport.route == ControlRoute.AGENT && link.isConnected && link.agentMedium == AgentWire.BLE
    if (settings.relativePointer || ble) {
        RelativePointerRoute(
            transport, settings, calibration, touchEnabled, onFocusChangingInput, onConnect,
            absoluteEnabled = !ble,
            onOpenCamera = onOpenCamera.takeIf { geometry?.spatialPointer == true },
            onOpenOptical = onOpenOptical.takeIf { geometry?.opticalReference == true },
            onCalibratedMode = { onRelativePointerChange(false) },
        )
        return
    }
    fun current() = geometry != null && transport.route == ControlRoute.AGENT &&
        transport.link.isConnected && transport.link.sessionId == geometry.sessionId
    PointerScreen(
        transport = transport,
        settings = settings,
        geometry = geometry,
        anchor = transport.anchor,
        calibrationState = calibration,
        unavailableStatus = unavailablePointerStatus(transport.link),
        onBegin = { mode, display -> current() && transport.beginCalibration(mode, display, geometry?.sessionId) },
        onCorner = { corner, yaw, pitch -> current() && transport.calibrationCorner(corner, yaw, pitch) },
        onEnd = { status, residual -> current() && transport.endCalibration(status, residual, geometry?.sessionId) },
        onRecenter = { dx, dy -> geometry?.sessionId?.let { transport.finishRecentering(dx, dy, it) } == true },
        onOpenCamera = onOpenCamera.takeIf { geometry?.spatialPointer == true },
        onOpenOptical = onOpenOptical.takeIf { geometry?.opticalReference == true },
        onConnect = onConnect,
        onFocusChangingInput = onFocusChangingInput,
        touchEnabled = touchEnabled,
        onOpenRelative = { onRelativePointerChange(true) },
        onCalibrationVisibilityChanged = onCalibrationVisibilityChanged,
    )
}
