package dev.pocketinput.ui.pointer

import dev.pocketinput.agent.AgentWire
import kotlin.math.hypot
import kotlin.math.sqrt

internal data class PointerPracticeSample(val target: PointerPoint, val ray: PointerRay, val headingReady: Boolean)

internal data class PointerPracticeResult(
    val beforeError: Double,
    val afterError: Double?,
    val calibration: PointerCalibration?,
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
    val fit = observations.filterIndexed { index, _ -> index % 2 == 0 }
    val check = observations.filterIndexed { index, _ -> index % 2 == 1 }
    if (!screen.coversQuadrants(fit) || !screen.coversQuadrants(check)) return null

    val errorsBefore = check.map { it.error }
    val before = rms(errorsBefore)
    val translation = PracticeCorrection(fit.map { it.residual }.let { deltas ->
        PointerPoint(median(deltas.map { it.x }), median(deltas.map { it.y }))
    })
    val candidates = listOfNotNull(translation, fitAffine(fit, screen, translation.offset))
    val eligible = candidates.mapNotNull { correction ->
        val model = correction.applyTo(base, screen) ?: return@mapNotNull null
        val errors = check.map { observation ->
            model.project(observation.ray)?.distanceTo(observation.target) ?: return@mapNotNull null
        }
        if (errors.zip(errorsBefore).any { (after, original) -> after > original + maxOf(3.0, original * 0.10) }) {
            return@mapNotNull null
        }
        val after = rms(errors)
        if (before - after >= maxOf(1.5, before * 0.15)) Candidate(model, after) else null
    }
    // Prefer translation when adding scale and shear makes little difference to the held-out targets.
    val best = eligible.reduceOrNull { current, next ->
        if (current.error - next.error > maxOf(1.0, current.error * 0.15)) next else current
    }
    return PointerPracticeResult(before, best?.error, best?.calibration, samples.all { it.headingReady })
}

private data class Observation(val target: PointerPoint, val ray: PointerRay, val prediction: PointerPoint) {
    val residual get() = target - prediction
    val error get() = target.distanceTo(prediction)
}

private data class Candidate(val calibration: PointerCalibration, val error: Double)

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
}

private val ZeroPoint = PointerPoint(0.0, 0.0)

private data class PracticeCorrection(
    val offset: PointerPoint,
    val across: PointerPoint = ZeroPoint,
    val down: PointerPoint = ZeroPoint,
) {
    fun applyTo(base: PointerCalibration, screen: PracticeScreen): PointerCalibration? {
        // This screen-space correction has its maximum magnitude at one of the monitor corners.
        if (screen.corners.any { delta(it, screen).distanceTo(ZeroPoint) > screen.correctionLimit }) return null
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

    private fun delta(point: PointerPoint, screen: PracticeScreen): PointerPoint {
        val (x, y) = point - screen.center
        return offset + PointerPoint(
            across.x * x / screen.width + down.x * y / screen.height,
            across.y * x / screen.width + down.y * y / screen.height,
        )
    }
}

private fun fitAffine(fit: List<Observation>, screen: PracticeScreen, offset: PointerPoint): PracticeCorrection? {
    val deviations = fit.map { it.residual.distanceTo(offset) }
    val scale = maxOf(3.0, median(deviations) * 1.5)
    val left = Array(3) { DoubleArray(3) }
    val horizontal = DoubleArray(3)
    val vertical = DoubleArray(3)
    for ((index, observation) in fit.withIndex()) {
        val (x, y) = observation.prediction - screen.center
        val features = doubleArrayOf(1.0, x / screen.width, y / screen.height)
        val weight = minOf(1.0, scale / maxOf(1.0, deviations[index]))
        for (row in features.indices) {
            val weighted = features[row] * weight
            for (column in features.indices) left[row][column] += weighted * features[column]
            horizontal[row] += weighted * observation.residual.x
            vertical[row] += weighted * observation.residual.y
        }
    }
    // Shrink scale and shear toward identity when the four fitting targets carry little evidence.
    left[1][1] += 0.025
    left[2][2] += 0.025
    val x = solvePointerEquations(Array(3) { left[it] + horizontal[it] }) ?: return null
    val y = solvePointerEquations(Array(3) { left[it] + vertical[it] }) ?: return null
    return PracticeCorrection(PointerPoint(x[0], y[0]), PointerPoint(x[1], y[1]), PointerPoint(x[2], y[2]))
}

private fun rms(errors: List<Double>) = sqrt(errors.sumOf { it * it } / errors.size)

private fun median(values: List<Double>): Double {
    val sorted = values.sorted()
    return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
}
