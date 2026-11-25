package dev.pocketinput.agent

import java.io.DataInputStream
import java.io.File
import java.util.zip.CRC32

private val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
private const val IHDR = 0x49484452
private const val IDAT = 0x49444154
private const val IEND = 0x49454E44

internal fun isBoundedSnipPng(file: File): Boolean {
    val size = file.length()
    if (size !in 1L..AgentSnipReceiver.MAX_BYTES.toLong()) return false
    val buffer = ByteArray(8192)
    val type = ByteArray(4)
    val crc = CRC32()
    var header = false
    var pixels = false
    var fileRemaining = size.toInt() - pngSignature.size
    DataInputStream(file.inputStream().buffered()).use { input ->
        val signature = ByteArray(8).also { input.readFully(it) }
        if (!signature.contentEquals(pngSignature)) return false
        while (fileRemaining >= 12) {
            val length = input.readInt()
            input.readFully(type)
            val kind = readPngInt(type, 0)
            if (length !in 0..fileRemaining - 12 || !header && kind != IHDR) return false
            if (kind != IHDR && kind != IDAT && kind != IEND) return false
            fileRemaining -= length + 12
            crc.reset()
            crc.update(type)
            var remaining = length
            if (kind == IHDR) {
                if (header || length != 13) return false
                input.readFully(buffer, 0, 13)
                val width = readPngInt(buffer, 0)
                val height = readPngInt(buffer, 4)
                if (width !in 1..4096 || height !in 1..4096 || width * height > 8_000_000) return false
                if (buffer[8] != 8.toByte() || buffer[9] != 2.toByte() || (10..12).any { buffer[it] != 0.toByte() }) {
                    return false
                }
                header = true
                crc.update(buffer, 0, 13)
                remaining = 0
            }
            while (remaining > 0) {
                val count = minOf(remaining, buffer.size)
                input.readFully(buffer, 0, count)
                crc.update(buffer, 0, count)
                remaining -= count
            }
            if (crc.value.toInt() != input.readInt()) return false
            if (kind == IDAT && length > 0) pixels = true
            if (kind == IEND) return pixels && length == 0 && fileRemaining == 0
        }
    }
    return false
}

private fun readPngInt(value: ByteArray, offset: Int) =
    (AgentWire.u8(value, offset) shl 24) or (AgentWire.u8(value, offset + 1) shl 16) or
        (AgentWire.u8(value, offset + 2) shl 8) or AgentWire.u8(value, offset + 3)
