package de.uditkaro.rax.rex

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
 * `CONNECT`, which carries https and WebSockets, and plain http requests. A connection with plain http requests
 * carries them one after another while they go to the same host and port.
 *
 * It listens on the loopback address, which every app on the device reaches, so the first request of a connection
 * must carry [user] and [password] in `Proxy-Authorization`. A request without them gets a 407 for [realm].
 */
class HostProxy private constructor(private val host: RexHost, private val sessionId: String, parent: CoroutineScope) {
    private val server = ServerSocket(0, 50, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))

    // Each open connection holds a thread of [readers] while it waits for the browser's bytes. Answers go back on
    // [writers], and connections are taken on a thread of their own, so connections that wait hold up neither
    // answers nor new connections. Views of the IO dispatcher have threads of their own, so a page with many
    // connections leaves the app's other IO work its threads.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val readers = Dispatchers.IO.limitedParallelism(MAX_CONNECTIONS + MAX_UNPROVEN)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val writers = Dispatchers.IO.limitedParallelism(MAX_CONNECTIONS)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val acceptor = Dispatchers.IO.limitedParallelism(1)

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job) + writers)

    /** The port on 127.0.0.1 that the proxy listens on. */
    val port: Int = server.localPort
    val user: String = "rax"
    val password: String = randomToken()

    /** The realm of the proxy's 407, which tells its challenge from a website's. */
    val realm: String = "Rax ${randomToken()}"

    /** The label of this proxy's tunnel blocks, which tells them from those of an earlier proxy. */
    private val label = "$LABEL ${randomToken().take(8)}"

    private val authorization = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val streamNames = AtomicLong()

    /** Connections that have not shown the password yet, oldest first, each with the job that closes it when its time is up. */
    private val unproven = LinkedHashMap<Socket, Job>()

    /** A dial tunnel to one host and port. [block] is its block's ID once Rex has made it. */
    private class Tunnel(val block: Deferred<String>, val client: String?) {
        var streams = 0
        var usedAt = 0L

        /** Out of [tunnels]: no new stream uses it, and its block closes once its last stream ends. */
        var retired = false
    }

    private val lock = Mutex()
    private val tunnels = HashMap<Target, Tunnel>()

    /** Whether this proxy started to make a tunnel. Guarded by [lock]. */
    private var dialed = false

    init {
        open += label
        scope.launch {
            quietly {
                host.state.first { it.canCall(sessionId) }
                val me = host.state.value.clientId
                closeTunnels { label, owner -> isLeftTunnel(label, owner, me, open) }
            }
        }
        scope.launch(acceptor) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                sockets += socket
                admit(socket)
                launch(readers) {
                    try {
                        socket.use { serve(it) }
                    } catch (_: IOException) {
                    } catch (_: RexException) {
                    } finally {
                        sockets -= socket
                        proven(socket)
                    }
                }
            }
        }
    }

    /** Stops the proxy, ends its connections and closes its tunnels on the computer. */
    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        try {
            quietly { server.close() }
            sockets.forEach { quietly { it.close() } }
            scope.coroutineContext.job.cancelAndJoin()
            if (!lock.withLock { dialed }) return@withContext
            // Rex keeps a client whose connection dropped for a minute, and its tunnels with it, so the proxy waits
            // a little longer than that for the connection to come back.
            withTimeoutOrNull(CLOSE_WAIT_MS) { host.state.first { it.canCall(sessionId) } } ?: return@withContext
            // By label, so a tunnel whose dial was cancelled before its answer arrived closes too.
            quietly { closeTunnels { label, _ -> label == this@HostProxy.label } }
        } finally {
            // Tunnels that are still on the computer are now left, for a later proxy to close.
            open -= label
        }
    }

    /**
     * Counts [socket] among the connections that have not shown the password, and closes it if it does not within
     * [HEAD_TIMEOUT_MS]. Past [MAX_UNPROVEN] of them, the oldest closes, so other apps cannot fill the proxy with
     * connections that wait, and the browser, which sends its request at once, still gets through.
     */
    private fun admit(socket: Socket) {
        val timer = scope.launch {
            delay(HEAD_TIMEOUT_MS)
            quietly { socket.close() }
        }
        val oldest = synchronized(unproven) {
            unproven[socket] = timer
            if (unproven.size > MAX_UNPROVEN) unproven.keys.first().also { unproven.remove(it)?.cancel() } else null
        }
        oldest?.let { quietly { it.close() } }
    }

    private fun proven(socket: Socket) {
        synchronized(unproven) { unproven.remove(socket) }?.cancel()
    }

    private suspend fun serve(socket: Socket) {
        val input = BrowserInput(socket.getInputStream())
        val output = socket.getOutputStream()
        val head = input.head() ?: return
        val given = head.header("Proxy-Authorization").orEmpty().toByteArray()
        if (!MessageDigest.isEqual(given, authorization.toByteArray())) {
            output.write(
                ("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"$realm\"\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            return
        }
        proven(socket)
        val request = head.forOrigin()
        if (request == null) {
            output.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        relay(socket, input, request)
    }

    /** Carries one connection of the browser to [first]'s target and back, until either side ends it. */
    private suspend fun relay(socket: Socket, input: BrowserInput, first: OriginRequest) {
        val (tunnel, stream) = connect(first.target)
        try {
            val output = socket.getOutputStream()
            if (first.connect) output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            val answer = if (!first.connect && first.alone) AnswerHead() else null
            val farEnded = AtomicBoolean()
            coroutineScope {
                launch(writers) {
                    try {
                        while (true) {
                            val bytes = stream.read()?.toByteArray() ?: break
                            output.write(if (answer == null) bytes else answer.pass(bytes) ?: break)
                            output.flush()
                        }
                        farEnded.set(true)
                        // The far end has sent all it has, and the browser can still send.
                        if (stream.closeCode == null && answer?.broken != true) socket.shutdownOutput() else socket.close()
                    } catch (_: IOException) {
                        quietly { socket.close() }
                    }
                }
                try {
                    input.relay(first, { bytes, offset, length -> send(stream, bytes, offset, length) }, farEnded::get)
                } catch (_: IOException) {
                } catch (_: RexException) {
                }
                // The browser closed the connection, or sent a request that needs a new one. The tunnel's end closes
                // with it.
                stream.close()
            }
        } finally {
            stream.close()
            val lostOwner = stream.closeCode == ByteStream.NOT_OWNER
            val unused = lock.withLock {
                tunnel.streams--
                if (lostOwner) retire(first.target, tunnel) else tunnel.retired && tunnel.streams == 0
            }
            if (unused) scope.launch { closeBlock(tunnel) }
        }
    }

    /** Sends [length] bytes of [bytes] from [offset] on [stream], in messages it takes. */
    private suspend fun send(stream: ByteStream, bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        val end = offset + length
        while (at < end) {
            val n = minOf(ByteStream.MAX_MESSAGE, end - at)
            stream.write(bytes, at, n)
            at += n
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
                // A new tunnel takes the place of one that failed, for example because Rex started again and its
                // block is gone, or because it did not answer in time.
                val unused = lock.withLock {
                    tunnel.streams--
                    retire(target, tunnel)
                }
                if (unused) scope.launch { closeBlock(tunnel) }
                if (e.code != "not_found" || attempt++ > 0) throw e
            }
        }
    }

    /** The tunnel to [target], counted as in use by one more stream. */
    private suspend fun tunnel(target: Target): Tunnel {
        val me = host.state.value.clientId
        val unused = ArrayList<Tunnel>()
        val tunnel = lock.withLock {
            // Only its owner may use a tunnel, and a connection that came back as a new client owns none of them.
            if (me != null) {
                tunnels.entries.filter { it.value.client != me }.forEach { (key, t) -> if (retire(key, t)) unused += t }
            }
            val tunnel = tunnels.getOrPut(target) {
                dialed = true
                Tunnel(scope.async { dial(target) }, me)
            }
            tunnel.streams++
            tunnel.usedAt = System.nanoTime()
            if (tunnels.size > MAX_TUNNELS) {
                val idle = tunnels.entries.filter { it.value.streams == 0 }.sortedBy { it.value.usedAt }
                idle.take(tunnels.size - MAX_TUNNELS).forEach { (key, t) -> if (retire(key, t)) unused += t }
            }
            tunnel
        }
        unused.forEach { scope.launch { closeBlock(it) } }
        return tunnel
    }

    /** Takes [tunnel] out of [tunnels], and returns whether no stream uses it, so its block can close. Call with [lock] held. */
    private fun retire(target: Target, tunnel: Tunnel): Boolean {
        if (tunnels[target] === tunnel) tunnels -= target
        tunnel.retired = true
        return tunnel.streams == 0
    }

    private suspend fun dial(target: Target): String {
        val reply = host.client.call("session.new_block", buildJsonObject {
            put("session_id", sessionId)
            put("flavor", DIAL)
            put("label", label)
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
        quietly {
            host.client.call("block.close", buildJsonObject { put("session_id", sessionId); put("block_id", block) })
        }
    }

    /** Closes the tunnel blocks in the session that [which] picks by their label and owner. */
    private suspend fun closeTunnels(which: (label: String, owner: String?) -> Boolean) {
        val reply = host.client.call("session.list_blocks", buildJsonObject { put("session_id", sessionId) })
        (reply["blocks"] as? JsonArray).orEmpty().forEach { b ->
            val block = b as? JsonObject ?: return@forEach
            if (block.str("flavor") == DIAL && which(block.str("label").orEmpty(), block.str("owner"))) {
                block.str("block_id")?.let { closeBlock(it) }
            }
        }
    }

    companion object {
        /** Opens a proxy for [sessionId], which holds its tunnels. It runs in [scope] until [close]. */
        suspend fun open(host: RexHost, sessionId: String, scope: CoroutineScope): HostProxy =
            withContext(Dispatchers.IO) { HostProxy(host, sessionId, scope) }

        private const val DIAL = "com.superlogical.tunnel.dial"

        /** The start of the label of every proxy's tunnel blocks. */
        private const val LABEL = "rax-browser"

        /** The labels of the proxies that are open in this process, such as a browser's and a download's at one time. */
        private val open: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /**
         * Whether the tunnel block with [label], which client [owner] owns, is one that a proxy left in the session,
         * so that a new proxy of client [me] closes it. A proxy in [open] closes its own. A tunnel is left with no
         * owner when Rax ended before its proxy closed it, or when the connection came back as a new client, and
         * with this client as its owner when the connection was down while its proxy closed.
         */
        internal fun isLeftTunnel(label: String, owner: String?, me: String?, open: Set<String>): Boolean =
            label.startsWith(LABEL) && label !in open && (owner == null || owner == me)

        /** Idle tunnels are closed past this many, so a long visit to many sites does not fill the session with blocks. */
        private const val MAX_TUNNELS = 48
        private const val MAX_CONNECTIONS = 64

        /** The most connections that wait to show the password at one time. */
        private const val MAX_UNPROVEN = 32

        /** How long a new connection has to send its first request head. */
        private const val HEAD_TIMEOUT_MS = 10_000L
        private const val READY_TIMEOUT_MS = 10_000L

        /** A little longer than Rex keeps a client whose connection dropped. */
        private const val CLOSE_WAIT_MS = 90_000L

        private fun randomToken(): String =
            ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }
}
