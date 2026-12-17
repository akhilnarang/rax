package de.uditkaro.rax.rex

import java.io.ByteArrayOutputStream
import java.io.InputStream

/*
 * The HTTP that HostProxy reads from a browser and from a target: request heads, where a request's body ends, and
 * the head of an answer.
 */

/** Where a request goes. [host] is a name or an IP address without brackets. */
internal data class Target(val host: String, val port: Int)

/** Where the body of a request ends. */
internal sealed interface Body {
    data object None : Body

    data class Length(val bytes: Long) : Body

    /** Chunks, the last of them empty, and a trailer that ends with an empty line. */
    data object Chunked : Body

    /** At the end of the connection: everything the browser sends after the head belongs to the request. */
    data object Rest : Body
}

/**
 * A request as its target gets it: [head] is its request line and headers, and [body] says where the bytes that
 * follow end. A request [alone] is the last one of its connection: `CONNECT`, an upgrade, one that waits for
 * `100 Continue`, one in another version than HTTP/1.1, one that asks to close, or one whose body's end the head
 * does not make clear. Its body is [Body.Rest].
 */
internal class OriginRequest(val target: Target, val connect: Boolean, val head: ByteArray, val body: Body, val alone: Boolean)

/** What [BrowserInput.relay] hands on its bytes to: the bytes of the array from an offset, for a length. */
internal typealias Sink = suspend (ByteArray, Int, Int) -> Unit

/** The request line and headers a browser sent to the proxy. */
internal class RequestHead(val method: String, val target: String, val version: String, val headers: List<String>) {
    fun header(name: String): String? = headers.firstOrNull { nameOf(it).equals(name, ignoreCase = true) }?.substringAfter(':')?.trim()

    /** The values of every header called [name], with lists split at their commas. */
    private fun values(name: String): List<String> =
        headers.filter { nameOf(it).equals(name, ignoreCase = true) }
            .flatMap { it.substringAfter(':').split(',') }.map { it.trim() }.filter { it.isNotEmpty() }

    private fun has(name: String) = headers.any { nameOf(it).equals(name, ignoreCase = true) }

    /**
     * Where the request's body ends, or null when the head does not make it clear: a header line that is not
     * `name: value` with a plain name, a coding other than chunked last, chunked twice, a length beside a coding,
     * or lengths that are not one number. The proxy and the target must agree on where each request ends, so it
     * does not guess.
     */
    fun body(): Body? {
        if (!headers.all(::isFieldLine)) return null
        if (has("Transfer-Encoding")) {
            val codings = values("Transfer-Encoding")
            val chunked = codings.count { it.equals("chunked", ignoreCase = true) }
            return if (!has("Content-Length") && chunked == 1 && codings.last().equals("chunked", ignoreCase = true)) Body.Chunked else null
        }
        if (!has("Content-Length")) return Body.None
        val length = values("Content-Length").distinct().singleOrNull() ?: return null
        if (length.length > MAX_LENGTH_DIGITS || length.any { it !in '0'..'9' }) return null
        return Body.Length(length.toLong())
    }

    /** This request as its target takes it, without the proxy's headers, or null when it is not one a proxy gets. */
    fun forOrigin(): OriginRequest? {
        if (method.equals("CONNECT", ignoreCase = true)) {
            return OriginRequest(hostAndPort(target, 0) ?: return null, connect = true, head = ByteArray(0), body = Body.Rest, alone = true)
        }
        if (!target.startsWith("http://", ignoreCase = true)) return null
        val afterScheme = target.substring("http://".length)
        val end = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, end).substringAfterLast('@')
        val origin = hostAndPort(authority, 80) ?: return null
        val path = afterScheme.substring(end).substringBefore('#').let { if (it.startsWith('/')) it else "/$it" }
        val upgrade = has("Upgrade")
        val body = body()
        val alone = upgrade || has("Expect") || version != "HTTP/1.1" || body == null ||
            (values("Connection") + values("Proxy-Connection")).any { it.equals("close", ignoreCase = true) }
        // An upgrade needs its Connection header. A request alone on its connection asks the target to end the
        // connection after its answer.
        val kept = headers.filter { line ->
            val name = nameOf(line).lowercase()
            name != "proxy-authorization" && name != "proxy-connection" && (upgrade || name !in HOP_HEADERS)
        }
        val text = buildString {
            append(method).append(' ').append(path).append(' ').append(version).append("\r\n")
            kept.forEach { append(it).append("\r\n") }
            if (alone && !upgrade) append("Connection: close\r\n")
            append("\r\n")
        }
        return OriginRequest(origin, connect = false, head = text.toByteArray(Charsets.ISO_8859_1), body = if (alone) Body.Rest else body, alone = alone)
    }

    companion object {
        /** Splits `host:port`, with an IPv6 address in brackets. A [defaultPort] of 0 means the port is required. */
        fun hostAndPort(authority: String, defaultPort: Int): Target? {
            val host: String
            val port: String
            if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                host = authority.substring(1, close)
                port = authority.substring(close + 1).removePrefix(":")
            } else {
                host = authority.substringBeforeLast(':')
                port = if (':' in authority) authority.substringAfterLast(':') else ""
            }
            val number = if (port.isEmpty()) defaultPort else port.toIntOrNull() ?: return null
            if (host.isEmpty() || number !in 1..65535) return null
            return Target(host, number)
        }
    }
}

