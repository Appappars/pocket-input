package dev.pocketinput.ui.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.pocketinput.R
import dev.pocketinput.agent.DesktopLink
import dev.pocketinput.ui.ScreenHeading
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val subscriptions = AtomicInteger()

private class MediaRemoteState {
    var roster by mutableStateOf<MediaRoster?>(null)
    var pinned by mutableStateOf<Int?>(null)
    var waiting by mutableIntStateOf(0)
    var feedback by mutableStateOf<MediaResult?>(null)
    var delayed by mutableStateOf(false)
    var token = 0
    var serial = 0

    fun send(link: DesktopLink?, action: MediaAction, target: Int, value: Int = 0) {
        if (token == 0 || waiting != 0 || link?.connected?.value != true) return
        val serial = ++this.serial
        val payload = MediaWire.command(token, serial, action, target, value)
        feedback = null
        if (link.send(MediaWire.COMMAND, payload)) waiting = serial else feedback = MediaResult.BUSY
    }

    fun reset() {
        token = 0
        roster = null
        pinned = null
        waiting = 0
        feedback = null
        delayed = false
    }
}

@Composable
internal fun MediaRemote(
    link: DesktopLink?,
    canSnip: Boolean,
    onSnip: () -> Unit,
    snipProgress: @Composable () -> Unit,
    onBack: () -> Unit,
    listening: @Composable () -> Unit,
) {
    val state = remember(link?.sessionId) { MediaRemoteState() }
    val connected = link?.connected?.collectAsState()?.value == true
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var retry by remember { mutableIntStateOf(0) }

    LaunchedEffect(link, connected, lifecycle, retry) {
        if (link == null || !connected) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val token = subscriptions.updateAndGet { if (it == Int.MAX_VALUE) 1 else it + 1 }
            val subscription = MediaWire.subscription(token)
            val reader = MediaRosterReader(token)
            state.token = token
            try {
                coroutineScope {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        link.incoming.collect { frame ->
                            reader.read(frame)?.let { state.roster = it }
                            reader.result(frame, state.waiting)?.let {
                                state.waiting = 0
                                state.feedback = it
                            }
                        }
                    }
                    launch {
                        delay(3_000)
                        state.delayed = true
                    }
                    while (isActive) {
                        link.send(MediaWire.SUBSCRIBE, subscription)
                        delay(3_000)
                    }
                }
            } finally {
                link.send(MediaWire.UNSUBSCRIBE, subscription)
                state.reset()
            }
        }
    }
    LaunchedEffect(state.waiting) {
        val serial = state.waiting
        if (serial == 0) return@LaunchedEffect
        delay(3_500)
        if (state.waiting == serial) {
            state.waiting = 0
            state.feedback = MediaResult.UNCONFIRMED
        }
    }
    LaunchedEffect(state.feedback) {
        if (state.feedback != MediaResult.APPLIED) return@LaunchedEffect
        delay(1_700)
        state.feedback = null
    }

    val roster = state.roster.takeIf { connected }
    val player = roster?.selected(state.pinned)
    val busy = state.waiting != 0
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            val name = link?.peer?.takeIf { connected && it.isNotBlank() }
            ScreenHeading(if (name == null) stringResource(R.string.media_heading)
                          else stringResource(R.string.pc_media_device, name), onBack)
        }
        HorizontalDivider()
        snipProgress()
        Box(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when {
                    !connected -> MediaNote(R.string.media_connection_required)
                    roster == null && state.delayed -> {
                        MediaNote(R.string.media_list_delayed)
                        TextButton(onClick = { retry++ }) { Text(stringResource(R.string.media_retry)) }
                    }
                    roster == null -> MediaNote(R.string.media_loading)
                    !roster.available -> MediaNote(R.string.media_unavailable)
                    roster.players.isEmpty() && state.pinned == null -> MediaNote(R.string.media_no_players)
                    else -> {
                        if (roster.players.isNotEmpty()) {
                            PlayerPicker(roster, state.pinned, busy) {
                                state.pinned = it
                                state.feedback = null
                            }
                        }
                        if (player == null) {
                            MediaNote(if (state.pinned != null) R.string.media_pinned_gone else R.string.media_choose)
                            if (roster.players.isEmpty()) {
                                TextButton(onClick = { state.pinned = null }) {
                                    Text(stringResource(R.string.media_follow_windows))
                                }
                            }
                        } else {
                            NowPlaying(player, busy) { state.send(link, it, player.id) }
                        }
                    }
                }
                roster?.volume?.let { volume ->
                    HorizontalDivider()
                    WindowsVolume(volume, busy) { state.send(link, MediaAction.VOLUME, volume.id, it) }
                }
                if (connected) {
                    val feedback = if (busy) R.string.media_sending else state.feedback?.let {
                        when (it) {
                            MediaResult.APPLIED -> R.string.media_applied
                            MediaResult.REJECTED -> R.string.media_rejected
                            MediaResult.GONE -> R.string.media_target_gone
                            MediaResult.UNSUPPORTED -> R.string.media_action_unavailable
                            MediaResult.BUSY -> R.string.media_busy
                            MediaResult.UNCONFIRMED -> R.string.media_unconfirmed
                        }
                    }
                    if (feedback != null) MediaNote(feedback)
                }
                HorizontalDivider()
                TextButton(onClick = onSnip, enabled = canSnip, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.media_screen_snip))
                }
                listening()
            }
        }
    }
}

