package dev.pocketinput.agent

import dev.pocketinput.service.decodeMuLaw
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DesktopLoopbackTest {
    @Test fun desktopControlsUseTheAuthenticatedSessionAndPreserveInput() {
        val snip = AgentSnipReceiver({ error("No screenshot requested") }, { false }, {})
        loopback(emptyList(), drive = { drive ->
            drive.withAgent(snip) { agent ->
                agent.start()
                val generation = drive.await { it.id != 0L && it.wireMinor == AgentWire.DESKTOP_COMMANDS_MINOR }.id
                val link = checkNotNull(agent.desktop)
                assertEquals(generation, link.sessionId)
                runBlocking {
                    val frames = Channel<AgentWire.Frame>(128)
                    val reader = launch(start = CoroutineStart.UNDISPATCHED) {
                        link.incoming.collect { frames.send(it) }
                    }
                    suspend fun next(type: Int): ByteArray = withTimeout(5000) {
                        var frame = frames.receive()
                        while (frame.type != type) frame = frames.receive()
                        frame.payload
                    }
                    try {
                        val outcome = DesktopShareTransfer.send(link, DesktopShareTransfer.TEXT,
                            "Pocket Input ✓".repeat(3000).toByteArray()) {}
                        assertEquals(DesktopShareTransfer.Outcome.COPIED, outcome)
                        assertTrue(link.send(0x38, byteArrayOf(51, 0, 0, 0)))
                        assertEquals(51, AgentWire.i32(next(0x3A), 0))
                        assertTrue(next(0x3B).decodeToString().endsWith("Loopback playerExample lesson"))
                        val command = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(51).putInt(1).put(2).putInt(3).put(0).array()
                        assertTrue(link.send(0x3C, command))
                        assertEquals(0, AgentWire.u8(next(0x3D), 8))
                        assertTrue(link.send(0x40, byteArrayOf(1, 7, 0)))
                        assertEquals(1, AgentWire.u8(next(0x41), 2))
                        assertTrue(agent.enqueue(listOf(AgentWire.motion(7, 5))))
                        drive.awaitInputFence(agent)
                        assertEquals(2, AgentWire.u8(next(0x41), 2))
                        val block = next(0x42)
                        assertEquals(7, AgentWire.u16(block, 0))
                        assertArrayEquals(ByteArray(160) { it.toByte() }, block.copyOfRange(4, block.size))
                        assertEquals(-32124, decodeMuLaw(block[4]).toInt())
                        assertTrue(link.send(0x40, byteArrayOf(0, 7, 0)))
                        assertEquals(3, AgentWire.u8(next(0x41), 2))
                        drive.awaitInputFence(agent)
                    } finally {
                        reader.cancel()
                    }
                }
                agent.close()
                assertFalse(link.connected.value)
                assertFalse(link.send(0x38, byteArrayOf(51, 0, 0, 0)))
            }
        }, simulateDesktop = true)
    }
}
