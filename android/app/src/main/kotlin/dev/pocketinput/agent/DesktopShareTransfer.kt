package dev.pocketinput.agent

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal object DesktopShareTransfer {
    private const val BEGIN = 0x30
    private const val CHUNK = 0x31
    private const val CHECKPOINT = 0x32
    private const val COMMIT = 0x33
    private const val CANCEL = 0x34
    private const val STATUS = 0x35
    const val TEXT = 1
    const val PNG = 2
    const val MAX_TEXT_BYTES = 64 * 1024
    const val MAX_PNG_BYTES = 2 * 1024 * 1024
    private const val CHUNK_BYTES = 234
    private const val BATCH = 32
    private const val REPLY_MS = 10_000L
    private const val TRANSFER_MS = 120_000L
    private val nextId = AtomicInteger(0)

    enum class Outcome { COPIED, DISCONNECTED, TIMED_OUT, UNKNOWN, REJECTED, BUSY, CLIPBOARD_FAILED }

    private class Disconnected : Exception()
    private class ReplyMissing : Exception()

    private data class Reply(val position: Int, val state: Int) {
        fun failure() = when (state) {
            5 -> Outcome.BUSY
            6 -> Outcome.CLIPBOARD_FAILED
            else -> Outcome.REJECTED
        }
    }

    suspend fun send(
        link: DesktopLink,
        format: Int,
        data: ByteArray,
        progress: (Float) -> Unit,
    ): Outcome = coroutineScope {
        val identity = nextId.updateAndGet { if (it == 65535) 1 else it + 1 }
        val key = payload(identity, 2).array()
        val replies = Channel<Reply>(8)
        val receiver = launch(start = CoroutineStart.UNDISPATCHED) {
            link.incoming.collect { frame ->
                if (frame.type == STATUS && frame.payload.size == 7 && AgentWire.u16(frame.payload, 0) == identity) {
                    replies.trySend(Reply(AgentWire.i32(frame.payload, 2), AgentWire.u8(frame.payload, 6)))
                }
            }
        }
        val disconnect = launch(start = CoroutineStart.UNDISPATCHED) {
            link.connected.first { !it }
            replies.close(Disconnected())
        }
        var committed = false
        var started = false

        suspend fun transmit(kind: Int, payload: ByteArray, accepted: () -> Unit = {}) {
            withTimeoutOrNull(REPLY_MS) {
                while (!link.send(kind, payload)) {
                    if (!link.connected.value) throw Disconnected()
                    delay(10)
                }
                accepted()
            } ?: throw ReplyMissing()
        }

        suspend fun await() = withTimeoutOrNull(REPLY_MS) { replies.receive() } ?: throw ReplyMissing()

        try {
            withTimeoutOrNull(TRANSFER_MS) {
                transmit(BEGIN, payload(identity, 7).put(format.toByte()).putInt(data.size).array()) { started = true }
                val ready = await()
                if (ready != Reply(0, 1)) return@withTimeoutOrNull ready.failure()
                var offset = 0
                while (offset < data.size) {
                    repeat(BATCH) {
                        if (offset < data.size) {
                            val count = minOf(CHUNK_BYTES, data.size - offset)
                            val chunk = payload(identity, 6 + count).putInt(offset).put(data, offset, count)
                            transmit(CHUNK, chunk.array())
                            offset += count
                        }
                    }
                    transmit(CHECKPOINT, payload(identity, 6).putInt(offset).array())
                    val receipt = await()
                    if (receipt != Reply(offset, 2)) return@withTimeoutOrNull receipt.failure()
                    progress(offset.toFloat() / data.size)
                }
                transmit(COMMIT, key) { committed = true }
                val result = await()
                if (result == Reply(data.size, 3)) Outcome.COPIED else result.failure()
            } ?: if (committed) Outcome.UNKNOWN else Outcome.TIMED_OUT
        } catch (_: Disconnected) {
            if (committed) Outcome.UNKNOWN else Outcome.DISCONNECTED
        } catch (_: ReplyMissing) {
            if (committed) Outcome.UNKNOWN else Outcome.TIMED_OUT
        } finally {
            if (started && !committed) link.send(CANCEL, key)
            receiver.cancel()
            disconnect.cancel()
            replies.cancel()
        }
    }

    private fun payload(identity: Int, size: Int) =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).putShort(identity.toShort())
}
