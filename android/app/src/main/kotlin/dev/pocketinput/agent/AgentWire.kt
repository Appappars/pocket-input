package dev.pocketinput.agent

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object AgentWire {
    val service = UUID.fromString("30b802f1-ee7a-4d5c-8b8f-ab600a5b9181")
    val rx = UUID.fromString("30b802f2-ee7a-4d5c-8b8f-ab600a5b9181")
    val tx = UUID.fromString("30b802f3-ee7a-4d5c-8b8f-ab600a5b9181")
    val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    const val RFCOMM = 1
    const val BLE = 2
    const val CAP_CONTROL = 1
    const val CAP_UNICODE = 2
    const val CAP_POINTER = 4
    const val CAP_LOCK = 8
    const val CAP_POINTER_FEEDBACK = 0x10
    const val CAP_POINTER_LIVE = 0x20
    const val CAP_POINTER_SPATIAL = 0x40
    const val CAP_POINTER_OPTICAL = 0x80

    const val NOOP = 0x00
    const val MOTION = 0x01
    const val MOTION16 = 0x02
    const val BUTTON = 0x03
    const val WHEEL = 0x04
    const val KEY = 0x05
    const val TEXT = 0x06
    const val ABSOLUTE = 0x07
    const val MODIFIERS = 0x08
    const val CALIB_BEGIN = 0x10
    const val CALIB_CORNER = 0x11
    const val CALIB_END = 0x12
    const val RECENTER = 0x13
    const val CAL_RESTORE = 0x14
    const val HELLO = 0x16
    const val HEARTBEAT = 0x20
    const val ANCHOR = 0x21
    const val ERROR = 0x22
    const val ACK = 0x23
    const val GEOMETRY = 0x24
    const val STATUS = 0x25
    const val POINTER_STATUS = 0x26
    const val DISPLAY_ORIGIN = 0x27
    const val DISPLAY_LAYOUT = 0x28
    const val SNIP_REQUEST = 0x29
    const val SNIP_CANCEL = 0x2A
    const val SNIP_STATUS = 0x2B
    const val SNIP_BEGIN = 0x2C
    const val SNIP_CHUNK = 0x2D
    const val DESKTOP_MINOR = 8
    const val DESKTOP_COMMANDS_MINOR = 9
    const val SNIP_MINOR = 7
    const val PRACTICE_MINOR = 6
    const val PRACTICE_MODE = 5
    const val PRACTICE_FIRST_MARKER = 10
    const val PRACTICE_TARGETS = 8

    fun isPracticeMarker(marker: Int) = marker in PRACTICE_FIRST_MARKER until PRACTICE_FIRST_MARKER + PRACTICE_TARGETS

    data class Frame(val type: Int, val seq: Int, val payload: ByteArray) {
        fun encode(): ByteArray = bytes(1, type, payload.size, seq) + payload
    }

    data class Command(
        val type: Int,
        val payload: ByteArray,
        val reliable: Boolean = true,
        val droppable: Boolean = false,
    ) {
        fun frame(seq: Int): Frame = Frame(type, seq, payload)
    }

    fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
    fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and 255
    fun u16(bytes: ByteArray, at: Int): Int = u8(bytes, at) or (u8(bytes, at + 1) shl 8)
    fun i32(bytes: ByteArray, at: Int): Int = u16(bytes, at) or (u16(bytes, at + 2) shl 16)

    fun hex(bytes: ByteArray): String = bytes.joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }

    fun calibrationScope(key: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("PocketInput calibration profile v1".toByteArray(Charsets.US_ASCII))
        return hex(digest.digest(key))
    }

    fun audioGrantScope(key: ByteArray, address: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("PocketInput PC audio grant v1".toByteArray(Charsets.US_ASCII))
        digest.update(address.toByteArray(Charsets.US_ASCII))
        return hex(digest.digest(key))
    }

    fun hello(medium: Int, snip: Boolean = false): Command {
        val pointer = CAP_POINTER or CAP_POINTER_FEEDBACK or CAP_POINTER_LIVE or CAP_POINTER_SPATIAL or CAP_POINTER_OPTICAL
        val caps = CAP_CONTROL or CAP_UNICODE or CAP_LOCK or (if (medium == RFCOMM) pointer else 0)
        val minor = if (snip && medium == RFCOMM) DESKTOP_COMMANDS_MINOR else PRACTICE_MINOR
        return Command(HELLO, bytes(1, minor, caps), reliable = false)
    }

    fun readHello(stream: InputStream, offer: Command, received: ReceiveWindow): Pair<Int, Int> {
        val hello = readFrame(stream)
        if (hello.type == ERROR && hello.payload.size == 2 && u8(hello.payload, 0) == 4) {
            throw AuthenticationException()
        }
        if (hello.type != HELLO || hello.payload.size != 3 || u8(hello.payload, 0) != 1 ||
            u8(hello.payload, 1) !in 1..u8(offer.payload, 1) || !received.accept(hello)
        ) throw ProtocolException()
        val caps = u8(offer.payload, 2) and u8(hello.payload, 2)
        if (caps and CAP_CONTROL == 0) throw ProtocolException()
        return u8(hello.payload, 1) to caps
    }

    fun absolute(x: Int, y: Int, display: Int, droppable: Boolean) = Command(
        type = ABSOLUTE,
        payload = bytes(x, x shr 8, y, y shr 8, display, if (droppable) 0 else 1),
        reliable = false,
        droppable = droppable,
    )

    fun recenterAndAccept(dx: Int, dy: Int) = listOf(
        Command(RECENTER, bytes(dx, dx shr 8, dy, dy shr 8, 255)),
        Command(CALIB_END, bytes(0, 0, 0)),
    )

    fun motion(dx: Int, dy: Int): Command {
        val x = dx.coerceIn(-32768, 32767)
        val y = dy.coerceIn(-32768, 32767)
        return if (x in -127..127 && y in -127..127) {
            Command(MOTION, bytes(x, y), reliable = false, droppable = true)
        } else {
            Command(MOTION16, bytes(x, x shr 8, y, y shr 8), reliable = false, droppable = true)
        }
    }

    fun motionAxis(command: Command, axis: Int): Int = if (command.type == MOTION) {
        command.payload[axis].toInt()
    } else {
        u16(command.payload, 2 * axis).toShort().toInt()
    }

    fun InputStream.exact(size: Int): ByteArray {
        val result = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = read(result, offset, size - offset)
            if (read < 0) throw EOFException()
            offset += read
        }
        return result
    }

    fun readFrame(
        stream: InputStream,
        allowSnip: Boolean = false,
        desktop: Boolean = false,
        desktopCommands: Boolean = false,
    ): Frame {
        val header = stream.exact(4)
        val type = u8(header, 1)
        val size = u8(header, 2)
        val validSize = if (type == PcAudioWire.DESKTOP_COMMAND) desktopCommands && size == 3
        else if (type in DesktopLink.TYPES) desktop && type in DesktopLink.RESPONSES && size in 2..240
        else if (allowSnip) when (type) {
            SNIP_STATUS -> size == 3
            SNIP_BEGIN -> size == 6
            SNIP_CHUNK -> size in 3..240
            else -> size in 2..6
        } else size in 2..6
        if (u8(header, 0) != 1 || !validSize) throw ProtocolException()
        return Frame(type, u8(header, 3), stream.exact(size))
    }

    private fun readAuth(stream: InputStream, stage: Int): Pair<ByteArray, ByteArray> {
        val header = stream.exact(4)
        if (stage == 2 && header.contentEquals(bytes(1, ERROR, 2, 0))) {
            if (u8(stream.exact(2), 0) == 4) throw AuthenticationException()
        }
        if (!header.contentEquals(bytes(0xA5, 1, 24, stage))) {
            throw AuthenticationException(if (stage == 2) proofRejected() else null)
        }
        return stream.exact(16) to stream.exact(8)
    }

    fun authenticate(
        input: InputStream,
        write: (ByteArray) -> Unit,
        key: ByteArray,
        medium: Int,
        nonce: () -> ByteArray = { ByteArray(16).also(SecureRandom()::nextBytes) },
    ) {
        val (windows, zeroTag) = readAuth(input, 0)
        if (!MessageDigest.isEqual(zeroTag, ByteArray(8))) {
            throw AuthenticationException(bytes(0xA5, 1, 24, 255) + ByteArray(24))
        }
        val android = nonce()
        val transcript = bytes(medium) + windows + android
        val tag = hmac(key, "pocketinput/v1/android", transcript)
        write(bytes(0xA5, 1, 24, 1) + android + tag)
        val (echo, proof) = try {
            readAuth(input, 2)
        } catch (error: AuthenticationException) {
            throw error
        } catch (_: IOException) {
            // Older agents close the stream without a refusal when our stage-1 tag does not match.
            throw AuthenticationInterrupted()
        }
        val validNonce = MessageDigest.isEqual(windows, echo)
        val validProof = MessageDigest.isEqual(hmac(key, "pocketinput/v1/windows", transcript), proof)
        if (!validNonce || !validProof) throw AuthenticationException(proofRejected())
    }

    private fun proofRejected() = Frame(ERROR, 0, bytes(4, 0)).encode()

    private fun hmac(key: ByteArray, label: String, transcript: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(label.toByteArray(Charsets.US_ASCII))
        return mac.doFinal(transcript).copyOf(8)
    }

    fun textCommands(text: String): List<Command>? {
        val commands = mutableListOf<Command>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + 64, text.length)
            if (text[end - 1].isHighSurrogate() && end < text.length) end--
            var cursor = start
            while (cursor < end) {
                val char = text[cursor]
                if (char == '\u0000') return null
                if (char.isHighSurrogate()) {
                    if (cursor + 1 >= end || !text[cursor + 1].isLowSurrogate()) return null
                    cursor += 2
                } else {
                    if (char.isLowSurrogate()) return null
                    cursor++
                }
            }
            for (at in start until end step 2) {
                val first = text[at].code
                val second = if (at + 1 < end) text[at + 1].code else 0
                val last = if (at + 2 >= end) 1 else 0
                commands += Command(TEXT, bytes(at - start, first, first shr 8, second, second shr 8, last))
            }
            start = end
        }
        return commands
    }

    class ReceiveWindow {
        private val frames = ArrayDeque<Frame>(32)
        private var next = 0

        /** Returns true for the first receipt in this connection. */
        fun accept(frame: Frame): Boolean {
            if (frame.seq == next) {
                if (frames.size == 32) frames.removeFirst()
                frames.addLast(frame)
                next = (next + 1) and 255
                return true
            }
            val original = frames.firstOrNull { it.seq == frame.seq } ?: throw ProtocolException()
            if (original.type != frame.type || !original.payload.contentEquals(frame.payload)) {
                throw ProtocolException()
            }
            return false
        }
    }
}

internal fun AgentWire.Command.isCalibrationCancel(): Boolean =
    type == AgentWire.CALIB_END && payload.contentEquals(AgentWire.bytes(1, 0, 0))

internal class ProtocolException : IOException()
internal class AuthenticationException(val response: ByteArray? = null) : IOException()
internal class AuthenticationInterrupted : IOException()
