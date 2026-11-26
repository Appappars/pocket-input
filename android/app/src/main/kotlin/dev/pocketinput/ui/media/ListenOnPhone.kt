package dev.pocketinput.ui.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.agent.DesktopLink
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private val listenIds = AtomicInteger()
private const val CONTROL = 0x40
private const val STATUS = 0x41
private const val AUDIO = 0x42
private const val RATE = 16000

private fun DesktopLink.control(action: Int, id: Int) =
    send(CONTROL, AgentWire.bytes(action, id, id shr 8))

internal fun decodeMuLaw(input: Byte): Short {
    val bits = input.toInt().inv() and 255
    val magnitude = (((bits and 15) * 8 + 132) shl ((bits ushr 4) and 7)) - 132
    return (if (bits and 128 == 0) magnitude else -magnitude).toShort()
}

@Composable
internal fun ListenOnPhone(link: DesktopLink?) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    var request by remember(link) { mutableIntStateOf(0) }
    var message by remember(link) { mutableIntStateOf(0) }
    val connected = link?.connected?.collectAsState()?.value == true
    DisposableEffect(owner, link) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) request = 0
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(request, link, connected) {
        val id = request
        if (!connected) request = 0
        if (link == null || id == 0 || !connected) return@LaunchedEffect
        try {
            listen(link, id, context) { message = it }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            message = R.string.pc_listen_failed
        } finally {
            link.control(0, id)
            if (request == id) request = 0
        }
    }
    if (message != 0 && (request != 0 || message !in listOf(R.string.pc_listen_wait, R.string.pc_listen_active, R.string.pc_listen_signal, R.string.pc_listen_tab)))
        Text(stringResource(message))
    OutlinedButton(enabled = connected, onClick = {
        if (request != 0) request = 0 else {
            message = R.string.pc_listen_wait
            request = listenIds.updateAndGet { it % 65535 + 1 }
        }
    }) { Text(stringResource(if (request == 0) R.string.pc_listen else R.string.pc_listen_stop)) }
}

private suspend fun listen(link: DesktopLink, id: Int, context: Context, notice: (Int) -> Unit) = coroutineScope {
    val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    val manager = context.getSystemService(AudioManager::class.java)
    val focusLost = CompletableDeferred<Unit>()
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener {
            if (it < 0) focusLost.complete(Unit)
        }.build()
    val done = CompletableDeferred<Int>()
    val events = link.incoming.filter { it.type in STATUS..AUDIO && it.payload.size >= 3 && AgentWire.u16(it.payload, 0) == id }
    var track: AudioTrack? = null
    var focused = false
    var consented = false
    var streamReady = false
    var sourceGeneration = 0
    var audible = false
    var lastSignal = 0L
    fun startPlayback(): AudioTrack {
        focused = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        check(focused)
        val format = AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val output = AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(1920, minimum)).setTransferMode(AudioTrack.MODE_STREAM).build()
        track = output
        output.play()
        return output
    }
    val statusJob = launch(start = CoroutineStart.UNDISPATCHED) {
        events.filter { it.type == STATUS && it.payload.size == 3 }.collect {
            when (AgentWire.u8(it.payload, 2)) {
                1 -> notice(R.string.pc_listen_wait)
                2 -> {
                    sourceGeneration++
                    consented = true
                    audible = false
                    streamReady = true
                    notice(R.string.pc_listen_signal)
                }
                3 -> done.complete(0)
                4 -> done.complete(R.string.pc_listen_no_output)
                5 -> done.complete(R.string.pc_listen_declined)
                7 -> {
                    sourceGeneration++
                    consented = true
                    streamReady = false
                    audible = false
                    notice(R.string.pc_listen_tab)
                }
                else -> done.complete(R.string.pc_listen_failed)
            }
        }
    }
    val playback = launch(start = CoroutineStart.UNDISPATCHED) {
        var previous = -1
        events.filter { it.type == AUDIO && it.payload.size == 164 }.buffer(12, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST).collect {
            if (!streamReady || done.isCompleted) return@collect
            val sequence = AgentWire.u16(it.payload, 2)
            if (sequence == previous) return@collect
            previous = sequence
            val pcm = ShortArray(160) { index -> decodeMuLaw(it.payload[index + 4]) }
            val generation = sourceGeneration
            val starting = track == null
            val hasSignal = pcm.any { it !in -32..32 }
            if (starting && !hasSignal) return@collect
            val output = track ?: startPlayback()
            val written = withContext(Dispatchers.IO) {
                var offset = 0
                while (offset < pcm.size && isActive) {
                    val count = output.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                    if (count <= 0) break
                    offset += count
                }
                offset
            }
            if (written != pcm.size) done.complete(R.string.pc_listen_failed)
            else if (hasSignal && streamReady && generation == sourceGeneration && !done.isCompleted) {
                lastSignal = android.os.SystemClock.elapsedRealtime()
                if (!audible) notice(R.string.pc_listen_active)
                audible = true
            }
        }
    }
    val lease = launch {
        val started = android.os.SystemClock.elapsedRealtime()
        while (isActive) {
            delay(1500)
            val now = android.os.SystemClock.elapsedRealtime()
            if (audible && now - lastSignal > 2500) {
                audible = false
                notice(R.string.pc_listen_signal)
            }
            if (focusLost.isCompleted || !link.connected.value || !link.control(2, id) ||
                !consented && now - started > 60_000) {
                done.complete(R.string.pc_listen_ended)
                break
            }
        }
    }
    try {
        if (!link.control(1, id)) done.complete(R.string.pc_listen_failed)
        notice(done.await())
    } finally {
        statusJob.cancel()
        lease.cancel()
        playback.cancel()
        withContext(NonCancellable) {
            if (track?.playState == AudioTrack.PLAYSTATE_PLAYING) track?.stop()
            playback.join()
            track?.release()
            if (focused) manager.abandonAudioFocusRequest(focus)
        }
    }
}
