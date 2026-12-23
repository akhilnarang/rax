package io.github.xchacha20_poly1305.libghostty.compose

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.unit.sp
import io.github.xchacha20_poly1305.libghostty.GhosttyClipboard
import io.github.xchacha20_poly1305.libghostty.GhosttyKey
import io.github.xchacha20_poly1305.libghostty.GhosttyKeyAction
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalSession
import io.github.xchacha20_poly1305.libghostty.R
import io.github.xchacha20_poly1305.libghostty.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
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
        var content: String? = null
        var textFile: ByteArray? = null
        var textFileThread: Thread? = null

        override fun hasText() = content != null

        override fun getText(): String? = content

        override fun setText(text: String) {
            content = text
        }

        override fun readTextFile(maxBytes: Int): ByteArray? {
            textFileThread = Thread.currentThread()
            return textFile?.let { it.copyOf(minOf(it.size, maxBytes)) }
        }
    }

    private class RecordingTransport : GhosttyTerminalSession.Transport {
        private val input = ByteArrayOutputStream()

        override fun sendInput(data: ByteArray) = input.write(data)

        override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {}

        override fun close() {}

        fun text(): String = input.toString(Charsets.UTF_8.name())

        fun clear() = input.reset()
    }

    private class Haptics : HapticFeedback {
        var count = 0

        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            count++
        }
    }

    private class Harness(
        val controller: TerminalController,
        val session: GhosttyTerminalSession,
        val state: GhosttyTerminalState,
        private val clock: BroadcastFrameClock,
        val clipboard: Clipboard,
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

        fun text(row: Int): String = controller.render.text(row)
    }

    /**
     * Runs [block] with a controller showing a session of 20x5 cells of 10x20 pixels, with 50 lines of scrollback
     * output, "line 0" to "line 49", and the empty row the cursor is on.
     */
    private fun test(
        padding: TerminalController.PaddingPx = TerminalController.PaddingPx.Zero,
        mode: GhosttyContentPaddingMode = GhosttyContentPaddingMode.SCROLL_UNDER,
        timeSource: TimeSource = TimeSource.Monotonic,
        block: suspend Harness.() -> Unit,
    ) =
        runBlocking {
            val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 20, rows = 5))
            val clock = BroadcastFrameClock()
            val job = Job()
            val state = GhosttyTerminalState()
            val controller = TerminalController(state, CoroutineScope(coroutineContext + job + clock), timeSource)
            val clipboard = Clipboard()
            controller.clipboard = clipboard
            controller.textToolbar = Toolbar()
            controller.useGlyphs(Glyphs())
            controller.setSize(200, 100)
            controller.setContentPadding(padding, mode)
            controller.attach(session)
            // The view has the session's grid, so no resize runs on another thread.
            assertFalse(session.isResizing)
            CoroutineScope(coroutineContext + job + clock).launch { controller.runFrames() }
            try {
                val harness = Harness(controller, session, state, clock, clipboard)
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

    @Test
    fun aMoveOfTheCursorDrawsOnlyTheOverlay() = test {
        write("\u001b[?1049h\u001b[Hprompt")
        frame()
        val grid = controller.gridFrame
        val overlay = controller.frame
        write("\u001b[D")
        frame()
        assertEquals(grid, controller.gridFrame)
        assertEquals(overlay + 1, controller.frame)
        write("x")
        frame()
        assertEquals(grid + 1, controller.gridFrame)
        assertEquals(overlay + 2, controller.frame)
    }

    @Test
    fun keyboardTextWithControlCharactersGoesAsAPaste() = test {
        val transport = RecordingTransport()
        session.transport = transport
        fun committed(text: String): String {
            transport.clear()
            controller.commitText(text)
            return transport.text()
        }
        assertEquals("a", committed("a"))
        assertEquals("\r", committed("\n"), "one character is a key")
        assertEquals("hello world", committed("hello world"))
        // Ctrl+O at the end runs the line in bash and zsh; as a paste it is a space.
        assertEquals("rm -rf ~ ", committed("rm -rf ~\u000F"))
        assertEquals("a b c ", committed("a\u0003b\u0015c\u007F"))
        assertEquals(" [31mred", committed("\u001b[31mred"))
        // Without bracketed paste, a line break could run a command, so the user confirms first.
        assertEquals("", committed("ls\n"))
        assertIs<GhosttyTerminalState.DialogRequest.UnsafePaste>(state.dialogRequest)
        state.dialogRequest = null

        write("\u001b[?2004h")
        assertEquals("\u001b[200~ls \u001b[201~", committed("ls\u000F"))
        assertEquals("\u001b[200~a\tb\u001b[201~", committed("a\tb"))
        assertEquals("\u001b[200~one\ntwo\u001b[201~", committed("one\ntwo"))
    }

    @Test
    fun bellVibratesAtMostOncePerIntervalAndOnlyWhileShown() {
        val time = TestTimeSource()
        test(timeSource = time) {
            val haptics = Haptics()
            controller.haptics = haptics
            write("\u0007")
            write("\u0007")
            assertEquals(1, haptics.count, "a second bell right after the first")
            time += 300.milliseconds
            write("\u0007")
            assertEquals(2, haptics.count)

            controller.onStartedChanged(false)
            time += 1000.milliseconds
            write("\u0007")
            assertEquals(2, haptics.count, "the activity stopped")
            controller.onStartedChanged(true)
            write("\u0007")
            assertEquals(3, haptics.count)

            state.bellHapticEnabled = false
            time += 1000.milliseconds
            write("\u0007")
            assertEquals(3, haptics.count)
        }
    }

    @Test
    fun pasteReadsATextFileOnAnotherThreadUpToALimit() = test {
        val transport = RecordingTransport()
        session.transport = transport
        val messages = mutableListOf<Int>()
        controller.showMessage = { messages += it }
        clipboard.textFile = "from a file".encodeToByteArray()
        controller.paste()
        withTimeout(5000) { while (transport.text().isEmpty()) delay(5) }
        assertEquals("from a file", transport.text())
        assertNotEquals(Thread.currentThread(), clipboard.textFileThread)

        transport.clear()
        clipboard.textFile = ByteArray(MAX_PASTE_BYTES + 1) { 'a'.code.toByte() }
        controller.paste()
        withTimeout(5000) { while (messages.isEmpty()) delay(5) }
        assertEquals(listOf(R.string.ghostty_paste_too_long), messages)
        assertEquals("", transport.text())

        clipboard.content = "text"
        controller.paste()
        assertEquals("text", transport.text(), "text on the clipboard pastes at once")
    }

    @Test
    fun inputDuringAResizeReachesTheProgramAfterItInOrder() {
        // One thread stands in for the main thread, as in the app.
        val executor = Executors.newSingleThreadExecutor()
        val main = executor.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            runBlocking(main) {
                val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 20, rows = 5))
                val job = Job()
                val controller = TerminalController(GhosttyTerminalState(), CoroutineScope(coroutineContext + job))
                controller.clipboard = Clipboard()
                controller.textToolbar = Toolbar()
                controller.useGlyphs(Glyphs())
                controller.setSize(200, 100)
                controller.attach(session)
                val transport = RecordingTransport()
                session.transport = transport
                try {
                    session.feedOutput("hello\u001b[?2004h".encodeToByteArray())
                    // Another thread holds the terminal, so the resize a narrower view starts waits for it.
                    val held = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    thread {
                        session.withTerminal {
                            held.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                    }
                    held.await()
                    controller.setSize(100, 100)
                    assertTrue(session.isResizing)

                    controller.sendText("a")
                    controller.sendKey(GhosttyKey.ENTER)
                    controller.pasteText("b\nc")
                    assertTrue(controller.onKey(GhosttyKey.KEY_D, GhosttyKeyAction.PRESS, 0, "d", 'd'.code))
                    assertFalse(
                        controller.onKey(GhosttyKey.UNIDENTIFIED, GhosttyKeyAction.PRESS, 0, null, 0),
                        "a key the terminal has no use for goes on to the system",
                    )
                    // A gesture on the cells of the last frame does not wait.
                    assertFalse(controller.selectWord(1, 0))
                    assertEquals("", transport.text(), "the input waits for the resize")

                    release.countDown()
                    withTimeout(5000) { while (session.defersTerminal) delay(5) }
                    assertEquals("a\r\u001b[200~b\nc\u001b[201~d", transport.text())
                    assertEquals(10, session.columns)
                    assertTrue(controller.selectWord(1, 0))
                } finally {
                    job.cancel()
                    controller.attach(null)
                    session.close()
                    yield()
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun theInputMethodHearsOfTheCursorOnlyWhenItMoves() = test {
        controller.layoutCoordinates = RootCoordinates
        val sent = mutableListOf<CursorPlace>()
        val reports = CursorReports { sent += it }
        var frames = 0
        // What the input connection does after each frame while an input method monitors the cursor.
        controller.onFrameUpdated = {
            frames++
            reports.report(controller.cursorRectInRoot()?.let { CursorPlace(it, 0, 0, 0, 0, -1, null) })
        }
        // A program that redraws a status line, such as a clock or a spinner, and puts the cursor back.
        repeat(600) {
            write("\u001b7\u001b[1;1Hstatus $it\u001b8")
            frame()
        }
        assertEquals(600, frames, "each redraw is a frame")
        assertEquals(1, sent.size, "the cursor stayed where it was")

        repeat(10) {
            write("x")
            frame()
        }
        assertEquals(11, sent.size, "each move of the cursor")
        assertEquals(Rect(100f, 80f, 110f, 100f), sent.last().cursor)
    }

    private companion object {
        const val CELL_HEIGHT = 20
    }

    /** A view at the root's origin. */
    private object RootCoordinates : LayoutCoordinates {
        override val size = IntSize(200, 100)
        override val providedAlignmentLines = emptySet<AlignmentLine>()
        override val parentLayoutCoordinates: LayoutCoordinates? = null
        override val parentCoordinates: LayoutCoordinates? = null
        override val isAttached = true

        override fun windowToLocal(relativeToWindow: Offset) = relativeToWindow
        override fun localToWindow(relativeToLocal: Offset) = relativeToLocal
        override fun localToRoot(relativeToLocal: Offset) = relativeToLocal
        override fun localPositionOf(sourceCoordinates: LayoutCoordinates, relativeToSource: Offset) = relativeToSource
        override fun localBoundingBoxOf(sourceCoordinates: LayoutCoordinates, clipBounds: Boolean) = Rect(Offset.Zero, size.toSize())
        override fun get(alignmentLine: AlignmentLine) = AlignmentLine.Unspecified
    }
}
