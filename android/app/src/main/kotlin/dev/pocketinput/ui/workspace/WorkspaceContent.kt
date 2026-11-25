package dev.pocketinput.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.data.SettingsState
import dev.pocketinput.hid.LinkSnapshot
import dev.pocketinput.hid.LinkState
import dev.pocketinput.service.ControlRoute
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.ui.keyboard.KeyboardScreen
import dev.pocketinput.ui.link.label
import dev.pocketinput.ui.pointer.PointerCalibrationState
import dev.pocketinput.ui.pointer.RotationPointerRoute
import dev.pocketinput.ui.trackpad.TrackpadScreen

@Composable
internal fun WorkspaceContent(
    mode: WorkspaceMode,
    transport: RoutedInput?,
    link: LinkSnapshot,
    settings: SettingsState,
    calibration: PointerCalibrationState,
    showPointerKeyboard: Boolean,
    onLayoutChange: (String) -> Unit,
    onRelativePointerChange: (Boolean) -> Unit,
    onOpenCamera: () -> Unit,
    onOpenOptical: () -> Unit,
    onConnect: () -> Unit,
    onRetry: () -> Unit,
    onCalibrationVisibilityChanged: (Boolean) -> Unit,
) {
    val connected = link.canSendInput
    if (mode == WorkspaceMode.POINTER && transport?.route == ControlRoute.HID) {
        WorkspaceMessage(
            icon = R.drawable.pi_pointer,
            title = R.string.workspace_pointer_agent_required,
            detail = if (connected) R.string.workspace_pointer_hid_connected else R.string.workspace_pointer_agent_detail,
            action = R.string.workspace_open_connection,
            onAction = onConnect,
        )
        return
    }
    if (link.isInputBlocked) {
        WorkspaceMessage(
            icon = R.drawable.pi_monitor,
            title = R.string.agent_input_blocked,
            detail = R.string.agent_unlock_on_pc,
        )
        return
    }

    if (!connected || transport == null) {
        val canRetry = when (link.state) {
            LinkState.STOPPED, LinkState.NO_PROFILE, LinkState.REGISTERED, LinkState.FAILED -> true
            else -> false
        }
        WorkspaceMessage(
            icon = R.drawable.pi_monitor,
            title = R.string.workspace_not_connected,
            detail = link.state.label(),
            action = if (canRetry) R.string.board_connection_retry else R.string.workspace_open_connection,
            onAction = if (canRetry) onRetry else onConnect,
        )
        return
    }
    when (mode) {
        WorkspaceMode.BOARD -> TrackpadScreen(transport, settings)
        WorkspaceMode.INPUT -> KeyboardScreen(transport, settings, onLayoutChange)
        WorkspaceMode.POINTER -> KeyboardScreen(
            transport = transport,
            settings = settings,
            onLayoutChange = onLayoutChange,
            showEditor = showPointerKeyboard,
        ) { onFocusChangingInput, touchEnabled ->
            RotationPointerRoute(
                transport, settings, transport.geometry, calibration,
                onOpenCamera, onOpenOptical, onConnect, onFocusChangingInput, touchEnabled,
                onRelativePointerChange,
                onCalibrationVisibilityChanged = onCalibrationVisibilityChanged,
            )
        }
    }
}

@Composable
private fun WorkspaceMessage(
    icon: Int,
    title: Int,
    detail: Int,
    action: Int? = null,
    onAction: () -> Unit = {},
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painterResource(icon), null, Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(title),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                stringResource(detail),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (action != null) {
                Button(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(action))
                }
            }
        }
    }
}
