package dev.pocketinput.ui.pointer

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs

internal data class PointerSample(val atNanos: Long, val ray: PointerRay, val levelDegrees: Double? = null)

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

    fun clear() = samples.clear()
}

internal class PointerSensor(private val onSample: (PointerSample) -> Unit) : SensorEventListener {
    private val rotation = FloatArray(9)

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotation, event.values)
        // The center column rotates the phone's +Y axis, which points out of the top edge.
        val ray = PointerRay(rotation[1].toDouble(), rotation[4].toDouble(), rotation[7].toDouble()).unit()
        if (ray != null) {
            val level = pointerRollDegrees(rotation[6].toDouble(), rotation[8].toDouble())
            onSample(PointerSample(event.timestamp, ray, level))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
