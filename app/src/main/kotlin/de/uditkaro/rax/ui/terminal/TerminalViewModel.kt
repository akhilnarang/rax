package de.uditkaro.rax.ui.terminal

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.uditkaro.rax.connection.LiveHost
import de.uditkaro.rax.graph
import de.uditkaro.rax.rex.HostState
import de.uditkaro.rax.rex.PaneTheme
import de.uditkaro.rax.rex.RexHost
import de.uditkaro.rax.rex.WindowView
import de.uditkaro.rax.ui.home.Link
import de.uditkaro.rax.ui.home.TabRow
import de.uditkaro.rax.ui.home.appName
import de.uditkaro.rax.ui.home.hostLink
import de.uditkaro.rax.ui.home.shortPath
import de.uditkaro.rax.ui.home.tabPane
import de.uditkaro.rax.ui.home.tabRow
import de.uditkaro.rax.ui.home.waitingPane
import de.uditkaro.rax.ui.showActionFailed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What a pane's stream is doing. Failed means the stream ended without a screen to show. */
enum class PaneStatus { Opening, Live, Reconnecting, Failed, Closed, Unavailable }

/** What the user can do about a [PaneView.Failed]. */
enum class PaneAction { Retry, SignIn, AllowLocalNetwork }

/** What the terminal area shows. */
sealed interface PaneView {
    /**
     * Nothing to show yet. [connecting] is true while Rax waits for the computer. [size] is the size of the part of
     * the screen that has arrived, as the screen shows it, once it is large enough to show.
     */
    data class Loading(val connecting: Boolean, val size: String?) : PaneView
    data object Live : PaneView
    /**
     * The pane is live, and the scrollback of its snapshot still arrives, with [size] of the snapshot in so far once it
     * is large enough to show. The pane's output comes after it.
     */
    data class LoadingHistory(val size: String?) : PaneView
    /** The terminal keeps the last screen while the connection comes back. */
    data object Reconnecting : PaneView
    data class Failed(val message: String, val action: PaneAction?) : PaneView
    data object ElsewhereOwned : PaneView
    data object Closed : PaneView
    data object Unavailable : PaneView

    /** The screen shows the pane, or its last screen while it reconnects, and not a message over it. */
    val takesInput: Boolean get() = isLive || this == Reconnecting

    /** The pane is live: what is sent to it goes now. */
    val isLive: Boolean get() = this == Live || this is LoadingHistory

    /** The screen shows a message with what the user can do, over the last screen if there is one. */
    val isMessage: Boolean get() = this is Failed || this == ElsewhereOwned || this == Closed || this == Unavailable
}

data class PaneTarget(val windowId: String, val blockId: String)

/** What the screen shows around the terminal: the shown tab, its panes and the session. */
data class PaneHeader(
    val sessionName: String,
    /** Null until the tab's layout arrives, and after the tab closes. */
    val tab: TabRow?,
    /** The tab's title, which stays after the tab closes. Empty when nothing names it yet. */
    val title: String,
    val subtitle: String,
    val panes: List<PaneChip>,
    /** A program in another tab of the session waits for the user. */
    val otherTabWaiting: Boolean = false,
)

/**
 * A pane of the shown tab. [label] is the name the user gave it, if any. [shown] is what the pane switcher
 * calls it, which tells apart panes that run the same program.
 */
data class PaneChip(val id: String, val name: String, val label: String?, val waiting: Boolean, val shown: String = name) {
    /** What the pane is called. */
    val title: String get() = label?.takeIf { it.isNotBlank() } ?: name
}

/**
 * What one terminal screen shows of a session: a tab, the pane of it that gets the keys, and the panes that are
 * open. A phone shows one pane at a time, and a [wide] screen every pane of the tab at once. The panes shown last
 * stay open behind them, so the screen goes back to them without loading them again.
 */
