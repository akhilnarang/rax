package io.github.xchacha20_poly1305.libghostty.compose

import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastCoerceAtLeast
import androidx.compose.ui.util.fastCoerceIn
import io.github.xchacha20_poly1305.libghostty.GhosttyCellFlags
import io.github.xchacha20_poly1305.libghostty.GhosttyCellSize
import io.github.xchacha20_poly1305.libghostty.GhosttyClipboard
import io.github.xchacha20_poly1305.libghostty.GhosttyKey
import io.github.xchacha20_poly1305.libghostty.GhosttyKeyAction
import io.github.xchacha20_poly1305.libghostty.GhosttyMods
import io.github.xchacha20_poly1305.libghostty.GhosttyMouseAction
import io.github.xchacha20_poly1305.libghostty.GhosttyMouseButton
import io.github.xchacha20_poly1305.libghostty.GhosttyRenderState
import io.github.xchacha20_poly1305.libghostty.GhosttyScrollbar
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminal
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalHost
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalSession
import io.github.xchacha20_poly1305.libghostty.R
import io.github.xchacha20_poly1305.libghostty.logError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Everything [GhosttyTerminal] does between the session and the platform: frames, input, selection and scrolling.
 * Main thread only.
 */
internal class TerminalController(
    val state: GhosttyTerminalState,
    private val scope: CoroutineScope,
) : GhosttyTerminalHost {

    lateinit var clipboard: GhosttyClipboard
    lateinit var uriHandler: UriHandler
    lateinit var haptics: HapticFeedback
    lateinit var textToolbar: TextToolbar

    /** Shows a short message, a string resource, over the app. */
    lateinit var showMessage: (Int) -> Unit
    var onFinishedSessionKey: () -> Unit = {}

    /** Shows the software keyboard; set by the platform input modifier while it is attached. */
    var showSoftwareKeyboard: () -> Unit = {}

    /** Hides the software keyboard; set by the platform input modifier while it is attached. */
    var hideSoftwareKeyboard: () -> Unit = {}

    /** Runs after each frame that changed what the terminal shows. */
    var onFrameUpdated: () -> Unit = {}

    var session: GhosttyTerminalSession? = null
        private set

    /**
     * The rows read from [session]. A render state only reads the rows its terminal marks dirty, so each attached
     * session gets a new one; a reused state would keep the previous session's rows.
     */
    var render = GhosttyRenderState()
        private set

    /** Changes whenever there is something new to draw. */
    var frame by mutableIntStateOf(0)
        private set

    var glyphs: GlyphPainter? by mutableStateOf(null)
        private set

    /** The grid this controller laid out and reported to the session. */
    var columns = 0
        private set
    var rows = 0
        private set
    private var widthPx = 0
    private var heightPx = 0

    /** The content padding in pixels; see [GhosttyTerminal]'s `contentPadding`. */
    private var padding = PaddingPx.Zero
    private var paddingMode = GhosttyContentPaddingMode.SCROLL_UNDER

    /**
     * How far the rows of the terminal's viewport are shifted down from the top of the view: by up to a row between
     * the ends of the scrollback, which moves by pixels, into the top padding at its top, or up (negative) at its
     * bottom, so the last row with content clears the bottom padding. See [overscrollRange].
     */
    private var overscroll = 0f

    /**
     * Where the top edge of the rows of [render] is drawn in the view. The grid and its overlay are drawn in layers
     * moved down by this, so a change of it alone moves them without drawing them again. A scroll moves it at once by
     * as far as the content moved, while [render] still has the rows of the old viewport, and the frame that reads the
     * new viewport sets it to [overscroll], so the new rows and their offset show in the same frame.
     */
    var gridTop by mutableFloatStateOf(0f)
        private set

    /** Whether the bottom of the scrollback is shown at rest, so new output stays in sight. */
    private var followsBottom = true
        set(value) {
            field = value
            state.followsBottom = value
        }

    /** The last row with content the last time the viewport was at the bottom, or -1. */
    private var lastContentRow = -1

    /** The row of the visible cursor the last time the viewport was at the bottom, or -1. */
    private var lastCursorRow = -1

    /** Where the grid's left edge is drawn in the view. */
    val gridLeft: Float
        get() = padding.left

    /** Where the top left corner of the rows of [render] is drawn in the view. */
    val gridOrigin: Offset
        get() = Offset(gridLeft, gridTop)

    var layoutCoordinates: LayoutCoordinates? = null
    var density = 1f

    var composingText: String? by mutableStateOf(null)
        private set

    var cursorBlinkOn by mutableStateOf(true)
        private set
    private var blinkJob: Job? = null

    var focused by mutableStateOf(false)
        private set

    /** Whether the window has input focus; null until it is first reported. */
    private var windowFocused: Boolean? = null

    /** Whether the terminal's lifecycle is at least started, so the user can see it. */
    private var started = true

    /** Whether an accessibility service is on, so the viewport text is worth building. */
    private var accessibilityEnabled = false

    /** Whether the terminal has a selection, in the viewport or not. */
    var selectionActive by mutableStateOf(false)
        private set

    /** Whether part of the selection is in the viewport, as of the last frame. */
    var selectionVisible by mutableStateOf(false)
        private set

    /** The first and last selected cells as of the last frame. Either row may lie outside the viewport. */
    var selectionEnds: Pair<Cell, Cell>? = null
        private set

    /** Where a mouse context menu is open, or null. */
    var contextMenuAt: Offset? by mutableStateOf(null)

    var magnifierCenter by mutableStateOf(Offset.Unspecified)

    var textToolbarShown by mutableStateOf(false)
        private set

    var accessibilityText: String? by mutableStateOf(null)
        private set
    private var accessibilityJob: Job? = null

    /** How much larger the terminal draws while a pinch is in progress; 1 at rest. */
    var pinchScale by mutableFloatStateOf(1f)
        private set

    /** The point the pinch scales the drawing around, in view coordinates. */
    var pinchPivot = Offset.Zero
        private set

    /** The font size the pinch in progress applies when it ends. */
    private var pinchFontSize: TextUnit? = null

    /** The selection drag in progress; see [startSelectionDrag]. */
    private var selectionDrag: SelectionDrag? = null

    private val kittyImages = KittyImageCache()

    private val frameRequests = Channel<Unit>(Channel.CONFLATED)
    private var syncOutputSince: TimeMark? = null

    fun attach(newSession: GhosttyTerminalSession?) {
        if (newSession === session) return
        if (selectionActive) clearSelection()
        hideTextToolbar()
        session?.detach(this)
        kittyImages.clear()
        composingText = null
        render = GhosttyRenderState()
        state.scrollbar = render.scrollbar
        selectionDrag = null
        overscroll = 0f
        gridTop = 0f
        followsBottom = true
        lastContentRow = -1
        lastCursorRow = -1
        session = newSession
        newSession?.attach(this)
        if (newSession != null && newSession.clipboard == null) {
            newSession.clipboard = clipboard
        }
        // The new session can have another size than the last, and it has not told its transport its size yet.
        relayout(force = true)
        requestFrame()
    }

    fun setFont(fontFamily: FontFamily, fontSizePx: Float, resolver: FontFamily.Resolver) {
        useGlyphs(GlyphPainter(fontFamily, fontSizePx, resolver))
    }

    /** Measures and draws cells with [painter]. */
    fun useGlyphs(painter: GlyphPainter) {
        glyphs = painter
        if (selectionActive) clearSelection()
        relayout(force = true)
        // A pinch keeps the drawing scaled until its font size applies here.
        pinchScale = 1f
    }

    fun setSize(width: Int, height: Int) {
        if (width == widthPx && height == heightPx) return
        widthPx = width
        heightPx = height
        relayout()
    }

    fun setContentPadding(value: PaddingPx, mode: GhosttyContentPaddingMode) {
        if (value == padding && mode == paddingMode) return
        padding = value
        paddingMode = mode
        relayout()
        // Settled at once, so the rows follow padding that moves with an animation.
        val before = overscroll
        settleOverscroll(render.scrollbar)
        gridTop += overscroll - before
        requestFrame()
    }

    val cellSize: GhosttyCellSize?
        get() = glyphs?.let { GhosttyCellSize(it.cellWidth, it.cellHeight) }

    /**
     * The grid spans the padded width. In [GhosttyContentPaddingMode.SCROLL_UNDER] it spans the whole height, since rows
     * scroll under the vertical padding; in [GhosttyContentPaddingMode.INSET] only the padded height.
     */
    private fun relayout(force: Boolean = false) {
        val session = session ?: return
        val size = cellSize ?: return
        val gridWidthPx = widthPx - (padding.left + padding.right).roundToInt()
        val gridHeightPx = when (paddingMode) {
            GhosttyContentPaddingMode.SCROLL_UNDER -> heightPx
            GhosttyContentPaddingMode.INSET -> heightPx - (padding.top + padding.bottom).roundToInt()
        }
        if (gridWidthPx <= 0 || gridHeightPx <= 0) return
        val newColumns = size.columnsFor(gridWidthPx)
        val newRows = size.rowsFor(gridHeightPx)
        if (!force && newColumns == columns && newRows == rows) return
        columns = newColumns
        rows = newRows
        // The last frame stays on screen while the scrollback rewraps.
        session.resizeInBackground(columns, rows, size.widthPx.roundToInt(), size.heightPx, ::requestFrame)
        requestFrame()
    }

    // GhosttyTerminalHost

    override val isVisible: Boolean
        get() = started

    override fun onTerminalChanged() = requestFrame()

    override fun onBell() {
        if (state.bellHapticEnabled) {
            haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
        }
    }

    override fun requestClipboardRead(respond: (approved: Boolean) -> Unit) {
        // The program asks on its own; it must not replace a dialog the user is answering.
        if (state.dialogRequest != null) {
            respond(false)
            return
        }
        state.dialogRequest = GhosttyTerminalState.DialogRequest.ClipboardRead(respond)
    }

    // Frames

    fun requestFrame() {
        frameRequests.trySend(Unit)
    }

    /**
     * Updates the render state once per display frame while the terminal changes. The update runs in the frame
     * callback, so the frame that reads it also draws it.
     */
    suspend fun runFrames() {
        for (request in frameRequests) {
            when (withFrameNanos { updateFrame(it) }) {
                FrameResult.UPDATED -> onFrameUpdated()
                FrameResult.UNCHANGED -> {}
                FrameResult.DEFERRED -> {
                    delay(SYNC_OUTPUT_RETRY)
                    requestFrame()
                }
            }
        }
    }

    private enum class FrameResult { UPDATED, UNCHANGED, DEFERRED }

    private fun updateFrame(frameTimeNanos: Long): FrameResult {
        val session = session ?: return FrameResult.UNCHANGED
        // The resize holds the terminal and requests a frame when it is done. A terminal that waits for its size asks
        // for a frame once it has it.
        if (session.isResizing || session.awaitsHostSize) return FrameResult.UNCHANGED
        autoScrollSelection(frameTimeNanos)
        return session.withTerminal { terminal ->
            if (deferForSyncOutput(terminal)) {
                return@withTerminal FrameResult.DEFERRED
            }
            val changed = render.update(terminal, session.selectionBackground, session.selectionForeground)
            state.scrollbar = render.scrollbar
            if (changed && render.scrollbar.isAtBottom) {
                lastContentRow = findLastContentRow()
                lastCursorRow = if (render.cursorVisible) render.cursorRow else -1
            }
            settleOverscroll(render.scrollbar)
            // render has the rows of the terminal's viewport now.
            gridTop = overscroll
            if (!changed) {
                return@withTerminal FrameResult.UNCHANGED
            }
            kittyImages.update(terminal, render)
            selectionActive = terminal.hasSelection
            selectionEnds = if (selectionActive) {
                terminal.selectionBounds()?.let { Cell(it[0], it[1]) to Cell(it[2], it[3]) }
            } else {
                null
            }
            val visible = selectionActive && (0 until render.rows).any { render.selection(it) != null }
            if (selectionVisible && !visible) hideTextToolbar()
            selectionVisible = visible
            syncBlink()
            scheduleAccessibilityText()
            frame++
            FrameResult.UPDATED
        } ?: FrameResult.UNCHANGED
    }

    /**
     * Whether to skip this frame because the program holds synchronized output (mode 2026), which it may do for at
     * most [SYNC_OUTPUT_TIMEOUT_MS] before frames resume.
     */
    private fun deferForSyncOutput(terminal: GhosttyTerminal): Boolean {
        if (!terminal.isSynchronizedOutput) {
            syncOutputSince = null
            return false
        }
        val since = syncOutputSince ?: TimeSource.Monotonic.markNow().also { syncOutputSince = it }
        return since.elapsedNow().inWholeMilliseconds < SYNC_OUTPUT_TIMEOUT_MS
    }

    fun kittyImage(generation: Long): ImageBitmap? = kittyImages[generation]

    private fun scheduleAccessibilityText() {
        if (!accessibilityEnabled || accessibilityJob?.isActive == true) return
        accessibilityJob = scope.launch {
            delay(ACCESSIBILITY_TEXT_DELAY)
            accessibilityText = session?.withTerminal { it.viewportText() }
        }
    }

    fun onAccessibilityChanged(enabled: Boolean) {
        if (enabled == accessibilityEnabled) return
        accessibilityEnabled = enabled
        if (enabled) {
            scheduleAccessibilityText()
        } else {
            accessibilityJob?.cancel()
            accessibilityText = null
        }
    }

    // Cursor blink

    fun onFocusChanged(value: Boolean) {
        focused = value
        syncBlink()
    }

    fun onStartedChanged(value: Boolean) {
        started = value
        syncBlink()
    }

    private fun syncBlink() {
        val wants = render.cursorBlinking && render.cursorVisible && focused && windowFocused != false && started
        if (wants && blinkJob?.isActive != true) {
            blinkJob = scope.launch {
                while (true) {
                    delay(BLINK_INTERVAL)
                    cursorBlinkOn = !cursorBlinkOn
                }
            }
        } else if (!wants && blinkJob != null) {
            blinkJob?.cancel()
            blinkJob = null
            cursorBlinkOn = true
        }
    }

    private fun holdBlinkSolid() {
        cursorBlinkOn = true
        if (blinkJob != null) {
            blinkJob?.cancel()
            blinkJob = null
            syncBlink()
        }
    }

    // Input

    /** Returns whether [bytes] went to the session. */
    private fun send(bytes: ByteArray, typed: Boolean = false): Boolean {
        val session = session ?: return false
        if (bytes.isEmpty()) return false
        if (session.isFinished) {
            onFinishedSessionKey()
            return false
        }
        if (selectionActive) clearSelection()
        if (!render.scrollbar.isAtBottom || !followsBottom) {
            scrollToBottom()
        }
        holdBlinkSolid()
        if (typed) session.sendTypedInput(bytes) else session.sendRawInput(bytes)
        return true
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        val stickyMods = stickyMods()
        if (stickyMods != 0 && text.length == 1) {
            val char = text[0]
            // ghostty's ctrlSeq (src/input/key_encode.zig) maps a one-byte
            // utf8 argument to its C0 byte when the logical key has none.
            val bytes = session?.withTerminal { terminal ->
                encodeKeyTap(terminal, keyForChar(char), stickyMods, char.lowercaseChar().code, text)
            }
            if (bytes != null) {
                state.stickyModifiers?.consumeModifiers()
                send(bytes)
                return
            }
        }
        // Modifiers apply to one key, so text of several characters goes as it is and ends them.
        if (stickyMods != 0) state.stickyModifiers?.consumeModifiers()
        send(text.encodeToByteArray(), typed = true)
    }

    fun sendKey(key: GhosttyKey, mods: Int = 0, text: String? = null) {
        val stickyMods = stickyMods()
        val bytes = session?.withTerminal {
            encodeKeyTap(it, key, mods or stickyMods, text?.singleOrNull()?.code ?: 0, text)
        } ?: return
        if (stickyMods != 0) {
            state.stickyModifiers?.consumeModifiers()
        }
        send(bytes)
    }

    private fun stickyMods(): Int = state.stickyModifiers?.currentMods() ?: 0

    private fun encodeKeyTap(
        terminal: GhosttyTerminal,
        key: GhosttyKey,
        mods: Int,
        unshiftedCodepoint: Int,
        text: String?,
    ): ByteArray? {
        val press = terminal.encodeKey(key, GhosttyKeyAction.PRESS, mods, text, unshiftedCodepoint) ?: return null
        val release = terminal.encodeKey(key, GhosttyKeyAction.RELEASE, mods, text, unshiftedCodepoint)
        return if (release == null) {
            press
        } else {
            press + release
        }
    }

    /**
     * A key event from a keyboard. [text] is what the key types with the layout and modifiers, [unshiftedCodepoint]
     * what it types without modifiers. Returns whether the terminal consumed the event.
     */
    fun onKey(
        key: GhosttyKey,
        action: GhosttyKeyAction,
        mods: Int,
        text: String?,
        unshiftedCodepoint: Int,
        composing: Boolean = false,
    ): Boolean {
        val session = session ?: return false
        if (session.isFinished) {
            if (action == GhosttyKeyAction.PRESS) onFinishedSessionKey()
            return true
        }
        if (action != GhosttyKeyAction.RELEASE && mods and GhosttyMods.SHIFT != 0 &&
            (key == GhosttyKey.PAGE_UP || key == GhosttyKey.PAGE_DOWN)
        ) {
            scrollViewport(
                if (key == GhosttyKey.PAGE_UP) {
                    -rows
                } else {
                    rows
                }
            )
            return true
        }
        val stickyMods = if (action == GhosttyKeyAction.PRESS && !key.isModifier) {
            stickyMods()
        } else {
            0
        }
        val bytes = session.withTerminal {
            it.encodeKey(key, action, mods or stickyMods, text, unshiftedCodepoint, composing)
        } ?: return false
        if (stickyMods != 0) {
            state.stickyModifiers?.consumeModifiers()
        }
        send(bytes)
        return true
    }

    fun setComposing(text: String?) {
        val value = text?.takeIf { it.isNotEmpty() }
        // Composing text draws at the cursor, which must be on screen while the user types.
        if (value != null && composingText == null && (!render.scrollbar.isAtBottom || !followsBottom)) {
            scrollToBottom()
        }
        composingText = value
    }

    /** The cursor cell in root coordinates, where input method windows go. */
    fun cursorRectInRoot(): Rect? {
        val glyphs = glyphs ?: return null
        val coordinates = layoutCoordinates?.takeIf { it.isAttached } ?: return null
        if (render.cursorColumn < 0 || render.cursorRow < 0) return null
        val topLeft = Offset(render.cursorColumn * glyphs.cellWidth, render.cursorRow * glyphs.cellHeight.toFloat())
        val local = Rect(topLeft, Size(glyphs.cellWidth, glyphs.cellHeight.toFloat())).translate(gridOrigin)
        return Rect(coordinates.localToRoot(local.topLeft), coordinates.localToRoot(local.bottomRight))
    }

    fun requestKeyboard() {
        if (state.showImeOnTap) {
            showSoftwareKeyboard()
        }
    }

    /** Reports the window's focus to the program, on each change and to each session that is attached. */
    fun onWindowFocusChanged(focused: Boolean) {
        windowFocused = focused
        syncBlink()
        session?.sendFocus(focused)
    }

    // Clipboard

    fun paste() {
        val receive = state.onReceiveContent
        val file = if (receive != null) clipboard.getFile() else null
        if (receive != null && file != null) receive(GhosttyContent(file) {})
        else pasteText(clipboard.getText() ?: return)
    }

    /** Pastes [text], asking first when it could run commands by itself; see [GhosttyTerminalState.pasteText]. */
    fun pasteText(text: String, onPasted: (() -> Unit)? = null) {
        if (text.isEmpty()) return
        val safe = session?.withTerminal { it.isPasteSafe(text) } ?: return
        if (safe) {
            sendPaste(text, onPasted)
        } else {
            state.dialogRequest = GhosttyTerminalState.DialogRequest.UnsafePaste { sendPaste(text, onPasted) }
        }
    }

    private fun sendPaste(text: String, onPasted: (() -> Unit)?) {
        val bytes = session?.withTerminal { it.encodePaste(text) } ?: return
        if (send(bytes)) onPasted?.invoke()
    }

    fun copySelection() {
        val session = session ?: return
        val text = session.withTerminal { it.selectionText(MAX_COPY_BYTES) }
        if (text == null) {
            if (session.withTerminal { it.hasSelection } == true) showMessage(R.string.ghostty_copy_too_long)
            return
        }
        try {
            clipboard.setText(text)
        } catch (e: Exception) {
            logError(TAG, "clipboard write failed", e)
            showMessage(R.string.ghostty_copy_failed)
            return
        }
        confirmCopy()
        clearSelection()
    }

    /** Android 13 and later show what was copied by themselves. */
    private fun confirmCopy() {
        if (Build.VERSION.SDK_INT < 33) showMessage(R.string.ghostty_copied)
    }

    // Selection

    /** Selects the word at a cell; without one, clears the selection. */
    fun selectWord(column: Int, row: Int): Boolean {
        val selected = session?.withTerminal { terminal ->
            terminal.selectWord(column, row).also { if (!it) terminal.clearSelection() }
        } ?: false
        selectionActive = selected
        requestFrame()
        return selected
    }

    /** The first and last selected cells now, which [selectionEnds] has only after the next frame. */
    fun currentSelectionEnds(): Pair<Cell, Cell>? = session?.withTerminal { terminal ->
        terminal.selectionBounds()?.let { Cell(it[0], it[1]) to Cell(it[2], it[3]) }
    }

    fun selectAll() {
        if (session?.withTerminal { it.selectAll() } == true) {
            selectionActive = true
            requestFrame()
        }
    }

    /**
     * A drag that extends the selection to the finger from [first], or from [last] while the finger is before [first],
     * so a long press keeps its whole word. Both are rows of the terminal's viewport and move with it.
     */
    private class SelectionDrag(var first: Cell, var last: Cell, val biasRows: Int) {
        var finger = Offset.Unspecified

        /** The frame of the last auto-scroll step, or [NO_FRAME]. */
        var lastFrameNanos = NO_FRAME
    }

    /**
     * Starts a drag that extends the selection from [first] to the finger, or from [last] while the finger is before
     * [first]. The cell the finger moves is [biasRows] rows above it.
     */
    fun startSelectionDrag(first: Cell, last: Cell = first, biasRows: Int = 0) {
        selectionDrag = SelectionDrag(first, last, biasRows)
    }

    /**
     * Moves the finger of the selection drag to [position]. While it is in the band along the top or bottom edge of
     * the rows in sight, the view scrolls by itself each frame, faster the deeper in the band the finger is, until
     * the finger leaves the band or [endSelectionDrag].
     */
    fun dragSelectionTo(position: Offset) {
        val drag = selectionDrag ?: return
        drag.finger = position
        session?.withTerminal { selectToFinger(it, drag) }
        requestFrame()
    }

    /** Ends the selection drag; returns its anchor, [startSelectionDrag]'s `first`, in the viewport's rows now. */
    fun endSelectionDrag(): Cell? {
        val drag = selectionDrag ?: return null
        selectionDrag = null
        return drag.first
    }

    private fun selectToFinger(terminal: GhosttyTerminal, drag: SelectionDrag) {
        val finger = selectionCellAt(terminal, drag.finger, drag.biasRows)
        val first = drag.first
        val beforeFirst = finger.row < first.row || (finger.row == first.row && finger.column < first.column)
        val anchor = if (beforeFirst) drag.last else first
        selectionActive = terminal.select(anchor.column, anchor.row, finger.column, finger.row)
    }

    /**
     * How fast the selection drag scrolls by itself, in pixels per second toward the newest rows (negative: toward
     * the oldest). It is 0 outside the bands along the top and bottom edges of the rows in sight, and grows with the
     * depth of the finger in a band, up to its full speed at the edge and past it.
     */
    private fun selectionScrollSpeed(drag: SelectionDrag): Float {
        val cellHeight = glyphs?.cellHeight?.toFloat() ?: return 0f
        if (!drag.finger.isSpecified) return 0f
        val y = drag.finger.y - drag.biasRows * cellHeight
        val band = max(cellHeight, AUTO_SCROLL_BAND_DP * density)
        val top = padding.top + band
        val bottom = heightPx - padding.bottom - band
        val depth = when {
            y < top -> y - top
            y > bottom -> y - bottom
            else -> return 0f
        }
        val rowsPerSecond = AUTO_SCROLL_MIN_ROWS_PER_SECOND +
                (AUTO_SCROLL_MAX_ROWS_PER_SECOND - AUTO_SCROLL_MIN_ROWS_PER_SECOND) * min(abs(depth) / band, 1f)
        return sign(depth) * rowsPerSecond * cellHeight
    }

    /** Scrolls the selection drag as far as its speed goes since its last step, and extends the selection. */
    private fun autoScrollSelection(frameTimeNanos: Long) {
        val drag = selectionDrag ?: return
        val speed = selectionScrollSpeed(drag)
        if (speed == 0f) {
            drag.lastFrameNanos = NO_FRAME
            return
        }
        val last = drag.lastFrameNanos
        drag.lastFrameNanos = frameTimeNanos
        if (last == NO_FRAME) {
            // Scrolling starts in the next frame, by the time since this one.
            requestFrame()
            return
        }
        val seconds = min((frameTimeNanos - last) / 1e9f, AUTO_SCROLL_MAX_STEP_SECONDS)
        val scrolled = session?.withTerminal { terminal ->
            val overscrollBefore = overscroll
            val moved = scrollScrollback(terminal, speed * seconds)
            drag.first = drag.first.copy(row = drag.first.row - moved)
            drag.last = drag.last.copy(row = drag.last.row - moved)
            selectToFinger(terminal, drag)
            moved != 0 || overscroll != overscrollBefore
        } ?: false
        // At an end of the scrollback the steps stop until the finger moves again.
        if (scrolled) requestFrame() else drag.lastFrameNanos = NO_FRAME
    }

    fun clearSelection() {
        session?.withTerminal { it.clearSelection() }
        selectionActive = false
        hideTextToolbar()
        requestFrame()
    }

    fun hideTextToolbar() {
        textToolbarShown = false
        textToolbar.hide()
    }

    /** The first and last selected cells, from the last frame. */
    fun selectionBounds(): Pair<Cell, Cell>? {
        var first: Cell? = null
        var last: Cell? = null
        for (row in 0 until render.rows) {
            val range = render.selection(row) ?: continue
            if (first == null) {
                first = Cell(range.first, row)
            }
            last = Cell(range.last, row)
        }
        return if (first != null && last != null) {
            first to last
        } else {
            null
        }
    }

    /** Shows the text toolbar over the selection, or over [at] when there is none. */
    fun showTextToolbar(at: Cell) {
        val glyphs = glyphs ?: return
        val coordinates = layoutCoordinates ?: return
        val bounds = selectionBounds()
        val inGrid = if (bounds != null) {
            val (first, last) = bounds
            val singleRow = first.row == last.row
            Rect(
                left = if (singleRow) {
                    first.column * glyphs.cellWidth
                } else {
                    0f
                },
                top = first.row * glyphs.cellHeight.toFloat(),
                right = if (singleRow) {
                    (last.column + 1) * glyphs.cellWidth
                } else {
                    gridWidth
                },
                bottom = (last.row + 1) * glyphs.cellHeight.toFloat(),
            )
        } else {
            val row = at.row.fastCoerceIn(0, max(rows - 1, 0))
            Rect(
                left = at.column * glyphs.cellWidth,
                top = row * glyphs.cellHeight.toFloat(),
                right = (at.column + 1) * glyphs.cellWidth,
                bottom = (row + 1) * glyphs.cellHeight.toFloat(),
            )
        }
        val local = inGrid.translate(gridOrigin)
        // The toolbar closes by itself after each item.
        fun closing(action: () -> Unit): () -> Unit = {
            textToolbarShown = false
            action()
        }
        textToolbar.showMenu(
            rect = Rect(coordinates.localToRoot(local.topLeft), coordinates.localToRoot(local.bottomRight)),
            onCopyRequested = if (selectionActive) {
                closing(::copySelection)
            } else {
                null
            },
            onPasteRequested = closing(::paste),
            onSelectAllRequested = closing {
                selectAll()
                // Brought back so the selection can be copied.
                if (selectionActive) scope.launch { showTextToolbar(at) }
            },
        )
        textToolbarShown = true
    }

    // Links

    /** The link under a cell: an OSC 8 hyperlink, or a URL in the text when detection is enabled. */
    fun linkAt(cell: Cell): String? = session?.withTerminal { it.hyperlinkAt(cell.column, cell.row) }
        ?: if (state.urlDetectionEnabled) {
            detectUrlAt(cell)
        } else {
            null
        }

    private fun detectUrlAt(cell: Cell): String? {
        val columns = render.columns
        val rows = render.readRows
        if (cell.row !in rows || columns == 0) return null
        // A URL longer than a row goes on in the rows the terminal soft-wrapped it into.
        var first = cell.row
        while (first > rows.first && render.continuesRow(first)) first--
        var last = cell.row
        while (last < rows.last && render.continuesRow(last + 1)) last++
        val pressColumn = cell.column.fastCoerceIn(0, columns - 1)
        val builder = StringBuilder(columns * (last - first + 1))
        var pressIndex = 0
        for (row in first..last) {
            val chars = render.rowText(row)
            for (column in 0 until columns) {
                if (row == cell.row && column == pressColumn) pressIndex = builder.length
                if (render.flags(column, row) and GhosttyCellFlags.SPACER != 0) continue
                val length = render.textLength(column, row)
                val offset = render.textOffset(column, row)
                if (length == 0 || offset + length > chars.size) {
                    builder.append(' ')
                } else {
                    builder.appendRange(chars, offset, offset + length)
                }
            }
        }
        return state.urlPattern.findAll(builder)
            .firstOrNull { pressIndex in it.range }
            ?.value
            ?.trimEnd('.', ',', ';', ':', ')', ']', '>', '"', '\'')
    }

    fun showLinkMenu(url: String) {
        state.dialogRequest = GhosttyTerminalState.DialogRequest.LinkMenu(
            url,
            openLink = { openLink(url) },
            copyUrl = {
                clipboard.setText(url)
                confirmCopy()
            },
        )
    }

    /**
     * Opens a web or mail link in another app. Links come from the program's output, so other schemes, such as
     * `file:` for a file on the remote computer, are not handed to the system.
     */
    fun openLink(url: String) {
        val scheme = url.substringBefore(':', missingDelimiterValue = "").lowercase()
        val opened = scheme in OPENABLE_LINK_SCHEMES && try {
            uriHandler.openUri(url)
            true
        } catch (_: Exception) {
            false
        }
        if (!opened) showMessage(R.string.ghostty_link_unavailable)
    }

    // Scrolling and mouse

    val isMouseTracking: Boolean
        get() = session?.withTerminal { it.isMouseTracking } ?: false

    /** Whether the program, rather than the scrollback, takes scroll gestures. */
    val scrollsProgram: Boolean
        get() = session?.withTerminal { it.isAlternateScreen || it.isMouseTracking } ?: false

    fun sendMouse(action: GhosttyMouseAction, button: GhosttyMouseButton?, cell: Cell, mods: Int = 0) {
        val bytes = session?.withTerminal { it.encodeMouse(action, button, cell.column, cell.row, mods) } ?: return
        session?.sendRawInput(bytes)
    }

    /**
     * Scrolls by [deltaRows]: as wheel reports when the program tracks the mouse, as arrow keys on the alternate
     * screen, and through the scrollback otherwise.
     */
    fun scrollContent(deltaRows: Int, at: Cell) {
        if (deltaRows == 0) return
        val session = session ?: return
        val cellHeight = glyphs?.cellHeight?.toFloat() ?: return
        session.withTerminal { terminal ->
            when {
                terminal.isMouseTracking -> {
                    val button = if (deltaRows > 0) GhosttyMouseButton.WHEEL_DOWN else GhosttyMouseButton.WHEEL_UP
                    repeat(abs(deltaRows)) {
                        terminal.encodeMouse(GhosttyMouseAction.PRESS, button, at.column, at.row)
                            ?.let(session::sendRawInput)
                    }
                }

                terminal.isAlternateScreen -> {
                    val key = if (deltaRows > 0) GhosttyKey.ARROW_DOWN else GhosttyKey.ARROW_UP
                    repeat(abs(deltaRows)) {
                        encodeKeyTap(terminal, key, 0, 0, null)?.let(session::sendRawInput)
                    }
                }

                else -> scrollScrollback(terminal, deltaRows * cellHeight)
            }
        }
    }

    /**
     * Scrolls by [pixels] of finger movement, positive toward the newest rows. The scrollback follows by pixels; a
     * program that takes scroll gestures gets whole rows ([scrollContent]). Returns the distance short of a row that
     * went nowhere, for the next call to add to.
     */
    fun scrollBy(pixels: Float, at: Cell): Float {
        val session = session ?: return 0f
        val cellHeight = glyphs?.cellHeight?.toFloat() ?: return 0f
        if (!scrollsProgram) {
            session.withTerminal { scrollScrollback(it, pixels) }
            return 0f
        }
        val rows = (pixels / cellHeight).toInt()
        scrollContent(rows, at)
        return pixels - rows * cellHeight
    }

    private fun scrollViewport(deltaRows: Int) {
        val cellHeight = glyphs?.cellHeight?.toFloat() ?: return
        session?.withTerminal { scrollScrollback(it, deltaRows * cellHeight) }
    }

    /**
     * Moves the content [pixels] up through the scrollback (negative: down). The viewport moves by whole rows and the
     * rows by the rest, so the content follows by pixels. At either end of the scrollback the rows move into the
     * padding, and coming back they leave it before the viewport moves. Returns how many rows the viewport moved.
     */
    private fun scrollScrollback(terminal: GhosttyTerminal, pixels: Float): Int {
        val cellHeight = glyphs?.cellHeight?.toFloat() ?: return 0
        val before = terminal.scrollbar
        val target = overscroll - pixels
        // Where the rows rest between the ends of the scrollback, lined up with the view.
        val rest = if (paddingMode == GhosttyContentPaddingMode.INSET) padding.top else 0f
        val rows = when {
            target < rest && !before.isAtBottom -> ceil((rest - target) / cellHeight).toInt()
            target >= rest + cellHeight && before.offset > 0 -> -floor((target - rest) / cellHeight).toInt()
            else -> 0
        }
        val after = if (rows == 0) {
            before
        } else {
            terminal.scroll(rows)
            terminal.scrollbar
        }
        val moved = (after.offset - before.offset).toInt()
        val range = overscrollRange(after)
        val newOverscroll = (target + moved * cellHeight).coerceIn(range)
        gridTop += newOverscroll - moved * cellHeight - overscroll
        overscroll = newOverscroll
        followsBottom = after.isAtBottom && overscroll <= range.start
        state.onUserScrolled()
        // A move within a row changes only gridTop, which moves the grid's layers.
        if (moved != 0) requestFrame()
        return moved
    }

    fun scrollToBottom() {
        session?.withTerminal { it.scrollToBottom() }
        followsBottom = true
        requestFrame()
    }

    /**
     * Jumps the viewport to start at [row], without the padding steps of [scrollScrollback]: the rows rest below the
     * top padding at the top of the scrollback, above the bottom padding at the bottom, and lined up with the view in
     * between.
     */
    fun scrollTo(row: Long) {
        val session = session ?: return
        session.withTerminal { terminal ->
            val before = terminal.scrollbar
            val upper = (before.total - before.length).fastCoerceAtLeast(0L)
            val target = row.fastCoerceIn(0L, max(0L, upper))
            terminal.scroll((target - before.offset).toInt())
            val after = terminal.scrollbar
            val range = overscrollRange(after)
            // gridTop stays until the frame that reads the new viewport, so the old rows do not show at its offset.
            overscroll = if (!after.isAtBottom && after.offset == 0L) range.endInclusive else range.start
            followsBottom = after.isAtBottom
        }
        state.onUserScrolled()
        requestFrame()
    }

    /**
     * How far [overscroll] may go. Between the ends of the scrollback the rows rest lined up with the view and move
     * down by up to a row, as the scrollback moves by pixels. At the top of the scrollback they move down into the top
     * padding. At the bottom they move up until the last row with content clears the bottom padding, but no further
     * than keeps the visible cursor below the top padding; when both ends are shown at once, the bottom wins. In
     * [GhosttyContentPaddingMode.INSET] the rows rest below the top padding and keep clear of the padding at both ends.
     */
    private fun overscrollRange(scrollbar: GhosttyScrollbar): ClosedFloatingPointRange<Float> {
        val atTop = scrollbar.offset == 0L
        val cellHeight = glyphs?.cellHeight
        if (paddingMode == GhosttyContentPaddingMode.INSET) {
            return padding.top..(if (atTop || cellHeight == null) padding.top else padding.top + cellHeight)
        }
        if (cellHeight == null) return 0f..0f
        val restingTop = if (atTop) padding.top else 0f
        val bottom = if (scrollbar.isAtBottom) {
            val contentClear = heightPx - padding.bottom - (lastContentRow + 1) * cellHeight
            val cursorInSight = if (lastCursorRow >= 0) padding.top - lastCursorRow * cellHeight else contentClear
            min(restingTop, max(contentClear, cursorInSight))
        } else {
            0f
        }
        return bottom..(if (atTop) padding.top else cellHeight.toFloat())
    }

    /**
     * Keeps [overscroll] in its range after the content, the size or the padding changed. Padding that shrinks can
     * bring the newest rows back in sight, and then the grid follows the bottom again.
     */
    private fun settleOverscroll(scrollbar: GhosttyScrollbar) {
        val range = overscrollRange(scrollbar)
        overscroll = if (followsBottom && scrollbar.isAtBottom) range.start else overscroll.coerceIn(range)
        if (!followsBottom && scrollbar.isAtBottom && overscroll <= range.start) followsBottom = true
    }

    /** The last row of [render] with text, a background, or the visible cursor; -1 when there is none. */
    private fun findLastContentRow(): Int {
        val cursorRow = if (render.cursorVisible) render.cursorRow else -1
        for (row in render.rows - 1 downTo cursorRow + 1) {
            for (column in 0 until render.columns) {
                if (render.textLength(column, row) > 0 || render.background(column, row) != render.defaultBackground) {
                    return row
                }
            }
        }
        return cursorRow
    }

    // Geometry

    /** The column under [x] in view coordinates. */
    fun columnAt(x: Float): Int =
        floor((x - gridLeft) / (glyphs?.cellWidth ?: 1f)).toInt().fastCoerceIn(0, max(columns - 1, 0))

    /** The row of the terminal's viewport under [y] in view coordinates, which may lie outside the viewport. */
    private fun rowUnder(y: Float): Int = floor((y - overscroll) / (glyphs?.cellHeight ?: 1)).toInt()

    /** The cell under [position] in view coordinates, kept in the viewport, as the program takes it. */
    fun cellAt(position: Offset): Cell =
        Cell(columnAt(position.x), rowUnder(position.y).fastCoerceIn(0, max(rows - 1, 0)))

    /**
     * The cell under [position] for selections and links. Besides the viewport it can be on the row above or below,
     * which show in part while the scrollback moves by pixels, when that row exists.
     */
    fun selectionCellAt(position: Offset): Cell =
        session?.withTerminal { selectionCellAt(it, position, 0) } ?: cellAt(position)

    /** Like [selectionCellAt], for the cell [biasRows] rows above [position]. */
    private fun selectionCellAt(terminal: GhosttyTerminal, position: Offset, biasRows: Int): Cell {
        val scrollbar = terminal.scrollbar
        val first = if (scrollbar.offset > 0) -1 else 0
        val last = if (scrollbar.isAtBottom) rows - 1 else rows
        return Cell(columnAt(position.x), (rowUnder(position.y) - biasRows).fastCoerceIn(first, max(first, last)))
    }

    val gridWidth: Float
        get() = ceil(columns * (glyphs?.cellWidth ?: 0f))

    /**
     * Shows the pinch in progress: the drawing scaled by [scale] around [pivot], as far as
     * [GhosttyTerminalState.fontSizeRangeSp] allows. The font size itself changes once, in [endPinch], to the whole sp
     * size nearest the scaled one.
     */
    fun pinchTo(scale: Float, pivot: Offset) {
        val range = state.fontSizeRangeSp
        val current = state.fontSize.value
        val scaled = (current * scale).coerceIn(range)
        pinchFontSize = scaled.roundToInt().toFloat().coerceIn(range).sp
        pinchPivot = pivot
        pinchScale = scaled / current
    }

    fun endPinch() {
        val target = pinchFontSize ?: return
        pinchFontSize = null
        if (target == state.fontSize) {
            pinchScale = 1f
        } else {
            state.zoomedFontSize = target
        }
    }

    data class Cell(val column: Int, val row: Int)

    data class PaddingPx(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        companion object {
            val Zero = PaddingPx(0f, 0f, 0f, 0f)
        }
    }

    private companion object {
        const val TAG = "GhosttyTerminal"
        val BLINK_INTERVAL = 600.milliseconds
        val SYNC_OUTPUT_RETRY = 32.milliseconds
        const val SYNC_OUTPUT_TIMEOUT_MS = 1000L
        val ACCESSIBILITY_TEXT_DELAY = 500.milliseconds

        /** At most 512 KB as UTF-16, well inside the 1 MB that one Binder call on Android can carry. */
        const val MAX_COPY_BYTES = 256 * 1024

        val OPENABLE_LINK_SCHEMES = setOf("http", "https", "mailto")

        const val NO_FRAME = Long.MIN_VALUE

        /** The least height of the bands that scroll a selection drag, in dp; at least a row. */
        const val AUTO_SCROLL_BAND_DP = 32f
        const val AUTO_SCROLL_MIN_ROWS_PER_SECOND = 4f
        const val AUTO_SCROLL_MAX_ROWS_PER_SECOND = 40f

        /** The longest time one auto-scroll step covers, so a late frame does not jump far. */
        const val AUTO_SCROLL_MAX_STEP_SECONDS = 0.1f
    }
}

/** Kitty graphics images as bitmaps, kept by image generation up to a total pixel budget. */
private class KittyImageCache {
    private val images = LinkedHashMap<Long, ImageBitmap>(16, 0.75f, true)
    private var pixels = 0L

    operator fun get(generation: Long): ImageBitmap? = images[generation]

    fun update(terminal: GhosttyTerminal, render: GhosttyRenderState) {
        for (placement in render.kittyPlacements) {
            if (placement.imageGeneration in images) continue
            val image = terminal.kittyImage(placement.imageId) ?: continue
            images[placement.imageGeneration] = imageBitmapOf(image.width, image.height, image.pixels)
            pixels += image.width.toLong() * image.height
        }
        val iterator = images.entries.iterator()
        while (pixels > MAX_PIXELS && iterator.hasNext()) {
            val bitmap = iterator.next().value
            pixels -= bitmap.width.toLong() * bitmap.height
            iterator.remove()
        }
    }

    fun clear() {
        images.clear()
        pixels = 0
    }

    private companion object {
        /** 64 MiB of ARGB pixels. */
        const val MAX_PIXELS = 16L * 1024 * 1024
    }
}
