package de.uditkaro.rax.ui.browser

import android.annotation.SuppressLint
import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.view.ViewGroup
import android.webkit.HttpAuthHandler
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import de.uditkaro.rax.R
import de.uditkaro.rax.graph
import de.uditkaro.rax.rex.HostProxy
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RaxType
import de.uditkaro.rax.ui.components.IconAction
import de.uditkaro.rax.ui.components.PrimaryButton
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Whether a link can open on the computer's network: the phone's WebView must take a proxy from the app. */
fun canBrowseOnHost(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

/**
 * Runs the [HostProxy] of one browser screen and sends the app's WebViews through it. The proxy's tunnels are
 * in the session the link came from, and they close with the screen.
 */
class BrowserViewModel(app: Application, hostId: String, sessionId: String) : AndroidViewModel(app) {
    private val graph = app.graph
    private val live = graph.connections.live.value[hostId]

    /** The name of the computer whose network the pages come from. */
    val hostName: String = live?.host?.name.orEmpty()

    /** False when the computer was removed from Rax. */
    val available: Boolean = live != null

    // Opened in the app's scope, so a screen that leaves at once still closes the proxy it opened.
    private val opening = live?.let { graph.scope.async { HostProxy.open(it.rex, sessionId, graph.scope) } }
    private val _proxy = MutableStateFlow<HostProxy?>(null)

    /** The proxy, once the WebView sends its requests through it. */
    val proxy: StateFlow<HostProxy?> = _proxy.asStateFlow()

    init {
        viewModelScope.launch {
            val proxy = opening?.let { runCatching { it.await() }.getOrNull() } ?: return@launch
            // Without the implicit rules, addresses such as localhost go through the proxy too.
            val config = ProxyConfig.Builder().addProxyRule("127.0.0.1:${proxy.port}").removeImplicitRules().build()
            ProxyController.getInstance().setProxyOverride(config, { it.run() }) { _proxy.value = proxy }
        }
    }

    override fun onCleared() {
        val opening = opening ?: return
        ProxyController.getInstance().clearProxyOverride({ it.run() }) {}
        graph.scope.launch { runCatching { opening.await() }.getOrNull()?.close() }
    }
}

/** What stands in for the page. */
private sealed interface Trouble {
    /** The page at [address] did not load. */
    data class Failed(val address: String) : Trouble

    /** The phone does not trust the certificate of [host]. [handler] goes on or gives up. */
    class Certificate(val host: String, val handler: SslErrorHandler) : Trouble
}

/** A web page that the computer loads for the phone, so it shows what a browser on the computer would. */
@Composable
fun BrowserScreen(vm: BrowserViewModel, url: String, onClose: () -> Unit) {
    val c = Rax.colors
    val proxy by vm.proxy.collectAsStateWithLifecycle()
    var web by remember { mutableStateOf<WebView?>(null) }
    var address by remember { mutableStateOf(url) }
    var progress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var trouble by remember { mutableStateOf<Trouble?>(null) }
    fun giveUp() {
        (trouble as? Trouble.Certificate)?.handler?.cancel()
        trouble = null
    }

    BackHandler(enabled = canGoBack) {
        giveUp()
        web?.goBack()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { web?.onPause() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { web?.onResume() }

    Column(Modifier.fillMaxSize().background(c.page).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconAction(R.drawable.ic_close, stringResource(R.string.close), onClose)
            Text(
                address.substringAfter("://").trimEnd('/'),
                Modifier.weight(1f).padding(horizontal = 6.dp),
                style = RaxType.headline,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            IconAction(R.drawable.ic_refresh, stringResource(R.string.browser_reload), {
                giveUp()
                web?.reload()
            }, enabled = web != null)
        }
        Box(Modifier.fillMaxWidth().height(2.dp)) {
            if (web != null && progress < 100 && trouble == null) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxSize(),
                    color = c.link,
                    trackColor = Color.Transparent,
                    strokeCap = StrokeCap.Butt,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val through = proxy
            if (!vm.available) {
                Text(
                    stringResource(R.string.terminal_unavailable),
                    Modifier.align(Alignment.Center).padding(32.dp),
                    style = RaxType.body,
                    color = c.text,
                    textAlign = TextAlign.Center,
                )
            } else if (through == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center).size(24.dp), color = c.textSecondary, strokeWidth = 2.dp)
            } else {
                AndroidView(
                    factory = { context ->
                        newWebView(
                            context = context,
                            proxy = through,
                            onAddress = { address = it },
                            onProgress = { progress = it },
                            onHistory = { canGoBack = it },
                            onTrouble = { trouble = it },
                        ).apply {
                            loadUrl(url)
                            web = this
                        }
                    },
                    // Until a page has drawn, a WebView fills all it may draw on with its background.
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                    onRelease = {
                        web = null
                        it.destroy()
                    },
                )
            }
            when (val t = trouble) {
                is Trouble.Failed -> Message(
                    stringResource(R.string.browser_failed, Uri.parse(t.address).authority ?: t.address, vm.hostName),
                    stringResource(R.string.link_retry),
                ) {
                    trouble = null
                    web?.reload()
                }
                is Trouble.Certificate -> Message(
                    stringResource(R.string.browser_untrusted, t.host),
                    stringResource(R.string.browser_open_anyway),
                ) {
                    trouble = null
                    t.handler.proceed()
                }
                null -> {}
            }
        }
    }
}

/** Covers the page with [text] and one button. */
@Composable
private fun Message(text: String, action: String, onAction: () -> Unit) {
    val c = Rax.colors
    Box(Modifier.fillMaxSize().background(c.page), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 420.dp).padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(text, style = RaxType.body, color = c.text, textAlign = TextAlign.Center)
            PrimaryButton(action, onAction, Modifier.padding(horizontal = 24.dp))
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun newWebView(
    context: android.content.Context,
    proxy: HostProxy,
    onAddress: (String) -> Unit,
    onProgress: (Int) -> Unit,
    onHistory: (Boolean) -> Unit,
    onTrouble: (Trouble?) -> Unit,
): WebView = WebView(context).apply {
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    // The address the page itself is loading, which a certificate problem is compared with.
    val mainFrame = AtomicReference<String?>()
    webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) = onProgress(newProgress)
    }
    webViewClient = object : WebViewClient() {
        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
            // Only the proxy asks under its realm. A website's own challenge gets no password.
            if (realm == proxy.realm) handler.proceed(proxy.user, proxy.password) else handler.cancel()
        }

        // Called off the main thread for every request, before it is sent.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (request.isForMainFrame) mainFrame.set(request.url.toString())
            return null
        }

        // A page reaches other apps only through links to web pages.
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.url.scheme?.lowercase() !in WEB_SCHEMES

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            onAddress(url)
            onTrouble(null)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            onAddress(url)
            onHistory(view.canGoBack())
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) onTrouble(Trouble.Failed(request.url.toString()))
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val host = Uri.parse(error.url).host
            // A development server often has a certificate that only the computer trusts, so the user decides
            // for the page itself. Anything the page loads from elsewhere must have a trusted one.
            if (host != null && host == mainFrame.get()?.let { Uri.parse(it).host }) {
                onTrouble(Trouble.Certificate(host, handler))
            } else {
                handler.cancel()
            }
        }
    }
}

private val WEB_SCHEMES = setOf("http", "https")
