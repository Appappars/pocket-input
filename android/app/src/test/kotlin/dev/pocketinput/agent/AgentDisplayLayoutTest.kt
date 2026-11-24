package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentDisplayLayoutTest {
    private val active = AgentSession.Snapshot(
        id = 1L, capabilities = AgentWire.CAP_POINTER, peer = "", medium = AgentWire.RFCOMM, wireMinor = 4,
    )

    @Test
    fun malformedOrSpuriousOriginsAreRejected() {
        val body = bytes(0, 0, 0, 0, 0, 0)
        val layout = AgentDisplayLayout()
        assertThrows(ProtocolException::class.java) { layout.receiveOrigin(active.copy(id = 0L), body) }
        assertThrows(ProtocolException::class.java) { layout.receiveOrigin(active.copy(wireMinor = 3), body) }
        assertThrows(ProtocolException::class.java) { layout.receiveOrigin(active.copy(medium = AgentWire.BLE), body) }
        assertThrows(ProtocolException::class.java) { layout.receiveOrigin(active, body.copyOf(5)) }
        assertThrows(ProtocolException::class.java) { layout.receiveOrigin(active, bytes(0, 0, 0, 0, 0, 2)) }

        layout.receiveOrigin(active, body)
        assertThrows(ProtocolException::class.java) { layout.receiveOrigin(active, body) }
        assertThrows(ProtocolException::class.java) { layout.receiveOrigin(active, bytes(1, 0, 0, 0, 0, 1)) }
    }

    @Test
    fun anOriginPairCannotBeReusedForAnotherGeometryRecord() {
        val layout = AgentDisplayLayout()
        val display = bytes(0x80, 7, 0x38, 4, 0, 1)
        layout.receiveOrigin(active, bytes(0, 0, 0, 0, 0, 0))
        assertThrows(ProtocolException::class.java) { layout.receiveDisplay(active, display, 0L) }
        layout.receiveOrigin(active, bytes(0, 0, 0, 0, 0, 1))
        assertNull(layout.receiveDisplay(active, display, 0L))
        assertThrows(ProtocolException::class.java) { layout.receiveOrigin(active, bytes(0, 0, 0, 0, 0, 0)) }
        layout.receiveOrigin(active, bytes(1, 0, 0, 0, 0, 0))
        layout.receiveOrigin(active, bytes(1, 0, 0, 0, 0, 1))
        val geometry = layout.receiveDisplay(active, bytes(0x80, 7, 0x38, 4, 1, 2), 0L)
        assertNotNull(geometry)
        assertThrows(ProtocolException::class.java) {
            layout.receiveOrigin(active.copy(geometry = geometry), bytes(2, 0, 0, 0, 0, 0))
        }
    }
}
