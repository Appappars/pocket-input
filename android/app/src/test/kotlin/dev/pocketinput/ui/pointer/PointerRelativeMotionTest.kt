package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerRelativeMotionTest {
    private var now = 1_000_000_000L
    private val motion = PointerRelativeMotion(1f) { now }
    private val moves = mutableListOf<Pair<Int, Int>>()

    @Test
    fun horizontalAndVerticalTurnsMoveOnlyTheirOwnAxes() {
        assertFalse(offer(yaw = 1.0, pitch = 0.2))
        assertTrue(offer(yaw = 1.02, pitch = 0.2))
        assertTrue(offer(yaw = 1.02, pitch = 0.22))
        assertTrue(offer(yaw = 1.02, pitch = 0.19))
        assertEquals(3, moves.size)
        assertTrue(moves[0].first in 19..20)
        assertEquals(0, moves[0].second)
        assertEquals(0, moves[1].first)
        assertTrue(moves[1].second in -20..-19)
        assertEquals(0, moves[2].first)
        assertTrue(moves[2].second in 29..30)
    }

    @Test
    fun crossingTheYawWrapFollowsTheShortTurnInBothDirections() {
        offer(yaw = PI - 0.01)
        offer(yaw = -PI + 0.01)
        offer(yaw = PI - 0.01)
        assertTrue(moves[0].first in 19..20)
        assertTrue(moves[1].first in -20..-19)
        assertEquals(listOf(0, 0), moves.map { it.second })
    }

    @Test
    fun nearVerticalDirectionIgnoresAmbiguousYawButKeepsPitch() {
        offer(yaw = 0.0, pitch = PI / 2 - 0.03)
        assertFalse(offer(yaw = PI / 2, pitch = PI / 2 - 0.03))
        assertTrue(offer(yaw = PI / 2, pitch = PI / 2 - 0.02))
        assertEquals(0, moves.single().first)
        assertTrue(moves.single().second in -10..-9)
    }

    @Test
    fun fractionalTurnsAccumulateAndStationarySamplesDoNotRebound() {
        offer(yaw = 0.0)
        assertFalse(offer(yaw = 0.0004))
        assertFalse(offer(yaw = 0.0008))
        assertTrue(offer(yaw = 0.0012))
        assertEquals(listOf(1 to 0), moves)

        repeat(30) { index ->
            assertFalse(offer(yaw = 0.0012 + (index % 5) * 0.0003, speed = 0.0))
        }
        assertEquals(listOf(1 to 0), moves)
        assertTrue(offer(yaw = 0.0215))
        assertTrue(moves.last().first in 19..21)
    }

    @Test
    fun resetIgnoresPreResumeSamplesAndUsesTheNewGripAsBaseline() {
        offer(yaw = 0.0)
        offer(yaw = 0.02)
        val before = moves.toList()
        val old = sample(0.02)
        now += 20_000_000L
        motion.reset()
        assertFalse(motion.offer(old) { _, _, _ -> error("pre-resume motion") })
        assertFalse(offer(yaw = 2.5, pitch = -0.4))
        assertEquals(before, moves)
        assertTrue(offer(yaw = 2.52, pitch = -0.4))
        assertTrue(moves.last().first in 19..20)
    }

    @Test
    fun staleFramesGapsAndIsolatedOrientationSpikesDoNotMoveTheCursor() {
        offer(yaw = 0.0)
        now += 10_000_000L
        val late = sample(0.02)
        now += 110_000_000L
        assertFalse(motion.offer(late) { _, _, _ -> error("stale motion") })
        assertFalse(offer(yaw = 0.3))
        assertFalse(offer(yaw = 2.0))
        assertFalse(offer(yaw = 0.3))
        assertFalse(offer(yaw = 0.5, delayMs = 105))
        val duplicate = sample(0.52)
        assertFalse(motion.offer(duplicate) { _, _, _ -> error("duplicate timestamp") })
        assertTrue(offer(yaw = 0.52))
        assertTrue(moves.single().first in 19..20)
    }

    @Test
    fun delayedSamplesOnlySendTheirRemainingLifetime() {
        offer(yaw = 0.0)
        now += 10_000_000L
        val delayed = sample(0.02)
        now += 83_000_000L
        assertTrue(motion.offer(delayed) { _, _, validForMs ->
            assertEquals(17L, validForMs)
            true
        })

        val almostExpired = sample(0.04)
        now += 99_500_000L
        assertFalse(motion.offer(almostExpired) { _, _, _ -> error("sub-millisecond lifetime") })
    }

    @Test
    fun rejectedTransportDoesNotReplayTheLostMovement() {
        offer(yaw = 0.0)
        now += 10_000_000L
        assertFalse(motion.offer(sample(0.035)) { dx, _, _ ->
            assertTrue(dx in 34..35)
            false
        })
        assertFalse(offer(yaw = 0.035, speed = 0.0))
        assertTrue(offer(yaw = 0.040))
        assertTrue(moves.single().first in 4..5)
    }

    private fun offer(yaw: Double, pitch: Double = 0.0, speed: Double = 2.0, delayMs: Long = 10): Boolean {
        now += delayMs * 1_000_000L
        return motion.offer(sample(yaw, pitch, speed)) { dx, dy, _ ->
            moves += dx to dy
            true
        }
    }

    private fun sample(yaw: Double, pitch: Double = 0.0, speed: Double = 2.0) = PointerSample(
        now,
        PointerRay(sin(yaw) * cos(pitch), cos(yaw) * cos(pitch), sin(pitch)),
        angularSpeed = speed,
    )
}
