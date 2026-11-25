package dev.pocketinput.ui.pointer

import android.hardware.SensorManager
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.pocketinput.R
import dev.pocketinput.data.SettingsState
import dev.pocketinput.service.RoutedInput

@Composable
internal fun PointerScreen(
    transport: RoutedInput,
    settings: SettingsState,
    geometry: PointerGeometry?,
    anchor: PointerAnchor?,
    calibrationState: PointerCalibrationState,
    unavailableStatus: PointerStatus,
    onBegin: (mode: Int, display: Int) -> Boolean,
    onCorner: (corner: Int, yaw: Int, pitch: Int) -> Boolean,
    onEnd: (status: Int, residual: Int) -> Boolean,
    onRecenter: (dx: Int, dy: Int) -> Boolean,
    onOpenCamera: (() -> Unit)?,
    onOpenOptical: (() -> Unit)?,
    onConnect: () -> Unit,
    onFocusChangingInput: () -> Unit,
    touchEnabled: Boolean,
    onOpenRelative: () -> Unit,
    onCalibrationVisibilityChanged: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(SensorManager::class.java) }
    val rotation = remember(manager, calibrationState.absoluteHeading) { manager.pointerRotation(calibrationState.absoluteHeading) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val displays = geometry?.displays.orEmpty().filter { it.width > 1 && it.height > 1 }
    var selection by remember(geometry?.sessionId) { mutableStateOf<Int?>(null) }
    val selected = selection ?: calibrationState.committedDisplayId
    val display = displays.firstOrNull { it.id == selected } ?: displays.firstOrNull { it.primary } ?: displays.firstOrNull()
    var acrossDisplays by remember(geometry?.sessionId) { mutableStateOf(true) }

    Surface {
        when {
            geometry == null || display == null || manager == null || rotation == null -> {
                val hasDisplay = geometry != null && display != null
                val status = if (hasDisplay) PointerStatus.SENSOR_UNAVAILABLE else unavailableStatus
                var showSettings by remember { mutableStateOf(false) }
                RotationPointerWorkspace(
                    status = status,
                    relative = false,
                    onModeChange = { if (it) onOpenRelative() },
                    showSettings = showSettings,
                    onShowSettings = { showSettings = it },
                    displayLabel = display?.let { pointerDisplayLabel(it, displays) },
                    pad = { modifier ->
                        PointerLayout(modifier) {
                            status.detail?.let { Text(stringResource(it)) }
                            if (!hasDisplay) OutlinedButton(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.connect_title))
                            }
                        }
                    },
                ) {
                    status.detail?.let { Text(stringResource(it)) }
                    SavedPointerCalibrationAction(calibrationState, calibrationState::reapplySaved)
                    PointerCameraActions(onOpenCamera, onOpenOptical)
                }
            }
            else -> key(transport, geometry.sessionId, display) {
                PointerControls(
                    transport, settings, geometry, display, anchor, manager, rotation, resumed, calibrationState,
                    onBegin, onCorner, onEnd, onRecenter,
                    onOpenCamera, onOpenOptical, onFocusChangingInput, touchEnabled,
                    acrossDisplays, { acrossDisplays = it },
                    chooseDisplay = { selection = it }, onOpenRelative = onOpenRelative,
                    onCalibrationVisibilityChanged = onCalibrationVisibilityChanged,
                )
            }
        }
    }
}
