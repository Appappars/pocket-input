package dev.pocketinput.ui.trackpad

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.pocketinput.R
import dev.pocketinput.data.SettingsState
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.hid.LinkState

private const val BUTTON_LEFT = 1
private const val BUTTON_RIGHT = 2
private const val CURSOR_STEP = 24

@Composable
internal fun TrackpadSurface(
    transport: RoutedInput,
    settings: SettingsState,
    modifier: Modifier = Modifier,
    leftLatched: Boolean = false,
    leftHeld: Boolean = leftLatched,
    onLeftHold: ((Boolean) -> Unit)? = null,
    onLeftHoldCancelled: (() -> Boolean)? = null,
    onFocusChangingInput: () -> Unit = {},
    label: String? = null,
    hint: String? = null,
    @DrawableRes icon: Int = R.drawable.pi_pad,
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current.density
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    val link = transport.link
    val sessionId = link.sessionId.takeIf { resumed && link.state == LinkState.CONNECTED } ?: 0L
    val isLatched by rememberUpdatedState(leftLatched)
    val onHold by rememberUpdatedState(onLeftHold)
    val onHoldCancelled by rememberUpdatedState(onLeftHoldCancelled)
    val onFocusChange by rememberUpdatedState(onFocusChangingInput)
    var padSize by remember { mutableStateOf(IntSize.Zero) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val edgeColor = if (leftHeld) colors.primary else colors.outline
    fun vibrate() {
        if (settings.vibration) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    fun accessibleAction(label: String, action: () -> Unit) = CustomAccessibilityAction(label) {
        val current = transport.link
        if (sessionId == 0L || current.sessionId != sessionId || current.state != LinkState.CONNECTED ||
            !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            current.agentBlocked?.let { it != 0 } == true
        ) {
            false
        } else {
            action()
            true
        }
    }

    val surfaceLabel = label ?: stringResource(R.string.workspace_trackpad)
    val heldLabel = stringResource(R.string.workspace_pad_held)
    val actions = if (sessionId != 0L) buildList {
        if (!leftLatched) {
            add(accessibleAction(stringResource(R.string.workspace_pad_left_click)) {
                onFocusChange()
                transport.tap(BUTTON_LEFT)
                vibrate()
            })
        }
        add(accessibleAction(stringResource(R.string.workspace_pad_right_click)) {
            onFocusChange()
            transport.tap(BUTTON_RIGHT)
            vibrate()
        })
        add(accessibleAction(stringResource(R.string.workspace_pad_move_left)) { transport.sendMotion(-CURSOR_STEP, 0) })
        add(accessibleAction(stringResource(R.string.workspace_pad_move_right)) { transport.sendMotion(CURSOR_STEP, 0) })
        add(accessibleAction(stringResource(R.string.workspace_pad_move_up)) { transport.sendMotion(0, -CURSOR_STEP) })
        add(accessibleAction(stringResource(R.string.workspace_pad_move_down)) { transport.sendMotion(0, CURSOR_STEP) })
        add(accessibleAction(stringResource(R.string.workspace_pad_scroll_up)) { transport.scroll(0, 1) })
        add(accessibleAction(stringResource(R.string.workspace_pad_scroll_down)) { transport.scroll(0, -1) })
    } else {
        emptyList()
    }

    fun hold(active: Boolean) {
        val handler = onHold
        if (handler != null) {
            handler(active)
        } else if (active) {
            transport.pressButton(BUTTON_LEFT)
        } else {
            transport.releaseButton(BUTTON_LEFT)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(color = colors.surfaceContainerLowest, shape = shape)
            .border(1.dp, edgeColor, shape)
            .drawBehind { drawTrackpadCorners(edgeColor) }
            .semantics {
                contentDescription = surfaceLabel
                customActions = actions
                if (leftHeld) stateDescription = heldLabel
                if (sessionId == 0L) disabled()
            }
            .onSizeChanged { padSize = it }
            .trackpadPointerInput(
                settings, density, sessionId, owner = transport,
                padSize = { TrackpadSize(padSize.width / density, padSize.height / density) },
                isLeftLatched = { isLatched },
            ) { action ->
                val current = transport.link
                val sameSession = current.sessionId == sessionId && current.state == LinkState.CONNECTED
                val finishingGesture = action == TrackpadAction.Button.RELEASE_LEFT ||
                    action == TrackpadAction.Button.CANCEL_DRAG || action == TrackpadAction.CancelScroll
                val active = resumed && current.agentBlocked?.let { it != 0 } != true
                if (sameSession && (active || finishingGesture)) {
                    when (action) {
                        TrackpadAction.Button.LEFT_CLICK -> if (!isLatched) {
                            onFocusChange()
                            transport.tap(BUTTON_LEFT)
                            vibrate()
                        }
                        TrackpadAction.Button.RIGHT_CLICK -> {
                            onFocusChange()
                            transport.tap(BUTTON_RIGHT)
                            vibrate()
                        }
                        TrackpadAction.Button.HOLD_LEFT -> {
                            if (!isLatched) onFocusChange()
                            hold(true)
                            if (!isLatched) vibrate()
                        }
                        TrackpadAction.Button.RELEASE_LEFT -> hold(false)
                        TrackpadAction.Button.CANCEL_DRAG -> {
                            val keepLeft = onHoldCancelled?.invoke() ?: isLatched
                            transport.cancelPointerHold(keepLeft)
                        }
                        is TrackpadAction.Motion -> transport.sendMotion(action.dx, action.dy)
                        is TrackpadAction.Wheel -> transport.scroll(action.horizontal, action.detents)
                        is TrackpadAction.Zoom -> transport.zoom(action.detents)
                        TrackpadAction.CancelScroll -> transport.cancelScroll()
                        is TrackpadAction.Swipe -> {
                            onFocusChange()
                            transport.trackpadSwipe(action.direction)
                            vibrate()
                        }
                    }
                }
            },
    ) {
        val surfaceHeight = maxHeight
        if (surfaceHeight >= 56.dp) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 16.dp)
                    .clearAndSetSemantics {},
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (surfaceHeight >= 106.dp) {
                    Icon(
                        painterResource(icon), null, Modifier.size(28.dp),
                        tint = if (leftHeld) colors.primary else colors.onSurfaceVariant,
                    )
                }
                Text(
                    text = if (leftHeld && surfaceHeight < 90.dp) heldLabel else surfaceLabel,
                    color = colors.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
                if (hint != null && surfaceHeight >= 90.dp) {
                    Text(
                        text = hint,
                        color = if (leftHeld) colors.primary else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawTrackpadCorners(color: Color) {
    val inset = 14.dp.toPx()
    val length = 14.dp.toPx()
    if (size.minDimension < 2 * (inset + length)) return
    val stroke = 1.dp.toPx()

    fun corner(x: Float, y: Float, dx: Float, dy: Float) {
        val start = Offset(x, y)
        drawLine(color, start, Offset(x + dx, y), stroke)
        drawLine(color, start, Offset(x, y + dy), stroke)
    }

    corner(inset, inset, length, length)
    corner(size.width - inset, inset, -length, length)
    corner(inset, size.height - inset, length, -length)
    corner(size.width - inset, size.height - inset, -length, -length)
}
