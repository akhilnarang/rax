package de.uditkaro.rax.rex

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.Semaphore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * To connect, it gets a ticket on the control connection, opens `/api/data` and does the
 * HELLO/WELCOME handshake. If the connection drops and Rex still has the stream, the stream
 * continues where it stopped. If Rex no longer has it, Rax opens a new stream, and that stream
 * starts with a new snapshot.
 */
class TerminalStream(
    private val host: RexHost,
    val sessionId: String,
    val blockId: String,
) {
    sealed interface Event {
        /** The snapshot is still arriving; [bytes] have come so far. */
        data class Loading(val bytes: Long) : Event
        /** A new stream began. Rebuild the emulator from [snapshot] (null: start blank). */
        class Started(val snapshot: ByteArray?) : Event
        /** Program output. [receivedAt] is when it arrived, on the [System.nanoTime] clock. */
        class Output(val bytes: ByteArray, val receivedAt: Long) : Event
        /**
         * The pane has this size from here on in its output, which [owner] gave it, a client's ID or null. It
         * comes after each snapshot and then at each change. [receivedAt] is as for [Output].
         */
        data class Resize(val columns: Int, val rows: Int, val owner: String?, val receivedAt: Long) : Event
        data class Exited(val code: Int) : Event
        /** The connection is down and being retried; what is on screen stays. */
        data object Interrupted : Event
        /** The stream continues after [Interrupted], with no output missed. */
        data object Resumed : Event
        /** The pane closed. Nothing more will come. */
        data object Closed : Event
    }

    private class Handshake(val token: ByteArray, val nonce: Long)

    fun events(): Flow<Event> = channelFlow {
        var resume: Handshake? = null
        var received = 0L
        var parser: StreamParser? = null
        var started = false
        var failures = 0
        var rejects = 0
        var welcomedAt = 0L

        while (isActive) {
            if (resume != null) host.client.state.first { it is RexClient.State.Connected } else host.state.first { it.canConnectData() }
            val hello: ByteArray = if (resume != null) {
                ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
                    .put(0x02).put(resume.token).putLong(received).array()
            } else {
                val ticket = runCatching {
                    host.client.call("data.connect", buildJsonObject {
                        put("session_id", sessionId)
                        put("block_id", blockId)
                        put("data_ref_id", "terminal")
                        put("subprotocol", SUBPROTOCOL)
                    }).str("ticket")
                }
                val error = ticket.exceptionOrNull()
                if (error is RexException && (error.code == "not_found" || error.code == "session_not_found")) {
                    host.dataTokens.remove(blockId)
                    send(Event.Closed)
                    return@channelFlow
                }
                val value = ticket.getOrNull()?.let { runCatching { Base64.getUrlDecoder().decode(it) }.getOrNull() }
                if (value == null || value.size != TICKET_BYTES) {
                    delay(backoff(failures++))
                    continue
                }
                byteArrayOf(0x01) + value
            }

            // OkHttp's reader thread waits while INBOX_BYTES are unread, so a terminal that falls far
            // behind slows the socket down and output does not pile up in memory. That thread also reads
            // the pongs that keep the socket open, so the budget is large enough for a slow restore.
            val inbox = Channel<Incoming>(Channel.UNLIMITED)
            val unread = Semaphore(INBOX_BYTES)
            val ws = host.httpClient.newWebSocket(
                dataRequest(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(hello.toByteString())
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val receivedAt = System.nanoTime()
                        unread.acquireUninterruptibly(budget(bytes.size))
                        inbox.trySend(Incoming.Bytes(bytes.toByteArray(), receivedAt))
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        inbox.trySend(Incoming.Closed(code))
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        inbox.trySend(Incoming.Closed(code))
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        inbox.trySend(Incoming.Closed(1006))
                    }
                },
            )
            try {
                val first = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { inbox.receive() }
                val welcome = (first as? Incoming.Bytes)?.bytes
                when {
                    welcome != null && welcome.size >= 32 && welcome[0] == 0x81.toByte() -> {
                        val b = ByteBuffer.wrap(welcome).order(ByteOrder.LITTLE_ENDIAN)
                        val token = welcome.copyOfRange(1, 17)
                        val nonce = b.getLong(24)
                        val resumed = resume != null && parser != null
                        if (!resumed) {
                            parser = StreamParser(nonce)
                            received = 0
                            started = false
                        }
                        resume = Handshake(token, nonce)
                        host.dataTokens[blockId] = token
                        welcomedAt = System.nanoTime()
                        rejects = 0
                        if (resumed) send(Event.Resumed)
                    }
                    welcome != null && welcome.size >= 2 && welcome[0] == 0x82.toByte() -> {
                        // If Rex rejects a resume, drop the token and open a new stream. If Rex rejects
                        // a new HELLO, try again. Rex keeps rejecting it until it closes this client's
                        // old stream. When the pane was just left and opened again, that takes Rex a
                        // moment, so those tries come quickly at first.
                        if (resume == null) {
                            val stillOpen = welcome[1] == REJECT_ALREADY_CONNECTED
                            val stale = if (stillOpen) host.dataTokens.remove(blockId) else null
                            if (stale != null) {
                                endStale(stale)
                                continue
                            }
                            if (++rejects == REJECTS_BEFORE_INTERRUPTED) send(Event.Interrupted)
                            delay(if (stillOpen && rejects <= QUICK_RETRIES) QUICK_RETRY_MS else backoff(failures++))
                        }
                        resume = null
                        parser = null
                        continue
                    }
                    else -> {
                        if (first is Incoming.Closed && first.code == BLOCK_CLOSED) {
                            host.dataTokens.remove(blockId)
                            send(Event.Closed)
                            return@channelFlow
                        }
                        send(Event.Interrupted)
                        delay(backoff(failures++))
                        continue
                    }
                }

                val p = parser
                var ended = false
                for (m in inbox) {
                    when (m) {
                        is Incoming.Bytes -> {
                            unread.release(budget(m.bytes.size))
                            received += m.bytes.size
                            val parts = p.feed(m.bytes)
                            if (!started && parts.isEmpty()) send(Event.Loading(received))
                            for (part in parts) {
                                if (part is StreamPart.Snapshot) started = true
                                send(
                                    when (part) {
                                        is StreamPart.Snapshot -> Event.Started(part.bytes)
                                        is StreamPart.Output -> Event.Output(part.bytes, m.receivedAt)
                                        is StreamPart.Resize -> Event.Resize(part.columns, part.rows, part.owner, m.receivedAt)
                                        is StreamPart.Exited -> Event.Exited(part.code)
                                    },
                                )
                            }
                        }
                        is Incoming.Closed -> {
                            ended = m.code == BLOCK_CLOSED || m.code == 1000
                            if (m.code == RECONNECT_REQUIRED) {
                                // Rex no longer has the stream, so a RESUME would only be refused.
                                resume = null
                                parser = null
                            }
                            break
                        }
                    }
                }
                if (ended) {
                    host.dataTokens.remove(blockId)
                    send(Event.Closed)
                    return@channelFlow
                }
                // Only a stream that stayed up counts as working. One that Rex accepts and then drops each
                // time waits longer each time, as a refused one does.
                if (System.nanoTime() - welcomedAt >= STABLE_NS) failures = 0
                send(Event.Interrupted)
                delay(backoff(failures++))
            } finally {
                // A close frame ends the stream on Rex, so the next HELLO for this pane is not refused
                // as a second connection. A socket that already failed has nothing to close.
                if (!ws.close(1000, null)) ws.cancel()
                // Frees the reader thread if it waits for room that nothing makes now.
                inbox.cancel()
                unread.release(INBOX_BYTES)
            }
        }
        awaitClose()
    }

    /**
     * Whether a `data.connect` for the pane can work on this connection: Rex refuses it until the
     * session is attached. A session Rex did not attach, or one that is gone, gets the call too,
     * so its answer says what happened to the pane.
     */
    private fun HostState.canConnectData(): Boolean =
        ready && link is RexClient.State.Connected && session(sessionId)?.attach != Attach.Pending

    private fun dataRequest() =
        Request.Builder().url(host.endpoint.dataUrl).header("Sec-WebSocket-Protocol", SUBPROTOCOL).build()

    /**
     * Ends this client's stream of the pane that Rex still holds open, as it does for a socket that dropped without
     * a close. A RESUME with the stream's token replaces that socket. It counts no bytes, fewer than Rex sent, so Rex
     * rejects it and ends the stream, and the next HELLO gets a new one.
     */
    private suspend fun endStale(token: ByteArray) {
        val answered = Channel<Unit>(Channel.CONFLATED)
        val resume = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN).put(0x02).put(token).putLong(0).array()
        val ws = host.httpClient.newWebSocket(
            dataRequest(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(resume.toByteString())
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    answered.trySend(Unit)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    answered.trySend(Unit)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    answered.trySend(Unit)
                }
            },
        )
        try {
            withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { answered.receive() }
        } finally {
            if (!ws.close(1000, null)) ws.cancel()
        }
    }

    private sealed interface Incoming {
        class Bytes(val bytes: ByteArray, val receivedAt: Long) : Incoming
        data class Closed(val code: Int) : Incoming
    }

    /** What a message of [size] bytes takes from the inbox's budget; a larger message takes all of it. */
    private fun budget(size: Int): Int = minOf(size, INBOX_BYTES)

    private fun backoff(failures: Int): Long = minOf(10_000L, 300L shl minOf(failures, 5))

    companion object {
        const val SUBPROTOCOL = "rex.data.terminal.v1"
        private const val BLOCK_CLOSED = 4000
        private const val RECONNECT_REQUIRED = 1013
        private const val TICKET_BYTES = 16
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val REJECTS_BEFORE_INTERRUPTED = 3
        private const val REJECT_ALREADY_CONNECTED: Byte = 0x02
        private const val QUICK_RETRIES = 20
        private const val QUICK_RETRY_MS = 250L
        /** How long a stream stays up before a drop starts the backoff from the beginning again. */
        private const val STABLE_NS = 10_000_000_000L
        /** Unread output a stream holds before it stops reading the socket. */
        private const val INBOX_BYTES = 16 * 1024 * 1024
    }
}

