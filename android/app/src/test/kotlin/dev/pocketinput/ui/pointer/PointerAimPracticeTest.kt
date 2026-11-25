package dev.pocketinput.ui.pointer

import dev.pocketinput.agent.AgentWire
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerAimPracticeTest {
    private val desktop = PointerDisplay(1920, 1080, 0, true, 0, 0)

    @Test
    fun practiceReportBlocksLiveInputBeforeDiscardingTheQueuedMotion() {
        val report = PointerPracticeReportState()
        val sessionId = -12L
        var discarded = false
        assertEquals(sessionId, report.inputSession(sessionId))

        report.show(null) {
            assertEquals(0L, report.inputSession(sessionId))
            discarded = true
        }
        assertTrue(discarded)
        assertEquals(0L, report.inputSession(sessionId))

        report.dismiss()
        assertEquals(sessionId, report.inputSession(sessionId))
    }

    @Test
    fun refinementUsesTheObservedTargetsAndSurvivesRestartOnPortraitDisplay() {
        val display = PointerDisplay(600, 1600, 2, false, -600, -450)
        val base = baseCalibration(display)
        val samples = samples(display, base) { _, point ->
            val x = point.x / display.width - 0.5
            val y = point.y / display.height - 0.5
            PointerPoint(11.0 + 36 * x + 22 * y, -7.0 + 18 * x - 30 * y)
        }

        val result = checkNotNull(evaluatePointerPractice(base, display, samples))
        val model = result.calibration
        assertTrue(result.headingReady)
        assertTrue(result.beforeError > 10)
        assertTrue(result.afterError < result.beforeError * 0.35)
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
    fun aMissDoesNotOverrideConsistentEvidenceFromTheOtherSevenTargets() {
        val base = baseCalibration(desktop)
        val offset = PointerPoint(14.0, -11.0)
        val samples = samples(desktop, base) { index, _ ->
            if (index == 4) PointerPoint(-40.0, 33.0) else offset
        }.mapIndexed { index, sample -> if (index == 4) sample.copy(headingReady = false) else sample }

        val result = checkNotNull(evaluatePointerPractice(base, desktop, samples))
        val sevenCorrect = 7 * (offset.x * offset.x + offset.y * offset.y)
        val expected = sqrt((sevenCorrect + 40.0 * 40 + 33.0 * 33) / 8)
        assertEquals(expected, result.beforeError, 1e-6)
        assertTrue(result.afterError < result.beforeError)
        for ((index, shot) in samples.withIndex()) {
            if (index != 4) {
                assertTrue(checkNotNull(result.calibration.project(shot.ray)).distanceTo(shot.target) < 3)
            }
        }
        assertFalse(result.headingReady)
    }

    @Test
    fun allTargetsContributeWhenOffsetsVaryAcrossMeasurements() {
        val base = baseCalibration(desktop)
        val samples = samples(desktop, base) { index, _ ->
            if (index % 2 == 0) PointerPoint(15.0, -15.0) else PointerPoint(0.0, 0.0)
        }
        val result = checkNotNull(evaluatePointerPractice(base, desktop, samples))
        assertEquals(15.0, result.beforeError, 1e-6)
        assertTrue(result.afterError in 8.0..12.0)
        assertTrue(result.calibration !== base)
    }

    @Test
    fun horizontalAndVerticalTurnsStayOnSeparateAxesAfterLearningCrossCoupling() {
        val base = baseCalibration(desktop)
        fun coupling(target: PointerPoint) = PointerPoint(
            28.0 * (target.y / desktop.height - 0.5),
            22.0 * (target.x / desktop.width - 0.5),
        )
        val samples = samples(desktop, base) { _, target -> coupling(target) }
        val result = checkNotNull(evaluatePointerPractice(base, desktop, samples))
        fun project(target: PointerPoint): PointerPoint {
            val ray = checkNotNull(base.directionTo(target - coupling(target)))
            return checkNotNull(result.calibration.project(ray))
        }
        val horizontal = project(PointerPoint(1520.0, 540.0)) - project(PointerPoint(400.0, 540.0))
        val vertical = project(PointerPoint(960.0, 850.0)) - project(PointerPoint(960.0, 230.0))
        assertTrue("Horizontal movement was $horizontal", horizontal.x > 1100 && abs(horizontal.y) < 2)
        assertTrue("Vertical movement was $vertical", vertical.y > 600 && abs(vertical.x) < 2)
    }

    @Test
    fun aLargeConsistentOffsetContributesOnlyABoundedCorrection() {
        val display = PointerDisplay(480, 320, 3, false, -480, 0)
        val base = baseCalibration(display)
        val samples = samples(display, base) { _, _ -> PointerPoint(26.0, 22.0) }
        val result = checkNotNull(evaluatePointerPractice(base, display, samples))
        assertEquals(hypot(26.0, 22.0), result.beforeError, 1e-6)
        val center = PointerPoint(display.width / 2.0, display.height / 2.0)
        val ray = checkNotNull(base.directionTo(center))
        val maximum = hypot(display.width.toDouble(), display.height.toDouble()) * 0.025
        assertEquals(maximum, checkNotNull(result.calibration.project(ray)).distanceTo(center), 1e-6)
        assertEquals(result.beforeError - maximum, result.afterError, 1e-6)
    }

    @Test
    fun aValidUnchangedSessionReturnsTheCurrentCalibration() {
        val base = baseCalibration(desktop)
        val samples = samples(desktop, base) { _, _ -> PointerPoint(0.0, 0.0) }
        val result = checkNotNull(evaluatePointerPractice(base, desktop, samples))
        assertSame(base, result.calibration)
        assertEquals(0.0, result.afterError, 1e-6)
    }

    @Test
    fun incompleteDuplicateOutOfBoundsAndUnmovedSamplesRequireARetry() {
        val base = baseCalibration(desktop)
        val samples = samples(desktop, base) { _, _ -> PointerPoint(7.0, 2.0) }
        assertNull(evaluatePointerPractice(base, desktop, samples.dropLast(1)))
        assertNull(evaluatePointerPractice(base, desktop, samples.dropLast(1) + samples.first()))
        val outside = samples.last().copy(target = PointerPoint(desktop.width.toDouble(), 20.0))
        assertNull(evaluatePointerPractice(base, desktop, samples.dropLast(1) + outside))
        val unmoved = samples.map { it.copy(ray = samples.first().ray) }
        assertNull(evaluatePointerPractice(base, desktop, unmoved))
    }

    @Test
    fun movementAlongASingleDiagonalCannotCalibrateTwoAxes() {
        val base = baseCalibration(desktop)
        val samples = samples(desktop, base) { _, target ->
            PointerPoint(0.0, target.y - (210.0 + 0.35 * target.x))
        }
        assertNull(evaluatePointerPractice(base, desktop, samples))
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
