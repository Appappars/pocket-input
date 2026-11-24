package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.acos

internal data class RotationAimDisplay(val display: PointerDisplay, val calibration: PointerCalibration)

internal data class RotationAim(val display: PointerDisplay, val point: PointerPoint, val atEdge: Boolean)

internal class RotationAimMapper(displays: List<RotationAimDisplay>, smooth: Boolean) {
    private val screens = displays.filter { it.display.width > 0 && it.display.height > 0 }.map(::Screen)
    private val filter = if (smooth) DirectionFilter() else null
    private var selectedDisplay: Int? = null
    private var heldX = false
    private var heldY = false

    fun target(ray: PointerRay, atNanos: Long): RotationAim? {
        val direction = ray.unit()
        val candidates = direction?.let { raw -> screens.mapNotNull { it.project(raw) } }.orEmpty()
        if (direction == null || candidates.isEmpty()) {
            reset()
            return null
        }
        val selected = choose(candidates, direction)
        val screen = selected.screen
        val overX = screen.outsideX(selected.point.x)
        val overY = screen.outsideY(selected.point.y)
        val sameDisplay = selectedDisplay == screen.display.id
        val releasedX = sameDisplay && heldX && !overX
        val releasedY = sameDisplay && heldY && !overY
        selectedDisplay = screen.display.id
        heldX = overX
        heldY = overY
        val estimated = filter?.let {
            val input = if (overX || overY) screen.rayAt(screen.clamp(selected.point)) ?: direction else direction
            screen.projectPoint(it.update(input, atNanos))
        } ?: selected.point
        val constrained = PointerPoint(
            if (overX || releasedX) selected.point.x else estimated.x,
            if (overY || releasedY) selected.point.y else estimated.y,
        )
        if (filter != null && (releasedX || releasedY)) screen.rayAt(constrained)?.let(filter::reanchor)
        return RotationAim(screen.display, screen.clamp(constrained), screen.outside(constrained))
    }

    fun reset() {
        selectedDisplay = null
        heldX = false
        heldY = false
        filter?.reset()
    }

    private fun choose(candidates: List<Candidate>, ray: PointerRay): Candidate {
        val inside = candidates.filterNot { it.screen.outside(it.point) }
        val eligible = inside.ifEmpty { candidates }
        if (eligible.size == 1) return eligible.single()

        val scored = eligible.map { candidate ->
            val distance = candidate.screen.distanceToEdge(ray, candidate.point)
            candidate to if (inside.isEmpty()) -distance else distance
        }
        val best = scored.maxBy { it.second }
        val current = scored.firstOrNull { it.first.screen.display.id == selectedDisplay }
        return if (current != null && best.second - current.second <= SWITCH_MARGIN) current.first else best.first
    }

    private class Candidate(val screen: Screen, val point: PointerPoint)

    private class Screen(aim: RotationAimDisplay) {
        val display = aim.display
        private val calibration = aim.calibration
        private val maxX = display.width - 1.0
        private val maxY = display.height - 1.0
        private val border = run {
            val corners = listOf(
                PointerPoint(0.0, 0.0), PointerPoint(maxX, 0.0),
                PointerPoint(maxX, maxY), PointerPoint(0.0, maxY),
            ).map(calibration::directionTo)
            corners.indices.mapNotNull { i ->
                val first = corners[i] ?: return@mapNotNull null
                val second = corners[(i + 1) % corners.size] ?: return@mapNotNull null
                val normal = first.cross(second).unit() ?: return@mapNotNull null
                Edge(first, second, normal)
            }
        }

        fun projectPoint(ray: PointerRay) = calibration.project(ray)?.takeIf {
            it.x.isFinite() && it.y.isFinite()
        }

        fun project(ray: PointerRay) = projectPoint(ray)?.let { Candidate(this, it) }

        fun outsideX(x: Double) = x < -EDGE_EPSILON || x > maxX + EDGE_EPSILON
        fun outsideY(y: Double) = y < -EDGE_EPSILON || y > maxY + EDGE_EPSILON
        fun outside(point: PointerPoint) = outsideX(point.x) || outsideY(point.y)

        fun clamp(point: PointerPoint) = PointerPoint(point.x.coerceIn(0.0, maxX), point.y.coerceIn(0.0, maxY))

        fun rayAt(point: PointerPoint) = calibration.directionTo(point)

        fun distanceToEdge(ray: PointerRay, projection: PointerPoint): Double {
            val dot = border.maxOfOrNull { it.closestDot(ray) }
                ?: calibration.directionTo(clamp(projection))?.dot(ray) ?: 0.0
            return acos(dot.coerceIn(-1.0, 1.0))
        }
    }

    private class Edge(val first: PointerRay, val second: PointerRay, val normal: PointerRay) {
        fun closestDot(ray: PointerRay): Double {
            // The screen edge subtends a great-circle arc. Perpendicular projection may land past an endpoint.
            val along = (ray - normal * normal.dot(ray)).unit()
            return if (along != null && first.cross(along).dot(normal) >= 0 && along.cross(second).dot(normal) >= 0) {
                ray.dot(along)
            } else {
                maxOf(ray.dot(first), ray.dot(second))
            }
        }
    }

    private companion object {
        const val EDGE_EPSILON = 1e-6
        const val SWITCH_MARGIN = 0.35 * PI / 180
    }
}

private class DirectionFilter {
    private var atNanos = 0L
    private var previous: PointerRay? = null
    private var filtered = PointerRay(0.0, 0.0, 0.0)
    private var derivative = PointerRay(0.0, 0.0, 0.0)

    fun reset() {
        previous = null
    }

    fun reanchor(ray: PointerRay) {
        filtered = ray
    }

    fun update(ray: PointerRay, timestamp: Long): PointerRay {
        val raw = previous
        val seconds = (timestamp - atNanos) / 1_000_000_000.0
        if (raw == null || seconds > 0.1) {
            previous = ray
            filtered = ray
            derivative = PointerRay(0.0, 0.0, 0.0)
            atNanos = timestamp
            return ray
        }
        if (seconds <= 0.0) return filtered

        // Vector velocity is filtered before measuring its magnitude, so alternating noise does not increase gain.
        val velocity = (ray - raw) * (1 / seconds)
        derivative += (velocity - derivative) * alpha(DERIVATIVE_CUTOFF_HZ, seconds)
        val cutoff = MIN_CUTOFF_HZ + SPEED_GAIN * derivative.length()
        filtered = (filtered + (ray - filtered) * alpha(cutoff, seconds)).unit() ?: ray
        previous = ray
        atNanos = timestamp
        return filtered
    }

    private fun alpha(cutoff: Double, seconds: Double) = 1 / (1 + 1 / (2 * PI * cutoff * seconds))

    private companion object {
        const val MIN_CUTOFF_HZ = 1.6
        const val DERIVATIVE_CUTOFF_HZ = 4.0
        const val SPEED_GAIN = 4.0
    }
}
