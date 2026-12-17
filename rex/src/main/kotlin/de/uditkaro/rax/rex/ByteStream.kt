package de.uditkaro.rax.rex

import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * One `rex.data.bytes.v1` data connection, opened with [ticket]. Each side sends bytes in messages of at most
 * [MAX_MESSAGE], ends its bytes with an empty message, and Rex ends the stream with a close code: 1000 when the
 * transfer went well.
 */
internal class ByteStream(host: RexHost, ticket: ByteArray) {
    private val welcomed = CompletableDeferred<Boolean>()
    private val ended = CompletableDeferred<Int>()

    /** What Rex sent and nobody has read yet. The socket's reader waits while it is full. */
    private val incoming = Channel<ByteString>(UNREAD_MESSAGES)

    private val ws: WebSocket = host.httpClient.newWebSocket(
        Request.Builder().url(host.endpoint.dataUrl).header("Sec-WebSocket-Protocol", SUBPROTOCOL).build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send((byteArrayOf(HELLO) + ticket).toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!welcomed.isCompleted) {
                    welcomed.complete(bytes.size > 0 && bytes[0] == WELCOME)
                } else {
                    incoming.trySendBlocking(bytes)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(NORMAL, null)
                end(code)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = end(code)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = end(ABNORMAL)
        },
    )

    private fun end(code: Int) {
        ended.complete(code)
        welcomed.complete(false)
        incoming.close()
    }

    /** Waits for Rex to accept the ticket, and throws if it does not. */
    suspend fun handshake() {
        if (withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { welcomed.await() } != true) {
            throw RexException("stream_rejected", 0, "data connection refused")
        }
    }

    /** The bytes that wait to leave the phone. */
    val queued: Long get() = ws.queueSize()

    /**
     * Sends [length] bytes of [bytes] from [offset], which must fit one message. OkHttp holds unsent messages in
     * memory, and closes the socket when they pass 16 MiB, so this waits while more than [MAX_QUEUED] wait.
     * [waiting] runs each time it looks. Throws once the stream has ended.
     */
    suspend fun write(bytes: ByteArray, offset: Int, length: Int, waiting: () -> Unit = {}) {
        while (ws.queueSize() > MAX_QUEUED) {
            checkOpen()
            waiting()
            delay(QUEUE_POLL_MS)
        }
        if (!ws.send(bytes.toByteString(offset, length))) throw failure(null)
    }

    /** Tells Rex that no more bytes follow. */
    fun endOutput() {
        if (!ws.send(ByteString.EMPTY)) throw failure(null)
    }

    /** Waits until every byte has left the phone. [waiting] runs each time it looks. */
    suspend fun flush(waiting: () -> Unit = {}) {
        while (ws.queueSize() > 0) {
            checkOpen()
            waiting()
            delay(QUEUE_POLL_MS)
        }
    }

    /** The next bytes from Rex, or null once Rex has ended its bytes or the stream. */
    suspend fun read(): ByteString? = incoming.receiveCatching().getOrNull()?.takeIf { it.size > 0 }

    /** The code the stream ended with, or null while it is open. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val closeCode: Int? get() = if (ended.isCompleted) ended.getCompleted() else null

    private fun checkOpen() {
        closeCode?.let { throw failure(it) }
    }

    /** Throws if Rex ended the stream with anything but OK. */
    fun checkNotFailed() {
        closeCode?.let { if (it != NORMAL) throw failure(it) }
    }

    /** Waits up to [timeoutMs] for Rex to end the stream, and throws unless it ended it with OK. */
    suspend fun finished(timeoutMs: Long) {
        val code = withTimeoutOrNull(timeoutMs) { ended.await() }
        if (code != NORMAL) throw failure(code)
    }

    /** Waits for the stream to end, and returns its close code. */
    suspend fun awaitEnd(): Int = ended.await()

    private val closed = AtomicBoolean()

    /** Ends the stream. Before Rex has ended it, this stops the transfer. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        incoming.cancel()
        if (!ws.close(NORMAL, null)) ws.cancel()
    }

    private fun failure(code: Int?) = RexException("stream_failed", code ?: 0, "data stream ended with close code $code")

    companion object {
        const val SUBPROTOCOL = "rex.data.bytes.v1"
        const val NORMAL = 1000
        const val ABNORMAL = 1006

        /** Rex closes a tunnel's stream with this code for a client that does not own the tunnel. */
        const val NOT_OWNER = 4006

        /** Rex closes a stream whose message is larger. */
        const val MAX_MESSAGE = 64 * 1024

        private const val HELLO: Byte = 0x01
        private const val WELCOME = 0x81.toByte()
        private const val MAX_QUEUED = 1024 * 1024L
        private const val QUEUE_POLL_MS = 10L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val UNREAD_MESSAGES = 32

        /** The ticket in the reply of a call that opens a stream, such as `upload_begin` and `data.connect`. */
        fun ticket(reply: JsonObject, method: String): ByteArray =
            reply.str("ticket")?.let { runCatching { Base64.getUrlDecoder().decode(it) }.getOrNull() }
                ?: throw RexException("bad_reply", 0, "$method returned no ticket")
    }
}
