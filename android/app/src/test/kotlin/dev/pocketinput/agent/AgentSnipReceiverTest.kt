package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

class AgentSnipReceiverTest {
    @get:Rule val files = TemporaryFolder()

    private var now = 0L
    private val reports = mutableListOf<SnipState>()
    private fun receiver(validate: (File) -> Boolean = { true }) =
        AgentSnipReceiver({ files.newFile() }, validate, { reports.add(it) }, { now })

    @Test
    fun readyRequiresBeginExactBytesAndComplete() {
        val receiver = receiver()
        val (id, wire) = request(receiver)
        assertFalse(receiver.request())
        val png = png()
        begin(receiver, wire, png.size)
        assertEquals(SnipState.Receiving(id), reports.last())
        chunk(receiver, wire, png.copyOfRange(0, 9))
        chunk(receiver, wire, png.copyOfRange(9, png.size))
        assertEquals(SnipState.Receiving(id), reports.last())
        status(receiver, wire, 3)
        val ready = reports.last() as SnipState.Ready
        assertEquals(id, ready.id)
        assertArrayEquals(png, ready.file.readBytes())
        receiver.interrupt()
        assertTrue(ready.file.isFile)
    }

    @Test
    fun unsolicitedOrForeignIdsCannotCreateFiles() {
        val receiver = receiver()
        assertThrows(ProtocolException::class.java) { begin(receiver, bytes(1, 0), 300) }
        val (_, wire) = request(receiver)
        assertThrows(ProtocolException::class.java) { begin(receiver, bytes(0, 0), 300) }
        assertThrows(ProtocolException::class.java) { begin(receiver, bytes(2, 0), 300) }
        assertTrue(files.root.listFiles()!!.isEmpty())
        val png = png()
        begin(receiver, wire, png.size)
        chunk(receiver, wire, png)
        status(receiver, wire, 3)
        assertTrue(reports.last() is SnipState.Ready)
    }

    @Test
    fun cancelledTransferDiscardsLateFramesAndItsTemporaryFile() {
        val receiver = receiver()
        val (id, wire) = request(receiver)
        val png = png()
        begin(receiver, wire, png.size)
        chunk(receiver, wire, png.copyOfRange(0, 5))
        receiver.cancel(id + 1)
        assertEquals(SnipState.Receiving(id), reports.last())
        receiver.cancel(id)
        assertEquals(SnipState.Cancelled(id), reports.last())
        val cancel = receiver.poll()!!
        assertEquals(AgentWire.SNIP_CANCEL, cancel.type)
        assertArrayEquals(wire, cancel.payload)

        val (next, nextWire) = request(receiver)
        assertFalse(wire.contentEquals(nextWire))
        chunk(receiver, wire, png.copyOfRange(5, png.size))
        status(receiver, wire, 3)
        assertEquals(SnipState.Pending(next), reports.last())
        assertTrue(files.root.listFiles()!!.isEmpty())
    }

    @Test
    fun cancellationBeforeWriteDoesNotOpenAWindowsSelection() {
        val receiver = receiver()
        assertTrue(receiver.request())
        val id = reports.last().id
        receiver.cancel(id)
        assertNull(receiver.poll())
        assertEquals(SnipState.Cancelled(id), reports.last())
    }

    @Test
    fun totalAndIdleTimeoutsCancelAndRemovePartialFiles() {
        val receiver = receiver()
        val (id, _) = request(receiver)
        now = 90_000L
        receiver.expire()
        assertEquals(SnipState.Failed(id, SnipFailure.TIMEOUT), reports.last())
        assertEquals(AgentWire.SNIP_CANCEL, receiver.poll()?.type)

        val (next, wire) = request(receiver)
        begin(receiver, wire, 200)
        now += 19_999L
        receiver.expire()
        assertEquals(SnipState.Receiving(next), reports.last())
        chunk(receiver, wire, bytes(1))
        now += 20_000L
        receiver.expire()
        assertEquals(SnipState.Failed(next, SnipFailure.TIMEOUT), reports.last())
        assertEquals(AgentWire.SNIP_CANCEL, receiver.poll()?.type)
        assertTrue(files.root.listFiles()!!.isEmpty())
    }

    @Test
    fun largeOrInconsistentStreamsNeverReachTheDecoder() {
        var decoded = false
        val receiver = receiver {
            decoded = true
            false
        }
        val (first, tooLarge) = request(receiver)
        begin(receiver, tooLarge, AgentSnipReceiver.MAX_BYTES + 1)
        assertEquals(SnipState.Failed(first, SnipFailure.INVALID_IMAGE), reports.last())
        assertEquals(AgentWire.SNIP_CANCEL, receiver.poll()?.type)

        val (second, tooLong) = request(receiver)
        begin(receiver, tooLong, 2)
        chunk(receiver, tooLong, bytes(1, 2, 3))
        assertEquals(SnipState.Failed(second, SnipFailure.INVALID_IMAGE), reports.last())
        assertEquals(AgentWire.SNIP_CANCEL, receiver.poll()?.type)

        val (third, tooShort) = request(receiver)
        begin(receiver, tooShort, 40)
        chunk(receiver, tooShort, bytes(1, 2, 3))
        status(receiver, tooShort, 3)
        assertEquals(SnipState.Failed(third, SnipFailure.INVALID_IMAGE), reports.last())
        assertTrue(files.root.listFiles()!!.isEmpty())
        assertFalse(decoded)
    }

