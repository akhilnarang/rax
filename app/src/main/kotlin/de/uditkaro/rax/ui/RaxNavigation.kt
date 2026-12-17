package de.uditkaro.rax.ui

import android.app.Application
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.ui.browser.BrowserScreen
import de.uditkaro.rax.ui.browser.BrowserViewModel
import de.uditkaro.rax.ui.home.HomeRoute
import de.uditkaro.rax.ui.home.SideList
import de.uditkaro.rax.ui.hosts.HostEditorRoute
import de.uditkaro.rax.ui.hosts.SshKeyImportScreen
import de.uditkaro.rax.ui.hosts.SshKeyScreen
import de.uditkaro.rax.ui.tailnet.TailscaleScreen
import de.uditkaro.rax.ui.settings.AcknowledgementsScreen
import de.uditkaro.rax.ui.settings.FontScreen
import de.uditkaro.rax.ui.settings.LicenseScreen
import de.uditkaro.rax.ui.settings.SettingsScreen
import de.uditkaro.rax.ui.settings.ThemeScreen
import de.uditkaro.rax.ui.terminal.TerminalScreen
import de.uditkaro.rax.ui.terminal.TerminalViewModel
import de.uditkaro.rax.ui.terminal.WideTerminalScreen
import kotlinx.serialization.Serializable

sealed interface Screen : NavKey {
    @Serializable data object Home : Screen
    @Serializable data class Terminal(val hostId: String, val sessionId: String, val windowId: String, val blockId: String?) : Screen
    /** Shows [url] as the computer loads it, through tunnels in the session the link came from. */
    @Serializable data class Browser(val hostId: String, val sessionId: String, val url: String) : Screen
    /** Edits [hostId], or adds a host filled in with [name], [address] and [tailnet]. */
    @Serializable data class HostEditor(
        val hostId: String?,
        val name: String? = null,
        val address: String? = null,
        val tailnet: Boolean = false,
    ) : Screen
    @Serializable data object Tailscale : Screen
    @Serializable data object SshKey : Screen
    @Serializable data object SshKeyImport : Screen
    @Serializable data object Settings : Screen
    @Serializable data object Theme : Screen
    @Serializable data object Font : Screen
    @Serializable data object Acknowledgements : Screen
    @Serializable data class License(val title: String, val asset: String) : Screen
}

private const val PUSH_MS = 380

