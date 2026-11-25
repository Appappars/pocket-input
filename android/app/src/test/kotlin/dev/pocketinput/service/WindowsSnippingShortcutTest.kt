package dev.pocketinput.service

import dev.pocketinput.agent.AgentSession
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.agent.FakeChannel
import dev.pocketinput.hid.HidInputQueueTest.Companion.KEYBOARD
import dev.pocketinput.hid.HidInputQueueTest.Companion.key
import dev.pocketinput.hid.HidInputQueueTest.Rig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WindowsSnippingShortcutTest {
    @Test
    fun agentTapsSAndClearsModifiersOnTheCurrentSession() {
        val channel = FakeChannel()
        val activeSessions = LinkedBlockingQueue<Long>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { if (it.id != 0L) activeSessions.add(it.id) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, AgentWire.CAP_CONTROL or AgentWire.CAP_LOCK))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val sessionId = checkNotNull(activeSessions.poll(2, TimeUnit.SECONDS))
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))

            val commands = RoutedInput.windowsSnippingAgentCommands()
            assertFalse(agent.enqueue(commands, sessionId - 1))
            assertTrue(agent.enqueue(commands, sessionId))
            val clear = channel.expect(AgentWire.MODIFIERS)
            assertArrayEquals(bytes(0, 255), clear.payload)
            channel.ack(clear)
            val tap = channel.expect(AgentWire.KEY)
            assertArrayEquals(bytes(0x0A, 0x16, 0), tap.payload)
            channel.ack(tap)
            val release = channel.expect(AgentWire.MODIFIERS)
            assertArrayEquals(bytes(0, 255), release.payload)
            channel.ack(release)

            agent.setInputEnabled(false)
            assertFalse(agent.enqueue(commands, sessionId))
        }
    }

    @Test
    fun hidSendsAKeyboardReportAndRetriesItsRelease() {
        val rig = Rig().connected()
        val usage = RoutedInput.WINDOWS_SNIPPING_USAGE
        val modifiers = RoutedInput.WINDOWS_SNIPPING_MODIFIERS
        assertFalse(rig.queue.keyTap(usage, modifiers, expectedSessionId = 2))
        assertTrue(rig.queue.keyTap(usage, modifiers, expectedSessionId = 1))
        rig.clock.advance(0)
        rig.failuresRemaining = 1
        rig.clock.advance(100)

        assertEquals(listOf(key(0x0A, 0x16), key(0), key(0)), rig.reports)
        assertArrayEquals(ByteArray(8), rig.queue.currentReport(KEYBOARD))
    }
}
