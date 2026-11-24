package dev.pocketinput.ui.pointer

import dev.pocketinput.agent.AgentWire
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

internal data class PointerPracticeSample(val target: PointerPoint, val ray: PointerRay, val headingReady: Boolean)

internal data class PointerPracticeResult(
    val beforeError: Double,
    val afterError: Double,
    val calibration: PointerCalibration,
    val headingReady: Boolean,
)

internal fun evaluatePointerPractice(
    base: PointerCalibration,
    display: PointerDisplay,
    samples: List<PointerPracticeSample>,
): PointerPracticeResult? {
    if (samples.size != AgentWire.PRACTICE_TARGETS || display.width < 2 || display.height < 2) return null
    val screen = PracticeScreen(display.width.toDouble(), display.height.toDouble())
    val observations = samples.map { sample ->
        if (!screen.contains(sample.target)) return null
        val ray = sample.ray.unit() ?: return null
        val prediction = base.project(ray) ?: return null
        if (!prediction.x.isFinite() || !prediction.y.isFinite()) return null
        Observation(sample.target, ray, prediction)
    }
    if (observations.map { it.target }.toSet().size != samples.size) return null
    if (!screen.coversQuadrants(observations) || !screen.hasMeasuredSpread(observations)) return null

    val before = rms(observations.map { it.error }).takeIf(Double::isFinite) ?: return null
    val unchanged = PointerPracticeResult(before, before, base, samples.all { it.headingReady })
    val refined = fitCorrection(observations, screen).boundedTo(screen).applyTo(base, screen) ?: return unchanged
    val errors = observations.map { refined.project(it.ray)?.distanceTo(it.target) ?: return unchanged }
    val after = rms(errors).takeIf(Double::isFinite) ?: return unchanged
    return unchanged.copy(afterError = after, calibration = refined)
}

private data class Observation(val target: PointerPoint, val ray: PointerRay, val prediction: PointerPoint) {
    val residual get() = target - prediction
    val error get() = target.distanceTo(prediction)
}

private class PracticeScreen(val width: Double, val height: Double) {
    val center = PointerPoint((width - 1) / 2, (height - 1) / 2)
    val corners = listOf(
        PointerPoint(0.0, 0.0), PointerPoint(width - 1, 0.0),
        PointerPoint(width - 1, height - 1), PointerPoint(0.0, height - 1),
    )
    val correctionLimit = (hypot(width, height) * 0.025).coerceIn(4.0, 72.0)

    fun contains(point: PointerPoint) = point.x in 0.0..<width && point.y in 0.0..<height

    fun coversQuadrants(points: List<Observation>) =
        points.map { (point) -> (point.x < center.x) to (point.y < center.y) }.toSet().size == 4

    fun hasMeasuredSpread(points: List<Observation>): Boolean {
        // Drop either extreme so one accidental hit cannot make a missing rotation axis look valid.
        val x = points.map { it.prediction.x }.sorted()
        val y = points.map { it.prediction.y }.sorted()
        val xRange = x[1]..x[x.lastIndex - 1]
        val yRange = y[1]..y[y.lastIndex - 1]
        if (xRange.endInclusive - xRange.start < width * 0.12 ||
            yRange.endInclusive - yRange.start < height * 0.12) return false

        val medianX = median(x)
        val medianY = median(y)
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (shot in points) {
            val dx = (shot.prediction.x.coerceIn(xRange) - medianX) / width
            val dy = (shot.prediction.y.coerceIn(yRange) - medianY) / height
            xx += dx * dx
            yy += dy * dy
            xy += dx * dy
        }
        // Near-perfect correlation means the phone moved along only one line, even if both coordinates changed.
        return xy * xy <= 0.98 * xx * yy
    }

    fun normalized(point: PointerPoint) =
        PointerPoint((point.x - center.x) / width, (point.y - center.y) / height)
}

private val ZeroPoint = PointerPoint(0.0, 0.0)