@Composable
private fun PlayerPicker(roster: MediaRoster, pinned: Int?, busy: Boolean, onSelect: (Int?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            val label = if (pinned == null) {
                stringResource(R.string.media_windows_selection)
            } else {
                stringResource(R.string.media_pinned_selection)
            }
            Text(label)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.widthIn(max = 330.dp),
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.media_follow_windows)) },
                onClick = {
                    expanded = false
                    onSelect(null)
                },
            )
            roster.players.forEach { player ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(player.name.ifBlank { stringResource(R.string.media_player_unknown) })
                            if (player.title.isNotBlank()) {
                                Text(player.title, style = MaterialTheme.typography.bodySmall, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(player.id)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NowPlaying(player: MediaPlayer, busy: Boolean, onAction: (MediaAction) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            player.name.ifBlank { stringResource(R.string.media_player_unknown) },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            player.title.ifBlank { stringResource(R.string.media_no_title) },
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
        )
        val playback = when (player.playback) {
            MediaPlayback.PLAYING -> R.string.media_playing
            MediaPlayback.PAUSED -> R.string.media_paused
            MediaPlayback.STOPPED -> R.string.media_stopped
            MediaPlayback.UNKNOWN -> null
        }
        if (playback != null) {
            Text(
                stringResource(playback),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    val playPause = when {
        player.playback != MediaPlayback.PLAYING && player.supports(MediaAction.PLAY) -> MediaAction.PLAY
        player.playback != MediaPlayback.PAUSED && player.supports(MediaAction.PAUSE) -> MediaAction.PAUSE
        else -> null
    }
    if (playPause != null) {
        val label = if (playPause == MediaAction.PAUSE) R.string.media_pause else R.string.media_play
        Button(
            onClick = { onAction(playPause) },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        ) { Text(stringResource(label)) }
    }
    val actions = listOf(
        MediaAction.BACK to R.string.media_seek_back, MediaAction.FORWARD to R.string.media_seek_forward,
        MediaAction.PREVIOUS to R.string.media_previous_track, MediaAction.NEXT to R.string.media_next_track,
    ).filter { (action, _) -> player.supports(action) }
    if (actions.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            actions.forEach { (action, label) ->
                FilledTonalButton(
                    onClick = { onAction(action) },
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(label)) }
            }
        }
    } else if (playPause == null) {
        MediaNote(R.string.media_controls_unavailable)
    }
}

@Composable
private fun WindowsVolume(volume: MediaVolume, busy: Boolean, onVolumeChange: (Int) -> Unit) {
    var draft by remember(volume.id) { mutableStateOf<Float?>(null) }
    val value = draft ?: volume.percent.toFloat()
    val label = stringResource(R.string.media_windows_volume)
    Column {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text(
                    volume.name.ifBlank { stringResource(R.string.media_default_output) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(stringResource(R.string.media_volume_percent, value.roundToInt()))
        }
        Slider(
            value = value,
            valueRange = 0f..100f,
            onValueChange = { draft = it },
            onValueChangeFinished = {
                val next = draft?.roundToInt()
                draft = null
                if (next != null && next != volume.percent) onVolumeChange(next)
            },
            enabled = !busy,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

@Composable
private fun MediaNote(text: Int) {
    Text(
        stringResource(text),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
