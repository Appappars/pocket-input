package dev.pocketinput.ui.pointer

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

internal data class PointerLevelReading(val rollTenths: Int?, val pitchTenths: Int)

internal fun SensorManager?.pointerRotation(absoluteHeading: Boolean): Sensor? {
    val type = if (absoluteHeading) Sensor.TYPE_ROTATION_VECTOR else Sensor.TYPE_GAME_ROTATION_VECTOR
    return this?.getDefaultSensor(type)
}

internal fun pointerHeadingReliable(accuracy: Int, estimatedError: Float?): Boolean {
    val error = estimatedError?.takeIf { it.isFinite() && it >= 0 }
    return if (error != null) error <= 0.25f else accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM
}

internal data class PointerSample(
    val atNanos: Long,
    val ray: PointerRay,
    val rollDegrees: Double? = null,
    val angularSpeed: Double? = null,
    val headingReady: Boolean = true,
) {
    fun levelReading() = PointerLevelReading(
        rollTenths = rollDegrees?.let { (it * 10).roundToInt() },
        pitchTenths = (ray.pitchHundredths() / 10.0).roundToInt(),
    )
}

internal data class PointerMeasurement(val ray: PointerRay, val headingReady: Boolean)

internal fun pointerRollDegrees(rightUp: Double, screenUp: Double): Double? {
    val projection = hypot(rightUp, screenUp)
    // With the top edge nearly vertical, there is too little gravity across the phone to measure roll.
    if (!projection.isFinite() || projection < 0.17) return null
    return atan2(rightUp, abs(screenUp)) * 180 / PI
}

internal class PointerSamples {
    private val samples = ArrayDeque<PointerSample>()

    fun add(sample: PointerSample) {
        if (samples.lastOrNull()?.let { sample.atNanos <= it.atNanos } == true) return
        samples.addLast(sample)
        while (samples.first().atNanos < sample.atNanos - 500_000_000) samples.removeFirst()
    }

    fun latest(now: Long = SystemClock.elapsedRealtimeNanos()): PointerSample? =
        samples.lastOrNull()?.takeIf { now - it.atNanos in 0..100_000_000 }

    fun at(timeNanos: Long): PointerSample? =
        samples.minByOrNull { abs(it.atNanos - timeNanos) }?.takeIf { abs(it.atNanos - timeNanos) <= 10_000_000 }

    fun measure(sample: PointerSample, beforeTouch: Boolean): PointerMeasurement? {
        val end = sample.atNanos - if (beforeTouch) 12_000_000 else 0
        val recent = samples.filter { end - it.atNanos in 0..180_000_000 }
        if (recent.size < 3) return null
        val last = recent.last()
        if (end - last.atNanos > 50_000_000 || last.atNanos - recent.first().atNanos < 95_000_000) return null
        if (recent.zipWithNext().any { (first, second) -> second.atNanos - first.atNanos > 75_000_000 }) return null
        if (recent.any { last.ray.dot(it.ray) < 0.99998 }) return null
        val ray = recent.fold(PointerRay(0.0, 0.0, 0.0)) { sum, next -> sum + next.ray }.unit() ?: return null
        return PointerMeasurement(ray, recent.all { it.headingReady })
    }

    fun clear() = samples.clear()
}

@Composable
internal fun ObservePointerSamples(
    manager: SensorManager,
    rotation: Sensor,
    resumed: Boolean,
    samples: PointerSamples,
    onUnavailable: () -> Unit,
    onSample: (PointerSample) -> Unit,
) {
    val publish by rememberUpdatedState(onSample)
    val unavailable by rememberUpdatedState(onUnavailable)
    DisposableEffect(manager, rotation, resumed, samples) {
        val listener = PointerSensor {
            samples.add(it)
            publish(it)
        }
        val registered = resumed && manager.registerListener(listener, rotation, 5_000, 0)
        if (registered) {
            manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { manager.registerListener(listener, it, 5_000, 0) }
        } else if (resumed) {
            unavailable()
        }
        onDispose {
            if (registered) manager.unregisterListener(listener)
            samples.clear()
        }
    }
}

private class PointerSensor(private val onSample: (PointerSample) -> Unit) : SensorEventListener {
    private val rotation = FloatArray(9)
    private var gyroAt = 0L
    private var angularSpeed = 0.0
    private var headingReadySince: Long? = null

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            gyroAt = event.timestamp
            // Rotation around the phone's long axis does not change where its top edge points.
            angularSpeed = hypot(event.values[0].toDouble(), event.values[2].toDouble())
            return
        }
        SensorManager.getRotationMatrixFromVector(rotation, event.values)
        // The center column rotates the phone's +Y axis, which points out of the top edge.
        val ray = PointerRay(rotation[1].toDouble(), rotation[4].toDouble(), rotation[7].toDouble()).unit()
        if (ray != null) {
            val roll = pointerRollDegrees(rotation[6].toDouble(), rotation[8].toDouble())
            val speed = angularSpeed.takeIf { gyroAt != 0L && event.timestamp - gyroAt in -12_000_000..60_000_000 }
            onSample(PointerSample(event.timestamp, ray, roll, speed, headingReady(event)))
        }
    }

    private fun headingReady(event: SensorEvent): Boolean {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return true
        if (!pointerHeadingReliable(event.accuracy, event.values.getOrNull(4))) {
            headingReadySince = null
            return false
        }
        val since = headingReadySince ?: event.timestamp.also { headingReadySince = it }
        return event.timestamp - since >= 200_000_000
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
