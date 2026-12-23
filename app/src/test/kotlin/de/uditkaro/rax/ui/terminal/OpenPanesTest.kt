package de.uditkaro.rax.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenPanesTest {
    @Test
    fun aPhoneKeepsThePanesShownLast() {
        // The phone shows pane b, after it showed y, x and w, the last first.
        val open = openPanes(shown = listOf("b"), recent = listOf("y", "x", "w", "v"), inSession = setOf("b", "v", "w", "x", "y"))
        assertEquals(listOf("b", "y", "x", "w"), open)
    }

    @Test
    fun aWideScreenShowsItsWholeTabEvenPastTheLimit() {
        val open = openPanes(shown = listOf("a", "b", "c", "d", "e"), recent = listOf("y"), inSession = null)
        assertEquals(listOf("a", "b", "c", "d", "e"), open)
    }

    @Test
    fun aPaneThatLeftTheSessionCloses() {
        val open = openPanes(shown = listOf("b"), recent = listOf("y", "x"), inSession = setOf("b", "x"))
        assertEquals(listOf("b", "x"), open)
    }
}
