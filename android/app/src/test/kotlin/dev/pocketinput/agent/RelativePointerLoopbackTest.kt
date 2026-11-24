package dev.pocketinput.agent

import dev.pocketinput.agent.PointerLoopbackTest.Drive
import dev.pocketinput.ui.pointer.PointerFeedback
import dev.pocketinput.ui.pointer.PointerRay
import dev.pocketinput.ui.pointer.PointerRelativeMotion
import dev.pocketinput.ui.pointer.PointerSample
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelativePointerLoopbackTest {
    @Test
    fun resumingAtANewAngleMovesFromTheExistingWindowsCursor() =
        loopback(listOf("MOVE 64 0", "MOVE 0 -33"), Drive::resumeAtNewAngle)
}

private fun Drive.resumeAtNewAngle() = withAgent { agent ->
    agent.start()
    val geometry = checkNotNull(await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }.geometry)
    awaitInputFence(agent)
    var now = 1_000_000_000L
    val motion = PointerRelativeMotion(1f, sampleClock = { now })
    fun aim(yaw: Double, pitch: Double): Boolean {
        now += 16_000_000
        val ray = PointerRay(sin(yaw) * cos(pitch), cos(yaw) * cos(pitch), sin(pitch))
        return motion.offer(PointerSample(now, ray)) { dx, dy, remaining ->
            agent.enqueueRelativePointerMotion(dx, dy, geometry.sessionId, remaining)
        }
    }
    assertFalse(aim(0.0, 0.0))
    assertTrue(aim(0.0645, 0.0))
    awaitInputFence(agent)

    motion.reset()
    agent.cancelRelativePointerMotion(geometry.sessionId)
    assertFalse(aim(1.2, 0.3))
    assertFalse(aim(1.2, 0.3))
    assertTrue(aim(1.2, 0.3335))
    awaitInputFence(agent)
}
