package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PointerCalibrationView(
    run: CalibrationRun,
    display: PointerDisplay,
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
    PointerCaptureLayout(
        step = run.marker,
        guide = {
            if (run.practiceComplete) {
                val status = if (retryPractice == null) R.string.pointer_practice_applying
                else R.string.pointer_practice_apply_failed
                Text(
                    stringResource(status),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else if (run.isPractice) {
                PointerPracticeInstructions(run.practiceSamples.size, target != null, sensorReady, practiceWaitingForHeading)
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
        instrument = { plotHeight ->
            when {
                run.practiceComplete -> Unit
                run.isPractice -> Box(Modifier.fillMaxWidth().height(plotHeight)) {
                    PointerPracticeBoard(display, run.practiceSamples, target, practiceAim)
                }
                else -> PointerCalibrationInstrument(
                    display, run.rays, liveSample, rejected, run.marker, center, opticalControl, plotHeight,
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
                val label = if (run.mode == 1) R.string.pointer_recenter_at_marker else R.string.pointer_record_aim
                CaptureButton(sensorReady && target != null && !practiceWaitingForHeading, label, capture)
            }
        },
    )
}

@Composable
internal fun PointerNoticeText(notice: PointerNotice) {
    Text(
        if (notice.value != null) stringResource(notice.text, notice.value) else stringResource(notice.text),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
