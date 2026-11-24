package dev.pocketinput.ui.pointer.optical

import dev.pocketinput.ui.pointer.PointerDisplay
import dev.pocketinput.ui.pointer.PointerPoint
import dev.pocketinput.ui.pointer.PointerRay
import dev.pocketinput.ui.pointer.solvePointerEquations
import dev.pocketinput.ui.pointer.spatial.spatialMarkerSide
import kotlin.math.abs
import kotlin.math.sqrt

internal data class OpticalPhonePosition(val right: Double, val down: Double, val distance: Double)

internal data class OpticalScreenReading(
    val outline: List<OpticalPoint>?,
    val phone: OpticalPhonePosition?,
    val aim: PointerPoint? = null,
    val preciseAim: Boolean = false,
)

internal fun readOpticalScreen(observation: OpticalObservation, display: PointerDisplay): OpticalScreenReading? {
    if (observation.points.size != 4 || observation.width <= 0 || observation.height <= 0) return null
    val positions = opticalFinderPositions(display) ?: return null
    val h = fitObservation(positions, observation) ?: return null
    val halfHeight = display.height / (2.0 * display.width)
    val corners = listOf(
        OpticalPoint(-0.5, -halfHeight), OpticalPoint(0.5, -halfHeight),
        OpticalPoint(0.5, halfHeight), OpticalPoint(-0.5, halfHeight),
    )
    val bufferOutline = corners.map { (x, y) ->
        val depth = h[6] * x + h[7] * y + 1
        if (depth <= 0.01) return null
        OpticalPoint(
            observation.width * (h[0] * x + h[1] * y + h[2]) / depth,
            observation.height * (h[3] * x + h[4] * y + h[5]) / depth,
        )
    }
    val outline = observation.previewTransform?.let { transform ->
        bufferOutline.map(transform::map).takeIf { points -> points.all { it.x in -16.0..16.0 && it.y in -16.0..16.0 } }
    }
    val transform = observation.previewTransform
    val aim = transform?.let { reticleTarget(h, observation, display, it) }?.takeIf {
        it.x in 0.0..(display.width - 1.0) && it.y in 0.0..(display.height - 1.0)
    }
    val variants by lazy { alignmentVariants(positions, observation) }
    val phone = estimatePhonePosition(h, observation)?.takeIf { pose ->
        observation.intrinsics != null || variants.all { variant ->
            val shifted = variant?.let { estimatePhonePosition(it, observation) }
            shifted != null && abs(shifted.right - pose.right) <= 0.12 && abs(shifted.down - pose.down) <= 0.12 &&
                abs(shifted.distance - pose.distance) <= pose.distance * 0.20
        }
    }
    val precise = aim != null && variants.all { variant ->
        val shifted = variant?.let { reticleTarget(it, observation, display, transform) }
        shifted != null && shifted.distanceTo(aim) <= minOf(display.width, display.height) * 0.025
    }
    return OpticalScreenReading(outline, phone, aim, precise)
}

private fun reticleTarget(
    h: DoubleArray,
    observation: OpticalObservation,
    display: PointerDisplay,
    transform: OpticalPreviewTransform,
): PointerPoint? {
    val det = transform.xx * transform.yy - transform.xy * transform.yx
    if (!det.isFinite() || abs(det) < 1e-12) return null
    val px = 0.5 - transform.offsetX
    val py = 0.5 - transform.offsetY
    val u = (transform.yy * px - transform.xy * py) / (det * observation.width)
    val v = (transform.xx * py - transform.yx * px) / (det * observation.height)
    if (u !in 0.0..1.0 || v !in 0.0..1.0) return null
    val a = h[0] - u * h[6]
    val b = h[1] - u * h[7]
    val c = h[3] - v * h[6]
    val d = h[4] - v * h[7]
    val determinant = a * d - b * c
    if (!determinant.isFinite() || abs(determinant) < 1e-6) return null
    val right = u - h[2]
    val down = v - h[5]
    val x = display.width / 2.0 + display.width * (right * d - b * down) / determinant
    val y = display.height / 2.0 + display.width * (a * down - right * c) / determinant
    return PointerPoint(x, y)
}

