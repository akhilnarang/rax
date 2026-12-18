package de.uditkaro.rax.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgramGlyphTest {
    @Test
    fun aTileShowsASixthOfTheTileInFrontAboveIt() {
        for (count in 2..STACK_MAX) {
            for (slot in 1 until count) {
                val front = stackPlace(slot - 1, count)
                val tile = stackPlace(slot, count)
                assertEquals(front.scale / 6, front.top - tile.top, 1e-5f)
                assertEquals(front.scale * 5 / 6, tile.scale, 1e-5f)
            }
        }
    }

    @Test
    fun aStackIsInTheMiddleOfTheTilesRoom() {
        for (count in 1..STACK_MAX) {
            val front = stackPlace(0, count)
            val top = stackPlace(count - 1, count).top
            assertEquals(0.5f, (top + front.top + front.scale) / 2, 1e-5f)
            // The tallest stack reaches the furthest from the room.
            assertTrue(top >= stackPlace(STACK_MAX - 1, STACK_MAX).top)
        }
    }
}
