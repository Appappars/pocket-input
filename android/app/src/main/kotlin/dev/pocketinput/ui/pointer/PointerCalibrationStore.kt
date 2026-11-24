package dev.pocketinput.ui.pointer

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32

internal class PointerCalibrationStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("pointer_calibration", Context.MODE_PRIVATE)

    fun load(scope: String, layout: String, displays: List<PointerDisplay>): Map<Int, PointerCalibration> {
        val key = key(scope) ?: return emptyMap()
        val encoded = try {
            preferences.getString(key, null)
        } catch (_: ClassCastException) {
            null
        } ?: return emptyMap()
        return PointerCalibrationCodec.decode(encoded, layout, displays)
    }

    fun save(scope: String, layout: String, calibrations: Map<Int, PointerCalibration>): Boolean {
        val key = key(scope) ?: return false
        val encoded = PointerCalibrationCodec.encode(layout, calibrations) ?: return false
        return preferences.edit().putString(key, encoded).commit()
    }

    private fun key(scope: String): String? =
        if (scope.isNotBlank() && scope.length <= 128) "profile.$scope" else null
}

internal object PointerCalibrationCodec {
    private const val VERSION = 1
    private const val MAX_DISPLAYS = 256
    private const val MAX_ENCODED_SIZE = 64_000
    private const val CHECKSUM_SIZE = Int.SIZE_BYTES
    private val layoutPattern = Regex("[0-9a-f]{40}")

    fun encode(layout: String, calibrations: Map<Int, PointerCalibration>): String? {
        if (!layoutPattern.matches(layout) || calibrations.size !in 1..MAX_DISPLAYS ||
            calibrations.keys.any { it !in 0 until MAX_DISPLAYS }
        ) return null
        val buffer = ByteArrayOutputStream()
        val output = DataOutputStream(buffer)
        output.writeByte(VERSION)
        output.writeUTF(layout)
        output.writeShort(calibrations.size)
        for ((id, calibration) in calibrations) {
            output.writeByte(id)
            val snapshot = calibration.snapshot
            snapshot.corners.forEach {
                output.writeDouble(it.x)
                output.writeDouble(it.y)
                output.writeDouble(it.z)
            }
            snapshot.targets.forEach { output.writePoint(it) }
            output.writePoint(snapshot.shift)
        }
        val body = buffer.toByteArray()
        output.writeInt(checksum(body, body.size))
        return Base64.getEncoder().encodeToString(buffer.toByteArray())
    }

    fun decode(encoded: String, layout: String, displays: List<PointerDisplay>): Map<Int, PointerCalibration> {
        if (!layoutPattern.matches(layout) || encoded.length > MAX_ENCODED_SIZE) return emptyMap()
        return try {
            val bytes = Base64.getDecoder().decode(encoded)
            if (bytes.size <= CHECKSUM_SIZE) return emptyMap()
            val end = bytes.size - CHECKSUM_SIZE
            if (ByteBuffer.wrap(bytes, end, CHECKSUM_SIZE).int != checksum(bytes, end)) return emptyMap()
            readProfile(DataInputStream(ByteArrayInputStream(bytes, 0, end)), layout, displays)
        } catch (_: IOException) {
            emptyMap()
        } catch (_: IllegalArgumentException) {
            emptyMap()
        }
    }

    private fun readProfile(input: DataInputStream, layout: String, displays: List<PointerDisplay>): Map<Int, PointerCalibration> {
        if (input.readUnsignedByte() != VERSION || input.readUTF() != layout) return emptyMap()
        val count = input.readUnsignedShort()
        if (count !in 1..minOf(MAX_DISPLAYS, displays.size)) return emptyMap()
        val monitors = displays.associateBy { it.id }
        val models = linkedMapOf<Int, PointerCalibration>()
        repeat(count) {
            val id = input.readUnsignedByte()
            val display = monitors[id] ?: return emptyMap()
            if (id in models) return emptyMap()
            val corners = List(4) { PointerRay(input.readDouble(), input.readDouble(), input.readDouble()) }
            val targets = List(4) { input.readPoint() }
            val snapshot = PointerCalibrationSnapshot(corners, targets, input.readPoint())
            models[id] = PointerCalibration.restore(snapshot, display) ?: return emptyMap()
        }
        return if (input.read() == -1) models else emptyMap()
    }

    private fun checksum(bytes: ByteArray, size: Int): Int = CRC32().apply { update(bytes, 0, size) }.value.toInt()

    private fun DataOutputStream.writePoint(point: PointerPoint) {
        writeDouble(point.x)
        writeDouble(point.y)
    }

    private fun DataInputStream.readPoint() = PointerPoint(readDouble(), readDouble())
}
