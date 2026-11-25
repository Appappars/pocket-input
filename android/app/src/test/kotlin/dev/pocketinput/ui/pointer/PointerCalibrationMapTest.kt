package dev.pocketinput.ui.pointer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PointerCalibrationMapTest {
    @Test
    fun centerPlotUsesTheSamePixelErrorAndDirectionAsCenterCapture() {
        val corners = listOf(
            PointerPoint(24.0, 24.0), PointerPoint(2535.0, 24.0),
            PointerPoint(2535.0, 1415.0), PointerPoint(24.0, 1415.0),
        )
        val model = checkNotNull(PointerCalibration.fit(corners.map {
            PointerRay((it.x - 1280) / 3600, 1.0, (720 - it.y) / 3600)
        }, corners))
        val anchor = PointerAnchor(1280, 720, 0, 4)

        for ((delta, check) in listOf(
            PointerPoint(-2.0, -3.0) to CenterCheck.ACCEPT,
            PointerPoint(8.0, -14.0) to CenterCheck.WARN,
            PointerPoint(-74.0, 59.0) to CenterCheck.RETRY,
        )) {
            val direction = checkNotNull(model.directionTo(anchor.point + delta))
            val target = checkNotNull(readCenterTarget(model, anchor, PointerSample(0, direction)))
            assertEquals(0.0, delta.distanceTo(checkNotNull(target.offset)), 1e-6)
            assertEquals(check, target.check)
        }

        assertEquals(PointerCenterTarget(null, null), readCenterTarget(model, anchor, null))
        val away = PointerSample(0, PointerRay(0.0, -1.0, 0.0))
        assertEquals(PointerCenterTarget(null, CenterCheck.RETRY), readCenterTarget(model, anchor, away))
    }

    @Test
    fun projectsSharedAnglesAcrossAzimuthSeam() {
        val frame = checkNotNull(PointerAngularFrame.from(ray(179.0, 0.0)))
        val seam = checkNotNull(frame.project(ray(-179.0, 0.0)))
        val up = checkNotNull(frame.project(ray(179.0, 25.0)))
        assertEquals(2.0, seam.x, 1e-6)
        assertEquals(0.0, seam.y, 1e-6)
        assertEquals(0.0, up.x, 1e-6)
        assertEquals(25.0, up.y, 1e-6)
    }

    @Test
    fun fourthAimOverlapIsComparedWithFirstCornerInSameFrame() {
        val first = ray(25.0, 13.0)
        val accepted = listOf(first, ray(64.0, 13.0), ray(64.0, -8.0))
        val frame = checkNotNull(PointerAngularFrame.from(first))
        val fourth = ray(25.5, 12.5)
        val measured = checkNotNull(frame.project(first))
        val rejected = checkNotNull(frame.project(fourth))
        assertEquals(0, overlappingPointerCorner(accepted, fourth))
        assertEquals(0.0, measured.distanceTo(rejected), 1.0)
        assertNull(overlappingPointerCorner(accepted, ray(25.0, -8.0)))
    }

    @Test
    fun verticalReferenceHasAFiniteBasisAndInvalidVectorsAreIgnored() {
        val pole = PointerRay(0.0, 0.0, 1.0)
        val frame = checkNotNull(PointerAngularFrame.from(pole))
        assertEquals(PointerPoint(0.0, 0.0), frame.project(pole))
        val east = checkNotNull(frame.project(ray(90.0, 60.0)))
        assertEquals(30.0, east.x, 1e-6)
        assertEquals(0.0, east.y, 1e-6)
        assertNull(frame.project(PointerRay(Double.NaN, 0.0, 0.0)))
        assertNull(PointerAngularFrame.from(PointerRay(0.0, 0.0, 0.0)))
    }

    private fun ray(yaw: Double, pitch: Double): PointerRay {
        val azimuth = yaw * PI / 180
        val elevation = pitch * PI / 180
        return PointerRay(sin(azimuth) * cos(elevation), cos(azimuth) * cos(elevation), sin(elevation))
    }
}
