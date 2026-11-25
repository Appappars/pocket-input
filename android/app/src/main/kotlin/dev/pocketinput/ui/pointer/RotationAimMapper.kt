package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.acos

internal data class RotationAimDisplay(
    val display: PointerDisplay,
    val calibration: PointerCalibration,
    val needsReliableHeading: Boolean = false,
)

internal data class RotationAim(
    val display: PointerDisplay,
    val point: PointerPoint,
    val atEdge: Boolean,
    val transition: Boolean = false,
)

internal class RotationAimMapper(displays: List<RotationAimDisplay>, smooth: Boolean) {
    private val screens = displays.filter { it.display.width > 0 && it.display.height > 0 }.map(::Screen)
    private val filter = if (smooth) DirectionFilter() else null
    private val stationary = PointerStationaryAim()
    private var lastAim: RotationAim? = null
    private var prepared: Crossing? = null
    private var glide: CrossingGlide? = null
    private var heldX = false
    private var heldY = false

    fun target(ray: PointerRay, atNanos: Long, angularSpeed: Double? = null, preferredDisplayId: Int? = null): RotationAim? {
        val raw = ray.unit()
        if (raw == null) {
            reset()
            return null
        }
        val direction = stationary.direction(raw, atNanos, angularSpeed, prepared == null && glide == null)
        if (direction == null) {
            filter?.hold(atNanos)
            return lastAim?.copy(transition = false)
        }
        val candidates = screens.mapNotNull { it.project(direction) }
        val current = candidates.firstOrNull { it.screen.display.id == lastAim?.display?.id }
        if (candidates.isEmpty() || current == null && lastAim != null) {
            reset()
            return null
        }

        val crossing = current?.let { findCrossing(it, candidates, direction) }
        val outgoing = prepared
        if (crossing != null && outgoing?.matches(crossing) == true) {
            val destination = crossing.target.screen
            prepared = null
            heldX = false
            heldY = false
            val entry = destination.clamp(crossing.edge.opposite.place(outgoing.entryAlong, destination.display))
            glide = CrossingGlide(entry, atNanos)
            destination.rayAt(entry)?.let { filter?.reanchor(it) }
            return RotationAim(destination.display, entry, atEdge = true, transition = true).also { lastAim = it }
        }
        prepared = null

        val selected = current ?: chooseInitial(candidates, direction, preferredDisplayId)
        val screen = selected.screen
        val point = project(selected, direction, atNanos)
        val clamped = screen.clamp(point)
        val visible = continueCrossing(screen.display, clamped, atNanos)
        val edge = crossing?.edge
        if (edge != null && edge.overflow(visible, screen.display) >= -EDGE_EPSILON) {
            crossing.entryFrom(visible)?.let { entryAlong ->
                prepared = Crossing(crossing.target.screen.display.id, edge, entryAlong)
            }
        }
        return RotationAim(screen.display, visible, screen.outside(point), prepared != null).also { lastAim = it }
    }

    private fun project(selected: Candidate, direction: PointerRay, atNanos: Long): PointerPoint {
        val screen = selected.screen
        val overX = screen.outsideX(selected.point.x)
        val overY = screen.outsideY(selected.point.y)
        val sameDisplay = lastAim?.display?.id == screen.display.id
        val releasedX = sameDisplay && heldX && !overX
        val releasedY = sameDisplay && heldY && !overY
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
        return constrained
    }

    private fun continueCrossing(display: PointerDisplay, target: PointerPoint, atNanos: Long): PointerPoint {
        val previous = glide ?: return target
        val distance = previous.point.distanceTo(target)
        val seconds = (atNanos - previous.timestamp).coerceAtLeast(0) / 1e9
        val step = maxOf(display.width, display.height) * CATCH_UP_PER_SECOND * seconds
        if (distance <= step) {
            glide = null
            return target
        }
        val fraction = step / distance
        val next = PointerPoint(
            previous.point.x + (target.x - previous.point.x) * fraction,
            previous.point.y + (target.y - previous.point.y) * fraction,
        )
        glide = CrossingGlide(next, atNanos)
        return next
    }

