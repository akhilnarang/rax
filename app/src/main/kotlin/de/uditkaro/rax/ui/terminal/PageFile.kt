package de.uditkaro.rax.ui.terminal

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * A file that a page in the browser offers: its address, the [name] to save it under, and what the page's own
 * request for it carries. [cookies] gives the `Cookie` header the page sends to an address, on any thread.
 */
class PageFile(
    val url: String,
    val name: String,
    val userAgent: String?,
    val referer: String?,
    val cookies: (url: String) -> String?,
) {
    internal fun request(): Request = Request.Builder().url(url).apply {
        userAgent?.let { header("User-Agent", it) }
        referer?.let { header("Referer", it) }
    }.build()
}

/**
 * The name to save a page's file under: the one its `Content-Disposition` header gives, else the last part of its
 * address when that has an extension, else [guess], which makes a name from the address and the type.
 */
internal fun pageFileName(url: String, contentDisposition: String?, mimeType: String?, guess: (url: String, mimeType: String?) -> String): String =
    dispositionName(contentDisposition)
        ?: url.toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.let(::fileName)?.takeIf { '.' in it.trim('.') }
        ?: guess(url, mimeType)

/** The file name in a `Content-Disposition` header, where the form with a character set (RFC 5987) comes first. */
internal fun dispositionName(header: String?): String? {
    if (header == null) return null
    ENCODED_NAME.find(header)?.let { match ->
        val charset = runCatching { charset(match.groupValues[1]) }.getOrDefault(Charsets.UTF_8)
        // URLDecoder reads a plus sign as a space, which this encoding does not mean.
        runCatching { URLDecoder.decode(match.groupValues[2].replace("+", "%2B"), charset.name()) }.getOrNull()?.let(::fileName)?.let { return it }
    }
    val match = PLAIN_NAME.find(header) ?: return null
    val quoted = match.groups[1]?.value
    return fileName(quoted?.replace(ESCAPED, "$1") ?: match.groupValues[2])
}

/** [name] without folders and control characters, or null when that leaves no name. */
private fun fileName(name: String): String? = name.substringAfterLast('/').substringAfterLast('\\')
    .filter { it >= ' ' }
    .trim()
    .takeIf { it.isNotEmpty() && it != "." && it != ".." }

private val ENCODED_NAME = Regex("""filename\*\s*=\s*([^'\s;]+)'[^']*'([^;\s]+)""", RegexOption.IGNORE_CASE)
private val PLAIN_NAME = Regex("""filename\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^;\s]+))""", RegexOption.IGNORE_CASE)
private val ESCAPED = Regex("""\\(.)""")

/**
 * A client whose requests leave from the computer, through the proxy on [port] of this phone, and carry the page's
 * [cookies], also after a redirect to another address.
 */
internal fun pageClient(port: Int, user: String, password: String, cookies: (url: String) -> String?): OkHttpClient =
    OkHttpClient.Builder()
        .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port)))
        // The password goes to the proxy alone, in answer to its own challenge.
        .proxyAuthenticator { _, response ->
            val asked = response.request
            if (asked.header(PROXY_AUTHORIZATION) != null) null
            else asked.newBuilder().header(PROXY_AUTHORIZATION, Credentials.basic(user, password)).build()
        }
        .cookieJar(object : CookieJar {
            override fun loadForRequest(url: HttpUrl): List<Cookie> = pageCookies(cookies(url.toString()), url.host)

            // The page's cookies are the browser's to keep.
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {}
        })
        .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

/** The cookies in a `Cookie` [header], for a request to [host]. A part that is not a name and a value is left out. */
internal fun pageCookies(header: String?, host: String): List<Cookie> = header.orEmpty().split(';').mapNotNull { part ->
    val name = part.substringBefore('=').trim()
    val value = part.substringAfter('=', "").trim()
    if (name.isEmpty() || '=' !in part) return@mapNotNull null
    runCatching { Cookie.Builder().name(name).value(value).hostOnlyDomain(host).build() }.getOrNull()
}

/**
 * Runs the call on an IO thread and gives its response to [read]. Cancelling the caller cancels the call, which
 * ends a read that waits for bytes, and this returns only once [read] has ended.
 */
internal suspend fun <T> Call.await(read: (Response) -> T): T = coroutineScope {
    val call = this@await
    val watcher = launch(Dispatchers.IO) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        withContext(Dispatchers.IO) { call.execute().use(read) }
    } catch (e: Exception) {
        // A cancelled call ends its read with an error, and then the cancellation is what the caller gets.
        ensureActive()
        throw e
    } finally {
        watcher.cancel()
    }
}

private const val PROXY_AUTHORIZATION = "Proxy-Authorization"
private const val CONNECT_TIMEOUT_S = 15L
private const val READ_TIMEOUT_S = 60L
