package de.uditkaro.rax.rex

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs against a real Rex server when `RAX_REX_URL` is set, such as the isolated one from
 * `tools/rex-probe/isolated-server.sh start` at `http://127.0.0.1:7297`. Skipped otherwise.
 */
class LiveServerTest {
    private val address = System.getenv("RAX_REX_URL")

    /** Runs [test] with a host that is connected to the server. */
    private fun live(test: suspend (host: RexHost, scope: CoroutineScope) -> Unit) = runBlocking {
        assumeTrue("RAX_REX_URL not set", address != null)
        val endpoint = (RexEndpoint.parse(address!!, false) as RexEndpoint.Companion.Parsed.Ok).endpoint
        val http = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val host = RexHost(endpoint, http, ClientIdentity("Rax test", "0", "jvm"), scope)
        host.start()
        try {
            withTimeout(15_000) { host.state.first { it.ready } }
            test(host, scope)
        } finally {
            host.stop()
            scope.cancel()
        }
    }

    @Test
    fun createsASessionStreamsItAndTypesIntoIt() = live { host, scope ->
        val welcome = host.state.value.welcome!!
        assertEquals(RexClient.API_REVISION, welcome.apiRevision)

        val sessionId = host.createSession("rax-live-test").first
        val session = withTimeout(15_000) {
            host.state.first { s -> s.session(sessionId)?.view?.tabs?.firstOrNull()?.primaryBlockId != null }.session(sessionId)!!
        }
        val blockId = session.view!!.tabs.first().primaryBlockId!!
        val facts = withTimeout(15_000) { host.state.first { it.blocks[blockId]?.programName != null }.blocks[blockId]!! }
        assertNotNull(facts.programName)

        val stream = TerminalStream(host, sessionId, blockId)
        val input = PaneInput(host, sessionId, blockId, scope)
        val seen = StringBuilder()
        var started = false
        val reader = scope.launch {
            stream.events().takeWhile { it !is TerminalStream.Event.Closed }.collect { e ->
                when (e) {
                    is TerminalStream.Event.Started -> started = true
                    is TerminalStream.Event.Output -> synchronized(seen) { seen.append(e.bytes.decodeToString()) }
                    else -> {}
                }
            }
        }
        withTimeout(15_000) { while (!started) kotlinx.coroutines.delay(50) }
        input.send("echo rax-says-$((6*7))\n".toByteArray())
        withTimeout(15_000) { while (!synchronized(seen) { seen.contains("rax-says-42") }) kotlinx.coroutines.delay(50) }

        // Sent files arrive whole: the paths Rex types finish a wc command that counts their bytes.
        val big = UploadFile("big file.bin", 3L * 1024 * 1024) { java.io.ByteArrayInputStream(ByteArray(3 * 1024 * 1024) { it.toByte() }) }
        val small = UploadFile("small.txt", 6) { "hello\n".byteInputStream() }
        input.send("wc -c ".toByteArray())
        var sent = 0L
        host.upload(sessionId, blockId, listOf(big, small)) { sent = it }
        assertEquals(big.size + small.size, sent)
        input.send("\n".toByteArray())
        withTimeout(15_000) { while (!synchronized(seen) { seen.contains("3145728") && seen.contains("small.txt") }) kotlinx.coroutines.delay(50) }
        host.upload(sessionId, blockId, listOf(UploadFile("one.txt", 3) { "abc".byteInputStream() })) {}
        withTimeout(15_000) { while (!synchronized(seen) { seen.contains("one.txt") }) kotlinx.coroutines.delay(50) }

        host.endSession(sessionId)
        withTimeout(15_000) { host.state.first { it.session(sessionId) == null } }
        withTimeout(15_000) { reader.join() }
        assertTrue(started)
    }

    @Test
    fun movesASessionInTheOrderOfTheSessionList() = live { host, _ ->
        val first = host.createSession("rax-live-move-1").first
        val second = host.createSession("rax-live-move-2").first
        val ours = setOf(first, second)
        suspend fun waitForOrder(vararg ids: String) = withTimeout(15_000) {
            host.state.first { st -> st.sessions.map { it.info.id }.filter { it in ours } == ids.toList() }
        }
        // Rex moves a session only for a connection that has attached it.
        withTimeout(15_000) { host.state.first { st -> ours.all { st.session(it)?.attach == Attach.Done } } }
        waitForOrder(first, second)
        host.moveSession(second, before = first)
        waitForOrder(second, first)
        // Without a session to go before, it goes to the end.
        host.moveSession(second, before = null)
        waitForOrder(first, second)
        host.endSession(first)
        host.endSession(second)
    }

    /** A new session that this connection has attached, so Rex takes calls that name it. */
    private suspend fun attachedSession(host: RexHost, label: String): Pair<String, String> {
        val sessionId = host.createSession(label).first
        val state = withTimeout(15_000) {
            host.state.first { it.canCall(sessionId) && it.session(sessionId)?.view?.tabs?.firstOrNull()?.primaryBlockId != null }
        }
        return sessionId to state.session(sessionId)!!.view!!.tabs.first().primaryBlockId!!
    }

