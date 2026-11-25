package dev.pocketinput.ui.pointer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.tan

class RotationAimMapperTest {
    private val left = monitor(PointerDisplay(1920, 1080, 0, true), -960.0, -290.0, 0.5)
    private val right = monitor(PointerDisplay(1280, 1024, 1, false), 40.0, -145.0, 0.4)

    @Test
    fun clampsOnlyTheAxisBeyondEachEdge() {
        val mapper = RotationAimMapper(listOf(left), smooth = false)

        val upper = mapper.target(aim(-990.0, -160.0), 10_000_000)!!
        val lower = mapper.target(aim(-990.0, 100.0), 20_000_000)!!
        assertAim(upper, left, 0.0, 260.0, atEdge = true)
        assertAim(lower, left, 0.0, 780.0, atEdge = true)
        assertAim(mapper.target(aim(-720.0, 290.0), 30_000_000)!!, left, 480.0, 1079.0, atEdge = true)
        assertAim(mapper.target(aim(30.0, -340.0), 40_000_000)!!, left, 1919.0, 0.0, atEdge = true)
        assertAim(mapper.target(aim(-720.0, 100.0), 50_000_000)!!, left, 480.0, 780.0, atEdge = false)
    }

    @Test
    fun releasedAxisResumesImmediatelyWithoutJoltingTheOtherAxis() {
        val mapper = RotationAimMapper(listOf(left), smooth = true)
        for (i in 0..45) {
            mapper.target(aim(200.0, 0.0), i * 10_000_000L)
        }
        val firstInside = checkNotNull(mapper.target(aim(-4.0, 60.0), 460_000_000L))
        assertEquals(1912.0, firstInside.point.x, 0.01)
        assertTrue(firstInside.point.y in 580.0..680.0)
        val next = checkNotNull(mapper.target(aim(-4.0, 60.0), 470_000_000L))
        assertEquals(1912.0, next.point.x, 0.2)
        assertTrue(next.point.y > firstInside.point.y)
    }

    @Test
    fun selectsThePhysicalScreenAndUsesItsOwnResolutionAndVerticalOffset() {
        val mapper = RotationAimMapper(listOf(left, right), smooth = false)

        assertAim(mapper.target(aim(-400.0, 35.0), 10_000_000)!!, left, 1120.0, 650.0, atEdge = false)
        mapper.reset()
        assertAim(mapper.target(aim(160.0, 35.0), 20_000_000)!!, right, 300.0, 450.0, atEdge = false)
        mapper.reset()
        assertAim(mapper.target(aim(37.0, -320.0), 30_000_000)!!, left, 1919.0, 0.0, atEdge = true)
    }

    @Test
    fun preferenceDoesNotOverrideAHitOnOnlyOneScreen() {
        val mapper = RotationAimMapper(listOf(left, right), smooth = false)

        assertAim(
            mapper.target(aim(-400.0, 35.0), 10_000_000, preferredDisplayId = right.display.id)!!,
            left, 1120.0, 650.0, atEdge = false,
        )
    }

    @Test
    fun keepsSeamJitterOnTheCurrentScreenAndSwitchesAtARealHit() {
        val mapper = RotationAimMapper(listOf(left, right), smooth = false)
        assertEquals(0, mapper.target(aim(-20.0, 0.0), 0)!!.display.id)
        assertEquals(0, mapper.target(aim(20.2, 0.0), 10_000_000)!!.display.id)
        assertEquals(0, mapper.target(aim(19.3, 0.0), 20_000_000)!!.display.id)
        assertEquals(0, mapper.target(aim(41.0, 0.0), 30_000_000)!!.display.id)
        assertEquals(0, mapper.target(aim(19.3, 0.0), 40_000_000)!!.display.id)
        assertEquals(0, mapper.target(aim(41.0, 0.0), 50_000_000)!!.display.id)
        assertEquals(1, mapper.target(aim(41.0, 0.0), 60_000_000)!!.display.id)
        assertEquals(1, mapper.target(aim(19.3, 0.0), 70_000_000)!!.display.id)
        assertEquals(1, mapper.target(aim(-1.0, 0.0), 80_000_000)!!.display.id)
        assertEquals(0, mapper.target(aim(-1.0, 0.0), 90_000_000)!!.display.id)
    }

    @Test
    fun overlapDoesNotSwitchWhileTheCurrentScreenStillContainsTheAim() {
        val overlapping = monitor(right.display, -75.0, -145.0, 0.4)
        val mapper = RotationAimMapper(listOf(left, overlapping), smooth = false)
        assertEquals(0, mapper.target(aim(-90.0, 0.0), 0)!!.display.id)
        assertEquals(0, mapper.target(aim(-19.0, 0.0), 10_000_000)!!.display.id)
        assertEquals(0, mapper.target(aim(-6.0, 0.0), 20_000_000)!!.display.id)
        assertAim(mapper.target(aim(5.0, 0.0), 30_000_000)!!, left, 1919.0, 580.0, atEdge = true)
        assertEquals(1, mapper.target(aim(5.0, 0.0), 40_000_000)!!.display.id)
        assertEquals(1, mapper.target(aim(-21.0, 0.0), 50_000_000)!!.display.id)
    }

