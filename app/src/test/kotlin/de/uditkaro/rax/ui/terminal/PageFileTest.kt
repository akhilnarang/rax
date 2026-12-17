package de.uditkaro.rax.ui.terminal

import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Credentials
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PageFileTest {
    // Stands in for the proxy on the phone, which gets every request whatever host it names.
    private val proxy = MockWebServer()

    @Before
    fun start() = proxy.start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)

    @After
    fun stop() = proxy.close()

    private fun client(cookies: (String) -> String? = { null }) = pageClient(proxy.port, "rax", "secret", cookies)

    @Test
    fun theProxyGetsItsPasswordOnlyOnceItAsks() {
        proxy.enqueue(
            MockResponse.Builder().code(407).addHeader("Proxy-Authenticate", "Basic realm=\"Rax 1\"").addHeader("Connection", "close").build(),
        )
        proxy.enqueue(MockResponse.Builder().body("the file").build())

        val body = client().newCall(Request.Builder().url("http://computer.test:8080/a.bin").build()).execute().use { it.body.string() }

        assertEquals("the file", body)
        assertNull(proxy.takeRequest().headers["Proxy-Authorization"])
        val second = proxy.takeRequest()
        assertEquals(Credentials.basic("rax", "secret"), second.headers["Proxy-Authorization"])
        assertEquals("computer.test:8080", second.headers["Host"])
    }

    @Test
    fun aProxyThatRefusesThePasswordIsNotAskedAgain() {
        repeat(2) { proxy.enqueue(MockResponse.Builder().code(407).addHeader("Proxy-Authenticate", "Basic realm=\"Rax 1\"").build()) }

        val code = client().newCall(Request.Builder().url("http://computer.test/a.bin").build()).execute().use { it.code }

        assertEquals(407, code)
        assertEquals(2, proxy.requestCount)
    }

    @Test
    fun aRequestCarriesThePagesCookiesForItsAddress() {
        proxy.enqueue(MockResponse.Builder().code(302).addHeader("Location", "http://other.test/b.bin").build())
        proxy.enqueue(MockResponse.Builder().body("b").build())
        val asked = mutableListOf<String>()

        client { url ->
            asked += url
            "sid=1; theme=dark".takeIf { "computer.test" in url }
        }.newCall(PageFile("http://computer.test/a.bin", "a.bin", "Agent/1", "http://computer.test/", { null }).request())
            .execute().use { it.body.string() }

        val first = proxy.takeRequest()
        assertEquals("sid=1; theme=dark", first.headers["Cookie"])
        assertEquals("Agent/1", first.headers["User-Agent"])
        assertEquals("http://computer.test/", first.headers["Referer"])
        // The address the first one redirects to gets its own cookies, which here are none.
        assertNull(proxy.takeRequest().headers["Cookie"])
        assertEquals(listOf("http://computer.test/a.bin", "http://other.test/b.bin"), asked)
    }

    @Test
    fun cookiesComeFromAHeaderPartByPart() {
        assertEquals(
            listOf("a" to "1", "b" to "x=y", "c" to ""),
            pageCookies("a=1; b=x=y;c=; ; novalue", "computer.test").map { it.name to it.value },
        )
        assertTrue(pageCookies(null, "computer.test").isEmpty())
        assertTrue(pageCookies("", "computer.test").isEmpty())
    }

    @Test
    fun aFileKeepsTheNameItsServerGives() {
        val guess = { _: String, type: String? -> "guessed for $type" }
        fun name(url: String, disposition: String?, type: String? = "text/plain") = pageFileName(url, disposition, type, guess)

        // The name stays as given, also when the type would suggest another extension.
        assertEquals("a.bin", name("http://c.test/download", """attachment; filename="a.bin""""))
        assertEquals("report 2026.csv", name("http://c.test/x", "attachment; filename=\"report 2026.csv\"; size=3"))
        assertEquals("plain.tar.gz", name("http://c.test/x", "attachment; filename=plain.tar.gz"))
        assertEquals("say \"hi\".txt", name("http://c.test/x", "attachment; filename=\"say \\\"hi\\\".txt\""))
        // The form with a character set wins over the plain one.
        assertEquals("€ rates+1.pdf", name("http://c.test/x", "attachment; filename=\"rates.pdf\"; filename*=UTF-8''%e2%82%ac%20rates+1.pdf"))
        assertEquals("naïve.txt", name("http://c.test/x", "attachment; filename*=ISO-8859-1'en'na%EFve.txt"))
        // A name cannot leave Downloads.
        assertEquals("passwd", name("http://c.test/x", """attachment; filename="../../etc/passwd""""))
        assertEquals("evil.sh", name("http://c.test/x", """attachment; filename="C:\\tmp\\evil.sh""""))

        // Without a name from the server, the address gives it when its last part has an extension.
        assertEquals("build 1.apk", name("http://c.test/out/build%201.apk?token=1", null))
        assertEquals("build.apk", name("http://c.test/out/build.apk", "attachment"))
        assertEquals("guessed for application/pdf", name("http://c.test/report", null, "application/pdf"))
        assertEquals("guessed for null", name("http://c.test/", "attachment; filename=\"..\"", null))
    }

    @Test
    fun cancellingTheCallerEndsACallThatWaitsForBytes() = runBlocking {
        // The answer's head arrives, and its body waits far longer than the test runs.
        proxy.enqueue(MockResponse.Builder().body("late").bodyDelay(1, TimeUnit.MINUTES).build())
        val reading = CompletableDeferred<Unit>()
        val call = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client().newCall(Request.Builder().url("http://computer.test/slow").build()).await { response ->
                reading.complete(Unit)
                response.body.string()
            }
        }
        reading.await()

        call.cancel()

        // The read ends with an error from the closed connection, and the caller gets the cancellation.
        val end = withTimeout(5000) { runCatching { call.await() }.exceptionOrNull() }
        assertTrue("ended with $end", end is CancellationException)
    }

    @Test
    fun anErrorWhileReadingReachesTheCaller() = runBlocking {
        proxy.enqueue(MockResponse.Builder().body("x").build())
        val failure = runCatching {
            client().newCall(Request.Builder().url("http://computer.test/a").build()).await<Unit> { throw IOException("no room") }
        }.exceptionOrNull()
        assertEquals("no room", failure?.message)
    }
}
