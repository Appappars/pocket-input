package dev.pocketinput.agent

import dev.pocketinput.agent.PointerLoopbackTest.Drive
import dev.pocketinput.ui.pointer.PointerFeedback
import dev.pocketinput.ui.pointer.PointerPoint
import dev.pocketinput.ui.pointer.PointerPracticeSample
import dev.pocketinput.ui.pointer.evaluatePointerPractice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class PointerPracticeLoopbackTest {
    @Test
    fun practiceMeasuresEightTargetsThenAppliesTheImprovedAim() = loopback(
        listOf("ABS 13111 27985", "ABS 10243 21863"),
        Drive::practiceAim,
        recordButtons = true,
    )

    @Test
    fun recenterAcknowledgementMovesTheCursorWithoutClickingOrClaimingGyroMotion() = loopback(
        listOf("ABS 13111 27985", "ABS 13111 27985"),
        Drive::recenter,
        recordButtons = true,
    )
}

private fun Drive.practiceAim() {
    withAgent { agent ->
        agent.start()
        val geometry = checkNotNull(await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }.geometry)
        assertTrue(geometry.aimPractice)
        val display = geometry.displays.single { !it.primary }
        val base = calibrateMonitor(agent, display).calibration
        val origin = PointerPoint(checkNotNull(display.left).toDouble(), checkNotNull(display.top).toDouble())
        val bias = PointerPoint(20.0, -15.0)
        val accepted = checkNotNull(agent.snapshot.geometry).calibrationAccepted
        send(agent, AgentWire.CALIB_BEGIN, AgentWire.PRACTICE_MODE, display.id)
        val samples = List(AgentWire.PRACTICE_TARGETS) { index ->
            val step = AgentWire.PRACTICE_FIRST_MARKER + index
            val anchor = checkNotNull(await { it.anchor?.flags == step && it.anchor.display == display.id }.anchor)
            val ray = virtualRay(origin + anchor.point + bias)
            val yaw = ray.yawHundredths()
            val pitch = ray.pitchHundredths()
            send(agent, AgentWire.CALIB_CORNER, step, yaw, yaw shr 8, pitch, pitch shr 8)
            PointerPracticeSample(anchor.point, ray, headingReady = true)
        }
        val result = checkNotNull(evaluatePointerPractice(base, display, samples))
        val correction = checkNotNull(result.calibration)
        assertEquals(25.0, result.beforeError, 0.01)
        assertEquals(0.0, checkNotNull(result.afterError), 0.01)
        send(agent, AgentWire.CALIB_END, 0, 0, 0)
        await { it.geometry?.feedback == PointerFeedback.READY && it.geometry.calibrationAccepted > accepted }
        val projected = checkNotNull(correction.project(virtualRay(origin + PointerPoint(500.0, 400.0) + bias)))
        val command = AgentWire.absolute(projected.x.roundToInt(), projected.y.roundToInt(), display.id, false)
        assertTrue(agent.enqueue(listOf(command)))
        awaitInputFence(agent)
    }
}

private fun Drive.recenter() {
    withAgent { agent ->
        agent.start()
        val geometry = checkNotNull(await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }.geometry)
        val display = geometry.displays.single { !it.primary }
        calibrateMonitor(agent, display)
        val before = checkNotNull(agent.snapshot.geometry).calibrationAccepted

        send(agent, AgentWire.CALIB_BEGIN, 1, display.id)
        val mark = checkNotNull(await { it.anchor?.flags == 5 && it.anchor.display == display.id }.anchor)
        assertEquals(PointerPoint((display.width / 2).toDouble(), (display.height / 2).toDouble()), mark.point)
        assertTrue(agent.enqueue(AgentWire.recenterAndAccept(-15, 9), geometry.sessionId))
        val confirmation = await { it.geometry?.feedback == PointerFeedback.READY && it.geometry.calibrationAccepted > before }
        assertEquals(null, confirmation.geometry?.appliedAtNanos)
    }
}

internal fun loopback(
    expected: List<String>, drive: (Drive) -> Unit, recordButtons: Boolean = false, simulateSnip: Boolean = false,
    simulateDesktop: Boolean = false,
) {
    val python = System.getenv("POCKETINPUT_TEST_PYTHON")
    assumeTrue("Set POCKETINPUT_TEST_PYTHON to run against the Python agent", !python.isNullOrBlank())
    val fixture = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .map { it.resolve("agent/tests/pointer_loopback_peer.py") }
        .first { Files.isRegularFile(it) }

    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        server.soTimeout = 10_000
        val args = mutableListOf(checkNotNull(python), "-B", "-u", fixture.toString(), server.localPort.toString())
        if (simulateDesktop) args.add("--desktop")
        if (simulateSnip) args.add("--simulate-snip")
        val peer = ProcessBuilder(args)
            .redirectErrorStream(true).start()
        try {
            val socket = try {
                server.accept()
            } catch (error: SocketTimeoutException) {
                val output = if (peer.isAlive) "" else peer.inputStream.bufferedReader().use { it.readText() }
                throw AssertionError("Python peer did not connect: " + output, error)
            }
            drive(Drive(SocketChannel(socket)))
            assertTrue("Python peer did not exit", peer.waitFor(10, TimeUnit.SECONDS))
            val output = peer.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 0, peer.exitValue())
            assertEquals(
                output,
                expected,
                output.lineSequence().filter {
                    it.startsWith("ABS ") || it.startsWith("MOVE ") || recordButtons && it.startsWith("BTN ")
                }.toList(),
            )
        } finally {
            if (peer.isAlive) peer.destroyForcibly()
            peer.waitFor(5, TimeUnit.SECONDS)
        }
    }
}

private class SocketChannel(private val socket: Socket) : AgentChannel {
    override val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    override val address = "loopback"
    override val peer = "synthetic PC"
    override val medium = AgentWire.RFCOMM

    override fun write(data: ByteArray) = output.write(data)
    override fun close() = socket.close()
}
