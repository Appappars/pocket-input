package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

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
    practice: PointerPracticeResult?,
    applyPractice: () -> Unit,
    capture: (Long?) -> Unit,
    restart: () -> Unit,
    cancel: () -> Unit,
) {
    val improved = run.practiceComplete && practice?.calibration != null
    PointerCaptureLayout(
        instructions = {
            if (run.practiceComplete) {
                Text(stringResource(R.string.pointer_practice_result), style = MaterialTheme.typography.titleLarge)
            } else if (run.isPractice) {
                PointerPracticeInstructions(run.practiceSamples.size, target != null, sensorReady)
            } else {
                PointerMeasurementGuide(run.marker, target != null, sensorReady)
            }
            if (issue != null) CornerCaptureFeedback(issue)
            if (notice != null) PointerNoticeText(notice)
            if (!run.practiceComplete || improved) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = cancel) {
                        Text(stringResource(if (improved) R.string.pointer_practice_keep_action else R.string.pointer_cancel))
                    }
                    if (acceptCenter != null) {
                        TextButton(onClick = acceptCenter, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.pointer_center_accept), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    } else if (issue == PointerCornerCapture.Issue.InvalidShape ||
                        issue == PointerCornerCapture.Issue.NoHeight || run.marker == 4 && rejected != null
                    ) {
                        TextButton(onClick = restart, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.pointer_capture_restart), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        instrument = {
            when {
                run.practiceComplete -> PointerPracticeSummary(practice)
                run.isPractice -> PointerPracticeBoard(display, run.practiceSamples, target)
                else -> PointerCalibrationInstrument(
                    display, run.rays, liveSample, rejected, run.marker, center, opticalControl, Modifier.fillMaxSize(),
                )
            }
        },
        primaryAction = {
            if (run.practiceComplete) {
                Button(
                    onClick = if (improved) applyPractice else cancel,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(stringResource(if (improved) R.string.pointer_practice_apply else R.string.pointer_practice_done))
                }
            } else key(target?.revision) {
                val label = if (run.mode == 1) R.string.pointer_recenter_at_marker else R.string.pointer_record_aim
                CaptureButton(sensorReady && target != null, label, capture)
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
