package de.uditkaro.rax.ui.browser

import android.annotation.SuppressLint
import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.view.ViewGroup
import android.webkit.HttpAuthHandler
import android.webkit.MimeTypeMap
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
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
import de.uditkaro.rax.ui.terminal.PageFile
import de.uditkaro.rax.ui.terminal.TransferPill
import de.uditkaro.rax.ui.terminal.Transfers
import de.uditkaro.rax.ui.terminal.pageFileName
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Whether a link can open on the computer's network: the phone's WebView must take a proxy from the app. */
fun canBrowseOnHost(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

/**
 * Runs the [HostProxy] of one browser screen and sends the app's WebViews through it. The proxy's tunnels are in the
 * session the link came from. They close with the screen, and once the screen has been out of sight for
 * [HIDDEN_PROXY_MS]. A new proxy then opens when the screen shows again.
 */
class BrowserViewModel(app: Application, val hostId: String, private val sessionId: String) : AndroidViewModel(app) {
    private val graph = app.graph
    private val live = graph.connections.live.value[hostId]

    /** The name of the computer whose network the pages come from. */
    val hostName: String = live?.host?.name.orEmpty()

    /** False when the computer was removed from Rax. */
    val available: Boolean = live != null

    /** The proxy that opens or is open. It opens in the app's scope, so a screen that leaves at once still closes it. */
    private var opening: Deferred<HostProxy>? = null

    /** The proxy closed while the screen was out of sight, and opens again when it shows. */
    private var proxyClosed = false
    private var closing: Job? = null

    /** The proxy the WebView's requests go to from the moment it is set, whose challenge gets its password. */
    @Volatile var latest: HostProxy? = null
        private set

    private val _proxy = MutableStateFlow<HostProxy?>(null)

    /** The proxy, once the WebView sends its requests through it. Null while one opens. */
    val proxy: StateFlow<HostProxy?> = _proxy.asStateFlow()

    private val _ready = MutableStateFlow(false)

    /** The page can load: the first proxy is in place, and no data of another host's pages is left. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** The WebView clears its cache before its first page, which another host's pages left. */
    var clearCache = false
        private set

    init {
        if (live != null) {
            viewModelScope.launch {
                clearCache = BrowserData.clearForHost(app, hostId)
                openProxy()
            }
        }
    }

    private fun openProxy() {
        val live = live ?: return
        val opening = graph.scope.async { HostProxy.open(live.rex, sessionId, graph.scope) }
        this.opening = opening
        viewModelScope.launch {
            val proxy = runCatching { opening.await() }.getOrNull() ?: return@launch
            latest = proxy
            // Without the implicit rules, addresses such as localhost go through the proxy too.
            val config = ProxyConfig.Builder().addProxyRule("$PROXY_HOST:${proxy.port}").removeImplicitRules().build()
            ProxyController.getInstance().setProxyOverride(config, { it.run() }) {
                // A proxy that closed meanwhile stays out.
                if (this@BrowserViewModel.opening === opening) {
                    _proxy.value = proxy
                    _ready.value = true
                }
            }
        }
    }

    /** The app's file transfers, which show a download that is under way. */
    val transfers: Transfers get() = graph.transfers

    /**
     * Saves the file at [url], which a page offers, to the phone's Downloads. Returns false for a file that only the
     * page itself has, such as one at a `blob:` address.
     */
    fun download(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?, referer: String?): Boolean {
        val live = live ?: return false
        if (Uri.parse(url).scheme?.lowercase() !in WEB_SCHEMES) return false
        val cookies = BrowserData.cookieManager(hostId)
        val name = pageFileName(url, contentDisposition, mimeType) { address, type -> URLUtil.guessFileName(address, null, type) }
        graph.transfers.fetch(live.rex, sessionId, PageFile(url, name, userAgent, referer) { cookies.getCookie(it) })
        return true
    }

    /** The screen left sight. If it stays out of sight, the proxy closes, which ends the page's connections. */
    fun onHidden() {
        closing?.cancel()
        closing = viewModelScope.launch {
            delay(HIDDEN_PROXY_MS)
            val open = opening ?: return@launch
            opening = null
            latest = null
            _proxy.value = null
            proxyClosed = true
            // Until a new proxy is in place, the WebView's requests go to the closed one's port and fail.
            graph.scope.launch { runCatching { open.await() }.getOrNull()?.close() }
        }
    }

    /** The screen is in sight again, and a proxy that closed meanwhile opens again. */
    fun onVisible() {
        closing?.cancel()
        closing = null
        if (proxyClosed) {
            proxyClosed = false
            openProxy()
        }
    }

    override fun onCleared() {
        if (live == null) return
        ProxyController.getInstance().clearProxyOverride({ it.run() }) {}
        val open = opening ?: return
        graph.scope.launch { runCatching { open.await() }.getOrNull()?.close() }
    }

    private companion object {
        /** How long the proxy stays open while the screen is out of sight, like a pane's stream. */
        const val HIDDEN_PROXY_MS = 30_000L
    }
}

/** What stands in for the page. */
private sealed interface Trouble {
    /** The page at [address] did not load. */
    data class Failed(val address: String) : Trouble

    /** The phone does not trust the certificate of [host]. [handler] goes on or gives up. */
    class Certificate(val host: String, val handler: SslErrorHandler) : Trouble
}

/** A site at [host] asks for a name and a password. [handler] sends them or gives up. */
private class SignIn(val host: String, val handler: HttpAuthHandler)

/** A web page that the computer loads for the phone, so it shows what a browser on the computer would. */
@Composable
fun BrowserScreen(vm: BrowserViewModel, url: String, onClose: () -> Unit) {
    val c = Rax.colors
    val ready by vm.ready.collectAsStateWithLifecycle()
    val proxy by vm.proxy.collectAsStateWithLifecycle()
    var web by remember { mutableStateOf<WebView?>(null) }
    var address by remember { mutableStateOf(url) }
    var progress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var trouble by remember { mutableStateOf<Trouble?>(null) }
    var signIn by remember { mutableStateOf<SignIn?>(null) }
    fun giveUp() {
        (trouble as? Trouble.Certificate)?.handler?.cancel()
        trouble = null
    }

    // A file field of the page waits for the files the user picks, or for null when they pick none.
    var choosing by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    fun chosen(uris: List<Uri>) {
        choosing?.onReceiveValue(uris.toTypedArray().takeIf { it.isNotEmpty() })
        choosing = null
    }
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { chosen(listOfNotNull(it)) }
    val pickMany = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { chosen(it) }
    val context = LocalContext.current

    BackHandler(enabled = canGoBack) {
        giveUp()
        web?.goBack()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { web?.onPause() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { web?.onResume() }
    var inSight by remember { mutableStateOf(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        inSight = true
        vm.onVisible()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        inSight = false
        vm.onHidden()
    }
    // The page's scripts and timers stop while it is out of sight, and start again once its requests have a proxy.
    val running = inSight && proxy != null
    LaunchedEffect(web, running) {
        web?.let { if (running) it.resumeTimers() else it.pauseTimers() }
    }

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
            if (!vm.available) {
                Text(
                    stringResource(R.string.terminal_unavailable),
                    Modifier.align(Alignment.Center).padding(32.dp),
                    style = RaxType.body,
                    color = c.text,
                    textAlign = TextAlign.Center,
                )
            } else if (!ready) {
                CircularProgressIndicator(Modifier.align(Alignment.Center).size(24.dp), color = c.textSecondary, strokeWidth = 2.dp)
            } else {
                AndroidView(
                    factory = { context ->
                        newWebView(
                            context = context,
                            hostId = vm.hostId,
                            proxy = { vm.latest },
                            onAddress = { address = it },
                            onProgress = { progress = it },
                            onHistory = { canGoBack = it },
                            onTrouble = { trouble = it },
                            onSignIn = { asked ->
                                signIn?.handler?.cancel()
                                signIn = asked
                            },
                            onChooseFiles = { callback, params ->
                                choosing?.onReceiveValue(null)
                                val types = chooserTypes(params.acceptTypes)
                                val opened = runCatching {
                                    if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) pickMany.launch(types) else pickOne.launch(types)
                                }.isSuccess
                                choosing = callback.takeIf { opened }
                                opened
                            },
                            onDownload = { file, userAgent, contentDisposition, mimeType ->
                                if (!vm.download(file, userAgent, contentDisposition, mimeType, referer = web?.url)) {
                                    Toast.makeText(context, R.string.browser_download_unsupported, Toast.LENGTH_SHORT).show()
                                }
                            },
                        ).apply {
                            if (vm.clearCache) clearCache(true)
                            loadUrl(url)
                            web = this
                        }
                    },
                    // Until a page has drawn, a WebView fills all it may draw on with its background.
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                    onRelease = {
                        web = null
                        // Paused timers stop the scripts of every WebView in the app, so the next browser needs them on.
                        it.resumeTimers()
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
            TransferPill(vm.transfers, Modifier.align(Alignment.BottomCenter).padding(horizontal = 72.dp, vertical = 12.dp))
        }
    }

    signIn?.let { asked ->
        SignInDialog(
            host = asked.host,
            onSignIn = { user, password ->
                signIn = null
                asked.handler.proceed(user, password)
            },
            onDismiss = {
                signIn = null
                asked.handler.cancel()
            },
        )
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

/** Asks for the name and password that the site at [host] wants. */
@Composable
private fun SignInDialog(host: String, onSignIn: (user: String, password: String) -> Unit, onDismiss: () -> Unit) {
    val c = Rax.colors
    val user = remember { TextFieldState() }
    val password = remember { TextFieldState() }
    val focus = remember { FocusRequester() }
    val done = { onSignIn(user.text.toString(), password.text.toString()) }
    val textStyle = RaxType.body.copy(color = c.text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.browser_sign_in, host)) },
        text = {
            // Android shows the keyboard only for a window that has focus, and the dialog's window gets it a moment after it opens.
            val windowFocused = LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(windowFocused) { if (windowFocused) focus.requestFocus() }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicTextField(
                    state = user,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    textStyle = textStyle,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    cursorBrush = SolidColor(c.accent),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next,
                    ),
                    decorator = fieldBox(user, stringResource(R.string.browser_user)),
                )
                BasicSecureTextField(
                    state = password,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = textStyle,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    onKeyboardAction = { done() },
                    cursorBrush = SolidColor(c.accent),
                    decorator = fieldBox(password, stringResource(R.string.browser_password)),
                )
            }
        },
        confirmButton = { TextButton(onClick = done) { Text(stringResource(R.string.link_sign_in), color = c.link) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = c.textSecondary) } },
        containerColor = c.sheet,
        titleContentColor = c.text,
        textContentColor = c.textSecondary,
    )
}

