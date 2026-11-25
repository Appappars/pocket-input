package dev.pocketinput.agent

import dev.pocketinput.ui.share.encodeShareText
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DesktopShareTransferTest {
    @Test fun preservesUnicodeTextAndRejectsInvalidWindowsText() {
        assertArrayEquals("строка\n🖱\n".toByteArray(), encodeShareText("строка\n🖱\n"))
        assertNull(encodeShareText("bad\u0000text"))
        assertNull(encodeShareText("\uD800"))
    }

    @Test fun sendWaitsForThePcToConfirmTheClipboardWrite() = runBlocking {
        val content = ByteArray(17_000) { it.toByte() }
        val (result, received) = exchange(content) { link, identity, size -> respond(link, identity, size, 3) }
        assertEquals(DesktopShareTransfer.Outcome.COPIED, result)
        assertArrayEquals(content, received)
    }

    @Test fun disconnectAfterCommitReturnsAnUnknownResult() = runBlocking {
        val (result, _) = exchange(byteArrayOf(1)) { link, _, _ -> link.close() }
        assertEquals(DesktopShareTransfer.Outcome.UNKNOWN, result)
    }

    @Test fun clipboardErrorIsReturnedAsFailure() = runBlocking {
        val (result, _) = exchange(byteArrayOf(1)) { link, identity, size -> respond(link, identity, size, 6) }
        assertEquals(DesktopShareTransfer.Outcome.CLIPBOARD_FAILED, result)
    }

    private suspend fun exchange(
        content: ByteArray,
        complete: (DesktopLink, Int, Int) -> Unit,
    ): Pair<DesktopShareTransfer.Outcome, ByteArray> = withTimeout(3_000) {
        val link = DesktopLink(1, "PC")
        val output = ByteArrayOutputStream()
        val fakePc = launch {
            var done = false
            while (!done) {
                val batch = link.outbound { it.frame(0) }
                if (batch == null) {
                    delay(1)
                    continue
                }
                val input = batch.inputStream()
                while (input.available() != 0) {
                    val header = input.readNBytes(4)
                    assertEquals(1, AgentWire.u8(header, 0))
                    val payloadSize = AgentWire.u8(header, 2)
                    val payload = input.readNBytes(payloadSize)
                    assertEquals(payloadSize, payload.size)
                    val frame = AgentWire.Frame(AgentWire.u8(header, 1), AgentWire.u8(header, 3), payload)
                    val identity = AgentWire.u16(frame.payload, 0)
                    when (frame.type) {
                        0x30 -> {
                            assertEquals(DesktopShareTransfer.TEXT, AgentWire.u8(frame.payload, 2))
                            assertEquals(content.size, AgentWire.i32(frame.payload, 3))
                            respond(link, identity, 0, 1)
                        }
                        0x31 -> {
                            assertEquals(output.size(), AgentWire.i32(frame.payload, 2))
                            output.write(frame.payload, 6, frame.payload.size - 6)
                        }
                        0x32 -> {
                            assertEquals(output.size(), AgentWire.i32(frame.payload, 2))
                            respond(link, identity, output.size(), 2)
                        }
                        0x33 -> {
                            assertEquals(content.size, output.size())
                            complete(link, identity, output.size())
                            done = true
                        }
                        else -> error("Unexpected command ${frame.type}")
                    }
                }
            }
        }
        val result = DesktopShareTransfer.send(link, DesktopShareTransfer.TEXT, content) {}
        fakePc.join()
        result to output.toByteArray()
    }

    private fun respond(link: DesktopLink, identity: Int, offset: Int, result: Int) {
        val payload = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(identity.toShort()).putInt(offset).put(result.toByte()).array()
        link.receive(AgentWire.readFrame(AgentWire.Frame(0x35, 0, payload).encode().inputStream(), desktop = true))
    }
}
