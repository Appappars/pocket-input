package dev.pocketinput.agent

import dev.pocketinput.agent.AgentWire.bytes
import dev.pocketinput.ui.pointer.CenterCheck
import dev.pocketinput.ui.pointer.PointerCalibration
import dev.pocketinput.ui.pointer.PointerCalibrationState
import dev.pocketinput.ui.pointer.PointerDisplay
import dev.pocketinput.ui.pointer.PointerCornerCapture
import dev.pocketinput.ui.pointer.PointerFeedback
import dev.pocketinput.ui.pointer.PointerMotion
import dev.pocketinput.ui.pointer.PointerPoint
import dev.pocketinput.ui.pointer.PointerRay
import dev.pocketinput.ui.pointer.PointerSample
import dev.pocketinput.ui.pointer.RotationAimDisplay
import dev.pocketinput.ui.pointer.RotationPointerTracking
import dev.pocketinput.ui.pointer.checkPointerCorner
import dev.pocketinput.ui.pointer.centerCheck
import dev.pocketinput.ui.pointer.optical.OpticalObservation
import dev.pocketinput.ui.pointer.optical.OpticalPoint
import dev.pocketinput.ui.pointer.optical.OpticalPreviewTransform
import dev.pocketinput.ui.pointer.optical.opticalFinderPositions
import dev.pocketinput.ui.pointer.optical.readOpticalScreen
import dev.pocketinput.ui.pointer.spatial.SpatialFrame
import dev.pocketinput.ui.pointer.spatial.SpatialPose
import dev.pocketinput.ui.pointer.spatial.projectSpatialPointer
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt
import kotlin.math.roundToInt

class PointerLoopbackTest {
    @Test
    fun restoresWindowsCalibrationInAFreshSessionWithoutShowingAnyMarkers() = loopback(
        listOf("ABS 26222 6559", "ABS 0 0"),
        Drive::restoreDisplays,
    )

    @Test
    fun calibratedPointerMovesAlongBothAxesThroughThePythonInputWorker() = loopback(
        listOf("ABS 6556 13118", "ABS 19667 13118", "ABS 19667 39354"),
        Drive::calibrateAndMove,
    )

    @Test
    fun cameraPointerMovesVerticallyWithoutChangingOrientationThroughThePythonInputWorker() = loopback(
        listOf("ABS 13111 28040", "ABS 13111 22355", "ABS 13111 33560"),
        Drive::calibrateSpatialAndMove,
    )

    @Test
    fun opticalPointerMovesAcrossTheSecondaryMonitorWithoutTurningThePhone() = loopback(
        listOf("ABS 9178 28695", "ABS 13111 28695", "ABS 17044 28695", "ABS 17044 22410"),
        Drive::trackOpticalMarker,
    )

    @Test
    fun holdsAndDragsAcrossTwoIndependentlyCalibratedMonitors() = loopback(
        listOf("ABS 13111 32795", "ABS 13111 32795", "BTN 0 1", "ABS 26202 32795", "ABS 26222 32795", "BTN 0 0"),
        Drive::dragAcrossMonitors,
        recordButtons = true,
    )

