package dev.pocketinput.ui.pointer.spatial

import dev.pocketinput.ui.pointer.PointerDisplay
import dev.pocketinput.ui.pointer.PointerPoint
import dev.pocketinput.ui.pointer.PointerRay

internal fun spatialMarkerSide(display: PointerDisplay): Int =
    minOf(480, minOf(display.width, display.height) * 2 / 5)

internal fun projectSpatialPointer(frame: SpatialFrame, display: PointerDisplay): PointerPoint? {
    val marker = frame.marker ?: return null
    val side = spatialMarkerSide(display)
    val widthMetres = frame.extentXMetres.toDouble()
    val heightMetres = frame.extentZMetres.toDouble()
    if (side < 80 || !widthMetres.isFinite() || widthMetres <= 0.0 ||
        !heightMetres.isFinite() || heightMetres <= 0.0
    ) return null

    val cameraOrigin = frame.camera.position()
    val markerOrigin = marker.position()
    val cameraRay = PointerRay(frame.cameraRayX.toDouble(), frame.cameraRayY.toDouble(), -1.0).unit()
        ?: return null
    val ray = frame.camera.rotate(cameraRay)
    val normal = marker.rotate(PointerRay(0.0, 1.0, 0.0))
    val incidence = normal.dot(ray)
    if (!incidence.isFinite() || incidence >= -0.05) return null
    val distance = normal.dot(markerOrigin - cameraOrigin) / incidence
    if (!distance.isFinite() || distance <= 0.0) return null

    val hit = cameraOrigin + ray * distance - markerOrigin
    val x = ((display.width - side) / 2) + side / 2.0 +
        side * hit.dot(marker.rotate(PointerRay(1.0, 0.0, 0.0))) / widthMetres
    val y = ((display.height - side) / 2) + side / 2.0 +
        side * hit.dot(marker.rotate(PointerRay(0.0, 0.0, 1.0))) / heightMetres
    return PointerPoint(x, y).takeIf { x in 0.0..(display.width - 1.0) && y in 0.0..(display.height - 1.0) }
}

private fun SpatialPose.position() = PointerRay(tx.toDouble(), ty.toDouble(), tz.toDouble())

private fun SpatialPose.rotate(vector: PointerRay): PointerRay {
    val axis = PointerRay(qx.toDouble(), qy.toDouble(), qz.toDouble())
    val tangent = axis.cross(vector) * 2.0
    return vector + tangent * qw.toDouble() + axis.cross(tangent)
}
