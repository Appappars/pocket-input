package dev.pocketinput.ui.pointer

import android.os.SystemClock

internal class RotationPointerTracking(
    displays: List<RotationAimDisplay>,
    smooth: Boolean,
    private val sampleClock: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val receiptClock: () -> Long = System::nanoTime,
    preferredDisplayId: Int? = null,
) {
    private val fullMapper = RotationAimMapper(displays, smooth)
    private val reducedMapper = displays.filterNot { it.needsReliableHeading }.let {
        when {
            it.size == displays.size -> fullMapper
            it.isEmpty() -> null
            else -> RotationAimMapper(it, smooth)
        }
    }
    private var mapper: RotationAimMapper? = null
    private var motion = PointerMotion(retryStable = true, clock = receiptClock)
    private var enteredAt: Long? = null
    private var lastAt: Long? = null
    private var outside = false
    private var current: PointerDisplay? = null
    private var overlapDisplayId = preferredDisplayId
    private var exit: RotationAim? = null
    private var crossing: Crossing? = null
    var atEdge = false
        private set

    val aim get() = if (outside) PointerAim.OUTSIDE else motion.aim
    val awaitingReceiptSince get() = motion.awaitingReceiptSince

    fun waitsForHeading(sample: PointerSample) = reducedMapper == null && !sample.headingReady

    fun offer(
        sample: PointerSample,
        discard: () -> Unit,
        handoff: (RotationAim, RotationAim, Long, (Boolean) -> Unit) -> Boolean,
        move: (Int, Int, Int, Long) -> Boolean,
    ) {
        val at = sample.atNanos
        val previous = lastAt
        if (previous != null && at <= previous) return
        val remaining = remainingMillis(sampleClock(), at)
        val availableMapper = if (sample.headingReady) fullMapper else reducedMapper
        if (remaining <= 0 || availableMapper == null) {
            reset(discard)
            return
        }
        if (mapper !== availableMapper || previous != null && at - previous > FRESH_AIM_NS) reset(discard)
        mapper = availableMapper
        lastAt = at
        val target = availableMapper.target(sample.ray, at, sample.angularSpeed, current?.id ?: overlapDisplayId)
        if (target == null) {
            reset(discard)
            outside = true
            return
        }

        val entered = enteredAt ?: at.also { enteredAt = it }
        if (at - entered < REENTRY_NS) return

        outside = false
        if (crossing == null && target.transition && current != null) {
            if (target.display == current) {
                exit = target
                return
            }
            exit?.let { crossing = Crossing(it, target) }
        }
        exit = null
        val inProgress = crossing
        if (inProgress != null) {
            if (target.display == inProgress.entry.display) {
                if (!inProgress.queued) {
                    inProgress.queued = handoff(inProgress.exit, inProgress.entry, remaining) { delivered ->
                        if (crossing === inProgress) {
                            inProgress.queued = false
                            if (delivered) {
                                availableMapper.confirmEntry(inProgress.entry, sampleClock())
                                current = inProgress.entry.display
                                motion = PointerMotion(retryStable = true, clock = receiptClock)
                                atEdge = true
                                crossing = null
                            }
                        }
                    }
                }
                return
            }
            crossing = null
            discard()
        }
        if (current != target.display) {
            motion = PointerMotion(retryStable = true, clock = receiptClock)
            current = target.display
        }
        atEdge = target.atEdge
        motion.offer(target.point, at, target.display) { x, y, monitor -> move(x, y, monitor, remaining) }
    }

    fun reset(discard: () -> Unit) {
        mapper?.reset()
        exit = null
        crossing = null
        if (enteredAt != null) {
            discard()
            motion = PointerMotion(retryStable = true, clock = receiptClock)
            enteredAt = null
            current?.let { overlapDisplayId = it.id }
            current = null
            atEdge = false
        }
    }

    fun observeReceipt(appliedAt: Long?) = motion.observeReceipt(appliedAt)

    fun clickPosition(now: Long = sampleClock()): Pair<Int, Int>? =
        motion.clickPosition(now).takeIf {
            aim == PointerAim.QUEUED && crossing == null && exit == null && remainingMillis(now, lastAt) > 0
        }

    fun atCurrentAim(send: (Int, Int, Int, Long) -> Boolean): Boolean {
        val display = current ?: return false
        val now = sampleClock()
        val (x, y) = clickPosition(now) ?: return false
        return send(x, y, display.id, remainingMillis(now, lastAt))
    }

    private fun remainingMillis(now: Long, at: Long?): Long {
        val age = now - (at ?: return 0)
        return if (age in 0 until FRESH_AIM_NS) (FRESH_AIM_NS - age) / 1_000_000 else 0
    }

    private class Crossing(val exit: RotationAim, val entry: RotationAim, var queued: Boolean = false)

    private companion object {
        const val FRESH_AIM_NS = 100_000_000L
        const val REENTRY_NS = 40_000_000L
    }
}
