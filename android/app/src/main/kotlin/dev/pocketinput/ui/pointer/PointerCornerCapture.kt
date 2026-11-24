package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal sealed interface PointerCornerCapture {
    data class Accepted(val model: PointerCalibration? = null) : PointerCornerCapture

    sealed interface Issue : PointerCornerCapture {
        data class Repeated(val corner: Int) : Issue
        data object NoHeight : Issue
        data object InvalidShape : Issue
    }
}

internal fun checkPointerCorner(
    previousRays: List<PointerRay>,
    previousPoints: List<PointerPoint>,
    ray: PointerRay,
    point: PointerPoint,
): PointerCornerCapture {
    val direction = ray.unit() ?: return PointerCornerCapture.Issue.InvalidShape
    val closest = previousRays.indices.maxByOrNull { direction.dot(previousRays[it]) }
    if (closest != null && cornersTooClose(direction, previousRays[closest])) {
        return PointerCornerCapture.Issue.Repeated(closest)
    }
    if (previousRays.size == 2) {
        val topEdgeNormal = previousRays[0].cross(previousRays[1]).unit()
        // A third direction on the upper edge cannot identify the screen's height.
        if (topEdgeNormal != null && abs(topEdgeNormal.dot(direction)) < sin(PI / 720)) {
            return PointerCornerCapture.Issue.NoHeight
        }
    }
    if (previousRays.size < 3) return PointerCornerCapture.Accepted()
    val model = PointerCalibration.fit(previousRays + direction, previousPoints + point)
        ?: return PointerCornerCapture.Issue.InvalidShape
    return PointerCornerCapture.Accepted(model)
}
