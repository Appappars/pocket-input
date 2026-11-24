package dev.pocketinput.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PointerPlacementSettingsTest {
    @Test
    fun savedSideAndCornerNamesRetainEveryPlacement() {
        for (side in PointerScrollSide.entries) {
            assertEquals(side, PointerScrollSide.fromStored(side.name))
        }
        for (corner in PointerKeyboardCorner.entries) {
            assertEquals(corner, PointerKeyboardCorner.fromStored(corner.name))
        }
    }

    @Test
    fun missingAndUnknownPlacementsUseTheDefaultPositions() {
        val defaults = SettingsState()
        assertEquals(PointerScrollSide.RIGHT, defaults.pointerScrollSide)
        assertEquals(PointerKeyboardCorner.BOTTOM_RIGHT, defaults.pointerKeyboardCorner)

        for (value in listOf(null, "", "UNKNOWN")) {
            assertEquals(defaults.pointerScrollSide, PointerScrollSide.fromStored(value))
            assertEquals(defaults.pointerKeyboardCorner, PointerKeyboardCorner.fromStored(value))
        }
    }
}
