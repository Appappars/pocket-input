package dev.pocketinput.agent

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

internal class DesktopLink(
    val sessionId: Long,
    val peer: String,
    val audioGrantScope: String? = null,
) {
    private val state = MutableStateFlow(true)
    private val messages = MutableSharedFlow<AgentWire.Frame>(extraBufferCapacity = 512)
    private val requests = Channel<AgentWire.Frame>(8)
    private val queue = ArrayDeque<AgentWire.Command>()
    @Volatile private var audioOnly = false
    val connected = state.asStateFlow()
    val incoming = messages.asSharedFlow()
    val desktopRequests = requests.receiveAsFlow()

    @Synchronized
    fun setAudioOnly(value: Boolean) {
        audioOnly = value
        if (value) queue.removeAll { it.type != PcAudioWire.CONTROL }
    }

    @Synchronized
    fun send(type: Int, payload: ByteArray): Boolean {
        if (!state.value || type !in REQUESTS || (audioOnly && type != PcAudioWire.CONTROL) ||
            payload.size !in 2..240 || queue.size >= 64
        ) return false
        queue.addLast(AgentWire.Command(type, payload.copyOf(), reliable = false))
        return true
    }

    @Synchronized
    fun outbound(frame: (AgentWire.Command) -> AgentWire.Frame): ByteArray? {
        if (!state.value || queue.isEmpty()) return null
        val output = ByteArrayOutputStream()
        repeat(minOf(8, queue.size)) { output.write(frame(queue.removeFirst()).encode()) }
        return output.toByteArray()
    }

    @Synchronized
    fun receive(frame: AgentWire.Frame) {
        if (!state.value) return
        when {
            frame.type == PcAudioWire.DESKTOP_COMMAND -> {
                val id = AgentWire.u16(frame.payload, 1)
                val action = AgentWire.u8(frame.payload, 0)
                if (action !in PcAudioWire.OFFER..PcAudioWire.SNIP || id == 0 ||
                    (action != PcAudioWire.CANCEL && id < PcAudioWire.FIRST_DESKTOP_ID) ||
                    !requests.trySend(frame).isSuccess
                ) throw ProtocolException()
            }
            !audioOnly || frame.type in PcAudioWire.STATUS..PcAudioWire.AUDIO -> {
                if (!messages.tryEmit(frame)) throw ProtocolException()
            }
        }
    }

    @Synchronized
    fun close() {
        state.value = false
        queue.clear()
        requests.cancel()
    }

    companion object {
        val TYPES = 0x30..PcAudioWire.DESKTOP_COMMAND
        val RESPONSES = setOf(0x35, 0x3A, 0x3B, 0x3D, 0x41, 0x42)
        private val REQUESTS = (0x30..0x34).toSet() + setOf(0x38, 0x39, 0x3C, 0x40)
    }
}
