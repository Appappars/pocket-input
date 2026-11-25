package dev.pocketinput.ui.pointer

import android.hardware.SensorManager
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import dev.pocketinput.service.ControlRoute
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.ui.trackpad.trackpadSwipe
import kotlinx.coroutines.delay

@Composable
internal fun RelativePointerRoute(
    transport: RoutedInput,
    settings: SettingsState,
    calibration: PointerCalibrationState,
    touchEnabled: Boolean,
    onFocusChangingInput: () -> Unit,
    onConnect: () -> Unit,
    absoluteEnabled: Boolean,
    onOpenCamera: (() -> Unit)?,
    onOpenOptical: (() -> Unit)?,
    onCalibratedMode: () -> Unit,
) {
    val link = transport.link
    val available = transport.route == ControlRoute.AGENT && link.isConnected && link.sessionId != 0L &&
        (link.agentBlocked ?: 0) == 0
    val sessionId = link.sessionId.takeIf { available } ?: 0L
    val calibrating = transport.geometry?.feedback == PointerFeedback.CALIBRATING
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(SensorManager::class.java) }
    val rotation = remember(manager) { manager.pointerRotation(false) ?: manager.pointerRotation(true) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var paused by remember(transport, sessionId) { mutableStateOf(true) }
    var held by remember(transport, sessionId) { mutableStateOf(false) }
    var sensorReady by remember(transport, sessionId) { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    val motion = remember(sessionId, settings.sensitivity) { PointerRelativeMotion(settings.sensitivity) }
    val samples = remember(sessionId) { PointerSamples() }

    fun stopMotion() {
        motion.reset()
        if (sessionId != 0L) transport.cancelRelativePointerMotion(sessionId)
    }

    DisposableEffect(lifecycle, motion, transport) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (!resumed) {
                paused = true
                held = false
                sensorReady = false
                stopMotion()
                if (sessionId != 0L) transport.cancelRelativePointerButtons(sessionId)
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            stopMotion()
        }
    }

    val readyForInput = resumed && sessionId != 0L && !calibrating && touchEnabled && !showSettings
    LaunchedEffect(readyForInput) {
        if (!readyForInput) stopMotion()
    }
    if (manager != null && rotation != null) {
        ObservePointerSamples(manager, rotation, resumed && sessionId != 0L, samples, onUnavailable = { sensorReady = false }) {
            sensorReady = true
            if (readyForInput && resumed && !showSettings && !paused && !held) {
                motion.offer(it) { dx, dy, remaining -> transport.relativePointerMotion(dx, dy, sessionId, remaining) }
            }
        }
    }
    LaunchedEffect(resumed, sessionId) {
        while (resumed && sessionId != 0L) {
            delay(120)
            if (sensorReady && samples.latest() == null) {
                sensorReady = false
                stopMotion()
            }
        }
    }

    val status = when {
        sessionId == 0L -> unavailablePointerStatus(link)
        calibrating -> PointerStatus.CALIBRATING
        rotation == null -> PointerStatus.SENSOR_UNAVAILABLE
        paused || held || !readyForInput -> PointerStatus.RELATIVE_PAUSED
        !sensorReady -> PointerStatus.SENSOR_WAITING
        else -> PointerStatus.RELATIVE_ACTIVE
    }

    RotationPointerWorkspace(
        status = status,
        relative = true,
        absoluteEnabled = absoluteEnabled,
        onModeChange = { if (!it) onCalibratedMode() },
        showSettings = showSettings,
        onShowSettings = {
            stopMotion()
            showSettings = it
        },
        quickControl = {
            RelativePauseButton(
                paused = paused,
                held = held,
                enabled = readyForInput && rotation != null,
                onToggle = {
                    stopMotion()
                    paused = !paused
                },
                onHoldChanged = {
                    stopMotion()
                    held = it
                },
            )
        },
        pad = {
            RelativePointerPad(transport, settings, if (readyForInput) sessionId else 0L, onFocusChangingInput, it)
        },
    ) {
        Text(stringResource(R.string.pointer_relative_hint))
        if (absoluteEnabled) {
            SavedPointerCalibrationAction(calibration) {
                calibration.reapplySaved()
                onCalibratedMode()
            }
        } else {
            Text(stringResource(R.string.pointer_absolute_needs_classic))
        }
        status.detail?.takeUnless { it == R.string.pointer_relative_hint }?.let { Text(stringResource(it)) }
        PointerCameraActions(onOpenCamera, onOpenOptical)
        if (sessionId == 0L) {
            OutlinedButton(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.connect_title))
            }
        }
    }
}

@Composable
private fun RelativePointerPad(
    transport: RoutedInput,
    settings: SettingsState,
    sessionId: Long,
    onFocusChangingInput: () -> Unit,
    modifier: Modifier,
) {
    val wheel = { vertical: Int -> transport.pointerWheel(0, vertical, false, sessionId, validForMs = 120) }
    val cancelWheel = { transport.cancelPointerWheel(sessionId) }
    val cancelButtons = {
        transport.cancelRelativePointerButtons(sessionId)
        transport.releaseAimHold(sessionId)
    }
    DisposableEffect(sessionId, transport) {
        onDispose { if (sessionId != 0L) cancelButtons() }
    }
    PointerPadWithScrollStrip(sessionId, settings, wheel, cancelWheel, modifier) { pad ->
        PointerTouchSurface(
            settings = settings,
            sessionId = sessionId,
            onTap = { button ->
                transport.relativePointerTap(button, sessionId).also { if (it) onFocusChangingInput() }
            },
            onHold = { pressed, delivered ->
                transport.relativePointerHold(pressed, sessionId, delivered).also {
                    if (it && pressed) onFocusChangingInput()
                }
            },
            onCancelHold = { cancelButtons() },
            onWheel = { horizontal, vertical -> transport.pointerWheel(horizontal, vertical, false, sessionId) },
            onZoom = { units -> transport.pointerWheel(0, units, true, sessionId) },
            onCancelScroll = cancelWheel,
            onSwipe = {
                onFocusChangingInput()
                transport.trackpadSwipe(it, sessionId)
            },
            modifier = pad,
        )
    }
}