    @Test
    fun oversizedDimensionsAndCorruptPngAreRejectedBeforeDecoding() {
        var decoded = false
        val receiver = receiver {
            decoded = true
            false
        }
        val tooWide = png().withDimensions(4097, 1)
        val tooManyPixels = png().withDimensions(4096, 4096)
        val invalidCrc = png().apply { this[lastIndex] = 0 }
        for (data in listOf(tooWide, tooManyPixels, invalidCrc, png() + bytes(1), bytes(1, 2, 3))) {
            val (id, wire) = request(receiver)
            begin(receiver, wire, data.size)
            chunk(receiver, wire, data)
            status(receiver, wire, 3)
            assertEquals(SnipState.Failed(id, SnipFailure.INVALID_IMAGE), reports.last())
            assertTrue(files.root.listFiles()!!.isEmpty())
        }
        assertFalse(decoded)
    }

    @Test
    fun interruptedValidationCannotResurrectAnImage() {
        val decoding = CountDownLatch(1)
        val complete = CountDownLatch(1)
        val receiver = receiver {
            decoding.countDown()
            complete.await(3, TimeUnit.SECONDS)
        }
        val (id, wire) = request(receiver)
        val png = png()
        begin(receiver, wire, png.size)
        chunk(receiver, wire, png)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val finish = executor.submit { status(receiver, wire, 3) }
            assertTrue(decoding.await(3, TimeUnit.SECONDS))
            receiver.interrupt()
            complete.countDown()
            finish.get(3, TimeUnit.SECONDS)
            assertEquals(SnipState.Failed(id, SnipFailure.DISCONNECTED), reports.last())
            assertTrue(files.root.listFiles()!!.isEmpty())
        } finally {
            complete.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun extendedFrameSizeOnlyAppliesToNegotiatedSnipChunks() {
        val largest = AgentWire.Frame(AgentWire.SNIP_CHUNK, 9, ByteArray(240)).encode()
        assertEquals(244, largest.size)
        assertEquals(240, AgentWire.readFrame(ByteArrayInputStream(largest), allowSnip = true).payload.size)
        assertThrows(ProtocolException::class.java) { AgentWire.readFrame(ByteArrayInputStream(largest)) }
        for ((type, length) in listOf(
            AgentWire.SNIP_CHUNK to 241, AgentWire.SNIP_CHUNK to 2, AgentWire.SNIP_STATUS to 4,
            AgentWire.SNIP_BEGIN to 5, AgentWire.HEARTBEAT to 7,
        )) {
            val input = ByteArrayInputStream(AgentWire.Frame(type, 0, ByteArray(length)).encode())
            assertThrows(ProtocolException::class.java) { AgentWire.readFrame(input, allowSnip = true) }
            assertEquals(length, input.available())
        }
        assertEquals(9, AgentWire.u8(AgentWire.hello(AgentWire.RFCOMM, snip = true).payload, 1))
        assertEquals(6, AgentWire.u8(AgentWire.hello(AgentWire.BLE, snip = true).payload, 1))
    }

    @Test
    fun desktopRequestedSnipUsesTheDesktopIdWithoutChangingPhoneIds() {
        val receiver = receiver()
        val desktop = 40001
        assertFalse(receiver.request(desktopId = desktop))
        assertTrue(receiver.request(desktopId = desktop, desktopCommands = true))
        val command = receiver.poll()!!
        assertEquals(AgentWire.SNIP_REQUEST, command.type)
        assertEquals(desktop, AgentWire.u16(command.payload, 0))
        status(receiver, command.payload, 0)
        status(receiver, command.payload, 0)
        assertFalse(receiver.request(desktopId = desktop, desktopCommands = true))
        assertTrue(receiver.request(desktopCommands = true))
        val local = receiver.poll()!!
        assertEquals(1, AgentWire.u16(local.payload, 0))
        status(receiver, local.payload, 0)
    }

    @Test
    fun staleProgressDoesNotReplaceCancellationOrASecondRequest() {
        val pending = SnipState.Pending(7)
        val receiving = SnipState.Receiving(7)
        val cancelled = SnipState.Cancelled(7)
        val next = SnipState.Pending(8)
        assertTrue(pending.accepts(receiving))
        assertTrue(receiving.accepts(cancelled))
        assertFalse(cancelled.accepts(receiving))
        assertFalse(cancelled.accepts(pending))
        assertTrue(cancelled.accepts(next))
        assertFalse(next.accepts(cancelled))
    }

    private fun request(receiver: AgentSnipReceiver): Pair<Long, ByteArray> {
        assertTrue(receiver.request())
        val command = receiver.poll()!!
        assertEquals(AgentWire.SNIP_REQUEST, command.type)
        assertFalse(command.reliable)
        return reports.last().id to command.payload
    }

    private fun begin(receiver: AgentSnipReceiver, id: ByteArray, size: Int) =
        receive(receiver, AgentWire.SNIP_BEGIN, id + bytes(size, size shr 8, size shr 16, size shr 24))

    private fun chunk(receiver: AgentSnipReceiver, id: ByteArray, data: ByteArray) =
        receive(receiver, AgentWire.SNIP_CHUNK, id + data)

    private fun status(receiver: AgentSnipReceiver, id: ByteArray, result: Int) =
        receive(receiver, AgentWire.SNIP_STATUS, id + bytes(result))

    private fun receive(receiver: AgentSnipReceiver, type: Int, data: ByteArray) {
        receiver.receive(AgentWire.Frame(type, 0, data))
    }

    private fun png(): ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAFElEQVR4nGP4z8DAAMIM/////w8AH+4F+7C4l8kAAAAASUVORK5CYII=",
    )

    private fun ByteArray.withDimensions(width: Int, height: Int): ByteArray = apply {
        val header = ByteBuffer.wrap(this)
        header.putInt(16, width)
        header.putInt(20, height)
        val crc = CRC32().apply { update(this@withDimensions, 12, 17) }
        header.putInt(29, crc.value.toInt())
    }
}