/**
 * What a browser sends on one connection to the proxy, read as request heads and the bytes of each request after
 * its head. Reads block, so it runs on a thread that may wait.
 */
internal class BrowserInput(private val input: InputStream) {
    private var buffer = ByteArray(8192)

    /** The bytes read and not taken yet are the buffer's from [start] up to [end]. */
    private var start = 0
    private var end = 0

    /** Reads more bytes into the buffer. False at the end of the input. */
    private fun fill(): Boolean {
        if (start == end) {
            start = 0
            end = 0
        } else if (end == buffer.size) {
            if (start > 0) {
                buffer.copyInto(buffer, 0, start, end)
                end -= start
                start = 0
            } else {
                buffer = buffer.copyOf(buffer.size * 2)
            }
        }
        val n = input.read(buffer, end, buffer.size - end)
        if (n < 0) return false
        end += n
        return true
    }

    /**
     * Reads up to the empty line that ends the next head, and leaves the bytes after it to be read. Empty lines
     * before the head are skipped. Null at the end of the input, and when the bytes are not an HTTP request.
     */
    fun head(): RequestHead? {
        // How many bytes from [start] were searched for the head's end already.
        var searched = 0
        while (true) {
            while (end - start >= 2 && buffer[start] == CR && buffer[start + 1] == LF) {
                start += 2
                searched = 0
            }
            val at = indexOfHeadEnd(buffer, start + maxOf(0, searched - 3), end)
            if (at >= 0) {
                val lines = String(buffer, start, at - start, Charsets.ISO_8859_1).split("\r\n")
                start = at + 4
                val first = lines.first().split(' ')
                if (first.size != 3) return null
                return RequestHead(first[0], first[1], first[2], lines.drop(1))
            }
            searched = end - start
            if (searched >= MAX_HEAD || !fill()) return null
        }
    }

    /** Hands the next [length] bytes to [sink]. False if the input ends first. */
    private suspend fun forward(length: Long, sink: Sink): Boolean {
        var left = length
        while (left > 0) {
            if (start == end && !fill()) return false
            val n = minOf(left, (end - start).toLong()).toInt()
            sink(buffer, start, n)
            start += n
            left -= n
        }
        return true
    }

    /** Hands a chunked body to [sink], up to the end of its trailer. False if the input ends first, or is not chunks. */
    private suspend fun forwardChunks(sink: Sink): Boolean {
        val chunks = ChunkedEnd()
        while (true) {
            if (start == end && !fill()) return false
            val stop = chunks.scan(buffer, start, end)
            if (stop < 0) return false
            sink(buffer, start, stop - start)
            start = stop
            if (chunks.done) return true
        }
    }

    /** Hands everything up to the end of the input to [sink]. */
    private suspend fun forwardRest(sink: Sink) {
        while (true) {
            if (start == end && !fill()) return
            sink(buffer, start, end - start)
            start = end
        }
    }

    /**
     * Hands [first] to [sink], and each request after it on this connection while it goes to the same target and
     * need not be alone. Returns when the browser ends the connection, or before a request that needs a connection
     * of its own, which the browser then sends again on a new one. [farEnded] says that the target has closed its
     * side, so a request after it would get no answer.
     */
    suspend fun relay(first: OriginRequest, sink: Sink, farEnded: () -> Boolean) {
        var request = first
        while (true) {
            sink(request.head, 0, request.head.size)
            val whole = when (val body = request.body) {
                Body.None -> true
                is Body.Length -> forward(body.bytes, sink)
                Body.Chunked -> forwardChunks(sink)
                Body.Rest -> {
                    forwardRest(sink)
                    false
                }
            }
            if (!whole) return
            val next = head()?.forOrigin() ?: return
            if (next.alone || next.target != first.target || farEnded()) return
            request = next
        }
    }
}

/**
 * Finds where a chunked body ends, in bytes that come in pieces. It reads the framing as RFC 9112 writes it, with
 * CRLF at the end of each line, and takes nothing looser, so the proxy cannot end a body where the target does not.
 */
internal class ChunkedEnd {
    private enum class State { Size, Extension, SizeLf, Data, DataCr, DataLf, LineStart, Trailer, TrailerLf, EndLf }

    private var state = State.Size
    private var size = 0L
    private var digits = 0
    private var left = 0L
    private var lineBytes = 0
    private var trailerBytes = 0

    /** True once the body has ended. */
    var done = false
        private set

