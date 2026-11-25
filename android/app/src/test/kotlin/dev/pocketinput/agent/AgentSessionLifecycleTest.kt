package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AgentSessionLifecycleTest {
    @Test
    fun pausingInputReleasesTheHostAndResumesTheSameConnection() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val cancelled = LinkedBlockingQueue<Boolean>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
            agent.setInputEnabled(false)
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val active = await(snapshots) { it.id != 0L }
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))
            assertFalse(agent.setButtons(1, true, active.id))

            agent.setInputEnabled(true)
            assertTrue(agent.enqueue(listOf(AgentWire.Command(AgentWire.MODIFIERS, bytes(2, 255)))))
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            assertTrue(agent.setButtons(1, true, active.id))
            val hold = channel.expect(AgentWire.BUTTON)
            assertArrayEquals(bytes(1, 1, 0, 0), hold.payload)
            assertTrue(agent.enqueue(listOf(AgentWire.motion(10, 4)), active.id) { cancelled.add(it) })
            assertTrue(agent.enqueue(checkNotNull(AgentWire.textCommands("queued")), active.id))

            agent.setInputEnabled(false)
            agent.resetKeys()
            assertEquals(false, cancelled.poll(2, TimeUnit.SECONDS))
            assertFalse(agent.setButtons(2, true, active.id))
            assertFalse(agent.enqueue(listOf(AgentWire.motion(5, 3)), active.id))
            channel.ack(hold)
            val mods = channel.expect(AgentWire.MODIFIERS)
            assertArrayEquals(bytes(0, 255), mods.payload)
            val retriedRelease = channel.expect(AgentWire.MODIFIERS)
            assertArrayEquals(mods.encode(), retriedRelease.encode())
            channel.ack(retriedRelease)
            val release = channel.expect(AgentWire.BUTTON)
            assertArrayEquals(bytes(0, 0x1F, 0, 0), release.payload)
            channel.ack(release)
            val cancelCalibration = channel.expect(AgentWire.CALIB_END)
            assertArrayEquals(bytes(1, 0, 0), cancelCalibration.payload)
            channel.ack(cancelCalibration)

            val heartbeat = bytes(1, 0, 255)
            channel.send(AgentWire.HEARTBEAT, heartbeat)
            assertArrayEquals(heartbeat, channel.expect(AgentWire.HEARTBEAT).payload)
            assertEquals(active.id, agent.snapshot.id)
            agent.setInputEnabled(true)
            assertTrue(agent.enqueue(listOf(AgentWire.motion(1, 2)), active.id))
            assertArrayEquals(bytes(1, 2), channel.expect(AgentWire.MOTION).payload)
        }
    }

    @Test
    fun pausingInputClosesAnIncompleteUnicodeBlockWhileAWriteIsInProgress() {
        for (blockedOffset in listOf(0, 2)) pauseDuringUnicodeWrite(blockedOffset)
    }

    private fun pauseDuringUnicodeWrite(blockedOffset: Int) {
        val channel = FakeChannel()
        val writerBlocked = CountDownLatch(1)
        val blockingChannel = object : AgentChannel by channel {
            override fun write(data: ByteArray) {
                channel.write(data)
                if (AgentWire.u8(data, 0) == 1 && AgentWire.u8(data, 1) == AgentWire.TEXT &&
                    AgentWire.u8(data, 4) == blockedOffset
                ) writerBlocked.await()
            }

            override fun close() {
                channel.close()
                writerBlocked.countDown()
            }
        }
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val disconnected = LinkedBlockingQueue<AgentSession.Failure>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(blockingChannel, key.copyOf(), { snapshots.add(it) }, { disconnected.add(it) }).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val active = await(snapshots) { it.id != 0L }
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))
            assertTrue(agent.enqueue(checkNotNull(AgentWire.textCommands("甲乙🙂")), active.id))
            val first = channel.expect(AgentWire.TEXT)
            if (blockedOffset != 0) {
                channel.ack(first)
                val last = channel.expect(AgentWire.TEXT)
                assertEquals(blockedOffset, AgentWire.u8(last.payload, 0))
            }

            val pause = FutureTask { agent.setInputEnabled(false) }
            Thread(pause).apply { isDaemon = true }.start()
            pause.get(1, TimeUnit.SECONDS)
            agent.setInputEnabled(true)
            assertFalse(agent.enqueue(listOf(AgentWire.motion(1, 2)), active.id))
            assertEquals(AgentSession.Failure.TRANSPORT, disconnected.poll(2, TimeUnit.SECONDS))
            assertNull(channel.next(50))
        }
    }

    @Test
    fun quicklyResumingCannotRetryAKeyWithAMissingAcknowledgement() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val disconnected = LinkedBlockingQueue<AgentSession.Failure>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, { disconnected.add(it) }).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val active = await(snapshots) { it.id != 0L }
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))
            assertTrue(agent.enqueue(listOf(AgentWire.Command(AgentWire.KEY, bytes(0, 42, 0))), active.id))
            channel.expect(AgentWire.KEY)

            agent.setInputEnabled(false)
            agent.setInputEnabled(true)
            assertEquals(AgentSession.Failure.TRANSPORT, disconnected.poll(2, TimeUnit.SECONDS))
            assertNull(channel.next(50))
        }
    }

    @Test
    fun resumingTheActivityDoesNotOverrideTheWindowsLock() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val active = await(snapshots) { it.id != 0L }
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))

            channel.send(AgentWire.STATUS, bytes(1, 3))
            await(snapshots) { it.blocked == 3 }
            agent.setInputEnabled(false)
            agent.setInputEnabled(true)
            assertFalse(agent.setButtons(1, true, active.id))
            assertEquals(3, agent.snapshot.blocked)

            channel.send(AgentWire.STATUS, bytes(0, 0))
            val unlocked = await(snapshots) { it.id != 0L && it.id != active.id }
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))
            assertTrue(agent.enqueue(listOf(AgentWire.motion(1, 2)), unlocked.id))
            assertArrayEquals(bytes(1, 2), channel.expect(AgentWire.MOTION).payload)
        }
    }

    private fun await(
        snapshots: LinkedBlockingQueue<AgentSession.Snapshot>,
        matches: (AgentSession.Snapshot) -> Boolean,
    ): AgentSession.Snapshot {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            val snapshot = checkNotNull(snapshots.poll(1, TimeUnit.SECONDS))
            if (matches(snapshot)) return snapshot
        }
        error("Expected session state did not arrive")
    }
}
