package io.github.xchacha20_poly1305.libghostty.compose

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.unit.sp
import io.github.xchacha20_poly1305.libghostty.GhosttyClipboard
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalControllerTest {

    init {
        // The session posts to the main thread, which a JVM test does not have.
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun resetMain() {
        Dispatchers.resetMain()
    }

    private class Glyphs : GlyphPainter {
        override val cellWidth = 10f
        override val cellHeight = 20
        override val baseline = 15f

        override fun measure(text: String) = text.length * cellWidth

        override fun draw(
            canvas: Canvas,
            text: CharArray,
            offset: Int,
            length: Int,
            x: Float,
            baselineY: Float,
            color: Int,
            bold: Boolean,
            italic: Boolean,
        ) {}
    }

    private class Toolbar : TextToolbar {
        override val status = TextToolbarStatus.Hidden

        override fun hide() {}

        override fun showMenu(
            rect: Rect,
            onCopyRequested: (() -> Unit)?,
            onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?,
            onSelectAllRequested: (() -> Unit)?,
        ) {}
    }

    private class Clipboard : GhosttyClipboard {
        override fun hasText() = false

        override fun getText(): String? = null

        override fun setText(text: String) {}
    }

    private class Harness(
        val controller: TerminalController,
        val session: GhosttyTerminalSession,
        val state: GhosttyTerminalState,
        private val clock: BroadcastFrameClock,
    ) {
        private var timeNanos = 0L

        val anywhere = TerminalController.Cell(0, 0)

        fun write(text: String) = session.feedOutput(text.encodeToByteArray())

        /** Sends a display frame [millis] after the last one. */
        suspend fun frame(millis: Long = 16) {
            yield()
            timeNanos += millis * 1_000_000
            clock.sendFrame(timeNanos)
            yield()
        }

        val offset: Long
            get() = session.withTerminal { it.scrollbar.offset }!!

        /** How far down the scrollback the top of the view is, in pixels, as drawn after a frame. */
        val position: Float
            get() = offset * CELL_HEIGHT - controller.gridTop

        fun text(row: Int): String = with(controller.render) {
            buildString {
                for (column in 0 until columns) {
                    val length = textLength(column, row)
                    append(if (length == 0) ' ' else String(rowText(row), textOffset(column, row), length))
                }
            }.trimEnd()
        }
    }

    /**
     * Runs [block] with a controller showing a session of 20x5 cells of 10x20 pixels, with 50 lines of scrollback
     * output, "line 0" to "line 49", and the empty row the cursor is on.
     */
    private fun test(
        padding: TerminalController.PaddingPx = TerminalController.PaddingPx.Zero,
        mode: GhosttyContentPaddingMode = GhosttyContentPaddingMode.SCROLL_UNDER,
        block: suspend Harness.() -> Unit,
    ) =
        runBlocking {
            val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 20, rows = 5))
            val clock = BroadcastFrameClock()
            val job = Job()
            val state = GhosttyTerminalState()
            val controller = TerminalController(state, CoroutineScope(coroutineContext + job + clock))
            controller.clipboard = Clipboard()
            controller.textToolbar = Toolbar()
            controller.useGlyphs(Glyphs())
            controller.setSize(200, 100)
            controller.setContentPadding(padding, mode)
            controller.attach(session)
            CoroutineScope(coroutineContext + job + clock).launch { controller.runFrames() }
            try {
                val harness = Harness(controller, session, state, clock)
                repeat(50) { harness.write("line $it\r\n") }
                harness.frame()
                harness.block()
            } finally {
                job.cancel()
                controller.attach(null)
                session.close()
            }
        }

    @Test
    fun scrollbackFollowsTheFingerByPixels() = test {
        val bottom = offset
        assertEquals("line 46", text(0))
        assertEquals("line 45", text(-1))
        assertEquals(0f, controller.gridTop)

        controller.scrollBy(-30f, anywhere)
        assertEquals(bottom - 1, offset)
        assertEquals(30f, controller.gridTop, "the rows drawn move with the content until a frame reads the new ones")
        frame()
        assertEquals(10f, controller.gridTop)
        assertEquals("line 45", text(0))
        assertEquals("line 44", text(-1), "the row above shows over the first row")
        assertEquals("", text(5), "the row below fills the bottom edge")
        assertFalse(state.followsBottom)

        controller.scrollBy(15f, anywhere)
        frame()
        assertEquals(bottom, offset)
        assertEquals(15f, controller.gridTop)
        assertFalse(state.followsBottom)

        controller.scrollBy(15f, anywhere)
        frame()
        assertEquals(0f, controller.gridTop)
        assertTrue(state.followsBottom)

        controller.scrollBy(15f, anywhere)
        frame()
        assertEquals(bottom, offset)
        assertEquals(0f, controller.gridTop, "nothing past the newest rows")
    }

    @Test
    fun bottomRestsAboveTheBottomPadding() = test(padding = TerminalController.PaddingPx(0f, 0f, 0f, 40f)) {
        val bottom = offset
        // The cursor's row, the last with content, clears the padding.
        assertEquals(-40f, controller.gridTop)
        assertTrue(state.followsBottom)

        controller.scrollBy(-30f, anywhere)
        frame()
        assertEquals(bottom, offset, "the rows leave the padding before the viewport moves")
        assertEquals(-10f, controller.gridTop)
        assertFalse(state.followsBottom)

        controller.scrollBy(-35f, anywhere)
        frame()
        assertEquals(bottom - 1, offset)
        assertEquals(5f, controller.gridTop)

        controller.scrollBy(100f, anywhere)
        frame()
        assertEquals(bottom, offset)
        assertEquals(-40f, controller.gridTop)
        assertTrue(state.followsBottom)

        write("more\r\n")
        frame()
        assertEquals(-40f, controller.gridTop)
        assertEquals("more", text(3))
    }

    @Test
    fun insetKeepsTheRowsBelowTheTopPadding() = test(
        padding = TerminalController.PaddingPx(0f, 10f, 0f, 10f),
        mode = GhosttyContentPaddingMode.INSET,
    ) {
        assertEquals(4, controller.render.rows)
        assertEquals(10f, controller.gridTop)
        val bottom = offset
        controller.scrollBy(-15f, anywhere)
        frame()
        assertEquals(bottom, offset)
        assertEquals(25f, controller.gridTop)
        controller.scrollBy(-10f, anywhere)
        frame()
        assertEquals(bottom - 1, offset)
        assertEquals(15f, controller.gridTop)
        controller.scrollBy(-10_000f, anywhere)
        frame()
        assertEquals(0L, offset)
        assertEquals(10f, controller.gridTop)
    }

    @Test
    fun partlyShownRowTakesSelections() = test {
        controller.scrollBy(-30f, anywhere)
        frame()
        // The row above the viewport shows in the top 10 px.
        val press = Offset(5f, 5f)
        assertEquals(TerminalController.Cell(0, 0), controller.cellAt(press), "a program gets viewport rows only")
        val cell = controller.selectionCellAt(press)
        assertEquals(TerminalController.Cell(0, -1), cell)
        assertTrue(controller.selectWord(cell.column, cell.row))
        frame()
        assertEquals(0..3, controller.render.selection(-1))
        // A finger dragged below the view, as over a keyboard, reaches the row below the viewport.
        val below = Offset(5f, 115f)
        assertEquals(TerminalController.Cell(0, 5), controller.selectionCellAt(below))

        controller.scrollBy(10_000f, anywhere)
        frame()
        assertEquals(TerminalController.Cell(0, 4), controller.selectionCellAt(below), "no row below the screen")
    }

    @Test
    fun wheelScrollsWholeRowsAndKeepsThePartOfARow() = test {
        val bottom = offset
        controller.scrollBy(-50f, anywhere)
        frame()
        assertEquals(bottom - 2, offset)
        assertEquals(10f, controller.gridTop)
        controller.scrollContent(-3, anywhere)
        frame()
        assertEquals(bottom - 5, offset)
        assertEquals(10f, controller.gridTop)
    }

    @Test
    fun topOfTheScrollbackMovesIntoThePadding() = test(padding = TerminalController.PaddingPx(0f, 30f, 0f, 0f)) {
        controller.scrollBy(-10_000f, anywhere)
        frame()
        assertEquals(0L, offset)
        assertEquals(30f, controller.gridTop)
        assertEquals("line 0", text(0))
        assertEquals(0..5, controller.render.readRows)

        // 30 px leave the padding, and 10 px more move into the scrollback.
        controller.scrollBy(40f, anywhere)
        frame()
        assertEquals(1L, offset)
        assertEquals(10f, controller.gridTop)
        assertEquals("line 0", text(-1))
    }

    @Test
    fun jumpShowsInTheFrameThatReadsIt() = test {
        controller.scrollBy(-30f, anywhere)
        frame()
        controller.scrollTo(20)
        assertEquals(20L, offset)
        assertEquals(10f, controller.gridTop, "the old rows stay where they were until the frame")
        frame()
        assertEquals(0f, controller.gridTop)
        assertEquals("line 20", text(0))
    }

    @Test
    fun selectionDragScrollsByItselfInTheEdgeBand() = test {
        controller.scrollTo(20)
        frame()
        assertTrue(controller.selectWord(0, 2))
        controller.startSelectionDrag(TerminalController.Cell(0, 2), TerminalController.Cell(3, 2))

        controller.dragSelectionTo(Offset(5f, 30f))
        frame()
        val start = position
        frame(100)
        val shallow = start - position
        assertTrue(shallow > 0f, "a finger held still in the band scrolls toward the oldest rows")

        controller.dragSelectionTo(Offset(5f, 0f))
        frame()
        val before = position
        frame(100)
        val deep = before - position
        assertTrue(deep > shallow, "deeper in the band scrolls faster: $deep, $shallow")

        // The selection runs from the finger to the end of the word, whose row moved with the viewport.
        val wordRow = 2 + (20 - offset).toInt()
        val (first, last) = controller.currentSelectionEnds()!!
        assertEquals(TerminalController.Cell(3, wordRow), last)
        assertEquals(controller.selectionCellAt(Offset(5f, 0f)), first)

        controller.dragSelectionTo(Offset(5f, 50f))
        frame()
        val outside = position
        frame(100)
        assertEquals(outside, position, "out of the band the scroll stops")

        controller.dragSelectionTo(Offset(5f, 0f))
        frame()
        frame(100)
        controller.endSelectionDrag()
        val ended = position
        frame(100)
        assertEquals(ended, position, "the scroll stops when the finger lifts")
    }

    @Test
    fun selectionDragScrollsDownInTheBottomBand() = test {
        controller.scrollTo(20)
        frame()
        controller.startSelectionDrag(TerminalController.Cell(0, 2))
        controller.dragSelectionTo(Offset(5f, 95f))
        frame()
        val start = position
        frame(100)
        assertTrue(position > start)
    }

    @Test
    fun pinchScalesWithTheFingersAndEndsOnAWholeSize() = test {
        state.baseFontSize = 14.sp
        controller.pinchTo(1.234f, Offset.Zero)
        assertEquals(1.234f, controller.pinchScale, 1e-4f)
        controller.endPinch()
        assertEquals(17.sp, state.zoomedFontSize)

        controller.useGlyphs(Glyphs())
        assertEquals(1f, controller.pinchScale)
        controller.pinchTo(10f, Offset.Zero)
        assertEquals(48f / 17f, controller.pinchScale, 1e-4f, "kept in the font size range")

        controller.pinchTo(1.02f, Offset.Zero)
        controller.endPinch()
        assertEquals(17.sp, state.zoomedFontSize)
        assertEquals(1f, controller.pinchScale)
    }

    private companion object {
        const val CELL_HEIGHT = 20
    }
}
