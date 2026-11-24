package dev.pocketinput.ui.pointer

import dev.pocketinput.ui.pointer.optical.OpticalIntrinsics
import dev.pocketinput.ui.pointer.optical.OpticalObservation
import dev.pocketinput.ui.pointer.optical.OpticalPhonePosition
import dev.pocketinput.ui.pointer.optical.OpticalPoint
import dev.pocketinput.ui.pointer.optical.OpticalPreviewTransform
import dev.pocketinput.ui.pointer.optical.opticalFinderPositions
import dev.pocketinput.ui.pointer.optical.readOpticalScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class OpticalProjectionTest {
    private val display = PointerDisplay(1920, 1080, 0, true)
    private val intrinsics = OpticalIntrinsics(900.0, 900.0, 640.0, 480.0)
    private val toPreview = OpticalPreviewTransform(1.0 / 1280, 0.0, 0.0, 0.0, 1.0 / 960, 0.0)
    private val target = checkNotNull(opticalFinderPositions(display))

    @Test
    fun reconstructsFullMonitorOutlineAndDetectsAChangeInPhysicalHeight() {
        val first = observe(PointerRay(0.0, -0.12, -1.5))
        val lowered = observe(PointerRay(0.0, 0.12, -1.5))
        val initial = checkNotNull(readOpticalScreen(first, display))
        val changed = checkNotNull(readOpticalScreen(lowered, display))
        assertPosition(OpticalPhonePosition(0.0, -0.12, 1.5), checkNotNull(initial.phone))
        assertPosition(OpticalPhonePosition(0.0, 0.12, 1.5), checkNotNull(changed.phone))
        val topLeft = checkNotNull(initial.outline)[0]
        assertEquals((640.0 - 300.0) / 1280.0, topLeft.x, 0.00001)
        assertEquals((480.0 + 900.0 * (-1080.0 / 3840 + 0.12) / 1.5) / 960.0, topLeft.y, 0.00001)
        assertEquals(4, changed.outline?.size)
    }

    @Test
    fun retainsTheOutlineWithoutMakingUpDistanceForAFrontalView() {
        val result = checkNotNull(readOpticalScreen(observe(PointerRay(0.0, 0.0, -1.5)).copy(intrinsics = null), display))
        assertNotNull(result.outline)
        assertNull(result.phone)
    }

    @Test
    fun obliqueRectangleCanSupplyAnApproximateFocalLength() {
        val yaw = 0.5
        val pitch = 0.45
        val right = PointerRay(cos(yaw), 0.0, -sin(yaw))
        val down = PointerRay(sin(yaw) * sin(pitch), cos(pitch), cos(yaw) * sin(pitch))
        val observation = observe(PointerRay(0.07, -0.14, -1.2), right, down).copy(intrinsics = null)
        val pose = checkNotNull(readOpticalScreen(observation, display)?.phone)
        assertPosition(OpticalPhonePosition(0.07, -0.14, 1.2), pose)
    }

    @Test
    fun nearFrontalQrJitterDoesNotPublishAnUnstableCameraPosition() {
        val yaw = 0.03
        val pitch = 0.45
        val right = PointerRay(cos(yaw), 0.0, -sin(yaw))
        val down = PointerRay(sin(yaw) * sin(pitch), cos(pitch), cos(yaw) * sin(pitch))
        val observation = observe(PointerRay(0.07, -0.14, -1.8), right, down)
        val alignment = observation.points.last()
        val noisy = observation.copy(
            intrinsics = null, points = observation.points.take(3) + alignment.copy(x = alignment.x + 1.0),
        )
        val result = checkNotNull(readOpticalScreen(noisy, display))
        assertNotNull(result.outline)
        assertNull(result.phone)
    }

    private fun observe(
        camera: PointerRay,
        right: PointerRay = PointerRay(1.0, 0.0, 0.0),
        down: PointerRay = PointerRay(0.0, 1.0, 0.0),
    ): OpticalObservation {
        val depth = right.cross(down)
        val points = target.map { (x, y) ->
            val point = right * (x - camera.x) + down * (y - camera.y) - depth * camera.z
            OpticalPoint(640.0 + 900.0 * point.x / point.z, 480.0 + 900.0 * point.y / point.z)
        }
        return OpticalObservation(1L, 1280, 960, points, toPreview, intrinsics)
    }

    private fun assertPosition(expected: OpticalPhonePosition, actual: OpticalPhonePosition) {
        assertEquals(expected.right, actual.right, 0.0001)
        assertEquals(expected.down, actual.down, 0.0001)
        assertEquals(expected.distance, actual.distance, 0.0001)
    }
}