@Composable
fun RaxNavigation(graph: AppGraph, system: SystemActions, pendingOpen: Screen.Terminal?, onPendingOpened: () -> Unit) {
    val backStack = rememberNavBackStack(Screen.Home)
    val pop: () -> Unit = { if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) }
    // A pane a notification asked for, or a tab the list next to the open tab asked for, in the session whose
    // screen is open already.
    var paneRequest by remember { mutableStateOf<Screen.Terminal?>(null) }
    val workspace = remember { Workspace() }
    val listDetail = remember(graph, workspace) { ListDetailStrategy(graph, workspace) }

    /**
     * Switches the screen of [screen]'s session to the pane, if the back stack has one, so it keeps what it shows
     * meanwhile and the session gets no second screen. One that another screen covers comes back on top. Returns
     * false when the back stack has none.
     */
    fun switchOpenSession(screen: Screen.Terminal): Boolean {
        val open = backStack.lastOrNull { it is Screen.Terminal && it.hostId == screen.hostId && it.sessionId == screen.sessionId }
            ?: return false
        if (backStack.last() != open) {
            backStack.remove(open)
            backStack.add(open)
        }
        paneRequest = screen
        return true
    }

    if (pendingOpen != null) {
        // On a wide screen, the list over the tab and the tab's actions close, so the pane shows.
        workspace.listOver = false
        workspace.actions = false
        // A pane of a session without a screen opens on top of the open screen, so Back returns to that screen as it
        // was, a host editor with what was typed in it included.
        if (!switchOpenSession(pendingOpen)) backStack.add(pendingOpen)
        onPendingOpened()
    }

    val slide = tween<IntOffset>(PUSH_MS, easing = FastOutSlowInEasing)
    val pushIn = slideInHorizontally(slide) { it }
    val pushOut = slideOutHorizontally(slide) { -it / 4 } + fadeOut(tween(PUSH_MS), targetAlpha = 0.6f)
    val popIn = slideInHorizontally(slide) { -it / 4 } + fadeIn(tween(PUSH_MS), initialAlpha = 0.6f)
    val popOut = slideOutHorizontally(slide) { it }

    NavDisplay(
        backStack = backStack,
        onBack = pop,
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        // A wide screen shows Home as a list next to the open tab.
        sceneStrategies = if (isWideWindow()) listOf(listDetail) else emptyList(),
        transitionSpec = { pushIn togetherWith pushOut },
        popTransitionSpec = { popIn togetherWith popOut },
        predictivePopTransitionSpec = { popIn togetherWith popOut },
        // A screen opens and closes screens only while it is on top. A screen that slides away still
        // takes taps, and they must not act on the screen below it.
        entryProvider = entryProvider {
            entry<Screen.Home>(metadata = ListDetailStrategy.list()) { key ->
                val beside = LocalListBesideTab.current
                HomeRoute(
                    graph,
                    system,
                    open = { screen ->
                        val top = backStack.lastOrNull()
                        when {
                            top == key -> {
                                workspace.listOver = false
                                backStack.add(screen)
                            }
                            // The list next to an open tab opens a tab in the open tab's place.
                            beside && top is Screen.Terminal && screen is Screen.Terminal -> {
                                workspace.listOver = false
                                // The open screen switches to a tab of its own session, and keeps its connection.
                                if (top.hostId == screen.hostId && top.sessionId == screen.sessionId) {
                                    paneRequest = screen
                                } else {
                                    backStack.removeAt(backStack.lastIndex)
                                    if (!switchOpenSession(screen)) backStack.add(screen)
                                }
                            }
                            beside && top is Screen.Terminal -> backStack.add(screen)
                        }
                    },
                    side = if (beside) sideList(graph, workspace) else null,
                )
            }
            entry<Screen.Terminal>(metadata = ListDetailStrategy.detail()) { key ->
                val app = LocalContext.current.applicationContext as Application
                val wide = isWideWindow()
                val vm = viewModel { TerminalViewModel(app, key.hostId, key.sessionId, key.windowId, key.blockId, wide) }
                LaunchedEffect(vm, wide) { vm.setWide(wide) }
                val request = paneRequest
                LaunchedEffect(request) {
                    if (request != null && request.hostId == key.hostId && request.sessionId == key.sessionId) {
                        vm.showTab(request.windowId, request.blockId)
                        paneRequest = null
                    }
                }
                val onBack = { backStack.close(key) }
                val open: (Screen) -> Unit = { backStack.openFrom(key, it) }
                if (wide) {
                    DisposableEffect(vm) {
                        workspace.terminal = vm
                        onDispose { if (workspace.terminal === vm) workspace.terminal = null }
                    }
                    val settings by graph.settings.collectAsStateWithLifecycle()
                    val beside = fitsListBeside()
                    WideTerminalScreen(
                        graph,
                        system,
                        vm,
                        listDocked = beside && settings?.listHidden != true,
                        onShowList = { if (beside) graph.updateSettings { setListHidden(false) } else workspace.listOver = true },
                        actions = workspace.actions,
                        onActions = { workspace.actions = it },
                        onBack = onBack,
                        open = open,
                    )
                } else {
                    TerminalScreen(graph, system, vm, onBack = onBack, open = open)
                }
            }
            entry<Screen.Browser> { key ->
                val app = LocalContext.current.applicationContext as Application
                val vm = viewModel { BrowserViewModel(app, key.hostId, key.sessionId) }
                BrowserScreen(vm, key.url, onClose = { backStack.close(key) })
            }
            entry<Screen.HostEditor> { key -> HostEditorRoute(graph, system, key, onClose = { backStack.close(key) }) }
            entry<Screen.Tailscale> { key ->
                TailscaleScreen(graph, onBack = { backStack.close(key) }, open = { backStack.openFrom(key, it) })
            }
            entry<Screen.SshKey> { key ->
                SshKeyScreen(graph, onBack = { backStack.close(key) }, open = { backStack.openFrom(key, it) })
            }
            entry<Screen.SshKeyImport> { key -> SshKeyImportScreen(graph, onClose = { backStack.close(key) }) }
            entry<Screen.Settings> { key ->
                SettingsScreen(graph, system, onBack = { backStack.close(key) }, open = { backStack.openFrom(key, it) })
            }
            entry<Screen.Theme> { key -> ThemeScreen(graph, onBack = { backStack.close(key) }) }
            entry<Screen.Font> { key -> FontScreen(graph, onBack = { backStack.close(key) }) }
            entry<Screen.Acknowledgements> { key ->
                AcknowledgementsScreen(graph, onBack = { backStack.close(key) }, open = { backStack.openFrom(key, it) })
            }
            entry<Screen.License> { key -> LicenseScreen(key.title, key.asset, onBack = { backStack.close(key) }) }
        },
    )
}

/**
 * What the list next to an open tab shows of that tab. It reads only the tab of the target, so a tap on another pane
 * of the tab leaves the list as it is.
 */
@Composable
private fun sideList(graph: AppGraph, workspace: Workspace): SideList {
    val vm = workspace.terminal
    val target = key(vm) { vm?.target?.collectAsStateWithLifecycle() }
    val tabId by remember(target) { derivedStateOf { target?.value?.windowId } }
    val working = key(vm) { vm?.working?.collectAsStateWithLifecycle()?.value } == true
    val beside = fitsListBeside()
    return remember(graph, workspace, vm, tabId, working, beside) {
        SideList(
            hostId = vm?.hostId,
            sessionId = vm?.sessionId,
            tabId = tabId,
            working = working,
            onActions = {
                workspace.listOver = false
                workspace.actions = true
            },
            onHide = { if (beside) graph.updateSettings { setListHidden(true) } else workspace.listOver = false },
        )
    }
}

private fun MutableList<NavKey>.openFrom(from: NavKey, screen: Screen) {
    if (lastOrNull() == from) add(screen)
}

private fun MutableList<NavKey>.close(screen: NavKey) {
    if (size > 1 && lastOrNull() == screen) removeAt(lastIndex)
}
