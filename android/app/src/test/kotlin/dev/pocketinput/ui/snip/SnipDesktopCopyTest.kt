package dev.pocketinput.ui.snip

import androidx.compose.ui.text.TextRange
import dev.pocketinput.R
import dev.pocketinput.agent.AgentWire
import dev.pocketinput.agent.DesktopLink
import dev.pocketinput.agent.DesktopShareTransfer
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SnipDesktopCopyTest {
    @Test fun selectionTakesPrecedenceAndPreservesItsWhitespace() {
        val text = "первый\n🖱 второй"
        assertEquals("\n🖱 ", snipTextForDesktop(text, TextRange(10, 6)))
        assertEquals(text, snipTextForDesktop(text, TextRange(5)))
    }

    @Test fun replacedSessionCannotReceiveTextIntendedForTheShownPc() = runBlocking {
        val shown = DesktopLink(1, "PC")
        val replacement = DesktopLink(2, "PC")
        val result = copySnipTextToDesktop(shown, { replacement }, "recognized text") {}
        assertEquals(R.string.share_pc_disconnected, result)
        assertNull(shown.outbound { it.frame(0) })
        assertNull(replacement.outbound { it.frame(0) })
    }

    @Test fun disconnectedSessionAndOversizedTextReturnActionableErrors() = runBlocking {
        val link = DesktopLink(1, "PC")
        val tooLong = "ы".repeat(DesktopShareTransfer.MAX_TEXT_BYTES / 2 + 1)
        assertEquals(R.string.snip_pc_too_large, copySnipTextToDesktop(link, { link }, tooLong) {})
        assertNull(link.outbound { it.frame(0) })
        link.close()
        assertEquals(R.string.share_pc_disconnected, copySnipTextToDesktop(link, { link }, "text") {})
    }

    @Test fun sendsOnlySelectedUtf8AndWaitsForWindowsToCopyIt() = runBlocking {
        val link = DesktopLink(1, "PC")
        val selected = snipTextForDesktop("left текст right", TextRange(5, 10))
        val expected = "текст".toByteArray()
        val result = async { copySnipTextToDesktop(link, { link }, selected) {} }
        withTimeout(3_000) {
            val begin = readRequest(awaitFrames(link))
            assertEquals(0x30, begin.type)
            assertEquals(DesktopShareTransfer.TEXT, AgentWire.u8(begin.payload, 2))
            assertEquals(expected.size, AgentWire.i32(begin.payload, 3))
            val id = AgentWire.u16(begin.payload, 0)
            reply(link, id, 0, 1)

            val data = awaitFrames(link)
            val chunk = readRequest(data)
            assertEquals(0x31, chunk.type)
            assertArrayEquals(expected, chunk.payload.copyOfRange(6, chunk.payload.size))
            assertEquals(0x32, readRequest(data).type)
            reply(link, id, expected.size, 2)

            assertEquals(0x33, readRequest(awaitFrames(link)).type)
            assertFalse(result.isCompleted)
            reply(link, id, expected.size, 3)
            assertEquals(R.string.share_pc_copied, result.await())
        }
    }

    private suspend fun awaitFrames(link: DesktopLink): InputStream {
        while (true) {
            val bytes = link.outbound { it.frame(0) }
            if (bytes != null) return bytes.inputStream()
            delay(1)
        }
    }

    private fun readRequest(input: InputStream): AgentWire.Frame {
        val header = input.readNBytes(4)
        val payload = input.readNBytes(AgentWire.u8(header, 2))
        return AgentWire.Frame(AgentWire.u8(header, 1), AgentWire.u8(header, 3), payload)
    }

    private fun reply(link: DesktopLink, id: Int, bytes: Int, status: Int) {
        val payload = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(id.toShort()).putInt(bytes).put(status.toByte()).array()
        link.receive(AgentWire.Frame(0x35, 0, payload))
    }
}
