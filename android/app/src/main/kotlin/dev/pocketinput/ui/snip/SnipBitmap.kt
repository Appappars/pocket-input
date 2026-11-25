package dev.pocketinput.ui.snip

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun decodeSnipBitmap(file: File, maxEdge: Int, maxPixels: Int = maxEdge * maxEdge): Bitmap =
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        val width = info.size.width
        val height = info.size.height
        val edgeRatio = maxEdge.toDouble() / maxOf(width, height)
        val areaRatio = sqrt(maxPixels.toDouble() / (width.toLong() * height))
        val ratio = minOf(edgeRatio, areaRatio)
        if (ratio < 1.0) {
            decoder.setTargetSize(
                (width * ratio).roundToInt().coerceAtLeast(1),
                (height * ratio).roundToInt().coerceAtLeast(1),
            )
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
