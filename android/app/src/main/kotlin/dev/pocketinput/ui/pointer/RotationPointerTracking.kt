package dev.pocketinput.ui.pointer

import android.os.SystemClock

internal class RotationPointerTracking(
    private val display: PointerDisplay,
    private val smooth: Boolean,
    private val sampleClock: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val receiptClock: () -> Long = System::nanoTime,
) {
    private var filter = PointerFilter()
    private var motion = PointerMotion(receiptClock)
    private var enteredAt: Long? = null
    private var lastAt: Long? = null
    private var outside = false

    val aim get() = if (outside) PointerAim.OUTSIDE else motion.aim
    val awaitingReceiptSince get() = motion.awaitingReceiptSince

    fun offer(
        calibration: PointerCalibration,
        sample: PointerSample,
        discard: () -> Unit,
        move: (Int, Int, Int, Long) -> Boolean,
    ) {
        val at = sample.atNanos
        val previous = lastAt
        if (previous != null && at <= previous) return
        val remaining = remainingMillis(sampleClock(), at)
        if (remaining <= 0) {
            reset(discard)
            return
        }
        if (previous != null && at - previous > FRESH_AIM_NS) reset(discard)
        lastAt = at
        val raw = calibration.project(sample.ray)
        if (raw == null || !inside(raw)) {
            reset(discard)
            outside = true
            return
        }

        val entered = enteredAt ?: at.also { enteredAt = it }
        if (at - entered < REENTRY_NS) return

        val position = if (smooth) calibration.project(filter.update(sample.ray, at)) else raw
        if (position == null || !inside(position)) {
            reset(discard)
            outside = true
            return
        }
        outside = false
        motion.offer(position, at, display) { x, y, monitor -> move(x, y, monitor, remaining) }
    }

    fun reset(discard: () -> Unit) {
        if (enteredAt != null) {
            discard()
            filter = PointerFilter()
            motion = PointerMotion(receiptClock)
            enteredAt = null
        }
    }

    fun observeReceipt(appliedAt: Long?) = motion.observeReceipt(appliedAt)

    fun clickPosition(now: Long = sampleClock()): Pair<Int, Int>? =
        if (aim == PointerAim.QUEUED && remainingMillis(now, lastAt) > 0) motion.clickPosition(now) else null

    fun click(send: (Int, Int, Int, Long) -> Boolean): Boolean? {
        val now = sampleClock()
        val (x, y) = clickPosition(now) ?: return null
        return send(x, y, display.id, remainingMillis(now, lastAt))
    }

    private fun inside(point: PointerPoint): Boolean =
        point.x in 0.0..(display.width - 1.0) && point.y in 0.0..(display.height - 1.0)

    private fun remainingMillis(now: Long, at: Long?): Long {
        val age = now - (at ?: return 0)
        return if (age in 0 until FRESH_AIM_NS) (FRESH_AIM_NS - age) / 1_000_000 else 0
    }

    private companion object {
        const val FRESH_AIM_NS = 100_000_000L
        const val REENTRY_NS = 40_000_000L
    }
}
