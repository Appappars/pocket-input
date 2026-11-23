package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PointerCalibrationTest {
    private val corners = listOf(
        PointerPoint(24.0, 24.0),
        PointerPoint(1895.0, 24.0),
        PointerPoint(1895.0, 1055.0),
        PointerPoint(24.0, 1055.0),
    )
    private val center = PointerPoint(960.0, 540.0)

    @Test
    fun fitsScreenAndIndependentPointsAcrossPhoneReferenceFrames() {
        for (rotation in listOf(0.0, PI / 2, PI, PI * 1.7)) {
            val calibration = fit(rotation = rotation)
            for (point in corners + listOf(center, PointerPoint(420.0, 889.0))) {
                assertPoint(point, calibration.project(ray(point, rotation = rotation)))
            }
        }
    }

    @Test
    fun rejectsRepeatedCrossedAndOppositeRays() {
        val rays = corners.map { ray(it) }
        assertNull(PointerCalibration.fit(List(4) { rays.first() }, corners))
        assertNull(PointerCalibration.fit(listOf(rays[0], rays[2], rays[1], rays[3]), corners))
        val toward = ray(center)
        assertNull(fit().project(toward * -1.0))
    }

    @Test
    fun alignsTranslatedPivotUsingSingleAnchorAndRejectsLargeCorrections() {
        val previous = fit()
        val shiftedRay = ray(center, pivotX = 1074.0, pivotY = 492.0)
        val shift = previous.correction(shiftedRay, center)!!
        assertPoint(PointerPoint(114.0, -48.0), shift)
        val aligned = previous.translated(shift)
        val check = PointerPoint(1575.0, 275.0)
        assertPoint(check, aligned.project(ray(check, pivotX = 1074.0, pivotY = 492.0)))
        assertNull(previous.correction(ray(center, pivotX = 1800.0), center))
    }

    @Test
    fun reportsIndependentCenterError() {
        val calibration = fit()
        val displaced = calibration.project(ray(PointerPoint(963.0, 544.0)))!!
        assertEquals(5.0, displaced.distanceTo(center), 0.00001)
    }

    @Test
    fun selectsSensorSampleClosestToFirstTouchAndDropsStaleSamples() {
        val history = PointerSamples()
        val tieBefore = PointerSample(100_000_000, ray(corners.first()))
        val closest = PointerSample(109_000_000, ray(center))
        history.add(tieBefore)
        history.add(closest)
        assertEquals(closest, history.at(106_000_000))
        assertNull(history.at(120_000_000))
        assertNull(history.latest(210_000_000))

        history.add(PointerSample(700_000_000, ray(center)))
        assertNull(history.at(tieBefore.atNanos))
    }

    @Test
    fun filterSettlesAfterMovementAndRestartsAfterAStaleSample() {
        val filter = PointerFilter()
        val start = ray(center)
        val end = ray(PointerPoint(1440.0, 540.0))
        assertEquals(start, filter.update(start, 5_000_000))
        val smoothed = filter.update(end, 10_000_000)
        check(smoothed.x > start.x && smoothed.x < end.x)
        assertEquals(end, filter.update(end, 250_000_000))
    }

    @Test
    fun clickUsesLatestValidPositionEvenWhenMotionPacketIsThrottled() {
        val motion = PointerMotion()
        val display = PointerDisplay(1920, 1080, 1, true)
        val transmitted = mutableListOf<Pair<Int, Int>>()
        val move: (Int, Int, Int) -> Boolean = { x, y, _ -> transmitted.add(x to y) }
        motion.offer(PointerPoint(960.0, 540.0), 10_000_000, display, move)
        motion.offer(PointerPoint(965.0, 545.0), 15_000_000, display, move)
        assertEquals(listOf(960 to 540), transmitted)
        assertEquals(965 to 545, motion.clickPosition(17_000_000))
        assertNull(motion.clickPosition(120_000_000))
        motion.offer(PointerPoint(-1.0, 0.0), 20_000_000, display, move)
        assertNull(motion.clickPosition(22_000_000))
    }

    private fun fit(rotation: Double = 0.0): PointerCalibration =
        checkNotNull(PointerCalibration.fit(corners.map { ray(it, rotation = rotation) }, corners))

    private fun ray(
        point: PointerPoint,
        pivotX: Double = 960.0,
        pivotY: Double = 540.0,
        rotation: Double = 0.0,
    ): PointerRay {
        val x = (point.x - pivotX) / 1920.0
        val y = (point.y - pivotY) / 1920.0
        return checkNotNull(PointerRay(x * cos(rotation) + sin(rotation), y, cos(rotation) - x * sin(rotation)).unit())
    }

    private fun assertPoint(expected: PointerPoint, actual: PointerPoint?) {
        assertNotNull(actual)
        assertEquals(expected.x, actual!!.x, 0.01)
        assertEquals(expected.y, actual.y, 0.01)
    }
}