private fun fitObservation(positions: List<OpticalPoint>, observation: OpticalObservation): DoubleArray? {
    val rows = Array(8) { DoubleArray(9) }
    for (i in positions.indices) {
        val (x, y) = positions[i]
        val captured = observation.points[i]
        val u = captured.x / observation.width
        val v = captured.y / observation.height
        rows[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -x * u, -y * u, u)
        rows[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -x * v, -y * v, v)
    }
    return solvePointerEquations(rows)
}

private val alignmentOffsets = listOf(
    OpticalPoint(-0.8, 0.0), OpticalPoint(0.8, 0.0), OpticalPoint(0.0, -0.8), OpticalPoint(0.0, 0.8),
)

private fun alignmentVariants(positions: List<OpticalPoint>, observation: OpticalObservation): List<DoubleArray?> {
    val alignment = observation.points.last()
    // The smaller alignment target can shift by one pixel between otherwise identical detections.
    return alignmentOffsets.map { offset ->
        val shifted = OpticalPoint(alignment.x + offset.x, alignment.y + offset.y)
        fitObservation(positions, observation.copy(points = observation.points.take(3) + shifted))
    }
}

internal fun opticalFinderPositions(display: PointerDisplay): List<OpticalPoint>? {
    val side = spatialMarkerSide(display)
    val scale = side / 33
    if (side < 80 || scale == 0) return null
    val left = (display.width - side) / 2 + (side - scale * 33) / 2
    val top = (display.height - side) / 2 + (side - scale * 33) / 2
    // ZXing returns bottom-left, top-left, top-right and the version-2 alignment center.
    return listOf(3.5 to 21.5, 3.5 to 3.5, 21.5 to 3.5, 18.5 to 18.5).map { (x, y) ->
        OpticalPoint(
            (left + (x + 4) * scale - display.width / 2.0) / display.width,
            (top + (y + 4) * scale - display.height / 2.0) / display.width,
        )
    }
}

private fun estimatePhonePosition(h: DoubleArray, observation: OpticalObservation): OpticalPhonePosition? {
    val width = observation.width.toDouble()
    val height = observation.height.toDouble()
    val columns = listOf(
        PointerRay(h[0] * width, h[3] * height, h[6]),
        PointerRay(h[1] * width, h[4] * height, h[7]),
        PointerRay(h[2] * width, h[5] * height, 1.0),
    )
    val intrinsics = observation.intrinsics ?: inferFocalLength(columns, width, height) ?: return null
    if (!intrinsics.fx.isFinite() || intrinsics.fx <= 0 || !intrinsics.fy.isFinite() || intrinsics.fy <= 0) return null
    val (horizontal, vertical, origin) = columns.map {
        PointerRay((it.x - intrinsics.cx * it.z) / intrinsics.fx, (it.y - intrinsics.cy * it.z) / intrinsics.fy, it.z)
    }
    val scale = (horizontal.length() + vertical.length()) / 2.0
    val axisX = horizontal.unit() ?: return null
    val axisY = (vertical - axisX * vertical.dot(axisX)).unit() ?: return null
    val axisZ = axisX.cross(axisY)
    val verticalUnit = vertical.unit() ?: return null
    if (abs(axisX.dot(verticalUnit)) > 0.2 || horizontal.length() / vertical.length() !in 0.75..1.33) return null
    val translation = origin * (1 / scale)
    val position = OpticalPhonePosition(-axisX.dot(translation), -axisY.dot(translation), axisZ.dot(translation))
    return position.takeIf { it.right in -15.0..15.0 && it.down in -15.0..15.0 && it.distance in 0.01..15.0 }
}

private fun inferFocalLength(columns: List<PointerRay>, width: Double, height: Double): OpticalIntrinsics? {
    val (x, y) = columns
    val cx = width / 2
    val cy = height / 2
    val product = x.z * y.z
    if (abs(product) < 1e-3) return null
    // The monitor's two axes are perpendicular, which constrains a square-pixel camera's focal length.
    val focalSquared = -((x.x - cx * x.z) * (y.x - cx * y.z) +
        (x.y - cy * x.z) * (y.y - cy * y.z)) / product
    val focal = sqrt(focalSquared)
    val longest = maxOf(width, height)
    if (focal !in (longest * 0.25)..(longest * 3.0)) return null
    return OpticalIntrinsics(focal, focal, cx, cy, estimated = true)
}