    fun reset() {
        lastAim = null
        prepared = null
        glide = null
        heldX = false
        heldY = false
        filter?.reset()
        stationary.reset()
    }

    fun confirmEntry(entry: RotationAim, atNanos: Long) {
        if (!entry.transition || lastAim?.display != entry.display) return
        val screen = screens.firstOrNull { it.display == entry.display } ?: return
        glide = CrossingGlide(entry.point, atNanos)
        screen.rayAt(entry.point)?.let { filter?.reanchor(it) }
        lastAim = entry
    }

    private fun chooseInitial(candidates: List<Candidate>, ray: PointerRay, preferredDisplayId: Int?): Candidate {
        val inside = candidates.filterNot { it.screen.outside(it.point) }
        inside.firstOrNull { it.screen.display.id == preferredDisplayId }?.let { return it }
        val eligible = inside.ifEmpty { candidates }
        if (eligible.size == 1) return eligible.single()

        return eligible.maxBy { candidate ->
            val distance = candidate.screen.distanceToEdge(ray, candidate.point)
            if (inside.isEmpty()) -distance else distance
        }
    }

    private fun findCrossing(current: Candidate, candidates: List<Candidate>, ray: PointerRay): CrossingCandidate? {
        val from = current.screen
        val departures = PointerEdge.entries.filter { it.overflow(current.point, from.display) > EDGE_EPSILON }
        if (departures.isEmpty()) return null
        val arrivals = candidates.filter { it.screen != from && !it.screen.outside(it.point) }
        return departures
            .sortedByDescending { it.overflow(current.point, from.display) / from.sizeAcross(it) }
            .firstNotNullOfOrNull { edge ->
                arrivals.mapNotNull { target ->
                    val targetBounds = target.screen.desktopBounds
                    val sourceBounds = from.desktopBounds
                    if (sourceBounds != null && targetBounds != null) {
                        val seam = sourceBounds.seamTo(targetBounds, edge) ?: return@mapNotNull null
                        if (seam.destinationCoordinate(edge.coordinateAlong(current.point)) == null) return@mapNotNull null
                        CrossingCandidate(target, edge, seam)
                    } else {
                        val targetCenter = target.screen.centerRay?.let(from::projectPoint) ?: return@mapNotNull null
                        if (edge.overflow(targetCenter, from.display) <= EDGE_EPSILON) return@mapNotNull null
                        CrossingCandidate(target, edge, null)
                    }
                }.minWithOrNull(compareBy({ it.seam?.gap ?: 0.0 }, { -it.target.screen.distanceToEdge(ray, it.target.point) }))
            }
    }

    private data class Crossing(val targetId: Int, val edge: PointerEdge, val entryAlong: Double) {
        fun matches(next: CrossingCandidate) = targetId == next.target.screen.display.id && edge == next.edge
    }

    private data class CrossingCandidate(val target: Candidate, val edge: PointerEdge, val seam: DesktopPointerSeam?) {
        fun entryFrom(point: PointerPoint): Double? {
            if (seam != null) return seam.destinationCoordinate(edge.coordinateAlong(point))
            return edge.coordinateAlong(target.point)
        }
    }

    private data class CrossingGlide(val point: PointerPoint, val timestamp: Long)

    private class Candidate(val screen: Screen, val point: PointerPoint)

    private class Screen(aim: RotationAimDisplay) {
        val display = aim.display
        private val calibration = aim.calibration
        private val maxX = display.width - 1.0
        private val maxY = display.height - 1.0
        val centerRay = calibration.directionTo(PointerPoint(maxX / 2, maxY / 2))
        val desktopBounds = display.left?.let { x ->
            display.top?.let { y -> DesktopPointerBounds(x.toDouble(), y.toDouble(), display) }
        }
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

        fun sizeAcross(edge: PointerEdge) = if (edge.horizontal) display.width else display.height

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
        const val CATCH_UP_PER_SECOND = 3.0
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

    fun hold(timestamp: Long) {
        atNanos = timestamp
        previous = previous?.let { filtered }
        derivative = PointerRay(0.0, 0.0, 0.0)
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