    @Test
    fun listsADirectoryAndReadsItsFiles() = live { host, _ ->
        val dir = java.nio.file.Files.createTempDirectory("rax-live-download").toFile()
        val big = ByteArray(3 * 1024 * 1024 + 17) { (it * 31).toByte() }
        java.io.File(dir, "big file.bin").writeBytes(big)
        java.io.File(dir, "empty").writeBytes(ByteArray(0))
        java.io.File(dir, "sub").mkdir()
        val (sessionId, blockId) = attachedSession(host, "rax-live-download")
        try {
            assertTrue(host.state.value.canDownload)
            val listed = host.listDir(sessionId, blockId, dir.absolutePath)
            assertTrue(listed.readable)
            assertEquals(
                setOf(RemoteEntry("big file.bin", true), RemoteEntry("empty", true), RemoteEntry("sub", false)),
                listed.entries.toSet(),
            )
            assertEquals(listed.path, remoteParent(remoteChild(listed.path, "sub")))
            assertTrue(host.listDir(sessionId, blockId, "").readable)
            assertEquals(false, host.listDir(sessionId, blockId, remoteChild(listed.path, "missing")).readable)

            val out = java.io.ByteArrayOutputStream()
            var file: RemoteFile? = null
            var read = 0L
            host.download(sessionId, blockId, remoteChild(listed.path, "big file.bin"), { file = it; out }) { read = it }
            assertEquals("big file.bin", file!!.name)
            assertEquals(big.size.toLong(), file.size)
            assertEquals(big.size.toLong(), read)
            assertTrue(big.contentEquals(out.toByteArray()))

            val empty = java.io.ByteArrayOutputStream()
            host.download(sessionId, blockId, remoteChild(listed.path, "empty"), { empty }) {}
            assertEquals(0, empty.size())

            val refused = runCatching { host.download(sessionId, blockId, remoteChild(listed.path, "sub"), { out }) {} }.exceptionOrNull()
            assertEquals("bad_request", (refused as RexException).code)
            val missing = runCatching { host.download(sessionId, blockId, remoteChild(listed.path, "missing"), { out }) {} }.exceptionOrNull()
            assertEquals("not_found", (missing as RexException).code)
        } finally {
            host.endSession(sessionId)
            dir.deleteRecursively()
        }
    }

