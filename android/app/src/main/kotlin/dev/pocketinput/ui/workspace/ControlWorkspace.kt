package dev.pocketinput.ui.workspace

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.data.PointerKeyboardCorner
import dev.pocketinput.hid.LinkSnapshot

internal enum class WorkspaceMode(val label: Int) {
    INPUT(R.string.workspace_input),
    BOARD(R.string.workspace_board),
    POINTER(R.string.pointer_title),
}

@Composable
internal fun ControlWorkspace(
    link: LinkSnapshot,
    mode: WorkspaceMode,
    pointerAvailable: Boolean,
    onSelectMode: (WorkspaceMode) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenConnection: () -> Unit,
    pointerKeyboard: Boolean,
    pointerKeyboardCorner: PointerKeyboardCorner,
    onTogglePointerKeyboard: (Boolean) -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize().imePadding()) {
        val compact = maxHeight < 330.dp
        val showKeyboardButton = mode == WorkspaceMode.POINTER
        val keyboardAtTop = pointerKeyboardCorner == PointerKeyboardCorner.TOP_LEFT ||
            pointerKeyboardCorner == PointerKeyboardCorner.TOP_RIGHT
        val keyboardAtLeft = pointerKeyboardCorner == PointerKeyboardCorner.TOP_LEFT ||
            pointerKeyboardCorner == PointerKeyboardCorner.BOTTOM_LEFT
        val keyboardAtHeaderStart = keyboardAtLeft == (LocalLayoutDirection.current == LayoutDirection.Ltr)
        val focusOnEditor = showKeyboardButton && pointerKeyboard && maxHeight < 144.dp
        val keyboardToggle: @Composable () -> Unit = {
            KeyboardToggle(pointerKeyboard, link.isConnected, onTogglePointerKeyboard)
        }
        Column(
            modifier = Modifier.fillMaxSize()
                .padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
        ) {
            if (focusOnEditor) {
                if (keyboardAtTop) KeyboardDock(keyboardAtLeft, keyboardToggle)
            } else if (compact) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (showKeyboardButton && keyboardAtTop && keyboardAtHeaderStart) keyboardToggle()
                    ModeTabs(mode, pointerAvailable, onSelectMode, Modifier.weight(1f))
                    WorkspaceMenu(onOpenSettings, onOpenDiagnostics, onOpenConnection)
                    if (showKeyboardButton && keyboardAtTop && !keyboardAtHeaderStart) keyboardToggle()
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showKeyboardButton && keyboardAtTop && keyboardAtHeaderStart) keyboardToggle()
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.workspace_title), style = MaterialTheme.typography.titleLarge)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                Modifier.size(8.dp).background(
                                    if (link.isConnected) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outline,
                                    CircleShape,
                                ),
                            )
                            Text(
                                text = if (link.isConnected) stringResource(
                                    R.string.workspace_connected,
                                    link.peer?.takeIf { it.isNotBlank() } ?: stringResource(R.string.workspace_pc),
                                ) else stringResource(R.string.notif_disconnected),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    WorkspaceMenu(onOpenSettings, onOpenDiagnostics, onOpenConnection)
                    if (showKeyboardButton && keyboardAtTop && !keyboardAtHeaderStart) keyboardToggle()
                }
                ModeTabs(mode, pointerAvailable, onSelectMode, Modifier.fillMaxWidth())
            }
            Box(modifier = Modifier.fillMaxWidth().weight(1f), content = content)
            if (showKeyboardButton && !keyboardAtTop) KeyboardDock(keyboardAtLeft, keyboardToggle)
        }
    }
}

@Composable
private fun KeyboardDock(left: Boolean, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = if (left) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight,
    ) {
        content()
    }
}

@Composable
private fun ModeTabs(
    mode: WorkspaceMode,
    pointerAvailable: Boolean,
    onSelectMode: (WorkspaceMode) -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .background(colors.surfaceContainerHigh, RoundedCornerShape(14.dp))
            .selectableGroup()
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (item in WorkspaceMode.entries) {
            if (!pointerAvailable && item == WorkspaceMode.POINTER) continue
            val selected = item == mode
            Box(
                modifier = Modifier.weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) colors.primary else colors.surface)
                    .selectable(selected = selected, role = Role.Tab, onClick = { onSelectMode(item) })
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 6.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(item.label),
                    color = if (selected) colors.onPrimary else colors.onSurface,
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun KeyboardToggle(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(if (checked) R.string.workspace_hide_keyboard else R.string.workspace_show_keyboard)
    val color = when {
        !enabled -> colors.onSurface.copy(alpha = 0.38f)
        checked -> colors.onPrimaryContainer
        else -> colors.onSurfaceVariant
    }
    IconToggleButton(
        checked = checked,
        onCheckedChange = onChange,
        enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
    ) {
        Box(
            modifier = Modifier.size(36.dp).background(
                if (checked) colors.primaryContainer else colors.surfaceContainerHigh,
                CircleShape,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(22.dp, 17.dp)) {
                val stroke = 1.5.dp.toPx()
                drawRoundRect(
                    color = color,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    cornerRadius = CornerRadius(3.dp.toPx()),
                    style = Stroke(stroke),
                )
                for (row in 1..2) for (column in 1..4) {
                    drawCircle(color, stroke / 2, Offset(size.width * column / 5, size.height * row / 4))
                }
                drawLine(
                    color,
                    Offset(size.width * 0.32f, size.height * 0.75f),
                    Offset(size.width * 0.68f, size.height * 0.75f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceMenu(
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenConnection: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.workspace_menu)
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Box {
        IconButton(
            onClick = { open = true },
            modifier = Modifier.size(48.dp).semantics { contentDescription = label },
        ) {
            Canvas(modifier = Modifier.size(20.dp)) {
                val w = size.width
                val h = size.height
                val bluetooth = Path().apply {
                    moveTo(w * 0.22f, h * 0.24f)
                    lineTo(w * 0.75f, h * 0.74f)
                    lineTo(w * 0.48f, h * 0.95f)
                    lineTo(w * 0.48f, h * 0.05f)
                    lineTo(w * 0.75f, h * 0.26f)
                    lineTo(w * 0.22f, h * 0.76f)
                }
                drawPath(bluetooth, color, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.connect_title)) },
                onClick = {
                    open = false
                    onOpenConnection()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.link_diagnostics)) },
                onClick = {
                    open = false
                    onOpenDiagnostics()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.btn_settings)) },
                onClick = {
                    open = false
                    onOpenSettings()
                },
            )
        }
    }
}
