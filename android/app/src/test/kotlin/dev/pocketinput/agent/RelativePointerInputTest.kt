package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RelativePointerInputTest {
    @Test
    fun coalescedRelativeMovementKeepsTheEarlierDeadline() {
        val queue = ArrayDeque(listOf(AgentInputItem(AgentWire.motion(100, 10), deadline = 180L)))
        assertTrue(queue.replaceMovement(AgentWire.motion(40, -2), deadline = 220L, now = 125L))
        val result = queue.single()
        assertEquals(AgentWire.MOTION16, result.command.type)
        assertEquals(140, AgentWire.motionAxis(result.command, 0))
        assertEquals(8, AgentWire.motionAxis(result.command, 1))
        assertEquals(180L, result.deadline)
        assertTrue(result.relativePointerMotion)

        assertFalse(queue.replaceMovement(AgentWire.motion(200, 100), deadline = 280L, now = 180L))
        assertTrue(queue.isEmpty())
    }

    @Test
    fun relativeAndBoardMovesNeverMerge() {
        val board = AgentInputItem(AgentWire.motion(55, 20))
        val relative = AgentInputItem(AgentWire.motion(9, 1), deadline = 180L)
        val queue = ArrayDeque(listOf(board))
        assertFalse(queue.replaceMovement(relative.command, relative.deadline, now = 125L))
        assertEquals(board, queue.single())
        queue.addLast(relative)
        assertFalse(queue.replaceMovement(board.command, board.deadline, now = 125L))
        assertEquals(listOf(board, relative), queue)
    }

    @Test
    fun cancellingRelativeMotionPreservesBoardWheelClickAndAbsoluteMotion() = withSession { agent, channel, id ->
        val fence = channel.expect(AgentWire.MODIFIERS)
        assertTrue(agent.enqueue(listOf(AgentWire.motion(3, 4)), id))
        assertFalse(agent.enqueueRelativePointerMotion(9, 10, id + 1))
        assertFalse(agent.enqueueRelativePointerMotion(9, 10, id, validForMs = 0))
        assertFalse(agent.enqueueRelativePointerMotion(9, 10, id, validForMs = 101))
        assertTrue(agent.enqueueRelativePointerMotion(9, 10, id))
        assertTrue(agent.enqueue(listOf(AgentWire.motion(-1, 2)), id))
        val wheel = AgentWire.Command(AgentWire.WHEEL, bytes(0, 5))
        assertTrue(agent.enqueue(listOf(wheel), id))
        assertTrue(agent.tap(2, expected = id))
        assertTrue(agent.enqueue(listOf(AgentWire.absolute(90, 100, 0, true)), id, opticalUntil = Long.MAX_VALUE))
        assertTrue(agent.enqueueRelativePointerMotion(120, -120, id))
        agent.cancelRelativePointerMotion(id)

        channel.ack(fence)
        channel.ack(channel.expect(AgentWire.BUTTON))
        assertArrayEquals(bytes(3, 4), channel.expect(AgentWire.MOTION).payload)
        assertArrayEquals(bytes(-1, 2), channel.expect(AgentWire.MOTION).payload)
        val wheelFrame = channel.expect(AgentWire.WHEEL)
        assertArrayEquals(wheel.payload, wheelFrame.payload)
        channel.ack(wheelFrame)
        val press = channel.expect(AgentWire.BUTTON)
        assertArrayEquals(bytes(2, 2, 0, 0), press.payload)
        channel.ack(press)
        channel.ack(channel.expect(AgentWire.BUTTON))
        assertArrayEquals(bytes(90, 0, 100, 0, 0, 0), channel.expect(AgentWire.ABSOLUTE).payload)
        assertNull(channel.next(40))
    }

    @Test
    fun queuedRelativeMotionExpiresAndOtherAimCancellationLeavesItAlone() = withSession { agent, channel, id ->
        val fence = channel.expect(AgentWire.MODIFIERS)
        assertTrue(agent.enqueue(listOf(AgentWire.motion(90, 40)), id, opticalUntil = Long.MAX_VALUE))
        assertTrue(agent.enqueue(listOf(AgentWire.motion(12, 11)), id, opticalUntil = Long.MIN_VALUE))
        assertTrue(agent.enqueue(listOf(AgentWire.absolute(90, 100, 0, true)), id, opticalUntil = Long.MAX_VALUE))
        agent.cancelRelativePointerMotion(id + 1)
        agent.cancelOpticalInput(id)
        channel.ack(fence)
        channel.ack(channel.expect(AgentWire.BUTTON))
        assertArrayEquals(bytes(90, 40), channel.expect(AgentWire.MOTION).payload)
        assertNull(channel.next(40))
    }

    @Test
    fun pressedAndReleasedRelativeHoldReportsAcknowledgement() = withSession { agent, channel, id ->
        val delivery = LinkedBlockingQueue<Boolean>()
        channel.ack(channel.expect(AgentWire.MODIFIERS))
        channel.ack(channel.expect(AgentWire.BUTTON))
        assertTrue(agent.setButtons(1, true, id, relative = true) { delivery.add(it) })
        val press = channel.expect(AgentWire.BUTTON)
        assertNull(delivery.poll())
        assertArrayEquals(bytes(1, 1, 0, 0), press.payload)
        channel.ack(press)
        assertEquals(true, delivery.poll(1, TimeUnit.SECONDS))
        assertTrue(agent.setButtons(1, false, id, relative = true) { delivery.add(it) })
        val release = channel.expect(AgentWire.BUTTON)
        assertArrayEquals(bytes(0, 1, 0, 0), release.payload)
        channel.ack(release)
        assertEquals(true, delivery.poll(1, TimeUnit.SECONDS))
    }

    @Test
    fun cancellingRelativeButtonsDoesNotResurrectThePrunedHoldThroughAnUnrelatedRelease() =
        withSession { agent, channel, id ->
            val fence = channel.expect(AgentWire.MODIFIERS)
            val delivery = LinkedBlockingQueue<Boolean>()
            assertTrue(agent.setButtons(2, true, id))
            assertTrue(agent.tap(4, expected = id, relative = true))
            assertTrue(agent.setButtons(1, true, id, relative = true) { delivery.add(it) })
            assertTrue(agent.setButtons(2, false, id))
            assertTrue(agent.enqueue(listOf(AgentWire.motion(9, 11)), id, opticalUntil = Long.MAX_VALUE))
            agent.cancelRelativePointerButtons(id + 1)
            assertNull(delivery.poll())
            agent.cancelRelativePointerButtons(id)
            assertEquals(false, delivery.poll(1, TimeUnit.SECONDS))

            channel.ack(fence)
            channel.ack(channel.expect(AgentWire.BUTTON))
            channel.ack(channel.expectButton(2, changes = 2))
            channel.ack(channel.expectButton(2, changes = 4))
            channel.ack(channel.expectButton(0, changes = 2))
            assertArrayEquals(bytes(9, 11), channel.expect(AgentWire.MOTION).payload)
            assertTrue(agent.tap(1, expected = id))
            channel.ack(channel.expectButton(1, changes = 1))
            channel.ack(channel.expectButton(0, changes = 1))
            assertNull(channel.next(40))
        }

    @Test
    fun expiredRelativeTapAndHoldDoNotReplayBehindAnAck() = withSession { agent, channel, id ->
        val fence = channel.expect(AgentWire.MODIFIERS)
        val delivery = LinkedBlockingQueue<Boolean>()
        assertTrue(agent.tap(4, expected = id, opticalUntil = Long.MIN_VALUE, relative = true))
        assertTrue(agent.setButtons(1, true, id, opticalUntil = Long.MIN_VALUE, relative = true) { delivery.add(it) })
        val wheel = AgentWire.Command(AgentWire.WHEEL, bytes(0, 7))
        assertTrue(agent.enqueue(listOf(wheel), id))
        agent.cancelOpticalInput(id)
        assertNull(delivery.poll())

        channel.ack(fence)
        channel.ack(channel.expect(AgentWire.BUTTON))
        channel.ack(channel.expectButton(0, changes = 4))
        assertEquals(false, delivery.poll(1, TimeUnit.SECONDS))
        val scroll = channel.expect(AgentWire.WHEEL)
        assertArrayEquals(wheel.payload, scroll.payload)
        channel.ack(scroll)
        assertTrue(agent.tap(2, expected = id))
        channel.ack(channel.expectButton(2, changes = 2))
        channel.ack(channel.expectButton(0, changes = 2))
        assertNull(channel.next(40))
    }

    @Test
    fun cancellingRelativeButtonsPreservesReleaseForATapAlreadyOnTheWire() = withSession { agent, channel, id ->
        channel.ack(channel.expect(AgentWire.MODIFIERS))
        channel.ack(channel.expect(AgentWire.BUTTON))
        assertTrue(agent.tap(1, expected = id, opticalUntil = Long.MAX_VALUE, relative = true))
        val press = channel.expectButton(1, changes = 1)
        agent.cancelRelativePointerButtons(id)
        channel.ack(press)
        channel.ack(channel.expectButton(0, changes = 1))
        assertNull(channel.next(40))
    }

    private fun FakeChannel.expectButton(mask: Int, changes: Int) = expect(AgentWire.BUTTON).also {
        assertArrayEquals(bytes(mask, changes, 0, 0), it.payload)
    }

    private fun withSession(exercise: (AgentSession, FakeChannel, Long) -> Unit) {
        val channel = FakeChannel()
        val opened = LinkedBlockingQueue<Long>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { if (it.id != 0L) opened.add(it.id) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 6, AgentWire.CAP_CONTROL or AgentWire.CAP_LOCK))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            exercise(agent, channel, checkNotNull(opened.poll(2, TimeUnit.SECONDS)))
        }
    }
}
