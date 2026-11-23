package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class AgentWireTest {
    private val key = ByteArray(16) { it.toByte() }
    private val windowsNonce = ByteArray(16) { (16 + it).toByte() }
    private val androidNonce = ByteArray(16) { (32 + it).toByte() }
    private val challenge = bytes(0xA5, 1, 24, 0) + windowsNonce + ByteArray(8)
    private val proof = bytes(0xA5, 1, 24, 2) + windowsNonce +
        bytes(0xE2, 0x6F, 0x99, 0xEC, 0xA8, 0x33, 0x11, 0x99)

    @Test
    fun bluetoothFragmentationPreservesEachHalfOfThePythonAuthVector() {
        val written = mutableListOf<ByteArray>()
        val input = object : ByteArrayInputStream(challenge + proof) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, if (pos < 20) 20 - pos else 3))
        }
        AgentWire.authenticate(input, written::add, key, AgentWire.BLE) { androidNonce }
        assertArrayEquals(
            bytes(0xA5, 1, 24, 1) + androidNonce +
                bytes(0x1B, 0x1D, 0xCF, 0xE8, 0x35, 0x6D, 0x5D, 0xC1),
            written.single(),
        )
    }

    @Test
    fun transportBindingRejectsAReplayOnRfcomm() {
        val refusal = assertThrows(AuthenticationException::class.java) {
            AgentWire.authenticate(ByteArrayInputStream(challenge + proof), {}, key, AgentWire.RFCOMM) { androidNonce }
        }
        assertArrayEquals(bytes(1, 0x22, 2, 0, 4, 0), refusal.response)
    }

    @Test
    fun receiveWindowRejectsConflictingDuplicatesAndWraps() {
        val window = AgentWire.ReceiveWindow()
        val frame = { seq: Int -> AgentWire.Frame(AgentWire.HEARTBEAT, seq, bytes(1, 0, 255)) }
        repeat(256) { assertTrue(window.accept(frame(it))) }
        assertTrue(window.accept(frame(0)))
        assertFalse(window.accept(frame(255)))
        assertThrows(ProtocolException::class.java) {
            window.accept(AgentWire.Frame(AgentWire.STATUS, 255, bytes(0, 0)))
        }
        assertThrows(ProtocolException::class.java) { window.accept(frame(224)) }
    }

    @Test
    fun invalidPayloadLengthClosesWithoutSearchingForANewHeader() {
        val input = ByteArrayInputStream(bytes(1, AgentWire.HEARTBEAT, 7, 0, 1, 0))
        assertThrows(ProtocolException::class.java) { AgentWire.readFrame(input) }
        assertEquals(2, input.available())
    }

    @Test
    fun textDoesNotSplitScalarAcrossChunksAndDisallowsNulOrUnpairedSurrogates() {
        val frames = checkNotNull(AgentWire.textCommands("a".repeat(63) + "🙂"))
        assertArrayEquals(bytes(62, 97, 0, 0, 0, 1), frames[31].payload)
        assertArrayEquals(bytes(0, 0x3d, 0xd8, 0x42, 0xde, 1), frames[32].payload)
        assertNull(AgentWire.textCommands("\u0000"))
        assertNull(AgentWire.textCommands("\uD83D"))
    }
}