    private fun loopback(expected: List<String>, drive: (Drive) -> Unit, recordButtons: Boolean = false) {
        val python = System.getenv("POCKETINPUT_TEST_PYTHON")
        assumeTrue("Set POCKETINPUT_TEST_PYTHON to run against the Python agent", !python.isNullOrBlank())
        val fixture = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("agent/tests/pointer_loopback_peer.py") }
            .first { Files.isRegularFile(it) }

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            val peer = ProcessBuilder(checkNotNull(python), "-B", "-u", fixture.toString(), server.localPort.toString())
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
                    output.lineSequence().filter { it.startsWith("ABS ") || recordButtons && it.startsWith("BTN ") }.toList(),
                )
            } finally {
                if (peer.isAlive) peer.destroyForcibly()
                peer.waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    private class Drive(private val channel: AgentChannel) {
        private val snapshots = LinkedBlockingQueue<AgentSession.Snapshot>()
        private val failure = LinkedBlockingQueue<AgentSession.Failure>()
        private val state = PointerCalibrationState()

        fun restoreDisplays() {
            val key = ByteArray(16) { it.toByte() }
            AgentSession(channel, key.copyOf(), { snapshots.add(it) }, { failure.add(it) }).use { agent ->
                agent.start()
                val geometry = checkNotNull(await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }.geometry)
                assertEquals(AgentWire.calibrationScope(key), geometry.profile?.scope)
                val acknowledged = LinkedBlockingQueue<Boolean>()
                val commands = geometry.displays.map { AgentWire.Command(AgentWire.CAL_RESTORE, bytes(it.id, 0)) }
                assertTrue(agent.enqueue(commands, geometry.sessionId) { acknowledged.add(it) })
                assertEquals(true, acknowledged.poll(5, TimeUnit.SECONDS))
                val restored = await { it.geometry?.feedback == PointerFeedback.READY }
                assertEquals(null, restored.anchor)
                for (display in geometry.displays) {
                    assertTrue(agent.enqueue(listOf(AgentWire.absolute(0, 0, display.id, droppable = true))))
                    awaitInputFence(agent)
                }
            }
        }

        fun dragAcrossMonitors() {
            AgentSession(channel, ByteArray(16) { it.toByte() }, { snapshots.add(it) }, { failure.add(it) }).use { agent ->
                agent.start()
                val geometry = checkNotNull(await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }.geometry)
                assertTrue(geometry.multiDisplay)
                val primary = geometry.displays.single { it.primary }
                val secondary = geometry.displays.single { !it.primary }
                assertEquals(0, primary.left)
                assertEquals(0, primary.top)
                assertEquals(-1280, secondary.left)
                assertEquals(-120, secondary.top)
                val models = listOf(
                    calibrateMonitor(agent, primary),
                    calibrateMonitor(agent, secondary),
                )
                var now = 1_000_000_000L
                val tracking = RotationPointerTracking(models, smooth = false, sampleClock = { now })
                val handoff = LinkedBlockingQueue<() -> Unit>()
                fun aim(x: Double, y: Double, ms: Long) {
                    now += ms * 1_000_000
                    tracking.offer(PointerSample(now, virtualRay(PointerPoint(x, y))), {}, { exit, entry, freshness, complete ->
                        val first = AgentWire.absolute(exit.point.x.roundToInt(), exit.point.y.roundToInt(), exit.display.id, false)
                        val second = AgentWire.absolute(entry.point.x.roundToInt(), entry.point.y.roundToInt(), entry.display.id, false)
                        agent.enqueueAbsolutePair(first, second, geometry.sessionId, System.nanoTime() / 1_000_000 + freshness) {
                            sent -> handoff.add { complete(sent) }
                        }
                    }) { px, py, display, _ ->
                        agent.enqueue(listOf(AgentWire.absolute(px, py, display, droppable = true)))
                    }
                }
                aim(-640.0, 480.0, 0)
                aim(-640.0, 480.0, 40)
                awaitInputFence(agent)
                val first = checkNotNull(await { it.geometry?.feedback == PointerFeedback.MOVEMENT_APPLIED }.geometry)
                val press = LinkedBlockingQueue<Boolean>()
                assertTrue(tracking.atCurrentAim { x, y, display, _ ->
                    agent.setButtons(
                        1, true, geometry.sessionId, AgentWire.absolute(x, y, display, droppable = false), Long.MAX_VALUE,
                    ) { press.add(it) }
                })
                assertEquals(true, press.poll(5, TimeUnit.SECONDS))
                aim(480.0, 480.0, 5)
                aim(480.0, 480.0, 5)
                checkNotNull(handoff.poll(5, TimeUnit.SECONDS)).invoke()
                awaitInputFence(agent)
                await { (it.geometry?.appliedAtNanos ?: 0) > checkNotNull(first.appliedAtNanos) }
                assertTrue(agent.setButtons(1, false, geometry.sessionId))
                awaitInputFence(agent)
            }
        }

        private fun calibrateMonitor(agent: AgentSession, display: PointerDisplay): RotationAimDisplay {
            val origin = PointerPoint(checkNotNull(display.left).toDouble(), checkNotNull(display.top).toDouble())
            val accepted = checkNotNull(agent.snapshot.geometry).calibrationAccepted
            send(agent, AgentWire.CALIB_BEGIN, 0, display.id)
            val points = mutableListOf<PointerPoint>()
            val rays = mutableListOf<PointerRay>()
            for (step in 0..3) {
                val anchor = checkNotNull(await { it.anchor?.flags == step && it.anchor.display == display.id }.anchor)
                val ray = virtualRay(origin + anchor.point)
                points += anchor.point
                rays += ray
                val yaw = ray.yawHundredths()
                val pitch = ray.pitchHundredths()
                send(agent, AgentWire.CALIB_CORNER, step, yaw, yaw shr 8, pitch, pitch shr 8)
            }
            await { it.anchor?.flags == 4 && it.anchor.display == display.id }
            send(agent, AgentWire.CALIB_END, 0, 0, 0)
            await { it.geometry?.feedback == PointerFeedback.READY && it.geometry.calibrationAccepted > accepted }
            return RotationAimDisplay(display, checkNotNull(PointerCalibration.fit(rays, points)))
        }

        private fun virtualRay(point: PointerPoint) =
            checkNotNull(PointerRay(point.x / 2600.0, 1.0, -point.y / 2600.0).unit())

        fun trackOpticalMarker() {
            AgentSession(channel, ByteArray(16) { it.toByte() }, { snapshots.add(it) }, { failure.add(it) }).use { agent ->
                agent.start()
                val ready = checkNotNull(await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }.geometry)
                assertTrue(ready.opticalControl)
                val display = ready.displays.single { !it.primary }
                send(agent, AgentWire.CALIB_BEGIN, 3, display.id)
                await { it.geometry?.feedback == PointerFeedback.CALIBRATING }
                val armed = LinkedBlockingQueue<Boolean>()
                assertTrue(agent.enqueue(
                    listOf(AgentWire.Command(AgentWire.CALIB_BEGIN, bytes(4, display.id))),
                    complete = { armed.add(it) },
                ))
                assertEquals(true, armed.poll(5, TimeUnit.SECONDS))
                await { it.geometry?.feedback == PointerFeedback.READY }

                val finders = checkNotNull(opticalFinderPositions(display))
                val preview = OpticalPreviewTransform(0.001, 0.0, 0.0, 0.0, 0.001, 0.0)
                val motion = PointerMotion()
                val positions = listOf(-0.15 to 0.01, 0.0 to 0.01, 0.15 to 0.01, 0.15 to -0.08)
                positions.forEachIndexed { index, (right, down) ->
                    val now = (index + 1) * 33_000_000L
                    val points = finders.map { (x, y) ->
                        OpticalPoint(500 + 700 * (x - right) / 1.5, 500 + 700 * (y - down) / 1.5)
                    }
                    val frame = OpticalObservation(now, 1000, 1000, points, preview, null)
                    val position = checkNotNull(readOpticalScreen(frame, display)?.aim)
                    motion.offer(position, now, display) { x, y, monitor ->
                        agent.enqueue(listOf(AgentWire.absolute(x, y, monitor, droppable = true)))
                    }
                    awaitInputFence(agent)
                }
                await { it.geometry?.feedback == PointerFeedback.MOVEMENT_APPLIED }
                send(agent, AgentWire.CALIB_END, 1, 0, 0)
                await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }
            }
        }

        fun calibrateSpatialAndMove() {
            val key = ByteArray(16) { it.toByte() }
            AgentSession(channel, key, { snapshots.add(it) }, { failure.add(it) }).use { agent ->
                agent.start()
                val ready = checkNotNull(await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }.geometry)
                assertTrue(ready.spatialPointer)
                val display = ready.displays.single { !it.primary }
                send(agent, AgentWire.CALIB_BEGIN, 2, display.id)
                val showing = await { it.geometry?.feedback == PointerFeedback.CALIBRATING }
                assertEquals(null, showing.anchor)
                send(agent, AgentWire.CALIB_END, 0, 0, 0)
                val accepted = checkNotNull(await { it.geometry?.feedback == PointerFeedback.READY }.geometry)
                assertEquals(1L, accepted.calibrationAccepted)

                val marker = SpatialPose(0f, 0f, 0f, 0f, 0f, 0f, 1f)
                val half = sqrt(0.5f)
                val camera = SpatialPose(0f, 1f, 0f, -half, 0f, 0f, half)
                val motion = PointerMotion()
                listOf(0.001f, -0.06f, 0.06f).forEachIndexed { index, z ->
                    val now = (index + 1) * 16_000_000L
                    val frame = SpatialFrame(now, camera.copy(tz = z), marker, 0.24f, 0.24f)
                    val position = checkNotNull(projectSpatialPointer(frame, display))
                    motion.offer(position, now, display) { x, y, monitor ->
                        agent.enqueue(listOf(AgentWire.absolute(x, y, monitor, droppable = true)))
                    }
                    awaitInputFence(agent)
                }
                await { it.geometry?.feedback == PointerFeedback.MOVEMENT_APPLIED }
            }
        }

        fun calibrateAndMove() {
            val key = ByteArray(16) { it.toByte() }
            AgentSession(channel, key, { snapshots.add(it) }, { failure.add(it) }).use { agent ->
                agent.start()
                val ready = await { it.geometry?.feedback == PointerFeedback.NEEDS_CALIBRATION }
                val display = checkNotNull(ready.geometry).displays.single { !it.primary }
                assertEquals(1, display.id)

                send(agent, AgentWire.CALIB_BEGIN, 0, display.id)
                val points = mutableListOf<PointerPoint>()
                val rays = mutableListOf<PointerRay>()
                var solved: PointerCalibration? = null
                for (step in 0..3) {
                    val anchor = checkNotNull(await { it.anchor?.flags == step }.anchor)
                    if (step == 1) {
                        val duplicate = checkPointerCorner(rays, points, rays.first(), anchor.point)
                        assertEquals(PointerCornerCapture.Issue.Repeated(0), duplicate)
                        assertEquals(anchor, agent.snapshot.anchor)
                    }
                    val ray = checkNotNull(rayAt(anchor.point).unit())
                    val capture = checkPointerCorner(rays, points, ray, anchor.point) as PointerCornerCapture.Accepted
                    solved = capture.model
                    val yaw = ray.yawHundredths()
                    val pitch = ray.pitchHundredths()
                    send(agent, AgentWire.CALIB_CORNER, step, yaw, yaw shr 8, pitch, pitch shr 8)
                    points += anchor.point
                    rays += ray
                }
                val marker = checkNotNull(await { it.anchor?.flags == 4 }.anchor)
                val target = marker.point
                val model = checkNotNull(solved)
                assertEquals(0.0, checkNotNull(model.project(checkNotNull(model.directionTo(target)))).distanceTo(target), 0.01)
                val missed = checkNotNull(model.project(rayAt(target + PointerPoint(80.0, 0.0))))
                assertEquals(CenterCheck.RETRY, centerCheck(missed.distanceTo(target)))
                assertEquals(marker, agent.snapshot.anchor)
                val approximate = checkNotNull(model.project(rayAt(target + PointerPoint(24.0, 0.0))))
                assertEquals(CenterCheck.WARN, centerCheck(approximate.distanceTo(target)))
                state.submit(display.id, model, afterAcceptance = 0)
                send(agent, AgentWire.CALIB_END, 0, 2400 and 255, 2400 shr 8)
                val accepted = checkNotNull(await { it.geometry?.feedback == PointerFeedback.READY }.geometry)
                assertEquals(1L, accepted.calibrationAccepted)
                state.accept(accepted.calibrationAccepted)

                val calibrated = checkNotNull(state.calibration).model
                val motion = PointerMotion()
                val positions = listOf(PointerPoint(320.0, 240.0), PointerPoint(960.0, 240.0), PointerPoint(960.0, 720.0))
                positions.forEachIndexed { index, point ->
                    val projected = checkNotNull(calibrated.project(rayAt(point)))
                    assertEquals(0.0, projected.distanceTo(point), 0.01)
                    motion.offer(projected, (index + 1) * 16_000_000L, display) { x, y, monitor ->
                        agent.enqueue(listOf(AgentWire.absolute(x, y, monitor, droppable = true)))
                    }
                    awaitInputFence(agent)
                }
                await { it.geometry?.feedback == PointerFeedback.MOVEMENT_APPLIED }
            }
        }

        private fun rayAt(point: PointerPoint) =
            PointerRay((point.x - 640) / 1000, 1.0, (512 - point.y) / 1000)

        private fun awaitInputFence(agent: AgentSession) {
            val applied = LinkedBlockingQueue<Boolean>()
            assertTrue(agent.enqueue(
                listOf(AgentWire.Command(AgentWire.MODIFIERS, bytes(0, 0xff))),
                complete = { applied.add(it) },
            ))
            assertEquals(true, applied.poll(5, TimeUnit.SECONDS))
        }

        private fun send(agent: AgentSession, type: Int, vararg args: Int) {
            assertTrue(agent.enqueue(listOf(AgentWire.Command(type, bytes(*args)))))
        }

        private fun await(matches: (AgentSession.Snapshot) -> Boolean): AgentSession.Snapshot {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val next = snapshots.poll(200, TimeUnit.MILLISECONDS)
                if (next != null && matches(next)) return next
                val failed = failure.poll()
                check(failed == null) { "Agent session ended: $failed" }
            }
            error("Expected agent state did not arrive")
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
}