    @Test
    fun desktopCrossingRequiresTheSharedSpanAndStartsAtTheCorrespondingEntryPixel() {
        val source = left.copy(display = left.display.copy(left = -1920, top = -120))
        val destination = right.copy(display = right.display.copy(left = 100, top = 280))
        val mapper = RotationAimMapper(listOf(source, destination), smooth = false)
        mapper.target(aim(-300.0, -110.0), 10_000_000)
        repeat(2) { index ->
            val blocked = mapper.target(aim(250.0, -110.0), (index + 2) * 10_000_000L)!!
            assertAim(blocked, source, 1919.0, 360.0, atEdge = true)
            assertTrue(!blocked.transition)
        }
        val departure = mapper.target(aim(250.0, 30.0), 40_000_000)!!
        assertAim(departure, source, 1919.0, 640.0, atEdge = true)
        assertTrue(departure.transition)

        val entry = mapper.target(aim(250.0, 30.0), 50_000_000)!!
        assertAim(entry, destination, 0.0, 240.0, atEdge = true)
        assertTrue(entry.transition)
        val glide = mapper.target(aim(250.0, 30.0), 60_000_000)!!
        assertEquals(destination.display, glide.display)
        assertTrue(glide.point.x in 1.0..38.4)
        assertTrue(glide.point.y in 240.0..278.4)
    }

    @Test
    fun desktopCrossingUsesVerticalNeighborsAndKeepsTheSharedXCoordinate() {
        val source = left.copy(display = left.display.copy(left = -1920, top = -1080))
        val destinationDisplay = right.display.copy(left = -1680, top = 0)
        val destination = monitor(destinationDisplay, -840.0, 260.0, 0.5)
        val mapper = RotationAimMapper(listOf(source, destination), smooth = false)

        mapper.target(aim(-600.0, 200.0), 10_000_000)
        val departure = mapper.target(aim(-600.0, 280.0), 20_000_000)!!
        assertAim(departure, source, 720.0, 1079.0, atEdge = true)
        assertTrue(departure.transition)
        val entry = mapper.target(aim(-600.0, 280.0), 30_000_000)!!
        assertAim(entry, destination, 480.0, 0.0, atEdge = true)
        assertTrue(entry.transition)
    }

    @Test
    fun diagonalDesktopCrossingRequiresBothFacingEdgesAndEntersAtTheOtherCorner() {
        val source = left.copy(display = left.display.copy(left = -1920, top = -1080))
        val destination = monitor(right.display.copy(left = 0, top = 0), 40.0, 110.0, 0.4)
        val mapper = RotationAimMapper(listOf(source, destination), smooth = false)
        mapper.target(aim(-300.0, 120.0), 10_000_000)
        repeat(2) { index ->
            val blocked = mapper.target(aim(200.0, 130.0), (index + 2) * 10_000_000L)!!
            assertAim(blocked, source, 1919.0, 840.0, atEdge = true)
            assertTrue(!blocked.transition)
        }
        val departure = mapper.target(aim(200.0, 310.0), 40_000_000)!!
        assertAim(departure, source, 1919.0, 1079.0, atEdge = true)
        assertTrue(departure.transition)
        val entry = mapper.target(aim(200.0, 310.0), 50_000_000)!!
        assertAim(entry, destination, 0.0, 0.0, atEdge = true)
        assertTrue(entry.transition)
    }

    @Test
    fun delayedDispatchRestartsTheGlideAtThePresentedEntryPixel() {
        val mapper = RotationAimMapper(listOf(left, right), smooth = false)
        mapper.target(aim(-300.0, 0.0), 10_000_000)
        mapper.target(aim(300.0, 0.0), 20_000_000)
        val entry = mapper.target(aim(300.0, 0.0), 30_000_000)!!
        assertAim(entry, right, 0.0, 362.5, atEdge = true)
        for (i in 4..30) mapper.target(aim(300.0, 0.0), i * 10_000_000L)

        mapper.confirmEntry(entry, 300_000_000)
        val firstVisible = mapper.target(aim(300.0, 0.0), 310_000_000)!!
        assertEquals(right.display, firstVisible.display)
        assertTrue(firstVisible.point.x in 1.0..38.4)
    }

    @Test
    fun desktopCrossingStaysOnTheCurrentScreenIfWindowsPlacesTheOtherOnADifferentSide() {
        val source = left.copy(display = left.display.copy(left = 0, top = 0))
        val destination = right.copy(display = right.display.copy(left = -1280, top = 0))
        val mapper = RotationAimMapper(listOf(source, destination), smooth = false)

        mapper.target(aim(-400.0, 0.0), 10_000_000)
        assertAim(mapper.target(aim(200.0, 0.0), 20_000_000)!!, source, 1919.0, 580.0, atEdge = true)
        assertAim(mapper.target(aim(220.0, 0.0), 30_000_000)!!, source, 1919.0, 580.0, atEdge = true)
    }

