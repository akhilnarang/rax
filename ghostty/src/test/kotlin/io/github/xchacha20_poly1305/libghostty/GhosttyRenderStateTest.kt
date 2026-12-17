package io.github.xchacha20_poly1305.libghostty

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GhosttyRenderStateTest {

    init {
        // The session posts to the main thread, which a JVM test does not have.
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    private val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 20, rows = 5))

    @AfterTest
    fun close() {
        session.close()
        Dispatchers.resetMain()
    }

    private fun write(text: String) = session.feedOutput(text.encodeToByteArray())

    private fun update(state: GhosttyRenderState) = session.withTerminal { state.update(it) }!!

    @Test
    fun marksRowsThatContinueASoftWrap() {
        val state = GhosttyRenderState()
        write("a".repeat(25) + "\r\nb")
        update(state)
        assertFalse(state.continuesRow(0))
        assertTrue(state.continuesRow(1))
        assertFalse(state.continuesRow(2))
    }

    @Test
    fun readsGridCursorAndColors() {
        write("\u001b[1;31mred\u001b[0m plain\r\n\u001b[4:3mwavy\u001b[0m")
        val state = GhosttyRenderState()
        assertTrue(update(state))
        assertEquals(20, state.columns)
        assertEquals(5, state.rows)
        assertEquals("red plain", state.text(0))
        assertEquals("wavy", state.text(1))
        // Bold base colors are drawn bright.
        assertEquals(GhosttyCellFlags.BOLD, state.flags(0, 0) and GhosttyCellFlags.BOLD)
        assertTrue(state.foreground(0, 0) != state.defaultForeground)
        assertEquals(state.defaultForeground, state.foreground(4, 0))
        assertEquals(GhosttyCellFlags.UNDERLINE_CURLY, state.underline(0, 1))
        assertEquals(4, state.cursorColumn)
        assertEquals(1, state.cursorRow)
        assertEquals(GhosttyCursorStyle.BLOCK, state.cursorStyle)
        assertTrue(state.cursorVisible)
        assertFalse(update(state), "nothing changed")
    }

    @Test
    fun aMoveOfTheCursorAloneLeavesTheGrid() {
        val state = GhosttyRenderState()
        write("prompt")
        assertTrue(update(state))
        assertTrue(state.gridChanged, "the first update reads every row")

        // Arrow keys along a prompt, and a cursor that hides or changes shape. A move to another row marks both rows
        // dirty in Ghostty, which splits text runs at the cursor.
        for (move in listOf("\u001b[D", "\u001b[2D", "\u001b[C", "\u001b[?25l", "\u001b[?25h", "\u001b[5 q")) {
            write(move)
            assertTrue(update(state), move)
            assertFalse(state.gridChanged, move)
        }

        write("x")
        assertTrue(update(state))
        assertTrue(state.gridChanged, "a typed character")
        session.withTerminal { it.selectWord(0, 0) }
        update(state)
        assertTrue(state.gridChanged, "a selection")
        assertFalse(update(state))
        assertFalse(state.gridChanged, "nothing changed")
    }

    @Test
    fun graphemeClusterJoinsZwjSequenceIntoOneCell() {
        val family = "👨‍👩‍👧"
        val clustering = GhosttyTerminalSession(
            GhosttyTerminalSession.Options(columns = 20, rows = 5, defaultGraphemeCluster = true),
        )
        try {
            clustering.feedOutput("${family}x".encodeToByteArray())
            val state = GhosttyRenderState()
            assertTrue(clustering.withTerminal { state.update(it) }!!)
            assertEquals(family, String(state.rowText(0), state.textOffset(0, 0), state.textLength(0, 0)))
            assertEquals(GhosttyCellFlags.WIDE, state.flags(0, 0) and GhosttyCellFlags.WIDE)
            assertEquals("x", String(state.rowText(0), state.textOffset(2, 0), state.textLength(2, 0)))
        } finally {
            clustering.close()
        }
    }

    @Test
    fun newStateReadsTheWholeScreen() {
        write("first\r\nsecond")
        assertTrue(update(GhosttyRenderState()))
        // The terminal reported every row to the first state; a second one still sees them all.
        val state = GhosttyRenderState()
        assertTrue(update(state))
        assertEquals("first", state.text(0))
        assertEquals("second", state.text(1))
    }

    @Test
    fun selectionInvertsColors() {
        write("hello world")
        val state = GhosttyRenderState()
        update(state)
        session.withTerminal { assertTrue(it.selectWord(1, 0)) }
        update(state)
        assertEquals(0..4, state.selection(0))
        assertNull(state.selection(1))
        assertEquals(state.defaultBackground, state.foreground(0, 0))
        assertEquals(state.defaultForeground, state.background(0, 0))
        assertEquals(state.defaultForeground, state.foreground(6, 0))
    }

    @Test
    fun wideCharactersAndScrollback() {
        write("中文\r\n")
        repeat(10) { write("line $it\r\n") }
        val state = GhosttyRenderState()
        update(state)
        assertTrue(state.scrollbar.total > state.scrollbar.length)
        assertTrue(state.scrollbar.isAtBottom)
        session.withTerminal { it.scroll(-100) }
        update(state)
        assertEquals("中文", state.text(0).replace(" ", ""))
        assertEquals(GhosttyCellFlags.WIDE, state.flags(0, 0) and GhosttyCellFlags.WIDE)
        assertEquals(GhosttyCellFlags.SPACER, state.flags(1, 0) and GhosttyCellFlags.SPACER)
        assertFalse(state.scrollbar.isAtBottom)
    }

    @Test
    fun outputBelowAViewportInTheScrollbackOnlyMovesTheScrollbar() {
        repeat(20) { write("line $it\r\n") }
        val state = GhosttyRenderState()
        update(state)
        session.withTerminal { it.scroll(-10) }
        assertTrue(update(state), "the viewport moved")
        val before = state.scrollbar
        write("more\r\n")
        assertFalse(update(state), "no row in the viewport changed")
        assertTrue(state.scrollbar.total > before.total)
        assertEquals(before.offset, state.scrollbar.offset)
    }

    @Test
    fun readsTheRowsAroundTheViewport() {
        // 21 rows: "line 0" to "line 19" and the empty row the cursor is on.
        repeat(20) { write("line $it\r\n") }
        val state = GhosttyRenderState()
        update(state)
        assertEquals(-1 until 5, state.readRows, "nothing below the bottom of the screen")
        assertEquals("line 15", state.text(-1))
        assertEquals("line 16", state.text(0))

        session.withTerminal { it.scroll(-5) }
        assertTrue(update(state))
        assertEquals(-1..5, state.readRows)
        assertEquals("line 10", state.text(-1))
        assertEquals("line 11", state.text(0))
        assertEquals("line 16", state.text(5))

        session.withTerminal { it.scroll(-100) }
        assertTrue(update(state))
        assertEquals(0..5, state.readRows, "nothing above the top of the scrollback")
        assertEquals("line 0", state.text(0))
        assertEquals("line 5", state.text(5))
    }

    @Test
    fun cursorOnTheRowBelowTheViewport() {
        repeat(10) { write("line $it\r\n") }
        write("$ ")
        val state = GhosttyRenderState()
        update(state)
        assertEquals(4, state.cursorRow)
        session.withTerminal { it.scroll(-1) }
        update(state)
        assertEquals(5, state.cursorRow)
        assertEquals(2, state.cursorColumn)
        session.withTerminal { it.scroll(-1) }
        update(state)
        assertEquals(-1, state.cursorRow)
        assertEquals(-1, state.cursorColumn)
    }

    @Test
    fun selectsOnTheRowsAroundTheViewport() {
        repeat(20) { write("line $it\r\n") }
        val state = GhosttyRenderState()
        session.withTerminal { it.scroll(-5) }
        update(state)
        session.withTerminal { assertTrue(it.selectWord(0, -1)) }
        update(state)
        assertEquals(0..3, state.selection(-1))
        assertNull(state.selection(0))
        session.withTerminal { assertTrue(it.select(0, 0, 3, 5)) }
        update(state)
        assertEquals(0..19, state.selection(0))
        assertEquals(0..3, state.selection(5))
        assertEquals(
            listOf(0, 0, 3, 5),
            session.withTerminal { it.selectionBounds()?.toList() },
        )
        // Past the top of the scrollback there is no row to select.
        session.withTerminal {
            it.scroll(-100)
            assertFalse(it.selectWord(0, -1))
        }
    }

    @Test
    fun largeScreenGrowsTheBuffer() {
        val big = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 300, rows = 100))
        try {
            big.feedOutput("x".repeat(30_000).encodeToByteArray())
            val state = GhosttyRenderState()
            assertTrue(big.withTerminal { state.update(it) }!!)
            assertEquals(100, state.rows)
            assertEquals("x".repeat(300), String(state.rowText(50), 0, 300))
        } finally {
            big.close()
        }
    }

    @Test
    fun defaultColorChangeRedrawsEveryRow() {
        write("first\r\nsecond")
        val state = GhosttyRenderState()
        update(state)
        write("\u001b]11;#ffffff\u0007")
        assertTrue(update(state))
        assertEquals(0xFFFFFFFF.toInt(), state.defaultBackground)
        assertEquals(state.defaultBackground, state.background(0, 0))
        write("\u001b]10;#102030\u0007")
        assertTrue(update(state))
        assertEquals(0xFF102030.toInt(), state.foreground(0, 0))
        write("\u001b]111\u0007")
        assertTrue(update(state))
        assertEquals(state.defaultBackground, state.background(0, 1))
        assertEquals(0xFF000000.toInt(), state.defaultBackground)
    }

    @Test
    fun themeColorsReachTheState() {
        val state = GhosttyRenderState()
        update(state)
        session.setTheme(
            GhosttyTheme(0xFFD0D0D0.toInt(), 0xFF212121.toInt(), null, null, null, List(256) { null }),
        )
        assertTrue(update(state))
        assertEquals(0xFF212121.toInt(), state.defaultBackground)
        assertEquals(0xFFD0D0D0.toInt(), state.defaultForeground)
    }
}
