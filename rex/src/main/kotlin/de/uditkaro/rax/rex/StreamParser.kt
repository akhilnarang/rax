package de.uditkaro.rax.rex

import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What a terminal data stream carries, split into the parts the app acts on. */
sealed interface StreamPart {
    /**
     * The terminal's state when the stream began, as libghostty's GHOSTSNP snapshot in [parts], to be joined in order;
     * null if the stream had none, or had one Rax cannot read. Unless it is [complete], the parts reach the snapshot's
     * READY record, which comes once the screens are in, and the scrollback follows in [History] parts. Scrollback
     * can be as large as Rex keeps, a hundred megabytes and more, so the screen comes first and the rest is never
     * held in one piece.
     */
    class Snapshot(val parts: List<ByteArray>?, val complete: Boolean = true) : StreamPart {
        val size: Int get() = parts?.sumOf { it.size } ?: 0
    }
    /** More of a snapshot that was not [Snapshot.complete], in order. The [last] one ends with the snapshot. */
    class History(val bytes: ByteArray, val last: Boolean) : StreamPart
    /** Program output, to feed to the emulator in order. */
    class Output(val bytes: ByteArray) : StreamPart
    /** The terminal's size changed at this point in the stream. [owner] is the client whose size it is. */
    data class Resize(val columns: Int, val rows: Int, val owner: String?) : StreamPart
    data class Exited(val code: Int) : StreamPart
}

/**
 * Reads the data stream for one pane. The stream starts with a GHOSTSNP snapshot of the screen.
 * After the snapshot, the stream carries the program's output, and Rex mixes its own control
 * messages into it as `ESC _ rex1;<nonce>;<json> ESC \`. The parser removes these messages and
 * returns the rest as output. If a message has a different nonce, a program printed it, so it
 * stays in the output.
 */
class StreamParser(nonce: Long) {
    // The nonce is an unsigned 64-bit number on the wire and in the message text.
    private val prefix = "\u001b_rex1;${java.lang.Long.toUnsignedString(nonce)};".toByteArray()
    /** How far the search for [prefix] moves on after a window that ends in a given byte. */
    private val skip = IntArray(256) { prefix.size }.also { table ->
        for (k in 0 until prefix.size - 1) table[prefix[k].toInt() and 0xFF] = prefix.size - 1 - k
    }
    private enum class Phase {
        /** The snapshot up to READY, kept in [blocks]. */
        Head,
        /** The snapshot's records after READY, handed on as they come. */
        History,
        /** The rest of a snapshot Rax does not take, read only to find its end. */
        Skip,
        /** A snapshot whose records Rax cannot read, until Rex's first message. */
        SkipToMessage,
        Output,
    }
    private var phase = Phase.Head
    /**
     * The stream's bytes until READY, in blocks of [BLOCK] bytes, so taking in more never copies
     * what came before.
     */
    private val blocks = ArrayList<ByteArray?>()
    private var snapLength = 0
    /** Offset of the next snapshot record header not yet read. */
    private var cursor = HEADER
    /** False once the snapshot's version or records turn out to be ones Rax cannot read. */
    private var framingKnown = true
    /** The search for Rex's first message in the bytes so far goes on from this offset. */
    private var searched = 0

    /** Of the record that [Phase.History] and [Phase.Skip] are in: its header so far, and the payload still to come. */
    private val recordHeader = ByteArray(RECORD_HEADER)
    private var headerFill = 0
    private var payloadLeft = 0L
    private var lastRecord = false

    /**
     * A snapshot Rax does not take is handed on, as none, only where its end is, so the pane does not start without it
     * while the output still waits behind it.
     */
    private var snapshotOwed = false

    /** How many bytes of [prefix] the output so far ends with. Bytes of an earlier piece that match are not handed on yet. */
    private var matched = 0
    private var inBody = false
    private var sawEsc = false
    private val body = ByteArrayOutputStream()

