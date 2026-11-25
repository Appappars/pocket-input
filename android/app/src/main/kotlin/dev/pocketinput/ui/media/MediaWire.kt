package dev.pocketinput.ui.media

import dev.pocketinput.agent.AgentWire
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException

internal object MediaWire {
    const val SUBSCRIBE = 0x38
    const val UNSUBSCRIBE = 0x39
    const val ROSTER = 0x3A
    const val PLAYER = 0x3B
    const val COMMAND = 0x3C
    const val ANSWER = 0x3D
    const val MAX_PLAYERS = 32

    fun subscription(token: Int): ByteArray = writer(4).putInt(token).array()

    fun command(token: Int, serial: Int, action: MediaAction, target: Int, value: Int): ByteArray =
        writer(14).putInt(token).putInt(serial).put(action.ordinal.plus(1).toByte())
            .putInt(target).put(value.toByte()).array()

    private fun writer(bytes: Int): ByteBuffer = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
}

internal enum class MediaAction(val flag: Int) {
    PLAY(1), PAUSE(2), BACK(4), FORWARD(4), PREVIOUS(8), NEXT(16), VOLUME(0),
}

internal enum class MediaPlayback { UNKNOWN, PLAYING, PAUSED, STOPPED }
internal enum class MediaResult { APPLIED, REJECTED, GONE, UNSUPPORTED, BUSY, UNCONFIRMED }

internal data class MediaPlayer(
    val id: Int,
    val capabilities: Int,
    val playback: MediaPlayback,
    val name: String,
    val title: String,
) {
    fun supports(action: MediaAction) = capabilities and action.flag != 0
}

internal data class MediaVolume(val id: Int, val percent: Int, val name: String)

internal data class MediaRoster(
    val available: Boolean,
    val current: Int,
    val players: List<MediaPlayer>,
    val volume: MediaVolume?,
) {
    fun selected(pinned: Int?): MediaPlayer? = players.firstOrNull { it.id == (pinned ?: current) }
        ?: if (pinned == null) players.singleOrNull() else null
}

internal class MediaRosterReader(private val token: Int) {
    private data class Pending(
        val available: Boolean,
        val current: Int,
        val count: Int,
        val volume: MediaVolume?,
        val players: MutableList<MediaPlayer> = mutableListOf(),
    )

    private var pending: Pending? = null

    fun read(frame: AgentWire.Frame): MediaRoster? {
        if (frame.type != MediaWire.ROSTER && frame.type != MediaWire.PLAYER) return null
        val payload = payload(frame) ?: return null
        if (frame.type == MediaWire.ROSTER) {
            pending = null
            if (payload.remaining() < 11) return null
            val current = payload.int
            val count = payload.u8()
            val available = payload.u8()
            val percent = payload.u8()
            val volumeId = payload.int
            val outputName = payload.utf8(payload.remaining()) ?: return null
            if (count > MediaWire.MAX_PLAYERS || available !in 0..1 ||
                (available == 0 && (count != 0 || current != 0)) ||
                !(percent in 0..100 && volumeId != 0 || percent == 255 && volumeId == 0 && outputName.isEmpty())
            ) return null
            val volume = if (volumeId != 0) MediaVolume(volumeId, percent, outputName) else null
            pending = Pending(available == 1, current, count, volume)
        } else {
            val roster = pending ?: return null
            if (payload.remaining() < 7) return null
            val id = payload.int
            val capabilities = payload.u8()
            val playback = MediaPlayback.entries.getOrNull(payload.u8()) ?: return null
            val nameBytes = payload.u8()
            if (id == 0 || capabilities and 31 != capabilities || nameBytes > payload.remaining() ||
                roster.players.any { it.id == id }
            ) return null
            val name = payload.utf8(nameBytes) ?: return null
            val title = payload.utf8(payload.remaining()) ?: return null
            roster.players += MediaPlayer(id, capabilities, playback, name, title)
        }
        val roster = pending ?: return null
        if (roster.players.size < roster.count) return null
        pending = null
        if (roster.current != 0 && roster.players.none { it.id == roster.current }) return null
        return MediaRoster(roster.available, roster.current, roster.players.toList(), roster.volume)
    }

    fun result(frame: AgentWire.Frame, serial: Int): MediaResult? {
        if (frame.type != MediaWire.ANSWER || serial == 0) return null
        val payload = payload(frame) ?: return null
        if (payload.remaining() != 5 || payload.int != serial) return null
        return MediaResult.entries.getOrNull(payload.u8())
    }

    private fun payload(frame: AgentWire.Frame): ByteBuffer? {
        if (frame.payload.size !in 4..240) return null
        val input = ByteBuffer.wrap(frame.payload).order(ByteOrder.LITTLE_ENDIAN)
        return input.takeIf { it.int == token }
    }

    private fun ByteBuffer.u8() = get().toInt() and 255

    private fun ByteBuffer.utf8(size: Int): String? {
        val bytes = ByteArray(size)
        get(bytes)
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
