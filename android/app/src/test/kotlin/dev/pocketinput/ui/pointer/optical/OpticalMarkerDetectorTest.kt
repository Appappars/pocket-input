package dev.pocketinput.ui.pointer.optical

import dev.pocketinput.ui.pointer.PointerDisplay
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class OpticalMarkerDetectorTest {
    private val detector = OpticalMarkerDetector()

    @Test
    fun actualVersionTwoMarkerHasFourOrderedPatternCenters() {
        val points = detector.detect(generate(), SIDE, SIDE)
        assertNotNull(points)
        val expected = listOf(
            OpticalPoint(75.0, 255.0),
            OpticalPoint(75.0, 75.0),
            OpticalPoint(255.0, 75.0),
            OpticalPoint(225.0, 225.0),
        )
        assertEquals(4, points!!.size)
        expected.zip(points).forEach { (wanted, observed) ->
            assertEquals(wanted.x, observed.x, 1.0)
            assertEquals(wanted.y, observed.y, 1.0)
        }
    }

    @Test
    fun unrelatedPayloadWrongVersionAndMirroredMarkerAreIgnored() {
        assertNull(detector.detect(generate(payload = "pocketinput:pair:v1:fake"), SIDE, SIDE))
        assertNull(detector.detect(generate(version = 3), SIDE, SIDE))
        val marker = generate()
        val mirrored = ByteArray(marker.size) { index ->
            marker[index / SIDE * SIDE + (SIDE - 1 - index % SIDE)]
        }
        assertNull(detector.detect(mirrored, SIDE, SIDE))
    }

    @Test
    fun finderPatternsAloneCannotSupplyAScreenHomography() {
        val pixels = generate()
        for (y in 200 until 250) {
            pixels.fill(0xff.toByte(), y * SIDE + 200, y * SIDE + 250)
        }
        assertNull(detector.detect(pixels, SIDE, SIDE))
    }

    @Test
    fun windowsRendererFeedsThePhoneDetectorAndMonitorProjection() {
        val python = System.getenv("POCKETINPUT_TEST_PYTHON")
        assumeTrue("Set POCKETINPUT_TEST_PYTHON to test the Windows renderer", !python.isNullOrBlank())
        val side = 432
        val process = ProcessBuilder(
            checkNotNull(python), "-B", "-c",
            "import sys; from pocketinput.optical_marker import optical_image; " +
                "sys.stdout.buffer.write(optical_image(432).convert('L').tobytes())",
        ).start()
        try {
            val raster = process.inputStream.use { it.readNBytes(side * side) }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(process.errorStream.bufferedReader().use { it.readText() }, 0, process.exitValue())
            val points = checkNotNull(detector.detect(raster, side, side))
            val transform = OpticalPreviewTransform(1.0 / side, 0.0, 0.0, 0.0, 1.0 / side, 0.0)
            val observation = OpticalObservation(0, side, side, points, transform, null)
            val outline = checkNotNull(readOpticalScreen(observation, PointerDisplay(1920, 1080, 0, true))?.outline)
            assertEquals(-744.0 / side, outline[0].x, 0.02)
            assertEquals(-324.0 / side, outline[0].y, 0.02)
            assertEquals(1920.0 / side, outline[1].x - outline[0].x, 0.02)
            assertEquals(1080.0 / side, outline[3].y - outline[0].y, 0.02)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun generate(payload: String = OPTICAL_MARKER_PAYLOAD, version: Int = 2): ByteArray {
        val qr = QRCodeWriter().encode(
            payload, BarcodeFormat.QR_CODE, SIDE, SIDE,
            mapOf(EncodeHintType.QR_VERSION to version, EncodeHintType.MARGIN to 4),
        )
        return ByteArray(SIDE * SIDE) { index ->
            if (qr[index % SIDE, index / SIDE]) 0 else 0xff.toByte()
        }
    }

    private companion object { const val SIDE = 330 }
}
