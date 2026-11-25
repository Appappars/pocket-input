package dev.pocketinput.ui.pointer

import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.service.RoutedInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun rememberPointerCalibration(
    geometry: PointerGeometry?, transport: RoutedInput?, active: Boolean,
): PointerCalibrationState {
    val context = LocalContext.current
    val hasAbsoluteHeading = remember(context) {
        context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
    }
    val storage = remember(context) { PointerCalibrationStore(context) }
    val profile = geometry?.profile?.takeIf { hasAbsoluteHeading }
    val state = remember(geometry?.sessionId, profile) {
        PointerCalibrationState(geometry?.multiDisplay == true, absoluteHeading = profile != null)
    }
    val proposal = state.proposal
    val accepted = geometry?.calibrationAccepted
    LaunchedEffect(state, proposal, accepted) {
        val previous = state.persistableCalibrations
        if (accepted != null && state.accept(accepted) && profile != null && state.persistableCalibrations != previous) {
            state.recordSave(storage.save(profile.scope, profile.layout, state.persistableCalibrations))
        }
    }
    val attempt = state.restoreAttempt
    LaunchedEffect(state, active, transport, attempt) {
        if (!active || geometry == null || profile == null || transport == null || !state.canRestore) return@LaunchedEffect
        val models = withContext(Dispatchers.IO) {
            storage.load(profile.scope, profile.layout, geometry.displays)
        }
        if (state.restoreAttempt != attempt) return@LaunchedEffect
        if (models.isEmpty()) {
            if (state.beginRestore()) state.completeRestore(emptyMap())
            return@LaunchedEffect
        }
        repeat(40) {
            if (!state.canRestore || state.restoreAttempt != attempt) return@LaunchedEffect
            val queued = transport.restorePointerCalibration(geometry.sessionId, models.keys) { accepted ->
                if (state.restoreAttempt == attempt) {
                    if (accepted) state.completeRestore(models) else state.failRestore()
                }
            }
            if (queued) {
                state.beginRestore()
                return@LaunchedEffect
            }
            delay(100)
        }
        if (state.restoreAttempt == attempt) state.failRestore()
    }
    LaunchedEffect(proposal) {
        if (proposal != null) {
            delay(5_000)
            state.timeout(proposal)
        }
    }
    return state
}

internal data class CalibratedPointer(val display: Int, val model: PointerCalibration)
internal data class PointerNotice(val text: Int, val value: Double? = null)
internal data class PendingCalibration(
    val proposal: PointerCalibrationState.Proposal,
    val notice: PointerNotice,
    val practice: PointerPracticeResult? = null,
) {
    fun confirmed(count: Long) = count > proposal.afterAcceptance
}

internal fun reconnectPointerCalibration(
    transport: RoutedInput, sessionId: Long, calibration: PointerCalibrationState,
) {
    val current = transport.geometry?.takeIf { it.sessionId == sessionId } ?: return
    if (calibration.needsReconnect(current.calibrationAccepted)) transport.retry()
}

