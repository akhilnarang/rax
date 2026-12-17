package de.uditkaro.rax.rex

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadTest {
    /** Runs [test] with a host that has attached a session with one pane, `block:a`. */
    private fun withHost(rex: FakeRex, test: suspend (RexHost) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val host = RexHost(rex.endpoint, rex.http, ClientIdentity("Rax test", "0", "jvm"), scope)
        rex.sessions += "session:1" to "work"
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
        try {
            host.start()
            withTimeout(10_000) { host.state.first { it.canCall("session:1") } }
            test(host)
        } finally {
            host.stop()
            scope.cancel()
            rex.close()
        }
    }

    @Test
    fun aDownloadStopsWellPastItsAnnouncedSize() {
        val rex = FakeRex()
        rex.facts["block:a" to "download_begin"] = buildJsonObject {
            put("ticket", FakeRex.ticket(16))
            put("name", "zero")
            put("size", 0)
        }
        // A file that does not end, as a device file or a server that sends more than it said would.
        rex.onData = { data ->
            data.welcome(nonce = 0)
            Thread {
                quietly { repeat(1_000) { data.send(ByteArray(32 * 1024)) } }
            }.start()
        }
        withHost(rex) { host ->
            val out = ByteArrayOutputStream()
            val failure = runCatching { host.download("session:1", "block:a", "/dev/zero", { out }) {} }.exceptionOrNull()
            assertEquals("size_changed", (failure as RexException).code)
            assertTrue(out.size() <= downloadLimit(0))
        }
    }

    @Test
    fun theLimitLeavesRoomForAFileThatGrows() {
        assertEquals(1024 * 1024L, downloadLimit(0))
        assertEquals(150L + 1024 * 1024, downloadLimit(100))
        assertEquals(1024 * 1024L, downloadLimit(-5))
        assertTrue(downloadLimit(Long.MAX_VALUE) > 0)
    }

    @Test
    fun aNameListedTwiceIsKeptOnce() {
        val rex = FakeRex()
        rex.facts["block:a" to "list_dir"] = buildJsonObject {
            put("path", "/tmp")
            put("status", "ok")
            put("entries", buildJsonArray {
                add(buildJsonObject { put("name", "a"); put("file", true) })
                add(buildJsonObject { put("name", "a") })
                add(buildJsonObject { put("name", "b") })
            })
        }
        withHost(rex) { host ->
            assertEquals(listOf(RemoteEntry("a", true), RemoteEntry("b", false)), host.listDir("session:1", "block:a", "/tmp").entries)
        }
    }

    @Test
    fun aChildPathUsesTheSeparatorOfItsDirectory() {
        assertEquals("/home/me/notes.txt", remoteChild("/home/me", "notes.txt"))
        assertEquals("/notes.txt", remoteChild("/", "notes.txt"))
        assertEquals("""C:\Users\me\notes.txt""", remoteChild("""C:\Users\me""", "notes.txt"))
        assertEquals("""C:\notes.txt""", remoteChild("""C:\""", "notes.txt"))
        // A backslash is an ordinary character in a Unix name.
        assertEquals("""/tmp/a\b/notes.txt""", remoteChild("""/tmp/a\b""", "notes.txt"))
    }

    @Test
    fun aParentPathStopsAtTheTopOfTheFilesystem() {
        assertEquals("/home", remoteParent("/home/me"))
        assertEquals("/home", remoteParent("/home/me/"))
        assertEquals("/", remoteParent("/home"))
        assertNull(remoteParent("/"))
        assertEquals("""C:\Users""", remoteParent("""C:\Users\me"""))
        assertEquals("""C:\""", remoteParent("""C:\Users"""))
        assertNull(remoteParent("""C:\"""))
    }
}
