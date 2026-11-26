package dev.pocketinput.service

import android.content.Context
import android.os.SystemClock
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.agent.DesktopLink
import dev.pocketinput.agent.PcAudioWire
import dev.pocketinput.agent.PcAudioWire.audioControl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class PcAudioState(
    val peer: String? = null,
    val message: Int = 0,
    val offer: Long = 0,
    val listening: Boolean = false,
    val remembered: Boolean = false,
    val output: PcAudioOutput? = null,
)

internal class PcAudio(
    context: Context,
    private val setForegroundPlayback: (Boolean) -> Boolean,
    private val changed: (PcAudioState) -> Unit,
    private val requestSnip: (Int) -> Boolean,
) {
    private data class Offer(val id: Int, val token: Long, val expires: Long)
    private data class Stream(val link: DesktopLink, val id: Int, val command: Int)

    private val preferences = context.getSharedPreferences("pc_audio", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val state = MutableStateFlow(PcAudioState())
    private val playback = PcAudioPlayback(context)
    private var link: DesktopLink? = null
    private var requestJob: Job? = null
    private var expiry: Job? = null
    private var player: Job? = null
    private var offer: Offer? = null
    private var stream: Stream? = null
    private var requestId = 0
    private var offerToken = 0L
    private var mediaForeground = false
    val status = state.asStateFlow()

    fun attach(next: DesktopLink?) {
        if (next === link) return
        val wasListening = stream != null
        stop(R.string.pc_listen_ended)
        requestJob?.cancel()
        link = next
        publish(if (wasListening) R.string.pc_listen_ended else 0)
        requestJob = next?.let {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                next.desktopRequests.collect { frame ->
                    if (link !== next || !next.connected.value) return@collect
                    val id = AgentWire.u16(frame.payload, 1)
                    when (AgentWire.u8(frame.payload, 0)) {
                        PcAudioWire.OFFER -> receiveOffer(next, id)
                        PcAudioWire.CANCEL -> {
                            if (offer?.id == id) clearOffer()
                            if (stream?.id == id) stop(R.string.pc_listen_ended, sendControl = false)
                        }
                        PcAudioWire.SNIP -> if (!requestSnip(id)) {
                            next.audioControl(PcAudioWire.SNIP_FAILED, id)
                        }
                    }
                }
            }
        }
    }

    private fun receiveOffer(source: DesktopLink, id: Int) {
        if (source.audioGrantScope == null || offer?.id == id || stream?.id == id) return
        if (offer != null || player != null) {
            source.audioControl(PcAudioWire.DECLINE, id)
            return
        }
        if (remembered(source)) {
            start(Stream(source, id, PcAudioWire.ACCEPT))
            return
        }
        val pending = Offer(id, ++offerToken, SystemClock.elapsedRealtime() + OFFER_TIMEOUT_MS)
        offer = pending
        publish()
        expiry = scope.launch {
            delay(OFFER_TIMEOUT_MS)
            answer(pending.token, allow = false)
        }
    }

    fun answer(token: Long, allow: Boolean, remember: Boolean = false) {
        val pending = offer?.takeIf { it.token == token } ?: return
        val source = link?.takeIf { it.connected.value } ?: return clearOffer()
        clearOffer()
        if (!allow || SystemClock.elapsedRealtime() >= pending.expires) {
            source.audioControl(PcAudioWire.DECLINE, pending.id)
            return
        }
        val grant = source.audioGrantScope ?: return
        if (start(Stream(source, pending.id, PcAudioWire.ACCEPT)) && remember) {
            preferences.edit().putString(GRANT, grant).apply()
            publish()
        }
    }

    fun forget() {
        if (!remembered(link)) return
        preferences.edit().remove(GRANT).apply()
        publish()
    }

    fun start() {
        val source = link?.takeIf { it.connected.value } ?: return
        if (offer != null || player != null) return
        requestId = requestId % (PcAudioWire.FIRST_DESKTOP_ID - 1) + 1
        start(Stream(source, requestId, PcAudioWire.START))
    }

    private fun start(next: Stream): Boolean {
        if (player != null) return false
        if (!setForegroundPlayback(true)) {
            if (next.command == PcAudioWire.ACCEPT) next.link.audioControl(PcAudioWire.PLAYBACK_FAILED, next.id)
            publish(R.string.pc_listen_failed)
            return false
        }
        stream = next
        mediaForeground = true
        publish(if (next.command == PcAudioWire.START) R.string.pc_listen_wait else R.string.pc_listen_connecting)
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val result = playback.listen(next.link, next.id, next.command) { message, output ->
                if (stream === next) publish(message, output)
            }
            finish(next, result)
        }
        player = task
        task.invokeOnCompletion {
            scope.launch {
                if (player === task) {
                    player = null
                    if (mediaForeground) {
                        mediaForeground = false
                        setForegroundPlayback(false)
                    }
                }
            }
        }
        task.start()
        return true
    }

    fun stop(message: Int = 0, sendControl: Boolean = true) {
        val pending = offer
        if (pending != null && sendControl) link?.audioControl(PcAudioWire.DECLINE, pending.id)
        clearOffer()
        val current = stream ?: return
        if (sendControl) current.link.audioControl(PcAudioWire.STOP, current.id)
        stream = null
        player?.cancel()
        publish(message)
    }

    private fun finish(current: Stream, result: Int) {
        if (stream !== current) return
        stream = null
        val failure = result == R.string.pc_listen_failed || result == R.string.pc_listen_focus_lost
        val action = if (failure && current.link.audioGrantScope != null) PcAudioWire.PLAYBACK_FAILED else PcAudioWire.STOP
        current.link.audioControl(action, current.id)
        publish(result)
    }

    private fun clearOffer() {
        if (offer == null) return
        offer = null
        expiry?.cancel()
        expiry = null
        publish()
    }

    private fun remembered(source: DesktopLink?) =
        source?.audioGrantScope?.let { it == preferences.getString(GRANT, null) } == true

    private fun publish(message: Int = state.value.message, output: PcAudioOutput? = state.value.output) {
        val next = PcAudioState(
            peer = link?.peer,
            message = message,
            offer = offer?.token ?: 0,
            listening = stream != null,
            remembered = remembered(link),
            output = output.takeIf { stream != null && message == R.string.pc_listen_active },
        )
        if (state.value != next) {
            state.value = next
            changed(next)
        }
    }

    fun close() {
        stop()
        scope.cancel()
    }

    private companion object {
        const val GRANT = "audio_grant"
        const val OFFER_TIMEOUT_MS = 55_000L
    }
}
