package dev.pocketinput.ui.pointer

import dev.pocketinput.agent.AgentWire
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerAimPracticeTest {
    private val desktop = PointerDisplay(1920, 1080, 0, true, 0, 0)

    @Test
    fun refinementImprovesHeldOutTargetsAndSurvivesRestartOnPortraitDisplay() {
        val display = PointerDisplay(600, 1600, 2, false, -600, -450)
        val base = baseCalibration(display)
        val samples = samples(display, base) { _, point ->
            val x = point.x / display.width - 0.5
            val y = point.y / display.height - 0.5
            PointerPoint(11.0 + 36 * x + 22 * y, -7.0 + 18 * x - 30 * y)
        }

        val result = checkNotNull(evaluatePointerPractice(base, display, samples))
        val model = checkNotNull(result.calibration)
        assertTrue(result.headingReady)
        assertTrue(result.beforeError > 10)
        assertTrue(checkNotNull(result.afterError) < result.beforeError * 0.35)
        val restored = checkNotNull(PointerCalibration.restore(model.snapshot, display))
        for (sample in samples) {
            val beforeRestart = checkNotNull(model.project(sample.ray))
            val afterRestart = checkNotNull(restored.project(sample.ray))
            assertEquals(0.0, beforeRestart.distanceTo(afterRestart), 1e-6)
        }
        val edge = PointerPoint(0.0, (display.height - 1).toDouble())
        val edgeRay = checkNotNull(base.directionTo(edge))
        val maxMovement = hypot(display.width.toDouble(), display.height.toDouble()) * 0.025
        assertTrue(checkNotNull(model.project(edgeRay)).distanceTo(edge) <= maxMovement)
    }

    @Test
    fun aMisaimedTrainingTargetDoesNotOverrideConsistentEvidenceFromTheOthers() {
        val base = baseCalibration(desktop)
        val offset = PointerPoint(14.0, -11.0)
        val samples = samples(desktop, base) { index, _ ->
            if (index == 4) PointerPoint(-40.0, 33.0) else offset
        }.mapIndexed { index, sample -> if (index == 4) sample.copy(headingReady = false) else sample }

        val result = checkNotNull(evaluatePointerPractice(base, desktop, samples))
        assertEquals(hypot(offset.x, offset.y), result.beforeError, 1e-6)
        assertEquals(0.0, checkNotNull(result.afterError), 1e-6)
        assertFalse(result.headingReady)
    }

    @Test
    fun fittingTargetsAloneCannotApproveARefinement() {
        val base = baseCalibration(desktop)
        val samples = samples(desktop, base) { index, _ ->
            if (index % 2 == 0) PointerPoint(15.0, -15.0) else PointerPoint(0.0, 0.0)
        }
        val result = checkNotNull(evaluatePointerPractice(base, desktop, samples))
        assertEquals(0.0, result.beforeError, 1e-6)
        assertNull(result.afterError)
        assertNull(result.calibration)
    }

    @Test
    fun lowerAverageErrorCannotHideARegressionOnOneCheckTarget() {
        val base = baseCalibration(desktop)
        val samples = samples(desktop, base) { index, _ ->
            if (index == 7) PointerPoint(0.0, 0.0) else PointerPoint(24.0, 0.0)
        }
        val result = checkNotNull(evaluatePointerPractice(base, desktop, samples))
        assertTrue(result.beforeError > 20)
        assertNull(result.calibration)
    }

    @Test
    fun correctionTooLargeForTheMonitorRequiresAFullCalibration() {
        val display = PointerDisplay(480, 320, 3, false, -480, 0)
        val base = baseCalibration(display)
        val samples = samples(display, base) { _, _ -> PointerPoint(26.0, 22.0) }
        val result = checkNotNull(evaluatePointerPractice(base, display, samples))
        assertEquals(hypot(26.0, 22.0), result.beforeError, 1e-6)
        assertNull(result.calibration)
    }

    @Test
    fun incompleteDuplicateAndOutOfBoundsTargetsAreInvalid() {
        val base = baseCalibration(desktop)
        val samples = samples(desktop, base) { _, _ -> PointerPoint(7.0, 2.0) }
        assertNull(evaluatePointerPractice(base, desktop, samples.dropLast(1)))
        assertNull(evaluatePointerPractice(base, desktop, samples.dropLast(1) + samples.first()))
        val outside = samples.last().copy(target = PointerPoint(desktop.width.toDouble(), 20.0))
        assertNull(evaluatePointerPractice(base, desktop, samples.dropLast(1) + outside))
    }

    private fun baseCalibration(display: PointerDisplay): PointerCalibration {
        val right = display.width - 25.0
        val bottom = display.height - 25.0
        val points = listOf(
            PointerPoint(24.0, 24.0), PointerPoint(right, 24.0),
            PointerPoint(right, bottom), PointerPoint(24.0, bottom),
        )
        val depth = maxOf(display.width, display.height).toDouble()
        val rays = points.map { (x, y) ->
            PointerRay((x - display.width / 2.0) / depth, 1.0, (display.height / 2.0 - y) / depth)
        }
        return checkNotNull(PointerCalibration.fit(rays, points))
    }

    private fun samples(
        display: PointerDisplay,
        base: PointerCalibration,
        offset: (Int, PointerPoint) -> PointerPoint,
    ): List<PointerPracticeSample> {
        val positions = listOf(27 to 27, 17 to 35, 73 to 27, 83 to 35, 73 to 73, 83 to 65, 27 to 73, 17 to 65)
        check(positions.size == AgentWire.PRACTICE_TARGETS)
        return positions.mapIndexed { index, (x, y) ->
            val target = PointerPoint(((display.width - 1) * x / 100).toDouble(), ((display.height - 1) * y / 100).toDouble())
            val ray = checkNotNull(base.directionTo(target - offset(index, target)))
            PointerPracticeSample(target, ray, headingReady = true)
        }
    }
}
