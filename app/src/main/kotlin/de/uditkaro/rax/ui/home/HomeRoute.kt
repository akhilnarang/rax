package de.uditkaro.rax.ui.home

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.data.Host
import de.uditkaro.rax.rex.HostState
import de.uditkaro.rax.ui.Screen
import de.uditkaro.rax.ui.SystemActions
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

@Composable
fun HomeRoute(graph: AppGraph, system: SystemActions, open: (Screen) -> Unit) {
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
    val actions = remember(graph, system, signIn, scope) {
        HomeActions(
            openTab = { tab ->
                currentOpen(Screen.Terminal(tab.hostId, tab.sessionId, tab.tabId, tab.paneId))
            },
            addHost = { currentOpen(Screen.HostEditor(null)) },
            editHost = { currentOpen(Screen.HostEditor(it.id)) },
            connect = { host -> graph.retry(host) },
            newSession = newSession@{ host ->
                val rex = graph.connections.get(host.id)?.rex ?: return@newSession
                if (host.id in creating) return@newSession
                creating = creating + host.id
                scope.launch {
                    try {
                        val (sessionId, windowId, blockId) = rex.createSession()
                        if (windowId != null) currentOpen(Screen.Terminal(host.id, sessionId, windowId, blockId))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        showActionFailed(context, e)
                    } finally {
                        creating = creating - host.id
                    }
                }
            },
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
    HomeScreen(
        state = home,
        mono = mono,
        actions = actions,
        creating = creating,
        updateAvailable = update !is UpdateState.None,
        refreshing = refreshing,
    )
}

/**
 * Home as the hosts and their connections change, built off the main thread. Null until the hosts
 * are read.
 */
private class HomeViewModel(private val graph: AppGraph, private val r: Resources) : ViewModel() {
    val home: StateFlow<HomeState?> = combine(graph.connections.hosts, graph.connections.states, graph.access) { hosts, states, access ->
        hosts?.let { build(it, states, access) }
    }
        .flowOn(Dispatchers.Default)
        .conflate()
        .stateIn(viewModelScope, SharingStarted.Eagerly, homeNow())

    private fun build(hosts: List<Host>, states: Map<String, HostState>, access: Access): HomeState =
        buildHome(r, hosts, states, access)

    /** Home as it is now, for the first frame. */
    private fun homeNow(): HomeState? {
        val hosts = graph.connections.hosts.value ?: return null
        return build(hosts, graph.connections.states.value, graph.access.value)
    }
}

private const val MIN_REFRESH_MS = 600L
