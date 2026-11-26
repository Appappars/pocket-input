package dev.pocketinput.ui.workspace

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.data.PointerKeyboardCorner
import dev.pocketinput.hid.LinkSnapshot
import dev.pocketinput.service.ControlRoute
import dev.pocketinput.service.WindowsSnippingResult
import dev.pocketinput.ui.link.label
import dev.pocketinput.ui.snip.SnipStatusRow

internal enum class WorkspaceMode(val label: Int, val icon: Int) {
    INPUT(R.string.workspace_input, R.drawable.pi_keyboard),
    BOARD(R.string.workspace_trackpad, R.drawable.pi_pad),
    POINTER(R.string.pointer_title, R.drawable.pi_pointer),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ControlWorkspace(
    link: LinkSnapshot,
    route: ControlRoute?,
    mode: WorkspaceMode,
    onSelectMode: (WorkspaceMode) -> Unit,
    onOpenMedia: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenConnection: () -> Unit,
    onOpenWindowsSnipping: () -> WindowsSnippingResult?,
    snipProgress: @Composable () -> Unit,
    calibrationVisible: Boolean,
    pointerKeyboard: Boolean,
    pointerKeyboardCorner: PointerKeyboardCorner,
    onTogglePointerKeyboard: (Boolean) -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val connected = link.canSendInput || link.isInputBlocked
    val showKeyboardDock = !calibrationVisible && mode == WorkspaceMode.POINTER &&
        route == ControlRoute.AGENT && link.canSendInput
    val keyboardAtTop = pointerKeyboardCorner == PointerKeyboardCorner.TOP_LEFT ||
        pointerKeyboardCorner == PointerKeyboardCorner.TOP_RIGHT
    val keyboardAtLeft = pointerKeyboardCorner == PointerKeyboardCorner.TOP_LEFT ||
        pointerKeyboardCorner == PointerKeyboardCorner.BOTTOM_LEFT
    val imeVisible = WindowInsets.isImeVisible
    val fontScale = LocalDensity.current.fontScale
    val context = LocalContext.current
    val ime = LocalSoftwareKeyboardController.current
    var shortcutNotice by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().imePadding()) {
        val compact = maxHeight < 350.dp
        val narrow = maxWidth < 360.dp || (fontScale > 1.25f && maxWidth < 420.dp)
        val textScale = fontScale.coerceAtMost(1.5f)
        val keyboardSpace = imeVisible &&
            maxHeight < ((if (showKeyboardDock) 236.dp else 174.dp) * textScale)
        val showHeader = !calibrationVisible && !keyboardSpace
        val showTabs = !calibrationVisible &&
            !(imeVisible && maxHeight < (112.dp * textScale))
        val showDock = showKeyboardDock && !(imeVisible && maxHeight < (152.dp * textScale))
        // A single content slot keeps the active pointer route composed through calibration.
        Column(modifier = Modifier.fillMaxSize()) {
            if (showHeader) {
                WorkspaceHeader(
                    link = link,
                    route = route,
                    connected = connected,
                    compact = compact,
                    narrow = narrow,
                    onOpenConnection = onOpenConnection,
                    onOpenSettings = onOpenSettings,
                    onOpenMedia = onOpenMedia,
                    onOpenWindowsSnipping = {
                        ime?.hide()
                        val result = onOpenWindowsSnipping()
                        shortcutNotice = result == WindowsSnippingResult.SHORTCUT_SENT
                        val feedback = when (result) {
                            WindowsSnippingResult.BUSY -> R.string.snip_busy
                            WindowsSnippingResult.FAILED, null -> R.string.workspace_snip_send_failed
                            else -> null
                        }
                        if (feedback != null) Toast.makeText(context, feedback, Toast.LENGTH_SHORT).show()
                    },
                )
                if (shortcutNotice) {
                    SnipStatusRow(R.string.snip_shortcut_only, R.string.snip_close) { shortcutNotice = false }
                } else {
                    snipProgress()
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).padding(
                    horizontal = if (calibrationVisible) 0.dp else 16.dp,
                    vertical = if (calibrationVisible || keyboardSpace) 0.dp else if (compact) 4.dp else 10.dp,
                ),
            ) {
                if (showDock && keyboardAtTop) {
                    PointerKeyboardDock(keyboardAtLeft, pointerKeyboard, onTogglePointerKeyboard)
                }
                Box(modifier = Modifier.fillMaxWidth().weight(1f), content = content)
                if (showDock && !keyboardAtTop) {
                    PointerKeyboardDock(keyboardAtLeft, pointerKeyboard, onTogglePointerKeyboard)
                }
            }
            if (showTabs) ModeTabs(mode, compact, onSelectMode)
        }
    }
}

