package dev.pocketinput.ui.pointer.spatial

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import com.google.ar.core.Anchor
import com.google.ar.core.AugmentedImage
import com.google.ar.core.AugmentedImageDatabase
import com.google.ar.core.Camera
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

internal class SpatialCameraRenderer(
    private val context: Context,
    private val markerBitmap: Bitmap,
    private val delivery: SpatialCameraDelivery,
    private val displayRotation: () -> Int,
) : GLSurfaceView.Renderer {
    private data class Candidate(val pose: SpatialPose, val width: Float, val height: Float, val frames: Int)
    private data class Reference(val anchor: Anchor, val width: Float, val height: Float)

    private var session: Session? = null
    private var sessionResumed = false
    private var preview: SpatialCameraPreview? = null
    private var textureBound = false
    private var width = 0
    private var height = 0
    private var geometryDirty = true
    private var rotation = -1
    private var acquisition: Long? = null
    private var cameraTimestamp = 0L
    private var hasTracked = false
    private var fatal = false
    private var candidate: Candidate? = null
    private var reference: Reference? = null
    private val view = FloatArray(16)
    private val projection = FloatArray(16)
    private val viewProjection = FloatArray(16)
    private val reticleCenter = floatArrayOf(0f, 0f)
    private val reticlePixel = FloatArray(2)
    private val focal = FloatArray(2)
    private val principal = FloatArray(2)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        try {
            preview = SpatialCameraPreview()
            textureBound = false
            geometryDirty = true
        } catch (error: Exception) {
            fail(error)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        this.width = width
        this.height = height
        geometryDirty = true
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val request = delivery.request
        if (!request.active || width <= 0 || height <= 0) return
        if (fatal) {
            delivery.publish(request, SpatialCameraStatus.ERROR)
            return
        }
        val background = preview ?: return
        try {
            val ar = session ?: openSession().also { session = it }
            if (!sessionResumed) {
                ar.resume()
                sessionResumed = true
            }
            if (acquisition != request.acquisition) {
                resetAcquisition()
                acquisition = request.acquisition
                delivery.publish(request, SpatialCameraStatus.SEARCHING)
            }
            if (!textureBound) {
                ar.setCameraTextureName(background.texture)
                textureBound = true
            }
            val newRotation = displayRotation()
            if (geometryDirty || rotation != newRotation) {
                ar.setDisplayGeometry(newRotation, width, height)
                geometryDirty = false
                rotation = newRotation
            }

            val frame = ar.update()
            if (frame.timestamp == 0L) return
            background.draw(frame)
            val camera = frame.camera
            if (camera.trackingState != TrackingState.TRACKING) {
                candidate = null
                val status = if (hasTracked) SpatialCameraStatus.TRACKING_LOST else SpatialCameraStatus.SEARCHING
                delivery.publish(request, status)
                return
            }
            val anchor = reference?.anchor
            if (anchor != null && anchor.trackingState != TrackingState.TRACKING) {
                delivery.publish(request, SpatialCameraStatus.TRACKING_LOST)
                return
            }
            if (frame.timestamp == cameraTimestamp) return
            cameraTimestamp = frame.timestamp
            hasTracked = true
            val cameraPose = camera.pose.toSpatialPose()
            if (cameraPose == null) {
                delivery.publish(request, SpatialCameraStatus.TRACKING_LOST)
                return
            }
            if (reference == null) {
                acquireReference(ar, camera)
            }
            val fixed = reference
            val status = if (fixed == null) SpatialCameraStatus.SEARCHING else SpatialCameraStatus.TRACKING
            val markerPose = fixed?.anchor?.takeIf { it.trackingState == TrackingState.TRACKING }?.pose?.toSpatialPose()
            if (fixed != null && markerPose == null) {
                delivery.publish(request, SpatialCameraStatus.TRACKING_LOST)
                return
            }
            val reticle = cameraRay(frame, camera)
            delivery.publish(
                request,
                status,
                SpatialFrame(
                    SystemClock.elapsedRealtimeNanos(),
                    cameraPose,
                    markerPose,
                    fixed?.width ?: 0f,
                    fixed?.height ?: 0f,
                    acquisitionId = request.acquisition,
                    cameraRayX = reticle?.first ?: 0f,
                    cameraRayY = reticle?.second ?: 0f,
                ),
            )
        } catch (error: Exception) {
            fail(error)
            pause()
        }
    }

    private fun cameraRay(frame: Frame, camera: Camera): Pair<Float, Float>? {
        reticlePixel.fill(Float.NaN)
        try {
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                reticleCenter,
                Coordinates2d.IMAGE_PIXELS,
                reticlePixel,
            )
            val intrinsics = camera.imageIntrinsics
            intrinsics.getFocalLength(focal, 0)
            intrinsics.getPrincipalPoint(principal, 0)
        } catch (_: RuntimeException) {
            // The ray through the optical center is usable until the preview transform is available.
            return null
        }
        if (focal.any { !it.isFinite() || it <= 0f }) return null
        val x = (reticlePixel[0] - principal[0]) / focal[0]
        val y = (principal[1] - reticlePixel[1]) / focal[1]
        return if (x.isFinite() && y.isFinite()) x to y else null
    }

    private fun openSession(): Session {
        val ar = Session(context)
        try {
            val image = if (markerBitmap.config == Bitmap.Config.ARGB_8888) markerBitmap
            else requireNotNull(markerBitmap.copy(Bitmap.Config.ARGB_8888, false))
            val images = AugmentedImageDatabase(ar)
            try {
                images.addImage("Pocket Input marker", image)
            } finally {
                if (image !== markerBitmap) image.recycle()
            }
            val config = Config(ar).apply {
                augmentedImageDatabase = images
                planeFindingMode = Config.PlaneFindingMode.DISABLED
                focusMode = Config.FocusMode.AUTO
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            }
            ar.configure(config)
            return ar
        } catch (error: Exception) {
            ar.close()
            throw error
        }
    }

    private fun acquireReference(ar: Session, camera: Camera) {
        val image = ar.getAllTrackables(AugmentedImage::class.java).firstOrNull {
            it.trackingState == TrackingState.TRACKING &&
                it.trackingMethod == AugmentedImage.TrackingMethod.FULL_TRACKING
        }
        val pose = image?.centerPose
        val sample = pose?.toSpatialPose()
        val width = image?.extentX ?: 0f
        val height = image?.extentZ ?: 0f
        if (pose == null || sample == null || !validSquare(width, height) || !visible(camera, pose, width, height)) {
            candidate = null
            return
        }
        val last = candidate
        val consistent = last != null && within(last.width, width) && within(last.height, height) &&
            stablePose(last.pose, sample)
        val count = if (consistent) requireNotNull(last).frames + 1 else 1
        candidate = Candidate(sample, width, height, count)
        if (count >= 4) {
            reference = Reference(ar.createAnchor(pose), width, height)
            candidate = null
        }
    }

    private fun validSquare(width: Float, height: Float): Boolean =
        width.isFinite() && height.isFinite() && width > 0f && height > 0f && width / height in 0.8f..1.25f

    private fun within(last: Float, next: Float) = abs(next - last) <= last * 0.08f

    private fun stablePose(previous: SpatialPose, next: SpatialPose): Boolean {
        val dx = next.tx - previous.tx
        val dy = next.ty - previous.ty
        val dz = next.tz - previous.tz
        val alignment = abs(previous.qx * next.qx + previous.qy * next.qy + previous.qz * next.qz + previous.qw * next.qw)
        return dx * dx + dy * dy + dz * dz <= 0.03f * 0.03f && alignment >= 0.9986f
    }

    private fun visible(camera: Camera, pose: Pose, width: Float, height: Float): Boolean {
        camera.getViewMatrix(view, 0)
        camera.getProjectionMatrix(projection, 0, 0.01f, 100f)
        Matrix.multiplyMM(viewProjection, 0, projection, 0, view, 0)
        val clip = FloatArray(4)
        for (x in floatArrayOf(-width / 2, width / 2)) {
            for (z in floatArrayOf(-height / 2, height / 2)) {
                val world = pose.transformPoint(floatArrayOf(x, 0f, z))
                Matrix.multiplyMV(clip, 0, viewProjection, 0, floatArrayOf(world[0], world[1], world[2], 1f), 0)
                val depth = clip[3]
                if (!depth.isFinite() || depth <= 0f || !(clip[0] / depth in -0.99f..0.99f) ||
                    !(clip[1] / depth in -0.99f..0.99f)
                ) return false
            }
        }
        return true
    }

    private fun resetAcquisition() {
        reference?.anchor?.detach()
        reference = null
        candidate = null
    }

    // GLSurfaceView.onPause() has stopped renderer callbacks before these methods run.
    fun pause() {
        candidate = null
        if (!sessionResumed) return
        try {
            session?.pause()
            sessionResumed = false
        } catch (error: Exception) {
            fail(error)
        }
    }

    fun release() {
        val ar = session ?: return
        session = null
        runCatching { resetAcquisition() }
        Thread({ runCatching { ar.close() } }, "Pocket Input AR close").apply {
            isDaemon = true
            start()
        }
    }

    private fun fail(error: Exception) {
        if (!fatal) Log.w("PocketInputAR", "Camera session failed: ${error.javaClass.simpleName}")
        fatal = true
        delivery.publish(delivery.request, SpatialCameraStatus.ERROR)
    }
}

private fun Pose.toSpatialPose(): SpatialPose? {
    val t = translation
    val q = rotationQuaternion
    return if (t.all(Float::isFinite) && q.all(Float::isFinite)) {
        SpatialPose(t[0], t[1], t[2], q[0], q[1], q[2], q[3])
    } else null
}
