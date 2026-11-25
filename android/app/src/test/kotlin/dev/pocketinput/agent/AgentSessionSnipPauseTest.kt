package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AgentSessionSnipPauseTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun pausingCancelsSelectionBeforeReleasingASentDrag() = withSnip { agent, channel, events ->
        assertTrue(agent.requestSnip(agent.snapshot.id))
        val request = channel.expect(AgentWire.SNIP_REQUEST)
        val id = events.next().id
        assertTrue(agent.setButtons(1, true))
        val held = channel.expect(AgentWire.BUTTON)
        assertArrayEquals(bytes(1, 1, 0, 0), held.payload)

        // The requested release is still in the Android queue while Windows holds the button.
        assertTrue(agent.setButtons(1, false))
        agent.setInputEnabled(false)
        assertEquals(SnipState.Cancelled(id), events.next())
        assertArrayEquals(request.payload, channel.expect(AgentWire.SNIP_CANCEL).payload)
        channel.ack(held)
        releaseInput(channel)
        assertTrue(agent.isOpen())
    }

    @Test
    fun pausingWithoutAHeldButtonKeepsTheSelection() = withSnip { agent, channel, events ->
        assertTrue(agent.requestSnip(agent.snapshot.id))
        channel.expect(AgentWire.SNIP_REQUEST)
        assertTrue(events.next() is SnipState.Pending)

        agent.setInputEnabled(false)
        releaseInput(channel)
        assertNull(events.poll())
        assertTrue(agent.isOpen())
    }

    @Test
    fun pausingWithAHeldButtonKeepsAnImageAlreadyBeingReceived() = withSnip { agent, channel, events ->
        assertTrue(agent.requestSnip(agent.snapshot.id))
        val request = channel.expect(AgentWire.SNIP_REQUEST)
        val id = events.next().id
        assertTrue(agent.setButtons(1, true))
        channel.ack(channel.expect(AgentWire.BUTTON))
        channel.send(AgentWire.SNIP_BEGIN, request.payload + bytes(80, 0, 0, 0))
        assertEquals(SnipState.Receiving(id), events.next())

        agent.setInputEnabled(false)
        releaseInput(channel)
        assertNull(events.poll())
        assertTrue(agent.isOpen())
    }

    private fun releaseInput(channel: FakeChannel) {
        channel.ack(channel.expect(AgentWire.MODIFIERS))
        val release = channel.expect(AgentWire.BUTTON)
        assertArrayEquals(bytes(0, 0x1F, 0, 0), release.payload)
        channel.ack(release)
    }

    private fun withSnip(block: (AgentSession, FakeChannel, LinkedBlockingQueue<SnipState>) -> Unit) {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val events = LinkedBlockingQueue<SnipState>()
        val receiver = AgentSnipReceiver({ files.newFile() }, { true }, { events.add(it) })
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}, snip = receiver).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 7, AgentWire.CAP_CONTROL or AgentWire.CAP_LOCK))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            while (snapshots.next().id == 0L) Unit
            releaseInput(channel)
            block(agent, channel, events)
        }
    }

    private fun <T> LinkedBlockingQueue<T>.next(): T = checkNotNull(poll(2, TimeUnit.SECONDS))
}
