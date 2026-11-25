package dev.pocketinput.ui.pointer

import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.data.SettingsState
import dev.pocketinput.service.RoutedInput
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
internal fun PointerControls(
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
    onOpenRelative: () -> Unit,
    onCalibrationVisibilityChanged: (Boolean) -> Unit,
) {
    val models = calibrationState.calibrations
    val calibration = models[display.id]
    val dualAvailable = geometry.multiDisplay && models.size > 1
    val aimDisplays = calibrationState.aimDisplays(geometry.displays, display, dualAvailable && acrossDisplays)
    var run by remember { mutableStateOf<CalibrationRun?>(null) }
    var pending by remember { mutableStateOf<PendingCalibration?>(null) }
    var showCompletion by remember { mutableStateOf(false) }
    val practiceReport = remember { PointerPracticeReportState() }
    val awaitingFinish = calibrationState.awaiting || pending?.confirmed(geometry.calibrationAccepted) == true
    val finishing = calibrationState.restoring || awaitingFinish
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
    fun inputSession(): Long = if (resumed && touchEnabled && run == null && pending == null &&
        !calibrationState.restoring && calibrationState.proposal == null && !showSettings && !showCompletion
    ) practiceReport.inputSession(geometry.sessionId) else 0L
    val touchSession = inputSession()
    val tracking = remember(aimDisplays, smooth, touchSession) {
        RotationPointerTracking(aimDisplays, smooth, preferredDisplayId = display.id)
    }
    var motionStatus by remember(tracking) { mutableStateOf(PointerStatus.VERIFYING) }
    fun discardAim() = transport.cancelAimInput(geometry.sessionId)
    fun reportPractice(result: PointerPracticeResult?) = practiceReport.show(result) {
        tracking.reset(::discardAim)
        transport.cancelPointerWheel(geometry.sessionId)
        transport.releaseAimHold(geometry.sessionId)
    }
    val currentGeometry by rememberUpdatedState(geometry)
    var liveSample by remember(run?.started) { mutableStateOf<PointerSample?>(null) }
    val expected = run
    val target = anchor?.takeIf {
        expected != null && it.revision > expected.afterRevision && it.flags == expected.marker &&
            it.display == display.id && it.x in 0 until display.width && it.y in 0 until display.height
    }
    val center = readCenterTarget(expected?.solved, target, liveSample)
    val practiceNeedsHeading = calibrationState.needsReliableHeading(display.id)
    val practiceWaitingForHeading = expected?.isPractice == true && practiceNeedsHeading &&
        sensorReady && liveSample?.headingReady != true
    val practiceAim = if (expected?.isPractice == true && !practiceWaitingForHeading) {
        liveSample?.ray?.let { calibration?.project(it) }
    } else null
    val practice = remember(expected, calibration, display) {
        if (expected?.practiceComplete == true && calibration != null) {
            evaluatePointerPractice(calibration, display, expected.practiceSamples)
        } else null
    }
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
        if (calibration != null && inputSession() != 0L) {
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
            delay(if (run != null) 40 else 200)
            val sample = samples.latest()
            if (sensorReady && sample == null) sensorReady = false
            if (run != null) {
                liveSample = sample
            } else {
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
            showCompletion = !expected.isPractice
        }
    }
    LaunchedEffect(expected?.marker, target?.revision) {
        if (expected != null && !expected.practiceComplete && target == null) {
            delay(8_000)
            terminate()
            notice = PointerNotice(R.string.pointer_marker_timeout)
            showCompletion = !expected.isPractice
        }
    }
    LaunchedEffect(geometry.calibrationAccepted, calibrationState.awaiting, pending) {
        val waiting = pending ?: return@LaunchedEffect
        if (waiting.confirmed(geometry.calibrationAccepted)) {
            notice = waiting.notice
            if (waiting.practice != null) {
                showCompletion = false
                reportPractice(waiting.practice)
            }
            pending = null
        } else if (!calibrationState.awaiting) {
            notice = PointerNotice(R.string.pointer_finish_timeout)
        }
    }

    fun start(mode: Int) {
        tracking.reset(::discardAim)
        transport.releaseAimHold(geometry.sessionId)
        if (onBegin(mode, display.id)) {
            focus.clearFocus()
            keyboard?.hide()
            showSettings = false
            showCompletion = false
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
        practiceResult: PointerPracticeResult? = null,
    ) {
        if (!queued) {
            notice = PointerNotice(R.string.pointer_agent_unavailable)
            return
        }
        showCompletion = run?.isPractice != true || next != null
        run = null
        notice = feedback
        if (next != null) {
            val proposal = calibrationState.submit(display.id, next, geometry.calibrationAccepted, reliableHeading)
            pending = PendingCalibration(proposal, feedback, practiceResult)
        }
    }

    fun finishPractice() {
        if (!resumed || expected?.practiceComplete != true || run !== expected) return
        if (practice == null) {
            finish(2, 0, null, PointerNotice(R.string.pointer_practice_invalid))
            if (run == null) reportPractice(null)
            return
        }
        finish(
            0, (practice.afterError * 100).roundToInt().coerceIn(0, 65535),
            practice.calibration, PointerNotice(R.string.pointer_practice_applied),
            reliableHeading = practice.headingReady && calibrationState.usesPersistableCalibration(display.id),
            practiceResult = practice,
        )
    }

    LaunchedEffect(expected?.practiceComplete) {
        if (expected?.practiceComplete == true) finishPractice()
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
        if (expected.isPractice && practiceNeedsHeading && !headingReady) {
            notice = PointerNotice(R.string.pointer_heading_waiting)
            return
        }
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
    val feedback = notice.takeUnless { finishing || status == PointerStatus.SENSOR_UNAVAILABLE || it?.text == status.detail }
    val reconnect: (() -> Unit)? = if (calibrationState.needsReconnect(geometry.calibrationAccepted)) {
        { reconnectPointerCalibration(transport, geometry.sessionId, calibrationState) }
    } else null
    val displays = geometry.displays.filter { it.width > 1 && it.height > 1 }
    val displayLabel = pointerDisplayLabel(display, displays)
    val sessionOnly = calibration != null && (!calibrationState.absoluteHeading || calibrationState.isSessionOnly(display.id))
    val wizardVisible = expected != null || showCompletion
    val reportVisibility by rememberUpdatedState(onCalibrationVisibilityChanged)
    if (wizardVisible) {
        DisposableEffect(Unit) {
            reportVisibility(true)
            onDispose { reportVisibility(false) }
        }
    }

    fun back() {
        if (run == null) showCompletion = false
        else if (onEnd(1, 0)) run = null
        else notice = PointerNotice(R.string.pointer_agent_unavailable)
    }

    BackHandler(enabled = wizardVisible) { back() }
    when {
        expected != null -> PointerCalibrationView(
            run = expected,
            display = display,
            displayLabel = displayLabel,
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
            practiceAim = practiceAim,
            practiceWaitingForHeading = practiceWaitingForHeading,
            retryPractice = if (expected.practiceComplete && feedback?.text == R.string.pointer_agent_unavailable) {
                ::finishPractice
            } else null,
            capture = ::capture,
            restart = { start(0) },
            cancel = ::back,
        )
        showCompletion -> PointerCalibrationCompletion(
            displayLabel, awaitingFinish, notice, calibrationState.saveFailed, reconnect, ::back,
        )
        else -> {
            val canUsePad = calibration != null && !finishing && !calibrationState.restoreFailed
            val setupAction: @Composable () -> Unit = {
                PointerSetupAction(status, ready, finishing, reconnect, calibrationState::retryRestore) { start(0) }
            }
            RotationPointerWorkspace(
                status = status,
                relative = false,
                onModeChange = { if (it) onOpenRelative() },
                showSettings = showSettings,
                onShowSettings = { showSettings = it },
                displayLabel = displayLabel,
                sessionOnly = sessionOnly,
                pad = { modifier ->
                    if (canUsePad) {
                        RotationPointerPad(transport, settings, tracking, touchSession, ::inputSession, onFocusChangingInput, modifier)
                    } else {
                        PointerSetupPane(modifier, status, ready, feedback, calibrationState.saveFailed, setupAction)
                    }
                },
            ) {
                RotationPointerOptions(
                    status, feedback, calibrationState, sessionOnly, displays, display,
                    chooseDisplay, closeSettings = { showSettings = false },
                    onOpenCamera = onOpenCamera,
                    onOpenOptical = onOpenOptical,
                ) {
                    if (canUsePad) {
                        RotationPointerSettings(
                            ready, dualAvailable, geometry.multiDisplay && displays.size > 1,
                            acrossDisplays, toggleDisplays, smooth, { smooth = it }, { start(1) }, { start(0) },
                            practice = { start(AgentWire.PRACTICE_MODE) }.takeIf { geometry.aimPractice },
                        )
                    } else setupAction()
                }
            }
        }
    }
    PointerPracticeReport(practiceReport)
}
