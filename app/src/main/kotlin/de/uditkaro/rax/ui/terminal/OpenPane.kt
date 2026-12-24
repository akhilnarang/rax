package de.uditkaro.rax.ui.terminal

import android.app.Application
import android.content.res.Resources
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import de.uditkaro.rax.R
import de.uditkaro.rax.rex.PaneInput
import de.uditkaro.rax.rex.PaneTheme
import de.uditkaro.rax.rex.RexException
import de.uditkaro.rax.rex.RexHost
import de.uditkaro.rax.rex.StreamPart
import de.uditkaro.rax.rex.TerminalStream
import de.uditkaro.rax.ui.home.Link
import de.uditkaro.rax.ui.home.Need
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A terminal's size as Rex takes it: its grid, and one cell in pixels. */
internal class PaneSize(val columns: Int, val rows: Int, val cellWidth: Int, val cellHeight: Int)

/**
 * Whether a grid of [columns] by [rows] that Rex names is one Rax makes an emulator for. The limit is larger than any
 * window, and it keeps a faulty server, or anyone on a plain `ws://` link, from making the phone hold a huge grid.
 */
internal fun fitsEmulator(columns: Int, rows: Int): Boolean = columns in 1..MAX_COLUMNS && rows in 1..MAX_ROWS

private const val MAX_COLUMNS = 2048
private const val MAX_ROWS = 1024

/**
 * One pane that a screen has open: its stream goes to a terminal emulator, and the user's keys go to Rex. While the
 * pane is [shown] and the screen is visible, Rax owns it and sets its size. A pane that is open but not shown keeps
 * a stream that is live, so it shows at once when the user comes back to it. It takes no snapshot, which would slow
 * down the shown pane: a stream that still loads or cannot resume ends, and a new one opens when the pane shows. Its
 * methods are for the main thread.
 *
 * Input that is still going out when the pane closes uses [screenScope]. [startGrid] gives the size a new emulator
 * starts at while the pane has sent no size of its own, and [onGrid] gets each size the pane sends.
 */
