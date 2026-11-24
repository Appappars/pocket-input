package dev.pocketinput.ui.pointer.optical

import android.content.Context
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.View
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.TransformExperimental
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Composable
internal fun OpticalCamera(
    permissionGranted: Boolean,
    onStatus: (OpticalCameraStatus) -> Unit,
    onObservation: (OpticalObservation) -> Unit,
    modifier: Modifier = Modifier,
    refresh: Int = 0,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val reportStatus by rememberUpdatedState(onStatus)
    val reportObservation by rememberUpdatedState(onObservation)

    if (!permissionGranted) {
        LaunchedEffect(Unit) { reportStatus(OpticalCameraStatus.NEEDS_PERMISSION) }
        return
    }

    val view = remember(context, refresh) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    DisposableEffect(view, lifecycle) {
        val stream = OpticalCameraStream(context, view, lifecycle, { reportStatus(it) }, { reportObservation(it) })
        stream.start()
        onDispose { stream.close() }
    }
    key(view) {
        AndroidView(factory = { view }, modifier = modifier)
    }
}

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class, TransformExperimental::class)
private class OpticalCameraStream(
    private val context: Context,
    private val view: PreviewView,
    private val lifecycle: LifecycleOwner,
    private val onStatus: (OpticalCameraStatus) -> Unit,
    private val onObservation: (OpticalObservation) -> Unit,
) {
    private data class Viewport(val width: Int, val height: Int, val rotation: Int)
    private data class Sample(
        val token: Any,
        val epoch: Any,
        val timestampNanos: Long,
        val width: Int,
        val height: Int,
        val points: List<OpticalPoint>?,
        val transform: OutputTransform?,
        val intrinsics: OpticalIntrinsics?,
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val main = ContextCompat.getMainExecutor(context)
    private val sourceTransform = ImageProxyTransformFactory()
    private val posted = AtomicBoolean()
    private val latest = AtomicReference<Sample?>()
    private var provider: ProcessCameraProvider? = null
    private var viewport: Viewport? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var cameraState: LiveData<CameraState>? = null
    private var lastStatus: OpticalCameraStatus? = null
    private var closed = false
    @Volatile private var resumed = false
    @Volatile private var currentToken: Any? = null
    @Volatile private var epoch: Any = Any()

    private val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> {
                resumed = true
                report(OpticalCameraStatus.STARTING)
                bindPreview()
            }
            Lifecycle.Event.ON_PAUSE -> {
                resumed = false
                epoch = Any()
                unbindPreview()
            }
            Lifecycle.Event.ON_DESTROY -> close()
            else -> Unit
        }
    }
    private val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> bindPreview() }
    private val onCameraState = Observer<CameraState> { state ->
        if (!closed && resumed && state.error != null) report(OpticalCameraStatus.CAMERA_ERROR)
    }

    fun start() {
        if (lifecycle.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            report(OpticalCameraStatus.CAMERA_ERROR)
            close()
            return
        }
        report(OpticalCameraStatus.STARTING)
        view.addOnLayoutChangeListener(onLayout)
        lifecycle.lifecycle.addObserver(observer)

        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!closed) {
                try {
                    provider = future.get()
                    bindPreview()
                } catch (_: Exception) {
                    report(OpticalCameraStatus.CAMERA_ERROR)
                }
            }
        }, main)
    }

    private fun bindPreview() {
        val cameraProvider = provider ?: return
        val crop = view.viewPort ?: return
        val target = Viewport(view.width, view.height, view.display?.rotation ?: Surface.ROTATION_0)
        if (closed || !resumed || target == viewport) return
        unbindPreview()
        viewport = target
        report(OpticalCameraStatus.STARTING)
        val token = Any()
        currentToken = token
        val look = Preview.Builder().setTargetRotation(target.rotation).build()
        look.setSurfaceProvider(view.surfaceProvider)
        val lens = OpticalLensEstimator(context)
        val analysisBuilder = ImageAnalysis.Builder()
            .setTargetRotation(target.rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
            ).build())
        Camera2Interop.Extender(analysisBuilder).setSessionCaptureCallback(lens)
        val read = analysisBuilder.build()
        val detector = OpticalMarkerDetector()
        val luminance = OpticalLuminance()
        read.setAnalyzer(executor) { image ->
            try {
                if (resumed && currentToken === token) {
                    val moment = SystemClock.elapsedRealtimeNanos()
                    val activeEpoch = epoch
                    val found = luminance.read(image)?.let { detector.detect(it, image.width, image.height) }
                    val cropRect = image.cropRect
                    val visible = found?.takeIf { points ->
                        points.all { it.x >= cropRect.left && it.x < cropRect.right &&
                            it.y >= cropRect.top && it.y < cropRect.bottom }
                    }
                    val source = visible?.let { runCatching { sourceTransform.getOutputTransform(image) }.getOrNull() }
                    latest.set(Sample(
                        token, activeEpoch, moment, image.width, image.height, visible, source,
                        visible?.let { lens.estimate(image) },
                    ))
                    deliver()
                }
            } finally {
                image.close()
            }
        }
        preview = look
        analysis = read
        try {
            val group = UseCaseGroup.Builder().setViewPort(crop).addUseCase(look).addUseCase(read).build()
            val camera = cameraProvider.bindToLifecycle(lifecycle, CameraSelector.DEFAULT_BACK_CAMERA, group)
            lens.configure(camera.cameraInfo)
            cameraState = camera.cameraInfo.cameraState.also { it.observe(lifecycle, onCameraState) }
        } catch (_: Exception) {
            unbindPreview()
            report(OpticalCameraStatus.CAMERA_ERROR)
        }
    }

    private fun deliver() {
        if (!posted.compareAndSet(false, true)) return
        main.execute {
            val sample = latest.getAndSet(null)
            if (sample != null && resumed && !closed && sample.token === currentToken && sample.epoch === epoch) {
                val points = sample.points
                if (points != null) {
                    val transform = sample.transform?.let { mapToPreview(it, sample.width, sample.height) }
                    report(OpticalCameraStatus.FOUND)
                    onObservation(OpticalObservation(
                        sample.timestampNanos, sample.width, sample.height, points, transform, sample.intrinsics,
                    ))
                } else report(OpticalCameraStatus.SEARCHING)
            }
            posted.set(false)
            if (latest.get() != null) deliver()
        }
    }

    private fun mapToPreview(source: OutputTransform, width: Int, height: Int): OpticalPreviewTransform? {
        val target = view.outputTransform ?: return null
        val w = view.width.toDouble()
        val h = view.height.toDouble()
        if (w <= 0 || h <= 0) return null
        val basis = floatArrayOf(0f, 0f, width.toFloat(), 0f, 0f, height.toFloat())
        CoordinateTransform(source, target).mapPoints(basis)
        if (!basis.all(Float::isFinite)) return null
        return OpticalPreviewTransform(
            (basis[2] - basis[0]) / (w * width), (basis[4] - basis[0]) / (w * height), basis[0] / w,
            (basis[3] - basis[1]) / (h * width), (basis[5] - basis[1]) / (h * height), basis[1] / h,
        )
    }

    private fun unbindPreview() {
        currentToken = null
        latest.set(null)
        cameraState?.removeObserver(onCameraState)
        cameraState = null
        analysis?.clearAnalyzer()
        val cases = listOfNotNull(preview, analysis)
        if (cases.isNotEmpty()) provider?.unbind(*cases.toTypedArray())
        preview = null
        analysis = null
        viewport = null
    }

    fun close() {
        if (closed) return
        closed = true
        resumed = false
        view.removeOnLayoutChangeListener(onLayout)
        lifecycle.lifecycle.removeObserver(observer)
        unbindPreview()
        executor.shutdown()
    }

    private fun report(status: OpticalCameraStatus) {
        if (lastStatus == status) return
        lastStatus = status
        onStatus(status)
    }
}

private class OpticalLuminance {
    private var pixels = ByteArray(0)

    fun read(image: ImageProxy): ByteArray? {
        val width = image.width
        val height = image.height
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer.duplicate()
        val start = buffer.position()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val size = width.toLong() * height
        if (width <= 0 || height <= 0 || size > Int.MAX_VALUE || rowStride <= 0 || pixelStride <= 0 ||
            start.toLong() + (height - 1L) * rowStride + (width - 1L) * pixelStride >= buffer.limit()
        ) return null
        if (pixels.size < size) pixels = ByteArray(size.toInt())
        for (row in 0 until height) {
            val offset = start + row * rowStride
            if (pixelStride == 1) {
                buffer.position(offset)
                buffer.get(pixels, row * width, width)
            } else {
                for (column in 0 until width) {
                    pixels[row * width + column] = buffer.get(offset + column * pixelStride)
                }
            }
        }
        return pixels
    }
}
