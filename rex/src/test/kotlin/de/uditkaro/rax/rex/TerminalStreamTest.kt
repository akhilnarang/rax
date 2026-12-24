package de.uditkaro.rax.rex

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalStreamTest {
    private val rex = FakeRex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val host = RexHost(rex.endpoint, rex.http, ClientIdentity("Rax test", "0", "jvm"), scope)

    init {
        rex.sessions += "session:1" to "work"
        rex.views["session:1"] = FakeRex.view(1, null to listOf("block:a"))
    }

    @After
    fun tearDown() {
        host.stop()
        scope.cancel()
        rex.close()
    }

    private fun waitUntil(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!check()) {
            if (System.nanoTime() > end) throw AssertionError(what)
            Thread.sleep(20)
        }
    }

    private fun collect(): CopyOnWriteArrayList<TerminalStream.Event> {
        val events = CopyOnWriteArrayList<TerminalStream.Event>()
        scope.launch {
            TerminalStream(host, "session:1", "block:a").events()
                .takeWhile { it !is TerminalStream.Event.Closed }
                .collect { events += it }
        }
        return events
    }

    @Test
    fun reconnectRequiredStartsANewStream() {
        val streams = AtomicInteger()
        rex.onData = { data ->
            data.welcome(nonce = 5)
            data.send("screen".toByteArray())
            if (streams.incrementAndGet() == 1) data.ws.close(1013, "data reconnect required")
        }
        host.start()
        val events = collect()
        val first = rex.nextData()
        val second = rex.nextData()
        assertEquals(0x01.toByte(), first.first.poll(10, TimeUnit.SECONDS)!![0])
        assertEquals("a new stream starts with HELLO", 0x01.toByte(), second.first.poll(10, TimeUnit.SECONDS)!![0])
        waitUntil("two streams") { events.count { it is TerminalStream.Event.Started } == 2 }
        assertEquals(2, rex.requests.count { it == "data.connect" })
    }

    @Test
    fun aStreamRexStillHoldsIsEndedBeforeANewOne() {
        val streams = AtomicInteger()
        rex.onData = { data ->
            when (streams.incrementAndGet()) {
                // Rex still holds the first stream, whose close did not reach it.
                2 -> data.reject(0x02)
                3 -> data.reject(0x03)
                else -> {
                    data.welcome(nonce = 5)
                    data.send("screen".toByteArray())
                }
            }
        }
        host.start()
        val firstEvents = CopyOnWriteArrayList<TerminalStream.Event>()
        val firstStream = scope.launch {
            TerminalStream(host, "session:1", "block:a").events().collect { firstEvents += it }
        }
        rex.nextData()
        waitUntil("first stream started") { firstEvents.any { it is TerminalStream.Event.Started } }
        runBlocking { firstStream.cancelAndJoin() }

        val events = collect()
        assertEquals(0x01.toByte(), rex.nextData().first.poll(10, TimeUnit.SECONDS)!![0])
        val resume = rex.nextData().first.poll(10, TimeUnit.SECONDS)!!
        assertEquals("the old stream is ended with a RESUME", 0x02.toByte(), resume[0])
        assertArrayEquals(ByteArray(16) { 7 }, resume.copyOfRange(1, 17))
        assertEquals(0L, ByteBuffer.wrap(resume, 17, 8).order(ByteOrder.LITTLE_ENDIAN).long)
        assertEquals(0x01.toByte(), rex.nextData().first.poll(10, TimeUnit.SECONDS)!![0])
        waitUntil("new stream started") { events.any { it is TerminalStream.Event.Started } }
    }

    @Test
    fun theFirstTicketIsAskedForOnceTheSessionIsAttached() {
        lateinit var attach: FakeRex.Request
        val attachAsked = CountDownLatch(1)
        rex.onRequest = { _, r ->
            if (r.method == "session.attach") {
                attach = r
                attachAsked.countDown()
                true
            } else {
                false
            }
        }
        rex.onData = { data ->
            data.welcome(nonce = 5)
            data.send("screen".toByteArray())
        }
        host.start()
        val control = rex.nextControl()
        val events = collect()
        assertTrue(attachAsked.await(10, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals(0, rex.requests.count { it == "data.connect" })
        control.answer(attach)
        waitUntil("stream started") { events.any { it is TerminalStream.Event.Started } }
        assertEquals(1, rex.requests.count { it == "data.connect" })
    }

    @Test
    fun ticketOfAnotherLengthIsTriedAgain() {
        var tickets = 0
        rex.onRequest = { control, r ->
            if (r.method == "data.connect" && tickets++ == 0) {
                control.reply(r, buildJsonObject { put("ticket", FakeRex.ticket(32)) })
                true
            } else {
                false
            }
        }
        rex.onData = { data ->
            data.welcome(nonce = 5)
            data.send("screen".toByteArray())
        }
        host.start()
        val events = collect()
        val hello = rex.nextData().first.poll(10, TimeUnit.SECONDS)!!
        assertEquals(17, hello.size)
        waitUntil("stream started") { events.any { it is TerminalStream.Event.Started } }
        assertEquals(2, rex.requests.count { it == "data.connect" })
    }

    @Test
    fun largePasteIsSplitToTheMessageLimit() {
        rex.maxMessageBytes = 65_536
        val writes = CopyOnWriteArrayList<String>()
        rex.onRequest = { control, r ->
            if (r.method == "$TERMINAL.write") {
                writes += (r.payload["args"]!!.jsonObject["data"] as JsonPrimitive).content
                control.reply(r, buildJsonObject { put("bytes_written", 1) })
                true
            } else {
                false
            }
        }
        host.start()
        runBlocking { withTimeout(10_000) { host.state.first { it.ready } } }
        val paste = buildString { repeat(30_000) { append("ab\t\"é\u0001🙂") } }
        PaneInput(host, "session:1", "block:a", scope).send(paste.toByteArray())
        waitUntil("whole paste") { writes.sumOf { it.length } == paste.length }
        assertTrue(writes.size > 1)
        assertEquals(paste, writes.joinToString(""))
        assertTrue(rex.requestBytes.max() <= rex.maxMessageBytes)
    }

    @Test
    fun writeWaitsForTheSessionList() {
        val order = CopyOnWriteArrayList<String>()
        lateinit var bootstrap: FakeRex.Request
        rex.onRequest = { _, r ->
            when (r.method) {
                "session.bootstrap" -> {
                    bootstrap = r
                    order += "bootstrap"
                    true
                }
                "$TERMINAL.write" -> {
                    order += "write"
                    false
                }
                else -> false
            }
        }
        host.start()
        val control = rex.nextControl()
        waitUntil("bootstrap asked") { "bootstrap" in order }
        PaneInput(host, "session:1", "block:a", scope).send("y\r".toByteArray())
        Thread.sleep(300)
        order += "answered"
        control.answer(bootstrap)
        waitUntil("write") { "write" in order }
        assertEquals(listOf("bootstrap", "answered", "write"), order)
    }

    @Test
    fun aWriteWithoutAnAnswerReplacesASilentConnectionInSeconds() {
        host.start()
        rex.nextControl()
        runBlocking { withTimeout(10_000) { host.state.first { it.canCall("session:1") } } }
        Thread.sleep(300)
        // The network goes away without a word: nothing more comes back on this connection.
        rex.onRequest = { _, _ -> true }
        val dropped = AtomicInteger()
        val typed = System.nanoTime()
        PaneInput(host, "session:1", "block:a", scope, onDropped = { dropped.incrementAndGet() }).send("x".toByteArray())
        rex.nextControl()
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - typed)
        // 2 s before the check and 5 s for its answer, where the client's own check waits for 25 s of quiet.
        assertTrue("replaced after $ms ms", ms in 6_500..15_000)
        // The write may have reached the pane, so it is not reported as dropped.
        Thread.sleep(300)
        assertEquals(0, dropped.get())
    }

    @Test
    fun aSlowWriteKeepsAConnectionThatAnswers() {
        val writes = AtomicInteger()
        rex.onRequest = { control, r ->
            if (r.method == "$TERMINAL.write") {
                writes.incrementAndGet()
                thread {
                    Thread.sleep(3_000)
                    control.reply(r, buildJsonObject { put("bytes_written", 1) })
                }
                true
            } else {
                false
            }
        }
        host.start()
        runBlocking { withTimeout(10_000) { host.state.first { it.ready } } }
        PaneInput(host, "session:1", "block:a", scope).send("x".toByteArray())
        waitUntil("write") { writes.get() == 1 }
        waitUntil("check") { "server.whoami" in rex.requests }
        Thread.sleep(3_500)
        assertEquals(1, rex.controlAttempts.get())
    }

    @Test
    fun aLargePasteThatTakesLongIsNotChecked() {
        val writes = AtomicInteger()
        // The paste is still on its way, so nothing is answered yet.
        rex.onRequest = { _, r -> (r.method == "$TERMINAL.write").also { if (it) writes.incrementAndGet() } }
        host.start()
        runBlocking { withTimeout(10_000) { host.state.first { it.ready } } }
        PaneInput(host, "session:1", "block:a", scope).send(ByteArray(50_000) { 'x'.code.toByte() })
        waitUntil("write") { writes.get() == 1 }
        Thread.sleep(3_000)
        assertEquals(0, rex.requests.count { it == "server.whoami" })
    }

    @Test
    fun aStreamThatRexAcceptsAndDropsWaitsLongerEachTime() {
        val opened = CopyOnWriteArrayList<Long>()
        rex.onData = { data ->
            opened += System.nanoTime()
            data.welcome(nonce = 5)
            data.send("screen".toByteArray())
            data.ws.close(1001, "going away")
        }
        host.start()
        collect()
        waitUntil("four streams") { opened.size >= 4 }
        // 300 ms, 600 ms, then 1.2 s, where a stream that stayed up would start over at 300 ms.
        assertTrue(opened[3] - opened[2] >= TimeUnit.MILLISECONDS.toNanos(1_000))
    }
}
