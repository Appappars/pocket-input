package dev.pocketinput.agent

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

internal class DesktopLink(val sessionId: Long, val peer: String) {
    private val state = MutableStateFlow(true)
    private val messages = MutableSharedFlow<AgentWire.Frame>(extraBufferCapacity = 512)
    private val queue = ArrayDeque<AgentWire.Command>()
    val connected = state.asStateFlow()
    val incoming = messages.asSharedFlow()

    @Synchronized
    fun send(type: Int, payload: ByteArray): Boolean {
        if (!state.value || type !in REQUESTS || payload.size !in 2..240 || queue.size >= 64) return false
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

    fun receive(frame: AgentWire.Frame) {
        if (state.value && !messages.tryEmit(frame)) throw ProtocolException()
    }

    @Synchronized
    fun close() {
        state.value = false
        queue.clear()
    }

    companion object {
        val TYPES = 0x30..0x42
        val RESPONSES = setOf(0x35, 0x3A, 0x3B, 0x3D, 0x41, 0x42)
        private val REQUESTS = (0x30..0x34).toSet() + setOf(0x38, 0x39, 0x3C, 0x40)
    }
}
