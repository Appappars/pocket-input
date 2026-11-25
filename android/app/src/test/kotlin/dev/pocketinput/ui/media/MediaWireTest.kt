package dev.pocketinput.ui.media

import dev.pocketinput.agent.AgentWire
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaWireTest {
    @Test
    fun completeRosterCarriesTrackTitleAndActualOutputName() {
        val reader = MediaRosterReader(19)
        val outputName = "Наушники (USB)".encodeToByteArray()
        val header = buffer(15 + outputName.size).putInt(19).putInt(6)
            .put(2).put(1).put(41).putInt(8).put(outputName)
        assertNull(reader.read(frame(MediaWire.ROSTER, header)))
        assertNull(reader.read(player(20, 6, "Firefox", "Wrong subscription")))
        assertNull(reader.read(player(19, 6, "Firefox", "Название трека")))
        val roster = requireNotNull(reader.read(player(19, 7, "Spotify", "Track two")))
        assertEquals(MediaVolume(8, 41, "Наушники (USB)"), roster.volume)
        assertEquals("Название трека", roster.selected(null)?.title)
        assertEquals("Spotify", roster.selected(7)?.name)
        assertNull(roster.selected(9))
    }

    @Test
    fun unavailableOutputAndUnrelatedAcknowledgementAreIgnored() {
        val reader = MediaRosterReader(13)
        val header = buffer(15).putInt(13).putInt(0).put(0).put(0).put(255.toByte()).putInt(0)
        assertNull(requireNotNull(reader.read(frame(MediaWire.ROSTER, header))).volume)
        val answer = buffer(9).putInt(13).putInt(8).put(0)
        assertNull(reader.result(frame(MediaWire.ANSWER, answer), 7))
        assertEquals(MediaResult.APPLIED, reader.result(frame(MediaWire.ANSWER, answer), 8))
        assertArrayEquals(
            byteArrayOf(13, 0, 0, 0, 8, 0, 0, 0, 2, 6, 0, 0, 0, 0),
            MediaWire.command(13, 8, MediaAction.PAUSE, 6, 0),
        )
    }

    private fun player(token: Int, id: Int, name: String, title: String): AgentWire.Frame {
        val nameBytes = name.encodeToByteArray()
        val titleBytes = title.encodeToByteArray()
        val payload = buffer(11 + nameBytes.size + titleBytes.size).putInt(token).putInt(id)
            .put(31).put(1).put(nameBytes.size.toByte()).put(nameBytes).put(titleBytes)
        return frame(MediaWire.PLAYER, payload)
    }

    private fun buffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun frame(type: Int, data: ByteBuffer) = AgentWire.Frame(type, 0, data.array())
}