    fun feed(bytes: ByteArray): List<StreamPart> {
        val parts = ArrayList<StreamPart>(2)
        if (phase == Phase.Head) {
            append(bytes)
            val end = findEnd() ?: return parts
            if (end.snapshot != null || end.next == Phase.Output) {
                parts += StreamPart.Snapshot(end.snapshot, complete = end.snapshot == null || end.next == Phase.Output)
            } else {
                snapshotOwed = true
            }
            phase = end.next
            var i = end.rest
            while (i < snapLength) {
                val at = i and (BLOCK - 1)
                val n = minOf(BLOCK - at, snapLength - i)
                take(blocks[i ushr BLOCK_SHIFT]!!, at, at + n, parts)
                i += n
            }
            blocks.clear()
            snapLength = 0
        } else {
            take(bytes, 0, bytes.size, parts)
        }
        return parts
    }

    /** Takes the stream's bytes in [bytes] from [from] up to [to] after the snapshot's head. */
    private fun take(bytes: ByteArray, from: Int, to: Int, parts: MutableList<StreamPart>) {
        var i = from
        if (phase == Phase.History || phase == Phase.Skip) {
            val history = phase == Phase.History
            val end = records(bytes, i, to)
            val stop = if (end < 0) to else end
            if (history && (stop > i || end >= 0)) parts += StreamPart.History(slice(bytes, i, stop), last = end >= 0)
            if (end < 0) return
            if (phase != Phase.SkipToMessage) phase = Phase.Output
            i = end
        }
        if (phase == Phase.SkipToMessage) {
            i = skipToMessage(bytes, i, to)
            if (i < 0) return
            phase = Phase.Output
        }
        if (snapshotOwed) {
            snapshotOwed = false
            parts += StreamPart.Snapshot(null)
        }
        scan(bytes, i, to, parts)
    }

    /**
     * Walks the snapshot's records in [bytes] from [from] up to [to]. Returns the offset after FINISH, or -1 when the
     * snapshot goes on. A record too large for any snapshot means Rax lost its place, and the walk turns into a search
     * for Rex's first message ([Phase.SkipToMessage]), whose offset it returns.
     */
    private fun records(bytes: ByteArray, from: Int, to: Int): Int {
        var i = from
        while (i < to) {
            if (headerFill < RECORD_HEADER) {
                val n = minOf(RECORD_HEADER - headerFill, to - i)
                bytes.copyInto(recordHeader, headerFill, i, i + n)
                headerFill += n
                i += n
                if (headerFill < RECORD_HEADER) break
                val tag = (recordHeader[0].toInt() and 0xFF) or ((recordHeader[1].toInt() and 0xFF) shl 8)
                payloadLeft = (0 until 4).fold(0L) { acc, k -> acc or ((recordHeader[2 + k].toLong() and 0xFF) shl (8 * k)) }
                lastRecord = tag == FINISH
                if (payloadLeft > MAX_SNAPSHOT) {
                    phase = Phase.SkipToMessage
                    return i
                }
            }
            val n = minOf(payloadLeft, (to - i).toLong()).toInt()
            i += n
            payloadLeft -= n
            if (payloadLeft == 0L) {
                headerFill = 0
                if (lastRecord) return i
            }
        }
        return -1
    }

    /** How many bytes of [prefix] the skipped bytes so far end with. */
    private var skipMatched = 0

    /**
     * Drops the bytes in [bytes] from [from] up to [to] until Rex's first message starts. Returns the offset after its
     * prefix, with the message's body to read next, or -1 when it has not come yet.
     */
    private fun skipToMessage(bytes: ByteArray, from: Int, to: Int): Int {
        var i = from
        while (i < to) {
            if (skipMatched == 0) {
                while (i < to && bytes[i] != ESC) i++
                if (i == to) break
            }
            val b = bytes[i++]
            // ESC starts the prefix and appears in it nowhere else, so a mismatch can only start over.
            skipMatched = when {
                b == prefix[skipMatched] -> skipMatched + 1
                b == ESC -> 1
                else -> 0
            }
            if (skipMatched == prefix.size) {
                skipMatched = 0
                inBody = true
                return i
            }
        }
        return -1
    }

