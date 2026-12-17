package de.uditkaro.rax.rex

import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What a terminal data stream carries, split into the parts the app acts on. */
sealed interface StreamPart {
    /** The terminal's state when the stream began, as libghostty's GHOSTSNP snapshot; null if the stream had none. */
    class Snapshot(val bytes: ByteArray?) : StreamPart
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
    private var readingSnapshot = true
    /**
     * The stream's bytes until the snapshot ends, in blocks of [BLOCK] bytes, so taking in more
     * never copies what came before. A snapshot can be as large as Rex's scrollback.
     */
    private val blocks = ArrayList<ByteArray?>()
    private var snapLength = 0
    /** Offset of the next snapshot record header not yet read. */
    private var cursor = HEADER
    /** False once the snapshot's version or records turn out to be ones Rax cannot read. */
    private var framingKnown = true
    /** The search for Rex's first message in the bytes so far goes on from this offset. */
    private var searched = 0

    /** How many bytes of [prefix] the output so far ends with. Bytes of an earlier piece that match are not handed on yet. */
    private var matched = 0
    private var inBody = false
    private var sawEsc = false
    private val body = ByteArrayOutputStream()

    fun feed(bytes: ByteArray): List<StreamPart> {
        val parts = ArrayList<StreamPart>(2)
        if (readingSnapshot) {
            append(bytes)
            val end = findEnd() ?: return parts
            readingSnapshot = false
            parts += StreamPart.Snapshot(end.snapshot)
            var i = end.output
            while (i < snapLength) {
                val at = i and (BLOCK - 1)
                val n = minOf(BLOCK - at, snapLength - i)
                scan(blocks[i ushr BLOCK_SHIFT]!!, at, at + n, parts)
                i += n
            }
            blocks.clear()
            snapLength = 0
        } else {
            scan(bytes, 0, bytes.size, parts)
        }
        return parts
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
     * The bytes before [end], as one array. Each block is let go once it is copied, unless bytes after [end] are
     * in it, so a large snapshot is not held twice.
     */
    private fun firstBytes(end: Int): ByteArray {
        val out = ByteArray(end)
        var i = 0
        while (i < end) {
            val k = i ushr BLOCK_SHIFT
            val n = minOf(BLOCK, end - i)
            blocks[k]!!.copyInto(out, i, 0, n)
            if (n == BLOCK) blocks[k] = null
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

    private class End(val snapshot: ByteArray?, val output: Int)

    /**
     * Finds where the snapshot ends: after its FINISH record, or at Rex's first message, which comes
     * right after the snapshot. Rex's message marks the end when the version or the records are
     * ones Rax cannot read, or when it arrives before the records end. A snapshot found that way is
     * dropped, and so is one larger than [MAX_SNAPSHOT]. Returns null while the end has not arrived.
     */
    private fun findEnd(): End? {
        val head = minOf(snapLength, MAGIC.size)
        for (k in 0 until head) if (byteAt(k) != MAGIC[k]) return End(null, 0)
        if (framingKnown) {
            val finish = walk()
            if (finish == BAD) framingKnown = false else if (finish != null) return End(firstBytes(finish), finish)
        }
        val marker = findMarker()
        if (marker >= 0) return End(null, marker)
        if (snapLength > MAX_SNAPSHOT) return End(null, snapLength)
        return null
    }

    /**
     * Reads records from [cursor], which are `tag u16, length u32, crc u32, payload`, little-endian,
     * after an 8-byte magic and a u16 version. The record tagged 6 is the last. Returns the offset
     * after it, null if more bytes are needed, or [BAD].
     */
    private fun walk(): Int? {
        if (snapLength < HEADER) return null
        if (u16(MAGIC.size) != VERSION) return BAD
        while (true) {
            if (snapLength < cursor + RECORD_HEADER) return null
            val tag = u16(cursor)
            val next = cursor + RECORD_HEADER + u32(cursor + 2)
            if (next > MAX_SNAPSHOT) return BAD
            if (snapLength < next) return null
            if (tag == FINISH) return next.toInt()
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
        const val FINISH = 6
        const val MAX_SNAPSHOT = 128 * 1024 * 1024
        const val BAD = -1
        const val BLOCK_SHIFT = 16
        const val BLOCK = 1 shl BLOCK_SHIFT
    }
}
