package de.uditkaro.rax.ui.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Resources
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.rex.sessionLink
import de.uditkaro.rax.ui.Screen
import de.uditkaro.rax.ui.SystemActions
import de.uditkaro.rax.ui.runAction
import de.uditkaro.rax.ui.showActionFailed
import de.uditkaro.rax.ui.tailnet.rememberTailnetSignIn
import de.uditkaro.rax.ui.terminal.rememberTerminalFontFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import de.uditkaro.rax.update.UpdateState
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Home. With [side] it is the list next to an open tab on a wide screen. */
@Composable
fun HomeRoute(graph: AppGraph, system: SystemActions, open: (Screen) -> Unit, side: SideList? = null) {
    val context = LocalContext.current
    val resources = context.resources
    val settings by graph.settings.collectAsStateWithLifecycle()
    val signIn = rememberTailnetSignIn(graph)
    val model = viewModel { HomeViewModel(graph, resources) }
    val built by model.home.collectAsStateWithLifecycle()
    val mono = rememberTerminalFontFamily(graph, settings?.fontId ?: return)
    val home = built ?: return

    val currentOpen by rememberUpdatedState(open)
    // Tied to Home being on screen, so a reply that comes after the user left opens nothing.
    val scope = rememberCoroutineScope()
    var creating by remember { mutableStateOf(emptySet<String>()) }
    var refreshing by remember { mutableStateOf(false) }
    val folds = rememberSaveable(saver = Folds.Saver) { Folds() }
    val actions = remember(graph, system, signIn, scope) {
        // A host makes one session at a time, and a session one tab, with a spinner where it was asked for.
        fun create(key: String, make: suspend () -> Unit) {
            if (key in creating) return
            creating = creating + key
            scope.launch {
                try {
                    make()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showActionFailed(context, e)
                } finally {
                    creating = creating - key
                }
            }
        }
        fun rexOf(session: SessionGroup) = graph.connections.get(session.hostId)?.rex
        HomeActions(
            openTab = { tab ->
                currentOpen(Screen.Terminal(tab.hostId, tab.sessionId, tab.tabId, tab.paneId))
            },
            addHost = { currentOpen(Screen.HostEditor(null)) },
            editHost = { currentOpen(Screen.HostEditor(it.id)) },
            connect = { host -> graph.retry(host) },
            newSession = newSession@{ host ->
                val rex = graph.connections.get(host.id)?.rex ?: return@newSession
                create(host.id) {
                    val (sessionId, windowId, blockId) = rex.createSession()
                    if (windowId != null) currentOpen(Screen.Terminal(host.id, sessionId, windowId, blockId))
                }
            },
            newTab = newTab@{ session ->
                val rex = rexOf(session) ?: return@newTab
                create(session.key) {
                    // The tab starts in the directory of the pane that the session's active tab shows.
                    val view = rex.state.value.session(session.id)?.view
                    val from = view?.tabs?.firstOrNull { it.id == view.activeWindowId }?.primaryBlockId
                    val (windowId, blockId) = rex.newTab(session.id, from)
                    if (windowId != null) currentOpen(Screen.Terminal(session.hostId, session.id, windowId, blockId))
                }
            },
            renameSession = { session, name -> rexOf(session)?.let { rex -> graph.runAction { rex.renameSession(session.id, name) } } },
            copySessionLink = { session ->
                val clip = ClipData.newPlainText(session.name, sessionLink(session.id))
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                // Android 13 and later show what was copied by themselves.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
            },
            moveSession = moveSession@{ session, up ->
                val rex = rexOf(session) ?: return@moveSession
                val ids = rex.state.value.sessions.map { it.info.id }
                val at = ids.indexOf(session.id)
                if (at < 0 || at == (if (up) 0 else ids.lastIndex)) return@moveSession
                // Rex places a session before another one, or at the end when it names none.
                val before = if (up) ids[at - 1] else ids.getOrNull(at + 2)
                graph.runAction { rex.moveSession(session.id, before) }
            },
            endSession = { session -> rexOf(session)?.let { rex -> graph.runAction { rex.endSession(session.id) } } },
            allow = { host, need ->
                when (need) {
                    Need.TailscaleSignIn -> signIn()
                    Need.LocalNetwork -> system.askLocalNetwork()
                    Need.HostKey, Need.JumpHostKey -> currentOpen(Screen.HostEditor(host.id))
                }
            },
            settings = { currentOpen(Screen.Settings) },
            tailscale = { currentOpen(Screen.Tailscale) },
            refresh = refresh@{
                if (refreshing) return@refresh
                refreshing = true
                scope.launch {
                    try {
                        // The circle stays long enough to be seen, also when every host is fine.
                        coroutineScope {
                            launch { graph.refresh() }
                            delay(MIN_REFRESH_MS)
                        }
                    } finally {
                        refreshing = false
                    }
                }
            },
        )
    }

    val update by graph.updater.state.collectAsStateWithLifecycle()
    if (side != null) {
        HomeSideList(
            state = home,
            actions = actions,
            creating = creating,
            folds = folds,
            side = side,
            updateAvailable = update !is UpdateState.None,
            refreshing = refreshing,
            signingIn = signIn.running,
        )
    } else {
        HomeScreen(
            state = home,
            mono = mono,
            actions = actions,
            creating = creating,
            folds = folds,
            updateAvailable = update !is UpdateState.None,
            refreshing = refreshing,
            signingIn = signIn.running,
        )
    }
}

/**
 * Home as the hosts and their connections change, built off the main thread while Home is on screen. Null
 * until the hosts are read.
 */
private class HomeViewModel(private val graph: AppGraph, r: Resources) : ViewModel() {
    private val builder = HomeBuilder(r)

    val home: StateFlow<HomeState?> = combine(graph.connections.hosts, graph.connections.states, graph.access) { hosts, states, access ->
        hosts?.let { builder.build(it, states, access) }
    }
        .flowOn(Dispatchers.Default)
        .conflate()
        // The wait keeps the flow going while the activity is made again, as after a rotation.
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_WAIT_MS), homeNow())

    /** Home as it is now, for the first frame. */
    private fun homeNow(): HomeState? {
        val hosts = graph.connections.hosts.value ?: return null
        return builder.build(hosts, graph.connections.states.value, graph.access.value)
    }
}

private const val MIN_REFRESH_MS = 600L
private const val STOP_WAIT_MS = 5_000L
