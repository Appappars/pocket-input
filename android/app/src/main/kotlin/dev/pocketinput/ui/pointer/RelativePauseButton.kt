package dev.pocketinput.ui.pointer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

@Composable
internal fun RelativePauseButton(
    paused: Boolean,
    held: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    onHoldChanged: (Boolean) -> Unit,
) {
    val toggle by rememberUpdatedState(onToggle)
    val hold by rememberUpdatedState(onHoldChanged)
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val label = stringResource(if (paused) R.string.pointer_relative_resume else R.string.pointer_relative_pause)
    Surface(
        modifier = Modifier.size(48.dp)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent {
                if (!enabled || it.key != Key.Enter && it.key != Key.Spacebar) return@onKeyEvent false
                if (it.type == KeyEventType.KeyUp) toggle()
                true
            }
            .focusable(enabled)
            .semantics {
                contentDescription = label
                role = Role.Button
                if (enabled) onClick {
                    toggle()
                    true
                } else disabled()
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    hold(true)
                    try {
                        val up = waitForUpOrCancellation()
                        if (up != null) {
                            up.consume()
                            if (up.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) toggle()
                        }
                    } finally {
                        hold(false)
                    }
                }
            },
        shape = MaterialTheme.shapes.medium,
        color = if (paused || held) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (paused || held) colors.onPrimaryContainer else colors.onSurface,
        border = if (focused) BorderStroke(2.dp, colors.primary) else null,
    ) {
        val ink = if (!enabled) colors.onSurfaceVariant.copy(alpha = 0.5f)
        else if (paused || held) colors.onPrimaryContainer else colors.onSurface
        Box(contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(20.dp)) {
                if (paused) {
                    val play = Path().apply {
                        moveTo(size.width * 0.28f, size.height * 0.12f)
                        lineTo(size.width * 0.84f, size.height * 0.5f)
                        lineTo(size.width * 0.28f, size.height * 0.88f)
                        close()
                    }
                    drawPath(play, ink)
                } else {
                    val bar = Size(size.width * 0.18f, size.height * 0.7f)
                    drawRect(ink, Offset(size.width * 0.24f, size.height * 0.15f), bar)
                    drawRect(ink, Offset(size.width * 0.58f, size.height * 0.15f), bar)
                }
            }
        }
    }
}