private data class PracticeCorrection(
    val offset: PointerPoint,
    val across: PointerPoint = ZeroPoint,
    val down: PointerPoint = ZeroPoint,
) {
    fun boundedTo(screen: PracticeScreen): PracticeCorrection {
        // An affine displacement peaks at a corner. The gradient bound also preserves the screen axes.
        val peak = screen.corners.maxOf { delta(it, screen).distanceTo(ZeroPoint) }
        val gradient = hypot(across.distanceTo(ZeroPoint) / screen.width, down.distanceTo(ZeroPoint) / screen.height)
        val factor = minOf(1.0, screen.correctionLimit / peak, 0.07 / gradient)
        return PracticeCorrection(offset.scaled(factor), across.scaled(factor), down.scaled(factor))
    }

    fun applyTo(base: PointerCalibration, screen: PracticeScreen): PointerCalibration? {
        if (screen.corners.all { delta(it, screen).distanceTo(ZeroPoint) < 0.5 }) return null
        val a = 1 + across.x / screen.width
        val b = down.x / screen.height
        val c = across.y / screen.width
        val d = 1 + down.y / screen.height
        val determinant = a * d - b * c
        if (a !in 0.85..1.15 || d !in 0.85..1.15 || determinant !in 0.85..1.15) return null
        val targets = base.snapshot.targets
        val rays = targets.map { target ->
            val (x, y) = target - screen.center - offset
            val original = screen.center + PointerPoint((d * x - b * y) / determinant, (a * y - c * x) / determinant)
            base.directionTo(original) ?: return null
        }
        val result = PointerCalibration.fit(rays, targets) ?: return null
        for (point in screen.corners + screen.center) {
            val ray = base.directionTo(point) ?: return null
            val projected = result.project(ray) ?: return null
            if (projected.distanceTo(point + delta(point, screen)) > 0.01) return null
        }
        return result
    }

    fun delta(point: PointerPoint, screen: PracticeScreen): PointerPoint =
        screen.normalized(point).let { (x, y) -> offset + across.scaled(x) + down.scaled(y) }
}

private fun PointerPoint.scaled(factor: Double) = PointerPoint(x * factor, y * factor)

private fun fitCorrection(points: List<Observation>, screen: PracticeScreen): PracticeCorrection {
    val offset = PointerPoint(median(points.map { it.residual.x }), median(points.map { it.residual.y }))
    val cutoff = (median(points.map { it.residual.distanceTo(offset) }) * 1.5).coerceIn(3.0, 18.0)
    var correction = PracticeCorrection(offset)
    repeat(5) {
        correction = fitIteration(points, screen, correction, cutoff) ?: return correction
    }
    return correction
}

private fun fitIteration(
    points: List<Observation>, screen: PracticeScreen, prior: PracticeCorrection, cutoff: Double,
): PracticeCorrection? {
    val left = Array(3) { DoubleArray(3) }
    val horizontal = DoubleArray(3)
    val vertical = DoubleArray(3)
    for (observation in points) {
        val (x, y) = screen.normalized(observation.prediction)
        val features = doubleArrayOf(1.0, x, y)
        val error = observation.residual.distanceTo(prior.delta(observation.prediction, screen))
        // Huber weighting reduces the pull of a missed shot. Off-screen predictions also get less leverage.
        val leverage = maxOf(1.0, 2 * abs(x), 2 * abs(y))
        val weight = minOf(1.0, cutoff / maxOf(1.0, error)) / (leverage * leverage)
        for (row in features.indices) {
            val weighted = features[row] * weight
            for (column in features.indices) left[row][column] += weighted * features[column]
            horizontal[row] += weighted * observation.residual.x
            vertical[row] += weighted * observation.residual.y
        }
    }
    // Ridge the scale and cross-axis terms toward the existing calibration.
    left[1][1] += 0.035
    left[2][2] += 0.035
    val x = solvePointerEquations(Array(3) { left[it] + horizontal[it] }) ?: return null
    val y = solvePointerEquations(Array(3) { left[it] + vertical[it] }) ?: return null
    return PracticeCorrection(PointerPoint(x[0], y[0]), PointerPoint(x[1], y[1]), PointerPoint(x[2], y[2]))
}

private fun rms(errors: List<Double>) = sqrt(errors.sumOf { it * it } / errors.size)

private fun median(values: List<Double>): Double {
    val sorted = values.sorted()
    return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
}
