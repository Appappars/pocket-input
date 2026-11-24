package dev.pocketinput.ui.pointer

import dev.pocketinput.ui.pointer.spatial.SpatialFrame
import dev.pocketinput.ui.pointer.spatial.SpatialPose
import dev.pocketinput.ui.pointer.spatial.projectSpatialPointer
import dev.pocketinput.ui.pointer.spatial.spatialMarkerSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.sqrt

class SpatialProjectionTest {
    private val display = PointerDisplay(1920, 1080, 0, true)
    private val marker = SpatialPose(0f, 0f, 0f, 0f, 0f, 0f, 1f)
    private val half = sqrt(0.5f)
    private val camera = SpatialPose(0f, 1f, 0f, -half, 0f, 0f, half)
    private val frame = SpatialFrame(1L, camera, marker, 0.24f, 0.24f)

    @Test
    fun loweringThePhoneWithUnchangedOrientationMovesThePointerDown() {
        val origin = checkNotNull(projectSpatialPointer(frame, display))
        val raised = checkNotNull(projectSpatialPointer(frame.copy(camera = camera.copy(tz = -0.1f)), display))
        val lowered = checkNotNull(projectSpatialPointer(frame.copy(camera = camera.copy(tz = 0.1f)), display))
        assertEquals(960.0, origin.x, 0.01)
        assertEquals(540.0, origin.y, 0.01)
        assertEquals(origin.x, raised.x, 0.01)
        assertEquals(origin.x, lowered.x, 0.01)
        assertEquals(360.0, raised.y, 0.01)
        assertEquals(720.0, lowered.y, 0.01)
    }

    @Test
    fun slidingThePhoneWithUnchangedOrientationMovesThePointerSideways() {
        val moved = checkNotNull(projectSpatialPointer(frame.copy(camera = camera.copy(tx = 0.12f)), display))
        assertEquals(1176.0, moved.x, 0.01)
        assertEquals(540.0, moved.y, 0.01)
        assertEquals(432, spatialMarkerSide(display))
        assertEquals(480, spatialMarkerSide(PointerDisplay(2560, 1440, 1, false)))
    }

    @Test
    fun noProjectionWhenAnchorOrValidInputIsMissing() {
        assertNull(projectSpatialPointer(frame.copy(marker = null), display))
        assertNull(projectSpatialPointer(frame.copy(extentXMetres = 0f), display))
        assertNull(projectSpatialPointer(frame.copy(camera = camera.copy(qx = half)), display))
        assertNull(projectSpatialPointer(frame.copy(camera = camera.copy(tx = 2f)), display))
        assertNull(projectSpatialPointer(frame.copy(camera = camera.copy(ty = -1f)), display))
    }
}
