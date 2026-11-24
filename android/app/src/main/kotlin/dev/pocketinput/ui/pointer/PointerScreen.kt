package dev.pocketinput.ui.pointer

import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.pocketinput.R
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
internal fun PointerScreen(
    geometry: PointerGeometry?,
    anchor: PointerAnchor?,
    calibrationState: PointerCalibrationState,
    onBegin: (mode: Int, display: Int) -> Boolean,
    onCorner: (corner: Int, yaw: Int, pitch: Int) -> Boolean,
    onEnd: (status: Int, residual: Int) -> Boolean,
    onRecenter: (dx: Int, dy: Int, src: Int) -> Boolean,
    onMove: (x: Int, y: Int, display: Int) -> Boolean,
    onClick: (x: Int, y: Int, display: Int) -> Boolean,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(SensorManager::class.java) }
    val rotation = remember(manager) { manager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val displays = geometry?.displays.orEmpty().filter { it.width > 1 && it.height > 1 }
    var selection by remember(geometry?.sessionId) {
        mutableStateOf(
            calibrationState.proposal?.calibration?.display ?: calibrationState.calibration?.display
                ?: displays.firstOrNull { it.primary }?.id,
        )
    }
    val display = displays.firstOrNull { it.id == selection } ?: displays.firstOrNull { it.primary } ?: displays.firstOrNull()

    Surface {
        PointerLayout {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.pointer_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onClose) { Text(stringResource(R.string.pointer_back)) }
            }
            when {
                manager == null || rotation == null -> Text(stringResource(R.string.pointer_sensor_unavailable))
                geometry == null || display == null -> Text(stringResource(R.string.pointer_agent_unavailable))
                else -> key(geometry.sessionId, display) {
                    PointerControls(
                        geometry, display, anchor, manager, rotation, resumed, calibrationState,
                        onBegin, onCorner, onEnd, onRecenter, onMove, onClick,
                        chooseDisplay = { selection = it },
                    )
                }
            }
        }
    }
    BackHandler(onBack = onClose)
}