/** The box around a dialog's text field, which is part of the field, with [label] in it while the field is empty. */
@Composable
private fun fieldBox(state: TextFieldState, label: String): TextFieldDecorator {
    val c = Rax.colors
    return TextFieldDecorator { inner ->
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.card).padding(horizontal = 14.dp, vertical = 12.dp)) {
            if (state.text.isEmpty()) Text(label, style = RaxType.body, color = c.textTertiary)
            inner()
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun newWebView(
    context: android.content.Context,
    hostId: String,
    proxy: () -> HostProxy?,
    onAddress: (String) -> Unit,
    onProgress: (Int) -> Unit,
    onHistory: (Boolean) -> Unit,
    onTrouble: (Trouble?) -> Unit,
    onSignIn: (SignIn) -> Unit,
    onChooseFiles: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Boolean,
    onDownload: (url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) -> Unit,
): WebView = WebView(context).apply {
    // Before anything else, so the page's cookies and storage are the host's own from the start.
    BrowserData.useProfile(this, hostId)
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    // A link to a file that the page offers for saving, or that the WebView cannot show.
    setDownloadListener { url, userAgent, contentDisposition, mimeType, _ -> onDownload(url, userAgent, contentDisposition, mimeType) }
    // The address the page itself is loading, which a certificate problem is compared with.
    val mainFrame = AtomicReference<String?>()
    webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) = onProgress(newProgress)

        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean =
            onChooseFiles(callback, params)
    }
    webViewClient = object : WebViewClient() {
        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
            val through = proxy()
            when {
                // The proxy asks under its realm, from the address it listens on.
                through != null && realm == through.realm && host == PROXY_HOST -> handler.proceed(through.user, through.password)
                // Another app can learn the realm from the proxy, and a site that uses it gets nothing.
                through != null && realm == through.realm -> handler.cancel()
                else -> onSignIn(SignIn(host, handler))
            }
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

/**
 * The types of file that a file field takes, for the document picker, from its `accept` values: types such as
 * `image/png`, and extensions such as `.pdf`, which become types with [typeOfExtension]. A field that names none, or
 * only unknown ones, takes any file.
 */
internal fun chooserTypes(
    accept: Array<String>,
    typeOfExtension: (String) -> String? = { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) },
): Array<String> {
    val types = accept.asSequence()
        .flatMap { it.split(',') }
        .map { it.trim().lowercase() }
        .mapNotNull { if (it.startsWith('.')) typeOfExtension(it.drop(1)) else it.takeIf { '/' in it } }
        .distinct()
        .toList()
    return if (types.isEmpty()) arrayOf("*/*") else types.toTypedArray()
}

/** The address the proxy listens on. */
private const val PROXY_HOST = "127.0.0.1"

private val WEB_SCHEMES = setOf("http", "https")
