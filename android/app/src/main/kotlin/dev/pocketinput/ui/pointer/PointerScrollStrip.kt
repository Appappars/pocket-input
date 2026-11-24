package dev.pocketinput.ui.pointer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.data.PointerScrollSide
import dev.pocketinput.data.SettingsState
import dev.pocketinput.ui.trackpad.TrackpadAction
import dev.pocketinput.ui.trackpad.TrackpadSingleFinger
import dev.pocketinput.ui.trackpad.trackpadPointerInput

private val ScrollStripWidth = 54.dp

@Composable
internal fun PointerPadWithScrollStrip(
    sessionId: Long,
    settings: SettingsState,
    onScroll: (Int) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    pad: @Composable (Modifier) -> Unit,
) = key(sessionId) {
    val direction = LocalLayoutDirection.current
    val side = settings.pointerScrollSide
    val layout = remember(side, direction) { PointerScrollStripLayout(side, direction) }
    val currentLayout by rememberUpdatedState(layout)
    var pressedLayout by remember { mutableStateOf<PointerScrollStripLayout?>(null) }
    Row(
        modifier.reserveScrollStripGesture(sessionId, { currentLayout }) { pressedLayout = it },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        key(layout) {
            val strip: @Composable () -> Unit = {
                PointerScrollStrip(
                    sessionId, settings, pressedLayout === layout, onScroll, onCancel,
                    Modifier.width(ScrollStripWidth).fillMaxHeight(),
                )
            }
            if (layout.stripFirst) strip()
            pad(Modifier.weight(1f).fillMaxHeight())
            if (!layout.stripFirst) strip()
        }
    }
}

internal class PointerScrollStripLayout(private val side: PointerScrollSide, direction: LayoutDirection) {
    val stripFirst = (side == PointerScrollSide.LEFT) == (direction == LayoutDirection.Ltr)

    fun contains(x: Float, rowWidth: Int, stripWidth: Int): Boolean =
        x >= 0f && x < rowWidth &&
            if (side == PointerScrollSide.LEFT) x < stripWidth else x >= rowWidth - stripWidth
}

internal class PointerScrollStripGesture {
    private var startLayout: PointerScrollStripLayout? = null
    private var stripContact: Long? = null
    private var layoutChanged = false

    val pressedLayout: PointerScrollStripLayout?
        get() = startLayout.takeIf { stripContact != null && !layoutChanged }

    fun update(layout: PointerScrollStripLayout, downOnStrip: Long?) {
        val start = startLayout ?: layout.also { startLayout = it }
        if (layout !== start) layoutChanged = true
        if (!layoutChanged && stripContact == null) stripContact = downOnStrip
    }

    fun consumes(id: Long): Boolean = layoutChanged || stripContact?.let { id != it } == true
}

private fun Modifier.reserveScrollStripGesture(
    sessionId: Long,
    currentLayout: () -> PointerScrollStripLayout,
    pressed: (PointerScrollStripLayout?) -> Unit,
) = pointerInput(sessionId) {
    if (sessionId == 0L) return@pointerInput
    awaitEachGesture {
        val gesture = PointerScrollStripGesture()
        try {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val layout = currentLayout()
                val width = ScrollStripWidth.roundToPx()
                val down = event.changes.firstOrNull { change ->
                    change.pressed && !change.previousPressed && !change.isConsumed &&
                        layout.contains(change.position.x, size.width, width)
                }
                gesture.update(layout, down?.id?.value)
                pressed(gesture.pressedLayout)
                event.changes.forEach { if (gesture.consumes(it.id.value)) it.consume() }
            } while (event.changes.any { it.pressed })
        } finally {
            pressed(null)
        }
    }
}

@Composable
private fun PointerScrollStrip(
    sessionId: Long,
    settings: SettingsState,
    pressed: Boolean,
    onScroll: (Int) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier,
) {
    val enabled = sessionId != 0L
    var focused by remember { mutableStateOf(false) }
    val density = LocalDensity.current.density
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.pointer_scroll_strip)
    val up = stringResource(R.string.pointer_scroll_up)
    val down = stringResource(R.string.pointer_scroll_down)
    Surface(
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent {
                if (!enabled) return@onKeyEvent false
                val units = when (it.key) {
                    Key.DirectionUp -> 1
                    Key.DirectionDown -> -1
                    else -> return@onKeyEvent false
                }
                if (it.type == KeyEventType.KeyDown) onScroll(units)
                true
            }
            .focusable(enabled)
            .semantics {
                contentDescription = label
                if (enabled) {
                    customActions = listOf(
                        CustomAccessibilityAction(up) {
                            onScroll(1)
                            true
                        },
                        CustomAccessibilityAction(down) {
                            onScroll(-1)
                            true
                        },
                    )
                } else disabled()
            }
            .trackpadPointerInput(settings, density, sessionId, singleFinger = TrackpadSingleFinger.VERTICAL_WHEEL) {
                when (it) {
                    is TrackpadAction.Wheel -> onScroll(it.detents)
                    TrackpadAction.CancelScroll -> onCancel()
                    else -> Unit
                }
            },
        shape = MaterialTheme.shapes.large,
        color = if (pressed) colors.primaryContainer.copy(alpha = 0.84f) else colors.surfaceVariant.copy(alpha = 0.58f),
        border = BorderStroke(if (focused) 2.dp else 1.dp, if (focused) colors.primary else colors.outlineVariant),
    ) {
        Box(contentAlignment = Alignment.Center) {
            val ink = if (pressed) colors.onPrimaryContainer else colors.onSurfaceVariant
            Canvas(Modifier.size(24.dp, 42.dp)) {
                val width = 1.75.dp.toPx()
                val arm = 5.dp.toPx()
                val span = 10.dp.toPx()
                for (sign in listOf(-1f, 1f)) {
                    val tip = center + Offset(0f, sign * (span + arm))
                    val base = center + Offset(0f, sign * span)
                    drawLine(ink, base - Offset(arm, 0f), tip, width, StrokeCap.Round)
                    drawLine(ink, base + Offset(arm, 0f), tip, width, StrokeCap.Round)
                }
                drawLine(ink, center - Offset(0f, 4.dp.toPx()), center + Offset(0f, 4.dp.toPx()), width, StrokeCap.Round)
            }
        }
    }
    DisposableEffect(Unit) { onDispose { if (enabled) onCancel() } }
}
