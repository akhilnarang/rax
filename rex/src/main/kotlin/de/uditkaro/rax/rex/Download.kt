package de.uditkaro.rax.rex

import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** An entry of a directory on the computer. A link counts as what it leads to. */
data class RemoteEntry(val name: String, val isFile: Boolean)

/**
 * A directory on the computer, as [RexHost.listDir] read it. [path] is absolute, and [home] is the home directory
 * of the pane's program, or empty. [readable] is false for a directory that is missing or that Rex may not read.
 * [truncated] says that it holds more entries than Rex lists in one reply.
 */
data class RemoteDir(val path: String, val home: String, val readable: Boolean, val entries: List<RemoteEntry>, val truncated: Boolean)

/** A file on the computer that is about to arrive. [size] is for showing progress: the file can change while Rex reads it. */
class RemoteFile(val name: String, val size: Long)

/**
 * Lists the directory [path] on the computer that runs the pane, in the order its filesystem gives. An empty
 * [path] is the directory of the pane's foreground program.
 */
suspend fun RexHost.listDir(sessionId: String, blockId: String, path: String): RemoteDir {
    val reply = client.callBlock(sessionId, blockId, "list_dir", buildJsonObject {
        put("path", path)
        put("files", true)
    })
    return RemoteDir(
        path = reply.str("path").orEmpty(),
        home = reply.str("home").orEmpty(),
        readable = reply.str("status") == "ok",
        entries = (reply["entries"] as? JsonArray).orEmpty().mapNotNull { e ->
            val entry = e as? JsonObject ?: return@mapNotNull null
            RemoteEntry(entry.str("name") ?: return@mapNotNull null, (entry["file"] as? JsonPrimitive)?.booleanOrNull == true)
        },
        truncated = (reply["truncated"] as? JsonPrimitive)?.booleanOrNull == true,
    )
}

/**
 * Reads the file at [path] on the computer that runs the pane into the stream [open] returns, and closes that
 * stream. Rex takes an absolute path, or one below `~`. [progress] gets the bytes read so far. Throws
 * [RexException] when Rex refuses or the transfer breaks, and then the stream holds a part of the file at most.
 */
suspend fun RexHost.download(
    sessionId: String,
    blockId: String,
    path: String,
    open: (RemoteFile) -> OutputStream,
    progress: (Long) -> Unit,
) {
    val reply = client.callBlock(sessionId, blockId, "download_begin", buildJsonObject {
        put("ref", "download:${UUID.randomUUID()}")
        put("path", path)
    })
    val file = RemoteFile(
        name = reply.str("name") ?: path.substringAfterLast('/'),
        size = (reply["size"] as? JsonPrimitive)?.longOrNull ?: 0,
    )
    val stream = ByteStream(this, ByteStream.ticket(reply, "download_begin"))
    try {
        stream.handshake()
        withContext(Dispatchers.IO) {
            open(file).use { out ->
                var read = 0L
                while (true) {
                    val bytes = stream.read() ?: break
                    bytes.write(out)
                    read += bytes.size
                    progress(read)
                }
            }
        }
        // Rex ends its bytes and then the stream with OK. Any other end means a part of the file is missing.
        stream.finished(END_TIMEOUT_MS)
    } finally {
        stream.close()
    }
}

/** A directory's path with [name] added, with the separator the computer uses. */
fun remoteChild(dir: String, name: String): String {
    val separator = separatorOf(dir)
    return if (dir.endsWith(separator)) dir + name else dir + separator + name
}

/** The directory that holds [dir], or null for the top of a filesystem. */
fun remoteParent(dir: String): String? {
    val separator = separatorOf(dir)
    val trimmed = dir.trimEnd(separator)
    val cut = trimmed.lastIndexOf(separator)
    return when {
        // "/" on Unix, and a drive such as "C:\" on Windows.
        trimmed.isEmpty() || cut < 0 -> null
        cut == 0 -> separator.toString()
        // The top of a Windows drive keeps its separator: "C:\Users" is in "C:\".
        separator == '\\' && trimmed.indexOf(separator) == cut -> trimmed.substring(0, cut + 1)
        else -> trimmed.substring(0, cut)
    }
}

/** Rex gives a Windows computer's paths with backslashes, and every other computer's from `/`. */
private fun separatorOf(path: String): Char = if (!path.startsWith('/') && '\\' in path) '\\' else '/'

private const val END_TIMEOUT_MS = 10_000L
