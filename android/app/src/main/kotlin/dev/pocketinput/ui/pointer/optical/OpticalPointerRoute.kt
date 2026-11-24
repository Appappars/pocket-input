package dev.pocketinput.ui.pointer.optical

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.pocketinput.R
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.ui.pointer.PointerDisplay
import dev.pocketinput.ui.pointer.PointerDisplayChooser
import dev.pocketinput.ui.pointer.PointerFeedback
import dev.pocketinput.ui.pointer.PointerGeometry
import dev.pocketinput.ui.pointer.spatial.findActivity
import dev.pocketinput.ui.pointer.spatial.spatialMarkerSide
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
internal fun OpticalPointerRoute(transport: RoutedInput, geometry: PointerGeometry?, onClose: () -> Unit) {
    val displays = geometry?.takeIf { it.opticalReference }?.displays.orEmpty().filter { spatialMarkerSide(it) >= 80 }
    var selected by remember(geometry?.sessionId) { mutableStateOf<Int?>(null) }
    val display = displays.firstOrNull { it.id == selected } ?: displays.firstOrNull { it.primary } ?: displays.firstOrNull()
    BackHandler(onBack = onClose)
    Surface {
        BoxWithConstraints(Modifier.fillMaxSize().padding(20.dp)) {
            val cameraHeight = minOf(maxWidth, maxHeight * 0.58f).coerceAtLeast(136.dp)
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.optical_pointer_title), Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = onClose) { Text(stringResource(R.string.pointer_back)) }
                }
                if (geometry == null || display == null) {
                    Text(stringResource(R.string.optical_pointer_no_link))
                } else key(geometry.sessionId, display.id) {
                    OpticalPointerControls(transport, geometry, displays, display, { selected = it }, Modifier.height(cameraHeight))
                }
            }
        }
    }
}

@Composable
private fun OpticalPointerControls(
    transport: RoutedInput,
    geometry: PointerGeometry,
    displays: List<PointerDisplay>,
    display: PointerDisplay,
    chooseDisplay: (Int) -> Unit,
    previewSize: Modifier,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun checkPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var permission by remember { mutableStateOf(checkPermission()) }
    var asked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permission = it }
    var cameraStatus by remember { mutableStateOf(OpticalCameraStatus.STARTING) }
    var refresh by remember { mutableStateOf(0) }
    var requested by remember { mutableStateOf(false) }
    var seenOnPc by remember { mutableStateOf(false) }
    var expired by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf<OpticalScreenReading?>(null) }
    var lastObservation by remember { mutableStateOf(0L) }
    val latestGeometry by rememberUpdatedState(geometry)

    fun connected() = transport.link.sessionId == geometry.sessionId
    fun end() {
        if (requested && connected()) transport.endCalibration(1, 0)
        requested = false
        seenOnPc = false
        reading = null
    }
    val release by rememberUpdatedState { end() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permission = checkPermission()
            if (event == Lifecycle.Event.ON_PAUSE) release()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            release()
        }
    }
    LaunchedEffect(requested, geometry.feedback) {
        if (!requested) return@LaunchedEffect
        if (geometry.feedback == PointerFeedback.CALIBRATING) {
            seenOnPc = true
        } else if (seenOnPc) {
            end()
            expired = true
        }
    }
    LaunchedEffect(requested, seenOnPc, permission, cameraStatus == OpticalCameraStatus.CAMERA_ERROR) {
        if (!requested) return@LaunchedEffect
        if (!permission || cameraStatus == OpticalCameraStatus.CAMERA_ERROR) {
            end()
        } else if (!seenOnPc) {
            delay(5_000)
            end()
            expired = true
        }
    }
    LaunchedEffect(lastObservation) {
        if (lastObservation != 0L) {
            delay(500)
            reading = null
        }
    }

    if (!requested && displays.size > 1) PointerDisplayChooser(displays, display, chooseDisplay)
    if (permission && cameraStatus != OpticalCameraStatus.CAMERA_ERROR) {
        Box(previewSize.fillMaxWidth().clipToBounds()) {
            OpticalCamera(
                permissionGranted = true, onStatus = { cameraStatus = it },
                onObservation = { observation ->
                    val now = SystemClock.elapsedRealtimeNanos()
                    if (requested && seenOnPc && latestGeometry.feedback == PointerFeedback.CALIBRATING &&
                        now - observation.timestampNanos in 0..300_000_000L
                    ) {
                        reading = readOpticalScreen(observation, display)
                        lastObservation = observation.timestampNanos
                    }
                },
                modifier = Modifier.matchParentSize(), refresh = refresh,
            )
            reading?.outline?.let { contour -> OpticalOutline(contour, Modifier.matchParentSize()) }
        }
    }
    val current = reading
    val status = when {
        !permission -> R.string.optical_pointer_permission
        cameraStatus == OpticalCameraStatus.CAMERA_ERROR -> R.string.optical_pointer_camera_error
        cameraStatus == OpticalCameraStatus.STARTING -> R.string.optical_pointer_starting
        expired -> R.string.optical_pointer_expired
        !requested -> R.string.optical_pointer_idle
        !seenOnPc -> R.string.optical_pointer_waiting
        current?.outline == null -> R.string.optical_pointer_searching
        current.outline.any { it.x !in 0.0..1.0 || it.y !in 0.0..1.0 } -> R.string.optical_pointer_outline_clipped
        else -> R.string.optical_pointer_outline
    }
    Text(stringResource(status), style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (current != null && (current.outline != null || current.phone != null)) OpticalPosition(current.phone)
    when {
        !permission -> Button(onClick = {
            val activity = context.findActivity()
            if (asked && activity != null && !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)) {
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            } else {
                asked = true
                ask.launch(Manifest.permission.CAMERA)
            }
        }) { Text(stringResource(R.string.spatial_pointer_allow_camera)) }
        cameraStatus == OpticalCameraStatus.CAMERA_ERROR -> Button(onClick = {
            cameraStatus = OpticalCameraStatus.STARTING
            refresh++
        }) { Text(stringResource(R.string.spatial_pointer_retry)) }
        requested -> OutlinedButton(onClick = { end() }) { Text(stringResource(R.string.optical_pointer_hide)) }
        else -> Button(
            enabled = cameraStatus != OpticalCameraStatus.STARTING && geometry.feedback != PointerFeedback.CALIBRATING,
            onClick = {
                if (connected() && transport.beginCalibration(3, display.id)) {
                    requested = true
                    expired = false
                }
            },
        ) { Text(stringResource(R.string.spatial_pointer_start)) }
    }
}

@Composable
private fun OpticalOutline(outline: List<OpticalPoint>, modifier: Modifier) {
    val stroke = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val corners = outline.map { Offset(it.x.toFloat() * size.width, it.y.toFloat() * size.height) }
        corners.forEachIndexed { index, from ->
            val to = corners[(index + 1) % corners.size]
            drawLine(Color.Black, from, to, 5.dp.toPx())
            drawLine(stroke, from, to, 2.dp.toPx())
            drawCircle(stroke, 4.dp.toPx(), from)
        }
    }
}

@Composable
private fun OpticalPosition(position: OpticalPhonePosition?) {
    if (position == null) {
        Text(stringResource(R.string.optical_pointer_position_missing))
    } else {
        Text(stringResource(R.string.optical_pointer_position_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(
                R.string.optical_pointer_position_values,
                (position.right * 100).roundToInt(), (position.down * 100).roundToInt(), (position.distance * 100).roundToInt(),
            ),
        )
        Text(stringResource(R.string.optical_pointer_position_units), style = MaterialTheme.typography.bodySmall)
    }
}