@Composable
private fun WorkspaceHeader(
    link: LinkSnapshot,
    route: ControlRoute?,
    connected: Boolean,
    compact: Boolean,
    narrow: Boolean,
    onOpenConnection: () -> Unit,
    onOpenMedia: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenWindowsSnipping: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val linkState = stringResource(if (link.isInputBlocked) R.string.agent_input_blocked else link.state.label())
    val routeLabel = when (route) {
        ControlRoute.HID -> stringResource(R.string.agent_route_hid)
        ControlRoute.AGENT -> stringResource(R.string.agent_route_agent)
        null -> null
    }
    val status = if (connected && routeLabel != null) {
        stringResource(R.string.workspace_route_status, linkState, routeLabel)
    } else {
        linkState
    }
    val iconShape = RoundedCornerShape(8.dp)
    Column(Modifier.background(colors.surface)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (compact) 0.dp else 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).clip(iconShape)
                    .clickable(
                        onClickLabel = stringResource(R.string.connect_title),
                        role = Role.Button,
                        onClick = onOpenConnection,
                    )
                    .heightIn(min = if (compact) 48.dp else 56.dp)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!narrow) {
                    Box(
                        modifier = Modifier.size(if (compact) 32.dp else 36.dp)
                            .background(colors.surfaceContainer, iconShape)
                            .border(1.dp, colors.outlineVariant, iconShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.pi_monitor), null, Modifier.size(18.dp), tint = colors.primary)
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        link.peer?.takeIf { it.isNotBlank() } ?: stringResource(R.string.workspace_pc),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(6.dp)
                                .background(if (connected) colors.primary else Color.Transparent, CircleShape)
                                .border(1.dp, if (connected) colors.primary else colors.onSurfaceVariant, CircleShape),
                        )
                        Text(
                            status,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!narrow) {
                    Icon(
                        painterResource(R.drawable.pi_chevron),
                        null,
                        Modifier.size(12.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
            TextButton(
                onClick = onOpenWindowsSnipping,
                enabled = link.canSendInput,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                Text(
                    stringResource(if (narrow) R.string.workspace_snip_short else R.string.workspace_snip),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onOpenMedia, modifier = Modifier.size(48.dp)) {
                Icon(painterResource(R.drawable.pi_play), stringResource(R.string.pc_media_open), Modifier.size(22.dp))
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp)) {
                Icon(
                    painterResource(R.drawable.pi_settings),
                    stringResource(R.string.btn_settings),
                    Modifier.size(22.dp),
                )
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

@Composable
private fun ModeTabs(mode: WorkspaceMode, compact: Boolean, onSelectMode: (WorkspaceMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    Column(Modifier.background(colors.surface)) {
        HorizontalDivider(color = colors.outlineVariant)
        Row(
            modifier = Modifier.fillMaxWidth().selectableGroup()
                .padding(horizontal = 12.dp, vertical = if (compact) 2.dp else 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (item in WorkspaceMode.entries) {
                val selected = item == mode
                val color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
                Box(
                    modifier = Modifier.weight(1f).clip(shape)
                        .background(if (selected) colors.primaryContainer else Color.Transparent)
                        .border(1.dp, if (selected) colors.outlineVariant else Color.Transparent, shape)
                        .selectable(selected, role = Role.Tab, onClick = { onSelectMode(item) })
                        .heightIn(min = if (compact) 48.dp else 54.dp)
                        .padding(horizontal = 2.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val icon: @Composable () -> Unit = {
                        Icon(painterResource(item.icon), null, Modifier.size(20.dp), tint = color)
                    }
                    val label: @Composable () -> Unit = {
                        Text(
                            stringResource(item.label),
                            color = color,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else null,
                            textAlign = TextAlign.Center,
                        )
                    }
                    if (compact && LocalDensity.current.fontScale <= 1.25f) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            icon()
                            label()
                        }
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            icon()
                            label()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PointerKeyboardDock(left: Boolean, checked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(if (checked) R.string.workspace_hide_keyboard else R.string.workspace_show_keyboard)
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = if (left) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight,
    ) {
        IconToggleButton(checked = checked, onCheckedChange = onChange, modifier = Modifier.size(48.dp)) {
            Box(
                modifier = Modifier.size(40.dp).background(
                    if (checked) colors.primaryContainer else colors.surfaceContainerHigh,
                    RoundedCornerShape(8.dp),
                ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.pi_keyboard), label, Modifier.size(22.dp),
                    tint = if (checked) colors.onPrimaryContainer else colors.onSurface,
                )
            }
        }
    }
}
