package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.agent.AgentWire.u16
import dev.pocketinput.agent.AgentWire.u8
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.BitSet
import java.util.concurrent.atomic.AtomicLong

internal sealed interface SnipState {
    val id: Long

    data object Idle : SnipState { override val id = 0L }
    data class Pending(override val id: Long) : SnipState
    data class Receiving(override val id: Long) : SnipState
    data class Ready(override val id: Long, val file: File) : SnipState
    data class Cancelled(override val id: Long) : SnipState
    data class Failed(override val id: Long, val reason: SnipFailure) : SnipState
}

internal fun SnipState.accepts(next: SnipState): Boolean = when (next) {
    SnipState.Idle -> false
    is SnipState.Pending -> next.id > id
    is SnipState.Receiving -> this is SnipState.Pending && next.id == id
    else -> (this is SnipState.Pending || this is SnipState.Receiving) && next.id == id
}

internal enum class SnipFailure { BUSY, UNAVAILABLE, TIMEOUT, INVALID_IMAGE, DISCONNECTED }

internal class AgentSnipReceiver(
    private val createFile: () -> File,
    private val validateImage: (File) -> Boolean,
    private val report: (SnipState) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private class Request(val id: Long, val wireId: Int, val deadline: Long) {
        var sent = false
        var file: File? = null
        var output: OutputStream? = null
        var expected = 0
        var received = 0
        var idleDeadline = Long.MAX_VALUE
    }

    private val state = Any()
    private var active: Request? = null
    private var lastId = 0
    private var cancelId = 0
    private val desktopRequests = BitSet()

    fun request(desktopId: Int? = null, desktopCommands: Boolean = false): Boolean = synchronized(state) {
        if (active != null) return false
        val wireId = if (desktopId != null) {
            if (!desktopCommands || desktopId !in PcAudioWire.FIRST_DESKTOP_ID..0xFFFF ||
                desktopRequests[desktopId]
            ) return false
            desktopRequests.set(desktopId)
            desktopId
        } else {
            val maxPhoneId = if (desktopCommands) PcAudioWire.FIRST_DESKTOP_ID - 1 else 0xFFFF
            if (lastId >= maxPhoneId) return false
            ++lastId
        }
        val entry = Request(ids.incrementAndGet(), wireId, clock() + REQUEST_TIMEOUT)
        active = entry
        report(SnipState.Pending(entry.id))
        true
    }

    fun cancel(id: Long) = synchronized(state) {
        val entry = active?.takeIf { it.id == id } ?: return
        cancel(entry, SnipState.Cancelled(id))
    }

    fun cancelSelection() = synchronized(state) {
        val entry = active?.takeIf { it.file == null } ?: return
        cancel(entry, SnipState.Cancelled(entry.id))
    }

    fun interrupt() = synchronized(state) {
        active?.let { end(it, SnipState.Failed(it.id, SnipFailure.DISCONNECTED)) }
        cancelId = 0
    }

    fun expire() = synchronized(state) {
        val entry = active ?: return
        if (clock() >= minOf(entry.deadline, entry.idleDeadline)) {
            cancel(entry, SnipState.Failed(entry.id, SnipFailure.TIMEOUT))
        }
    }

    fun poll(): AgentWire.Command? = synchronized(state) {
        if (cancelId != 0) {
            val command = command(AgentWire.SNIP_CANCEL, cancelId)
            cancelId = 0
            return command
        }
        val entry = active?.takeUnless { it.sent } ?: return null
        entry.sent = true
        command(AgentWire.SNIP_REQUEST, entry.wireId)
    }

    fun receive(frame: AgentWire.Frame, isOpen: () -> Boolean = { true }) {
        val payload = frame.payload
        val id = u16(payload, 0)
        val completed = synchronized(state) {
            if (!isOpen()) return
            expire()
            val entry = active
            if (entry?.wireId != id) {
                if (id !in 1..lastId && !desktopRequests[id]) throw ProtocolException()
                return
            }
            if (!entry.sent) throw ProtocolException()
            try {
                when (frame.type) {
                    AgentWire.SNIP_BEGIN -> begin(entry, AgentWire.i32(payload, 2))
                    AgentWire.SNIP_CHUNK -> chunk(entry, payload)
                    AgentWire.SNIP_STATUS -> return@synchronized status(entry, u8(payload, 2))
                }
            } catch (_: IOException) {
                cancel(entry, SnipState.Failed(entry.id, SnipFailure.UNAVAILABLE))
            }
            null
        } ?: return

        val (entry, file) = completed
        val valid = runCatching { isBoundedSnipPng(file) && validateImage(file) }.getOrDefault(false)
        synchronized(state) {
            expire()
            if (active !== entry || !isOpen()) return
            end(entry, if (valid) SnipState.Ready(entry.id, file) else SnipState.Failed(entry.id, SnipFailure.INVALID_IMAGE))
        }
    }

    private fun begin(entry: Request, size: Int) {
        if (entry.file != null || size !in 1..MAX_BYTES) return invalid(entry)
        val file = createFile()
        entry.file = file
        entry.output = file.outputStream().buffered()
        entry.expected = size
        entry.idleDeadline = clock() + TRANSFER_TIMEOUT
        report(SnipState.Receiving(entry.id))
    }

    private fun chunk(entry: Request, payload: ByteArray) {
        val stream = entry.output ?: return invalid(entry)
        val size = payload.size - 2
        if (size > entry.expected - entry.received) return invalid(entry)
        stream.write(payload, 2, size)
        entry.received += size
        entry.idleDeadline = clock() + TRANSFER_TIMEOUT
    }

    private fun status(entry: Request, status: Int): Pair<Request, File>? {
        when (status) {
            0 -> end(entry, SnipState.Cancelled(entry.id))
            1 -> end(entry, SnipState.Failed(entry.id, SnipFailure.UNAVAILABLE))
            2 -> end(entry, SnipState.Failed(entry.id, SnipFailure.BUSY))
            3 -> {
                val file = entry.file
                if (file == null || entry.received != entry.expected) {
                    invalid(entry)
                } else {
                    entry.output?.close()
                    entry.output = null
                    return entry to file
                }
            }
            else -> invalid(entry)
        }
        return null
    }

    private fun invalid(entry: Request) = cancel(entry, SnipState.Failed(entry.id, SnipFailure.INVALID_IMAGE))

    private fun cancel(entry: Request, result: SnipState) {
        if (entry.sent) cancelId = entry.wireId
        end(entry, result)
    }

    private fun end(entry: Request, result: SnipState) {
        active = null
        runCatching { entry.output?.close() }
        if (result !is SnipState.Ready) entry.file?.delete()
        report(result)
    }

    private fun command(type: Int, id: Int) =
        AgentWire.Command(type, bytes(id, id shr 8), reliable = false)

    companion object {
        const val MAX_BYTES = 2 * 1024 * 1024
        private const val REQUEST_TIMEOUT = 90_000L
        private const val TRANSFER_TIMEOUT = 20_000L
        private val ids = AtomicLong()
    }
}
