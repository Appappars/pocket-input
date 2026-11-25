package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class PointerGeometry(
    val sessionId: Long,
    val displays: List<PointerDisplay>,
    val calibrationAccepted: Long = 0,
    val feedback: PointerFeedback? = null,
    val liveFeedback: Boolean = false,
    val appliedAtNanos: Long? = null,
    val spatialPointer: Boolean = false,
    val opticalReference: Boolean = false,
    val opticalControl: Boolean = false,
    val multiDisplay: Boolean = false,
    val aimPractice: Boolean = false,
    val profile: PointerCalibrationProfile? = null,
)

internal data class PointerCalibrationProfile(val scope: String, val layout: String)

internal enum class PointerFeedback { NEEDS_CALIBRATION, CALIBRATING, READY, MOVEMENT_APPLIED, OPTICAL_EXPIRED }

internal enum class CenterCheck { ACCEPT, WARN, RETRY }

internal const val CENTER_ACCEPT_PX = 5.0
internal const val CENTER_WARN_PX = 40.0

internal fun centerCheck(error: Double) = when (error) {
    in 0.0..CENTER_ACCEPT_PX -> CenterCheck.ACCEPT
    in CENTER_ACCEPT_PX..CENTER_WARN_PX -> CenterCheck.WARN
    else -> CenterCheck.RETRY
}

internal data class PointerCenterTarget(val offset: PointerPoint?, val check: CenterCheck?)

internal data class PointerDisplay(
    val width: Int,
    val height: Int,
    val id: Int,
    val primary: Boolean,
    val left: Int? = null,
    val top: Int? = null,
)

internal data class PointerAnchor(val x: Int, val y: Int, val display: Int, val flags: Int, val revision: Long = 0) {
    val point: PointerPoint get() = PointerPoint(x.toDouble(), y.toDouble())
}

internal data class PointerPoint(val x: Double, val y: Double) {
    operator fun plus(other: PointerPoint) = PointerPoint(x + other.x, y + other.y)
    operator fun minus(other: PointerPoint) = PointerPoint(x - other.x, y - other.y)
    fun distanceTo(other: PointerPoint) = hypot(x - other.x, y - other.y)
}

internal data class PointerRay(val x: Double, val y: Double, val z: Double) {
    operator fun plus(other: PointerRay) = PointerRay(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: PointerRay) = PointerRay(x - other.x, y - other.y, z - other.z)
    operator fun times(scale: Double) = PointerRay(x * scale, y * scale, z * scale)
    fun dot(other: PointerRay): Double = x * other.x + y * other.y + z * other.z
    fun cross(other: PointerRay) = PointerRay(y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x)
    fun length(): Double = sqrt(dot(this))
    fun unit(): PointerRay? {
        val length = length()
        return if (length.isFinite() && length > 1e-9) this * (1 / length) else null
    }

    fun yawHundredths(): Int = (atan2(x, y) * 18_000 / PI).roundToInt()
    fun pitchHundredths(): Int = (atan2(z, hypot(x, y)) * 18_000 / PI).roundToInt()
}

private val minCornerDot = cos(PI / 90)

internal fun cornersTooClose(first: PointerRay, second: PointerRay): Boolean = first.dot(second) > minCornerDot

internal data class PointerCalibrationSnapshot(
    val corners: List<PointerRay>,
    val targets: List<PointerPoint>,
    val shift: PointerPoint = PointerPoint(0.0, 0.0),
)

