package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertEquals
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class FakeChannel : AgentChannel {
    override val input = PipedInputStream()
    private val toAgent = PipedOutputStream(input)
    private val outbound = LinkedBlockingQueue<ByteArray>()
    private var sequence = 0
    override val address = "fake"
    override val peer = "test PC"
    override val medium = AgentWire.RFCOMM

    override fun write(data: ByteArray) {
        outbound.add(data)
    }

    fun authenticate(key: ByteArray) {
        val nonce = ByteArray(16) { (20 + it).toByte() }
        toAgent.write(bytes(0xA5, 1, 24, 0) + nonce + ByteArray(8))
        toAgent.flush()
        val reply = checkNotNull(next())
        assertEquals(28, reply.size)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val message = "pocketinput/v1/windows".toByteArray(Charsets.US_ASCII) +
            bytes(medium) + nonce + reply.copyOfRange(4, 20)
        toAgent.write(bytes(0xA5, 1, 24, 2) + nonce + mac.doFinal(message).copyOf(8))
        toAgent.flush()
        assertEquals(0, expect(AgentWire.HELLO).seq)
    }

    fun send(type: Int, payload: ByteArray) {
        toAgent.write(AgentWire.Frame(type, sequence++, payload).encode())
        toAgent.flush()
    }

    fun origin(id: Int, value: Int, axis: Int) =
        send(AgentWire.DISPLAY_ORIGIN, bytes(id, value, value shr 8, value shr 16, value shr 24, axis))

    fun ack(frame: AgentWire.Frame) = send(AgentWire.ACK, bytes(frame.seq, 0, 0))

    fun next(timeoutMillis: Long = 1_000L) = outbound.poll(timeoutMillis, TimeUnit.MILLISECONDS)

    fun expect(type: Int): AgentWire.Frame {
        val frame = AgentWire.readFrame(ByteArrayInputStream(checkNotNull(next()) { "No reply for type $type" }))
        assertEquals(type, frame.type)
        return frame
    }

    override fun close() {
        toAgent.close()
        input.close()
    }
}
