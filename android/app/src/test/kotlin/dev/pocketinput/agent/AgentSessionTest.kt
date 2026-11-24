package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.ui.pointer.PointerDisplay
import dev.pocketinput.ui.pointer.PointerFeedback
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AgentSessionTest {
    @Test
    fun pointerFeedbackBelongsToTheUnlockedGeometryAndDoesNotSurviveLock() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15 or AgentWire.CAP_POINTER_FEEDBACK))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            channel.send(AgentWire.GEOMETRY, bytes(0x80, 7, 0x38, 4, 0, 3))
            channel.send(AgentWire.POINTER_STATUS, bytes(0, 0))
            val active = await(snapshots) { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))

            channel.send(AgentWire.POINTER_STATUS, bytes(1, 0))
            await(snapshots) { it.geometry?.feedback == PointerFeedback.CALIBRATING }
            channel.send(AgentWire.POINTER_STATUS, bytes(2, 0))
            await(snapshots) { it.geometry?.feedback == PointerFeedback.READY }
            channel.send(AgentWire.POINTER_STATUS, bytes(3, 0))
            val moved = await(snapshots) { it.geometry?.feedback == PointerFeedback.MOVEMENT_APPLIED }
            assertEquals(active.id, moved.id)
            assertEquals(0L, moved.geometry?.calibrationAccepted)

            channel.send(AgentWire.STATUS, bytes(1, 3))
            val locked = await(snapshots) { it.blocked == 3 }
            assertNull(locked.geometry)
        }
    }

    @Test
    fun olderPeerKeepsGeometryWithoutPointerFeedback() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            channel.send(AgentWire.GEOMETRY, bytes(0x80, 7, 0x38, 4, 0, 3))
            val geometry = checkNotNull(await(snapshots) { it.geometry != null }.geometry)
            assertNull(geometry.feedback)
            assertEquals(PointerDisplay(1920, 1080, 0, true), geometry.displays.single())
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))
        }
    }

    @Test
    fun negotiatedGeometryDeliversSignedOriginPairsToTheCurrentSession() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 4, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            channel.origin(0, -1920, 0)
            channel.origin(0, 33001, 1)
            channel.send(AgentWire.GEOMETRY, bytes(0x80, 7, 0x38, 4, 0, 0))
            channel.origin(1, 0, 0)
            channel.origin(1, 0, 1)
            channel.send(AgentWire.GEOMETRY, bytes(0x80, 7, 0x38, 4, 1, 3))
            val geometry = checkNotNull(await(snapshots) { it.geometry != null }.geometry)
            assertEquals(
                listOf(PointerDisplay(1920, 1080, 0, false, -1920, 33001), PointerDisplay(1920, 1080, 1, true, 0, 0)),
                geometry.displays,
            )
        }
    }

    @Test
    fun partialOriginIsDiscardedAtALockBoundary() {
        val channel = FakeChannel()
        val failures = LinkedBlockingQueue<AgentSession.Failure>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), {}, { failures.add(it) }).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 4, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            channel.origin(0, -1920, 0)
            channel.send(AgentWire.STATUS, bytes(1, 3))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            channel.origin(0, 0, 1)
            channel.send(AgentWire.GEOMETRY, bytes(0x80, 7, 0x38, 4, 0, 3))
            assertEquals(AgentSession.Failure.PROTOCOL, failures.poll(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun opticalMotionAndPressAreDiscardedOnTrackingLossOrExpiryBehindAnAck() {
        for (cancel in listOf(true, false)) {
            val channel = FakeChannel()
            val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
            val key = ByteArray(16) { it.toByte() }
            AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
                agent.start()
                channel.authenticate(key)
                val caps = 15 or AgentWire.CAP_POINTER_FEEDBACK or AgentWire.CAP_POINTER_OPTICAL
                channel.send(AgentWire.HELLO, bytes(1, 2, caps))
                channel.send(AgentWire.STATUS, bytes(0, 0))
                channel.send(AgentWire.GEOMETRY, bytes(0x80, 7, 0x38, 4, 0, 3))
                val geometry = checkNotNull(await(snapshots) { it.geometry != null }.geometry)
                assertTrue(geometry.opticalControl)
                val fence = channel.expect(AgentWire.MODIFIERS)
                val deadline = if (cancel) Long.MAX_VALUE else Long.MIN_VALUE
                assertTrue(agent.enqueue(listOf(AgentWire.absolute(90, 90, 0, true)), opticalUntil = deadline))
                assertTrue(agent.tap(1, AgentWire.absolute(120, 100, 0, false), opticalUntil = deadline))
                if (cancel) agent.cancelOpticalInput(geometry.sessionId)
                channel.ack(fence)
                channel.ack(channel.expect(AgentWire.BUTTON))
                val release = channel.expect(AgentWire.BUTTON)
                assertArrayEquals(bytes(0, 1, 0, 0), release.payload)
                channel.ack(release)
                assertNull(channel.next(40))
            }
        }
    }

    @Test
    fun abandonedAimedHoldReportsFailureAndDoesNotPolluteTheNextTapMask() {
        for (cancel in listOf(true, false)) {
            val channel = FakeChannel()
            val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
            val delivered = LinkedBlockingQueue<Boolean>()
            val key = ByteArray(16) { it.toByte() }
            AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
                agent.start()
                channel.authenticate(key)
                channel.send(AgentWire.HELLO, bytes(1, 3, 15))
                channel.send(AgentWire.STATUS, bytes(0, 0))
                channel.send(AgentWire.GEOMETRY, bytes(0x80, 7, 0x38, 4, 0, 3))
                val snapshot = await(snapshots) { it.geometry != null }
                assertTrue(checkNotNull(snapshot.geometry).multiDisplay)
                val fence = channel.expect(AgentWire.MODIFIERS)
                val deadline = if (cancel) Long.MAX_VALUE else Long.MIN_VALUE
                val pin = AgentWire.absolute(90, 80, 0, false)
                assertTrue(agent.setButtons(1, true, snapshot.id, pin, deadline) { delivered.add(it) })
                assertFalse(agent.tap(2))
                if (cancel) agent.cancelOpticalInput(snapshot.id)
                channel.ack(fence)
                channel.ack(channel.expect(AgentWire.BUTTON))
                assertEquals(false, delivered.poll(2, TimeUnit.SECONDS))

                assertTrue(agent.tap(2))
                val pressed = channel.expect(AgentWire.BUTTON)
                assertArrayEquals(bytes(2, 2, 0, 0), pressed.payload)
                channel.ack(pressed)
                val release = channel.expect(AgentWire.BUTTON)
                assertArrayEquals(bytes(0, 2, 0, 0), release.payload)
                channel.ack(release)
            }
        }
    }

    @Test
    fun orderedUnicodeFragmentsRetryAndAreNotCarriedAcrossAnInputGeneration() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            assertNull(channel.next(40))
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            assertNull(channel.next(40))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val active = await(snapshots) { it.id != 0L }

            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))
            assertTrue(agent.enqueue(checkNotNull(AgentWire.textCommands("甲乙🙂")), active.id))
            assertTrue(agent.enqueue(listOf(AgentWire.motion(4, 1)), active.id))
            val first = channel.expect(AgentWire.TEXT)
            val retry = channel.expect(AgentWire.TEXT)
            assertArrayEquals(first.encode(), retry.encode())
            channel.ack(retry)
            val second = channel.expect(AgentWire.TEXT)
            assertEquals(2, AgentWire.u8(second.payload, 0))
            assertEquals(1, AgentWire.u8(second.payload, 5))
            channel.ack(second)
            channel.expect(AgentWire.MOTION)
            assertTrue(agent.enqueue(listOf(AgentWire.Command(AgentWire.KEY, bytes(0, 42, 0))), active.id))
            channel.ack(channel.expect(AgentWire.KEY))
            await(snapshots) { it.sent >= 6 }

            channel.send(AgentWire.STATUS, bytes(1, 3))
            await(snapshots) { it.id == 0L && it.blocked == 3 }
            assertFalse(agent.enqueue(listOf(AgentWire.motion(1, 1)), active.id))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val replacement = await(snapshots) { it.id != 0L }
            assertNotEquals(active.id, replacement.id)
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))
            assertNull(channel.next(50))
        }
    }

    @Test
    fun pairingStagesAfterMutualHelloAndPromotesBeforeSendingInput() {
        val channel = FakeChannel()
        val key = ByteArray(16) { it.toByte() }
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val events = LinkedBlockingQueue<String>()
        val gate = AgentSession.PairingGate(
            stage = { events.add("stage") },
            promote = { events.add("promote") },
        )
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}, gate).use { agent ->
            agent.start()
            channel.authenticate(key)
            assertNull(events.poll(40, TimeUnit.MILLISECONDS))
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            val ready = channel.expect(AgentWire.NOOP)
            assertEquals(1, ready.seq)
            assertArrayEquals(bytes(0x50, 0x49), ready.payload)
            assertEquals("stage", events.poll(1, TimeUnit.SECONDS))
            assertNull(channel.next(40))
            assertFalse(agent.enqueue(listOf(AgentWire.motion(1, 1))))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            await(snapshots) { it.id != 0L }
            assertEquals("promote", events.poll(1, TimeUnit.SECONDS))
            channel.ack(channel.expect(AgentWire.MODIFIERS))
            channel.ack(channel.expect(AgentWire.BUTTON))
        }
    }

    @Test
    fun failedPairingPromotionClosesWithoutEnablingInput() {
        val channel = FakeChannel()
        val key = ByteArray(16) { it.toByte() }
        val failure = LinkedBlockingQueue<AgentSession.Failure>()
        val gate = AgentSession.PairingGate(stage = { true }, promote = { false })
        AgentSession(channel, key.copyOf(), {}, { failure.add(it) }, gate).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            channel.expect(AgentWire.NOOP)
            channel.send(AgentWire.STATUS, bytes(0, 0))
            assertEquals(AgentSession.Failure.PAIRING_STORAGE, failure.poll(1, TimeUnit.SECONDS))
            assertFalse(agent.enqueue(listOf(AgentWire.motion(1, 1))))
            assertNull(channel.next(40))
        }
    }

    @Test
    fun durableRecoveryOnlyPromotesAnAlreadyTrustedPcAndDoesNotSendReady() {
        val channel = FakeChannel()
        val key = ByteArray(16) { it.toByte() }
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val events = LinkedBlockingQueue<String>()
        val gate = AgentSession.PairingGate(
            stage = { events.add("recover") },
            promote = { events.add("promote") },
            sendReady = false,
        )
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}, gate).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            assertEquals("recover", events.poll(1, TimeUnit.SECONDS))
            assertNull(channel.next(40))
            assertNull(events.poll(40, TimeUnit.MILLISECONDS))
            channel.send(AgentWire.STATUS, bytes(1, 3))
            await(snapshots) { it.blocked == 3 }
            assertEquals("promote", events.poll(1, TimeUnit.SECONDS))
            assertFalse(agent.enqueue(listOf(AgentWire.motion(1, 1))))
            assertNull(channel.next(40))
        }
    }

    @Test
    fun invalidLockedStatusDoesNotPromoteAStagedKey() {
        val channel = FakeChannel()
        val key = ByteArray(16) { it.toByte() }
        val failure = LinkedBlockingQueue<AgentSession.Failure>()
        val promotions = LinkedBlockingQueue<Unit>()
        val gate = AgentSession.PairingGate(stage = { true }, promote = { promotions.add(Unit) })
        AgentSession(channel, key.copyOf(), {}, { failure.add(it) }, gate).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 1, 15))
            channel.expect(AgentWire.NOOP)
            channel.send(AgentWire.STATUS, bytes(1, 0))
            assertEquals(AgentSession.Failure.PROTOCOL, failure.poll(1, TimeUnit.SECONDS))
            assertNull(promotions.poll())
            assertNull(channel.next(40))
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

    @Test
    fun consecutiveAbsoluteFramesShareOneWrite() = exerciseAbsolutePair()

    @Test
    fun losingAimKeepsFreshWheelInputAndAnExpiredWheelIsNeverSent() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key, { snapshots.add(it) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 4, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val id = await(snapshots) { it.id != 0L }.id
            val fence = channel.expect(AgentWire.MODIFIERS)
            fun wheel(units: Int) = AgentWire.Command(AgentWire.WHEEL, bytes(0, units))
            assertTrue(agent.enqueue(listOf(wheel(1)), id, opticalUntil = Long.MIN_VALUE))
            assertTrue(agent.enqueue(listOf(wheel(-2)), id, opticalUntil = Long.MAX_VALUE))
            agent.cancelOpticalInput(id)
            channel.ack(fence)
            channel.ack(channel.expect(AgentWire.BUTTON))
            assertArrayEquals(bytes(0, -2), channel.expect(AgentWire.WHEEL).payload)
        }
    }

    @Test
    fun calibrationCancellationStillQueuesWhenKeyboardInputFillsTheQueue() {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 4, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val id = await(snapshots) { it.id != 0L }.id
            channel.expect(AgentWire.MODIFIERS)
            val text = AgentWire.Command(AgentWire.KEY, bytes(0, 4, 0))
            assertTrue(agent.enqueue(List(255) { text }, id))
            assertFalse(agent.enqueue(listOf(text), id))
            assertTrue(agent.enqueue(listOf(AgentWire.Command(AgentWire.CALIB_END, bytes(1, 0, 0))), id))
        }
    }

    @Test
    fun expiredAbsolutePairBehindReliableAckNeverWritesEitherFrame() = exerciseAbsolutePair(Long.MIN_VALUE)

    @Test
    fun cancellingAnAbsolutePairDropsBothFrames() = exerciseAbsolutePair(cancel = true)

    private fun exerciseAbsolutePair(deadline: Long = Long.MAX_VALUE, cancel: Boolean = false) {
        val channel = FakeChannel()
        val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        val delivered = LinkedBlockingQueue<Boolean>()
        val key = ByteArray(16) { it.toByte() }
        AgentSession(channel, key.copyOf(), { snapshots.add(it) }, {}).use { agent ->
            agent.start()
            channel.authenticate(key)
            channel.send(AgentWire.HELLO, bytes(1, 4, 15))
            channel.send(AgentWire.STATUS, bytes(0, 0))
            val id = await(snapshots) { it.id != 0L }.id
            val fence = channel.expect(AgentWire.MODIFIERS)
            val first = AgentWire.absolute(500, 200, 0, false)
            val second = AgentWire.absolute(0, 200, 1, false)
            val following = AgentWire.absolute(20, 200, 1, true)
            assertTrue(agent.enqueueAbsolutePair(first, second, id, deadline) { delivered.add(it) })
            assertTrue(agent.enqueue(listOf(following)))
            if (cancel) agent.cancelOpticalInput(id)
            channel.ack(fence)
            val reset = channel.expect(AgentWire.BUTTON)
            channel.ack(reset)
            val sent = !cancel && deadline == Long.MAX_VALUE
            if (sent) {
                val frames = first.frame((reset.seq + 1) and 255).encode() + second.frame((reset.seq + 2) and 255).encode()
                assertArrayEquals(frames, channel.next())
            }
            val movement = channel.expect(AgentWire.ABSOLUTE)
            assertArrayEquals(following.payload, movement.payload)
            assertEquals((reset.seq + if (sent) 3 else 1) and 255, movement.seq)
            assertEquals(sent, delivered.poll(2, TimeUnit.SECONDS))
            assertNull(delivered.poll())
        }
    }

}
