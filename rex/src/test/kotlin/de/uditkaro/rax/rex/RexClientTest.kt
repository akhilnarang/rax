package de.uditkaro.rax.rex

import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RexClientTest {
    private val rex = FakeRex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = RexClient(rex.endpoint, rex.http, ClientIdentity("Rax test", "0", "jvm"), scope)

    @After
    fun tearDown() {
        client.stop()
        scope.cancel()
        rex.close()
    }

    @Test
    fun startAndSuspendFromManyThreadsLeaveOneConnection() {
        val go = CountDownLatch(1)
        val workers = (0 until 4).map { n ->
            thread {
                go.await()
                repeat(100) { if ((it + n) % 2 == 0) client.start() else client.suspendConnection() }
            }
        }
        go.countDown()
        workers.forEach { it.join() }
        client.start()
        runBlocking { withTimeout(10_000) { client.state.first { it is RexClient.State.Connected } } }

        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (rex.openControls.get() != 1 && System.nanoTime() < end) Thread.sleep(50)
        Thread.sleep(500)
        assertEquals(1, rex.openControls.get())
        assertTrue(client.state.value is RexClient.State.Connected)
    }

    @Test
    fun suspendedClientStaysStopped() {
        client.start()
        runBlocking { withTimeout(10_000) { client.state.first { it is RexClient.State.Connected } } }
        client.suspendConnection()
        Thread.sleep(1_000)
        assertEquals(RexClient.State.Stopped, client.state.value)
        val result = runCatching { runBlocking { client.call("server.version") } }
        assertEquals("not_connected", (result.exceptionOrNull() as RexException).code)
    }

    @Test
    fun resumeSendsTheLastToken() {
        client.start()
        val first = rex.nextControl()
        runBlocking { withTimeout(10_000) { client.state.first { it is RexClient.State.Connected } } }
        client.suspendConnection()
        client.start()
        val hello = rex.nextControl().hello.poll(10, TimeUnit.SECONDS)!!
        assertEquals(first.token, (hello["reconnect_token"] as JsonPrimitive).content)
    }

    private fun connected() = runBlocking { withTimeout(10_000) { client.state.first { it is RexClient.State.Connected } } }

    @Test
    fun checkKeepsAConnectionThatAnswers() {
        client.start()
        rex.nextControl()
        connected()
        runBlocking { client.check() }
        Thread.sleep(500)
        assertEquals(1, rex.controlAttempts.get())
        assertTrue(client.state.value is RexClient.State.Connected)
    }

    @Test
    fun checkDropsASilentConnectionAndResumesAtOnce() {
        client.start()
        val first = rex.nextControl()
        connected()
        rex.onRequest = { _, r -> r.method == "server.whoami" }
        runBlocking { client.check() }
        val dropped = System.nanoTime()
        val hello = rex.nextControl().hello.poll(10, TimeUnit.SECONDS)!!
        assertEquals(first.token, (hello["reconnect_token"] as JsonPrimitive).content)
        connected()
        // Without the wait of half a second or more that follows other drops.
        assertTrue(System.nanoTime() - dropped < TimeUnit.MILLISECONDS.toNanos(450))
    }

    @Test
    fun checksAtTheSameTimeSendOneCall() {
        client.start()
        rex.nextControl()
        connected()
        val whoami = AtomicInteger()
        rex.onRequest = { control, r ->
            if (r.method == "server.whoami") {
                whoami.incrementAndGet()
                thread {
                    Thread.sleep(300)
                    control.reply(r, buildJsonObject {})
                }
                true
            } else {
                false
            }
        }
        repeat(3) { client.retryNow() }
        runBlocking { (0 until 3).map { launch(Dispatchers.IO) { client.check() } }.joinAll() }
        assertEquals(1, whoami.get())
    }

    @Test
    fun quietConnectionIsCheckedAtTheCadence() {
        client.cadence = Cadence(checkMs = 200, maxRetryMs = 30_000)
        val whoami = AtomicInteger()
        rex.onRequest = { _, r ->
            if (r.method == "server.whoami") whoami.incrementAndGet()
            false
        }
        client.start()
        connected()
        Thread.sleep(1_000)
        assertTrue(whoami.get() in 3..6)
        client.cadence = Cadence.Background
        val before = whoami.get()
        Thread.sleep(500)
        assertTrue(whoami.get() <= before + 1)
    }

    @Test
    fun problemOnlyTheUserCanResolveWaitsForTheUser() {
        rex.refuseControl = 403
        client.start()
        runBlocking { withTimeout(10_000) { client.state.first { it is RexClient.State.Down && it.retryInMs == null } } }
        assertEquals(1, rex.controlAttempts.get())

        // The app opening, a network change, and the app starting the client again after a suspend.
        client.retryNow()
        client.start()
        client.suspendConnection()
        client.start()
        Thread.sleep(500)
        assertEquals(1, rex.controlAttempts.get())
        assertTrue((client.state.value as? RexClient.State.Down)?.retryInMs == null)

        rex.refuseControl = null
        client.start(byUser = true)
        connected()
        assertEquals(2, rex.controlAttempts.get())
    }

    @Test
    fun retryNowCountsFailedAttemptsFromTheStart() {
        val port = ServerSocket(0).use { it.localPort }
        val nobody = (RexEndpoint.parse("127.0.0.1:$port", false) as RexEndpoint.Companion.Parsed.Ok).endpoint
        val offline = RexClient(nobody, rex.http, ClientIdentity("Rax test", "0", "jvm"), scope)
        try {
            offline.start()
            runBlocking { withTimeout(10_000) { offline.state.first { it is RexClient.State.Down && it.attempt >= 2 } } }
            offline.retryNow()
            runBlocking { withTimeout(5_000) { offline.state.first { it is RexClient.State.Down && it.attempt == 0 } } }
        } finally {
            offline.stop()
        }
    }

    @Test
    fun aCallThatWentOutAndOneThatDidNotFailApart() {
        client.start()
        val control = rex.nextControl()
        connected()
        rex.onRequest = { _, r -> r.method == "server.version" }
        val sent = scope.async { runCatching { client.call("server.version") }.exceptionOrNull() as RexException }
        waitUntilAsked("server.version")
        control.drop()
        val lost = runBlocking { withTimeout(10_000) { sent.await() } }
        assertEquals("connection_lost", lost.code)
        assertTrue(lost.replyLost && lost.mayHaveArrived)

        client.stop()
        val unsent = runCatching { runBlocking { client.call("server.version") } }.exceptionOrNull() as RexException
        assertEquals("not_connected", unsent.code)
        assertTrue(unsent.replyLost && !unsent.mayHaveArrived)
    }

    private fun waitUntilAsked(method: String) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (method !in rex.requests) {
            check(System.nanoTime() < end) { "$method was not asked" }
            Thread.sleep(20)
        }
    }
}