    private fun append(bytes: ByteArray) {
        var from = 0
        while (from < bytes.size) {
            val at = snapLength and (BLOCK - 1)
            if (at == 0) blocks += ByteArray(BLOCK)
            val n = minOf(BLOCK - at, bytes.size - from)
            bytes.copyInto(blocks.last()!!, at, from, from + n)
            from += n
            snapLength += n
        }
    }

    private fun byteAt(i: Int): Byte = blocks[i ushr BLOCK_SHIFT]!![i and (BLOCK - 1)]

    private fun u16(at: Int) = (byteAt(at).toInt() and 0xFF) or ((byteAt(at + 1).toInt() and 0xFF) shl 8)

    private fun u32(at: Int): Long =
        (byteAt(at).toLong() and 0xFF) or ((byteAt(at + 1).toLong() and 0xFF) shl 8) or
            ((byteAt(at + 2).toLong() and 0xFF) shl 16) or ((byteAt(at + 3).toLong() and 0xFF) shl 24)

    /**
     * The bytes before [end], as the blocks they are in. A block that bytes after [end] are in goes as a copy of its
     * first part, and stays for the output; the others go as they are.
     */
    private fun firstBlocks(end: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>((end + BLOCK - 1) ushr BLOCK_SHIFT)
        var i = 0
        while (i < end) {
            val k = i ushr BLOCK_SHIFT
            val n = minOf(BLOCK, end - i)
            if (n == BLOCK) {
                out += blocks[k]!!
                blocks[k] = null
            } else {
                out += blocks[k]!!.copyOf(n)
            }
            i += n
        }
        return out
    }

    /**
     * Hands on the output in [bytes] from [from] up to [to] and the messages among it. Output goes on as the array
     * itself when it is all of it, and as a copy of each part between messages otherwise.
     */
    private fun scan(bytes: ByteArray, from: Int, to: Int, parts: MutableList<StreamPart>) {
        // The first byte of output in [bytes] not handed on yet.
        var run = from
        var i = from
        while (i < to) {
            if (inBody) {
                val b = bytes[i++]
                if (sawEsc) {
                    sawEsc = false
                    if (b == '\\'.code.toByte()) {
                        inBody = false
                        message(body.toByteArray())?.let(parts::add)
                        body.reset()
                        run = i
                        continue
                    }
                    body.write(ESC.toInt())
                    body.write(b.toInt())
                } else if (b == ESC) {
                    sawEsc = true
                } else {
                    body.write(b.toInt())
                }
                if (body.size() > MAX_MESSAGE) {
                    // Not a message Rex would send; hand it to the terminal as it came.
                    parts += StreamPart.Output(prefix + body.toByteArray())
                    body.reset()
                    inBody = false
                    run = i
                }
                continue
            }
            if (matched == 0) {
                while (i < to && bytes[i] != ESC) i++
                if (i == to) break
            }
            if (bytes[i] == prefix[matched]) {
                matched++
                i++
                if (matched == prefix.size) {
                    // A message starts. The output before it goes on first.
                    val start = i - prefix.size
                    if (start > run) parts += StreamPart.Output(slice(bytes, run, start))
                    matched = 0
                    inBody = true
                }
            } else {
                // The bytes matched so far were output after all. Those from an earlier piece go on now, and
                // those in this one go on with the rest of [run]. This byte is looked at again from the start.
                val start = i - matched
                if (start < from) parts += StreamPart.Output(prefix.copyOf(from - start))
                matched = 0
            }
        }
        if (!inBody) {
            // The start of a message that may go on in the next piece stays back.
            val end = maxOf(run, to - matched)
            if (end > run) parts += StreamPart.Output(slice(bytes, run, end))
        }
    }

    private fun slice(bytes: ByteArray, from: Int, to: Int): ByteArray =
        if (from == 0 && to == bytes.size) bytes else bytes.copyOfRange(from, to)

    /** The snapshot as far as Rax keeps it, where the bytes after it start, and how they are read. */
    private class End(val snapshot: List<ByteArray>?, val rest: Int, val next: Phase)

