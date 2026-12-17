package de.uditkaro.rax.rex

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An HTTP proxy on this device whose connections leave from the computer that runs Rex. A browser that uses it
 * reaches what the computer reaches: its localhost, and the names and addresses of its network.
 *
 * For each host and port a request names, the proxy makes a dial tunnel block in the session, which connects
 * there from the computer, and each of the browser's connections is one data stream of that block. It takes
 * `CONNECT`, which carries https and WebSockets, and plain http requests, one per connection.
 *
 * It listens on the loopback address, which every app on the device reaches, so a request must carry
 * [user] and [password] in `Proxy-Authorization`. A request without them gets a 407 for [realm].
 */
class HostProxy private constructor(private val host: RexHost, private val sessionId: String, parent: CoroutineScope) {
    private val server = ServerSocket(0, 50, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    // Each open connection holds a thread while it reads from the browser. A view of the IO dispatcher has threads
    // of its own, so a page with many connections leaves the app's other IO work its threads.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(
        parent.coroutineContext + SupervisorJob(parent.coroutineContext.job) + Dispatchers.IO.limitedParallelism(MAX_CONNECTIONS),
    )

    /** The port on 127.0.0.1 that the proxy listens on. */
    val port: Int = server.localPort
    val user: String = "rax"
    val password: String = randomToken()

    /** The realm of the proxy's 407, which tells its challenge from a website's. */
    val realm: String = "Rax ${randomToken()}"

    private val authorization = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val streamNames = AtomicLong()

    /** A dial tunnel to one host and port. [block] is its block's ID once Rex has made it. */
    private class Tunnel(val block: Deferred<String>, val client: String?) {
        var streams = 0
        var usedAt = 0L
    }

    private val lock = Mutex()
    private val tunnels = HashMap<Target, Tunnel>()