class TerminalViewModel(
    app: Application,
    val hostId: String,
    val sessionId: String,
    windowId: String,
    blockId: String?,
    private var wide: Boolean = false,
) : AndroidViewModel(app) {

    private val graph = app.graph
    val live: LiveHost? = graph.connections.get(hostId)

    /** The shown tab, and the pane of it that gets the keys. */
    private val _target = MutableStateFlow<PaneTarget?>(null)
    val target: StateFlow<PaneTarget?> = _target.asStateFlow()

    val host: StateFlow<HostState?> = (live?.rex?.state ?: flowOf(null))
        .stateIn(viewModelScope, SharingStarted.Eagerly, live?.rex?.state?.value)

    /** The last header that had its tab, so the top bar keeps the tab's name after the tab closes. */
    private var lastTabHeader: Pair<String, PaneHeader>? = null

    /** Only what the screen shows of the host, so events elsewhere on the host do not redraw it. */
    val header: StateFlow<PaneHeader> = combine(host, _target) { st, target -> headerOf(st, target) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, headerOf(host.value, _target.value))

    private val link: StateFlow<Link?> = combine(host, graph.access) { st, access ->
        live?.let { hostLink(app.resources, it.host, st, access) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The panes that are open, by block ID, the shown ones first. Changed on the main thread only. */
    private val _panes = MutableStateFlow<Map<String, OpenPane>>(emptyMap())
    val panes: StateFlow<Map<String, OpenPane>> = _panes.asStateFlow()

    /** Where the panes of the shown tab go on a wide screen. Null while no tab shows. */
    val tabPanes: StateFlow<TabPanes?> = combine(host, _target) { st, target -> tabPanesOf(st, target) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val ownership: PaneOwnership? = live?.let {
        PaneOwnership(
            graph.scope,
            it.rex,
            sessionId,
            onTaken = { pane -> _panes.value[pane]?.takenElsewhere() },
            onLost = { pane -> _panes.value[pane]?.takeIfLive() },
        )
    }

    private val idleStalled = MutableStateFlow(false)

    /** What the terminal area shows while no pane is open: the tab's layout has not arrived, or the host is gone. */
    val idleView: StateFlow<PaneView> = combine(link, idleStalled) { link, stalled ->
        paneView(app.resources, if (live == null) PaneStatus.Unavailable else PaneStatus.Opening, false, false, link, null, stalled)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, if (live == null) PaneView.Unavailable else PaneView.Loading(connecting = false, size = null))

    @Volatile private var theme: PaneTheme? = null
    private var visible = true

    /** The panes the screen shows. Main thread only. */
    private var shown: List<String> = emptyList()

    /** The panes shown before, the last first, which stay open while they are among [OPEN_PANES]. Main thread only. */
    private var recent: List<String> = emptyList()

    /** The window and font the phone's terminal has now, which its grid follows. Set by the screen. */
    @Volatile private var gridKey: GridKey? = null

    /** The text box, which stays with its text while the keys move to another pane or the layout changes. */
    val textBox = TextBoxState()

    /** Stands for this screen in the alerts. */
    private val screenToken = Any()

    init {
        val initial = blockId ?: paneOfTab(host.value, windowId)
        if (live != null && initial != null) {
            show(PaneTarget(windowId, initial))
        } else if (live != null) {
            // The tab's layout has not arrived yet; open its first pane once it does.
            viewModelScope.launch {
                val stall = launch {
                    var since = SystemClock.elapsedRealtime()
                    watchStall(flowOf(PaneStatus.Opening), link, idleStalled, lastProgress = { since }, onOnline = { since = SystemClock.elapsedRealtime() })
                }
                val st = live.rex.state.first { _target.value != null || paneOfTab(it, windowId) != null }
                stall.cancel()
                if (_target.value == null) paneOfTab(st, windowId)?.let { show(PaneTarget(windowId, it)) }
            }
        }
        viewModelScope.launch {
            // A pane that closes under us moves to another pane of the tab, or another tab.
            combine(host, shownStatus()) { st, status -> st to status }.collect { (st, status) ->
                if (status != PaneStatus.Closed || st == null) return@collect
                val view = st.session(sessionId)?.view ?: return@collect
                val current = _target.value ?: return@collect
                // The view can still list the closed pane for a moment, so it is left out here.
                fun panesLeft(w: WindowView) = w.blocks.filter { it.isTerminal }.mapNotNull { it.id }.filter { it != current.blockId }
                val window = view.tabs.firstOrNull { it.id == current.windowId }?.takeIf { panesLeft(it).isNotEmpty() }
                    ?: view.tabs.firstOrNull { it.id != current.windowId && panesLeft(it).isNotEmpty() }
                    ?: return@collect
                val next = window.primaryBlockId?.takeIf { it != current.blockId } ?: panesLeft(window).first()
                show(PaneTarget(window.id!!, next))
            }
        }
        viewModelScope.launch { host.collect { ownership?.onHost(it) } }
        // A wide screen follows the tab's layout as panes come and go, and panes that leave the session close.
        viewModelScope.launch {
            combine(tabPanes, host.map { it?.session(sessionId)?.view?.terminalIds }.distinctUntilChanged()) { _, _ -> }
                .collect { syncPanes() }
        }
    }

    /** The status of the pane that gets the keys, or null while it is not open. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun shownStatus(): Flow<PaneStatus?> =
        combine(_panes, _target) { panes, target -> panes[target?.blockId] }.distinctUntilChanged().flatMapLatest { it?.status ?: flowOf(null) }

    private fun headerOf(st: HostState?, target: PaneTarget?): PaneHeader {
        val session = st?.session(sessionId)
        val sessionName = session?.info?.label.orEmpty()
        val window = window(st, target?.windowId)
        val blocks = st?.blocks.orEmpty()
        val otherTabWaiting = session?.view?.tabs.orEmpty().any { it.id != target?.windowId && waitingPane(it, blocks) != null }
        if (window == null && target != null) {
            lastTabHeader?.takeIf { it.first == target.windowId }?.let { (_, last) ->
                return last.copy(tab = null, panes = emptyList(), otherTabWaiting = otherTabWaiting)
            }
        }
        val facts = target?.blockId?.let { blocks[it] }
        val tab = window?.let { tabRow(getApplication<Application>().resources, hostId, sessionId, sessionName, it, 0, blocks, target?.blockId) }
        val chips = window?.blocks.orEmpty().filter { it.isTerminal && it.id != null }.map { block ->
            val f = blocks[block.id]
            PaneChip(
                id = block.id!!,
                name = f?.status?.values?.firstNotNullOfOrNull { it.effectiveApp ?: it.app }?.let(::appName) ?: f?.programName ?: "…",
                label = block.userLabel,
                waiting = f?.waiting != null,
            )
        }
        val header = PaneHeader(
            sessionName = sessionName,
            tab = tab,
            title = tab?.title ?: sessionName,
            // The title shows the session's name while there is no tab.
            subtitle = listOfNotNull(session?.info?.label?.takeIf { tab != null }, shortPath(facts?.cwd, facts?.process?.home))
                .joinToString("  ·  "),
            panes = distinctChips(chips, chips.map { blocks[it.id]?.cwd?.trimEnd('/')?.substringAfterLast('/')?.ifEmpty { null } }),
            otherTabWaiting = otherTabWaiting,
        )
        if (tab != null && target != null) lastTabHeader = target.windowId to header
        return header
    }

    fun window(st: HostState?, windowId: String? = _target.value?.windowId): WindowView? =
        st?.session(sessionId)?.view?.tabs?.firstOrNull { it.id == windowId }

    /** The pane that opening tab [windowId] shows, null while its layout has not arrived. */
    private fun paneOfTab(st: HostState?, windowId: String): String? =
        window(st, windowId)?.let { tabPane(it, st?.blocks.orEmpty()) }

    /** The layout of [target]'s tab, with the pane that gets the keys in it, as [tabPanesWith] makes it. */
    private fun tabPanesOf(st: HostState?, target: PaneTarget?): TabPanes? =
        target?.let { tabPanesWith(window(st, it.windowId), it.blockId) }

    /**
     * Shows [target]'s tab, and gives its pane the keys. A pane that is open already keeps its screen, and its
     * stream opens again if it has ended, or in any case with [restart].
     */
    fun show(target: PaneTarget, restart: Boolean = false) {
        if (live == null) return
        _target.value?.blockId?.takeIf { it != target.blockId }?.let { recent = (listOf(it) + recent - target.blockId).take(OPEN_PANES) }
        _target.value = target
        syncPanes()
        _panes.value[_target.value?.blockId]?.start(restart)
    }

    /** Whether the screen shows every pane of the tab at once, as a wide one does, or one pane at a time. */
    fun setWide(wide: Boolean) {
        if (this.wide == wide) return
        this.wide = wide
        syncPanes()
    }

    /** Gives the keys to [blockId], a pane that is open. */
    fun focus(blockId: String) {
        val target = _target.value ?: return
        if (target.blockId != blockId && blockId in _panes.value) _target.value = target.copy(blockId = blockId)
    }

    /** Opens the panes the screen shows now, and keeps open those shown last, as far as [openPanes] keeps them. */
    private fun syncPanes() {
        val live = live ?: return
        val ownership = ownership ?: return
        val target = _target.value ?: return
        val shownIds = if (wide) tabPanesOf(host.value, target)!!.ids else listOf(target.blockId)
        // The tab's layout can leave out the pane that gets the keys, as while another pane is zoomed. The keys
        // then go to a pane that shows.
        if (target.blockId !in shownIds) {
            _target.value = target.copy(blockId = window(host.value, target.windowId)?.primaryBlockId?.takeIf { it in shownIds } ?: shownIds.first())
        }
        val ids = openPanes(shownIds, recent, host.value?.session(sessionId)?.view?.terminalIds)
        val shownChanged = shown != shownIds
        shown = shownIds
        val open = _panes.value
        open.forEach { (id, pane) -> if (id in ids) pane.setShown(id in shownIds) }
        if (shownChanged) reportOnScreen()
        if (open.keys.toList() == ids) return
        open.filterKeys { it !in ids }.values.forEach { it.close() }
        _panes.value = ids.associateWith { id ->
            open[id] ?: OpenPane(
                app = getApplication(),
                rex = live.rex,
                sessionId = sessionId,
                blockId = id,
                screenScope = viewModelScope,
                link = link,
                ownership = ownership,
                visible = visible,
                shown = id in shownIds,
                theme = theme,
                // A pane a phone shows starts at the size of the one before it, while the window and the font are
                // the same. On a wide screen each pane has its own.
                startGrid = { if (wide) null else grids.startFor(gridKey) },
                onGrid = { if (!wide) grids.store(gridKey, it) },
            )
        }
    }

    fun setTheme(theme: PaneTheme) {
        this.theme = theme
        _panes.value.values.forEach { it.setTheme(theme) }
    }

    /** Tells the view model the window and the font that the phone's terminal has now. Main thread only. */
    internal fun setGridKey(key: GridKey) {
        gridKey = key
    }

    /** Whether the pane that gets the keys takes them now, so what is typed reaches it or waits for its connection. */
    fun keysTakeInput(): Boolean = _panes.value[_target.value?.blockId]?.view?.value?.takesInput == true

    private val _working = MutableStateFlow(false)

    /** An action that opens a pane, such as a split, waits for Rex. */
    val working: StateFlow<Boolean> = _working.asStateFlow()

    /**
     * Runs an action that makes a pane, one at a time, and shows the pane it returns. A failure shows
     * as a toast.
     */
    fun openPane(make: suspend (RexHost) -> PaneTarget?) {
        val rex = live?.rex ?: return
        if (_working.value) return
        _working.value = true
        viewModelScope.launch {
            try {
                make(rex)?.let(::show)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showActionFailed(getApplication(), e)
            } finally {
                _working.value = false
            }
        }
    }

    /** Shows [blockId] of tab [windowId], or the pane that [tabPane] picks. */
    fun showTab(windowId: String, blockId: String?) {
        val block = blockId ?: paneOfTab(host.value, windowId) ?: return
        show(PaneTarget(windowId, block))
    }

    /**
     * Sends the files behind [uris] to the computer, and the pane that gets the keys gets their paths as a paste.
     * Transfers go one after another, and go on after the screen leaves. [release] runs once the send has ended.
     */
    fun send(uris: List<Uri>, release: () -> Unit = {}) {
        val rex = live?.rex
        val pane = _target.value?.blockId
        if (rex == null || pane == null || uris.isEmpty()) {
            release()
            return
        }
        graph.transfers.send(rex, sessionId, pane, uris, release)
    }

    /**
     * Saves the file at [path] on the computer to the phone's Downloads, through the pane that gets the keys.
     * Transfers go one after another, and go on after the screen leaves.
     */
    fun receive(path: String) {
        val rex = live?.rex ?: return
        val pane = _target.value?.blockId ?: return
        graph.transfers.receive(rex, sessionId, pane, path)
    }

    /** Reconnects to the computer if needed and opens again the streams that are not live. */
    fun retry() {
        val l = live ?: return
        graph.retry(l.host)
        _panes.value.values.forEach { it.retry() }
    }

    fun onVisible() {
        visible = true
        reportOnScreen()
        _panes.value.values.forEach { it.onVisible() }
    }

    fun onHidden() {
        visible = false
        reportOnScreen()
        _panes.value.values.forEach { it.onHidden() }
    }

    /** Tells the alerts which panes the user looks at, so they can notify about the others. Main thread only. */
    private fun reportOnScreen() {
        val onScreen = shown.toSet().takeIf { visible && it.isNotEmpty() }
        if (onScreen != null) graph.panesOnScreen(screenToken, hostId, onScreen) else graph.panesOffScreen(screenToken)
    }

    override fun onCleared() {
        visible = false
        reportOnScreen()
        _panes.value.values.forEach { it.close() }
    }

    private companion object {
        /**
         * The grid a phone's terminal last sent to Rex, so the next emulator can start at that size, also on the
         * first pane a screen opens.
         */
        val grids = GridMemory()
    }
}

/**
 * The panes a screen keeps open, in order: the [shown] ones, then the panes shown [recent]ly, the last first, up to
 * [limit] in all and always the shown ones. Panes that are no longer among the session's [inSession] close; while the
 * session's view is unknown, the panes stay.
 */
internal fun openPanes(shown: List<String>, recent: List<String>, inSession: Set<String>?, limit: Int = OPEN_PANES): List<String> {
    val others = recent.filter { it !in shown && (inSession == null || it in inSession) }
    return shown + others.take((limit - shown.size).coerceAtLeast(0))
}

/**
 * The most panes a screen keeps open. Each has its stream and an emulator with up to 16 MiB of scrollback, so a
 * phone keeps a few.
 */
private const val OPEN_PANES = 4

/**
 * What a phone's terminal grid follows: the window's size in pixels, the screen's density and font scale, which set
 * the height of the bars around the terminal, and the terminal font and its size.
 */
internal data class GridKey(
    val windowWidth: Int,
    val windowHeight: Int,
    val density: Float,
    val fontScale: Float,
    val fontId: String,
    val fontSize: Float,
)

/** The last grid a phone's terminal sent to Rex, kept for the window and font it was worked out for. */
internal class GridMemory {
    @Volatile private var last: Pair<GridKey, PaneSize>? = null

    /** Keeps [size], the grid for [key]. Without a key, the grid is not kept. */
    fun store(key: GridKey?, size: PaneSize) {
        last = key?.let { it to size }
    }

    /** The grid kept for [key], or null when the window or the font changed since. */
    fun startFor(key: GridKey?): PaneSize? = last?.takeIf { key != null && it.first == key }?.second
}

/**
 * Names [chips] so the pane switcher tells them apart: a pane that runs the same program as another gets its
 * directory from [dirs] when that is its own, or else its number among them.
 */
internal fun distinctChips(chips: List<PaneChip>, dirs: List<String?>): List<PaneChip> = chips.mapIndexed { i, chip ->
    val same = chips.indices.filter { chips[it].title == chip.title }
    val dir = dirs[i]
    val shown = when {
        same.size == 1 -> chip.title
        dir != null && same.count { dirs[it] == dir } == 1 -> "${chip.title} · $dir"
        else -> "${chip.title} ${same.indexOf(i) + 1}"
    }
    chip.copy(shown = shown)
}