    /**
     * Finds where the snapshot's head ends: after its READY record, with the scrollback to come, or after FINISH. When
     * the version or the records are ones Rax cannot read, Rex's first message, which comes right after the snapshot,
     * marks its end, and the snapshot is dropped. So is a head larger than [MAX_SNAPSHOT], and the rest of the
     * snapshot is skipped. Returns null while the end has not arrived.
     */
    private fun findEnd(): End? {
        val head = minOf(snapLength, MAGIC.size)
        for (k in 0 until head) if (byteAt(k) != MAGIC[k]) return End(null, 0, Phase.Output)
        if (framingKnown) {
            when (val end = walk()) {
                BAD -> framingKnown = false
                TOO_LARGE -> return End(null, cursor, Phase.Skip)
                null -> {}
                else -> return if (lastRecord) {
                    End(firstBlocks(end), end, Phase.Output)
                } else {
                    End(firstBlocks(end), end, Phase.History)
                }
            }
        }
        val marker = findMarker()
        if (marker >= 0) return End(null, marker, Phase.Output)
        // A snapshot Rax cannot read is not kept: the search goes on through bytes that are not, from where it is now.
        if (!framingKnown) return End(null, searched, Phase.SkipToMessage)
        return null
    }

    /**
     * Reads records from [cursor], which are `tag u16, length u32, crc u32, payload`, little-endian, after an 8-byte
     * magic and a u16 version. Returns the offset after READY or, if FINISH comes first, after FINISH, and sets
     * [lastRecord] to which. Returns null if more bytes are needed, [BAD] for a version Rax cannot read, or
     * [TOO_LARGE] when the head would pass [MAX_SNAPSHOT], with [cursor] at the record that does.
     */
    private fun walk(): Int? {
        if (snapLength < HEADER) return null
        if (u16(MAGIC.size) != VERSION) return BAD
        while (true) {
            if (snapLength < cursor + RECORD_HEADER) return null
            val tag = u16(cursor)
            val next = cursor + RECORD_HEADER + u32(cursor + 2)
            if (next > MAX_SNAPSHOT) return TOO_LARGE
            if (snapLength < next) return null
            if (tag == READY || tag == FINISH) {
                lastRecord = tag == FINISH
                return next.toInt()
            }
            cursor = next.toInt()
        }
    }

    /**
     * The offset of Rex's first message in the bytes so far, or -1. A Horspool search: it reads the last byte of each window
     * and moves on by up to the length of [prefix], so it reads a small part of a long snapshot.
     */
    private fun findMarker(): Int {
        val n = prefix.size
        var i = searched
        while (i <= snapLength - n) {
            val last = byteAt(i + n - 1)
            if (last == prefix[n - 1] && (0 until n - 1).all { byteAt(i + it) == prefix[it] }) return i
            i += skip[last.toInt() and 0xFF]
        }
        searched = i
        return -1
    }

    private fun message(json: ByteArray): StreamPart? {
        val m = runCatching { RexJson.parseToJsonElement(json.decodeToString()).jsonObject }.getOrNull() ?: return null
        return when (m.str("type")) {
            "resize" -> StreamPart.Resize(
                columns = m.int("cols") ?: return null,
                rows = m.int("rows") ?: return null,
                owner = (m["owner"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull,
            )
            "child_exited" -> StreamPart.Exited(m.int("exit_code") ?: 0)
            else -> null
        }
    }

    private companion object {
        const val ESC: Byte = 0x1b
        const val MAX_MESSAGE = 64 * 1024
        val MAGIC = "GHOSTSNP".toByteArray()
        const val VERSION = 1
        const val HEADER = 10
        const val RECORD_HEADER = 10
        const val READY = 5
        const val FINISH = 6
        /** The largest head of a snapshot Rax keeps; the scrollback after it is never kept. */
        const val MAX_SNAPSHOT = 128 * 1024 * 1024
        const val BAD = -1
        const val TOO_LARGE = -2
        const val BLOCK_SHIFT = 16
        const val BLOCK = 1 shl BLOCK_SHIFT
    }
}
