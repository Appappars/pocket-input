package dev.pocketinput.ui.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.service.PcAudio

@Composable
internal fun ListenOnPhone(audio: PcAudio?) {
    val state = audio?.status?.collectAsState()?.value
    val peer = state?.peer
    if (state?.listening == true && peer != null) {
        Text(stringResource(R.string.pc_listen_source, peer))
    }
    if (state != null && state.message != 0) {
        Column(
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(state.message))
            state.output?.let { output ->
                val kind = stringResource(output.label)
                val label = output.name?.let { stringResource(R.string.pc_audio_output_named, kind, it) } ?: kind
                Text(
                    stringResource(R.string.pc_audio_output_current, label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    OutlinedButton(
        enabled = peer != null && state?.offer == 0L,
        onClick = { if (state?.listening == true) audio?.stop() else audio?.start() },
    ) {
        Text(stringResource(if (state?.listening == true) R.string.pc_listen_stop else R.string.pc_listen))
    }
    if (state?.remembered == true) {
        TextButton(onClick = { audio?.forget() }) {
            Text(stringResource(R.string.pc_listen_forget))
        }
    }
}

@Composable
internal fun PcAudioOffer(audio: PcAudio?) {
    val state = audio?.status?.collectAsState()?.value ?: return
    val peer = state.peer ?: return
    if (state.offer == 0L) return
    var rememberGrant by remember(audio, state.offer) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { audio.answer(state.offer, allow = false) },
        title = { Text(stringResource(R.string.pc_listen_request_title, peer)) },
        text = {
            Column {
                Text(stringResource(R.string.pc_listen_request_detail))
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = rememberGrant,
                        role = Role.Checkbox,
                        onValueChange = { rememberGrant = it },
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = rememberGrant, onCheckedChange = null)
                    Text(stringResource(R.string.pc_listen_remember))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { audio.answer(state.offer, allow = true, remember = rememberGrant) }) {
                Text(stringResource(R.string.pc_listen_accept))
            }
        },
        dismissButton = {
            TextButton(onClick = { audio.answer(state.offer, allow = false) }) {
                Text(stringResource(R.string.pc_listen_reject))
            }
        },
    )
}
