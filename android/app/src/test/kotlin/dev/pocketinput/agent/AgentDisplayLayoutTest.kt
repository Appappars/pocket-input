package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentDisplayLayoutTest {
    private val active = AgentSession.Snapshot(
        id = 1L, capabilities = AgentWire.CAP_POINTER, peer = "", medium = AgentWire.RFCOMM, wireMinor = 4,
    )

    @Test
    fun aFreshPersistentLayoutRequiresAllPartsBeforeItsDisplayOrigins() {
        val modern = active.copy(wireMinor = 5)
        val transfer = AgentDisplayLayout { "paired-computer" }
        val left = bytes(0, 0, 0, 0, 0, 0)
        val top = bytes(0, 0, 0, 0, 0, 1)
        val display = bytes(0x80, 7, 0x38, 4, 0, 3)
        assertThrows(ProtocolException::class.java) { transfer.receiveLayout(active, bytes(0, 1, 2, 3, 4, 5)) }
        assertThrows(ProtocolException::class.java) { transfer.receiveOrigin(modern, left) }
        for (part in 0..3) {
            transfer.receiveLayout(modern, bytes(part, 1, 2, 3, 4, 5))
            if (part == 0) {
                assertThrows(ProtocolException::class.java) { transfer.receiveLayout(modern, bytes(0, 1, 2, 3, 4, 5)) }
            }
        }
        transfer.receiveOrigin(modern, left)
        transfer.receiveOrigin(modern, top)
        val profile = checkNotNull(transfer.receiveDisplay(modern, display, 0L)?.profile)
        assertEquals("paired-computer", profile.scope)
        assertEquals("0102030405".repeat(4), profile.layout)
        transfer.clear()
        assertThrows(ProtocolException::class.java) { transfer.receiveOrigin(modern.copy(id = 2L), left) }
    }

    @Test
    fun aZeroFingerprintAllowsGeometryButDisablesPersistence() {
        val modern = active.copy(wireMinor = 5)
        val transfer = AgentDisplayLayout { "paired-computer" }
        for (part in 0..3) transfer.receiveLayout(modern, bytes(part, 0, 0, 0, 0, 0))
        transfer.receiveOrigin(modern, bytes(0, 0, 0, 0, 0, 0))
        transfer.receiveOrigin(modern, bytes(0, 0, 0, 0, 0, 1))
        val geometry = checkNotNull(transfer.receiveDisplay(modern, bytes(0x80, 7, 0x38, 4, 0, 3), 0L))
        assertEquals(1920, geometry.displays.single().width)
        assertNull(geometry.profile)
    }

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
