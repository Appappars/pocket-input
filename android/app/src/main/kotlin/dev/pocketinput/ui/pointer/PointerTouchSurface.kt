package dev.pocketinput.ui.pointer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.pocketinput.R
import dev.pocketinput.data.SettingsState
import dev.pocketinput.ui.trackpad.TrackpadAction
import dev.pocketinput.ui.trackpad.TrackpadMath
import dev.pocketinput.ui.trackpad.TrackpadSingleFinger
import dev.pocketinput.ui.trackpad.trackpadPointerInput

@Composable
internal fun PointerTouchSurface(
    settings: SettingsState,
    sessionId: Long,
    onTap: (Int) -> Boolean,
    onHold: (pressed: Boolean, delivered: (Boolean) -> Unit) -> Boolean,
    onCancelHold: () -> Unit,
    modifier: Modifier = Modifier,
    showHint: Boolean = true,
    onWheel: (horizontal: Int, vertical: Int) -> Unit = { _, _ -> },
    onZoom: (Int) -> Unit = {},
    onCancelScroll: () -> Unit = {},
    onSwipe: (TrackpadMath.ThreeFinger) -> Unit = {},
) = key(sessionId) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val cancelHold by rememberUpdatedState(onCancelHold)
    val wheel by rememberUpdatedState(onWheel)
    val zoom by rememberUpdatedState(onZoom)
    val cancelScroll by rememberUpdatedState(onCancelScroll)
    val swipe by rememberUpdatedState(onSwipe)
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var held by remember { mutableStateOf(false) }
    var pendingHold by remember { mutableStateOf<Any?>(null) }
    var focused by remember { mutableStateOf(false) }
    val enabled = resumed && sessionId != 0L

    fun click(button: Int): Boolean {
        if (!resumed || sessionId == 0L || !tap(button)) return false
        if (settings.vibration) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        return true
    }

    fun beginHold(): Boolean {
        if (!resumed || sessionId == 0L || held || pendingHold != null) return false
        val token = Any()
        pendingHold = token
        val queued = hold(true) { applied ->
            if (pendingHold === token) {
                pendingHold = null
                held = applied
                if (applied && settings.vibration) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
        if (!queued) pendingHold = null
        return queued
    }

    fun endHold(cancelled: Boolean = false): Boolean {
        if (!held && pendingHold == null) return false
        val awaitingPress = pendingHold != null
        held = false
        pendingHold = null
        if (cancelled || awaitingPress || !hold(false) {}) cancelHold()
        return true
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (event == Lifecycle.Event.ON_PAUSE) endHold(cancelled = true)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            endHold(cancelled = true)
        }
    }

    val colors = MaterialTheme.colorScheme
    val caption = stringResource(if (held) R.string.pointer_touch_held else R.string.pointer_touch_hint)
    val clickLabel = stringResource(R.string.pointer_click)
    val name = stringResource(R.string.pointer_touch_surface)
    val holdLabel = stringResource(
        if (held || pendingHold != null) R.string.pointer_touch_release else R.string.pointer_touch_hold,
    )
    Surface(
        modifier = modifier
            .heightIn(min = 160.dp)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent {
                if (it.key != Key.Enter && it.key != Key.Spacebar) false
                else if (it.type == KeyEventType.KeyUp) click(1)
                else enabled
            }
            .focusable(enabled)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!showHint) contentDescription = name
                if (held) stateDescription = caption
                if (enabled) {
                    onClick(clickLabel) { click(1) }
                    customActions = listOf(CustomAccessibilityAction(holdLabel) {
                        if (held || pendingHold != null) endHold() else beginHold()
                    })
                } else {
                    disabled()
                }
            }
            .trackpadPointerInput(
                settings, density, if (enabled) sessionId else 0L,
                isLeftLatched = { held || pendingHold != null },
                singleFinger = TrackpadSingleFinger.BUTTONS_ONLY,
            ) { action ->
                when (action) {
                    TrackpadAction.Button.LEFT_CLICK -> click(1)
                    TrackpadAction.Button.RIGHT_CLICK -> click(2)
                    TrackpadAction.Button.HOLD_LEFT -> beginHold()
                    TrackpadAction.Button.RELEASE_LEFT -> endHold()
                    TrackpadAction.Button.CANCEL_DRAG -> endHold(cancelled = true)
                    is TrackpadAction.Wheel -> if (resumed) wheel(action.horizontal, action.detents)
                    is TrackpadAction.Zoom -> if (resumed) zoom(action.detents)
                    is TrackpadAction.Swipe -> if (resumed) swipe(action.direction)
                    TrackpadAction.CancelScroll -> cancelScroll()
                    is TrackpadAction.Motion -> Unit
                }
            },
        shape = MaterialTheme.shapes.large,
        color = if (held) colors.primaryContainer else colors.surfaceContainerLowest,
        contentColor = if (held) colors.onPrimaryContainer else colors.onSurfaceVariant,
        border = BorderStroke(if (held || focused) 2.dp else 1.dp, if (held || focused) colors.primary else colors.outline),
    ) {
        Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
            if (held || showHint) Text(caption, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
    }
}