@Composable
private fun PointerControls(
    geometry: PointerGeometry,
    display: PointerDisplay,
    anchor: PointerAnchor?,
    manager: SensorManager,
    rotation: Sensor,
    resumed: Boolean,
    calibrationState: PointerCalibrationState,
    onBegin: (Int, Int) -> Boolean,
    onCorner: (Int, Int, Int) -> Boolean,
    onEnd: (Int, Int) -> Boolean,
    onRecenter: (Int, Int, Int) -> Boolean,
    onMove: (Int, Int, Int) -> Boolean,
    onClick: (Int, Int, Int) -> Boolean,
    chooseDisplay: (Int) -> Unit,
) {
    val calibration = calibrationState.calibration?.takeIf { it.display == display.id }?.model
    var run by remember { mutableStateOf<CalibrationRun?>(null) }
    var pending by remember { mutableStateOf<PendingCalibration?>(null) }
    val finishing = calibrationState.awaiting || pending != null
    var notice by remember { mutableStateOf<PointerNotice?>(null) }
    var smooth by remember { mutableStateOf(true) }
    var sensorReady by remember { mutableStateOf(false) }
    val samples = remember { PointerSamples() }
    val filter = remember(calibration, smooth, run, pending, resumed) { PointerFilter() }
    val motion = remember(calibration, smooth, run, pending, resumed) { PointerMotion() }
    var aim by remember(motion) { mutableStateOf(PointerAim.WAITING) }
    var level by remember(run?.started) { mutableStateOf<PointerLevelReading?>(null) }
    val expected = run
    val target = anchor?.takeIf {
        expected != null && it.revision > expected.afterRevision && it.flags == expected.marker &&
            it.display == display.id && it.x in 0 until display.width && it.y in 0 until display.height
    }
    val activeCalibration = calibration.takeIf { run == null && !finishing }
    val terminate by rememberUpdatedState {
        if (run != null) {
            run = null
            onEnd(1, 0)
        }
    }
    val handleSample by rememberUpdatedState<(PointerSample) -> Unit> { sample ->
        samples.add(sample)
        if (!sensorReady) sensorReady = true
        if (activeCalibration != null) {
            val ray = if (smooth) filter.update(sample.ray, sample.atNanos) else sample.ray
            motion.offer(activeCalibration.project(ray), sample.atNanos, display, onMove)
        }
    }
    DisposableEffect(manager, rotation, resumed) {
        val listener = PointerSensor { handleSample(it) }
        val registered = resumed && manager.registerListener(listener, rotation, 5_000, 0)
        if (resumed && !registered) notice = PointerNotice(R.string.pointer_sensor_unavailable)
        onDispose {
            if (registered) manager.unregisterListener(listener)
            samples.clear()
        }
    }
    DisposableEffect(Unit) { onDispose { terminate() } }
    LaunchedEffect(resumed) {
        if (!resumed) {
            sensorReady = false
            terminate()
        }
    }
    LaunchedEffect(resumed, motion) {
        while (resumed) {
            delay(if (run != null) 40 else 200)
            val sample = samples.latest()
            if (sensorReady && sample == null) sensorReady = false
            if (run != null) {
                level = sample?.let { reading -> PointerLevelReading(reading.levelDegrees?.let { (it * 10).roundToInt() }) }
            }
            aim = motion.aim
        }
    }
    LaunchedEffect(expected?.started) {
        if (expected != null) {
            delay(90_000)
            terminate()
            notice = PointerNotice(R.string.pointer_calibration_timeout)
        }
    }
    LaunchedEffect(expected?.marker, target?.revision) {
        if (expected != null && target == null) {
            delay(8_000)
            terminate()
            notice = PointerNotice(R.string.pointer_marker_timeout)
        }
    }
    LaunchedEffect(geometry.calibrationAccepted, calibrationState.awaiting, pending) {
        val waiting = pending ?: return@LaunchedEffect
        if (geometry.calibrationAccepted > waiting.proposal.afterAcceptance) {
            notice = waiting.notice
            pending = null
        } else if (!calibrationState.awaiting) {
            pending = null
            notice = null
        }
    }

    fun start(mode: Int) {
        if (onBegin(mode, display.id)) {
            notice = null
            run = CalibrationRun(mode, anchor?.revision ?: 0, SystemClock.elapsedRealtimeNanos())
        } else {
            notice = PointerNotice(R.string.pointer_agent_unavailable)
        }
    }

    fun finish(status: Int, residual: Int, next: PointerCalibration?, feedback: PointerNotice) {
        val queued = onEnd(status, residual)
        run = null
        notice = if (queued) feedback else PointerNotice(R.string.pointer_agent_unavailable)
        if (queued && next != null) {
            val proposal = calibrationState.submit(display.id, next, geometry.calibrationAccepted)
            pending = PendingCalibration(proposal, feedback)
        }
    }

    fun capture(touchTime: Long?) {
        if (expected == null || target == null) return
        val sample = if (touchTime == null) samples.latest() else samples.at(touchTime)
        val ray = sample?.ray
        if (ray == null) {
            notice = PointerNotice(R.string.pointer_sample_missing)
            return
        }
        notice = null
        if (expected.mode == 1) {
            val current = calibration ?: return
            val shift = current.correction(ray, target.point)
            if (shift == null) {
                finish(2, 0, null, PointerNotice(R.string.pointer_shift_too_large))
            } else if (onRecenter(shift.x.roundToInt(), shift.y.roundToInt(), 255)) {
                finish(0, 0, current.translated(shift), PointerNotice(R.string.pointer_recentered))
            } else {
                finish(1, 0, null, PointerNotice(R.string.pointer_agent_unavailable))
            }
        } else if (expected.marker < 4) {
            val rays = expected.rays + ray
            val points = expected.points + target.point
            val solved = if (rays.size == 4) PointerCalibration.fit(rays, points) else null
            if (rays.size == 4 && solved == null) {
                finish(2, 0, null, PointerNotice(R.string.pointer_corners_invalid))
            } else if (onCorner(expected.marker, ray.yawHundredths(), ray.pitchHundredths())) {
                run = expected.copy(afterRevision = target.revision, rays = rays, points = points, solved = solved)
            } else {
                finish(1, 0, null, PointerNotice(R.string.pointer_agent_unavailable))
            }
        } else {
            val error = expected.solved?.project(ray)?.distanceTo(target.point) ?: Double.POSITIVE_INFINITY
            val residual = (error.coerceAtMost(655.35) * 100).roundToInt()
            when {
                error <= 5.0 -> finish(0, residual, expected.solved, PointerNotice(R.string.pointer_calibrated))
                error <= 40.0 -> finish(2, residual, null, PointerNotice(R.string.pointer_center_retry, error.roundToInt()))
                else -> finish(2, residual, null, PointerNotice(R.string.pointer_center_invalid))
            }
        }
    }

    if (geometry.displays.size > 1 && run == null && !finishing) {
        PointerDisplayChooser(geometry.displays, display, chooseDisplay)
    }
    val instructions = when {
        finishing -> stringResource(R.string.pointer_finishing)
        expected != null && target == null -> stringResource(R.string.pointer_waiting_marker)
        expected?.marker == 5 -> stringResource(R.string.pointer_aim_recenter)
        expected?.marker == 4 -> stringResource(R.string.pointer_aim_center)
        expected != null -> stringResource(R.string.pointer_aim_corner, expected.marker + 1)
        calibrationState.proposal != null -> stringResource(R.string.pointer_finish_timeout)
        calibration == null -> stringResource(R.string.pointer_setup)
        else -> stringResource(R.string.pointer_ready)
    }
    Text(
        instructions,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    val trackingStatus = when {
        !resumed || finishing || expected != null -> null
        !sensorReady && notice?.text != R.string.pointer_sensor_unavailable -> R.string.pointer_sensor_waiting
        activeCalibration == null -> null
        aim == PointerAim.OUTSIDE -> R.string.pointer_outside_monitor
        aim == PointerAim.REJECTED -> R.string.pointer_motion_rejected
        geometry.feedback == PointerFeedback.NEEDS_CALIBRATION -> R.string.pointer_windows_needs_calibration
        geometry.feedback == PointerFeedback.CALIBRATING -> R.string.pointer_finishing
        geometry.feedback == PointerFeedback.MOVEMENT_APPLIED -> R.string.pointer_movement_applied
        geometry.feedback == PointerFeedback.READY || aim == PointerAim.WAITING -> R.string.pointer_first_movement
        else -> R.string.pointer_motion_queued
    }
    if (trackingStatus != null) {
        Text(
            stringResource(trackingStatus),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    val feedback = notice.takeUnless { finishing }
    if (feedback != null) {
        Text(
            if (feedback.value != null) stringResource(feedback.text, feedback.value) else stringResource(feedback.text),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    when {
        finishing -> Unit
        expected != null -> {
            PointerLevel(level, Modifier.layoutId(PointerLevelSlot))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CaptureButton(sensorReady && resumed && target != null, ::capture)
                TextButton(onClick = terminate) { Text(stringResource(R.string.pointer_cancel)) }
            }
        }
        else -> {
            val ready = sensorReady && resumed
            if (calibration == null) {
                Button(onClick = { start(0) }, enabled = ready, modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
                    Text(stringResource(R.string.pointer_calibrate))
                }
            } else {
                Button(
                    enabled = ready,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 88.dp),
                    onClick = {
                        val position = motion.clickPosition()
                        notice = when {
                            position == null -> PointerNotice(R.string.pointer_aim_at_screen)
                            !onClick(position.first, position.second, display.id) -> PointerNotice(R.string.pointer_agent_unavailable)
                            else -> null
                        }
                    },
                ) { Text(stringResource(R.string.pointer_click)) }
                OutlinedButton(
                    onClick = { start(1) },
                    enabled = ready,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.pointer_recenter)) }
                TextButton(onClick = { start(0) }, enabled = ready) {
                    Text(stringResource(R.string.pointer_recalibrate))
                }
            }
            val smoothingLabel = stringResource(R.string.pointer_smoothing)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(smoothingLabel, modifier = Modifier.weight(1f))
                Switch(
                    checked = smooth,
                    onCheckedChange = { smooth = it },
                    modifier = Modifier.semantics { contentDescription = smoothingLabel },
                )
            }
        }
    }
}

@Composable
private fun CaptureButton(enabled: Boolean, capture: (Long?) -> Unit) {
    val touch = remember { TouchTime() }
    Button(
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 88.dp).pointerInput(enabled) {
            if (enabled) awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                // Motion events use uptime, while sensor samples include time spent asleep.
                touch.at = SystemClock.elapsedRealtimeNanos() - (SystemClock.uptimeMillis() - down.uptimeMillis) * 1_000_000
                if (waitForUpOrCancellation(PointerEventPass.Initial) == null) touch.at = null
            }
        },
        onClick = {
            capture(touch.at)
            touch.at = null
        },
    ) { Text(stringResource(R.string.pointer_record_aim)) }
}

private class TouchTime(var at: Long? = null)

private data class CalibrationRun(
    val mode: Int,
    val afterRevision: Long,
    val started: Long,
    val rays: List<PointerRay> = emptyList(),
    val points: List<PointerPoint> = emptyList(),
    val solved: PointerCalibration? = null,
) {
    val marker: Int get() = if (mode == 1) 5 else rays.size
}

private data class PointerNotice(val text: Int, val value: Int? = null)
private data class PendingCalibration(val proposal: PointerCalibrationState.Proposal, val notice: PointerNotice)
