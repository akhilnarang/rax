package de.uditkaro.rax.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GridMemoryTest {
    private val portrait = GridKey(1080, 2400, 2.625f, 1f, "jetbrains-mono", 13f)
    private val grid = PaneSize(columns = 49, rows = 71, cellWidth = 21, cellHeight = 31)

    @Test
    fun aNewPaneStartsAtTheGridOfTheOneBeforeInTheSameWindowAndFont() {
        val memory = GridMemory()
        memory.store(portrait, grid)
        assertSame(grid, memory.startFor(portrait.copy()))
    }

    @Test
    fun aChangedWindowOrFontStartsAtNoGrid() {
        val memory = GridMemory()
        memory.store(portrait, grid)
        val changes = listOf(
            // Turned to landscape.
            portrait.copy(windowWidth = 2400, windowHeight = 1080),
            // Split screen.
            portrait.copy(windowHeight = 1200),
            // Display size.
            portrait.copy(density = 3f),
            // System font size, which sets the height of the bars around the terminal.
            portrait.copy(fontScale = 1.3f),
            portrait.copy(fontId = "fira-code"),
            portrait.copy(fontSize = 15f),
        )
        for (key in changes) assertNull(key.toString(), memory.startFor(key))
    }

    @Test
    fun withoutAWindowAndFontNoGridIsKeptOrGiven() {
        val memory = GridMemory()
        memory.store(null, grid)
        assertNull(memory.startFor(portrait))
        memory.store(portrait, grid)
        assertNull(memory.startFor(null))
    }

    @Test
    fun theLastGridIsKept() {
        val memory = GridMemory()
        val landscape = portrait.copy(windowWidth = 2400, windowHeight = 1080)
        val wide = PaneSize(columns = 113, rows = 33, cellWidth = 21, cellHeight = 31)
        memory.store(portrait, grid)
        memory.store(landscape, wide)
        assertSame(wide, memory.startFor(landscape))
        assertNull(memory.startFor(portrait))
    }

    @Test
    fun theEmulatorTakesGridsUpToItsLimit() {
        assertTrue(fitsEmulator(1, 1))
        assertTrue(fitsEmulator(2048, 1024))
        assertFalse(fitsEmulator(0, 24))
        assertFalse(fitsEmulator(80, -1))
        assertFalse(fitsEmulator(2049, 24))
        assertFalse(fitsEmulator(80, 1025))
        assertEquals(false, fitsEmulator(Int.MAX_VALUE, Int.MAX_VALUE))
    }
}