    @Test
    fun aProxyReachesWhatTheComputerReaches() = live { host, scope ->
        val origin = mockwebserver3.MockWebServer()
        origin.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse =
                mockwebserver3.MockResponse.Builder()
                    .body("${request.method} ${request.target} ${request.body?.utf8().orEmpty()}")
                    .build()
        }
        origin.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        val (sessionId, _) = attachedSession(host, "rax-live-proxy")
        assertTrue(host.state.value.canTunnel)
        val proxy = HostProxy.open(host, sessionId, scope)
        suspend fun tunnelBlocks(): Int {
            val reply = host.client.call("session.list_blocks", kotlinx.serialization.json.buildJsonObject {
                put("session_id", kotlinx.serialization.json.JsonPrimitive(sessionId))
            })
            return (reply["blocks"] as kotlinx.serialization.json.JsonArray).count {
                (it as kotlinx.serialization.json.JsonObject).str("flavor") == "com.superlogical.tunnel.dial"
            }
        }
        try {
            val address = java.net.InetSocketAddress("127.0.0.1", proxy.port)
            // Like a browser, the client sends the password only after the proxy asked for it.
            var challenges = 0
            val browser = OkHttpClient.Builder()
                .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, address))
                .proxyAuthenticator { _, response ->
                    challenges++
                    assertTrue(response.header("Proxy-Authenticate")!!.contains(proxy.realm))
                    if (response.request.header("Proxy-Authorization") != null) return@proxyAuthenticator null
                    response.request.newBuilder().header("Proxy-Authorization", okhttp3.Credentials.basic(proxy.user, proxy.password)).build()
                }
                .build()
            fun get(url: String) = browser.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }

            assertEquals(200 to "GET /hello?x=1 ", get("http://127.0.0.1:${origin.port}/hello?x=1"))
            assertEquals(1, challenges)
            val seen = origin.takeRequest()
            assertEquals(null, seen.headers["Proxy-Authorization"])
            assertEquals(null, seen.headers["Connection"])
            // The next request to the same host and port goes on the same connection, as far as the computer.
            assertEquals(200 to "GET /second ", get("http://127.0.0.1:${origin.port}/second"))
            val second = origin.takeRequest()
            assertEquals(seen.connectionIndex, second.connectionIndex)
            assertEquals(1, second.exchangeIndex)
            // The computer looks the name up, and each host and port gets its own tunnel.
            assertEquals(200 to "GET /named ", get("http://localhost:${origin.port}/named"))
            assertEquals(2, tunnelBlocks())
            origin.takeRequest()

            // Bodies of a known length and in chunks end where the next request starts.
            val body = "x".repeat(200_000)
            val posted = browser.newCall(
                okhttp3.Request.Builder().url("http://127.0.0.1:${origin.port}/post")
                    .post(body.toByteArray().toRequestBody()).build(),
            ).execute().use { it.body.string() }
            assertEquals("POST /post $body", posted)
            val chunks = object : okhttp3.RequestBody() {
                override fun contentType(): okhttp3.MediaType? = null
                override fun contentLength() = -1L
                override fun writeTo(sink: okio.BufferedSink) {
                    repeat(4) { sink.writeUtf8(body.substring(0, 50_000)).flush() }
                }
            }
            val chunked = browser.newCall(
                okhttp3.Request.Builder().url("http://127.0.0.1:${origin.port}/chunked").post(chunks).build(),
            ).execute().use { it.body.string() }
            assertEquals("POST /chunked $body", chunked)
            assertEquals(200 to "GET /third ", get("http://127.0.0.1:${origin.port}/third"))
            val sameConnection = (0 until 3).map { origin.takeRequest() }
            assertEquals(listOf("chunked"), sameConnection[1].headers.values("Transfer-Encoding"))
            assertEquals(listOf(seen.connectionIndex), sameConnection.map { it.connectionIndex }.distinct())

            // On one connection, a request for another host and port gets no answer, and the browser sends it again on
            // a new connection. Later requests need not carry the password.
            java.net.Socket().use { socket ->
                socket.connect(address, 5_000)
                socket.soTimeout = 10_000
                val auth = okhttp3.Credentials.basic(proxy.user, proxy.password)
                val out = socket.getOutputStream()
                val input = java.io.BufferedInputStream(socket.getInputStream())
                fun answer(): String {
                    val head = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }.toList()
                    val length = head.first { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(':').trim().toInt()
                    return head.first() + " " + String(input.readNBytes(length), Charsets.ISO_8859_1)
                }
                out.write("GET http://127.0.0.1:${origin.port}/raw1 HTTP/1.1\r\nHost: 127.0.0.1\r\nProxy-Authorization: $auth\r\n\r\n".toByteArray())
                assertEquals("HTTP/1.1 200 OK GET /raw1 ", answer())
                out.write("GET http://127.0.0.1:${origin.port}/raw2 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                assertEquals("HTTP/1.1 200 OK GET /raw2 ", answer())
                out.write("GET http://localhost:${origin.port}/raw3 HTTP/1.1\r\nHost: localhost\r\nProxy-Authorization: $auth\r\n\r\n".toByteArray())
                assertEquals(-1, input.read())
            }
            assertEquals(listOf("/raw1", "/raw2"), (0 until 2).map { origin.takeRequest().target })

            // CONNECT carries any bytes, as it does for https.
            java.net.Socket().use { socket ->
                socket.connect(address, 5_000)
                socket.soTimeout = 10_000
                val auth = okhttp3.Credentials.basic(proxy.user, proxy.password)
                socket.getOutputStream().write("CONNECT 127.0.0.1:${origin.port} HTTP/1.1\r\nProxy-Authorization: $auth\r\n\r\n".toByteArray())
                val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                assertEquals("HTTP/1.1 200 Connection established", input.readLine())
                assertEquals("", input.readLine())
                socket.getOutputStream().write("GET /tunnelled HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                val answer = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                assertEquals("HTTP/1.1 200 OK", answer.first())
                val length = answer.first { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(':').trim().toInt()
                assertEquals("GET /tunnelled ", String(CharArray(length).also { input.read(it) }))
            }

            // Without the password, a request gets no further than the proxy.
            val stranger = OkHttpClient.Builder().proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, address)).build()
            val before = origin.requestCount
            stranger.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:${origin.port}/stranger").build()).execute().use {
                assertEquals(407, it.code)
            }
            assertEquals(before, origin.requestCount)

            // A port that nothing listens on fails, and does not wait.
            val closed = java.net.ServerSocket(0).use { it.localPort }
            assertTrue(runCatching { get("http://127.0.0.1:$closed/") }.exceptionOrNull() is java.io.IOException)

            // A connection that comes back as a new client owns no tunnel, so the proxy makes a new one
            // and closes those it had.
            val oldClient = host.state.value.clientId
            host.stop()
            host.start()
            withTimeout(15_000) { host.state.first { it.clientId != null && it.clientId != oldClient && it.canCall(sessionId) } }
            // As a browser does for a connection that ended.
            browser.connectionPool.evictAll()
            assertEquals(200 to "GET /again ", get("http://127.0.0.1:${origin.port}/again"))
            withTimeout(10_000) { while (tunnelBlocks() != 1) kotlinx.coroutines.delay(100) }
        } finally {
            proxy.close()
            val left = runCatching { tunnelBlocks() }
            origin.close()
            host.endSession(sessionId)
            assertEquals(0, left.getOrThrow())
        }
    }

    /** One line of an HTTP head, without its CRLF. */
    private fun readLine(input: java.io.InputStream): String {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            check(c >= 0) { "the connection ended in a head" }
            if (c == '\n'.code) return line.toString().removeSuffix("\r")
            line.append(c.toChar())
        }
    }
}