internal class PointerCalibration private constructor(
    private val plane: RayPlane,
    private val coefficients: DoubleArray,
    val snapshot: PointerCalibrationSnapshot,
) {
    private val shift get() = snapshot.shift

    fun project(ray: PointerRay): PointerPoint? {
        val (x, y) = plane.flatten(ray) ?: return null
        val denominator = coefficients[6] * x + coefficients[7] * y + 1
        if (denominator <= 0.05) return null
        val screenX = (coefficients[0] * x + coefficients[1] * y + coefficients[2]) / denominator
        val screenY = (coefficients[3] * x + coefficients[4] * y + coefficients[5]) / denominator
        return PointerPoint(screenX, screenY) + shift
    }

    fun directionTo(anchor: PointerPoint): PointerRay? {
        val (u, v) = anchor - shift
        val a = coefficients[0] - u * coefficients[6]
        val b = coefficients[1] - u * coefficients[7]
        val c = coefficients[3] - v * coefficients[6]
        val d = coefficients[4] - v * coefficients[7]
        val det = a * d - b * c
        if (!det.isFinite() || abs(det) < 1e-8) return null
        val dx = u - coefficients[2]
        val dy = v - coefficients[5]
        val ray = plane.direction((dx * d - b * dy) / det, (a * dy - dx * c) / det) ?: return null
        return ray.takeIf { project(it)?.distanceTo(anchor)?.let { error -> error < 0.01 } == true }
    }

    fun correction(ray: PointerRay, anchor: PointerPoint): PointerPoint? {
        val delta = anchor - (project(ray) ?: return null)
        return delta.takeIf { hypot(it.x, it.y) <= 600.0 }
    }

    fun translated(delta: PointerPoint) = PointerCalibration(plane, coefficients, snapshot.copy(shift = shift + delta))

    companion object {
        fun restore(snapshot: PointerCalibrationSnapshot, display: PointerDisplay): PointerCalibration? {
            if (snapshot.corners.size != 4 || snapshot.targets.size != 4) return null
            if (snapshot.targets.any { it.x !in 0.0..<display.width.toDouble() || it.y !in 0.0..<display.height.toDouble() }) {
                return null
            }
            val limit = maxOf(display.width, display.height) * 8.0
            if (snapshot.shift.x !in -limit..limit || snapshot.shift.y !in -limit..limit) return null
            return fit(snapshot.corners, snapshot.targets)?.translated(snapshot.shift)
        }

        fun fit(rays: List<PointerRay>, targets: List<PointerPoint>): PointerCalibration? {
            require(rays.size == 4 && targets.size == 4)
            val directions = rays.map { it.unit() ?: return null }
            for (index in directions.indices) {
                if ((0 until index).any { cornersTooClose(directions[index], directions[it]) }) return null
            }
            // Center the projection plane on the screen so its scale stays stable in any IMU frame.
            val forward = directions.reduce(PointerRay::plus).unit() ?: return null
            val across = directions[1] + directions[2] - directions[0] - directions[3]
            val right = (across - forward * forward.dot(across)).unit() ?: return null
            val plane = RayPlane(forward, right, forward.cross(right))
            val source = directions.map { plane.flatten(it) ?: return null }
            val turns = source.indices.map { index ->
                val first = source[(index + 1) % 4] - source[index]
                val second = source[(index + 2) % 4] - source[(index + 1) % 4]
                first.x * second.y - first.y * second.x
            }
            if (!turns.all { it > 0.0 } && !turns.all { it < 0.0 }) return null

            val rows = Array(8) { DoubleArray(9) }
            source.zip(targets).forEachIndexed { index, (direction, target) ->
                val (x, y) = direction
                val (u, v) = target
                rows[2 * index] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                rows[2 * index + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            val coefficients = solvePointerEquations(rows) ?: return null
            val calibration = PointerCalibration(plane, coefficients, PointerCalibrationSnapshot(directions, targets.toList()))
            return calibration.takeIf {
                directions.zip(targets).all { (ray, target) -> (it.project(ray)?.distanceTo(target) ?: 1.0) < 0.01 }
            }
        }

    }
}

internal fun solvePointerEquations(rows: Array<DoubleArray>): DoubleArray? {
    for (column in rows.indices) {
        val pivot = (column until rows.size).maxBy { abs(rows[it][column]) }
        if (abs(rows[pivot][column]) < 1e-6) return null
        val old = rows[column]
        rows[column] = rows[pivot]
        rows[pivot] = old
        for (index in column + 1 until rows.size) {
            val factor = rows[index][column] / rows[column][column]
            for (entry in column..rows.size) rows[index][entry] -= factor * rows[column][entry]
        }
    }
    val result = DoubleArray(rows.size)
    for (index in rows.indices.reversed()) {
        var rightSide = rows[index].last()
        for (column in index + 1 until rows.size) rightSide -= rows[index][column] * result[column]
        result[index] = rightSide / rows[index][index]
    }
    return result.takeIf { it.all(Double::isFinite) }
}

private class RayPlane(private val forward: PointerRay, private val right: PointerRay, private val up: PointerRay) {
    fun direction(x: Double, y: Double) = (forward + right * x + up * y).unit()

    fun flatten(ray: PointerRay): PointerPoint? {
        val depth = forward.dot(ray)
        if (depth <= 0.05) return null
        return PointerPoint(right.dot(ray) / depth, up.dot(ray) / depth)
    }
}

internal class PointerFilter {
    private var time = 0L
    private var previous: PointerRay? = null
    private var filtered = PointerRay(0.0, 0.0, 0.0)
    private var speed = 0.0

    fun update(ray: PointerRay, atNanos: Long): PointerRay {
        val raw = previous
        val seconds = (atNanos - time) / 1_000_000_000.0
        if (raw == null || seconds > 0.1) {
            previous = ray
            filtered = ray
            time = atNanos
            speed = 0.0
            return ray
        }
        if (seconds <= 0.0) return filtered
        val angularSpeed = (ray - raw).length() * 180 / (PI * seconds)
        speed += alpha(1.0, seconds) * (angularSpeed - speed)
        val source = if (angularSpeed < 0.5) raw else ray
        filtered += (source - filtered) * alpha(4.0 + 0.02 * speed, seconds)
        previous = source
        time = atNanos
        return filtered
    }

    private fun alpha(cutoff: Double, seconds: Double): Double = 1 / (1 + 1 / (2 * PI * cutoff * seconds))
}
