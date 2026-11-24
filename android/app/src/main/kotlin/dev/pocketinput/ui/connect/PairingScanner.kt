package dev.pocketinput.ui.connect

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import dev.pocketinput.agent.PairingCode
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun PairingScanner(
    modifier: Modifier,
    onCode: (ByteArray) -> Boolean,
    onInvalidCode: () -> Unit,
    onUnavailable: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val previewView = remember(context) {
        PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    }
    val onDecoded = rememberUpdatedState(onCode)
    val onInvalid = rememberUpdatedState(onInvalidCode)
    val onCameraError = rememberUpdatedState(onUnavailable)

    DisposableEffect(previewView, lifecycle) {
        val running = AtomicBoolean(true)
        val sendingCode = AtomicBoolean(false)
        val reportedInvalid = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        val providerFuture = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        val decoder = QRCodeReader()

        analysis.setAnalyzer(executor) { image ->
            try {
                if (!running.get() || sendingCode.get()) return@setAnalyzer
                val text = decodeImage(image, decoder) ?: return@setAnalyzer
                val key = PairingCode.fromQr(text)
                if (key == null) {
                    if (reportedInvalid.compareAndSet(false, true)) {
                        main.execute { if (running.get()) onInvalid.value() }
                    }
                } else if (sendingCode.compareAndSet(false, true)) {
                    main.execute {
                        try {
                            if (!running.get() || !lifecycle.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                                !onDecoded.value(key)
                            ) sendingCode.set(false)
                        } finally {
                            key.fill(0)
                        }
                    }
                } else {
                    key.fill(0)
                }
            } finally {
                image.close()
            }
        }

        providerFuture.addListener({
            if (running.get()) {
                try {
                    val camera = providerFuture.get()
                    provider = camera
                    val selector = if (camera.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    } else {
                        CameraSelector.DEFAULT_FRONT_CAMERA
                    }
                    camera.bindToLifecycle(lifecycle, selector, preview, analysis)
                } catch (_: Exception) {
                    onCameraError.value()
                }
            }
        }, main)

        onDispose {
            running.set(false)
            analysis.clearAnalyzer()
            provider?.unbind(preview, analysis)
            executor.shutdown()
        }
    }

    AndroidView(factory = { previewView }, modifier = modifier)
}

private fun decodeImage(image: ImageProxy, decoder: QRCodeReader): String? {
    val width = image.width
    val height = image.height
    val luminance = image.planes.firstOrNull() ?: return null
    val source = luminance.buffer.duplicate()
    val start = source.position()
    val rowStride = luminance.rowStride
    val pixelStride = luminance.pixelStride
    if (width <= 0 || height <= 0 || start.toLong() + (height - 1L) * rowStride +
        (width - 1L) * pixelStride >= source.limit()
    ) return null
    val pixels = ByteArray(width * height)
    if (pixelStride == 1) {
        for (row in 0 until height) {
            source.position(start + row * rowStride)
            source.get(pixels, row * width, width)
        }
    } else {
        for (row in 0 until height) {
            for (column in 0 until width) {
                pixels[row * width + column] = source.get(start + row * rowStride + column * pixelStride)
            }
        }
    }
    val luma = PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
    return try {
        decoder.decode(BinaryBitmap(HybridBinarizer(luma))).text
    } catch (_: ReaderException) {
        null
    } finally {
        decoder.reset()
    }
}