/**
 * Typing and sizing for one pane. Writes go in order, one in flight at a time, with whatever was
 * typed meanwhile joined into the next one. Sizes go one at a time too, and only the latest waiting
 * size is sent, so a burst of sizes while the keyboard slides in ends on the last one. The writes of
 * [before], the pane's input until now, go out before the writes of this one. [onDropped] runs when
 * typed input could not go out and is gone.
 */
class PaneInput(
    private val host: RexHost,
    private val sessionId: String,
    private val blockId: String,
    scope: CoroutineScope,
    before: PaneInput? = null,
    private val onDropped: () -> Unit = {},
) {
    private val queue = Channel<ByteArray>(Channel.UNLIMITED)
    private val sizes = Channel<Size>(Channel.CONFLATED)
    private val themes = Channel<PaneTheme>(Channel.CONFLATED)
    private val writes: Job
    private val settings: List<Job>

    private data class Size(val columns: Int, val rows: Int, val cellWidth: Int, val cellHeight: Int)

    init {
        writes = scope.launch {
            before?.writes?.join()
            val batch = ByteArrayOutputStream()
            for (first in queue) {
                batch.reset()
                batch.write(first)
                while (true) batch.write(queue.tryReceive().getOrNull() ?: break)
                val text = batch.toByteArray().decodeToString()
                // Keys typed while the connection is down wait a little for it to come back.
                val st = withTimeoutOrNull(15_000) { ready() }
                if (st == null) {
                    onDropped()
                    continue
                }
                val parts = writeParts(text, (st.link as RexClient.State.Connected).welcome.maxMessageBytes - REQUEST_MARGIN)
                for ((i, part) in parts.withIndex()) {
                    val sent = runCatching {
                        coroutineScope {
                            // A write that Rex leaves unanswered for long suggests a connection that died
                            // without a word. A check replaces it in seconds, where the client's own wait
                            // for quiet would take half a minute. A large paste can take longer than that to
                            // go out on a slow network, and a check would wait behind it.
                            val nudge = launch {
                                if (part.length > TYPED_CHARS) return@launch
                                delay(WRITE_CHECK_MS)
                                host.client.check()
                            }
                            try {
                                host.client.callBlock(sessionId, blockId, "write", buildJsonObject { put("data", part) })
                            } finally {
                                nudge.cancel()
                            }
                        }
                    }
                    // The rest of a paste without the part before it would be garbled. A write that went
                    // out and got no answer may have reached the pane, so it counts as dropped only when
                    // parts after it stay unsent.
                    val failure = sent.exceptionOrNull() ?: continue
                    if (failure is CancellationException) throw failure
                    if (!(failure is RexException && failure.mayHaveArrived) || i < parts.lastIndex) onDropped()
                    break
                }
            }
        }
        val sizing = scope.launch {
            for (size in sizes) {
                ready()
                quietly {
                    host.client.callBlock(sessionId, blockId, "resize", buildJsonObject {
                        put("columns", size.columns)
                        put("rows", size.rows)
                        put("cell_width_px", size.cellWidth)
                        put("cell_height_px", size.cellHeight)
                    })
                }
            }
        }
        val theming = scope.launch {
            for (theme in themes) {
                ready()
                quietly {
                    host.client.callBlock(sessionId, blockId, "set_theme", buildJsonObject {
                        put("foreground", theme.foreground)
                        put("background", theme.background)
                        put("cursor", theme.cursor)
                        putJsonArray("palette") { theme.palette.forEachIndexed { i, color -> add("$i=$color") } }
                        put("scheme", if (theme.dark) "dark" else "light")
                    })
                }
            }
        }
        settings = listOf(sizing, theming)
    }

    /** Waits for a connection that has attached the session, because Rex refuses calls that name it before that. */
    private suspend fun ready(): HostState = host.state.first { it.canCall(sessionId) }

    fun send(bytes: ByteArray) {
        // Rex takes input as text. Bytes that are not UTF-8, such as a mouse report in the X10 format past
        // column 95, would reach the program as other characters.
        if (bytes.isNotEmpty() && bytes.isUtf8()) queue.trySend(bytes)
    }

    /** Sizes the pane to the phone's grid; it applies when this client owns the pane. */
    fun resize(columns: Int, rows: Int, cellWidth: Int, cellHeight: Int) {
        sizes.trySend(Size(columns, rows, cellWidth, cellHeight))
    }

    /**
     * Gives the pane the phone's colours. Rex answers programs that ask for the terminal's colours,
     * or whether it is light or dark, with them while this client owns the pane.
     */
    fun setTheme(theme: PaneTheme) {
        themes.trySend(theme)
    }

    /** Takes no more input. What was typed still goes out; a size or colours not sent yet are dropped. */
    fun close() {
        queue.close()
        settings.forEach { it.cancel() }
    }
}

