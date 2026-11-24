package dev.pocketinput.ui.pointer

import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.data.SettingsState
import dev.pocketinput.service.RoutedInput
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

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
    onClose: (() -> Unit)?,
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
    val selected = selection ?: calibrationState.calibration?.display
    val display = displays.firstOrNull { it.id == selected } ?: displays.firstOrNull { it.primary } ?: displays.firstOrNull()
    var acrossDisplays by remember(geometry?.sessionId) { mutableStateOf(true) }

    Surface {
        Column(Modifier.fillMaxSize()) {
            if (onClose != null) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.pointer_title), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = onClose) { Text(stringResource(R.string.pointer_back)) }
                }
            }
            when {
                geometry == null || display == null -> PointerLayout {
                    PointerStatusCard(unavailableStatus)
                    OutlinedButton(onClick = onConnect) { Text(stringResource(R.string.connect_title)) }
                }
                manager == null || rotation == null -> PointerStatusCard(PointerStatus.SENSOR_UNAVAILABLE)
                else -> key(geometry.sessionId, display) {
                    PointerControls(
                        transport, settings, geometry, display, anchor, manager, rotation, resumed, calibrationState,
                        onBegin, onCorner, onEnd, onRecenter,
                        onOpenCamera, onOpenOptical, onFocusChangingInput, touchEnabled,
                        acrossDisplays, { acrossDisplays = it },
                        chooseDisplay = { selection = it },
                    )
                }
            }
        }
    }
    if (onClose != null) BackHandler(onBack = onClose)
}
@Composable
private fun PointerControls(
    transport: RoutedInput,
    settings: SettingsState,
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
    onRecenter: (Int, Int) -> Boolean,
    onOpenCamera: (() -> Unit)?,
    onOpenOptical: (() -> Unit)?,
    onFocusChangingInput: () -> Unit,
    touchEnabled: Boolean,
    acrossDisplays: Boolean,
    toggleDisplays: (Boolean) -> Unit,
    chooseDisplay: (Int) -> Unit,
) {
    val models = calibrationState.calibrations
    val calibration = models[display.id]
    val dualAvailable = geometry.multiDisplay && models.size > 1
    val aimDisplays = calibrationState.aimDisplays(geometry.displays, display, dualAvailable && acrossDisplays)
    var run by remember { mutableStateOf<CalibrationRun?>(null) }
    var pending by remember { mutableStateOf<PendingCalibration?>(null) }
    val finishing = calibrationState.restoring || calibrationState.awaiting || pending != null
    var notice by remember { mutableStateOf<PointerNotice?>(null) }
    var cornerIssue by remember(run?.started) { mutableStateOf<PointerCornerCapture.Issue?>(null) }
    var rejectedRay by remember(run?.started) { mutableStateOf<PointerRay?>(null) }
    var centerResidual by remember(run?.started) { mutableStateOf<Int?>(null) }
    var smooth by remember { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var sensorReady by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val samples = remember { PointerSamples() }
    val tracking = remember(aimDisplays, smooth, run == null, finishing, resumed) { RotationPointerTracking(aimDisplays, smooth) }
    var motionStatus by remember(tracking) { mutableStateOf(PointerStatus.VERIFYING) }
    fun discardAim() = transport.cancelAimInput(geometry.sessionId)
    val currentGeometry by rememberUpdatedState(geometry)
    var liveSample by remember(run?.started) { mutableStateOf<PointerSample?>(null) }
    val expected = run
    val target = anchor?.takeIf {
        expected != null && it.revision > expected.afterRevision && it.flags == expected.marker &&
            it.display == display.id && it.x in 0 until display.width && it.y in 0 until display.height
    }
    val center = rememberCenterTarget(expected?.solved, target, liveSample)
    val practice = remember(expected, calibration, display) {
        if (expected?.practiceComplete == true && calibration != null) {
            evaluatePointerPractice(calibration, display, expected.practiceSamples)
        } else null
    }
    val activeCalibration = calibration.takeIf { run == null && !finishing }
    val terminate by rememberUpdatedState {
        if (run != null) {
            run = null
            onEnd(1, 0)
        }
    }
    ObservePointerSamples(
        manager, rotation, resumed, samples,
        onUnavailable = { notice = PointerNotice(R.string.pointer_sensor_unavailable) },
    ) { sample ->
        if (!sensorReady) sensorReady = true
        if (activeCalibration != null && run == null && resumed) {
            tracking.offer(sample, ::discardAim, { exit, entry, freshness, complete ->
                transport.aimHandoff(exit, entry, geometry.sessionId, freshness, complete)
            }) { x, y, monitor, freshness ->
                transport.aimedMotion(x, y, monitor, geometry.sessionId, freshness)
            }
            if (tracking.aim == PointerAim.OUTSIDE) motionStatus = PointerStatus.OUTSIDE
            else if (motionStatus == PointerStatus.OUTSIDE) motionStatus = PointerStatus.VERIFYING
        }
    }
    DisposableEffect(Unit) { onDispose { terminate() } }
    DisposableEffect(tracking) { onDispose { tracking.reset(::discardAim) } }
    LaunchedEffect(resumed) {
        if (!resumed) {
            sensorReady = false
            terminate()
        }
    }
    LaunchedEffect(resumed, tracking) {
        while (resumed) {
            delay(if (run?.isPractice == false) 40 else 200)
            val sample = samples.latest()
            if (sensorReady && sample == null) sensorReady = false
            if (run?.isPractice == false) {
                liveSample = sample
            } else if (run == null) {
                if (sample == null) {
                    tracking.reset(::discardAim)
                }
                tracking.observeReceipt(currentGeometry.appliedAtNanos)
                motionStatus = when {
                    sample != null && tracking.waitsForHeading(sample) -> PointerStatus.HEADING_WAITING
                    tracking.aim == PointerAim.OUTSIDE -> PointerStatus.OUTSIDE
                    else -> {
                        val status = trackingStatus(currentGeometry, tracking.aim, tracking.awaitingReceiptSince, System.nanoTime())
                        if (tracking.atEdge && status == PointerStatus.WORKING) PointerStatus.WORKING_EDGE else status
                    }
                }
            }
        }
    }
    LaunchedEffect(expected?.started) {
        if (expected != null) {
            delay(if (expected.isPractice) 135_000 else 90_000)
            terminate()
            notice = PointerNotice(R.string.pointer_calibration_timeout)
        }
    }
    LaunchedEffect(expected?.marker, target?.revision) {
        if (expected != null && !expected.practiceComplete && target == null) {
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
        tracking.reset(::discardAim)
        transport.releaseAimHold(geometry.sessionId)
        if (onBegin(mode, display.id)) {
            focus.clearFocus()
            keyboard?.hide()
            showSettings = false
            notice = null
            run = CalibrationRun(mode, anchor?.revision ?: 0, SystemClock.elapsedRealtimeNanos())
        } else {
            notice = PointerNotice(R.string.pointer_agent_unavailable)
        }
    }

    fun finish(
        status: Int, residual: Int, next: PointerCalibration?, feedback: PointerNotice,
        reliableHeading: Boolean = run?.reliableHeading == true,
        queued: Boolean = onEnd(status, residual),
    ) {
        if (!queued) {
            notice = PointerNotice(R.string.pointer_agent_unavailable)
            return
        }
        run = null
        notice = feedback
        if (next != null) {
            val proposal = calibrationState.submit(display.id, next, geometry.calibrationAccepted, reliableHeading)
            pending = PendingCalibration(proposal, feedback)
        }
    }

    fun capture(touchTime: Long?) {
        if (expected == null || run !== expected || target == null) return
        val sample = if (touchTime == null) samples.latest() else samples.at(touchTime)
        val measurement = sample?.let { samples.measure(it, beforeTouch = touchTime != null) }
        cornerIssue = null
        rejectedRay = null
        centerResidual = null
        if (measurement == null) {
            notice = PointerNotice(if (sample == null) R.string.pointer_sample_missing else R.string.pointer_capture_steady)
            return
        }
        val (ray, headingReady) = measurement
        notice = null
        if (expected.isPractice) {
            if (onCorner(expected.marker, ray.yawHundredths(), ray.pitchHundredths())) {
                run = expected.copy(
                    afterRevision = target.revision,
                    practiceSamples = expected.practiceSamples + PointerPracticeSample(target.point, ray, headingReady),
                )
            } else {
                finish(1, 0, null, PointerNotice(R.string.pointer_agent_unavailable))
            }
        } else if (expected.mode == 1) {
            val current = calibration ?: return
            val shift = current.correction(ray, target.point)
            if (shift == null) {
                finish(2, 0, null, PointerNotice(R.string.pointer_shift_too_large))
            } else if (onRecenter(shift.x.roundToInt(), shift.y.roundToInt())) {
                finish(
                    0, 0, current.translated(shift), PointerNotice(R.string.pointer_recentered),
                    reliableHeading = headingReady && calibrationState.usesPersistableCalibration(display.id),
                    queued = true,
                )
            } else {
                notice = PointerNotice(R.string.pointer_agent_unavailable)
            }
        } else if (expected.marker < 4) {
            when (val result = checkPointerCorner(expected.rays, expected.points, ray, target.point)) {
                is PointerCornerCapture.Issue -> {
                    cornerIssue = result
                    rejectedRay = ray
                }
                is PointerCornerCapture.Accepted -> if (onCorner(expected.marker, ray.yawHundredths(), ray.pitchHundredths())) {
                    run = expected.copy(
                        afterRevision = target.revision,
                        rays = expected.rays + ray,
                        points = expected.points + target.point,
                        solved = result.model,
                        reliableHeading = expected.reliableHeading && headingReady,
                    )
                } else {
                    finish(1, 0, null, PointerNotice(R.string.pointer_agent_unavailable))
                }
            }
        } else {
            val error = expected.solved?.project(ray)?.distanceTo(target.point)?.takeIf(Double::isFinite)
            val check = centerCheck(error ?: Double.POSITIVE_INFINITY)
            when (check) {
                CenterCheck.ACCEPT -> finish(
                    0, (checkNotNull(error) * 100).roundToInt(), expected.solved, PointerNotice(R.string.pointer_calibrated),
                )
                CenterCheck.WARN, CenterCheck.RETRY -> {
                    rejectedRay = ray
                    notice = when {
                        check == CenterCheck.WARN && error != null -> {
                            centerResidual = (error * 100).roundToInt()
                            PointerNotice(R.string.pointer_center_warning, error)
                        }
                        error != null -> PointerNotice(R.string.pointer_center_retry, error)
                        else -> PointerNotice(R.string.pointer_center_invalid)
                    }
                }
            }
        }
    }

    val status = when {
        calibrationState.restoring -> PointerStatus.RESTORING
        calibrationState.restoreFailed -> PointerStatus.RESTORE_FAILED
        finishing -> PointerStatus.FINISHING
        expected != null -> PointerStatus.CALIBRATING
        calibrationState.proposal != null -> PointerStatus.FINISH_TIMEOUT
        notice?.text == R.string.pointer_sensor_unavailable -> PointerStatus.SENSOR_UNAVAILABLE
        else -> idleRotationPointerStatus(calibration != null, sensorReady && resumed, motionStatus)
    }
    val ready = sensorReady && resumed
    val feedback = notice.takeUnless { finishing || status == PointerStatus.SENSOR_UNAVAILABLE }
    when {
        expected != null -> PointerCalibrationView(
            run = expected,
            display = display,
            liveSample = liveSample,
            target = target,
            center = center,
            opticalControl = geometry.opticalControl,
            sensorReady = ready,
            issue = cornerIssue,
            rejected = rejectedRay,
            notice = feedback,
            acceptCenter = centerResidual?.takeIf { target != null && resumed }?.let { residual ->
                { finish(0, residual, expected.solved, PointerNotice(R.string.pointer_calibrated)) }
            },
            practice = practice,
            applyPractice = {
                if (run === expected && practice?.calibration != null) {
                    finish(
                        0, ((practice.afterError ?: 0.0) * 100).roundToInt().coerceIn(0, 65535),
                        practice.calibration, PointerNotice(R.string.pointer_practice_applied),
                        reliableHeading = practice.headingReady && calibrationState.usesPersistableCalibration(display.id),
                    )
                }
            },
            capture = ::capture,
            restart = { start(0) },
            cancel = {
                if (onEnd(1, 0)) run = null
                else notice = PointerNotice(R.string.pointer_agent_unavailable)
            },
        )
        calibration == null || finishing || calibrationState.restoreFailed -> PointerSetupView(
            status, feedback, calibrationState.saveFailed, finishing, geometry.displays, display, chooseDisplay,
            ready, { start(0) }, calibrationState::retryRestore, onOpenCamera, onOpenOptical,
        )
        else -> {
            val touchSession = geometry.sessionId.takeIf { resumed && touchEnabled && !showSettings } ?: 0
            RotationPointerWorkspace(
                status, showSettings, { showSettings = it },
                pad = { RotationPointerPad(transport, settings, tracking, touchSession, onFocusChangingInput, it) },
            ) {
                status.detail?.let { Text(stringResource(it)) }
                if (feedback != null) PointerNoticeText(feedback)
                if (calibrationState.saveFailed) Text(stringResource(R.string.pointer_save_failed))
                if (calibrationState.isSessionOnly(display.id)) Text(stringResource(R.string.pointer_calibration_session_only))
                if (geometry.displays.size > 1) PointerDisplayChooser(geometry.displays, display, chooseDisplay)
                if (geometry.aimPractice) {
                    Button(onClick = { start(AgentWire.PRACTICE_MODE) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.pointer_practice_title))
                    }
                }
                RotationPointerSettings(
                    ready, dualAvailable, geometry.multiDisplay && geometry.displays.size > 1,
                    acrossDisplays, toggleDisplays, smooth, { smooth = it }, { start(1) }, { start(0) },
                )
                PointerCameraActions(onOpenCamera, onOpenOptical)
            }
        }
    }
}
