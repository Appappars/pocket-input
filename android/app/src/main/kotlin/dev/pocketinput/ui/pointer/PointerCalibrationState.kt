package dev.pocketinput.ui.pointer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

@Composable
internal fun rememberPointerCalibration(geometry: PointerGeometry?): PointerCalibrationState {
    val state = remember(geometry?.sessionId) { PointerCalibrationState(geometry?.multiDisplay == true) }
    val proposal = state.proposal
    val accepted = geometry?.calibrationAccepted
    LaunchedEffect(proposal, accepted) {
        if (accepted != null) state.accept(accepted)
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

internal class PointerCalibrationState(private val multiDisplay: Boolean = false) {
    data class Proposal(val calibration: CalibratedPointer, val afterAcceptance: Long)

    private var committed by mutableStateOf<Map<Int, PointerCalibration>>(emptyMap())
    var proposal by mutableStateOf<Proposal?>(null)
        private set
    var awaiting by mutableStateOf(false)
        private set
    val calibrations get() = if (proposal == null) committed else emptyMap()
    val calibration get() = calibrations.entries.lastOrNull()?.let { CalibratedPointer(it.key, it.value) }

    fun submit(display: Int, calibration: PointerCalibration, afterAcceptance: Long): Proposal =
        Proposal(CalibratedPointer(display, calibration), afterAcceptance).also {
            proposal = it
            awaiting = true
        }

    fun accept(count: Long) {
        val pending = proposal ?: return
        if (count > pending.afterAcceptance) {
            val (display, model) = pending.calibration
            val retained = if (multiDisplay) committed - display else emptyMap()
            committed = retained + (display to model)
            proposal = null
            awaiting = false
        }
    }

    fun timeout(pending: Proposal) {
        if (proposal === pending) awaiting = false
    }

    fun clear() {
        committed = emptyMap()
        proposal = null
        awaiting = false
    }
}

internal data class CalibrationRun(
    val mode: Int,
    val afterRevision: Long,
    val started: Long,
    val rays: List<PointerRay> = emptyList(),
    val points: List<PointerPoint> = emptyList(),
    val solved: PointerCalibration? = null,
) {
    val marker: Int get() = if (mode == 1) 5 else rays.size
}