    init {
        scope.launch { runCatching { closeLeftovers() } }
        scope.launch {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                sockets += socket
                launch {
                    try {
                        socket.use { serve(it) }
                    } catch (_: IOException) {
                    } catch (_: RexException) {
                    } finally {
                        sockets -= socket
                    }
                }
            }
        }
    }

    /** Stops the proxy, ends its connections and closes its tunnels on the computer. */
    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        scope.coroutineContext.job.cancelAndJoin()
        val left = lock.withLock { tunnels.values.toList().also { tunnels.clear() } }
        if (left.isEmpty()) return@withContext
        withTimeoutOrNull(READY_TIMEOUT_MS) { host.state.first { it.canCall(sessionId) } }
        left.forEach { closeBlock(it) }
    }

    private suspend fun serve(socket: Socket) {
        socket.soTimeout = HEAD_TIMEOUT_MS
        val output = socket.getOutputStream()
        val head = RequestHead.read(socket.getInputStream()) ?: return
        val given = head.header("Proxy-Authorization").orEmpty().toByteArray()
        if (!MessageDigest.isEqual(given, authorization.toByteArray())) {
            output.write(
                ("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"$realm\"\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            return
        }
        val request = head.forOrigin()
        if (request == null) {
            output.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        socket.soTimeout = 0
        relay(socket, request)
    }

    /** Carries one connection of the browser to [request]'s target and back, until either side ends it. */
    private suspend fun relay(socket: Socket, request: OriginRequest) {
        val (tunnel, stream) = connect(request.target)
        try {
            val output = socket.getOutputStream()
            if (request.connect) output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            var sent = 0
            while (sent < request.first.size) {
                val n = minOf(ByteStream.MAX_MESSAGE, request.first.size - sent)
                stream.write(request.first.copyOfRange(sent, sent + n), n)
                sent += n
            }
            val answer = if (request.connect) null else AnswerHead()
            coroutineScope {
                launch {
                    try {
                        while (true) {
                            val bytes = stream.read()?.toByteArray() ?: break
                            output.write(if (answer == null) bytes else answer.pass(bytes) ?: break)
                            output.flush()
                        }
                        // The far end has sent all it has, and the browser can still send.
                        if (stream.closeCode == null && answer?.broken != true) socket.shutdownOutput() else socket.close()
                    } catch (_: IOException) {
                        runCatching { socket.close() }
                    }
                }
                val input = socket.getInputStream()
                val buffer = ByteArray(ByteStream.MAX_MESSAGE)
                try {
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        stream.write(buffer, n)
                    }
                } catch (_: IOException) {
                } catch (_: RexException) {
                }
                // A browser closes a connection it is done with, and the tunnel's end closes with it.
                stream.close()
            }
        } finally {
            stream.close()
            val lostOwner = stream.closeCode == ByteStream.NOT_OWNER
            lock.withLock {
                tunnel.streams--
                if (lostOwner && tunnels[request.target] === tunnel) tunnels -= request.target
            }
            if (lostOwner) closeBlock(tunnel)
        }
    }

    /** Opens a stream of the tunnel to [target], and makes the tunnel first if there is none. */
    private suspend fun connect(target: Target): Pair<Tunnel, ByteStream> {
        withTimeoutOrNull(READY_TIMEOUT_MS) { host.state.first { it.canCall(sessionId) } }
            ?: throw RexException.notConnected()
        var attempt = 0
        while (true) {
            val tunnel = tunnel(target)
            try {
                val reply = host.client.call("data.connect", buildJsonObject {
                    put("session_id", sessionId)
                    put("block_id", tunnel.block.await())
                    put("data_ref_id", "conn:${streamNames.incrementAndGet()}")
                    put("subprotocol", ByteStream.SUBPROTOCOL)
                })
                val stream = ByteStream(host, ByteStream.ticket(reply, "data.connect"))
                try {
                    stream.handshake()
                } catch (e: RexException) {
                    stream.close()
                    throw e
                }
                return tunnel to stream
            } catch (e: RexException) {
                lock.withLock {
                    tunnel.streams--
                    if (tunnels[target] === tunnel) tunnels -= target
                }
                // The tunnel's block is gone, for example because Rex started again. A new one takes its place.
                if (e.code != "not_found" || attempt++ > 0) throw e
            }
        }
    }

    /** The tunnel to [target], counted as in use by one more stream. */
    private suspend fun tunnel(target: Target): Tunnel {
        val me = host.state.value.clientId
        val gone = ArrayList<Tunnel>()
        val tunnel = lock.withLock {
            // Only its owner may use a tunnel, and a connection that came back as a new client owns none of them.
            if (me != null) tunnels.values.removeAll { t -> (t.client != me).also { if (it) gone += t } }
            val tunnel = tunnels.getOrPut(target) { Tunnel(scope.async { dial(target) }, me) }
            tunnel.streams++
            tunnel.usedAt = System.nanoTime()
            if (tunnels.size > MAX_TUNNELS) {
                val idle = tunnels.entries.filter { it.value.streams == 0 }.sortedBy { it.value.usedAt }
                idle.take(tunnels.size - MAX_TUNNELS).forEach { (key, value) ->
                    tunnels -= key
                    gone += value
                }
            }
            tunnel
        }
        gone.forEach { scope.launch { closeBlock(it) } }
        return tunnel
    }

    private suspend fun dial(target: Target): String {
        val reply = host.client.call("session.new_block", buildJsonObject {
            put("session_id", sessionId)
            put("flavor", DIAL)
            put("label", LABEL)
            put("options", buildJsonObject {
                put("host", target.host)
                put("port", target.port)
            })
        })
        return reply.str("block_id") ?: throw RexException("bad_reply", 0, "session.new_block returned no block")
    }

    private suspend fun closeBlock(tunnel: Tunnel) {
        val block = runCatching { tunnel.block.await() }.getOrNull() ?: return
        closeBlock(block)
    }

    private suspend fun closeBlock(block: String) {
        runCatching {
            host.client.call("block.close", buildJsonObject { put("session_id", sessionId); put("block_id", block) })
        }
    }

    /**
     * Closes the tunnels a proxy left in the session when Rax ended before it could close them: those with
     * the proxy's label that no client owns.
     */
    private suspend fun closeLeftovers() {
        host.state.first { it.canCall(sessionId) }
        val reply = host.client.call("session.list_blocks", buildJsonObject { put("session_id", sessionId) })
        (reply["blocks"] as? JsonArray).orEmpty().forEach { b ->
            val block = b as? JsonObject ?: return@forEach
            if (block.str("flavor") == DIAL && block.str("label") == LABEL && block.str("owner") == null) {
                block.str("block_id")?.let { closeBlock(it) }
            }
        }
    }

    companion object {
        /** Opens a proxy for [sessionId], which holds its tunnels. It runs in [scope] until [close]. */
        suspend fun open(host: RexHost, sessionId: String, scope: CoroutineScope): HostProxy =
            withContext(Dispatchers.IO) { HostProxy(host, sessionId, scope) }

        private const val DIAL = "com.superlogical.tunnel.dial"
        private const val LABEL = "rax-browser"

        /** Idle tunnels are closed past this many, so a long visit to many sites does not fill the session with blocks. */
        private const val MAX_TUNNELS = 48
        private const val MAX_CONNECTIONS = 64
        private const val HEAD_TIMEOUT_MS = 30_000
        private const val READY_TIMEOUT_MS = 10_000L

        private fun randomToken(): String =
            ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }
}

/** Where a request goes. [host] is a name or an IP address without brackets. */
internal data class Target(val host: String, val port: Int)

/** A request as its target gets it: [first] is what to send before the rest of the browser's bytes. */
internal class OriginRequest(val target: Target, val connect: Boolean, val first: ByteArray)

/**
 * Makes the answer to a plain http request say that its connection ends with it. A browser sends its next
 * request, for any site, on a proxy connection that stays open, and the proxy carries each connection to one
 * target only.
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
                    val kept = lines.drop(1).filter { it.substringBefore(':').trim().lowercase() !in HOP_HEADERS }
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

private val HOP_HEADERS = setOf("connection", "keep-alive", "proxy-connection")
private const val MAX_HEAD = 256 * 1024
private const val CR = '\r'.code.toByte()
private const val LF = '\n'.code.toByte()

/** Where the empty line that ends an HTTP head starts in [bytes], between [from] and [to], or -1. */
private fun indexOfHeadEnd(bytes: ByteArray, from: Int, to: Int): Int {
    for (i in from..to - 4) {
        if (bytes[i] == CR && bytes[i + 1] == LF && bytes[i + 2] == CR && bytes[i + 3] == LF) return i
    }
    return -1
}

/** The request line and headers a browser sent to the proxy, and [rest], the bytes that came after them. */
internal class RequestHead(val method: String, val target: String, val version: String, val headers: List<String>, val rest: ByteArray) {
    fun header(name: String): String? =
        headers.firstOrNull { it.substringBefore(':').trim().equals(name, ignoreCase = true) }?.substringAfter(':')?.trim()

    /** This request as its target takes it, or null when it is not one a proxy gets. */
    fun forOrigin(): OriginRequest? {
        if (method.equals("CONNECT", ignoreCase = true)) {
            return OriginRequest(hostAndPort(target, 0) ?: return null, connect = true, first = rest)
        }
        if (!target.startsWith("http://", ignoreCase = true)) return null
        val afterScheme = target.substring("http://".length)
        val end = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, end).substringAfterLast('@')
        val origin = hostAndPort(authority, 80) ?: return null
        val path = afterScheme.substring(end).substringBefore('#').let { if (it.startsWith('/')) it else "/$it" }
        // An upgrade needs its Connection header. Any other request is the only one on its connection, so
        // the target ends the connection after its answer.
        val upgrade = header("Upgrade") != null
        val kept = headers.filter { line ->
            val name = line.substringBefore(':').trim().lowercase()
            name != "proxy-authorization" && name != "proxy-connection" && (upgrade || name !in HOP_HEADERS)
        }
        val text = buildString {
            append(method).append(' ').append(path).append(' ').append(version).append("\r\n")
            kept.forEach { append(it).append("\r\n") }
            if (!upgrade) append("Connection: close\r\n")
            append("\r\n")
        }
        return OriginRequest(origin, connect = false, first = text.toByteArray(Charsets.ISO_8859_1) + rest)
    }

    companion object {
        /** Reads up to the empty line that ends the headers. Null when the bytes are not an HTTP request. */
        fun read(input: InputStream): RequestHead? {
            var bytes = ByteArray(8192)
            var size = 0
            var end = -1
            while (end < 0) {
                if (size == bytes.size) {
                    if (size >= MAX_HEAD) return null
                    bytes = bytes.copyOf(size * 2)
                }
                val n = input.read(bytes, size, bytes.size - size)
                if (n < 0) return null
                val from = maxOf(0, size - 3)
                size += n
                end = indexOfHeadEnd(bytes, from, size)
            }
            val lines = String(bytes, 0, end, Charsets.ISO_8859_1).split("\r\n")
            val start = lines.first().split(' ')
            if (start.size != 3) return null
            return RequestHead(start[0], start[1], start[2], lines.drop(1), bytes.copyOfRange(end + 4, size))
        }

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
