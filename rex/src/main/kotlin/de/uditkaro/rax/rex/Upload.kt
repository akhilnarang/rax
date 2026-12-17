package de.uditkaro.rax.rex

import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A file to send to the computer. [size] is its exact length, and [open] reads it from the start. */
class UploadFile(val name: String, val size: Long, val open: () -> InputStream)

/**
 * Sends [files] to the computer that runs the pane. Once all have arrived, the pane gets their paths
 * as a paste, in order. [progress] gets the bytes sent so far, on another thread. Throws
 * [RexException] when Rex refuses or the transfer breaks, and then Rex types nothing and keeps
 * nothing. Cancelling ends the transfer the same way.
 */
suspend fun RexHost.upload(sessionId: String, blockId: String, files: List<UploadFile>, progress: (Long) -> Unit) {
    val batch = if (files.size > 1) UUID.randomUUID().toString() else null
    val streams = ArrayList<ByteStream>(files.size)
    try {
        var sent = 0L
        for ((i, file) in files.withIndex()) {
            streams.forEach { it.checkNotFailed() }
            val reply = client.callBlock(sessionId, blockId, "upload_begin", buildJsonObject {
                put("ref", "upload:${UUID.randomUUID()}")
                put("name", file.name)
                put("size", file.size)
                if (batch != null) {
                    put("batch", batch)
                    put("index", i)
                    put("count", files.size)
                }
            })
            val stream = ByteStream(this, ByteStream.ticket(reply, "upload_begin"))
            streams += stream
            stream.handshake()
            val before = sent
            stream.send(file) { progress(before + it) }
            sent += file.size
        }
        // Rex ends each stream with OK once its file has arrived, and the last one once it has typed the paths.
        streams.forEach { it.finished(END_TIMEOUT_MS) }
    } finally {
        // Closing a stream that Rex has not ended yet stops the whole batch.
        streams.forEach { it.close() }
    }
}

/** Sends [file] and the empty message that ends it. [progress] gets the bytes that have left the phone. */
private suspend fun ByteStream.send(file: UploadFile, progress: (Long) -> Unit) = withContext(Dispatchers.IO) {
    var read = 0L
    file.open().use { input ->
        val buffer = ByteArray(ByteStream.MAX_MESSAGE)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            read += n
            if (read > file.size) throw RexException("size_changed", 0, "${file.name} is larger than ${file.size} bytes")
            val before = read - n
            write(buffer, 0, n) { progress(before - queued) }
        }
    }
    if (read != file.size) throw RexException("size_changed", 0, "${file.name} has $read bytes, not ${file.size}")
    endOutput()
    flush { progress(read - queued) }
    progress(read)
}

/** How long Rex may take to type the paths after the last file. */
private const val END_TIMEOUT_MS = 30_000L
