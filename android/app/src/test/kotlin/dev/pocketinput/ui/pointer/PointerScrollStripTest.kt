package dev.pocketinput.ui.pointer

import androidx.compose.ui.unit.LayoutDirection
import dev.pocketinput.data.PointerScrollSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerScrollStripTest {
    @Test
    fun physicalEdgesAgreeWithChildPlacementInBothLayoutDirections() {
        for (direction in LayoutDirection.entries) {
            val left = PointerScrollStripLayout(PointerScrollSide.LEFT, direction)
            val right = PointerScrollStripLayout(PointerScrollSide.RIGHT, direction)
            assertEquals(direction == LayoutDirection.Ltr, left.stripFirst)
            assertEquals(direction == LayoutDirection.Rtl, right.stripFirst)
            assertTrue(left.contains(0f, 300, 54))
            assertTrue(left.contains(53.9f, 300, 54))
            assertFalse(left.contains(54f, 300, 54))
            assertFalse(left.contains(299f, 300, 54))
            assertFalse(right.contains(0f, 300, 54))
            assertFalse(right.contains(245.9f, 300, 54))
            assertTrue(right.contains(246f, 300, 54))
            assertTrue(right.contains(299.9f, 300, 54))
            assertFalse(right.contains(300f, 300, 54))
        }
    }

    @Test
    fun scrollFingerReservesTheGestureAndOtherContactsCannotTakeOver() {
        for (side in PointerScrollSide.entries) {
            val layout = PointerScrollStripLayout(side, LayoutDirection.Ltr)
            val gesture = PointerScrollStripGesture()
            gesture.update(layout, downOnStrip = null)
            assertFalse(gesture.consumes(1))
            assertNull(gesture.pressedLayout)

            gesture.update(layout, downOnStrip = 2)
            assertSame(layout, gesture.pressedLayout)
            assertTrue(gesture.consumes(1))
            assertFalse(gesture.consumes(2))

            gesture.update(layout, downOnStrip = 3)
            assertFalse(gesture.consumes(2))
            assertTrue(gesture.consumes(3))
            assertTrue(gesture.consumes(4))
        }
    }

    @Test
    fun sideChangeBlocksTheCurrentGestureUntilFreshContacts() {
        val left = PointerScrollStripLayout(PointerScrollSide.LEFT, LayoutDirection.Ltr)
        val right = PointerScrollStripLayout(PointerScrollSide.RIGHT, LayoutDirection.Ltr)
        val current = PointerScrollStripGesture()
        current.update(left, downOnStrip = 1)
        current.update(right, downOnStrip = 2)
        assertNull(current.pressedLayout)
        assertTrue(current.consumes(1))
        assertTrue(current.consumes(2))

        current.update(left, downOnStrip = 3)
        assertNull(current.pressedLayout)
        assertTrue(current.consumes(3))

        val next = PointerScrollStripGesture()
        next.update(right, downOnStrip = 4)
        assertSame(right, next.pressedLayout)
        assertFalse(next.consumes(4))
    }
}
