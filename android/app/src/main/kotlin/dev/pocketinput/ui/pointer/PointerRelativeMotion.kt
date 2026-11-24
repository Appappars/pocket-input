package dev.pocketinput.ui.pointer

import android.os.SystemClock
import dev.pocketinput.data.SettingsState
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

internal class PointerRelativeMotion(
    sensitivity: Float,
    private val sampleClock: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    private val gain = COUNTS_PER_RADIAN * SettingsState.clampSensitivity(sensitivity)
    private val stationary = PointerStationaryAim()
    private var after = sampleClock()
    private var lastAt: Long? = null
    private var lastRaw: PointerRay? = null
    private var lastDirection: PointerRay? = null
    private var fractionX = 0.0
    private var fractionY = 0.0

    fun reset() {
        after = sampleClock()
        lastAt = null
        clearTracking()
    }

    fun offer(sample: PointerSample, send: (dx: Int, dy: Int, validForMs: Long) -> Boolean): Boolean {
        val at = sample.atNanos
        val previousAt = lastAt
        if (at < after || previousAt != null && at <= previousAt) return false
        if (remainingMillis(at) == 0L) {
            clearTracking()
            return false
        }
        lastAt = at
        val raw = sample.ray.unit()
        if (raw == null) {
            clearTracking()
            return false
        }
        if (previousAt != null) {
            val elapsed = at - previousAt
            val maxTravel = minOf(MAX_STEP, SENSOR_TOLERANCE + MAX_TURN_RATE * elapsed / 1e9)
            if (elapsed >= FRESH_NS || lastRaw?.let { (raw - it).length() > maxTravel } == true) {
                clearTracking()
            }
        }
        lastRaw = raw
        val speed = sample.angularSpeed?.takeIf { it.isFinite() && it >= 0.0 }
        val direction = stationary.direction(raw, at, speed, canHold = true)
        if (direction == null) {
            clearFraction()
            return false
        }
        val previous = lastDirection
        lastDirection = direction
        if (previous == null || speed != null && speed < GYRO_QUIET) {
            clearFraction()
            return false
        }

        val previousHorizontal = hypot(previous.x, previous.y)
        val horizontal = hypot(direction.x, direction.y)
        // Near vertical pointing, a tiny ray change can otherwise look like a large turn in yaw.
        val yawWeight = ((minOf(previousHorizontal, horizontal) - 0.10) / 0.25).coerceIn(0.0, 1.0)
        val yaw = atan2(previous.y * direction.x - previous.x * direction.y, previous.x * direction.x + previous.y * direction.y)
        val pitch = atan2(direction.z, horizontal) - atan2(previous.z, previousHorizontal)
        fractionX += yaw * yawWeight * gain
        fractionY -= pitch * gain

        val dx = fractionX.toInt()
        val dy = fractionY.toInt()
        if (dx == 0 && dy == 0) return false
        // Discard an unsent turn so cursor movement never catches up after the queue recovers.
        val validForMs = remainingMillis(at)
        if (validForMs == 0L || !send(dx, dy, validForMs)) {
            clearFraction()
            return false
        }
        fractionX -= dx
        fractionY -= dy
        return true
    }

    private fun remainingMillis(at: Long): Long {
        val age = sampleClock() - at
        return if (age in 0 until FRESH_NS) (FRESH_NS - age) / 1_000_000 else 0
    }

    private fun clearTracking() {
        stationary.reset()
        lastRaw = null
        lastDirection = null
        clearFraction()
    }

    private fun clearFraction() {
        fractionX = 0.0
        fractionY = 0.0
    }

    private companion object {
        const val COUNTS_PER_RADIAN = 1000.0
        const val FRESH_NS = 100_000_000L
        const val MAX_TURN_RATE = 12.0
        const val MAX_STEP = 0.35
        const val SENSOR_TOLERANCE = 0.025
        const val GYRO_QUIET = 0.10 * PI / 180
    }
}
