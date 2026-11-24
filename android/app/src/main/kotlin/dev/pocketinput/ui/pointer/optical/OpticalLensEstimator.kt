package dev.pocketinput.ui.pointer.optical

import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.ImageProxy
import kotlin.math.abs

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal class OpticalLensEstimator(context: Context) : CameraCaptureSession.CaptureCallback() {
    private data class Capture(val focalMm: Float, val cameraId: String?, val zoom: Float)
    private data class Sensor(
        val activeArray: Rect,
        val widthPixels: Int,
        val heightPixels: Int,
        val widthMm: Float,
        val heightMm: Float,
        val focalLengths: FloatArray,
    )
    private data class Camera(val sensor: Sensor, val physical: Map<String, Sensor>?)

    private val manager = context.getSystemService(CameraManager::class.java)
    private val captures = LinkedHashMap<Long, Capture>()
    @Volatile private var camera: Camera? = null

    fun configure(info: CameraInfo) {
        camera = runCatching {
            val cameraId = Camera2CameraInfo.from(info).cameraId
            val service = manager ?: return
            val characteristics = service.getCameraCharacteristics(cameraId)
            val sensor = readSensor(characteristics) ?: return
            val logical = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
            val physical = if (logical) characteristics.physicalCameraIds.mapNotNull { id ->
                runCatching { readSensor(service.getCameraCharacteristics(id)) }.getOrNull()?.let { id to it }
            }.toMap() else null

            Camera(sensor, physical)
        }.getOrNull()
    }

    override fun onCaptureCompleted(
        session: CameraCaptureSession,
        request: CaptureRequest,
        result: TotalCaptureResult,
    ) {
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: return
        val active = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        } else null
        val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f
        } else 1f
        synchronized(captures) {
            captures[timestamp] = Capture(focal, active, zoom)
            if (captures.size > 32) captures.remove(captures.keys.first())
        }
    }

    fun estimate(image: ImageProxy): OpticalIntrinsics? {
        val model = camera ?: return null
        val sample = synchronized(captures) { captures.remove(image.imageInfo.timestamp) }
        if (sample != null && (!sample.zoom.isFinite() || abs(sample.zoom - 1f) > 0.01f)) return null
        val focal = sample?.focalMm ?: model.sensor.focalLengths.singleOrNull().takeIf { model.physical == null }
            ?: return null
        if (!focal.isFinite() || focal <= 0f) return null
        val physical = model.physical
        val sensor = if (physical == null) model.sensor else {
            val active = sample?.cameraId
            val selected = if (active != null) physical[active] else {
                physical.values.singleOrNull { it.focalLengths.any { value -> abs(value - focal) < 0.03f } }
            }
            // The frame transform is defined on the logical camera's active array.
            selected?.takeIf { it.activeArray == model.sensor.activeArray } ?: return null
        }

        val cx = sensor.widthPixels / 2f
        val cy = sensor.heightPixels / 2f
        val fx = focal * sensor.widthPixels / sensor.widthMm
        val fy = focal * sensor.heightPixels / sensor.heightMm
        val basis = floatArrayOf(cx, cy, cx + fx, cy, cx, cy + fy)
        val transform = image.imageInfo.sensorToBufferTransformMatrix
        if (!transform.isAffine) return null
        transform.mapPoints(basis)
        if (!basis.all(Float::isFinite) || basis[0] !in 0f..image.width.toFloat() ||
            basis[1] !in 0f..image.height.toFloat() ||
            abs(basis[3] - basis[1]) > 0.1f || abs(basis[4] - basis[0]) > 0.1f
        ) return null
        val bufferFx = basis[2] - basis[0]
        val bufferFy = basis[5] - basis[1]
        if (bufferFx <= 0f || bufferFy <= 0f) return null
        return OpticalIntrinsics(
            bufferFx.toDouble(), bufferFy.toDouble(), basis[0].toDouble(), basis[1].toDouble(), estimated = true,
        )
    }

    private fun readSensor(characteristics: CameraCharacteristics): Sensor? {
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val pixels = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return null
        val physical = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        if (pixels.width <= 0 || pixels.height <= 0 || physical.width <= 0f || physical.height <= 0f ||
            !physical.width.isFinite() || !physical.height.isFinite()
        ) return null
        val focal = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: return null
        return Sensor(active, pixels.width, pixels.height, physical.width, physical.height, focal)
    }
}