/** Room in a request for everything but the written text: the envelope, the method and the IDs. */
private const val REQUEST_MARGIN = 4096

/** How long a write waits for its answer before [PaneInput] checks the connection. */
private const val WRITE_CHECK_MS = 2_000L

/** The longest write that is small enough to go out at once on any network, as typing is. */
private const val TYPED_CHARS = 4096

/**
 * Splits [text] into parts whose JSON string form takes at most [maxBytes] bytes of UTF-8, so a
 * large paste fits Rex's message limit. Parts end on code point boundaries.
 */
private fun ByteArray.isUtf8(): Boolean = runCatching { decodeToString(throwOnInvalidSequence = true) }.isSuccess

private fun writeParts(text: String, maxBytes: Int): List<String> {
    val parts = ArrayList<String>(1)
    var start = 0
    var size = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val n = Character.charCount(cp)
        val bytes = jsonBytes(cp)
        if (size + bytes > maxBytes && i > start) {
            parts += text.substring(start, i)
            start = i
            size = 0
        }
        size += bytes
        i += n
    }
    if (start < text.length) parts += text.substring(start)
    return parts
}

/** How many bytes [cp] takes inside a JSON string: escaped controls and quotes, and UTF-8 for the rest. */
private fun jsonBytes(cp: Int): Int = when {
    cp == '"'.code || cp == '\\'.code -> 2
    cp == '\b'.code || cp == '\t'.code || cp == '\n'.code || cp == 0x0c || cp == '\r'.code -> 2
    cp < 0x20 -> 6
    cp < 0x80 -> 1
    cp < 0x800 -> 2
    cp < 0x10000 -> 3
    else -> 4
}

/** A pane's default colours as `#rrggbb`, with the 256-colour palette in index order. */
data class PaneTheme(
    val foreground: String,
    val background: String,
    val cursor: String,
    val palette: List<String>,
    val dark: Boolean,
)
