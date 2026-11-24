package dev.pocketinput.ui.pointer.optical

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.decoder.Decoder
import com.google.zxing.qrcode.decoder.QRCodeDecoderMetaData
import com.google.zxing.qrcode.detector.Detector

internal enum class OpticalCameraStatus { NEEDS_PERMISSION, STARTING, SEARCHING, FOUND, CAMERA_ERROR }

internal data class OpticalPoint(val x: Double, val y: Double)

internal data class OpticalPreviewTransform(
    val xx: Double,
    val xy: Double,
    val offsetX: Double,
    val yx: Double,
    val yy: Double,
    val offsetY: Double,
) {
    fun map(point: OpticalPoint) = OpticalPoint(
        xx * point.x + xy * point.y + offsetX,
        yx * point.x + yy * point.y + offsetY,
    )
}

internal data class OpticalIntrinsics(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val estimated: Boolean = false,
)

internal data class OpticalObservation(
    val timestampNanos: Long,
    val width: Int,
    val height: Int,
    // Coordinates in the unrotated Y buffer, in ZXing order.
    val points: List<OpticalPoint>,
    val previewTransform: OpticalPreviewTransform?,
    val intrinsics: OpticalIntrinsics?,
)

internal const val OPTICAL_MARKER_PAYLOAD = "PocketInput:monitor:v1"

internal class OpticalMarkerDetector {
    private val decoder = Decoder()

    fun detect(pixels: ByteArray, width: Int, height: Int): List<OpticalPoint>? {
        if (width <= 0 || height <= 0 || width.toLong() * height > pixels.size) return null
        val source = PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        return try {
            val qr = Detector(bitmap.blackMatrix).detect(HINTS)
            if (qr.bits.width != GRID_SIZE || qr.bits.height != GRID_SIZE || qr.points.size != 4) return null

            val decoded = decoder.decode(qr.bits)
            val metadata = decoded.other as? QRCodeDecoderMetaData
            if (decoded.text != OPTICAL_MARKER_PAYLOAD || metadata?.isMirrored == true) return null

            val points = qr.points.map { OpticalPoint(it.x.toDouble(), it.y.toDouble()) }
            points.takeIf {
                it.all { point -> point.x in 0.0..<width.toDouble() && point.y in 0.0..<height.toDouble() } &&
                    isConvexClockwise(it)
            }
        } catch (_: ReaderException) {
            null
        }
    }

    private fun isConvexClockwise(points: List<OpticalPoint>) = points.indices.all { index ->
        val a = points[index]
        val b = points[(index + 1) % points.size]
        val c = points[(index + 2) % points.size]
        (b.x - a.x) * (c.y - b.y) > (b.y - a.y) * (c.x - b.x)
    }

    private companion object {
        const val GRID_SIZE = 25
        val HINTS = mapOf(DecodeHintType.TRY_HARDER to true)
    }
}
