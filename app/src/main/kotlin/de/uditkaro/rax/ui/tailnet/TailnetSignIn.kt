package de.uditkaro.rax.ui.tailnet

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.tailnet.TailnetStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Signs in to Tailscale when called: starts the node if needed and opens Tailscale's sign-in page once the node
 * has a login URL. The page opens in a browser tab; when the user finishes there, the node signs in by itself.
 * [running] is true from the call until the page covers Rax, or until the node gives no login URL, and a call
 * meanwhile does nothing, so a second tap does not open a second page.
 */
@Stable
class TailnetSignIn internal constructor(
    private val graph: AppGraph,
    private val context: Context,
    private val lifecycle: Lifecycle,
    private val scope: CoroutineScope,
) : () -> Unit {
    var running by mutableStateOf(false)
        private set

    override fun invoke() {
        if (running) return
        running = true
        scope.launch {
            try {
                graph.tailnet.start()
                val status = withTimeoutOrNull(SIGN_IN_WAIT_MS) {
                    graph.tailnet.status.first { it !is TailnetStatus.Starting && it !is TailnetStatus.Stopped }
                }
                if (status is TailnetStatus.NeedsLogin) {
                    val opened = openPage(context, status.authUrl)
                    // The browser sends Rax to the background, and the node keeps the key that the
                    // user signs in only in memory until the login finishes, so it must keep running.
                    graph.scope.launch {
                        graph.tailnetKeeper.holding {
                            withTimeoutOrNull(SIGN_IN_HOLD_MS) { graph.tailnet.status.first { it !is TailnetStatus.NeedsLogin } }
                        }
                    }
                    // The page takes a moment to cover Rax, and a tap until then would open a second one.
                    if (opened) withTimeoutOrNull(PAGE_WAIT_MS) { lifecycle.currentStateFlow.first { !it.isAtLeast(Lifecycle.State.RESUMED) } }
                }
            } finally {
                running = false
            }
        }
    }
}

@Composable
fun rememberTailnetSignIn(graph: AppGraph): TailnetSignIn {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    return remember(graph, context, lifecycle, scope) { TailnetSignIn(graph, context, lifecycle, scope) }
}

/**
 * Opens [url] in a browser tab, and returns whether it did. With no app to open it, copies it, so the user can
 * open it elsewhere.
 */
fun openPage(context: Context, url: String): Boolean = try {
    CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, url.toUri())
    true
} catch (_: ActivityNotFoundException) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, url))
    Toast.makeText(context, R.string.tailscale_no_browser, Toast.LENGTH_LONG).show()
    false
}

private const val SIGN_IN_WAIT_MS = 30_000L
private const val SIGN_IN_HOLD_MS = 10 * 60_000L
private const val PAGE_WAIT_MS = 3_000L
