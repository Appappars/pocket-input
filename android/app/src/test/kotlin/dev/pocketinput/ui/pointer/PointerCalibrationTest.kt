package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerCalibrationTest {
    @Test
    fun applyingTheSameRestoredModelKeepsItsHeadingRequirement() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        val saved = fit()
        assertTrue(state.beginRestore())
        state.completeRestore(mapOf(0 to saved))
        state.submit(0, saved, afterAcceptance = 3, reliableHeading = false)
        assertTrue(state.accept(4))
        assertTrue(state.needsReliableHeading(0))
    }

    @Test
    fun pendingAlignmentKeepsMonitorSelection() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        val saved = mapOf(0 to fit(), 1 to fit(rotation = 0.5))
        assertTrue(state.beginRestore())
        state.completeRestore(saved)
        assertEquals(1, state.committedDisplayId)

        val aligned = saved.getValue(1).translated(PointerPoint(-20.0, 10.0))
        state.submit(1, aligned, afterAcceptance = 5)
        assertTrue(state.calibrations.isEmpty())
        assertEquals(1, state.committedDisplayId)

        assertTrue(state.accept(6))
        assertEquals(1, state.committedDisplayId)
        assertEquals(mapOf(0 to saved.getValue(0), 1 to aligned), state.calibrations)
    }

    @Test
    fun savedCalibrationWaitsForConfirmationAndCanRetryAfterFailureOrCameraUse() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        val models = mapOf(0 to fit(), 1 to fit(rotation = 0.5))
        assertTrue(state.canRestore)
        assertTrue(state.beginRestore())
        assertFalse(state.beginRestore())
        assertTrue(state.calibrations.isEmpty())
        state.failRestore()
        assertTrue(state.restoreFailed)
        state.retryRestore()
        assertTrue(state.beginRestore())
        state.completeRestore(models)
        assertEquals(models, state.calibrations)
        state.clear()
        assertTrue(state.calibrations.isEmpty())
        assertTrue(state.canRestore)
        assertTrue(state.beginRestore())
        state.completeRestore(models)
        assertEquals(models, state.calibrations)
    }

    @Test
    fun reapplyingSavedCalibrationReplacesTemporaryModelsOnlyAfterBothDisplaysAreAcknowledged() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        val saved = mapOf(0 to fit(), 1 to fit(rotation = 0.5))
        assertTrue(state.beginRestore())
        state.completeRestore(saved)
        val temporary = fit(rotation = -0.05)
        state.submit(0, temporary, afterAcceptance = 0, reliableHeading = false)
        assertTrue(state.accept(1))
        assertTrue(state.canReapplySaved)

        state.reapplySaved()
        assertFalse(state.canReapplySaved)
        assertEquals(saved + (0 to temporary), state.calibrations)
        assertTrue(state.beginRestore())
        state.completeRestore(saved)
        assertEquals(saved, state.calibrations)
        assertEquals(saved, state.persistableCalibrations)
        assertTrue(state.canReapplySaved)
        assertFalse(state.reapplySavedFailed)
    }

    @Test
    fun reapplyFailureKeepsCurrentCalibrationAndMissingDataHidesTheAction() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        assertTrue(state.beginRestore())
        state.completeRestore(emptyMap())
        val calibration = fit()
        state.submit(0, calibration, afterAcceptance = 0)
        assertTrue(state.accept(1))
        state.recordSave(false)
        assertFalse(state.canReapplySaved)
        state.recordSave(true)
        assertTrue(state.canReapplySaved)

        state.reapplySaved()
        assertTrue(state.beginRestore())
        state.failRestore()
        assertEquals(mapOf(0 to calibration), state.calibrations)
        assertTrue(state.reapplySavedFailed)
        assertFalse(state.restoreFailed)
        assertTrue(state.canReapplySaved)

        state.reapplySaved()
        assertFalse(state.reapplySavedFailed)
        assertTrue(state.beginRestore())
        state.completeRestore(emptyMap())
        assertEquals(mapOf(0 to calibration), state.calibrations)
        assertTrue(state.reapplySavedFailed)
        assertFalse(state.restoreFailed)
        assertFalse(state.canReapplySaved)
    }

    @Test
    fun reapplyingOneSavedDisplayPreservesOtherActiveDisplays() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        val saved = mapOf(0 to fit())
        assertTrue(state.beginRestore())
        state.completeRestore(saved)
        val other = fit(rotation = 0.5)
        state.submit(1, other, afterAcceptance = 0, reliableHeading = false)
        assertTrue(state.accept(1))

        state.reapplySaved()
        assertTrue(state.beginRestore())
        state.completeRestore(saved)
        assertEquals(saved + (1 to other), state.calibrations)
        assertEquals(saved, state.persistableCalibrations)
    }

    @Test
    fun absoluteHeadingWaitsOnUnreliableOrInaccurateSensorData() {
        assertFalse(pointerHeadingReliable(0, -1f))
        assertFalse(pointerHeadingReliable(3, 0.5f))
        assertTrue(pointerHeadingReliable(3, 0.08f))
        assertTrue(pointerHeadingReliable(2, -1f))
    }

    @Test
    fun firstCalibrationCanUseStableSamplesBeforeAbsoluteHeadingIsReliable() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        val display = PointerDisplay(1920, 1080, 0, true)
        assertTrue(state.beginRestore())
        state.completeRestore(emptyMap())
        assertEquals(PointerStatus.CALIBRATE, idleRotationPointerStatus(false, false, PointerStatus.VERIFYING))

        val history = PointerSamples()
        val ray = PointerRay(0.0, 1.0, 0.0)
        repeat(12) { history.add(PointerSample(it * 10_000_000L, ray, headingReady = false)) }
        val sample = checkNotNull(history.latest(110_000_000L))
        assertEquals(PointerMeasurement(ray, headingReady = false), history.measure(sample, beforeTouch = false))

        state.submit(display.id, fit(), afterAcceptance = 0, reliableHeading = false)
        assertTrue(state.accept(1))
        assertFalse(state.aimDisplays(listOf(display), display, false).single().needsReliableHeading)
        assertTrue(state.persistableCalibrations.isEmpty())
    }

    @Test
    fun confirmingOneDisplayKeepsTheHeadingCheckForOtherRestoredDisplays() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        val left = PointerDisplay(1920, 1080, 0, true)
        val right = PointerDisplay(1920, 1080, 1, false)
        val displays = listOf(left, right)
        assertTrue(state.beginRestore())
        val saved = mapOf(left.id to fit(), right.id to fit(rotation = 0.5))
        state.completeRestore(saved)
        assertEquals(listOf(true, true), state.aimDisplays(displays, left, true).map { it.needsReliableHeading })

        val temporary = fit(rotation = -0.05)
        state.submit(left.id, temporary, afterAcceptance = 0, reliableHeading = false)
        assertTrue(state.accept(1))
        assertEquals(listOf(false, true), state.aimDisplays(displays, left, true).map { it.needsReliableHeading })
        assertEquals(temporary, state.calibrations[left.id])
        assertFalse(state.usesPersistableCalibration(left.id))
        assertEquals(saved, state.persistableCalibrations)

        val permanent = fit(rotation = -0.06)
        state.submit(left.id, permanent, afterAcceptance = 1)
        assertTrue(state.accept(2))
        assertEquals(saved + (left.id to permanent), state.persistableCalibrations)
        assertTrue(state.usesPersistableCalibration(left.id))
    }

    @Test
    fun calibrationUsesSteadySamplesBeforeTheTapEvenIfTouchMovesThePhone() {
        val history = PointerSamples()
        for (i in 0..19) {
            val noise = if (i % 2 == 0) 0.0005 else -0.0005
            history.add(PointerSample(i * 10_000_000L, checkNotNull(PointerRay(noise, 1.0, 0.0).unit())))
        }
        val touch = PointerSample(200_000_000L, checkNotNull(PointerRay(0.05, 1.0, 0.0).unit()))
        history.add(touch)
        val captured = checkNotNull(history.measure(touch, beforeTouch = true))
        assertEquals(0.0, captured.ray.x, 0.0001)
        assertTrue(captured.headingReady)
        assertNull(history.measure(touch, beforeTouch = false))
    }

    @Test
    fun calibrationRejectsAimingWhileMovingAndSensorGaps() {
        val history = PointerSamples()
        for (i in 0..10) {
            history.add(PointerSample(i * 15_000_000L, checkNotNull(PointerRay(i * 0.003, 1.0, 0.0).unit())))
        }
        val moving = checkNotNull(history.latest(150_000_000L))
        assertNull(history.measure(moving, beforeTouch = false))
        history.clear()
        for (at in listOf(0L, 30_000_000L, 130_000_000L)) history.add(PointerSample(at, moving.ray))
        assertNull(history.measure(checkNotNull(history.latest(130_000_000L)), beforeTouch = false))
    }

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
    fun inverseFindsTheWindowsMarkerInASkewedAngularContour() {
        val rays = listOf(
            PointerRay(-0.23, 1.0, 0.05),
            PointerRay(0.19, 1.0, 0.14),
            PointerRay(0.26, 1.0, -0.06),
            PointerRay(-0.22, 1.0, -0.15),
        )
        val calibration = checkNotNull(PointerCalibration.fit(rays, corners))
        val frame = checkNotNull(PointerAngularFrame.from(rays.first()))
        val target = checkNotNull(calibration.directionTo(center))
        assertPoint(center, calibration.project(target))
        val plotted = checkNotNull(frame.project(target))
        val angularBox = rays.map { checkNotNull(frame.project(it)) }
        val boxCenter = PointerPoint(
            (angularBox.minOf { it.x } + angularBox.maxOf { it.x }) / 2,
            (angularBox.minOf { it.y } + angularBox.maxOf { it.y }) / 2,
        )
        assertTrue(plotted.distanceTo(boxCenter) > 0.5)

        val recentered = calibration.translated(PointerPoint(113.0, -65.0))
        assertPoint(center, recentered.project(checkNotNull(recentered.directionTo(center))))
    }

    @Test
    fun alignmentOnlyChangesTheMeasuredMonitorAndWaitsForAcknowledgement() {
        val state = PointerCalibrationState(multiDisplay = true)
        val first = fit()
        val second = fit(rotation = 0.65)
        state.submit(0, first, 0)
        state.accept(1)
        state.submit(1, second, 1)
        state.accept(2)
        assertEquals(setOf(0, 1), state.calibrations.keys)

        val drifted = ray(center, rotation = 0.05)
        val adjustment = checkNotNull(first.correction(drifted, center))
        state.submit(0, first.translated(adjustment), 2)
        assertTrue(state.calibrations.isEmpty())
        state.accept(3)
        assertPoint(center, state.calibrations.getValue(0).project(drifted))
        val otherTarget = PointerPoint(780.0, 880.0)
        val otherRay = checkNotNull(second.directionTo(otherTarget))
        val otherModel = state.calibrations.getValue(1)
        assertPoint(otherTarget, otherModel.project(otherRay))
        assertEquals(second, otherModel)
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
    fun repeatedCaptureNamesThePreviousCornerBeforeFourPoints() {
        val first = ray(corners[0])
        val next = ray(corners[0] + PointerPoint(20.0, 0.0))
        assertEquals(
            PointerCornerCapture.Issue.Repeated(0),
            checkPointerCorner(listOf(first), corners.take(1), next, corners[1]),
        )
        assertEquals(
            PointerCornerCapture.Accepted(),
            checkPointerCorner(listOf(first), corners.take(1), ray(corners[1]), corners[1]),
        )
    }

    @Test
    fun lowerCornerRequiresAChangeInHeightEvenAfterMovingSideways() {
        val top = corners.take(2)
        val upright = ray(corners[1] - PointerPoint(500.0, 0.0))
        assertEquals(
            PointerCornerCapture.Issue.NoHeight,
            checkPointerCorner(top.map { ray(it) }, top, upright, corners[2]),
        )
        assertEquals(
            PointerCornerCapture.Accepted(),
            checkPointerCorner(top.map { ray(it) }, top, ray(corners[2]), corners[2]),
        )
    }

    @Test
    fun aBadFourthCaptureCanBeRetakenUsingTheSameFirstThreeCorners() {
        val previous = corners.take(3)
        val rays = previous.map { ray(it, rotation = PI / 2) }
        val fourth = corners.last()
        assertEquals(
            PointerCornerCapture.Issue.InvalidShape,
            checkPointerCorner(rays, previous, ray(center, rotation = PI / 2), fourth),
        )
        val accepted = checkPointerCorner(rays, previous, ray(fourth, rotation = PI / 2), fourth)
            as PointerCornerCapture.Accepted
        assertPoint(center, checkNotNull(accepted.model).project(ray(center, rotation = PI / 2)))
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
    fun levelMeasuresSignedRollIndependentlyOfPitch() {
        val roll = PI / 6
        for (verticalProjection in listOf(1.0, 0.7, 0.3)) {
            val rightUp = sin(roll) * verticalProjection
            val screenUp = cos(roll) * verticalProjection
            assertEquals(0.0, pointerRollDegrees(0.0, screenUp)!!, 0.00001)
            assertEquals(30.0, pointerRollDegrees(rightUp, screenUp)!!, 0.00001)
            assertEquals(-30.0, pointerRollDegrees(-rightUp, screenUp)!!, 0.00001)
            assertEquals(30.0, pointerRollDegrees(rightUp, -screenUp)!!, 0.00001)
        }
        assertNull(pointerRollDegrees(0.0, 0.0))
        assertNull(pointerRollDegrees(0.01, 0.1))
        assertNull(pointerRollDegrees(Double.NaN, 0.7))
    }

    @Test
    fun aLateConfirmationStillCommitsTheSubmittedMonitor() {
        val state = PointerCalibrationState()
        val firstModel = fit()
        state.submit(0, firstModel, afterAcceptance = 0)
        state.accept(0)
        assertTrue(state.calibrations.isEmpty())
        state.accept(1)
        assertEquals(mapOf(0 to firstModel), state.calibrations)

        val replacement = fit(rotation = PI / 2)
        val proposal = state.submit(1, replacement, afterAcceptance = 1)
        assertTrue(state.awaiting)
        assertTrue(state.calibrations.isEmpty())
        state.timeout(proposal)
        assertFalse(state.awaiting)
        assertTrue(state.calibrations.isEmpty())
        state.accept(2)
        assertEquals(mapOf(1 to replacement), state.calibrations)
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

    @Test
    fun distinguishesOutsideAimFromAnUnsentMotionAndRecovers() {
        val motion = PointerMotion()
        val display = PointerDisplay(1920, 1080, 1, true)
        assertEquals(PointerAim.WAITING, motion.aim)
        motion.offer(null, 20_000_000, display) { _, _, _ -> error("No visible target") }
        assertEquals(PointerAim.OUTSIDE, motion.aim)
        motion.offer(center, 30_000_000, display) { _, _, _ -> false }
        assertEquals(PointerAim.REJECTED, motion.aim)
        motion.offer(center, 40_000_000, display) { _, _, _ -> true }
        assertEquals(PointerAim.QUEUED, motion.aim)
        motion.offer(center, 50_000_000, display) { _, _, _ -> error("Unchanged target") }
        assertEquals(PointerAim.QUEUED, motion.aim)
        motion.offer(PointerPoint(1920.0, 540.0), 60_000_000, display) { _, _, _ -> error("Outside monitor") }
        assertEquals(PointerAim.OUTSIDE, motion.aim)
        assertNull(motion.clickPosition(61_000_000))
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
