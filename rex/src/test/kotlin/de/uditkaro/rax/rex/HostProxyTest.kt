package de.uditkaro.rax.rex

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostProxyTest {
    private fun String.crlf() = replace("\n", "\r\n")

    private fun input(text: String) = BrowserInput(text.crlf().byteInputStream(Charsets.ISO_8859_1))

    private fun head(text: String) = input(text).head()

    private fun ByteArray.text() = toString(Charsets.ISO_8859_1)

    private val auth = "Proxy-Authorization: Basic c2VjcmV0\n"

    /** What [BrowserInput.relay] hands on for the connection that [text] is, from its first request on. */
    private fun relayed(text: String, farEnded: () -> Boolean = { false }): String {
        val input = input(text)
        val first = input.head()!!.forOrigin()!!
        val out = ByteArrayOutputStream()
        runBlocking { input.relay(first, { b, off, n -> out.write(b, off, n) }, farEnded) }
        return out.toByteArray().text()
    }

    @Test
    fun aPlainRequestGoesToItsTargetWithoutTheProxysHeaders() {
        val request = head(
            "POST http://localhost:3000/api/items?page=2#top HTTP/1.1\nHost: localhost:3000\n$auth" +
                "Proxy-Connection: keep-alive\nConnection: keep-alive\nKeep-Alive: timeout=5\nContent-Length: 4\n\nbody",
        )!!.forOrigin()!!
        assertEquals(Target("localhost", 3000), request.target)
        assertFalse(request.connect)
        assertFalse(request.alone)
        assertEquals(Body.Length(4), request.body)
        assertEquals("POST /api/items?page=2 HTTP/1.1\nHost: localhost:3000\nContent-Length: 4\n\n".crlf(), request.head.text())
    }

    @Test
    fun aTargetWithoutAPortOrAPathUsesPort80AndTheRootPath() {
        assertEquals(Target("intranet", 80), head("GET http://intranet HTTP/1.1\n\n")!!.forOrigin()!!.target)
        val query = head("GET http://user:pass@intranet?q=1 HTTP/1.1\n\n")!!.forOrigin()!!
        assertEquals(Target("intranet", 80), query.target)
        assertTrue(query.head.text().startsWith("GET /?q=1 HTTP/1.1\r\n"))
    }

    @Test
    fun aRequestThatMustEndItsConnectionAsksTheTargetToClose() {
        for (
            text in listOf(
                "GET http://a/ HTTP/1.0\n\n",
                "GET http://a/ HTTP/1.1\nConnection: close\n\n",
                "GET http://a/ HTTP/1.1\nProxy-Connection: Close\n\n",
                "POST http://a/ HTTP/1.1\nExpect: 100-continue\nContent-Length: 3\n\n",
                "POST http://a/ HTTP/1.1\nContent-Length: 3\nTransfer-Encoding: chunked\n\n",
                "POST http://a/ HTTP/1.1\nTransfer-Encoding: chunked, gzip\n\n",
                "POST http://a/ HTTP/1.1\nTransfer-Encoding: chunked\nTransfer-Encoding: chunked\n\n",
                "POST http://a/ HTTP/1.1\nContent-Length: 3\nContent-Length: 4\n\n",
                "POST http://a/ HTTP/1.1\nContent-Length: -1\n\n",
                "POST http://a/ HTTP/1.1\nContent-Length:\n\n",
                "POST http://a/ HTTP/1.1\nContent-Length : 3\n\n",
                "POST http://a/ HTTP/1.1\nTransfer-Encoding: gzip,\n chunked\n\n",
                "GET http://a/ HTTP/1.1\nno colon\n\n",
            )
        ) {
            val request = head(text)!!.forOrigin()!!
            assertTrue(text, request.alone)
            assertEquals(text, Body.Rest, request.body)
            assertTrue(text, request.head.text().endsWith("Connection: close\r\n\r\n"))
            assertEquals(text, 1, request.head.text().split("Connection: close").size - 1)
        }
    }

    @Test
    fun theBodysEndComesFromItsHead() {
        assertEquals(Body.None, head("GET http://a/ HTTP/1.1\n\n")!!.body())
        assertEquals(Body.Length(0), head("POST http://a/ HTTP/1.1\nContent-Length: 0\n\n")!!.body())
        assertEquals(Body.Length(12), head("POST http://a/ HTTP/1.1\ncontent-length: 12, 12\n\n")!!.body())
        assertEquals(Body.Chunked, head("POST http://a/ HTTP/1.1\nTransfer-Encoding: gzip, Chunked\n\n")!!.body())
        assertNull(head("POST http://a/ HTTP/1.1\nContent-Length: 1e3\n\n")!!.body())
        assertNull(head("POST http://a/ HTTP/1.1\nContent-Length: 99999999999999999999\n\n")!!.body())
    }

    @Test
    fun anUpgradeKeepsItsConnectionHeader() {
        val request = head("GET http://localhost:5173/ws HTTP/1.1\nConnection: Upgrade\nUpgrade: websocket\n\n")!!.forOrigin()!!
        assertTrue(request.alone)
        assertEquals("GET /ws HTTP/1.1\nConnection: Upgrade\nUpgrade: websocket\n\n".crlf(), request.head.text())
    }

    @Test
    fun connectNamesAHostAndAPort() {
        val request = head("CONNECT example.com:443 HTTP/1.1\nHost: example.com:443\n\n")!!.forOrigin()!!
        assertTrue(request.connect)
        assertEquals(Target("example.com", 443), request.target)
        assertEquals(0, request.head.size)
        assertEquals(Target("::1", 8443), head("CONNECT [::1]:8443 HTTP/1.1\n\n")!!.forOrigin()!!.target)
        assertNull(head("CONNECT example.com HTTP/1.1\n\n")!!.forOrigin())
        assertNull(head("CONNECT example.com:0 HTTP/1.1\n\n")!!.forOrigin())
    }

    @Test
    fun aRequestThatIsNotForAProxyIsRefused() {
        assertNull(head("GET /index.html HTTP/1.1\nHost: localhost\n\n")!!.forOrigin())
        assertNull(head("GET ftp://files/readme HTTP/1.1\n\n")!!.forOrigin())
        assertNull(head("not http\n\n"))
        assertNull(head("GET http://cut-short HTTP/1.1\nHost: x\n"))
    }

    @Test
    fun aHeadThatArrivesByteByByteIsReadToItsEnd() {
        val bytes = "\r\nGET http://a/ HTTP/1.1\r\nHost: a\r\n\r\nrest".toByteArray()
        val slow = object : java.io.InputStream() {
            var at = 0
            override fun read(): Int = if (at < bytes.size) bytes[at++].toInt() and 0xff else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (at >= bytes.size) return -1
                b[off] = bytes[at++]
                return 1
            }
        }
        val head = BrowserInput(slow).head()!!
        assertEquals("a", head.header("host"))
        // The bytes after the head stay in the stream until they are read.
        assertEquals('r'.code, slow.read())
    }

    @Test
    fun aHeadLargerThanTheLimitIsRefused() {
        assertNull(head("GET http://a/ HTTP/1.1\nX: ${"x".repeat(300 * 1024)}\n\n"))
    }

    @Test
    fun requestsToTheSameTargetGoOnOneConnection() {
        val text = "GET http://a:8080/one HTTP/1.1\nHost: a:8080\n$auth\n" +
            "POST http://a:8080/two HTTP/1.1\n${auth}Content-Length: 5\n\nhello" +
            "\n" + // An empty line before a request is skipped.
            "POST http://a:8080/three HTTP/1.1\nTransfer-Encoding: chunked\n\n3;x=1\nabc\n0\nTrailer: t\n\n" +
            "GET http://a:8080/four HTTP/1.1\n\n"
        assertEquals(
            ("GET /one HTTP/1.1\nHost: a:8080\n\n" +
                "POST /two HTTP/1.1\nContent-Length: 5\n\nhello" +
                "POST /three HTTP/1.1\nTransfer-Encoding: chunked\n\n3;x=1\nabc\n0\nTrailer: t\n\n" +
                "GET /four HTTP/1.1\n\n").crlf(),
            relayed(text),
        )
    }

    @Test
    fun aRequestForAnotherTargetEndsTheConnectionUnsent() {
        val text = "GET http://a:8080/one HTTP/1.1\n\nPOST http://b:8080/other HTTP/1.1\n${auth}Content-Length: 3\n\nabc"
        assertEquals("GET /one HTTP/1.1\n\n".crlf(), relayed(text))
        // The same host on another port is another target.
        assertEquals("GET /one HTTP/1.1\n\n".crlf(), relayed("GET http://a:8080/one HTTP/1.1\n\nGET http://a:8081/ HTTP/1.1\n\n"))
    }

    @Test
    fun aRequestThatMustBeAloneEndsAConnectionThatCarriedOthers() {
        for (
            next in listOf(
                "GET http://a/ws HTTP/1.1\nConnection: Upgrade\nUpgrade: websocket\n\n",
                "POST http://a/ HTTP/1.1\nExpect: 100-continue\nContent-Length: 3\n\nabc",
                "GET http://a/ HTTP/1.0\n\n",
                "CONNECT a:80 HTTP/1.1\n\n",
                "GET /origin-form HTTP/1.1\n\n",
            )
        ) {
            assertEquals(next, "GET / HTTP/1.1\n\n".crlf(), relayed("GET http://a/ HTTP/1.1\n\n$next"))
        }
    }

    @Test
    fun noRequestGoesOutAfterTheTargetClosedItsSide() {
        var ended = false
        val input = input("GET http://a/one HTTP/1.1\n\nGET http://a/two HTTP/1.1\n\n")
        val first = input.head()!!.forOrigin()!!
        val out = ByteArrayOutputStream()
        runBlocking {
            input.relay(first, { b, off, n ->
                out.write(b, off, n)
                ended = true
            }) { ended }
        }
        assertEquals("GET /one HTTP/1.1\n\n".crlf(), out.toByteArray().text())
    }

    @Test
    fun aRequestAloneOnItsConnectionTakesEverythingAfterIt() {
        val text = "GET http://a/ws HTTP/1.1\nConnection: Upgrade\nUpgrade: websocket\n\n\u0001\u0002frames GET http://b/ HTTP/1.1\n\n"
        assertEquals(
            "GET /ws HTTP/1.1\nConnection: Upgrade\nUpgrade: websocket\n\n\u0001\u0002frames GET http://b/ HTTP/1.1\n\n".crlf(),
            relayed(text),
        )
    }

    @Test
    fun aBodyThatEndsEarlyEndsTheConnection() {
        assertEquals(
            "POST / HTTP/1.1\nContent-Length: 10\n\nshort".crlf(),
            relayed("POST http://a/ HTTP/1.1\nContent-Length: 10\n\nshort"),
        )
        // Not chunks: what came before the fault goes on, and nothing after it.
        assertEquals(
            "POST / HTTP/1.1\nTransfer-Encoding: chunked\n\n".crlf(),
            relayed("POST http://a/ HTTP/1.1\nTransfer-Encoding: chunked\n\nzz\nabc\n0\n\nGET http://a/ HTTP/1.1\n\n"),
        )
    }

    private fun chunkedEnd(body: String, piece: Int): Int? {
        val bytes = body.toByteArray(Charsets.ISO_8859_1)
        val end = ChunkedEnd()
        var at = 0
        while (at < bytes.size) {
            val to = minOf(bytes.size, at + piece)
            val stop = end.scan(bytes, at, to)
            if (stop < 0) return -1
            if (end.done) return stop
            at = to
        }
        return null
    }

    @Test
    fun theEndOfChunksIsFoundInPiecesOfAnySize() {
        val body = "1a\r\n" + "x".repeat(26) + "\r\nA; name=\"v\"\r\n0123456789\r\n000\r\nExpires: never\r\nX: y\r\n\r\n"
        for (piece in listOf(1, 2, 3, 7, body.length, body.length + 10)) {
            assertEquals("piece $piece", body.length, chunkedEnd(body + "NEXT", piece))
        }
        assertEquals(5, chunkedEnd("0\r\n\r\nGET", 1))
    }

    @Test
    fun chunksThatAreNotFramedAsTheRuleSaysAreRefused() {
        for (
            body in listOf(
                "\r\n",
                "g\r\n",
                "3\nabc\r\n0\r\n\r\n",
                "3\r\nabcd\r\n0\r\n\r\n",
                "3\r\nabc\n0\r\n\r\n",
                "0\r\nX: y\n\r\n",
                "1000000000000000\r\n",
                "-1\r\n",
            )
        ) {
            assertEquals(body, -1, chunkedEnd(body, 1))
        }
        // Not ended yet.
        assertNull(chunkedEnd("5\r\nab", 1))
    }

    @Test
    fun anAnswerToARequestAloneOnItsConnectionEndsIt() {
        val answer = AnswerHead()
        val out = answer.pass("HTTP/1.1 200 OK\nContent-Length: 2\nConnection: keep-alive\nKeep-Alive: timeout=5\n\nhi".crlf().toByteArray())!!
        assertEquals("HTTP/1.1 200 OK\nContent-Length: 2\nConnection: close\n\nhi".crlf(), out.text())
        assertArrayEquals("more".toByteArray(), answer.pass("more".toByteArray()))
    }

    @Test
    fun anAnswerThatArrivesInPiecesIsPassedOnceItsHeadIsWhole() {
        val answer = AnswerHead()
        assertEquals(0, answer.pass("HTTP/1.1 404 Not Found\r\nContent-".toByteArray())!!.size)
        val out = answer.pass("Length: 0\r\n\r\n".toByteArray())!!
        assertEquals("HTTP/1.1 404 Not Found\nContent-Length: 0\nConnection: close\n\n".crlf(), out.text())
    }

    @Test
    fun anInterimAnswerPassesAndTheFinalOneEndsTheConnection() {
        val answer = AnswerHead()
        val out = answer.pass("HTTP/1.1 100 Continue\n\nHTTP/1.1 201 Created\nContent-Length: 0\n\n".crlf().toByteArray())!!
        assertEquals("HTTP/1.1 100 Continue\n\nHTTP/1.1 201 Created\nContent-Length: 0\nConnection: close\n\n".crlf(), out.text())
    }

    @Test
    fun aSwitchOfProtocolsPassesUnchanged() {
        val answer = AnswerHead()
        val text = "HTTP/1.1 101 Switching Protocols\nConnection: Upgrade\nUpgrade: websocket\n\nframes".crlf()
        assertEquals(text, answer.pass(text.toByteArray())!!.text())
        assertArrayEquals(byteArrayOf(1, 2), answer.pass(byteArrayOf(1, 2)))
    }

    @Test
    fun bytesThatAreNotAnHttpAnswerEndTheConnection() {
        val answer = AnswerHead()
        assertNull(answer.pass("SSH-2.0-OpenSSH\r\n\r\n".toByteArray()))
        assertTrue(answer.broken)
    }

    @Test
    fun aNewProxyClosesOnlyTheTunnelsThatAProxyLeft() {
        val open = setOf("rax-browser aaaa", "rax-browser bbbb")
        // A proxy that is open, such as the browser's while a download starts one of its own, keeps its tunnels.
        assertFalse(HostProxy.isLeftTunnel("rax-browser aaaa", owner = "me", me = "me", open = open))
        assertTrue(HostProxy.isLeftTunnel("rax-browser gone", owner = "me", me = "me", open = open))
        assertTrue(HostProxy.isLeftTunnel("rax-browser gone", owner = null, me = "me", open = open))
        // Rax on another device has its own proxies in the session.
        assertFalse(HostProxy.isLeftTunnel("rax-browser gone", owner = "other", me = "me", open = open))
        // A tunnel the user made.
        assertFalse(HostProxy.isLeftTunnel("mine", owner = null, me = "me", open = open))
    }
}
