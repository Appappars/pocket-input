package dev.pocketinput.ui.pointer.spatial

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.google.ar.core.ArCoreApk
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay

internal enum class SpatialCameraStatus {
    CHECKING,
    INSTALL_REQUIRED,
    UNSUPPORTED,
    NEEDS_PERMISSION,
    STARTING,
    SEARCHING,
    TRACKING,
    TRACKING_LOST,
    ERROR,
}

internal data class SpatialPose(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
)

internal data class SpatialFrame(
    val timestampNanos: Long,
    val camera: SpatialPose,
    val marker: SpatialPose?,
    val extentXMetres: Float,
    val extentZMetres: Float,
    val acquisitionId: Long = 0,
    val cameraRayX: Float = 0f,
    val cameraRayY: Float = 0f,
)

@Composable
internal fun SpatialCamera(
    marker: Bitmap,
    permissionGranted: Boolean,
    acquisitionId: Long,
    onStatus: (SpatialCameraStatus) -> Unit,
    onFrame: (SpatialFrame) -> Unit,
    modifier: Modifier = Modifier,
    refreshInstall: Int = 0,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reportStatus by rememberUpdatedState(onStatus)
    val reportFrame by rememberUpdatedState(onFrame)
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var installed by remember(activity, refreshInstall) { mutableStateOf(false) }
    var requestedFor by remember(activity) { mutableStateOf<Int?>(null) }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(activity, permissionGranted, resumed, refreshInstall) {
        when {
            !permissionGranted -> reportStatus(SpatialCameraStatus.NEEDS_PERMISSION)
            activity == null -> reportStatus(SpatialCameraStatus.ERROR)
            resumed && !installed -> {
                reportStatus(SpatialCameraStatus.CHECKING)
                val service = ArCoreApk.getInstance()
                try {
                    val availability = checkSpatialCameraAvailability(activity)
                    when {
                        availability == ArCoreApk.Availability.SUPPORTED_INSTALLED ||
                            (availability.isSupported && refreshInstall > 0) -> {
                            val mayPrompt = refreshInstall > 0 && requestedFor != refreshInstall
                            requestedFor = refreshInstall
                            installed = service.requestInstall(activity, mayPrompt) == ArCoreApk.InstallStatus.INSTALLED
                            if (!installed) reportStatus(SpatialCameraStatus.INSTALL_REQUIRED)
                        }
                        availability.isSupported -> reportStatus(SpatialCameraStatus.INSTALL_REQUIRED)
                        availability == ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE ->
                            reportStatus(SpatialCameraStatus.UNSUPPORTED)
                        else -> reportStatus(SpatialCameraStatus.ERROR)
                    }
                } catch (_: UnavailableUserDeclinedInstallationException) {
                    reportStatus(SpatialCameraStatus.INSTALL_REQUIRED)
                } catch (_: UnavailableDeviceNotCompatibleException) {
                    reportStatus(SpatialCameraStatus.UNSUPPORTED)
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    reportStatus(SpatialCameraStatus.ERROR)
                }
            }
        }
    }

    if (!installed || !permissionGranted || activity == null) return
    val view = remember(activity, marker, refreshInstall) {
        SpatialCameraView(activity, marker, acquisitionId, { reportStatus(it) }, { reportFrame(it) })
    }
    SideEffect { view.selectAcquisition(acquisitionId) }
    DisposableEffect(view, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> view.resumeCapture()
                Lifecycle.Event.ON_PAUSE -> view.pauseCapture()
                Lifecycle.Event.ON_DESTROY -> view.release()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            view.release()
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
}

internal suspend fun checkSpatialCameraAvailability(context: Context): ArCoreApk.Availability {
    val service = ArCoreApk.getInstance()
    var availability = service.checkAvailability(context)
    var checks = 0
    while (availability.isTransient && checks++ < 24) {
        delay(250)
        availability = service.checkAvailability(context)
    }
    return availability
}

internal fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private class SpatialCameraView(
    context: Context,
    marker: Bitmap,
    startingAcquisition: Long,
    onStatus: (SpatialCameraStatus) -> Unit,
    onFrame: (SpatialFrame) -> Unit,
) : GLSurfaceView(context) {
    private val delivery = SpatialCameraDelivery(startingAcquisition, onStatus, onFrame)
    private val camera = SpatialCameraRenderer(context.applicationContext, marker, delivery) { display?.rotation ?: 0 }
    private var resumed = false
    private var released = false

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        setRenderer(camera)
    }

    fun resumeCapture() {
        if (released || resumed) return
        resumed = true
        delivery.activate()
        onResume()
    }

    fun pauseCapture() {
        if (!resumed) return
        resumed = false
        delivery.deactivate()
        onPause()
        camera.pause()
    }

    fun selectAcquisition(id: Long) = delivery.selectAcquisition(id)

    fun release() {
        if (released) return
        pauseCapture()
        released = true
        camera.release()
    }
}

internal class SpatialCameraDelivery(
    initialAcquisition: Long,
    private val onStatus: (SpatialCameraStatus) -> Unit,
    private val onFrame: (SpatialFrame) -> Unit,
) {
    data class Request(val active: Boolean, val acquisition: Long)

    private data class Update(
        val request: Request,
        val status: SpatialCameraStatus,
        val frame: SpatialFrame?,
    )

    private val main = Handler(Looper.getMainLooper())
    private val pending = AtomicReference<Update?>()
    private val scheduled = AtomicBoolean()
    private var lastStatus: SpatialCameraStatus? = null

    @Volatile
    var request: Request = Request(false, initialAcquisition)
        private set

    fun activate() {
        request = request.copy(active = true)
        report(SpatialCameraStatus.STARTING)
    }

    fun deactivate() {
        request = request.copy(active = false)
        pending.set(null)
        report(SpatialCameraStatus.TRACKING_LOST)
    }

    fun selectAcquisition(id: Long) {
        if (request.acquisition == id) return
        request = request.copy(acquisition = id)
        pending.set(null)
        if (request.active) report(SpatialCameraStatus.SEARCHING)
    }

    fun publish(request: Request, status: SpatialCameraStatus, frame: SpatialFrame? = null) {
        if (this.request !== request || !request.active) return
        pending.set(Update(request, status, frame))
        schedule()
    }

    private fun schedule() {
        if (!scheduled.compareAndSet(false, true)) return
        main.post {
            val update = pending.getAndSet(null)
            if (update != null && request === update.request && request.active) {
                report(update.status)
                if (request === update.request) update.frame?.let(onFrame)
            }
            scheduled.set(false)
            if (pending.get() != null) schedule()
        }
    }

    private fun report(status: SpatialCameraStatus) {
        if (status == lastStatus) return
        lastStatus = status
        onStatus(status)
    }
}
