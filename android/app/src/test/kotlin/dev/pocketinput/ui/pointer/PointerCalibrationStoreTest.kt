package dev.pocketinput.ui.pointer

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerCalibrationStoreTest {
    private val left = PointerDisplay(1280, 1024, 1, false, -1280, -120)
    private val right = PointerDisplay(1920, 1080, 0, true, 0, 0)
    private val layout = "1234567890abcdef1234567890abcdef12345678"
    private val models = linkedMapOf(
        left.id to fit(left).translated(PointerPoint(23.0, -45.5)),
        right.id to fit(right).translated(PointerPoint(-80.0, 9.25)),
    )

    @Test
    fun roundTripRestoresBothCalibrationsAndTheirRecentering() {
        val record = checkNotNull(PointerCalibrationCodec.encode(layout, models))
        val restored = PointerCalibrationCodec.decode(record, layout, listOf(right, left))
        assertEquals(listOf(left.id, right.id), restored.keys.toList())
        for (display in listOf(left, right)) {
            val original = models.getValue(display.id)
            val recovered = restored.getValue(display.id)
            assertEquals(original.snapshot.shift, recovered.snapshot.shift)
            val direction = ray(display, PointerPoint(485.3, 728.4))
            val before = checkNotNull(original.project(direction))
            val after = checkNotNull(recovered.project(direction))
            assertEquals(0.0, before.distanceTo(after), 1e-9)
            assertTrue(checkNotNull(recovered.directionTo(before)).dot(direction) > 0.999999)
        }
    }

    @Test
    fun restoringBothModelsPrefersTheMostRecentlyAlignedMonitor() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        assertTrue(state.beginRestore())
        state.completeRestore(models)
        assertEquals(right.id, state.committedDisplayId)

        val aligned = models.getValue(left.id).translated(PointerPoint(-20.0, 10.0))
        state.submit(left.id, aligned, afterAcceptance = 1)
        assertTrue(state.accept(2))
        assertEquals(left.id, state.committedDisplayId)

        val record = checkNotNull(PointerCalibrationCodec.encode(layout, state.persistableCalibrations))
        val found = PointerCalibrationCodec.decode(record, layout, listOf(left, right))
        val reconnected = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        assertTrue(reconnected.beginRestore())
        reconnected.completeRestore(found)
        assertEquals(left.id, reconnected.committedDisplayId)
        assertEquals(aligned.snapshot.shift, found.getValue(left.id).snapshot.shift)
        assertEquals(models.getValue(right.id).snapshot.shift, found.getValue(right.id).snapshot.shift)
    }

    @Test
    fun differentLayoutOrUnknownMonitorCannotRestoreAnyModels() {
        val record = checkNotNull(PointerCalibrationCodec.encode(layout, models))
        assertTrue(PointerCalibrationCodec.decode(record, "0".repeat(40), listOf(right, left)).isEmpty())
        assertTrue(PointerCalibrationCodec.decode(record, layout, listOf(right, left.copy(id = 2))).isEmpty())
        assertTrue(PointerCalibrationCodec.decode(record, layout, listOf(right, left.copy(height = 768))).isEmpty())
    }

    @Test
    fun invalidPayloadsCannotRestorePartialCalibration() {
        val displays = listOf(right, left)
        val record = checkNotNull(PointerCalibrationCodec.encode(layout, models))
        val bytes = Base64.getDecoder().decode(record)
        val index = bytes.size / 2
        bytes[index] = (bytes[index].toInt() xor 1).toByte()
        val corrupt = Base64.getEncoder().encodeToString(bytes)
        val invalidShift = models + (left.id to models.getValue(left.id).translated(PointerPoint(Double.NaN, 0.0)))
        val invalidRecord = checkNotNull(PointerCalibrationCodec.encode(layout, invalidShift))
        for (invalid in listOf(record.dropLast(8), corrupt, invalidRecord, "not base64!", "A".repeat(64_001))) {
            assertTrue(PointerCalibrationCodec.decode(invalid, layout, displays).isEmpty())
        }
    }

    @Test
    fun timedOutReplacementCanReconnectUntilTheAgentAcknowledgesIt() {
        val state = PointerCalibrationState(multiDisplay = true, absoluteHeading = true)
        assertTrue(state.beginRestore())
        state.completeRestore(models)
        val proposal = state.submit(right.id, fit(right), afterAcceptance = 1)
        assertFalse(state.needsReconnect(currentAcceptance = 1))
        state.timeout(proposal)
        assertTrue(state.needsReconnect(currentAcceptance = 1))
        assertFalse(state.needsReconnect(currentAcceptance = 2))
        assertTrue(state.accept(2))
        assertFalse(state.needsReconnect(currentAcceptance = 2))
    }

    private fun fit(display: PointerDisplay): PointerCalibration {
        val right = display.width - 25.0
        val bottom = display.height - 25.0
        val points = listOf(PointerPoint(24.0, 24.0), PointerPoint(right, 24.0),
            PointerPoint(right, bottom), PointerPoint(24.0, bottom))
        return checkNotNull(PointerCalibration.fit(points.map { ray(display, it) }, points))
    }

    private fun ray(display: PointerDisplay, point: PointerPoint) = checkNotNull(PointerRay(
        (checkNotNull(display.left) + point.x) / 2600.0, 1.0, -(checkNotNull(display.top) + point.y) / 2600.0,
    ).unit())
}
