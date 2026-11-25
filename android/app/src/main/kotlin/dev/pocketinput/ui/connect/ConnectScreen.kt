package dev.pocketinput.ui.connect

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.res.painterResource
import dev.pocketinput.ui.ScreenHeading
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.hid.LinkCause
import dev.pocketinput.hid.LinkSnapshot
import dev.pocketinput.hid.LinkState
import dev.pocketinput.service.ControlRoute
import dev.pocketinput.ui.link.label

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectScreen(
    link: LinkSnapshot,
    permissionSettingsRequired: Boolean,
    onRequestPermission: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRetry: () -> Unit,
    onConnected: () -> Unit,
    onBack: (() -> Unit)? = null,
    onStopSession: (() -> Unit)? = null,
    route: ControlRoute?,
    onSelectRoute: (ControlRoute) -> Unit,
    hasAgentKey: Boolean,
    pairingInProgress: Boolean,
    onPairAgent: (ByteArray) -> Boolean,
    onCancelPairing: () -> Unit,
    onEnableBle: (() -> Unit)?,
    autoOpenControls: Boolean,
    onDiagnostics: (() -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
) {
    var pairingEntryOpen by remember(route) { mutableStateOf(false) }
    LaunchedEffect(autoOpenControls, link.sessionId, link.agentBlocked, pairingEntryOpen, pairingInProgress) {
        if (autoOpenControls && link.canSendInput && !pairingEntryOpen && !pairingInProgress) onConnected()
    }

    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val cause = link.cause
    val pcUnavailable = link.state == LinkState.REGISTERED &&
        (cause == LinkCause.HOST_DISCONNECTED || cause == LinkCause.HOST_UNAVAILABLE)
    val stateLabel = stringResource(
        when {
            link.isInputBlocked -> R.string.agent_input_blocked
            pcUnavailable -> R.string.board_connection_pc_unavailable
            else -> link.state.label()
        },
    )
    val statusLabel = link.peer?.takeIf { it.isNotBlank() }?.let {
        stringResource(R.string.board_connection_peer_status, it, stateLabel)
    } ?: stateLabel
    val accent = when (link.state) {
        LinkState.INIT, LinkState.CONNECTING, LinkState.RECOVERING, LinkState.CONNECTED -> colors.primary
        LinkState.REGISTERED -> if (cause == null) colors.primary else colors.error
        LinkState.STOPPED -> colors.outline
        else -> colors.error
    }
    var showPairing by remember(route) { mutableStateOf(false) }

    Box(
        modifier = Modifier.fillMaxSize().background(colors.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ScreenHeading(stringResource(R.string.connect_title), onBack = onBack) {
                    if (onSettings != null) {
                        IconButton(onClick = onSettings) {
                            Icon(painterResource(R.drawable.pi_settings), stringResource(R.string.settings_title))
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                        liveRegion = LiveRegionMode.Polite
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(8.dp).background(accent, CircleShape))
                    Text(
                        text = statusLabel,
                        color = if (accent == colors.error) colors.error else colors.onSurfaceVariant,
                        style = typography.labelLarge,
                    )
                }
            }
            if (route != null) {
                Text(stringResource(R.string.connection_method), style = typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = route == ControlRoute.HID,
                        onClick = { onSelectRoute(ControlRoute.HID) },
                        label = { Text(stringResource(R.string.agent_route_hid)) },
                    )
                    FilterChip(
                        selected = route == ControlRoute.AGENT,
                        onClick = { onSelectRoute(ControlRoute.AGENT) },
                        label = { Text(stringResource(R.string.agent_route_agent)) },
                    )
                }
            }
            val awaitingPairing = link.state == LinkState.STOPPED && route == ControlRoute.AGENT && !hasAgentKey && cause == null
            if (!awaitingPairing) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    color = colors.surface,
                    contentColor = colors.onSurface,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    Column {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (cause != null || link.state == LinkState.NO_ADAPTER) {
                                Text(
                                    text = when {
                                        pcUnavailable && cause == LinkCause.HOST_UNAVAILABLE ->
                                            stringResource(R.string.board_connection_pc_not_responding)
                                        cause != null -> stringResource(cause.label())
                                        else -> stateLabel
                                    },
                                    modifier = Modifier.semantics {
                                        heading()
                                        if (cause != null) liveRegion = LiveRegionMode.Polite
                                    },
                                    style = typography.titleLarge,
                                )
                            }
                            when (link.state) {
                                LinkState.NEEDS_PERMISSION -> {
                                    Text(
                                        stringResource(R.string.link_permission_explanation),
                                        color = colors.onSurfaceVariant,
                                        style = typography.bodyMedium,
                                    )
                                    ConnectAction(
                                        if (permissionSettingsRequired) R.string.link_app_settings
                                        else R.string.link_allow_bluetooth,
                                        onRequestPermission,
                                    )
                                }

                                LinkState.STOPPED -> {
                                    if (route != ControlRoute.AGENT || hasAgentKey) {
                                        ConnectAction(R.string.link_start_session, onRetry)
                                    }
                                }

                                LinkState.BLUETOOTH_OFF ->
                                    ConnectAction(R.string.link_open_bluetooth, onOpenBluetoothSettings)

                                LinkState.INIT, LinkState.CONNECTING, LinkState.RECOVERING -> {
                                    if (link.attemptsRemaining > 0 && link.state == LinkState.RECOVERING) {
                                        Text(
                                            stringResource(R.string.link_attempts_left, link.attemptsRemaining),
                                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                            color = colors.onSurfaceVariant,
                                            style = typography.bodyMedium,
                                        )
                                    }
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                }

                                LinkState.REGISTERED -> {
                                    val guidance = when {
                                        link.isInputBlocked -> R.string.agent_unlock_on_pc
                                        route == ControlRoute.AGENT -> R.string.agent_connect_on_windows
                                        pcUnavailable -> R.string.board_connection_check_pc
                                        else -> R.string.link_pair_on_windows
                                    }
                                    Text(
                                        stringResource(guidance),
                                        color = colors.onSurfaceVariant,
                                        style = typography.bodyMedium,
                                    )
                                    if (pcUnavailable) {
                                        HorizontalDivider(color = colors.outlineVariant)
                                        ConnectAction(R.string.board_connection_retry, onRetry)
                                        ConnectAction(
                                            R.string.board_connection_bluetooth_settings,
                                            onOpenBluetoothSettings,
                                            primary = false,
                                        )
                                        Text(
                                            stringResource(R.string.board_connection_resume),
                                            color = colors.onSurfaceVariant,
                                            style = typography.bodySmall,
                                        )
                                    } else if (!link.isInputBlocked) {
                                        ConnectAction(R.string.link_open_bluetooth, onOpenBluetoothSettings)
                                        if (cause != null) ConnectAction(R.string.link_retry, onRetry, primary = false)
                                    }
                                }

                                LinkState.NO_PROFILE, LinkState.FAILED -> ConnectAction(R.string.link_retry, onRetry)
                                LinkState.CONNECTED -> {
                                    if (link.isInputBlocked) {
                                        Text(stringResource(R.string.agent_unlock_on_pc), color = colors.onSurfaceVariant)
                                    } else {
                                        ConnectAction(R.string.link_open_controls, onConnected)
                                    }
                                }
                                LinkState.NO_ADAPTER -> Unit
                            }
                        }
                    }
                }
            }
            if (route == ControlRoute.AGENT) {
                if ((!link.isConnected && !link.isInputBlocked) || pairingEntryOpen || pairingInProgress || showPairing) {
                    AgentPairingActions(
                        inProgress = pairingInProgress,
                        onBegin = onPairAgent,
                        onCancel = onCancelPairing,
                        onEntryOpen = { pairingEntryOpen = it },
                    )
                } else {
                    TextButton(onClick = { showPairing = true }) {
                        Text(stringResource(R.string.connect_pair_another))
                    }
                }
                if (onEnableBle != null) ConnectAction(R.string.agent_enable_ble, onEnableBle, primary = false)
            }
            if (onDiagnostics != null) {
                ConnectAction(R.string.link_diagnostics, onDiagnostics, primary = false)
            }
            if (onStopSession != null) {
                TextButton(onClick = onStopSession, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.link_stop_session), textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun ConnectAction(@StringRes label: Int, onClick: () -> Unit, primary: Boolean = true) {
    val text = stringResource(label)
    val shape = RoundedCornerShape(12.dp)
    if (primary) {
        Button(onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = shape) {
            Text(text, textAlign = TextAlign.Center)
        }
    } else {
        FilledTonalButton(onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = shape) {
            Text(text, textAlign = TextAlign.Center)
        }
    }
}