    @Test
    fun backwardRayNeverReusesTheFilteredAimAndReacquisitionStartsFresh() {
        val mapper = RotationAimMapper(listOf(left, right), smooth = true)
        assertEquals(0, mapper.target(aim(-400.0, 0.0), 0)!!.display.id)
        assertNull(mapper.target(PointerRay(0.0, -1.0, 0.0), 10_000_000))
        assertNull(mapper.target(PointerRay(Double.NaN, 1.0, 0.0), 15_000_000))
        assertAim(mapper.target(aim(160.0, 35.0), 20_000_000)!!, right, 300.0, 450.0, atEdge = false)
    }

    @Test
    fun suppressesStationaryNoiseAndTracksFastAimBetterThanThePreviousFilter() {
        val mapper = RotationAimMapper(listOf(left), smooth = true)
        val previous = PointerFilter()
        val middle = 960.0
        var currentNoise = 0.0
        var previousNoise = 0.0
        for (i in 0..200) {
            val ray = aim(-480.0 + if (i % 2 == 0) 1.0 else -1.0, 0.0)
            val at = i * 10_000_000L
            val current = mapper.target(ray, at)!!.point.x
            val old = left.calibration.project(previous.update(ray, at))!!.x
            if (i > 100) {
                currentNoise += abs(current - middle)
                previousNoise += abs(old - middle)
            }
        }
        assertTrue("new=$currentNoise old=$previousNoise", currentNoise < previousNoise * 0.65)

        val newPosition = 1480.0
        val step = aim(-220.0, 0.0)
        var currentX = 0.0
        var previousX = 0.0
        for (i in 201..205) {
            val at = i * 10_000_000L
            currentX = mapper.target(step, at)!!.point.x
            previousX = left.calibration.project(previous.update(step, at))!!.x
        }
        assertTrue("new=$currentX old=$previousX", currentX > previousX + 25)
        assertTrue("new=$currentX target=$newPosition", abs(currentX - newPosition) < 80)
    }

    @Test
    fun gyroZeroHoldsAfterATurnWithoutCatchingUpToRotationVectorDriftOnResume() {
        val mapper = RotationAimMapper(listOf(left), smooth = true)
        for (i in 0..20) mapper.target(aim(-700.0 + i * 20.0, 0.0), i * 10_000_000L, angularSpeed = 0.7)
        for (i in 21..45) mapper.target(aim(-300.0 + (i - 20) * 0.08, 0.0), i * 10_000_000L, angularSpeed = 0.0)
        val held = mapper.target(aim(-297.92, 0.0), 460_000_000, angularSpeed = 0.0)!!
        for (i in 47..300) {
            val drift = aim(-300.0 + (i - 20) * 0.08, 0.0)
            assertEquals(held, mapper.target(drift, i * 10_000_000L, angularSpeed = 0.0))
        }
        val resumed = mapper.target(aim(-274.0, 0.0), 3_010_000_000, angularSpeed = 0.7)!!
        val change = resumed.point.x - held.point.x
        assertTrue("first real turn moved $change pixels", change in 0.1..12.0)
    }

    @Test
    fun deliberateSlowGyroMotionReleasesStationaryAnchor() {
        val mapper = RotationAimMapper(listOf(left), smooth = true)
        val held = (0..35).map { i ->
            mapper.target(aim(-480.0, 0.0), i * 10_000_000L, angularSpeed = 0.0)!!
        }.last()
        val angularSpeed = 0.20 * PI / 180
        val moved = (1..170).map { i ->
            val x = -480.0 + tan(angularSpeed * i * 0.01) * 1560.0
            mapper.target(aim(x, 0.0), (35 + i) * 10_000_000L, angularSpeed)!!
        }.last()
        assertTrue(moved.point.x - held.point.x > 8.0)
    }

    private fun monitor(display: PointerDisplay, left: Double, top: Double, size: Double): RotationAimDisplay {
        val corners = listOf(
            PointerPoint(24.0, 24.0),
            PointerPoint(display.width - 25.0, 24.0),
            PointerPoint(display.width - 25.0, display.height - 25.0),
            PointerPoint(24.0, display.height - 25.0),
        )
        val rays = corners.map { (x, y) -> aim(left + x * size, top + y * size) }
        return RotationAimDisplay(display, checkNotNull(PointerCalibration.fit(rays, corners)))
    }

    private fun aim(worldX: Double, worldY: Double) = checkNotNull(PointerRay(worldX, 1560.0, -worldY).unit())

    private fun assertAim(aim: RotationAim, screen: RotationAimDisplay, x: Double, y: Double, atEdge: Boolean) {
        assertEquals(screen.display, aim.display)
        assertEquals(x, aim.point.x, 0.001)
        assertEquals(y, aim.point.y, 0.001)
        assertEquals(atEdge, aim.atEdge)
    }
}
