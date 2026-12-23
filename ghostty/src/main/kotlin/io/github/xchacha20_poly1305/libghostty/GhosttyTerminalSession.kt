package io.github.xchacha20_poly1305.libghostty

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * Threading: [feedOutput], [withTerminal] and [finish] may be called from any thread. Until a host first shows the
 * session, [resize] and the [transport] setter may also be called off the main thread, from one thread at a time. All
 * other methods and property writes must happen on the main thread. State flows, [EventListener] and
 * [GhosttyTerminalHost] methods are called on the main thread, except [exitStatus], which is updated on the thread
 * that calls [finish].
 * [Transport] methods may be called from any thread that calls [feedOutput], and from the main thread;
 * implementations must be thread safe and must not block.
 *
 * Lifecycle: [close] is idempotent; after it, every method is a no-op.
 */
public class GhosttyTerminalSession private constructor(
    options: Options,
    snapshot: Array<ByteArray>?,
) {

    public constructor(options: Options = Options()) : this(options, null)

    public class Options(
        public val columns: Int = 80,
        public val rows: Int = 24,
        public val maxScrollbackLines: Long = 10_000,
        public val reportedVersion: String = "libghostty",
        public val terminfoName: String? = "xterm-256color",
        public val defaultCursorStyle: GhosttyCursorStyle = GhosttyCursorStyle.BLOCK,
        public val defaultCursorBlink: Boolean = true,
        /**
         * Whether grapheme clustering (DEC mode 2027) is set initially and after a reset, so multi-codepoint
         * emoji and combining sequences take their Unicode width. Programs can still toggle the mode.
         */
        public val defaultGraphemeCluster: Boolean = false,
        /**
         * Whether the terminal itself writes to the program: replies to its queries, answers to its clipboard
         * reads, and the focus, color scheme and size reports it subscribes to. Turn it off when the program's own
         * terminal runs elsewhere and does this already, as for a session that mirrors a remote terminal. Clipboard
         * reads are then denied without asking, and only what the user types reaches the [Transport].
         */
        public val repliesToProgram: Boolean = true,
        /**
         * Whether the transport decides the terminal's size, as it does for a program that runs on a computer
         * which other devices show too. A size from the host then goes to the transport only, and the terminal
         * changes size through [resizeFromTransport], at the point of the output where the program's size did.
         */
        public val sizeFromTransport: Boolean = false,
        /**
         * The most scrollback, in bytes, that a session restored from a snapshot keeps, in place of the limit the
         * snapshot brings; 0 keeps the snapshot's. The newest history stays.
         */
        public val restoredScrollbackBytes: Long = 0,
    ) {
        init {
            require(columns >= 1) { "columns must be >= 1" }
            require(rows >= 1) { "rows must be >= 1" }
            require(maxScrollbackLines >= 0) { "maxScrollbackLines must be >= 0" }
        }
    }

    public interface EventListener {
        public fun onBell(session: GhosttyTerminalSession) {}

        public fun onNotification(session: GhosttyTerminalSession, title: String, body: String) {}
    }

    public interface Transport {
        public fun sendInput(data: ByteArray)

        public fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int)

        public fun close()
    }

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val repliesToProgram = options.repliesToProgram

    private val terminalAccess = Any()
    private val outputDispatchPending = AtomicBoolean(false)
    private val outputDispatchScheduled = AtomicBoolean(false)

    private var handle = if (snapshot == null) {
        GhosttyVt.nativeCreate(
            options.columns,
            options.rows,
            options.maxScrollbackLines,
            options.reportedVersion,
            options.terminfoName,
            options.defaultCursorStyle.nativeValue,
            options.defaultCursorBlink,
            options.defaultGraphemeCluster,
            GhosttyVtCallbacks(this),
        )
    } else {
        GhosttyVt.nativeRestore(
            snapshot,
            options.reportedVersion,
            options.terminfoName,
            GhosttyVtCallbacks(this),
            options.restoredScrollbackBytes,
        )
    }

    private val terminal = GhosttyTerminal(answersClipboardReads = repliesToProgram).also { it.handle = handle }

    /**
     * Runs [block] with the terminal, holding it against other threads, such as one in [feedOutput]; returns null once
     * the session is closed. While [isResizing], a resize holds the terminal, and the call waits until it is done.
     */
    public fun <T> withTerminal(block: (GhosttyTerminal) -> T): T? = synchronized(terminalAccess) {
        if (handle == 0L) {
            null
        } else {
            block(terminal)
        }
    }

    private inline fun <T> withHandle(block: (Long) -> T): T? = synchronized(terminalAccess) {
        if (handle == 0L) {
            null
        } else {
            block(handle)
        }
    }

    public var eventListener: EventListener? = null

    /**
     * The clipboard programs write with OSC 52 and, once the user approves through the [GhosttyTerminalHost], read.
     * Writes apply only while a [host] shows the session and [GhosttyTerminalHost.isVisible] is true. Without a
     * clipboard, writes are dropped and reads answer an empty clipboard.
     */
    @Volatile
    public var clipboard: GhosttyClipboard? = null

    public var transport: Transport? = null
        set(value) {
            field = value
            if (value != null && wantedColumns > 0 && wantedRows > 0) {
                sentColumns = 0
                sentRows = 0
                sentCellWidthPixels = 0
                sentCellHeightPixels = 0
                sendTransportResize()
            }
        }

    public val title: StateFlow<String?>
        field = MutableStateFlow<String?>(null)

    public val workingDirectory: StateFlow<String?>
        field = MutableStateFlow<String?>(null)

    public val progress: StateFlow<GhosttyProgress?>
        field = MutableStateFlow<GhosttyProgress?>(null)

    public val backgroundColor: StateFlow<Int?>
        field = MutableStateFlow<Int?>(null)

    public val exitStatus: StateFlow<Int?>
        field = MutableStateFlow<Int?>(null)

    public val isFinished: Boolean
        get() = exitStatus.value != null

    public var selectionBackground: Int? = null
        private set

    public var selectionForeground: Int? = null
        private set

    public var columns: Int = 0
        private set

    public var rows: Int = 0
        private set

    /** The UI showing this session, if any. */
    public var host: GhosttyTerminalHost? = null
        private set

    @Volatile
    private var clipboardReadApproved = false
    private val clipboardReadPromptPending = AtomicBoolean(false)
    private var cellWidthPixels = 0
    private var cellHeightPixels = 0

    private val sizeFromTransport = options.sizeFromTransport

    /** The size the host asked for last, which the transport is told. [columns] and [rows] are the terminal's. */
    private var wantedColumns = 0
    private var wantedRows = 0
    private var wantedCellWidthPixels = 0
    private var wantedCellHeightPixels = 0

    private var sentColumns = 0
    private var sentRows = 0
    private var sentCellWidthPixels = 0
    private var sentCellHeightPixels = 0
    private var resizeSend: Job? = null

    /** The in-band size report (mode 2048) for the size not yet sent to the transport. */
    private var sizeReport: ByteArray? = null

    /** Runs the resizes of [resizeInBackground]. */
    private val resizeThread = Dispatchers.Default.limitedParallelism(1)

    /** Runs once the resize of [resizeInBackground] that is under way is done. */
    private var onResized: (() -> Unit)? = null

    /** The resize on [resizeThread] that is under way, or the last one. */
    private var resizing: Job? = null

    /**
     * Whether the host leaves the terminal undrawn: a terminal sized by its transport starts with the size of the
     * program's other screen, and waits up to [SIZE_WAIT] after it got a host for the transport to give it the
     * host's size. A screen laid out for another size then does not show first.
     */
    @Volatile
    internal var awaitsHostSize: Boolean = options.sizeFromTransport
        private set
    private var sizeWait: Job? = null

    /**
     * Whether a resize on [resizeThread], from [resizeInBackground] or [resizeFromTransport], still runs. It holds the
     * terminal, so [withTerminal] waits until it is done, and [withTerminalInOrder] runs its block then. Main thread
     * only.
     */
    internal var isResizing: Boolean = false
        private set

    /** The blocks of [withTerminalInOrder] that wait for the resize under way. */
    private val afterResize = ArrayDeque<(GhosttyTerminal) -> Unit>()

    /** Whether [withTerminalInOrder] runs a block later, and not at once. Main thread only. */
    internal val defersTerminal: Boolean
        get() = isResizing || afterResize.isNotEmpty()

    init {
        withHandle { GhosttyVt.nativeSize(it) }?.let { size ->
            columns = size[0]
            rows = size[1]
        }
        backgroundColor.value = withHandle { GhosttyVt.nativeGetBackgroundColor(it) }
            ?.takeIf { it != 0 }
    }

    /**
     * Runs [block] with the terminal at once, or, while a resize holds it ([isResizing]), once the resize is done, so
     * the main thread does not wait for it. Blocks run in the order of the calls. A block does not run once the
     * session is closed. Main thread only.
     */
    internal fun withTerminalInOrder(block: (GhosttyTerminal) -> Unit) {
        if (defersTerminal) {
            afterResize.addLast(block)
        } else {
            withTerminal(block)
        }
    }

    private fun runAfterResize() {
        while (!isResizing) {
            val block = afterResize.removeFirstOrNull() ?: return
            withTerminal(block)
        }
    }

    /** Shows this session in [host]. A session is shown by at most one host at a time. */
    public fun attach(host: GhosttyTerminalHost) {
        check(this.host == null || this.host === host) { "session is already attached to another host" }
        this.host = host
        if (awaitsHostSize && sizeWait == null) {
            sizeWait = mainScope.launch {
                delay(SIZE_WAIT)
                hostSizeArrived()
            }
        }
    }

    public fun detach(host: GhosttyTerminalHost) {
        if (this.host === host) this.host = null
    }

    /**
     * Takes more of the snapshot that [restoreReady] started with, in order, and adds the scrollback that is complete.
     * Returns false once the scrollback is all in or failed to decode, and bytes after that are ignored. Feed the
     * whole snapshot before any output, since the output comes after it in the stream, and do not resize the
     * terminal meanwhile: pages made for another width are dropped.
     */
    public fun feedHistory(data: ByteArray, offset: Int = 0, length: Int = data.size): Boolean {
        val state = withHandle { GhosttyVt.nativeFeedHistory(it, data, offset, length) } ?: return false
        scheduleOutputDispatch()
        return state == GhosttyVt.HISTORY_PENDING
    }

    internal val historyState: Int
        get() = withHandle { GhosttyVt.nativeHistoryState(it) } ?: GhosttyVt.HISTORY_FAILED

    public fun feedOutput(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        // The terminal stays locked while it parses, so a long run is parsed in parts and the main thread can draw
        // between them.
        val end = offset + length
        var start = offset
        do {
            val count = minOf(FEED_CHUNK_BYTES, end - start)
            val response = withHandle { GhosttyVt.nativeWrite(it, data, start, count) }
            if (repliesToProgram && response != null && response.isNotEmpty()) {
                // timg abandons its kitty graphics probe when the DA1 reply does not
                // arrive within a small time budget.
                sendRawInput(response)
            }
            start += count
        } while (start < end)
        scheduleOutputDispatch()
    }

    // One drain per main thread message, so frames and input run between drains while output keeps coming.
    private fun scheduleOutputDispatch() {
        outputDispatchPending.set(true)
        if (!outputDispatchScheduled.compareAndSet(false, true)) return
        mainScope.launch {
            try {
                // A resize holds the terminal; the drain runs once the resize is done.
                if (isResizing) return@launch
                outputDispatchPending.set(false)
                withHandle { drainEvents(it) }
                host?.onTerminalChanged()
            } finally {
                outputDispatchScheduled.set(false)
                if (outputDispatchPending.get() && !isResizing) scheduleOutputDispatch()
            }
        }
    }

    private fun drainEvents(handle: Long) {
        val flags = GhosttyVt.nativeTakeEventFlags(handle)
        if (flags == 0) return
        if (flags and GhosttyVt.EVENT_TITLE != 0) {
            title.value = GhosttyVt.nativeGetTitle(handle)?.toString(Charsets.UTF_8)
        }
        if (flags and GhosttyVt.EVENT_BELL != 0) {
            host?.onBell()
            eventListener?.onBell(this)
        }
        if (flags and GhosttyVt.EVENT_CLIPBOARD != 0) {
            val text = GhosttyVt.nativeTakeClipboard(handle)?.toString(Charsets.UTF_8)
            if (!text.isNullOrEmpty() && host?.isVisible == true) {
                try {
                    clipboard?.setText(text)
                } catch (e: Exception) {
                    logError(TAG, "clipboard write failed", e)
                }
            }
        }
        if (flags and GhosttyVt.EVENT_PWD != 0) {
            workingDirectory.value = GhosttyVt.nativeGetPwd(handle)
                ?.toString(Charsets.UTF_8)
                ?.let(::pwdToPath)
        }
        if (flags and GhosttyVt.EVENT_NOTIFICATION != 0) {
            while (true) {
                val packed = GhosttyVt.nativeTakeNotification(handle) ?: break
                val titleLength = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN).int
                eventListener?.onNotification(
                    this,
                    String(packed, 4, titleLength, Charsets.UTF_8),
                    String(packed, 4 + titleLength, packed.size - 4 - titleLength, Charsets.UTF_8),
                )
            }
        }
        if (flags and GhosttyVt.EVENT_PROGRESS != 0) {
            val report = GhosttyVt.nativeGetProgress(handle)
            if (report != null) {
                progress.value = when (report[0]) {
                    GhosttyVt.PROGRESS_STATE_SET -> GhosttyProgressState.SET
                    GhosttyVt.PROGRESS_STATE_ERROR -> GhosttyProgressState.ERROR
                    GhosttyVt.PROGRESS_STATE_INDETERMINATE -> GhosttyProgressState.INDETERMINATE
                    GhosttyVt.PROGRESS_STATE_PAUSE -> GhosttyProgressState.PAUSE
                    else -> null
                }?.let { GhosttyProgress(it, report[1].takeIf { percent -> percent >= 0 }) }
            }
        }
        if (flags and GhosttyVt.EVENT_COLORS != 0) {
            backgroundColor.value = GhosttyVt.nativeGetBackgroundColor(handle).takeIf { it != 0 }
        }
    }

    public fun setColorScheme(dark: Boolean) {
        withTerminalInOrder { terminal ->
            val report = GhosttyVt.nativeSetColorScheme(terminal.handle, dark)
            if (repliesToProgram && report != null && report.isNotEmpty()) sendRawInput(report)
        }
    }

    internal fun clipboardHasText(): Boolean = if (!repliesToProgram) false else try {
        clipboard?.hasText() ?: false
    } catch (e: Exception) {
        logError(TAG, "clipboard query failed", e)
        false
    }

    internal fun readClipboardForProgram(granted: Boolean): ByteArray? {
        if (!repliesToProgram) return null
        val clipboard = clipboard ?: return null
        if (!granted && !clipboardReadApproved) {
            if (clipboardReadPromptPending.compareAndSet(false, true)) {
                mainScope.launch {
                    val host = host
                    if (host == null) {
                        clipboardReadPromptPending.set(false)
                        return@launch
                    }
                    host.requestClipboardRead { approved ->
                        clipboardReadPromptPending.set(false)
                        if (approved) clipboardReadApproved = true
                    }
                }
            }
            return null
        }
        return try {
            clipboard.getText().orEmpty().toByteArray(Charsets.UTF_8)
        } catch (e: Exception) {
            logError(TAG, "clipboard read failed", e)
            null
        }
    }

    public fun sendFocus(gained: Boolean) {
        if (isFinished || !repliesToProgram) return
        withTerminalInOrder { terminal ->
            val report = GhosttyVt.nativeEncodeFocus(terminal.handle, gained)
            if (report != null && report.isNotEmpty()) sendRawInput(report)
        }
    }

    public fun sendTypedInput(data: ByteArray) {
        sendRawInput(sanitizeInput(data))
    }

    public fun sendRawInput(data: ByteArray) {
        val currentTransport = transport ?: return
        try {
            currentTransport.sendInput(data)
        } catch (e: Exception) {
            logError(TAG, "transport send input failed", e)
            if (!isFinished) finish(-1)
        }
    }

    public fun screenText(): String? = withHandle { GhosttyVt.nativeViewportText(it) }
        ?.toString(Charsets.UTF_8)

    public fun selectionText(): String? = withHandle { GhosttyVt.nativeSelectionText(it, -1) }
        ?.toString(Charsets.UTF_8)

    public fun transcriptText(): String? = withHandle { GhosttyVt.nativeTranscriptText(it) }
        ?.toString(Charsets.UTF_8)

    public fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        wantedColumns = columns
        wantedRows = rows
        wantedCellWidthPixels = cellWidthPixels
        wantedCellHeightPixels = cellHeightPixels
        if (!sizeFromTransport) {
            resizeTerminal(columns, rows, cellWidthPixels, cellHeightPixels)
        } else if (columns == this.columns && rows == this.rows) {
            // The grid stays, so this only gives the terminal the host's cell size.
            resizeTerminal(columns, rows, cellWidthPixels, cellHeightPixels)
            hostSizeArrived()
        }
        scheduleTransportResize()
    }

    /**
     * Gives a terminal sized by its transport the size its program has from this point of its output on. Output
     * fed before the call was made for the size before, and output fed after it returns is made for this one, so
     * call it between them. The transport is not told the size, since it came from there.
     */
    public suspend fun resizeFromTransport(columns: Int, rows: Int): Unit = withContext(Dispatchers.Main) {
        if (takeSize(columns, rows, wantedCellWidthPixels, wantedCellHeightPixels) && !isResizing) resizeToTakenSize()
        resizing?.join()
        if (columns == wantedColumns && rows == wantedRows) hostSizeArrived()
        host?.onTerminalChanged()
    }

    private fun hostSizeArrived() {
        if (!awaitsHostSize) return
        awaitsHostSize = false
        sizeWait?.cancel()
        host?.onTerminalChanged()
    }

    /**
     * Like [resize], but a change of columns, which rewraps the whole scrollback, runs on a background thread while
     * [isResizing] is true. Of the sizes that come while a resize runs, the terminal takes only the last one. The
     * transport gets the size once the terminal has it, and then the last call's [onResized] runs. Main thread
     * only.
     */
    internal fun resizeInBackground(
        columns: Int,
        rows: Int,
        cellWidthPixels: Int,
        cellHeightPixels: Int,
        onResized: () -> Unit,
    ) {
        if (sizeFromTransport || (!isResizing && columns == this.columns)) {
            resize(columns, rows, cellWidthPixels, cellHeightPixels)
            return
        }
        wantedColumns = columns
        wantedRows = rows
        wantedCellWidthPixels = cellWidthPixels
        wantedCellHeightPixels = cellHeightPixels
        if (!takeSize(columns, rows, cellWidthPixels, cellHeightPixels)) return
        // The transport gets the size after the terminal has it.
        resizeSend?.cancel()
        resizeSend = null
        this.onResized = onResized
        // A resize under way goes on to this size when it is done.
        if (!isResizing) resizeToTakenSize()
    }

    /** Resizes the terminal on [resizeThread] to the size [takeSize] recorded, and again while that size changed. */
    private fun resizeToTakenSize() {
        isResizing = true
        resizing = mainScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var report: ByteArray? = null
            try {
                do {
                    val c = columns
                    val r = rows
                    val w = cellWidthPixels
                    val h = cellHeightPixels
                    report = withContext(resizeThread) { withHandle { GhosttyVt.nativeResize(it, c, r, w, h) } }
                } while (c != columns || r != rows || w != cellWidthPixels || h != cellHeightPixels)
            } finally {
                isResizing = false
            }
            sizeReport = report?.takeIf { repliesToProgram && it.isNotEmpty() }
            scheduleTransportResize()
            if (outputDispatchPending.get()) scheduleOutputDispatch()
            runAfterResize()
            val resized = onResized
            onResized = null
            resized?.invoke()
        }
    }

    /** Records the size the terminal is to have. Returns false when it is the size recorded already. */
    private fun takeSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int): Boolean {
        if (columns == this.columns && rows == this.rows &&
            cellWidthPixels == this.cellWidthPixels && cellHeightPixels == this.cellHeightPixels
        ) {
            return false
        }
        this.columns = columns
        this.rows = rows
        this.cellWidthPixels = cellWidthPixels
        this.cellHeightPixels = cellHeightPixels
        return true
    }

    // Resizing to a size the terminal is only going to hold for the length of a
    // keyboard animation must not reach the transport: a remote shell redrawing
    // for a size that is already gone leaves its prompt mid-line.
    private fun resizeTerminal(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        if (!takeSize(columns, rows, cellWidthPixels, cellHeightPixels)) return
        // The resize under way goes on to this size when it is done.
        if (isResizing) return
        val report = withHandle { GhosttyVt.nativeResize(it, columns, rows, cellWidthPixels, cellHeightPixels) }
        sizeReport = report?.takeIf { repliesToProgram && it.isNotEmpty() }
    }

    private fun scheduleTransportResize() {
        if (transport == null) return
        resizeSend?.cancel()
        resizeSend = null
        // zsh erases its end-of-line mark by printing COLUMNS-1 spaces and a
        // carriage return, so a prompt printed before the shell learns the
        // real width leaves the mark on screen.
        if (wantedColumns != sentColumns) {
            sendTransportResize()
            return
        }
        resizeSend = mainScope.launch {
            delay(RESIZE_SEND_DEBOUNCE)
            resizeSend = null
            sendTransportResize()
        }
    }

    private fun sendTransportResize() {
        val currentTransport = transport ?: return
        val columns = wantedColumns
        val rows = wantedRows
        val cellWidthPixels = wantedCellWidthPixels
        val cellHeightPixels = wantedCellHeightPixels
        if (columns == sentColumns
            && rows == sentRows
            && cellWidthPixels == sentCellWidthPixels
            && cellHeightPixels == sentCellHeightPixels
        ) {
            // The program already has this size.
            sizeReport = null
            return
        }
        sentColumns = columns
        sentRows = rows
        sentCellWidthPixels = cellWidthPixels
        sentCellHeightPixels = cellHeightPixels
        try {
            currentTransport.sendResize(columns, rows, columns * cellWidthPixels, rows * cellHeightPixels)
        } catch (e: Exception) {
            logError(TAG, "transport send resize failed", e)
            if (!isFinished) finish(-1)
        }
        val report = sizeReport ?: return
        sizeReport = null
        sendRawInput(report)
    }

    public fun setTheme(theme: GhosttyTheme) {
        selectionBackground = theme.selectionBackground
        selectionForeground = theme.selectionForeground
        withTerminalInOrder { terminal ->
            GhosttyVt.nativeSetTheme(
                terminal.handle,
                theme.foreground?.toUInt()?.toLong() ?: -1L,
                theme.background?.toUInt()?.toLong() ?: -1L,
                theme.cursorColor?.toUInt()?.toLong() ?: -1L,
                LongArray(theme.palette.size) { index ->
                    theme.palette[index]?.toUInt()?.toLong() ?: -1L
                },
            )
            backgroundColor.value = GhosttyVt.nativeGetBackgroundColor(terminal.handle).takeIf { color -> color != 0 }
            host?.onTerminalChanged()
        }
    }

    public fun finish(exitCode: Int = 0) {
        exitStatus.value = exitCode
    }

    public fun close() {
        try {
            transport?.close()
        } catch (e: Exception) {
            logError(TAG, "transport close failed", e)
        }
        transport = null
        mainScope.launch {
            // Freed after the resize under way, which holds the terminal until it is done.
            resizing?.join()
            withHandle {
                GhosttyVt.nativeFree(it)
                handle = 0
                terminal.handle = 0
            }
            mainScope.cancel()
        }
    }

    private fun sanitizeInput(data: ByteArray): ByteArray {
        var i = 0
        while (i < data.size) {
            val byte = data[i].toInt()
            if (byte == 0x0A || (byte == 0x1B && isBracketedPasteMarker(data, i))) {
                break
            }
            i++
        }
        if (i == data.size) return data
        val result = ByteArray(data.size)
        data.copyInto(result, endIndex = i)
        var writePosition = i
        while (i < data.size) {
            val byte = data[i]
            if (byte.toInt() == 0x1B && isBracketedPasteMarker(data, i)) {
                i += 6
                continue
            }
            result[writePosition++] = if (byte.toInt() == 0x0A) {
                0x0D
            } else {
                byte
            }
            i++
        }
        return if (writePosition == result.size) {
            result
        } else {
            result.copyOf(writePosition)
        }
    }

    private fun isBracketedPasteMarker(data: ByteArray, i: Int): Boolean = i + 5 < data.size
            && data[i + 1] == '['.code.toByte()
            && data[i + 2] == '2'.code.toByte()
            && data[i + 3] == '0'.code.toByte()
            && (data[i + 4] == '0'.code.toByte() || data[i + 4] == '1'.code.toByte())
            && data[i + 5] == '~'.code.toByte()

    public companion object {
        private const val TAG = "GhosttyTerminalSession"

        /**
         * Restores a session from a libghostty-vt snapshot (`GHOSTSNP`). The snapshot sets the size, both screens,
         * the scrollback and its limits, the colors, the modes and the cursor defaults; of [options], only
         * [Options.reportedVersion], [Options.terminfoName], [Options.repliesToProgram] and
         * [Options.restoredScrollbackBytes] apply. Returns null when this build cannot read the snapshot, for example
         * because the encoder used a newer snapshot format, or when it is damaged or incomplete.
         *
         * May be called from any thread, like [feedOutput].
         */
        public fun restore(snapshot: ByteArray, options: Options = Options()): GhosttyTerminalSession? =
            restore(listOf(snapshot), options)

        /** [restore] for a snapshot that arrived in [parts], in order. */
        public fun restore(parts: List<ByteArray>, options: Options = Options()): GhosttyTerminalSession? {
            val session = restoreReady(parts, options) ?: return null
            if (session.historyState != GhosttyVt.HISTORY_COMPLETE) {
                session.close()
                return null
            }
            return session
        }

        /**
         * Restores a session from the start of a snapshot, in [parts] that reach at least its READY record, which
         * comes once the screens are in and before the scrollback. The session can be shown and fed output at once.
         * The rest of the snapshot goes to [feedHistory] as it arrives, and its scrollback is added above, newest
         * first. Returns null when this build cannot read the snapshot.
         */
        public fun restoreReady(parts: List<ByteArray>, options: Options = Options()): GhosttyTerminalSession? {
            val session = GhosttyTerminalSession(options, parts.toTypedArray())
            if (session.handle == 0L) {
                session.mainScope.cancel()
                return null
            }
            // Title, directory and colors came with the snapshot.
            session.scheduleOutputDispatch()
            return session
        }
        private val RESIZE_SEND_DEBOUNCE = 100.milliseconds
        private val SIZE_WAIT = 500.milliseconds
        private const val FEED_CHUNK_BYTES = 64 * 1024

        /** OSC 7 reports a `file://host/path` URL; anything else is shown as is. */
        private fun pwdToPath(raw: String): String? {
            if (raw.isEmpty()) return null
            if (!raw.startsWith("file://")) {
                return raw
            }
            val path = try {
                URI(raw).path
            } catch (_: URISyntaxException) {
                // Shells that skip percent-encoding send paths with spaces as is.
                raw.substring("file://".length)
                    .let { rest ->
                        rest.indexOf('/').takeIf { it >= 0 }?.let(rest::substring)
                    }
            }
            return path?.takeIf { it.isNotEmpty() }
        }
    }
}
