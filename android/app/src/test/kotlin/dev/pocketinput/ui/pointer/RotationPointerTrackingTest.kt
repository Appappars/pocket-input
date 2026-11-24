package dev.pocketinput.ui.pointer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RotationPointerTrackingTest {
    private val display = PointerDisplay(1920, 1080, 1, true)
    private val corners = listOf(24 to 24, 1895 to 24, 1895 to 1055, 24 to 1055)
    private val calibration = checkNotNull(PointerCalibration.fit(
        corners.map { (x, y) -> rayAt(x, y) },
        corners.map { (x, y) -> PointerPoint(x.toDouble(), y.toDouble()) },
    ))
    private var now = 1_000_000_000L
    private var deliveryLag = 0L
    private var discarded = 0
    private var moveValidity = 0L
    private val moved = mutableListOf<Triple<Int, Int, Int>>()
    private val tracking = RotationPointerTracking(
        display, smooth = true, sampleClock = { now + deliveryLag }, receiptClock = { now + deliveryLag },
    )

    @Test
    fun rawExitDisarmsClickBeforeTheFilterAndReturnStartsAtTheNewAim() {
        point(1870, 540)
        point(1870, 540, afterMs = 40)
        assertEquals(1870 to 540, tracking.clickPosition(now))

        point(1930, 540, afterMs = 5)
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
        point(960, 1110, afterMs = 5)
        point(960, 540, afterMs = 5)
        point(960, 1110, afterMs = 20)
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
        point(-30, 540, afterMs = 10)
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
        assertNull(tracking.click { _, _, _, _ -> error("stale click") })

        deliveryLag = 23_000_000
        point(420, 540, afterMs = 10)
        point(520, 540, afterMs = 40)
        assertEquals(listOf(Triple(520, 540, 1)), moved)
        assertEquals(77L, moveValidity)
        assertEquals(true, tracking.click { x, y, monitor, validForMs ->
            assertEquals(Triple(520, 540, 1), Triple(x, y, monitor))
            assertEquals(77L, validForMs)
            true
        })
    }

    private fun point(x: Int, y: Int, afterMs: Long = 0, accepted: Boolean = true) {
        now += afterMs * 1_000_000
        tracking.offer(calibration, PointerSample(now, rayAt(x, y)), { discarded++ }) { px, py, monitor, validForMs ->
            moveValidity = validForMs
            if (accepted) moved += Triple(px, py, monitor)
            accepted
        }
    }

    private fun rayAt(x: Int, y: Int) = checkNotNull(
        PointerRay((x - 960) / 1600.0, 1.0, (540 - y) / 1600.0).unit(),
    )
}
