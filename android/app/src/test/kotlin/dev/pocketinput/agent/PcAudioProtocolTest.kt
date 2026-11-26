package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.agent.PcAudioWire.audioControl
import java.io.ByteArrayInputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PcAudioProtocolTest {
    @Test
    fun onlyNegotiatedDesktopCommandsReachTheReceivingApp() {
        val payload = bytes(PcAudioWire.OFFER, 1, 128)
        val frame = AgentWire.Frame(PcAudioWire.DESKTOP_COMMAND, 0, payload)
        assertThrows(ProtocolException::class.java) {
            AgentWire.readFrame(ByteArrayInputStream(frame.encode()), allowSnip = true, desktop = true)
        }
        val legacy = DesktopLink(-2, "Legacy PC")
        assertFalse(legacy.audioControl(PcAudioWire.ACCEPT, 32769))
        assertTrue(legacy.audioControl(PcAudioWire.START, 35))
        val received = AgentWire.readFrame(
            ByteArrayInputStream(frame.encode()), allowSnip = true, desktop = true, desktopCommands = true,
        )
        val link = DesktopLink(-1, "Test PC", "scope")
        link.receive(received)
        val offer = runBlocking { withTimeout(1_000) { link.desktopRequests.first() } }
        assertArrayEquals(payload, offer.payload)
        assertThrows(ProtocolException::class.java) {
            link.receive(frame.copy(payload = bytes(PcAudioWire.OFFER, 1, 0)))
        }
    }

    @Test
    fun desktopAudioSurvivesInputLocksAndClosesOnPrivacyLock() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val key = ByteArray(16) { it.toByte() }
        val snip = AgentSnipReceiver({ error("No screenshot requested") }, { false }, {})
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}, snip = snip).use { agent ->
            fun await(matches: (AgentSession.Snapshot) -> Boolean): AgentSession.Snapshot {
                while (true) {
                    val snapshot = checkNotNull(snapshots.poll(2, TimeUnit.SECONDS))
                    if (matches(snapshot)) return snapshot
                }
            }

            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 9, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val active = await { it.id != 0L }
            val desktop = checkNotNull(agent.desktop)
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))

            for (reason in listOf(3, 1)) {
                channel.send(AgentWire.STATUS, bytes(1, reason))
                await { it.blocked == reason }
                assertSame(desktop, agent.desktop)
                assertTrue(desktop.connected.value)
                assertFalse(desktop.send(0x38, bytes(1, 0, 0, 0)))
                assertFalse(agent.enqueue(listOf(AgentWire.motion(5, 8)), active.id))
                assertTrue(desktop.audioControl(PcAudioWire.KEEP, 35))
                val outbound = checkNotNull(channel.next())
                assertArrayEquals(AgentWire.Frame(PcAudioWire.CONTROL, AgentWire.u8(outbound, 3), bytes(2, 35, 0)).encode(), outbound)
            }

            channel.send(AgentWire.STATUS, bytes(1, 2))
            await { it.blocked == 2 }
            assertNull(agent.desktop)
            assertFalse(desktop.connected.value)
            assertFalse(desktop.audioControl(PcAudioWire.KEEP, 35))

            channel.send(AgentWire.STATUS, bytes(1, 3))
            await { it.blocked == 3 }
            val restored = checkNotNull(agent.desktop)
            assertNotEquals(desktop.sessionId, restored.sessionId)
            assertEquals(desktop.audioGrantScope, restored.audioGrantScope)
            assertFalse(restored.send(0x38, bytes(1, 0, 0, 0)))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val resumed = await { it.id != 0L }
            assertNotEquals(active.id, resumed.id)
            assertSame(restored, agent.desktop)
            assertTrue(restored.send(0x38, bytes(1, 0, 0, 0)))
        }
    }

    @Test
    fun rememberedGrantDependsOnBothDeviceAndPairingKey() {
        val key = ByteArray(16) { it.toByte() }
        val scope = AgentWire.audioGrantScope(key, "11:22:33:44:55:66")
        assertEquals(scope, AgentWire.audioGrantScope(key.copyOf(), "11:22:33:44:55:66"))
        assertNotEquals(scope, AgentWire.audioGrantScope(key, "11:22:33:44:55:67"))
        key[0] = 99
        assertNotEquals(scope, AgentWire.audioGrantScope(key, "11:22:33:44:55:66"))
    }
}