    /**
     * Reads [bytes] from [from] up to [to]. Returns where the body ends among them, [to] while it goes on, or -1 for
     * bytes that are not a chunked body.
     */
    fun scan(bytes: ByteArray, from: Int, to: Int): Int {
        var i = from
        while (i < to) {
            if (state == State.Data) {
                val n = minOf(left, (to - i).toLong()).toInt()
                i += n
                left -= n
                if (left == 0L) state = State.DataCr
                continue
            }
            val b = bytes[i++]
            state = when (state) {
                State.Size -> {
                    val v = hexValue(b)
                    when {
                        v >= 0 -> {
                            if (++digits > MAX_SIZE_DIGITS) return -1
                            size = size * 16 + v
                            State.Size
                        }
                        digits == 0 -> return -1
                        b == CR -> State.SizeLf
                        b == ';'.code.toByte() || b == SP || b == HTAB -> State.Extension
                        else -> return -1
                    }
                }
                State.Extension -> when {
                    b == CR -> State.SizeLf
                    b == LF || ++lineBytes > MAX_LINE -> return -1
                    else -> State.Extension
                }
                State.SizeLf -> {
                    if (b != LF) return -1
                    lineBytes = 0
                    if (size == 0L) {
                        State.LineStart
                    } else {
                        left = size
                        State.Data
                    }
                }
                State.DataCr -> if (b == CR) State.DataLf else return -1
                State.DataLf -> {
                    if (b != LF) return -1
                    size = 0
                    digits = 0
                    State.Size
                }
                State.LineStart -> if (b == CR) State.EndLf else trailer(b) ?: return -1
                State.Trailer -> trailer(b) ?: return -1
                State.TrailerLf -> if (b == LF) State.LineStart else return -1
                State.EndLf -> {
                    if (b != LF) return -1
                    done = true
                    return i
                }
                State.Data -> error("handled above")
            }
        }
        return to
    }

    /** The state after byte [b] of a trailer field line, or null when the trailer is not one. */
    private fun trailer(b: Byte): State? = when {
        b == CR -> State.TrailerLf
        b == LF || ++trailerBytes > MAX_HEAD -> null
        else -> State.Trailer
    }

    private companion object {
        /** Fifteen hex digits fit in a Long. */
        const val MAX_SIZE_DIGITS = 15
        const val MAX_LINE = 4096
        const val SP = ' '.code.toByte()
        const val HTAB = '\t'.code.toByte()
    }
}

/**
 * Makes the answer to a request that is alone on its connection say that the connection ends with it, so the
 * browser sends no further request on it: the proxy no longer reads the browser's requests on that connection, and
 * a request it passed on unread would reach the target with the proxy's password.
 */
internal class AnswerHead {
    private var pending = ByteArray(0)
    private var passing = false

    /** True once the target sent something that is not an HTTP answer. */
    var broken = false
        private set

    /** What the browser gets for [bytes] from the target, or null when the answer is not HTTP. */
    fun pass(bytes: ByteArray): ByteArray? {
        if (passing) return bytes
        pending += bytes
        val out = ByteArrayOutputStream()
        while (!passing) {
            val end = indexOfHeadEnd(pending, 0, pending.size)
            if (end < 0) {
                if (pending.size <= MAX_HEAD) break
                broken = true
                return null
            }
            val lines = String(pending, 0, end, Charsets.ISO_8859_1).split("\r\n")
            val status = lines.first().split(' ').getOrNull(1)?.toIntOrNull()
            when {
                status == null || !lines.first().startsWith("HTTP/") -> {
                    broken = true
                    return null
                }
                // After a switch of protocols, the connection carries the new protocol to the same target.
                status == 101 -> {
                    out.write(pending)
                    passing = true
                }
                // An interim answer, and the final one follows.
                status in 100..199 -> {
                    out.write(pending, 0, end + 4)
                    pending = pending.copyOfRange(end + 4, pending.size)
                }
                else -> {
                    val kept = lines.drop(1).filter { nameOf(it).lowercase() !in HOP_HEADERS }
                    out.write((listOf(lines.first()) + kept + "Connection: close").joinToString("\r\n", postfix = "\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                    out.write(pending, end + 4, pending.size - end - 4)
                    passing = true
                }
            }
        }
        if (passing) pending = ByteArray(0)
        return out.toByteArray()
    }
}

private fun nameOf(line: String) = line.substringBefore(':').trim()

/** Whether [line] is `name: value` with a name of token characters, so it is not a fold of the line before. */
private fun isFieldLine(line: String): Boolean {
    val colon = line.indexOf(':')
    return colon > 0 && (0 until colon).all { i -> line[i].let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in TOKEN_MARKS } }
}

private const val TOKEN_MARKS = "!#$%&'*+-.^_`|~"

private val HOP_HEADERS = setOf("connection", "keep-alive", "proxy-connection")
private const val MAX_HEAD = 256 * 1024

/** A length of 18 digits fits in a Long. */
private const val MAX_LENGTH_DIGITS = 18
private const val CR = '\r'.code.toByte()
private const val LF = '\n'.code.toByte()

/** Where the empty line that ends an HTTP head starts in [bytes], between [from] and [to], or -1. */
private fun indexOfHeadEnd(bytes: ByteArray, from: Int, to: Int): Int {
    for (i in from..to - 4) {
        if (bytes[i] == CR && bytes[i + 1] == LF && bytes[i + 2] == CR && bytes[i + 3] == LF) return i
    }
    return -1
}
