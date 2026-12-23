package io.github.xchacha20_poly1305.libghostty

import java.nio.ByteBuffer

internal object GhosttyVt {
    init {
        loadGhosttyJni()
    }

    const val EVENT_BELL = 1
    const val EVENT_TITLE = 1 shl 1
    const val EVENT_CLIPBOARD = 1 shl 2
    const val EVENT_PWD = 1 shl 3
    const val EVENT_NOTIFICATION = 1 shl 4
    const val EVENT_PROGRESS = 1 shl 5
    const val EVENT_COLORS = 1 shl 6

    const val PROGRESS_STATE_REMOVE = 0
    const val PROGRESS_STATE_SET = 1
    const val PROGRESS_STATE_ERROR = 2
    const val PROGRESS_STATE_INDETERMINATE = 3
    const val PROGRESS_STATE_PAUSE = 4

    external fun nativeCreate(
        cols: Int,
        rows: Int,
        maxScrollbackLines: Long,
        xtversion: String,
        terminfoName: String?,
        cursorStyle: Int,
        cursorBlink: Boolean,
        graphemeCluster: Boolean,
        callbacks: GhosttyVtCallbacks?,
    ): Long

    /**
     * Restores a terminal from [snapshot], its parts in order, which reach at least the READY record. The scrollback
     * after it can follow through [nativeFeedHistory]. [maxScrollbackBytes] above 0 replaces the snapshot's limit.
     * Returns 0 when the snapshot cannot be decoded.
     */
    external fun nativeRestore(
        snapshot: Array<ByteArray>,
        xtversion: String,
        terminfoName: String?,
        callbacks: GhosttyVtCallbacks?,
        maxScrollbackBytes: Long,
    ): Long

    /** Takes more of a restored snapshot's records after READY; returns one of the `HISTORY_` states. */
    external fun nativeFeedHistory(handle: Long, data: ByteArray, offset: Int, length: Int): Int

    external fun nativeHistoryState(handle: Long): Int

    /** The snapshot's scrollback is all in. */
    const val HISTORY_COMPLETE = 0
    /** More of the snapshot's scrollback is to come. */
    const val HISTORY_PENDING = 1
    /** The scrollback failed to decode; what came before the failure stays. */
    const val HISTORY_FAILED = 2

    external fun nativeFree(handle: Long)

    external fun nativeWrite(handle: Long, data: ByteArray, offset: Int, length: Int): ByteArray?

    /** Returns the in-band size report (mode 2048) for the new size, if the program asked for one. */
    external fun nativeResize(handle: Long, cols: Int, rows: Int, cellWidthPx: Int, cellHeightPx: Int): ByteArray?

    /** `[columns, rows]` of the terminal. */
    external fun nativeSize(handle: Long): IntArray?

    external fun nativeTakeEventFlags(handle: Long): Int

    external fun nativeGetTitle(handle: Long): ByteArray?

    external fun nativeTakeClipboard(handle: Long): ByteArray?

    external fun nativeGetPwd(handle: Long): ByteArray?

    external fun nativeTakeNotification(handle: Long): ByteArray?

    external fun nativeGetProgress(handle: Long): IntArray?

    external fun nativeSetColorScheme(handle: Long, dark: Boolean): ByteArray?

    external fun nativeEncodeFocus(handle: Long, gained: Boolean): ByteArray?

    external fun nativeHyperlinkAt(handle: Long, col: Int, row: Int): ByteArray?

    external fun nativeSetTheme(
        handle: Long,
        foreground: Long,
        background: Long,
        cursor: Long,
        palette: LongArray?,
    )

    external fun nativeParseColor(color: String): Int

    external fun nativeScroll(handle: Long, deltaRows: Int)

    external fun nativeScrollToBottom(handle: Long)

    external fun nativeScrollbar(handle: Long): LongArray?

    const val VIEWPORT_ALTERNATE_SCREEN = 1
    const val VIEWPORT_MOUSE_TRACKING = 2
    const val VIEWPORT_SYNC_OUTPUT = 4
    const val VIEWPORT_SELECTION = 8

    external fun nativeViewportState(handle: Long): Int

    /** With [full], every row is written, not only those changed since the last snapshot. */
    external fun nativeSnapshot(handle: Long, buffer: ByteBuffer, full: Boolean): Int

    const val KITTY_PLACEMENT_LONGS = 15

    external fun nativeKittyPlacements(handle: Long): LongArray?

    /**
     * The ARGB pixels of the image's current frame, or null when the image is gone, its generation is no longer
     * [generation], its pixels have not all arrived, or it is too large to draw. Throws [OutOfMemoryError] when the
     * pixels do not fit in memory.
     */
    external fun nativeKittyImage(handle: Long, imageId: Int, generation: Long): IntArray?

    const val KEY_ACTION_RELEASE = 0
    const val KEY_ACTION_PRESS = 1
    const val KEY_ACTION_REPEAT = 2

    /** [key] is a [GhosttyKey] value and [mods] a combination of [GhosttyMods] bits. */
    external fun nativeEncodeKey(
        handle: Long,
        key: Int,
        action: Int,
        mods: Int,
        unshiftedCodepoint: Int,
        composing: Boolean,
        utf8: ByteArray?,
    ): ByteArray?

    const val MOUSE_ACTION_PRESS = 0
    const val MOUSE_ACTION_RELEASE = 1
    const val MOUSE_ACTION_MOTION = 2
    const val MOUSE_BUTTON_LEFT = 1
    const val MOUSE_BUTTON_RIGHT = 2
    const val MOUSE_BUTTON_MIDDLE = 3
    const val MOUSE_BUTTON_WHEEL_UP = 4
    const val MOUSE_BUTTON_WHEEL_DOWN = 5

    external fun nativeEncodeMouse(
        handle: Long,
        action: Int,
        button: Int,
        col: Int,
        row: Int,
        mods: Int,
    ): ByteArray?

    external fun nativeSelectWord(handle: Long, col: Int, row: Int): Boolean

    external fun nativeSelectAll(handle: Long): Boolean

    external fun nativeSetSelection(
        handle: Long,
        anchorCol: Int,
        anchorRow: Int,
        col: Int,
        row: Int,
    ): Boolean

    /** `[firstColumn, firstRow, lastColumn, lastRow]` in viewport cells, or null without a selection. */
    external fun nativeSelectionBounds(handle: Long): IntArray?

    external fun nativeClearSelection(handle: Long)

    /** Returns null without a selection, or when [maxBytes] is not negative and the text is longer. */
    external fun nativeSelectionText(handle: Long, maxBytes: Int): ByteArray?

    external fun nativeViewportText(handle: Long): ByteArray?

    external fun nativeTranscriptText(handle: Long): ByteArray?

    external fun nativeGetBackgroundColor(handle: Long): Int

    external fun nativeIsPasteSafe(handle: Long, data: ByteArray): Boolean

    /** With [fromClipboard], a program that set mode 5522 gets a Kitty paste event in place of the text. */
    external fun nativeEncodePaste(handle: Long, data: ByteArray, fromClipboard: Boolean): ByteArray?
}
