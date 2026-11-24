package dev.pocketinput.ui.trackpad

import dev.pocketinput.data.SettingsState
import dev.pocketinput.ui.trackpad.TrackpadAction.CancelScroll
import dev.pocketinput.ui.trackpad.TrackpadAction.Wheel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PointerScrollGesturesTest {
    @Test
    fun shortDragsAccumulateAndUseTheWheelRateLimit() {
        val actions = mutableListOf<TrackpadAction>()
        val gestures = TrackpadGestures(
            SettingsState(), 1f, singleFinger = TrackpadSingleFinger.VERTICAL_WHEEL, emit = { actions += it },
        )
        gestures.onFrame(1000, listOf(finger(y = 0f)))
        gestures.onFrame(1010, listOf(finger(x = 80f, y = 10f)))
        gestures.onFrame(1020, emptyList())
        assertEquals(emptyList<TrackpadAction>(), actions)

        gestures.onFrame(1030, listOf(finger(y = 0f)))
        gestures.onFrame(1034, listOf(finger(y = 10f)))
        gestures.onFrame(1038, listOf(finger(y = 52f)))
        gestures.onFrame(1039, emptyList())
        assertEquals(listOf(Wheel(1)), actions)
        assertEquals(1051L, gestures.nextDeadlineMs)
        gestures.advance(1051)
        assertEquals(listOf(Wheel(1), Wheel(2)), actions)
        assertNull(gestures.nextDeadlineMs)
    }

    @Test
    fun stripHonorsInversionAndCancelsInsteadOfClickingOrPinching() {
        val actions = mutableListOf<TrackpadAction>()
        val gestures = TrackpadGestures(
            SettingsState(invertScroll = false), 1f,
            singleFinger = TrackpadSingleFinger.VERTICAL_WHEEL, emit = { actions += it },
        )
        gestures.onFrame(1000, listOf(finger(y = 0f)))
        gestures.advance(1600)
        assertEquals(emptyList<TrackpadAction>(), actions)
        gestures.onFrame(1610, listOf(finger(y = 25f)))
        gestures.onFrame(1640, listOf(finger(y = 30f), finger(y = 5f, id = 2)))
        gestures.onFrame(1680, listOf(finger(y = 85f)))
        gestures.onFrame(1740, emptyList())
        assertEquals(listOf(Wheel(-1), CancelScroll), actions)
    }

    private fun finger(y: Float, x: Float = 0f, id: Long = 1) = TrackpadContact(id, TrackpadPoint(x, y))
}
