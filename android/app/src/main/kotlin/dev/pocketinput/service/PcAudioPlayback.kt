package dev.pocketinput.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.SystemClock
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.agent.DesktopLink
import dev.pocketinput.agent.PcAudioWire
import dev.pocketinput.agent.PcAudioWire.audioControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PcAudioPlayback(context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    suspend fun listen(link: DesktopLink, id: Int, command: Int, notice: (Int, PcAudioOutput?) -> Unit): Int = try {
        play(link, id, command, notice)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: RuntimeException) {
        R.string.pc_listen_failed
    }

    private suspend fun play(
        link: DesktopLink,
        id: Int,
        command: Int,
        notice: (Int, PcAudioOutput?) -> Unit,
    ): Int = coroutineScope {
        val end = CompletableDeferred<Int>()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { if (it < 0) end.complete(R.string.pc_listen_focus_lost) }
            .build()
        val extended = link.audioGrantScope != null
        val blocks = Channel<AgentWire.Frame>(12, BufferOverflow.DROP_OLDEST)
        var track: AudioTrack? = null
        var focused = false
        var ready = false
        var sourceChosen = false
        var generation = 0
        var audible = false
        var writtenFrames = 0L
        var nextSignalFrame: Long? = null
        var pendingSince = 0L
        var lastAudible = 0L
        val routingChanged = AudioRouting.OnRoutingChangedListener { route ->
            if (route === track && audible && !end.isCompleted) {
                notice(R.string.pc_listen_active, route.currentPcAudioOutput())
            }
        }

        fun signal(now: Long) {
            val sample = nextSignalFrame
            val head = track?.playbackHeadPosition?.toUInt()?.toLong() ?: 0L
            if (sample != null && head > sample) {
                nextSignalFrame = null
                lastAudible = now
                if (!audible) {
                    if (extended && !link.audioControl(PcAudioWire.PLAYING, id)) {
                        end.complete(R.string.pc_listen_ended)
                        return
                    }
                    audible = true
                    notice(R.string.pc_listen_active, track?.currentPcAudioOutput())
                }
            } else if (sample != null && now - pendingSince > PLAYBACK_TIMEOUT_MS) {
                end.complete(R.string.pc_listen_failed)
            } else if (audible && now - lastAudible > SILENCE_MS) {
                if (extended && !link.audioControl(PcAudioWire.SILENCE, id)) {
                    end.complete(R.string.pc_listen_ended)
                    return
                }
                audible = false
                notice(R.string.pc_listen_signal, null)
            }
        }

        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
            link.incoming.collect { frame ->
                if (frame.type !in PcAudioWire.STATUS..PcAudioWire.AUDIO ||
                    frame.payload.size < 3 || AgentWire.u16(frame.payload, 0) != id || end.isCompleted
                ) return@collect
                if (frame.type == PcAudioWire.AUDIO) {
                    if (ready && frame.payload.size == 164) blocks.trySend(frame)
                    return@collect
                }
                if (frame.payload.size != 3) return@collect
                when (AgentWire.u8(frame.payload, 2)) {
                    1 -> if (command == PcAudioWire.START && !sourceChosen) notice(R.string.pc_listen_wait, null)
                    2, 7 -> {
                        val system = AgentWire.u8(frame.payload, 2) == 2
                        if (sourceChosen && ready == system) return@collect
                        generation++
                        sourceChosen = true
                        ready = system
                        audible = false
                        nextSignalFrame = null
                        while (blocks.tryReceive().isSuccess) Unit
                        notice(if (system) R.string.pc_listen_signal else R.string.pc_listen_tab, null)
                    }
                    3 -> end.complete(0)
                    4 -> end.complete(R.string.pc_listen_no_output)
                    5 -> end.complete(R.string.pc_listen_declined)
                    else -> end.complete(R.string.pc_listen_source_failed)
                }
            }
        }
        val output = launch(start = CoroutineStart.UNDISPATCHED) {
            var previous = -1
            for (block in blocks) {
                if (!ready || end.isCompleted || !link.connected.value) continue
                val sequence = AgentWire.u16(block.payload, 2)
                if (sequence == previous) continue
                previous = sequence
                val pcm = ShortArray(160) { index -> decodeMuLaw(block.payload[index + 4]) }
                val firstSignal = pcm.indexOfFirst { it !in -32..32 }
                if (track == null && firstSignal < 0) continue
                val source = generation
                if (track == null) {
                    focused = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    if (!focused) {
                        end.complete(R.string.pc_listen_focus_lost)
                        break
                    }
                    openTrack().also {
                        track = it
                        runCatching { it.addOnRoutingChangedListener(routingChanged, null) }
                        it.play()
                    }
                }
                val sink = checkNotNull(track)
                signal(SystemClock.elapsedRealtime())
                if (end.isCompleted) break
                val count = withContext(Dispatchers.IO) {
                    var offset = 0
                    while (offset < pcm.size && isActive) {
                        val size = sink.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                        if (size <= 0) break
                        offset += size
                    }
                    offset
                }
                val first = writtenFrames + firstSignal
                writtenFrames += count
                if (count != pcm.size) {
                    end.complete(R.string.pc_listen_failed)
                } else if (firstSignal >= 0 && source == generation && nextSignalFrame == null && !end.isCompleted) {
                    nextSignalFrame = first
                    pendingSince = SystemClock.elapsedRealtime()
                    signal(pendingSince)
                }
            }
        }
        val lease = launch {
            val started = SystemClock.elapsedRealtime()
            var lastKeep = started
            while (isActive) {
                delay(100)
                val now = SystemClock.elapsedRealtime()
                if (!link.connected.value || (!sourceChosen && now - started > CONSENT_TIMEOUT_MS)) {
                    end.complete(R.string.pc_listen_ended)
                    break
                }
                if (now - lastKeep >= KEEP_MS) {
                    lastKeep = now
                    if (!link.audioControl(PcAudioWire.KEEP, id)) {
                        end.complete(R.string.pc_listen_ended)
                        break
                    }
                }
                if (ready && !end.isCompleted) signal(now)
            }
        }
        try {
            if (!link.audioControl(command, id)) end.complete(R.string.pc_listen_failed)
            end.await()
        } finally {
            reader.cancel()
            lease.cancel()
            output.cancel()
            blocks.cancel()
            withContext(NonCancellable) {
                track?.let {
                    runCatching { it.removeOnRoutingChangedListener(routingChanged) }
                    runCatching { it.pause() }
                    runCatching { it.flush() }
                }
                output.cancelAndJoin()
                try {
                    track?.release()
                } finally {
                    if (focused) manager.abandonAudioFocusRequest(focus)
                }
            }
        }
    }

    private fun openTrack(): AudioTrack {
        val format = AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(1920, minimum)).setTransferMode(AudioTrack.MODE_STREAM).build()
    }

    private companion object {
        const val RATE = 16_000
        const val KEEP_MS = 1_500L
        const val SILENCE_MS = 2_500L
        const val PLAYBACK_TIMEOUT_MS = 4_000L
        const val CONSENT_TIMEOUT_MS = 60_000L
    }
}

internal fun decodeMuLaw(input: Byte): Short {
    val bits = input.toInt().inv() and 255
    val magnitude = (((bits and 15) * 8 + 132) shl ((bits ushr 4) and 7)) - 132
    return (if (bits and 128 == 0) magnitude else -magnitude).toShort()
}
