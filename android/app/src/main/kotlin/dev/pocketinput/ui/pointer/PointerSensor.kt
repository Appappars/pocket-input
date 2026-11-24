package dev.pocketinput.ui.pointer

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

internal data class PointerLevelReading(val rollTenths: Int?, val pitchTenths: Int)

internal data class PointerSample(val atNanos: Long, val ray: PointerRay, val rollDegrees: Double? = null) {
    fun levelReading() = PointerLevelReading(
        rollTenths = rollDegrees?.let { (it * 10).roundToInt() },
        pitchTenths = (ray.pitchHundredths() / 10.0).roundToInt(),
    )
}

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

    fun calibrationRay(sample: PointerSample): PointerRay {
        val recent = samples.filter { sample.atNanos - it.atNanos in 0..60_000_000 }
        if (recent.size < 3 || recent.any { sample.ray.dot(it.ray) < 0.99997 }) return sample.ray
        return recent.map { it.ray }.reduce(PointerRay::plus).unit() ?: sample.ray
    }

    fun clear() = samples.clear()
}

internal class PointerSensor(private val onSample: (PointerSample) -> Unit) : SensorEventListener {
    private val rotation = FloatArray(9)

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotation, event.values)
        // The center column rotates the phone's +Y axis, which points out of the top edge.
        val ray = PointerRay(rotation[1].toDouble(), rotation[4].toDouble(), rotation[7].toDouble()).unit()
        if (ray != null) {
            val roll = pointerRollDegrees(rotation[6].toDouble(), rotation[8].toDouble())
            onSample(PointerSample(event.timestamp, ray, roll))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