class OpenPane internal constructor(
    private val app: Application,
    private val rex: RexHost,
    private val sessionId: String,
    val blockId: String,
    private val screenScope: CoroutineScope,
    link: StateFlow<Link?>,
    private val ownership: PaneOwnership,
    private var visible: Boolean,
    @Volatile private var shown: Boolean,
    @Volatile private var theme: PaneTheme?,
    private val startGrid: () -> PaneSize?,
    private val onGrid: (PaneSize) -> Unit,
) {
    private val scope = CoroutineScope(screenScope.coroutineContext + SupervisorJob(screenScope.coroutineContext.job))

    private val _session = MutableStateFlow<GhosttyTerminalSession?>(null)
    val session: StateFlow<GhosttyTerminalSession?> = _session.asStateFlow()

    private val _status = MutableStateFlow(PaneStatus.Opening)
    val status: StateFlow<PaneStatus> = _status.asStateFlow()

    /** Another device took the pane. Main thread only; Use here ends it. */
    private val elsewhere = MutableStateFlow(false)

    private val loaded = MutableStateFlow(0L)
    /** How much of a snapshot whose scrollback still arrives has come, or -1 when none does. */
    private val history = MutableStateFlow(-1L)
    private val stalled = MutableStateFlow(false)

    /** When the stream last moved forward, on the [SystemClock.elapsedRealtime] clock. */
    @Volatile private var lastProgress = SystemClock.elapsedRealtime()

    /** The size of the snapshot so far as the screen shows it, so the view changes only when that text does. */
    private val loadedSize = loaded.map { if (it >= SHOWN_SIZE_FROM) Formatter.formatShortFileSize(app, it) else null }
        .distinctUntilChanged().flowOn(Dispatchers.Default)

    /** [history] as the screen shows it: null when no scrollback arrives, and empty before its size shows. */
    private val historySize = history.map {
        when {
            it < 0 -> null
            it >= SHOWN_SIZE_FROM -> Formatter.formatShortFileSize(app, it)
            else -> ""
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    val view: StateFlow<PaneView> = combine(
        combine(_status, elsewhere) { s, e -> s to e },
        _session,
        link,
        combine(loadedSize, historySize) { l, h -> l to h },
        stalled,
    ) { (status, takenElsewhere), session, link, (size, historySize), stalled ->
        paneView(app.resources, status, takenElsewhere, session != null, link, size, stalled, historySize)
    }.stateIn(scope, SharingStarted.Eagerly, PaneView.Loading(connecting = false, size = null))

    /** The stream is read, and emulators are made and fed, on this one thread, in stream order. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val terminalThread = Dispatchers.Default.limitedParallelism(1)

    private var streamJob: Job? = null
    private var input: PaneInput? = null
    private var closed = false

    /** Ends the stream once the pane has been out of sight for [HIDDEN_STREAM_MS]. */
    private var pauseJob: Job? = null
    /** The stream ended because the pane was out of sight, so it starts again when the pane shows. */
    private var paused = false

    /**
     * Output that arrived before this moment, on the [System.nanoTime] clock, is already in the screen Rex drew for
     * the emulator. Read and written on [terminalThread].
     */
    private var drawnUntil = Long.MIN_VALUE

    /** The size this pane last sent to Rex. */
    @Volatile private var grid: PaneSize? = null

    init {
        scope.launch {
            watchStall(_status, link, stalled, lastProgress = { lastProgress }, onOnline = { lastProgress = SystemClock.elapsedRealtime() })
        }
        start()
    }

    /**
     * Opens the pane's stream, unless one is open. With [restart] it opens again in any case. The last screen
     * stays, and the pane stays this device's, so its size does not go to the desktop and back. While the screen is
     * out of sight, or the pane is not shown, the stream opens when it shows.
     */
    fun start(restart: Boolean = false) {
        if (closed || (!restart && streamJob?.isActive == true)) return
        if (!visible || !shown) {
            paused = true
            return
        }
        streamJob?.cancel()
        val oldInput = input
        oldInput?.close()
        _status.value = PaneStatus.Opening
        loaded.value = 0
        history.value = -1
        stalled.value = false
        lastProgress = SystemClock.elapsedRealtime()
        // Keys still going out to this pane, such as the rest of a paste, go before new ones.
        val paneInput = PaneInput(rex, sessionId, blockId, screenScope, before = oldInput, onDropped = ::inputDropped)
        input = paneInput
        theme?.let(paneInput::setTheme)
        // Keys typed on the last screen while the stream comes back go out on the new connection.
        _session.value?.transport = transport(paneInput)
        val feed = Feed(paneInput)
        streamJob = scope.launch(terminalThread) {
            try {
                TerminalStream(rex, sessionId, blockId, mayOpen = { shown }).events().collect { e -> onStreamEvent(e, feed) }
            } finally {
                withContext(NonCancellable) { drop(feed) }
            }
        }
    }

    /**
     * One stream's emulator: the stream's output and sizes go to [session], which shows once it has the size this
     * device asked Rex for. Read and written on [terminalThread].
     */
    private class Feed(val input: PaneInput) {
        var session: GhosttyTerminalSession? = null
        /** [session] takes the snapshot's scrollback as it arrives. */
        var takesHistory = false

        /** The size [session] waits for before it shows. */
        var awaited: PaneSize? = null

        /** Shows [session] when Rex does not give it the [awaited] size in time. */
        var wait: Job? = null
        var shown = false
    }

    private suspend fun onStreamEvent(e: TerminalStream.Event, feed: Feed) {
        if (e !is TerminalStream.Event.Interrupted && e !is TerminalStream.Event.Closed) {
            lastProgress = SystemClock.elapsedRealtime()
        }
        // Only a shown pane takes a snapshot. The stream of one the user left ends, and opens again when the pane shows.
        if (!shown && (e is TerminalStream.Event.Loading || e is TerminalStream.Event.Started || e is TerminalStream.Event.History)) {
            withContext(Dispatchers.Main) {
                if (!shown) {
                    paused = true
                    streamJob?.cancel()
                }
            }
        }
        when (e) {
            is TerminalStream.Event.Loading -> loaded.value = e.bytes
            is TerminalStream.Event.Started -> show(e.snapshot, feed)
            is TerminalStream.Event.History -> {
                if (feed.takesHistory) feed.takesHistory = feed.session?.feedHistory(e.bytes) == true
                // The output, which waits behind the scrollback in the stream, comes next.
                history.value = if (e.last) -1 else history.value + e.bytes.size
            }
            is TerminalStream.Event.Output -> if (e.receivedAt >= drawnUntil) feed.session?.feedOutput(e.bytes)
            is TerminalStream.Event.Resize -> if (e.receivedAt >= drawnUntil && fitsEmulator(e.columns, e.rows)) {
                // The output that follows is made for this size, also when another device gave the pane that size.
                feed.session?.resizeFromTransport(e.columns, e.rows)
                if (feed.awaited?.let { it.columns == e.columns && it.rows == e.rows } == true) reveal(feed)
            }
            is TerminalStream.Event.Exited -> Unit
            TerminalStream.Event.Interrupted -> {
                // A stream that drops after a quiet time gets the whole stall time to come back.
                if (_status.value == PaneStatus.Live) lastProgress = SystemClock.elapsedRealtime()
                _status.value = PaneStatus.Reconnecting
            }
            TerminalStream.Event.Resumed -> if (_status.value == PaneStatus.Reconnecting) {
                _status.value = PaneStatus.Live
                // The screen may have released the pane while the stream was down.
                scope.launch(Dispatchers.Main) { take() }
            }
            TerminalStream.Event.Closed -> _status.value = PaneStatus.Closed
            // Opens a new stream now if the pane shows again already, and otherwise once it does.
            TerminalStream.Event.Stopped -> withContext(Dispatchers.Main) { start(restart = true) }
        }
    }

    /**
     * Makes the emulator for a stream that starts with [snapshot]. The emulator has the pane's size on Rex, and Rex
     * gives the pane this device's size at a later point of the output. The emulator shows once it has that size, so
     * the screen before stays until then, and no screen laid out for the desktop shows first.
     */
    private suspend fun show(snapshot: StreamPart.Snapshot, feed: Feed) {
        val parts = snapshot.parts
        val restored = when {
            parts == null -> null
            snapshot.complete -> GhosttyTerminalSession.restore(parts, options())
            // The screen shows now, and the scrollback, which can be far larger, comes in behind it.
            else -> GhosttyTerminalSession.restoreReady(parts, options())
        }
        if (parts != null && restored == null) {
            Log.w(TAG, "snapshot did not restore, ${snapshot.size} bytes; redrawing from the screen")
        }
        drawnUntil = Long.MIN_VALUE
        // A stream that starts over can leave an emulator that did not show.
        drop(feed)
        feed.takesHistory = restored != null && !snapshot.complete
        history.value = if (snapshot.complete) -1 else snapshot.size.toLong()
        val session = restored ?: redrawn() ?: run {
            // Without Rex's screen the pane would stay blank until the program draws again.
            _status.value = PaneStatus.Failed
            currentCoroutineContext().job.cancel()
            return
        }
        feed.session = session
        // A pane that is not shown keeps Rex's size until it shows and the view gives it the phone's.
        val wanted = grid ?: startGrid().takeIf { shown }
        wanted?.let { session.resize(it.columns, it.rows, it.cellWidth, it.cellHeight) }
        // The transport sends Rex that size and takes the pane.
        session.transport = transport(feed.input)
        // A new data connection can come from a new client, which starts with Rex's colours.
        theme?.let(feed.input::setTheme)
        if (wanted == null) {
            // The screen works out its size once it has the emulator.
            reveal(feed)
            return
        }
        feed.awaited = wanted
        feed.wait = scope.launch(terminalThread) {
            delay(SIZE_WAIT_MS)
            feed.wait = null
            reveal(feed)
        }
    }

    /** Shows [feed]'s emulator in place of the one before. */
    private suspend fun reveal(feed: Feed) {
        val session = feed.session ?: return
        if (feed.shown) return
        feed.shown = true
        feed.awaited = null
        feed.wait?.cancel()
        feed.wait = null
        withContext(Dispatchers.Main) {
            val old = _session.value
            _session.value = session
            old?.close()
        }
        loaded.value = 0
        _status.value = PaneStatus.Live
    }

    /** Ends [feed]'s emulator, unless it is the one on screen, which stays as the last screen. */
    private suspend fun drop(feed: Feed) {
        feed.wait?.cancel()
        feed.wait = null
        feed.awaited = null
        feed.shown = false
        val session = feed.session ?: return
        feed.session = null
        // On the main thread, where an emulator starts to show.
        withContext(Dispatchers.Main) { if (_session.value !== session) session.close() }
    }

    /**
     * An emulator with the screen Rex draws as escape sequences, for a snapshot this build cannot read. It starts at
     * the pane's size on Rex, so rows and the cursor land where Rex has them. Null if Rex cannot send the screen.
     */
    private suspend fun redrawn(): GhosttyTerminalSession? {
        var screen: ScreenDump? = null
        for (attempt in 1..REDRAW_TRIES) {
            screen = try {
                readScreenDump(
                    call = { method, args -> rex.client.callBlock(sessionId, blockId, method, args) },
                    onProgress = { lastProgress = SystemClock.elapsedRealtime() },
                ) ?: return null
            } catch (e: RexException) {
                // The connection dropped, or a new one has not attached the session yet.
                rex.state.first { it.canCall(sessionId) }
                continue
            }
            break
        }
        if (screen == null) return null
        val session = GhosttyTerminalSession(options(screen.columns, screen.rows))
        screen.parts.forEach { session.feedOutput(it) }
        drawnUntil = screen.drawnAt
        return session
    }

    fun setTheme(theme: PaneTheme) {
        this.theme = theme
        input?.setTheme(theme)
    }

    // Rex's own terminal answers the program's queries and sends it the reports it asks for, so the
    // emulator here only passes on what the user types.
    private fun options(columns: Int = 80, rows: Int = 24) = GhosttyTerminalSession.Options(
        columns = columns,
        rows = rows,
        reportedVersion = "Rax",
        terminfoName = "xterm-256color",
        repliesToProgram = false,
        sizeFromTransport = true,
        restoredScrollbackBytes = RESTORED_SCROLLBACK_BYTES,
    )

    private fun transport(paneInput: PaneInput) = object : GhosttyTerminalSession.Transport {
        // Under a message the last screen still scrolls, and a tap or scroll there must not reach a program that
        // reads the mouse.
        override fun sendInput(data: ByteArray) {
            if (view.value.takesInput) paneInput.send(data)
        }

        override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
            val cellWidth = widthPixels / columns.coerceAtLeast(1)
            val cellHeight = heightPixels / rows.coerceAtLeast(1)
            val size = PaneSize(columns, rows, cellWidth, cellHeight)
            grid = size
            onGrid(size)
            paneInput.resize(columns, rows, cellWidth, cellHeight)
            scope.launch(Dispatchers.Main) { take() }
        }

        override fun close() = Unit
    }

    /** Opens the shown pane's stream again if it is not live. */
    fun retry() {
        if (shown && _status.value != PaneStatus.Live) start(restart = true)
    }

    /** Asks for the pane back from the device that took it. */
    fun useHere() {
        elsewhere.value = false
        ownership.want(blockId)
    }

    internal fun takenElsewhere() {
        elsewhere.value = true
    }

    /** Makes the pane this device's while the screen shows it. */
    private fun take() {
        if (visible && shown && !closed && !elsewhere.value) ownership.want(blockId)
    }

    /** Whether the screen shows the pane, or only keeps its stream open. */
    internal fun setShown(shown: Boolean) {
        if (this.shown == shown) return
        this.shown = shown
        if (!shown) {
            // The desktop gets its size back a moment later, so a quick switch back does not rewrap twice.
            ownership.releaseSoon(blockId)
        } else if (paused) {
            paused = false
            start(restart = true)
        } else {
            takeIfLive()
        }
    }

    /** Makes the pane this device's again, after it was released or a new client lost it. */
    internal fun takeIfLive() {
        if (_status.value == PaneStatus.Live) take()
    }

    fun onVisible() {
        visible = true
        pauseJob?.cancel()
        pauseJob = null
        if (paused) {
            paused = false
            start(restart = true)
            return
        }
        takeIfLive()
    }

    fun onHidden() {
        visible = false
        ownership.release(blockId)
        // Output that nobody sees costs data and battery. Alerts need only the control connection.
        pauseJob?.cancel()
        pauseJob = scope.launch {
            delay(HIDDEN_STREAM_MS)
            if (streamJob?.isActive == true) {
                streamJob?.cancel()
                paused = true
            }
        }
    }

    /** The pane left the screen: releases it, ends its stream, which closes the socket with 1000, and frees its emulator. */
    internal fun close() {
        closed = true
        ownership.release(blockId)
        scope.cancel()
        input?.close()
        val session = _session.value
        _session.value = null
        session?.close()
    }

    private fun inputDropped() {
        screenScope.launch(Dispatchers.Main) {
            Toast.makeText(app, R.string.terminal_input_dropped, Toast.LENGTH_SHORT).show()
        }
    }

    private companion object {
        const val TAG = "OpenPane"

        /** How often Rax reads a pane's screen again when the reads fail in a way that can pass. */
        const val REDRAW_TRIES = 3

        /** How long the stream of a pane that is out of sight stays open, like the control connection's grace period. */
        const val HIDDEN_STREAM_MS = 30_000L

        /** How long a new emulator waits for Rex to give the pane this device's size, before it shows as it is. */
        const val SIZE_WAIT_MS = 1_000L

        /** A snapshot shows its size while it loads once this much of it has arrived. */
        const val SHOWN_SIZE_FROM = 512 * 1024L

        /**
         * The most scrollback a pane's emulator keeps from Rex's snapshot, the newest part. Rex keeps far more, and
         * holding all of it in every open pane would use a large part of a phone's memory.
         */
        const val RESTORED_SCROLLBACK_BYTES = 16L * 1024 * 1024
    }
}

/**
 * What the terminal area shows for a pane whose stream has [status]. [size] is the snapshot's so far, as shown.
 * [historySize] is set while the snapshot's scrollback arrives behind a screen that shows, empty until it is large
 * enough to show.
 */
internal fun paneView(
    r: Resources,
    status: PaneStatus,
    takenElsewhere: Boolean,
    hasScreen: Boolean,
    link: Link?,
    size: String?,
    stalled: Boolean,
    historySize: String? = null,
): PaneView = when {
    status == PaneStatus.Unavailable -> PaneView.Unavailable
    status == PaneStatus.Closed -> PaneView.Closed
    takenElsewhere -> PaneView.ElsewhereOwned
    else -> when (link) {
        is Link.Offline -> PaneView.Failed(link.message, PaneAction.Retry.takeIf { link.retryable })
        is Link.Blocked -> when (link.need) {
            Need.TailscaleSignIn -> PaneView.Failed(r.getString(R.string.link_needs_tailnet), PaneAction.SignIn)
            Need.LocalNetwork -> PaneView.Failed(r.getString(R.string.link_needs_local_network), PaneAction.AllowLocalNetwork)
            Need.HostKey -> PaneView.Failed(r.getString(R.string.link_needs_host_key), null)
            Need.JumpHostKey -> PaneView.Failed(r.getString(R.string.link_needs_jump_host_key), null)
        }
        null, Link.Connecting -> if (hasScreen) PaneView.Reconnecting else PaneView.Loading(connecting = true, size = null)
        is Link.Online -> when {
            status == PaneStatus.Live && hasScreen && historySize != null -> PaneView.LoadingHistory(historySize.ifEmpty { null })
            status == PaneStatus.Live && hasScreen -> PaneView.Live
            status == PaneStatus.Failed -> PaneView.Failed(r.getString(R.string.terminal_failed), PaneAction.Retry)
            stalled -> PaneView.Failed(r.getString(if (hasScreen) R.string.terminal_lost else R.string.terminal_failed), PaneAction.Retry)
            hasScreen -> PaneView.Reconnecting
            else -> PaneView.Loading(connecting = false, size = size)
        }
    }
}

/**
 * Sets [stalled] while a pane that loads or reconnects has had nothing arrive for [STALL_MS], counted from
 * [lastProgress] on the [SystemClock.elapsedRealtime] clock. Time spent waiting for the computer does not count:
 * [onOnline] runs each time the computer comes online, so the caller can start the time again.
 */
internal suspend fun watchStall(
    status: Flow<PaneStatus>,
    link: Flow<Link?>,
    stalled: MutableStateFlow<Boolean>,
    lastProgress: () -> Long,
    onOnline: () -> Unit,
) {
    val online = link.map { it is Link.Online }.distinctUntilChanged().onEach { if (it) onOnline() }
    combine(status, online) { s, isOnline -> isOnline && (s == PaneStatus.Opening || s == PaneStatus.Reconnecting) }
        .distinctUntilChanged()
        .collectLatest { waiting ->
            if (!waiting) {
                stalled.value = false
                return@collectLatest
            }
            while (true) {
                val left = lastProgress() + STALL_MS - SystemClock.elapsedRealtime()
                stalled.value = left <= 0
                // Once stalled, look again each second, so the pane comes back as soon as anything arrives.
                delay(if (left > 0) left else 1_000)
            }
        }
}

/** How long a pane may load or reconnect with nothing arriving before Rax calls it failed. */
private const val STALL_MS = 20_000L
