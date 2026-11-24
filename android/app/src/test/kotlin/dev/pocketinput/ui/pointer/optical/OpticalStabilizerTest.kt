package dev.pocketinput.ui.pointer.optical

import dev.pocketinput.ui.pointer.PointerPoint
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpticalStabilizerTest {
    private val rectangle = listOf(
        OpticalPoint(0.2, 0.2), OpticalPoint(0.8, 0.2), OpticalPoint(0.8, 0.8), OpticalPoint(0.2, 0.8),
    )
    private val base = OpticalScreenReading(rectangle, OpticalPhonePosition(0.05, 0.04, 0.6), PointerPoint(500.0, 400.0))

    @Test
    fun reducesAlternatingCornerJitterWhenPhoneIsStill() {
        val stabilizer = OpticalStabilizer()
        stabilizer.update(base, STEP)
        val observations = (2..41).map { frame ->
            val tremor = if (frame % 2 == 0) -0.019 else 0.019
            val jittered = rectangle.mapIndexed { index, point ->
                if (index == 1) point.copy(x = point.x + tremor) else point
            }
            val reading = accepted(stabilizer, base.copy(outline = jittered), frame * STEP)
            abs(checkNotNull(reading.outline)[1].x - rectangle[1].x)
        }
        assertTrue(observations.average() < 0.004)
    }

    @Test
    fun rejectsAnIsolatedPerspectiveSpikeWithoutCoastingAim() {
        val stabilizer = OpticalStabilizer()
        stabilizer.update(base, STEP)
        val spike = rectangle.toMutableList().apply { this[1] = OpticalPoint(1.15, -0.05) }
        val corrupted = base.copy(outline = spike, aim = PointerPoint(17.0, 38.0))
        assertNull(stabilizer.update(corrupted, 2 * STEP))

        val genuine = base.copy(aim = PointerPoint(505.0, 407.0))
        val recovered = accepted(stabilizer, genuine, 3 * STEP)
        assertEquals(rectangle, recovered.outline)
        assertEquals(genuine.aim, recovered.aim)
    }

    @Test
    fun followsCoherentLateralMovementImmediately() {
        val stabilizer = OpticalStabilizer()
        stabilizer.update(base, STEP)
        val shifted = rectangle.map { it.copy(x = it.x + 0.20) }
        val position = base.copy(outline = shifted)
        val first = checkNotNull(accepted(stabilizer, position, 2 * STEP).outline)
        assertTrue(first[0].x > 0.28)

        val next = checkNotNull(accepted(stabilizer, position, 3 * STEP).outline)
        assertTrue(next[0].x > 0.33)
        assertEquals(first[0].x - rectangle[0].x, first[3].x - rectangle[3].x, 1e-10)
    }

    @Test
    fun acceptsARealPitchChangeOnceTwoConsecutiveFramesAgree() {
        val stabilizer = OpticalStabilizer()
        stabilizer.update(base, STEP)
        val pitch = listOf(
            OpticalPoint(0.32, 0.34), OpticalPoint(0.72, 0.34),
            OpticalPoint(0.86, 0.81), OpticalPoint(0.14, 0.81),
        )
        val position = base.copy(outline = pitch)
        assertNull(stabilizer.update(position, 2 * STEP))
        val result = checkNotNull(accepted(stabilizer, position, 3 * STEP).outline)
        assertTrue(result[0].y > 0.27)
        assertTrue(result[0].x > 0.25 && result[3].x < 0.2)
    }

    @Test
    fun missingAimAndPoseClearImmediatelyWhileOutlineStaysUsable() {
        val stabilizer = OpticalStabilizer()
        stabilizer.update(base, STEP)
        val offScreen = accepted(stabilizer, base.copy(phone = null, aim = null), 2 * STEP)
        assertEquals(rectangle, offScreen.outline)
        assertNull(offScreen.phone)
        assertNull(offScreen.aim)

        val returned = base.copy(aim = PointerPoint(2.0, 12.0))
        assertEquals(returned, accepted(stabilizer, returned, 3 * STEP))
    }

    @Test
    fun staleFramesCannotRestoreAimAndAFrameGapRestartsTheFilter() {
        val stabilizer = OpticalStabilizer()
        stabilizer.update(base, 2 * STEP)
        val shifted = base.copy(outline = rectangle.map { it.copy(y = it.y + 0.1) })
        assertNull(stabilizer.update(shifted, 2 * STEP))
        assertNull(stabilizer.update(shifted, STEP))
        assertEquals(shifted, accepted(stabilizer, shifted, 11 * STEP))

        stabilizer.reset()
        assertEquals(base, accepted(stabilizer, base, STEP))
    }

    @Test
    fun missingAndMalformedOutlinesDoNotAuthorizeAnAim() {
        val stabilizer = OpticalStabilizer()
        stabilizer.update(base, STEP)
        assertNull(accepted(stabilizer, base.copy(outline = null), 2 * STEP).aim)
        val crossed = listOf(rectangle[0], rectangle[2], rectangle[1], rectangle[3])
        assertNull(stabilizer.update(base.copy(outline = crossed), 3 * STEP))
    }

    private fun accepted(stabilizer: OpticalStabilizer, reading: OpticalScreenReading, ns: Long) =
        checkNotNull(stabilizer.update(reading, ns))

    private companion object {
        const val STEP = 33_000_000L
    }
}
