package io.github.xchacha20_poly1305.libghostty

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `rex-snapshot.ghostsnp` is the snapshot Rex sent at the start of a pane's stream, in a pane that ran
 * `rex-snapshot.sh` on an 80×24 screen. `rex-snapshot-history.ghostsnp` is one from a pane that ran
 * `rex-snapshot-history.sh`, whose scrollback comes in two history pages after the READY record.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GhosttySnapshotTest {

    // The session posts to the main thread, which a JVM test does not have.
    @BeforeTest
    fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @AfterTest
    fun resetMain() = Dispatchers.resetMain()

    private fun snapshot(name: String = "rex-snapshot"): ByteArray =
        javaClass.getResourceAsStream("/$name.ghostsnp")!!.use { it.readBytes() }

    private inline fun restored(block: (GhosttyTerminalSession) -> Unit) {
        val session = assertNotNull(GhosttyTerminalSession.restore(snapshot()))
        try {
            block(session)
        } finally {
            session.close()
        }
    }

    @Test
    fun restoresTheScreen() = restored { session ->
        val screen = assertNotNull(session.screenText())
        assertContains(screen, "line 300 colour 4 bold")
        assertContains(screen, "truecolor ── ██ done")
        assertFalse("line 001" in screen)
    }

    @Test
    fun takesItsSizeFromTheSnapshot() = restored { session ->
        assertEquals(80 to 24, session.columns to session.rows)
    }

    @Test
    fun restoresTheScrollback() = restored { session ->
        val transcript = assertNotNull(session.transcriptText())
        assertContains(transcript, "line 001 colour 1 bold")
        assertContains(transcript, "line 150 colour 6 bold")
    }

    @Test
    fun takesOutputAfterTheSnapshot() = restored { session ->
        session.feedOutput("after the snapshot\r\n".toByteArray())
        assertContains(assertNotNull(session.screenText()), "after the snapshot")
    }

    @Test
    fun restoresASnapshotThatCameInParts() {
        // The stream hands on a snapshot in the blocks it arrived in; uneven ones here, so records cross them.
        val parts = snapshot().toList().chunked(997) { it.toByteArray() }
        val session = assertNotNull(GhosttyTerminalSession.restore(parts))
        try {
            assertContains(assertNotNull(session.screenText()), "line 300 colour 4 bold")
            assertContains(assertNotNull(session.transcriptText()), "line 001 colour 1 bold")
        } finally {
            session.close()
        }
    }

    /** Where the snapshot's READY record ends: records are `tag u16, length u32, crc u32, payload` after 10 bytes. */
    private fun readyEnd(snapshot: ByteArray): Int {
        val buffer = java.nio.ByteBuffer.wrap(snapshot).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var at = 10
        while (true) {
            val tag = buffer.getShort(at).toInt()
            at += 10 + buffer.getInt(at + 2)
            if (tag == 5) return at
        }
    }

    /** Restores the history fixture from its head, then feeds the rest in uneven pieces, as from the network. */
    private fun restoredInSteps(options: GhosttyTerminalSession.Options, check: (GhosttyTerminalSession) -> Unit) {
        val snapshot = snapshot("rex-snapshot-history")
        val ready = readyEnd(snapshot)
        val session = assertNotNull(GhosttyTerminalSession.restoreReady(listOf(snapshot.copyOf(ready)), options))
        try {
            assertContains(assertNotNull(session.screenText()), "END OF HISTORY")
            assertFalse("history 0001" in assertNotNull(session.transcriptText()))
            val atReady = historyLines(session)
            val rest = snapshot.copyOfRange(ready, snapshot.size).toList().chunked(997) { it.toByteArray() }
            val more = rest.dropLast(1).map { session.feedHistory(it) }
            // The newest pages are in before the snapshot ends.
            val beforeTheEnd = historyLines(session)
            assertTrue(beforeTheEnd > atReady, "$beforeTheEnd lines before the end, $atReady at READY")
            // It takes every piece but the last, which ends the snapshot.
            assertEquals(List(rest.size - 1) { true } + false, more + session.feedHistory(rest.last()))
            check(session)
        } finally {
            session.close()
        }
    }

    private fun historyLines(session: GhosttyTerminalSession) =
        Regex("history \\d{4}").findAll(assertNotNull(session.transcriptText())).count()

    @Test
    fun showsTheScreenBeforeTheScrollbackArrives() = restoredInSteps(GhosttyTerminalSession.Options()) { session ->
        val transcript = assertNotNull(session.transcriptText())
        assertContains(transcript, "history 0001 colour")
        assertContains(transcript, "history 2800 colour")
        assertEquals(2800, historyLines(session))
        session.feedOutput("after the snapshot\r\n".toByteArray())
        assertContains(assertNotNull(session.screenText()), "after the snapshot")
    }

    @Test
    fun keepsTheNewestScrollbackWithinTheLimit() =
        restoredInSteps(GhosttyTerminalSession.Options(restoredScrollbackBytes = 1)) { session ->
            // The limit holds at least the page the screen is on, and the older pages stay out.
            val transcript = assertNotNull(session.transcriptText())
            assertContains(transcript, "history 2800 colour")
            assertFalse("history 0001" in transcript)
        }

    @Test
    fun rejectsADamagedSnapshot() {
        val damaged = snapshot().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        assertNull(GhosttyTerminalSession.restore(damaged))
        assertNull(GhosttyTerminalSession.restore(snapshot().copyOf(1000)))
        assertNull(GhosttyTerminalSession.restore("not a snapshot".toByteArray()))
    }
}
