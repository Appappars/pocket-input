package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.sqrt

internal class PointerStationaryAim {
    private var previous: PointerRay? = null
    private var timestamp = 0L
    private var quietSince = 0L
    private var quietAnchor: PointerRay? = null
    private var heldRay: PointerRay? = null
    private var lastDirection: PointerRay? = null
    private var alignment: SensorAlignment? = null
    private var travel = 0.0
    private var physicalHold = false
    private val slowTurn = SlowGyroTurn()

    fun reset() {
        previous = null
        quietAnchor = null
        heldRay = null
        lastDirection = null
        alignment = null
        travel = 0.0
        physicalHold = false
        slowTurn.reset()
    }

    fun direction(raw: PointerRay, atNanos: Long, angularSpeed: Double?, canHold: Boolean): PointerRay? {
        val elapsed = atNanos - timestamp
        if (previous != null && elapsed > 100_000_000L) reset()
        val prior = previous
        previous = raw
        timestamp = atNanos
        val speed = angularSpeed?.takeIf { it.isFinite() && it >= 0.0 }
        var direction = alignment?.apply(raw) ?: raw
        heldRay?.let { held ->
            val resume = if (speed == null) {
                slowTurn.reset()
                (direction - held).length() >= ORIENTATION_RELEASE
            } else {
                travel = (travel + (speed - GYRO_REST) * (elapsed.coerceAtLeast(0) / 1e9)).coerceAtLeast(0.0)
                val coherentTurn = slowTurn.update(prior ?: raw, raw, atNanos, elapsed, speed)
                speed >= GYRO_RESUME || travel >= GYRO_TRAVEL || coherentTurn
            }
            if (canHold && !resume) return null
            if (physicalHold && speed != null && prior != null) {
                val start = slowTurn.origin ?: prior
                val drifted = alignment?.apply(start) ?: start
                // Rebase only the stationary sensor drift and keep the first real turn delta.
                SensorAlignment.between(drifted, held)?.let { correction ->
                    alignment = alignment?.let(correction::compose) ?: correction
                    direction = alignment?.apply(raw) ?: raw
                }
            }
            startQuietWindow(direction, atNanos)
            heldRay = null
            travel = 0.0
            slowTurn.reset()
        }

        val anchor = quietAnchor
        val still = speed?.let { it <= GYRO_REST }
            ?: (anchor != null && (direction - anchor).length() <= ORIENTATION_REST)
        val settleTime = if (speed == null) ORIENTATION_SETTLE_NS else GYRO_SETTLE_NS
        if (!canHold || anchor == null || !still) {
            startQuietWindow(direction, atNanos)
        } else if (atNanos - quietSince >= settleTime) {
            heldRay = lastDirection ?: direction
            physicalHold = speed != null
            return null
        }
        lastDirection = direction
        return direction
    }

    private fun startQuietWindow(direction: PointerRay, atNanos: Long) {
        quietAnchor = direction
        quietSince = atNanos
    }

    private companion object {
        const val GYRO_SETTLE_NS = 160_000_000L
        const val ORIENTATION_SETTLE_NS = 400_000_000L
        const val GYRO_REST = 0.22 * PI / 180
        const val GYRO_RESUME = 0.65 * PI / 180
        const val GYRO_TRAVEL = 0.12 * PI / 180
        const val ORIENTATION_REST = 0.13 * PI / 180
        const val ORIENTATION_RELEASE = 0.18 * PI / 180
    }
}

private class SlowGyroTurn {
    var origin: PointerRay? = null
        private set
    private var midpoint: PointerRay? = null
    private var since = 0L
    private var arc = 0.0

    fun reset() {
        origin = null
        midpoint = null
        arc = 0.0
    }

    fun update(previous: PointerRay, raw: PointerRay, atNanos: Long, elapsed: Long, speed: Double): Boolean {
        if (speed < MIN_GYRO_SPEED) {
            reset()
            return false
        }
        val start = origin ?: previous.also {
            origin = it
            since = atNanos
        }
        arc += speed * elapsed.coerceAtLeast(0) / 1e9
        val duration = atNanos - since
        if (duration < COHERENT_TURN_NS / 2) return false
        val middle = midpoint ?: raw.also { midpoint = it }
        if (duration < COHERENT_TURN_NS) return false
        val early = (middle - start).unit() ?: return false
        val late = (raw - middle).unit() ?: return false
        val net = (raw - start).length()
        return early.dot(late) >= 0.5 && net >= MIN_ORIENTATION_TRAVEL && net in (arc * 0.55)..(arc * 1.65)
    }

    private companion object {
        const val MIN_GYRO_SPEED = 0.10 * PI / 180
        const val MIN_ORIENTATION_TRAVEL = 0.11 * PI / 180
        const val COHERENT_TURN_NS = 650_000_000L
    }
}

private class SensorAlignment(private val vector: PointerRay, private val scalar: Double) {
    fun apply(ray: PointerRay): PointerRay {
        val twice = vector.cross(ray) * 2.0
        return ray + twice * scalar + vector.cross(twice)
    }

    fun compose(prior: SensorAlignment) = SensorAlignment(
        vector * prior.scalar + prior.vector * scalar + vector.cross(prior.vector),
        scalar * prior.scalar - vector.dot(prior.vector),
    )

    companion object {
        fun between(from: PointerRay, to: PointerRay): SensorAlignment? {
            val cosine = from.dot(to).coerceIn(-1.0, 1.0)
            if (cosine < 0.98) return null
            val twiceScalar = sqrt(2 * (1 + cosine))
            return SensorAlignment(from.cross(to) * (1.0 / twiceScalar), twiceScalar / 2)
        }
    }
}
