package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.pocketinput.R
import dev.pocketinput.data.SettingsState
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.ui.trackpad.trackpadSwipe

@Composable
internal fun RotationPointerPad(
    transport: RoutedInput,
    settings: SettingsState,
    tracking: RotationPointerTracking,
    sessionId: Long,
    currentSessionId: () -> Long,
    onFocusChangingInput: () -> Unit,
    modifier: Modifier,
) {
    fun inputSession(): Long = sessionId.takeIf { it == currentSessionId() } ?: 0L
    PointerPadWithScrollStrip(
        sessionId, settings,
        onScroll = { transport.pointerWheel(0, it, false, inputSession(), validForMs = 120) },
        onCancel = { transport.cancelPointerWheel(sessionId) },
        modifier,
    ) {
        RotationClickSurface(transport, settings, tracking, sessionId, ::inputSession, onFocusChangingInput, it)
    }
}

@Composable
private fun RotationClickSurface(
    transport: RoutedInput,
    settings: SettingsState,
    tracking: RotationPointerTracking,
    sessionId: Long,
    inputSession: () -> Long,
    onFocusChangingInput: () -> Unit,
    modifier: Modifier,
) {
    PointerTouchSurface(
        settings = settings,
        sessionId = sessionId,
        onTap = { button ->
            tracking.atCurrentAim { x, y, display, freshness ->
                transport.aimedClick(x, y, display, inputSession(), freshness, button)
            }.also { if (it) onFocusChangingInput() }
        },
        onHold = { pressed, delivered ->
            if (pressed) tracking.atCurrentAim { x, y, display, freshness ->
                transport.aimHold(x, y, display, inputSession(), freshness, delivered)
            }.also { if (it) onFocusChangingInput() } else transport.releaseAimHold(sessionId)
        },
        onCancelHold = {
            transport.cancelAimInput(sessionId)
            transport.releaseAimHold(sessionId)
        },
        onWheel = { horizontal, vertical -> transport.pointerWheel(horizontal, vertical, false, inputSession()) },
        onZoom = { units ->
            if (tracking.clickPosition() != null) transport.pointerWheel(0, units, true, inputSession())
        },
        onCancelScroll = { transport.cancelPointerWheel(sessionId) },
        onSwipe = { direction ->
            val current = inputSession()
            if (current != 0L) {
                onFocusChangingInput()
                transport.trackpadSwipe(direction, current)
            }
        },
        modifier = modifier,
    )
}

@Composable
internal fun RotationPointerSettings(
    ready: Boolean,
    dualAvailable: Boolean,
    multiDisplay: Boolean,
    acrossDisplays: Boolean,
    toggleDisplays: (Boolean) -> Unit,
    smooth: Boolean,
    toggleSmoothing: (Boolean) -> Unit,
    recenter: () -> Unit,
    calibrate: () -> Unit,
    practice: (() -> Unit)?,
) {
    if (practice != null) {
        Button(onClick = practice, enabled = ready, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.pointer_practice_title))
        }
    }
    if (dualAvailable) {
        PointerSwitch(R.string.pointer_all_displays, acrossDisplays, toggleDisplays)
    } else if (multiDisplay) {
        Text(stringResource(R.string.pointer_multi_display_setup), style = MaterialTheme.typography.bodySmall)
    }
    PointerSwitch(R.string.pointer_smoothing, smooth, toggleSmoothing)
    OutlinedButton(onClick = recenter, enabled = ready, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.pointer_recenter))
    }
    TextButton(onClick = calibrate, enabled = ready) { Text(stringResource(R.string.pointer_recalibrate)) }
}

@Composable
private fun PointerSwitch(label: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    val text = stringResource(label)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, modifier = Modifier.weight(1f))
        Switch(checked, onChange, modifier = Modifier.semantics { contentDescription = text })
    }
}
