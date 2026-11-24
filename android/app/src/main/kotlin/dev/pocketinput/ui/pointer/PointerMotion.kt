package dev.pocketinput.ui.pointer

import android.os.SystemClock
import kotlin.math.roundToInt

internal enum class PointerAim { WAITING, OUTSIDE, REJECTED, QUEUED }

internal class PointerMotion {
    private var target: Pair<Int, Int>? = null
    private var sent: Pair<Int, Int>? = null
    private var lastSample = 0L
    private var lastSent = 0L
    var aim = PointerAim.WAITING
        private set

    fun offer(point: PointerPoint?, now: Long, display: PointerDisplay, move: (Int, Int, Int) -> Boolean) {
        if (point == null || point.x !in 0.0..(display.width - 1.0) || point.y !in 0.0..(display.height - 1.0)) {
            target = null
            sent = null
            aim = PointerAim.OUTSIDE
            return
        }
        val position = point.x.roundToInt() to point.y.roundToInt()
        target = position
        lastSample = now
        if (position != sent && now - lastSent >= 8_333_333) {
            if (move(position.first, position.second, display.id)) {
                sent = position
                lastSent = now
                aim = PointerAim.QUEUED
            } else {
                aim = PointerAim.REJECTED
            }
        } else if (position == sent) {
            aim = PointerAim.QUEUED
        } else if (aim == PointerAim.OUTSIDE) {
            aim = PointerAim.WAITING
        }
    }

    fun clickPosition(now: Long = SystemClock.elapsedRealtimeNanos()): Pair<Int, Int>? =
        target.takeIf { now - lastSample in 0..100_000_000 }
}
