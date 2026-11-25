package dev.pocketinput.ui.pointer.spatial

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.ar.core.ArCoreApk
import dev.pocketinput.R
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.ui.pointer.PointerAim
import dev.pocketinput.ui.pointer.PointerDisplay
import dev.pocketinput.ui.pointer.PointerFeedback
import dev.pocketinput.ui.pointer.PointerGeometry
import dev.pocketinput.ui.pointer.PointerMotion
import dev.pocketinput.ui.pointer.PointerStatus
import dev.pocketinput.ui.pointer.SpatialPointerScreen
import dev.pocketinput.ui.pointer.SpatialPointerStatus
import dev.pocketinput.ui.pointer.trackingStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private enum class SpatialPhase { IDLE, FINDING_MARKER, WAITING_ACK, ACTIVE }

@Composable
internal fun SpatialPointerRoute(
    transport: RoutedInput,
    geometry: PointerGeometry?,
    onCalibrated: () -> Unit,
    onOpenOptical: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val displays = geometry?.takeIf { it.spatialPointer }?.displays.orEmpty().filter { spatialMarkerSide(it) >= 80 }
    var selected by remember(geometry?.sessionId) { mutableStateOf<Int?>(null) }
    val display = displays.firstOrNull { it.id == selected } ?: displays.firstOrNull { it.primary }
        ?: displays.firstOrNull()
    if (geometry == null || display == null) {
        SpatialPointerScreen(
            status = SpatialPointerStatus.WINDOWS_UNAVAILABLE, preview = null,
            displays = emptyList(), selectedDisplay = null, onSelectDisplay = {},
            canClick = false, onStart = {}, onClick = {}, onBack = onClose,
            onRequestPermission = {}, onInstall = {}, onCancelCalibration = {},
        )
    } else {
        key(geometry.sessionId, display) {
            ConnectedSpatialPointer(transport, geometry, displays, display, { selected = it }, onCalibrated, onOpenOptical, onClose)
        }
    }
}

