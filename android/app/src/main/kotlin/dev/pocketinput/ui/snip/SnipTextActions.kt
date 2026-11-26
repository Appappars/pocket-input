package dev.pocketinput.ui.snip

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.agent.DesktopLink
import dev.pocketinput.agent.DesktopShareTransfer
import dev.pocketinput.ui.share.clipboardCopyMessage
import dev.pocketinput.ui.share.clipboardPeerName
import dev.pocketinput.ui.share.encodeShareText
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SnipActionRow(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { content() }
}

@Composable
internal fun SnipTextActions(
    text: String?,
    selection: TextRange,
    actionsEnabled: Boolean,
    currentDesktop: () -> DesktopLink?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val getDesktop by rememberUpdatedState(currentDesktop)
    val link = currentDesktop()
    val active = link?.connected?.collectAsState()?.value == true
    val peer = if (link != null && active) clipboardPeerName(link) else null
    var sendingTo by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var receipt by remember { mutableStateOf<Int?>(null) }
    val sending = sendingTo != null

    if (text != null) {
        val recipient = sendingTo ?: peer
        if (recipient != null) {
            Text(
                stringResource(R.string.snip_pc_recipient, recipient),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val status = when {
            sending -> if (progress == 1f) R.string.share_pc_confirming else R.string.share_pc_sending
            receipt != null -> receipt
            !active -> R.string.share_pc_no_connection
            else -> null
        }
        if (status != null) {
            Text(
                stringResource(status),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = if (status == receipt && status != R.string.share_pc_copied) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    SnipActionRow {
        OutlinedButton(
            onClick = { text?.let { copySnipText(context, it) } },
            enabled = actionsEnabled && text != null,
            modifier = Modifier.heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text(stringResource(R.string.snip_copy_text)) }
        Button(
            onClick = {
                if (link != null && peer != null && text != null && sendingTo == null) {
                    val payload = snipTextForDesktop(text, selection)
                    sendingTo = peer
                    progress = 0f
                    receipt = null
                    scope.launch {
                        try {
                            receipt = copySnipTextToDesktop(link, getDesktop, payload) { progress = it }
                        } finally {
                            sendingTo = null
                        }
                    }
                }
            },
            enabled = actionsEnabled && text != null && active && !sending,
            modifier = Modifier.heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
        ) {
            val label = if (selection.collapsed) R.string.snip_pc_copy_all else R.string.snip_pc_copy_selection
            Text(stringResource(label))
        }
    }
}

internal fun snipTextForDesktop(text: String, selection: TextRange): String =
    if (selection.collapsed) text else text.substring(selection.min, selection.max)

internal suspend fun copySnipTextToDesktop(
    shownLink: DesktopLink,
    currentDesktop: () -> DesktopLink?,
    text: String,
    progress: (Float) -> Unit,
): Int {
    if (currentDesktop() !== shownLink || !shownLink.connected.value) return R.string.share_pc_disconnected
    if (text.length > DesktopShareTransfer.MAX_TEXT_BYTES) return R.string.snip_pc_too_large
    val data = encodeShareText(text) ?: return R.string.snip_pc_invalid_text
    if (data.size > DesktopShareTransfer.MAX_TEXT_BYTES) return R.string.snip_pc_too_large
    return DesktopShareTransfer.send(shownLink, DesktopShareTransfer.TEXT, data, progress).clipboardCopyMessage
}
