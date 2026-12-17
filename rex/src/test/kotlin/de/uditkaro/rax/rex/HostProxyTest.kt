package de.uditkaro.rax.rex

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostProxyTest {
    private fun head(text: String) = RequestHead.read(text.replace("\n", "\r\n").byteInputStream(Charsets.ISO_8859_1))

    private fun String.crlf() = replace("\n", "\r\n")

    @Test
    fun aPlainRequestGoesToItsTargetAsTheOnlyOneOnItsConnection() {
        val request = head(
            "POST http://localhost:3000/api/items?page=2#top HTTP/1.1\nHost: localhost:3000\nProxy-Authorization: Basic c2VjcmV0\n" +
                "Proxy-Connection: keep-alive\nConnection: keep-alive\nContent-Length: 4\n\nbody",
        )!!.forOrigin()!!
        assertEquals(Target("localhost", 3000), request.target)
        assertFalse(request.connect)
        assertEquals(
            "POST /api/items?page=2 HTTP/1.1\nHost: localhost:3000\nContent-Length: 4\nConnection: close\n\nbody".crlf(),
            request.first.toString(Charsets.ISO_8859_1),
        )
    }

    @Test
    fun aTargetWithoutAPortOrAPathUsesPort80AndTheRootPath() {
        assertEquals(Target("intranet", 80), head("GET http://intranet HTTP/1.1\n\n")!!.forOrigin()!!.target)
        val query = head("GET http://user:pass@intranet?q=1 HTTP/1.1\n\n")!!.forOrigin()!!
        assertEquals(Target("intranet", 80), query.target)
        assertTrue(query.first.toString(Charsets.ISO_8859_1).startsWith("GET /?q=1 HTTP/1.1\r\n"))
    }

    @Test
    fun anUpgradeKeepsItsConnectionHeader() {
        val request = head("GET http://localhost:5173/ws HTTP/1.1\nConnection: Upgrade\nUpgrade: websocket\n\n")!!.forOrigin()!!
        assertEquals(
            "GET /ws HTTP/1.1\nConnection: Upgrade\nUpgrade: websocket\n\n".crlf(),
            request.first.toString(Charsets.ISO_8859_1),
        )
    }

    @Test
    fun connectNamesAHostAndAPort() {
        val request = head("CONNECT example.com:443 HTTP/1.1\nHost: example.com:443\n\n")!!.forOrigin()!!
        assertTrue(request.connect)
        assertEquals(Target("example.com", 443), request.target)
        assertEquals(0, request.first.size)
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
        val bytes = "GET http://a/ HTTP/1.1\r\nHost: a\r\n\r\nrest".toByteArray()
        val slow = object : java.io.InputStream() {
            var at = 0
            override fun read(): Int = if (at < bytes.size) bytes[at++].toInt() and 0xff else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (at >= bytes.size) return -1
                b[off] = bytes[at++]
                return 1
            }
        }
        val head = RequestHead.read(slow)!!
        assertEquals("a", head.header("host"))
        // The bytes after the head stay in the stream until they are read.
        assertEquals(0, head.rest.size)
        assertEquals('r'.code, slow.read())
    }

    @Test
    fun anAnswerEndsItsConnection() {
        val answer = AnswerHead()
        val out = answer.pass("HTTP/1.1 200 OK\nContent-Length: 2\nConnection: keep-alive\nKeep-Alive: timeout=5\n\nhi".crlf().toByteArray())!!
        assertEquals("HTTP/1.1 200 OK\nContent-Length: 2\nConnection: close\n\nhi".crlf(), out.toString(Charsets.ISO_8859_1))
        assertArrayEquals("more".toByteArray(), answer.pass("more".toByteArray()))
    }

    @Test
    fun anAnswerThatArrivesInPiecesIsPassedOnceItsHeadIsWhole() {
        val answer = AnswerHead()
        assertEquals(0, answer.pass("HTTP/1.1 404 Not Found\r\nContent-".toByteArray())!!.size)
        val out = answer.pass("Length: 0\r\n\r\n".toByteArray())!!
        assertEquals("HTTP/1.1 404 Not Found\nContent-Length: 0\nConnection: close\n\n".crlf(), out.toString(Charsets.ISO_8859_1))
    }

    @Test
    fun anInterimAnswerPassesAndTheFinalOneEndsTheConnection() {
        val answer = AnswerHead()
        val out = answer.pass("HTTP/1.1 100 Continue\n\nHTTP/1.1 201 Created\nContent-Length: 0\n\n".crlf().toByteArray())!!
        assertEquals(
            "HTTP/1.1 100 Continue\n\nHTTP/1.1 201 Created\nContent-Length: 0\nConnection: close\n\n".crlf(),
            out.toString(Charsets.ISO_8859_1),
        )
    }

    @Test
    fun aSwitchOfProtocolsPassesUnchanged() {
        val answer = AnswerHead()
        val text = "HTTP/1.1 101 Switching Protocols\nConnection: Upgrade\nUpgrade: websocket\n\nframes".crlf()
        assertEquals(text, answer.pass(text.toByteArray())!!.toString(Charsets.ISO_8859_1))
        assertArrayEquals(byteArrayOf(1, 2), answer.pass(byteArrayOf(1, 2)))
    }

    @Test
    fun bytesThatAreNotAnHttpAnswerEndTheConnection() {
        val answer = AnswerHead()
        assertNull(answer.pass("SSH-2.0-OpenSSH\r\n\r\n".toByteArray()))
        assertTrue(answer.broken)
    }
}