internal class PointerCalibrationState(
    private val multiDisplay: Boolean = false,
    val absoluteHeading: Boolean = false,
) {
    data class Proposal(val calibration: CalibratedPointer, val afterAcceptance: Long, val reliableHeading: Boolean)

    private var committed by mutableStateOf<Map<Int, PointerCalibration>>(emptyMap())
    private var restoredDisplayIds by mutableStateOf<Set<Int>>(emptySet())
    var persistableCalibrations by mutableStateOf<Map<Int, PointerCalibration>>(emptyMap())
        private set
    var proposal by mutableStateOf<Proposal?>(null)
        private set
    var awaiting by mutableStateOf(false)
        private set
    var restoring by mutableStateOf(absoluteHeading)
        private set
    var saveFailed by mutableStateOf(false)
        private set
    var restoreFailed by mutableStateOf(false)
        private set
    var reapplySavedFailed by mutableStateOf(false)
        private set
    var restoreAttempt by mutableStateOf(0)
        private set
    private var restoreStarted = false
    private var reapplying = false
    private var savedProfileAvailable by mutableStateOf(false)
    val canRestore get() = restoring && !restoreStarted
    val canReapplySaved get() = absoluteHeading && savedProfileAvailable && !restoring && proposal == null
    val calibrations get() = if (proposal == null) committed else emptyMap()
    val committedDisplayId get() = committed.keys.lastOrNull()

    fun needsReliableHeading(display: Int): Boolean = display in restoredDisplayIds

    fun aimDisplays(displays: List<PointerDisplay>, selected: PointerDisplay, acrossDisplays: Boolean): List<RotationAimDisplay> {
        val models = calibrations
        return displays.mapNotNull { display ->
            if (display != selected && !acrossDisplays) return@mapNotNull null
            models[display.id]?.let { RotationAimDisplay(display, it, needsReliableHeading(display.id)) }
        }
    }

    fun usesPersistableCalibration(display: Int): Boolean =
        committed[display]?.let { it === persistableCalibrations[display] } == true

    fun isSessionOnly(display: Int): Boolean = absoluteHeading && !usesPersistableCalibration(display)

    fun submit(display: Int, calibration: PointerCalibration, afterAcceptance: Long, reliableHeading: Boolean = true): Proposal =
        Proposal(CalibratedPointer(display, calibration), afterAcceptance, reliableHeading).also {
            proposal = it
            awaiting = true
        }

    fun accept(count: Long): Boolean {
        val pending = proposal ?: return false
        if (count <= pending.afterAcceptance) return false
        val (display, model) = pending.calibration
        if (committed[display] !== model) restoredDisplayIds -= display
        val retained = if (multiDisplay) committed - display else emptyMap()
        committed = retained + (display to model)
        if (pending.reliableHeading) {
            val saved = if (multiDisplay) persistableCalibrations - display else emptyMap()
            persistableCalibrations = saved + (display to model)
        }
        if (!multiDisplay) restoredDisplayIds = restoredDisplayIds.intersect(committed.keys)
        proposal = null
        awaiting = false
        return true
    }

    fun beginRestore(): Boolean {
        if (!canRestore) return false
        restoreStarted = true
        return true
    }

    fun recordSave(saved: Boolean) {
        saveFailed = !saved
        if (saved) savedProfileAvailable = true
    }

    fun reapplySaved() {
        if (!canReapplySaved) return
        reapplySavedFailed = false
        reapplying = true
        restoring = true
        restoreAttempt++
    }

    fun completeRestore(models: Map<Int, PointerCalibration>) {
        if (!restoring || !restoreStarted) return
        val restored = models.toMap()
        savedProfileAvailable = restored.isNotEmpty()
        if (reapplying && !savedProfileAvailable) {
            failRestore()
            return
        }
        val keepOtherDisplays = reapplying && multiDisplay
        committed = if (keepOtherDisplays) committed + restored else restored
        persistableCalibrations = restored
        restoredDisplayIds = if (keepOtherDisplays) restoredDisplayIds + restored.keys else restored.keys
        restoreStarted = false
        reapplying = false
        restoring = false
        saveFailed = false
    }

    fun failRestore() {
        if (!restoring) return
        restoring = false
        restoreStarted = false
        if (reapplying) {
            reapplying = false
            reapplySavedFailed = true
        } else {
            restoreFailed = true
        }
    }

    fun retryRestore() {
        if (!restoreFailed) return
        restoreFailed = false
        restoring = true
        restoreAttempt++
    }

    fun timeout(pending: Proposal) {
        if (proposal === pending) awaiting = false
    }

    fun needsReconnect(currentAcceptance: Long): Boolean =
        !awaiting && proposal?.let { currentAcceptance <= it.afterAcceptance } == true

    fun clear() {
        committed = emptyMap()
        persistableCalibrations = emptyMap()
        restoredDisplayIds = emptySet()
        proposal = null
        awaiting = false
        restoreAttempt++
        restoring = absoluteHeading
        restoreStarted = false
        restoreFailed = false
        reapplying = false
        reapplySavedFailed = false
        savedProfileAvailable = false
        saveFailed = false
    }
}

internal data class CalibrationRun(
    val mode: Int,
    val afterRevision: Long,
    val started: Long,
    val rays: List<PointerRay> = emptyList(),
    val points: List<PointerPoint> = emptyList(),
    val solved: PointerCalibration? = null,
    val reliableHeading: Boolean = true,
    val practiceSamples: List<PointerPracticeSample> = emptyList(),
) {
    val isPractice get() = mode == AgentWire.PRACTICE_MODE
    val practiceComplete get() = isPractice && practiceSamples.size == AgentWire.PRACTICE_TARGETS
    val marker: Int get() = when {
        isPractice -> AgentWire.PRACTICE_FIRST_MARKER + practiceSamples.size
        mode == 1 -> 5
        else -> rays.size
    }
}