@Composable
private fun ConnectedSpatialPointer(
    transport: RoutedInput,
    geometry: PointerGeometry,
    displays: List<PointerDisplay>,
    display: PointerDisplay,
    onSelectDisplay: (Int) -> Unit,
    onCalibrated: () -> Unit,
    onOpenOptical: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun cameraPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var permission by remember { mutableStateOf(cameraPermission()) }
    var permissionRequested by remember { mutableStateOf(false) }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permission = it }
    val bitmap = remember(context.resources) { BitmapFactory.decodeResource(context.resources, R.drawable.spatial_marker) }
    var installRequest by remember { mutableStateOf(0) }
    var acquisition by remember { mutableStateOf(0L) }
    var cameraStatus by remember { mutableStateOf(SpatialCameraStatus.CHECKING) }
    var availability by remember { mutableStateOf<ArCoreApk.Availability?>(null) }
    var phase by remember { mutableStateOf(SpatialPhase.IDLE) }
    var timedOut by remember { mutableStateOf(false) }
    var previousAccepted by remember { mutableStateOf(0L) }
    var aimStatus by remember { mutableStateOf(SpatialPointerStatus.TRACKING_PAUSED) }
    var canClick by remember { mutableStateOf(false) }
    val motion = remember(acquisition, phase) { PointerMotion() }
    val latestGeometry by rememberUpdatedState(geometry)
    val finished by rememberUpdatedState(onCalibrated)
    fun connected() = transport.link.sessionId == geometry.sessionId

    LaunchedEffect(permission, installRequest) {
        if (!permission) {
            availability = null
            availability = try {
                checkSpatialCameraAvailability(context)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ArCoreApk.Availability.UNKNOWN_ERROR
            }
        }
    }

    fun stopCalibration() {
        if ((phase == SpatialPhase.FINDING_MARKER || phase == SpatialPhase.WAITING_ACK) && connected()) {
            transport.endCalibration(1, 0)
        }
        phase = SpatialPhase.IDLE
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> permission = cameraPermission()
                Lifecycle.Event.ON_PAUSE -> {
                    canClick = false
                    if (phase == SpatialPhase.FINDING_MARKER || phase == SpatialPhase.WAITING_ACK) {
                        phase = SpatialPhase.IDLE
                    }
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val onDisposeCalibration by rememberUpdatedState { stopCalibration() }
    DisposableEffect(Unit) { onDispose { onDisposeCalibration() } }

    LaunchedEffect(phase, geometry.calibrationAccepted) {
        if (phase == SpatialPhase.WAITING_ACK && geometry.calibrationAccepted > previousAccepted) {
            phase = SpatialPhase.ACTIVE
        }
    }
    LaunchedEffect(phase) {
        when (phase) {
            SpatialPhase.FINDING_MARKER -> delay(80_000)
            SpatialPhase.WAITING_ACK -> delay(5_000)
            else -> return@LaunchedEffect
        }
        stopCalibration()
        timedOut = true
    }
    LaunchedEffect(cameraStatus) {
        if (cameraStatus == SpatialCameraStatus.ERROR || cameraStatus == SpatialCameraStatus.UNSUPPORTED) stopCalibration()
    }
    LaunchedEffect(phase, motion, cameraStatus) {
        while (phase == SpatialPhase.ACTIVE) {
            val link = latestGeometry
            motion.observeReceipt(link.appliedAtNanos)
            canClick = cameraStatus == SpatialCameraStatus.TRACKING && motion.clickPosition() != null
            aimStatus = when {
                cameraStatus != SpatialCameraStatus.TRACKING -> SpatialPointerStatus.TRACKING_PAUSED
                motion.aim == PointerAim.OUTSIDE -> SpatialPointerStatus.OUTSIDE
                !canClick -> SpatialPointerStatus.TRACKING_PAUSED
                else -> when (trackingStatus(link, motion.aim, motion.awaitingReceiptSince, System.nanoTime())) {
                    PointerStatus.WORKING -> SpatialPointerStatus.WINDOWS_CONFIRMED
                    PointerStatus.NO_RECEIPT, PointerStatus.REJECTED -> SpatialPointerStatus.WINDOWS_NO_RECEIPT
                    else -> SpatialPointerStatus.SENDING
                }
            }
            delay(100)
        }
        canClick = false
    }

    val status = when {
        !permission && availability == ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> SpatialPointerStatus.UNSUPPORTED
        !permission && availability == null -> SpatialPointerStatus.CHECKING
        !permission && availability?.isSupported == false -> SpatialPointerStatus.CAMERA_ERROR
        !permission -> SpatialPointerStatus.PERMISSION_REQUIRED
        cameraStatus == SpatialCameraStatus.INSTALL_REQUIRED -> SpatialPointerStatus.INSTALL_REQUIRED
        cameraStatus == SpatialCameraStatus.UNSUPPORTED -> SpatialPointerStatus.UNSUPPORTED
        cameraStatus == SpatialCameraStatus.ERROR -> SpatialPointerStatus.CAMERA_ERROR
        phase == SpatialPhase.WAITING_ACK -> SpatialPointerStatus.WAITING_FOR_CONFIRMATION
        phase == SpatialPhase.FINDING_MARKER -> if (geometry.feedback == PointerFeedback.CALIBRATING) {
            SpatialPointerStatus.SCANNING_TARGET
        } else SpatialPointerStatus.WAITING_FOR_TARGET
        phase == SpatialPhase.ACTIVE -> aimStatus
        cameraStatus == SpatialCameraStatus.CHECKING || cameraStatus == SpatialCameraStatus.STARTING ->
            SpatialPointerStatus.CHECKING
        timedOut -> SpatialPointerStatus.CALIBRATION_TIMEOUT
        else -> SpatialPointerStatus.IDLE
    }
    SpatialPointerScreen(
        status = status, displays = displays, selectedDisplay = display, onSelectDisplay = onSelectDisplay,
        canClick = phase == SpatialPhase.ACTIVE && canClick, onBack = onClose,
        onOpenOptical = onOpenOptical,
        onStart = {
            if ((phase == SpatialPhase.IDLE || phase == SpatialPhase.ACTIVE) && connected() &&
                geometry.feedback != PointerFeedback.CALIBRATING && transport.beginCalibration(2, display.id)
            ) {
                timedOut = false
                acquisition++
                phase = SpatialPhase.FINDING_MARKER
            }
        },
        onCancelCalibration = { stopCalibration() },
        onClick = {
            if (phase == SpatialPhase.ACTIVE && cameraStatus == SpatialCameraStatus.TRACKING && connected()) {
                motion.clickPosition()?.let { (x, y) -> transport.pointerClick(x, y, display.id) }
            }
        },
        onRequestPermission = {
            val activity = context.findActivity()
            if (permissionRequested && activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
            ) {
                val uri = Uri.fromParts("package", context.packageName, null)
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
            } else {
                permissionRequested = true
                requestPermission.launch(Manifest.permission.CAMERA)
            }
        },
        onInstall = { installRequest++ },
        preview = if (!permission || status == SpatialPointerStatus.UNSUPPORTED) null else { modifier ->
            SpatialCamera(
                bitmap, permission, acquisition,
                onStatus = { cameraStatus = it },
                onFrame = { frame ->
                    val now = SystemClock.elapsedRealtimeNanos()
                    if (connected() && frame.acquisitionId == acquisition && now - frame.timestampNanos in 0..120_000_000) when (phase) {
                        SpatialPhase.FINDING_MARKER -> {
                            val current = latestGeometry
                            if (current.feedback == PointerFeedback.CALIBRATING && frame.marker != null &&
                                transport.endCalibration(0, 0)
                            ) {
                                finished()
                                previousAccepted = current.calibrationAccepted
                                phase = SpatialPhase.WAITING_ACK
                            }
                        }
                        SpatialPhase.ACTIVE -> {
                            motion.offer(projectSpatialPointer(frame, display), frame.timestampNanos, display,
                                transport::absoluteMotion)
                        }
                        else -> Unit
                    }
                },
                modifier = modifier, refreshInstall = installRequest,
            )
        },
    )
}
