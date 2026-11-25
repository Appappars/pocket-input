package dev.pocketinput.ui.pointer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RotationPointerTrackingTest {
    private val display = PointerDisplay(1920, 1080, 1, true)
    private val corners = listOf(24 to 24, 1895 to 24, 1895 to 1055, 24 to 1055)
    private val calibration = checkNotNull(PointerCalibration.fit(
        corners.map { (x, y) -> rayAt(x, y) },
        corners.map { (x, y) -> PointerPoint(x.toDouble(), y.toDouble()) },
    ))
    private val secondary = PointerDisplay(1280, 1024, 2, false, left = 1920, top = 0)
    private val secondaryCalibration = checkNotNull(PointerCalibration.fit(
        listOf(rayAt(810, 300), rayAt(1310, 300), rayAt(1310, 750), rayAt(810, 750)),
        listOf(
            PointerPoint(0.0, 0.0), PointerPoint(1279.0, 0.0),
            PointerPoint(1279.0, 1023.0), PointerPoint(0.0, 1023.0),
        ),
    ))
    private var now = 1_000_000_000L
    private var deliveryLag = 0L
    private var discarded = 0
    private var moveValidity = 0L
    private val moved = mutableListOf<Triple<Int, Int, Int>>()
    private var tracking = newTracking(RotationAimDisplay(display, calibration))

    private fun newTracking(vararg displays: RotationAimDisplay, preferredDisplayId: Int? = null) = RotationPointerTracking(
        displays.toList(), smooth = false,
        sampleClock = { now + deliveryLag }, receiptClock = { now + deliveryLag },
        preferredDisplayId = preferredDisplayId,
    )

    @Test
    fun firstAimAfterAlignmentStaysOnTheSelectedSecondaryAndFollowsTheTurn() {
        val desktopPrimary = display.copy(left = 0, top = 0)
        val center = PointerPoint(640.0, 512.0)
        val shift = checkNotNull(secondaryCalibration.correction(rayAt(1100, 485), center))
        val aligned = RotationAimDisplay(secondary, secondaryCalibration.translated(shift))
        tracking = newTracking(RotationAimDisplay(desktopPrimary, calibration), aligned, preferredDisplayId = secondary.id)

        point(1100, 485)
        point(1100, 485, afterMs = 40)
        assertEquals(listOf(Triple(640, 512, 2)), moved)

        point(1110, 496, afterMs = 20)
        val (x, y, monitor) = moved.last()
        assertEquals(2, monitor)
        assertTrue(x > 640 && y > 512)
    }

    @Test
    fun aNewCalibrationCanMoveBeforeTheCompassReportsReliableHeading() {
        point(960, 540, headingReady = false)
        point(960, 540, afterMs = 40, headingReady = false)
        assertEquals(listOf(Triple(960, 540, 1)), moved)
        assertEquals(960 to 540, tracking.clickPosition(now))
    }

    @Test
    fun restoredCalibrationDisarmsMotionAndClicksWhileHeadingIsUnreliable() {
        tracking = newTracking(RotationAimDisplay(display, calibration, needsReliableHeading = true))
        point(960, 540, headingReady = false)
        point(960, 540, afterMs = 40, headingReady = false)
        assertEquals(emptyList<Triple<Int, Int, Int>>(), moved)
        assertNull(tracking.clickPosition(now))

        point(960, 540, afterMs = 10)
        point(960, 540, afterMs = 40)
        assertEquals(960 to 540, tracking.clickPosition(now))
        point(1560, 540, afterMs = 10, headingReady = false)
        assertEquals(listOf(Triple(960, 540, 1)), moved)
        assertEquals(1, discarded)
        assertNull(tracking.clickPosition(now))
    }

    @Test
    fun anUntrustedRestoredDisplayDoesNotBlockTheFreshlyCalibratedDisplay() {
        tracking = newTracking(
            RotationAimDisplay(display, calibration),
            RotationAimDisplay(display.copy(id = 2, primary = false), calibration, needsReliableHeading = true),
        )
        point(960, 540, headingReady = false)
        point(960, 540, afterMs = 40, headingReady = false)
        assertEquals(listOf(Triple(960, 540, 1)), moved)
        assertEquals(960 to 540, tracking.clickPosition(now))
    }

    @Test
    fun restoringHeadingDoesNotStealAimFromTheActiveDisplayInTheOverlap() {
        tracking = newTracking(
            RotationAimDisplay(display.copy(id = 2, primary = false), calibration, needsReliableHeading = true),
            RotationAimDisplay(display, calibration),
            preferredDisplayId = 2,
        )
        point(960, 540, headingReady = false)
        point(960, 540, afterMs = 40, headingReady = false)
        point(960, 540, afterMs = 10)
        point(970, 545, afterMs = 40)

        assertEquals(listOf(Triple(960, 540, 1), Triple(970, 545, 1)), moved)
    }

    @Test
    fun sensorGapDoesNotStealAimFromTheActiveDisplayInTheOverlap() {
        tracking = newTracking(
            RotationAimDisplay(display, calibration), RotationAimDisplay(secondary, secondaryCalibration),
            preferredDisplayId = secondary.id,
        )
        point(700, 540)
        point(700, 540, afterMs = 40)
        point(1100, 540, afterMs = 20)
        point(1100, 540, afterMs = 101)
        point(1100, 540, afterMs = 40)

        assertEquals(listOf(Triple(700, 540, 1), Triple(1100, 540, 1), Triple(1100, 540, 1)), moved)

        tracking.reset { discarded++ }
        assertNull(tracking.clickPosition(now))
        point(1100, 540, afterMs = 220)
        point(1100, 540, afterMs = 40)

        assertEquals(4, moved.size)
        assertEquals(Triple(1100, 540, 1), moved.last())
    }

    @Test
    fun rawExitDisarmsClickBeforeTheFilterAndReturnStartsAtTheNewAim() {
        point(1870, 540)
        point(1870, 540, afterMs = 40)
        assertEquals(1870 to 540, tracking.clickPosition(now))

        point(1930, 540, afterMs = 5, backward = true)
        assertEquals(PointerAim.OUTSIDE, tracking.aim)
        assertEquals(1, discarded)
        assertNull(tracking.clickPosition(now))
        assertEquals(listOf(Triple(1870, 540, 1)), moved)

        point(25, 320, afterMs = 50)
        point(30, 315, afterMs = 20)
        assertNull(tracking.clickPosition(now))
        assertEquals(1, moved.size)
        point(40, 300, afterMs = 20)
        assertEquals(Triple(40, 300, 1), moved.last())
        assertEquals(40 to 300, tracking.clickPosition(now))
    }

    @Test
    fun briefCrossingAndStaleSamplesDoNotRearmTheClick() {
        point(960, 540)
        point(960, 540, afterMs = 40)
        point(960, 1110, afterMs = 5, backward = true)
        point(960, 540, afterMs = 5)
        point(960, 1110, afterMs = 20, backward = true)
        point(960, 540, afterMs = 5)
        point(960, 540, afterMs = 101)
        assertEquals(1, moved.size)
        assertNull(tracking.clickPosition(now))
        assertEquals(PointerAim.OUTSIDE, tracking.aim)
    }

    @Test
    fun clickRequiresFreshAimAndAcceptedMovementAfterReturn() {
        point(960, 540)
        point(960, 540, afterMs = 40)
        assertNull(tracking.clickPosition(now + 101_000_000))
        point(-30, 540, afterMs = 10, backward = true)
        point(600, 540, afterMs = 10)
        point(600, 540, afterMs = 40, accepted = false)
        assertEquals(PointerAim.REJECTED, tracking.aim)
        assertNull(tracking.clickPosition(now))
        point(600, 540, afterMs = 5)
        assertEquals(600 to 540, tracking.clickPosition(now))
    }

    @Test
    fun oldDeliveredSamplesNeverMoveTheCursorAndTheQueueGetsOnlyTheRemainingTime() {
        deliveryLag = 200_000_000
        point(100, 540)
        point(300, 540, afterMs = 40)
        assertEquals(emptyList<Triple<Int, Int, Int>>(), moved)
        assertEquals(false, tracking.atCurrentAim { _, _, _, _ -> error("stale click") })

        deliveryLag = 23_000_000
        point(420, 540, afterMs = 10)
        point(520, 540, afterMs = 40)
        assertEquals(listOf(Triple(520, 540, 1)), moved)
        assertEquals(77L, moveValidity)
        assertEquals(true, tracking.atCurrentAim { x, y, monitor, validForMs ->
            assertEquals(Triple(520, 540, 1), Triple(x, y, monitor))
            assertEquals(77L, validForMs)
            true
        })
    }

    @Test
    fun beyondASideOnlyTheHorizontalAxisStops() {
        point(1800, 220)
        point(1930, 220, afterMs = 40)
        point(1950, 720, afterMs = 12)
        assertEquals(listOf(Triple(1919, 220, 1), Triple(1919, 720, 1)), moved)
        assertEquals(true, tracking.atEdge)
        assertEquals(1919 to 720, tracking.clickPosition(now))
        assertEquals(0, discarded)
    }

    private fun point(
        x: Int, y: Int, afterMs: Long = 0, accepted: Boolean = true, backward: Boolean = false,
        headingReady: Boolean = true,
    ) {
        now += afterMs * 1_000_000
        val ray = rayAt(x, y) * (if (backward) -1.0 else 1.0)
        val sample = PointerSample(now, ray, headingReady = headingReady)
        tracking.offer(sample, { discarded++ }, { _, _, _, _ -> error("unexpected handoff") }) { px, py, monitor, validForMs ->
            moveValidity = validForMs
            if (accepted) moved += Triple(px, py, monitor)
            accepted
        }
    }

    private fun rayAt(x: Int, y: Int) = checkNotNull(
        PointerRay((x - 960) / 1600.0, 1.0, (540 - y) / 1600.0).unit(),
    )
}
