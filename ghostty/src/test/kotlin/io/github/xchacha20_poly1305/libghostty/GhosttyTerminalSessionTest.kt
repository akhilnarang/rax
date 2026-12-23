package io.github.xchacha20_poly1305.libghostty

import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalSession.Companion.FEED_CHUNK_BYTES
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GhosttyTerminalSessionTest {

    // The session posts to the main thread, which a JVM test does not have.
    @BeforeTest
    fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @AfterTest
    fun resetMain() = Dispatchers.resetMain()

    private class RecordingTransport : GhosttyTerminalSession.Transport {
        val input = ByteArrayOutputStream()
        val events = mutableListOf<String>()

        override fun sendInput(data: ByteArray) {
            input.write(data)
            events += "input ${data.toString(Charsets.UTF_8)}"
        }

        override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
            events += "resize ${columns}x$rows"
        }

        override fun close() {}

        fun text() = input.toString(Charsets.UTF_8.name())
    }

    private class RecordingClipboard : GhosttyClipboard {
        var content: String? = "secret"
        var reads = 0

        override fun hasText() = content != null

        override fun getText(): String? {
            reads++
            return content
        }

        override fun setText(text: String) {
            content = text
        }
    }

    private fun GhosttyTerminalSession.feed(text: String) = feedOutput(text.toByteArray(Charsets.UTF_8))

    @Test
    fun sizeReportFollowsTheResizeItDescribes() {
        val session = GhosttyTerminalSession()
        val transport = RecordingTransport()
        try {
            session.resize(80, 24, 9, 18)
            session.transport = transport
            session.feed("\u001b[?2048h")
            transport.events.clear()
            session.resize(100, 30, 9, 18)
            assertEquals(listOf("resize 100x30", "input \u001b[48;30;100;540;900t"), transport.events)
        } finally {
            session.close()
        }
    }

    @Test
    fun backgroundResizesEndAtTheLastSizeBeforeTheTransportGetsIt() = onMainThread { session, holdTerminal ->
        val events = mutableListOf<String>()
        session.transport = object : GhosttyTerminalSession.Transport {
            override fun sendInput(data: ByteArray) {}

            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
                val grid = GhosttyRenderState()
                session.withTerminal { grid.update(it) }
                events += "resize ${columns}x$rows, terminal ${grid.columns}x${grid.rows}"
            }

            override fun close() {}
        }
        // The first resize waits for the terminal, so the second size comes while it is under way.
        val release = holdTerminal()
        val resized = CompletableDeferred<Unit>()
        session.resizeInBackground(40, 24, 9, 18) {}
        session.resizeInBackground(60, 30, 9, 18) { resized.complete(Unit) }
        assertTrue(session.isResizing)
        release.countDown()
        resized.await()
        assertFalse(session.isResizing)
        assertEquals(listOf("resize 60x30, terminal 60x30"), events)

        // Rows alone rewrap nothing, so they resize at once.
        session.resizeInBackground(60, 20, 9, 18) {}
        assertFalse(session.isResizing)
    }

    @Test
    fun sizeIsTheTerminalsFromTheStart() {
        val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 20, rows = 5))
        try {
            assertEquals(20 to 5, session.columns to session.rows)
            // A host with the terminal's grid rewraps nothing, so the resize does not go to a background thread.
            session.resizeInBackground(20, 5, 10, 20) {}
            assertFalse(session.isResizing)
        } finally {
            session.close()
        }
    }

    /**
     * Runs [block] on a single thread that stands in for the main thread, with a session of 80x24 and 500 lines of
     * output. [holdTerminal] holds the session's terminal on another thread until its returned latch counts down, so
     * a resize started meanwhile waits for it. The terminal goes back after 5 s at the latest.
     */
    private fun onMainThread(
        block: suspend (session: GhosttyTerminalSession, holdTerminal: () -> CountDownLatch) -> Unit,
    ) {
        val executor = Executors.newSingleThreadExecutor()
        val main = executor.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            runBlocking(main) {
                val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 80, rows = 24))
                repeat(500) { session.feed("line $it\r\n") }
                fun holdTerminal(): CountDownLatch {
                    val held = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    thread {
                        session.withTerminal {
                            held.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                    }
                    held.await()
                    return release
                }
                try {
                    block(session, ::holdTerminal)
                } finally {
                    session.close()
                    yield()
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun callsThatNeedTheTerminalDuringAResizeRunAfterItInOrder() = onMainThread { session, holdTerminal ->
        val ran = mutableListOf<String>()
        fun columns(terminal: GhosttyTerminal) = GhosttyVt.nativeSize(terminal.handle)!![0]
        session.withTerminalInOrder { ran += "at once, ${columns(it)} columns" }
        assertEquals(listOf("at once, 80 columns"), ran)

        val release = holdTerminal()
        val resized = CompletableDeferred<Unit>()
        session.resizeInBackground(40, 24, 9, 18) { resized.complete(Unit) }
        assertTrue(session.isResizing)
        session.withTerminalInOrder { ran += "first, ${columns(it)} columns" }
        val background = 0xFF102030.toInt()
        session.setTheme(GhosttyTheme(null, background, null, null, null, List(256) { null }))
        session.withTerminalInOrder { ran += "second" }
        assertEquals(1, ran.size, "the main thread does not wait for the terminal")
        assertTrue(session.backgroundColor.value != background)

        release.countDown()
        resized.await()
        assertEquals(listOf("at once, 80 columns", "first, 40 columns", "second"), ran)
        assertEquals(background, session.backgroundColor.value)
        session.withTerminalInOrder { ran += "after" }
        assertEquals("after", ran.last(), "runs at once again")
    }

    @Test
    fun closeDuringAResizeFreesTheTerminalAfterIt() = onMainThread { session, holdTerminal ->
        val release = holdTerminal()
        val resized = CompletableDeferred<Unit>()
        session.resizeInBackground(40, 24, 9, 18) { resized.complete(Unit) }
        session.close()
        // The close runs on the main thread and waits for the resize without holding the thread.
        yield()
        assertTrue(session.isResizing)
        release.countDown()
        resized.await()
        yield()
        assertNull(session.withTerminal { it })
    }

    @Test
    fun terminalSizedByItsTransportChangesSizeOnlyWhereTheTransportSays() {
        val executor = Executors.newSingleThreadExecutor()
        val main = executor.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            runBlocking(main) {
                val session = GhosttyTerminalSession(
                    GhosttyTerminalSession.Options(columns = 120, rows = 40, sizeFromTransport = true),
                )
                try {
                    val transport = RecordingTransport()
                    session.transport = transport
                    fun grid() = GhosttyRenderState().also { state -> session.withTerminal { state.update(it) } }
                        .let { it.columns to it.rows }

                    // The host's size goes to the transport, and the terminal keeps the program's.
                    session.resizeInBackground(50, 20, 9, 18) {}
                    assertEquals(listOf("resize 50x20"), transport.events)
                    assertEquals(120 to 40, grid())
                    assertTrue(session.awaitsHostSize)

                    session.feed("a".repeat(100) + "\r\n")
                    session.resizeFromTransport(50, 20)
                    assertEquals(50 to 20, grid())
                    assertFalse(session.awaitsHostSize)

                    // Another device's size applies as well, and the transport is not told it as the host's.
                    session.resizeFromTransport(120, 40)
                    assertEquals(120 to 40, grid())
                    session.resizeInBackground(50, 20, 9, 18) {}
                    delay(250)
                    assertEquals(120 to 40, grid())
                    assertEquals(listOf("resize 50x20"), transport.events)
                } finally {
                    session.close()
                    yield()
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun sessionThatDoesNotReplyOnlySendsWhatTheUserTypes() {
        val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(repliesToProgram = false))
        val transport = RecordingTransport()
        val clipboard = RecordingClipboard()
        var prompts = 0
        session.clipboard = clipboard
        session.attach(object : GhosttyTerminalHost {
            override fun requestClipboardRead(respond: (approved: Boolean) -> Unit) {
                prompts++
                respond(true)
            }
        })
        try {
            session.resize(80, 24, 9, 18)
            session.transport = transport
            session.feed("\u001b[?2048h\u001b[?2031h\u001b[?1004h")
            // Queries, a clipboard read, and the reports the program subscribed to.
            session.feed("\u001b[c\u001b[>q\u001b]52;c;?\u001b\\")
            session.resize(100, 30, 9, 18)
            session.setColorScheme(dark = false)
            session.sendFocus(gained = false)
            assertEquals("", transport.text())
            assertEquals(0, prompts)
            assertEquals(0, clipboard.reads)

            session.sendTypedInput("ls\n".toByteArray())
            assertEquals("ls\r", transport.text())
        } finally {
            session.close()
        }
    }

    @Test
    fun clipboardWritesApplyOnlyWhileAHostIsVisible() {
        val session = GhosttyTerminalSession()
        val clipboard = RecordingClipboard()
        session.clipboard = clipboard
        var visible = false
        val host = object : GhosttyTerminalHost {
            override val isVisible: Boolean
                get() = visible
        }
        fun write(text: String) = session.feed("\u001b]52;c;${Base64.getEncoder().encodeToString(text.toByteArray())}\u001b\\")
        try {
            write("no host")
            assertEquals("secret", clipboard.content)
            session.attach(host)
            write("hidden")
            assertEquals("secret", clipboard.content)
            visible = true
            write("shown")
            assertEquals("shown", clipboard.content)
        } finally {
            session.close()
        }
    }

    @Test
    fun selectionBoundsReachRowsOutsideTheViewport() {
        val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 20, rows = 5))
        try {
            repeat(30) { session.feed("line $it\r\n") }
            session.withTerminal { terminal ->
                assertEquals(null, terminal.selectionBounds())
                terminal.select(0, 0, 3, 4)
                assertEquals(listOf(0, 0, 3, 4), terminal.selectionBounds()?.toList())
                terminal.scroll(-2)
                assertEquals(listOf(0, 2, 3, 6), terminal.selectionBounds()?.toList())
                // Dragged from below the viewport to its top row.
                assertEquals(true, terminal.select(5, 6, 1, 0))
                assertEquals(listOf(1, 0, 5, 6), terminal.selectionBounds()?.toList())
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun longOutputIsParsedAcrossParts() {
        val session = GhosttyTerminalSession()
        try {
            // The title sequence straddles the boundary between two parts.
            val output = "x".repeat(64 * 1024 - 3) + "\u001b]2;split title\u0007"
            session.feed(output)
            assertEquals("split title", session.title.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun aFrameWaitsForAFewPartsOfLongOutputAtMost() {
        // Each part of the output ends with a device attributes query, so the transport gets one reply per part
        // parsed, as soon as feedOutput lets go of the terminal after it.
        val partsParsed = AtomicInteger()
        val transport = object : GhosttyTerminalSession.Transport {
            override fun sendInput(data: ByteArray) {
                partsParsed.incrementAndGet()
            }

            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {}

            override fun close() {}
        }
        val query = "\u001b[c"
        val line = "\u001b[32mbuild\u001b[0m step ${"x".repeat(100)}\r\n"
        val part = line.repeat((FEED_CHUNK_BYTES - query.length) / line.length).let {
            it + " ".repeat(FEED_CHUNK_BYTES - query.length - it.length) + query
        }.encodeToByteArray()
        assertEquals(FEED_CHUNK_BYTES, part.size)
        val parts = 512
        val output = ByteArray(part.size * parts)
        repeat(parts) { part.copyInto(output, it * part.size) }
        val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 120, rows = 40))
        session.transport = transport
        try {
            val feeder = thread { session.feedOutput(output) }
            // The longest a frame waited for the terminal, in parts parsed meanwhile.
            var longestWait = 0
            var frames = 0
            while (feeder.isAlive) {
                Thread.sleep(1)
                val before = partsParsed.get()
                val during = session.withTerminal { partsParsed.get() } ?: break
                longestWait = maxOf(longestWait, during - before)
                frames++
            }
            feeder.join()
            assertEquals(parts, partsParsed.get())
            assertTrue(frames > 10, "only $frames frames ran during the output")
            // A frame waits for the part being parsed when it asks, and the replies lag the parts. The margin is for a
            // busy machine that pauses the frame's thread between counting and asking. Without a fair lock, frames
            // waited while tens or hundreds of parts were parsed.
            assertTrue(longestWait <= 16, "a frame waited while $longestWait parts were parsed")
        } finally {
            session.close()
        }
    }

    @Test
    fun clipboardReadWithoutApprovalAnswersEmptyClipboard() {
        val session = GhosttyTerminalSession()
        session.clipboard = object : GhosttyClipboard {
            override fun hasText() = true

            override fun getText() = "secret"

            override fun setText(text: String) {}
        }
        val sent = ByteArrayOutputStream()
        session.transport = object : GhosttyTerminalSession.Transport {
            override fun sendInput(data: ByteArray) {
                sent.write(data)
            }

            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {}

            override fun close() {}
        }
        try {
            session.feedOutput("\u001b]52;c;?\u001b\\".toByteArray(Charsets.UTF_8))
            assertEquals("\u001b]52;c;\u001b\\", sent.toString(Charsets.UTF_8.name()))
        } finally {
            session.close()
        }
    }
}
