package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PointerCalibrationView(
    run: CalibrationRun,
    display: PointerDisplay,
    displayLabel: String,
    liveSample: PointerSample?,
    target: PointerAnchor?,
    center: PointerCenterTarget?,
    opticalControl: Boolean,
    sensorReady: Boolean,
    issue: PointerCornerCapture.Issue?,
    rejected: PointerRay?,
    notice: PointerNotice?,
    acceptCenter: (() -> Unit)?,
    practiceAim: PointerPoint?,
    practiceWaitingForHeading: Boolean,
    retryPractice: (() -> Unit)?,
    capture: (Long?) -> Unit,
    restart: () -> Unit,
    cancel: () -> Unit,
) {
    val stage = when {
        run.practiceComplete -> stringResource(R.string.pointer_practice_title)
        run.isPractice -> stringResource(R.string.pointer_practice_step, run.practiceSamples.size + 1, AgentWire.PRACTICE_TARGETS)
        run.marker < 4 -> stringResource(
            R.string.pointer_capture_step, run.marker + 1, stringResource(pointerCaptureCornerLabel(run.marker)),
        )
        run.marker == 4 -> stringResource(R.string.pointer_center_step)
        else -> stringResource(R.string.pointer_recenter)
    }
    PointerCaptureLayout(
        step = run.marker,
        header = { PointerCalibrationHeader(stage, displayLabel, cancel) },
        guide = {
            if (run.practiceComplete) {
                val status = if (retryPractice == null) R.string.pointer_practice_applying
                else R.string.pointer_practice_apply_failed
                Text(
                    stringResource(status),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else if (run.isPractice) {
                PointerPracticeInstructions(target != null, sensorReady, practiceWaitingForHeading)
            } else {
                PointerMeasurementGuide(run.marker, target != null, sensorReady)
            }
        },
        feedback = {
            if (issue != null) CornerCaptureFeedback(issue)
            if (notice != null) PointerNoticeText(notice)
        },
        secondaryActions = {
            if (!run.practiceComplete || retryPractice != null) {
                FlowRow(Modifier.fillMaxWidth()) {
                    TextButton(onClick = cancel) {
                        Text(stringResource(R.string.pointer_cancel))
                    }
                    if (acceptCenter != null) {
                        TextButton(onClick = acceptCenter) {
                            Text(stringResource(R.string.pointer_center_accept))
                        }
                    } else if (issue == PointerCornerCapture.Issue.InvalidShape ||
                        issue == PointerCornerCapture.Issue.NoHeight || run.marker == 4 && rejected != null
                    ) {
                        TextButton(onClick = restart) {
                            Text(stringResource(R.string.pointer_capture_restart))
                        }
                    }
                }
            }
        },
        instrument = { plotHeight, compact ->
            when {
                run.practiceComplete -> Unit
                run.isPractice -> Box(Modifier.fillMaxWidth().height(plotHeight)) {
                    PointerPracticeBoard(display, run.practiceSamples, target, practiceAim)
                }
                else -> PointerCalibrationInstrument(
                    display, run.points, target, run.rays, liveSample, rejected, run.marker, center, opticalControl,
                    plotHeight, compact,
                )
            }
        },
        primaryAction = {
            if (run.practiceComplete && retryPractice != null) {
                Button(
                    onClick = retryPractice,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(stringResource(R.string.pointer_practice_retry))
                }
            } else if (run.practiceComplete) {
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            } else key(target?.revision) {
                CaptureButton(
                    sensorReady && target != null && !practiceWaitingForHeading,
                    R.string.pointer_capture_fix, capture,
                )
            }
        },
    )
}

@Composable
private fun PointerCalibrationHeader(stage: String, displayLabel: String, back: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = back, modifier = Modifier.size(48.dp)) {
            Icon(painterResource(R.drawable.pi_back), stringResource(R.string.pointer_back), Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {
            heading()
            liveRegion = LiveRegionMode.Polite
        }) {
            Text(stage, style = MaterialTheme.typography.titleMedium)
            Text(displayLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun PointerCalibrationCompletion(
    displayLabel: String,
    waiting: Boolean,
    notice: PointerNotice?,
    saveFailed: Boolean,
    reconnect: (() -> Unit)?,
    back: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val stage = if (waiting) R.string.pointer_waiting_windows else R.string.pointer_calibration_title
        PointerCalibrationHeader(stringResource(stage), displayLabel, back)
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (waiting) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                if (notice != null) PointerNoticeText(notice)
                if (saveFailed) Text(stringResource(R.string.pointer_save_failed))
            }
        }
        if (reconnect != null) {
            PointerReconnectAction(reconnect)
        } else if (!waiting) {
            Button(onClick = back, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Text(stringResource(R.string.pointer_return_to_pointer))
            }
        }
    }
}

@Composable
internal fun PointerNoticeText(notice: PointerNotice) {
    Text(
        if (notice.value != null) stringResource(notice.text, notice.value) else stringResource(notice.text),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
