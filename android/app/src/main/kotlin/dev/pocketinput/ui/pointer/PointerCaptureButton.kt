package dev.pocketinput.ui.pointer

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

@Composable
internal fun CaptureButton(enabled: Boolean, capture: (Long?) -> Unit) {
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
