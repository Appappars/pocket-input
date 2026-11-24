package dev.pocketinput.ui.pointer

import kotlin.math.floor

internal enum class PointerEdge(val horizontal: Boolean) {
    LEFT(true), RIGHT(true), TOP(false), BOTTOM(false);

    val opposite get() = when (this) {
        LEFT -> RIGHT
        RIGHT -> LEFT
        TOP -> BOTTOM
        BOTTOM -> TOP
    }

    fun overflow(point: PointerPoint, display: PointerDisplay): Double = when (this) {
        LEFT -> -point.x
        RIGHT -> point.x - display.width + 1
        TOP -> -point.y
        BOTTOM -> point.y - display.height + 1
    }

    fun coordinateAlong(point: PointerPoint): Double = if (horizontal) point.y else point.x

    fun place(along: Double, display: PointerDisplay): PointerPoint = when (this) {
        LEFT -> PointerPoint(0.0, along)
        RIGHT -> PointerPoint(display.width - 1.0, along)
        TOP -> PointerPoint(along, 0.0)
        BOTTOM -> PointerPoint(along, display.height - 1.0)
    }
}

internal data class DesktopPointerBounds(val left: Double, val top: Double, val display: PointerDisplay) {
    private val right = left + display.width - 1
    private val bottom = top + display.height - 1

    fun seamTo(destination: DesktopPointerBounds, edge: PointerEdge): DesktopPointerSeam? {
        val gap = when (edge) {
            PointerEdge.LEFT -> left - destination.right
            PointerEdge.RIGHT -> destination.left - right
            PointerEdge.TOP -> top - destination.bottom
            PointerEdge.BOTTOM -> destination.top - bottom
        }
        if (gap <= 0) return null
        val start = if (edge.horizontal) top else left
        val end = if (edge.horizontal) bottom else right
        val otherStart = if (edge.horizontal) destination.top else destination.left
        val otherEnd = if (edge.horizontal) destination.bottom else destination.right
        val span = when {
            end < otherStart -> end..Double.POSITIVE_INFINITY
            otherEnd < start -> Double.NEGATIVE_INFINITY..start
            else -> maxOf(start, otherStart)..minOf(end, otherEnd)
        }
        val destinationPixel = when {
            end < otherStart -> 0.0
            otherEnd < start -> otherEnd - otherStart
            else -> null
        }
        return DesktopPointerSeam(start, otherStart, span, gap, destinationPixel)
    }
}

internal data class DesktopPointerSeam(
    private val sourceStart: Double,
    private val destinationStart: Double,
    private val span: ClosedFloatingPointRange<Double>,
    val gap: Double,
    private val destinationCorner: Double?,
) {
    fun destinationCoordinate(source: Double): Double? {
        val desktop = floor(sourceStart + source + 0.5)
        if (desktop !in span) return null
        return destinationCorner ?: desktop - destinationStart
    }
}
