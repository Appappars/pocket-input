package dev.pocketinput.ui.pointer

import org.junit.Assert.assertEquals
import org.junit.Test

class PointerStatusTest {
    private val ready = PointerGeometry(1, emptyList(), feedback = PointerFeedback.READY, liveFeedback = true)

    @Test
    fun aLiveAgentMustConfirmAppliedMovement() {
        val at = 1_000_000_000L
        assertEquals(PointerStatus.VERIFYING, trackingStatus(ready, PointerAim.QUEUED, at, at))
        assertEquals(PointerStatus.NO_RECEIPT, trackingStatus(ready, PointerAim.QUEUED, at, at + 2_100_000_000))
        val moved = ready.copy(feedback = PointerFeedback.MOVEMENT_APPLIED, appliedAtNanos = at + 10)
        assertEquals(PointerStatus.WORKING, trackingStatus(moved, PointerAim.QUEUED, null, at + 2_100_000_000))
        assertEquals(
            PointerStatus.WORKING_OUTSIDE,
            trackingStatus(moved, PointerAim.OUTSIDE, null, at + 2_100_000_000),
        )
        val nextBurst = at + 3_000_000_000
        assertEquals(
            PointerStatus.NO_RECEIPT,
            trackingStatus(moved, PointerAim.QUEUED, nextBurst, nextBurst + 2_100_000_000),
        )
    }

    @Test
    fun olderAgentWithoutFeedbackShowsSendingOnly() {
        val legacy = ready.copy(feedback = null, liveFeedback = false)
        assertEquals(PointerStatus.SENDING, trackingStatus(legacy, PointerAim.QUEUED, 10, Long.MAX_VALUE))
        assertEquals(PointerStatus.OUTSIDE, trackingStatus(legacy, PointerAim.OUTSIDE, null, 10))
    }

    @Test
    fun intermittentUnconfirmedMovesKeepTheOriginalDeadline() {
        var now = 1_000_000_000L
        val motion = PointerMotion { now }
        val display = PointerDisplay(1920, 1080, 0, true)
        repeat(3) { step ->
            motion.offer(PointerPoint(100.0 + step, 200.0), now, display) { _, _, _ -> true }
            now += 1_000_000_000L
        }
        assertEquals(1_000_000_000L, motion.awaitingReceiptSince)
        assertEquals(PointerStatus.NO_RECEIPT, trackingStatus(ready, motion.aim, motion.awaitingReceiptSince, now))
        motion.observeReceipt(now)
        assertEquals(null, motion.awaitingReceiptSince)
    }

    @Test
    fun stableAimRefreshesBrieflyEvenIfAnOlderMoveWasJustConfirmed() {
        var now = 1_000_000_000L
        val motion = PointerMotion(retryStable = true) { now }
        val display = PointerDisplay(1920, 1080, 0, true)
        val edge = PointerPoint(1919.0, 600.0)
        var attempts = 0
        fun sample() = motion.offer(edge, now, display) { _, _, _ -> attempts++; true }
        sample()
        motion.observeReceipt(now + 1)
        now += 150_000_000L
        sample()
        assertEquals(1, attempts)
        now += 100_000_000L
        sample()
        assertEquals(2, attempts)
        now += 800_000_000L
        sample()
        assertEquals(2, attempts)
    }

    @Test
    fun theCenterCanBeRecordedAgainWithoutRepeatingCorners() {
        assertEquals(CenterCheck.ACCEPT, centerCheck(5.0))
        assertEquals(CenterCheck.WARN, centerCheck(5.1))
        assertEquals(CenterCheck.WARN, centerCheck(40.0))
        repeat(2) { assertEquals(CenterCheck.RETRY, centerCheck(40.1)) }
        assertEquals(CenterCheck.RETRY, centerCheck(Double.POSITIVE_INFINITY))
    }
}
