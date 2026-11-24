package dev.pocketinput.ui.workspace

import androidx.compose.runtime.Composable
import dev.pocketinput.data.SettingsState
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.ui.keyboard.KeyboardScreen
import dev.pocketinput.ui.pointer.PointerCalibrationState
import dev.pocketinput.ui.pointer.RotationPointerRoute
import dev.pocketinput.ui.trackpad.TrackpadScreen

@Composable
internal fun WorkspaceContent(
    mode: WorkspaceMode,
    transport: RoutedInput,
    settings: SettingsState,
    calibration: PointerCalibrationState,
    showPointerKeyboard: Boolean,
    onLayoutChange: (String) -> Unit,
    onRelativePointerChange: (Boolean) -> Unit,
    onOpenCamera: () -> Unit,
    onOpenOptical: () -> Unit,
    onConnect: () -> Unit,
) {
    when (mode) {
        WorkspaceMode.BOARD -> TrackpadScreen(transport, settings)
        WorkspaceMode.INPUT -> KeyboardScreen(transport, settings, onLayoutChange)
        WorkspaceMode.POINTER -> KeyboardScreen(
            transport = transport,
            settings = settings,
            onLayoutChange = onLayoutChange,
            showEditor = showPointerKeyboard,
        ) { onFocusChangingInput, touchEnabled ->
            RotationPointerRoute(
                transport, settings, transport.geometry, calibration,
                onOpenCamera, onOpenOptical, onConnect, onFocusChangingInput, touchEnabled,
                onRelativePointerChange,
            )
        }
    }
}
