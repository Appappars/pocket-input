package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Test

class PointerLevelTest {
    @Test
    fun levelKeepsSignedRollAndPitchIndependent() {
        assertEquals(PointerLevelReading(123, 247), level(roll = 12.3, pitch = 24.7, yaw = 15.0))
        assertEquals(PointerLevelReading(123, -247), level(roll = 12.3, pitch = -24.7, yaw = 115.0))
        assertEquals(PointerLevelReading(-123, 247), level(roll = -12.3, pitch = 24.7, yaw = -61.0))
    }

    @Test
    fun pitchStillReadsWhenTopEdgeIsVerticalAndRollIsUndetermined() {
        assertEquals(PointerLevelReading(null, 899), level(roll = 25.0, pitch = 89.9, yaw = 0.0))
        assertEquals(PointerLevelReading(null, -900), level(roll = -25.0, pitch = -90.0, yaw = 0.0))
    }

    @Test
    fun levelIsZeroWhenBothEdgesAreHorizontal() {
        assertEquals(PointerLevelReading(0, 0), level(roll = 0.0, pitch = 0.0, yaw = 72.0))
    }

    private fun level(roll: Double, pitch: Double, yaw: Double): PointerLevelReading {
        val pitchRadians = pitch * PI / 180
        val rollRadians = roll * PI / 180
        val yawRadians = yaw * PI / 180
        val horizontal = cos(pitchRadians)
        val top = PointerRay(horizontal * sin(yawRadians), horizontal * cos(yawRadians), sin(pitchRadians))
        val rollDegrees = pointerRollDegrees(horizontal * sin(rollRadians), horizontal * cos(rollRadians))
        return PointerSample(1, top, rollDegrees).levelReading()
    }
}
